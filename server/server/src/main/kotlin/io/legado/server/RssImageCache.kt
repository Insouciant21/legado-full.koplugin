package io.legado.server

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * RSS 专用受控图片代理与磁盘缓存：
 * - 完全独立于书/画 `ImageCache` 与 `IllustrationCache`；
 * - 前端仅通过服务端签发的句柄 `token` 访问，不接收任意 URL 探测；
 * - 每一跳重定向均验证公网 HTTP(S) 并由自定义 [Dns] 固定当次已校验 IP 建连（防 DNS rebinding），
 *   服务端生成 `Referer` 并携带 `SourceStateKind.RSS` 的 CookieJar。
 */
class RssImageCache(
    private val directory: Path,
    private val database: Database,
    private val runner: RuleRunner,
    private val log: (String) -> Unit = {},
) {
    private val store = AtomicFileStore(directory)
    private val handles = ConcurrentHashMap<String, RssImageHandle>()
    private val inflightSemaphore = Semaphore(MAX_CONCURRENT_FETCHES)
    private val validatedDns = Dns { hostname ->
        val addresses = InetAddress.getAllByName(hostname).toList()
        if (addresses.isEmpty() || addresses.any(::isBlockedAddress)) {
            throw SecurityException("拒绝解析到非公网地址: $hostname")
        }
        addresses
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .dns(validatedDns)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    data class RssImageHandle(
        val token: String,
        val sourceId: String,
        val sourceUrl: String,
        val imageUrl: String,
        val referer: String,
        val createdAt: Long = System.currentTimeMillis(),
    )

    data class CachedImageBytes(
        val bytes: ByteArray,
        val contentType: String,
    )

    init {
        runCatching { Files.createDirectories(directory) }
    }

    fun registerHandle(
        sourceId: String,
        sourceUrl: String,
        imageUrl: String?,
        referer: String,
    ): String? {
        val raw = imageUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val token = sha256Hex32("$sourceUrl\u0000$raw\u0000$referer")
        if (handles.size > MAX_MEMORY_HANDLES) {
            val cutoff = System.currentTimeMillis() - HANDLE_TTL_MS
            handles.entries.removeIf { it.value.createdAt < cutoff }
            if (handles.size > MAX_MEMORY_HANDLES) handles.clear()
        }
        handles[token] = RssImageHandle(
            token = token,
            sourceId = sourceId,
            sourceUrl = sourceUrl,
            imageUrl = raw,
            referer = referer,
        )
        return token
    }

    fun fetchByToken(token: String): CachedImageBytes? {
        val handle = handles[token] ?: return null
        val cacheKey = token
        database.getRssImageCache(cacheKey)?.let { cached ->
            val file = store.resolve(cached.filePath)
            if (Files.isRegularFile(file)) {
                val bytes = runCatching { Files.readAllBytes(file) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    database.touchRssImageCache(cacheKey)
                    return CachedImageBytes(bytes, cached.contentType)
                }
            }
        }

        val source = database.getRssSource(handle.sourceId) ?: return null
        val sourceObj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(source.json) as? kotlinx.serialization.json.JsonObject }.getOrNull()
        inflightSemaphore.acquire()
        try {
            // 二次检查，防止并发重复下载同一张图片
            database.getRssImageCache(cacheKey)?.let { cached ->
                val file = store.resolve(cached.filePath)
                if (Files.isRegularFile(file)) {
                    val bytes = runCatching { Files.readAllBytes(file) }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) return CachedImageBytes(bytes, cached.contentType)
                }
            }
            val downloaded = downloadSafely(handle, sourceObj, source.json) ?: return null
            val relPath = "${token.take(2)}/$token.bin"
            store.write(relPath, downloaded.bytes)
            val now = System.currentTimeMillis()
            val evicted = database.putRssImageCache(
                RssImageCacheEntry(
                    cacheKey = cacheKey,
                    sourceUrl = handle.sourceUrl,
                    imageUrl = handle.imageUrl,
                    contentType = downloaded.contentType,
                    filePath = relPath,
                    byteSize = downloaded.bytes.size.toLong(),
                    etag = null,
                    updatedAt = now,
                    lastAccessedAt = now,
                ),
            )
            evicted.forEach { oldRel -> runCatching { Files.deleteIfExists(store.resolve(oldRel)) } }
            return downloaded
        } finally {
            inflightSemaphore.release()
        }
    }

    private fun downloadSafely(
        handle: RssImageHandle,
        sourceObj: kotlinx.serialization.json.JsonObject?,
        sourceJson: String,
    ): CachedImageBytes? {
        var current = runCatching { URI(handle.imageUrl) }.getOrNull() ?: return null
        val originHost = runCatching { URI(handle.sourceUrl).host?.lowercase() }.getOrNull()
        var redirects = 0
        while (true) {
            NetworkSecurity.resolveAndValidateSafeHttpTarget(current, "RSS图片")
            val host = current.host ?: return null

            val reqBuilder = Request.Builder().url(current.toURL())
            reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
            if (handle.referer.startsWith("http://") || handle.referer.startsWith("https://")) {
                reqBuilder.header("Referer", handle.referer)
            }
            // 仅向同域/原域发来源头与 RSS Cookie，避免跨主机重定向泄漏凭据
            val sameHostAsSource = originHost != null && (host.equals(originHost, true) || host.endsWith(".$originHost", true))
            if (sourceObj != null && sameHostAsSource) {
                runner.parseSourceHeaders(sourceObj, handle.sourceUrl, SourceStateKind.RSS, hasLoginHeader = false).forEach { (k, v) ->
                    if (!k.equals("Referer", ignoreCase = true) && v.isNotBlank()) {
                        reqBuilder.header(k, v)
                    }
                }
            }
            database.getSourceCookie(handle.sourceUrl, current.toString(), SourceStateKind.RSS)
                ?.takeIf { it.isNotBlank() }
                ?.let { reqBuilder.header("Cookie", it) }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code in 300..399) {
                    val location = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    redirects++
                    if (redirects > 5) return null
                    current = current.resolve(location)
                    continue
                }
                if (!resp.isSuccessful) {
                    log("rss image fetch failed HTTP ${resp.code}: ${handle.imageUrl}")
                    return null
                }
                val rawCt = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                val rawBytes = resp.body?.byteStream()?.use { stream -> readBounded(stream, MAX_IMAGE_BYTES) } ?: return null
                val decodedBytes = if (!sourceObj?.let { RssSourceCodec.extractStringField(sourceJson, "coverDecodeJs") }.isNullOrBlank()) {
                    runner.decodeImageBytes(sourceJson, handle.imageUrl, rawBytes, isCover = true) ?: return null
                } else {
                    rawBytes
                }
                val detectedCt = normalizeAndValidateImageType(rawCt, decodedBytes) ?: return null
                val finalBytes = if (detectedCt == "image/svg+xml") {
                    sanitizeSvg(decodedBytes) ?: return null
                } else {
                    decodedBytes
                }
                return CachedImageBytes(finalBytes, detectedCt)
            }
        }
    }

    private fun normalizeAndValidateImageType(headerCt: String, bytes: ByteArray): String? {
        if (bytes.size >= 4) {
            when {
                bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> return "image/png"
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> return "image/jpeg"
                bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() -> return "image/gif"
                bytes.size >= 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) && bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> return "image/webp"
            }
        }
        return when {
            headerCt == "image/svg+xml" -> "image/svg+xml"
            headerCt.startsWith("image/") -> headerCt
            else -> null
        }
    }

    private fun sanitizeSvg(bytes: ByteArray): ByteArray? = runCatching {
        val doc: Document = Jsoup.parse(bytes.toString(Charsets.UTF_8), "", Parser.xmlParser())
        doc.select("script, foreignObject, iframe, object, embed").remove()
        doc.allElements.forEach { el ->
            val removeAttrs = el.attributes().mapNotNull { attr ->
                val k = attr.key.lowercase()
                val v = attr.value.trim().lowercase()
                if (k.startsWith("on") || v.startsWith("javascript:") || v.startsWith("vbscript:") || v.startsWith("data:text/html")) attr.key else null
            }
            removeAttrs.forEach { el.removeAttr(it) }
        }
        doc.outerHtml().toByteArray(Charsets.UTF_8)
    }.getOrNull()

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun isBlockedAddress(address: InetAddress): Boolean =
        address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress ||
            address.hostAddress == "169.254.169.254"

    private fun sha256Hex32(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        private const val MAX_CONCURRENT_FETCHES = 6
        private const val MAX_MEMORY_HANDLES = 4096
        private const val HANDLE_TTL_MS = 24L * 3600L * 1000L
    }
}
