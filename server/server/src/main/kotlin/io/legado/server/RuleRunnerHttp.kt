package io.legado.server

import com.jayway.jsonpath.JsonPath
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.ScriptRuntime
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import okhttp3.ConnectionSpec
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.nio.file.Path
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager


/**
 * 书源网络 TLS 主机名策略 —— 对齐 Android 实际两条路径：
 * - [ANDROID_OKHTTP]：主请求与 JS `java.ajax`/`connect`/`ajaxAll`/`ajaxTestAll`/jsLib 走 OkHttp，
 *   `unsafeTrustManager` + `unsafeHostnameVerifier` ⇒ 链信任与主机名校验都放行；
 * - [ANDROID_JSOUP]：JS `java.get`/`post`（Android `head` 同族）走 Jsoup + `unsafeSSLSocketFactory`
 *   ⇒ 只放行链信任，`HttpsURLConnection` 默认主机名校验保留。
 */
internal enum class SourceHostnamePolicy { ANDROID_OKHTTP, ANDROID_JSOUP }

/**
 * 仅供 [RuleRunner] 自身 client 使用的 scoped trust manager；不改默认 SSLContext、
 * 不设 JVM 全局属性、不影响其它网络组件。
 */
private fun sourceTrustManager(): X509TrustManager =
    object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

private fun sourceScopedSslContext(): SSLContext {
    val trustManager: TrustManager = sourceTrustManager()
    return SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), SecureRandom())
    }
}

private data class SourceCallTimeout(val timeout: Duration?)

internal fun sourceHttpClient(policy: SourceHostnamePolicy): OkHttpClient {
    val trustManager = sourceTrustManager()
    val sslContext = sourceScopedSslContext()
    return OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .sslSocketFactory(sslContext.socketFactory, trustManager)
        .apply {
            if (policy == SourceHostnamePolicy.ANDROID_OKHTTP) {
                hostnameVerifier { _, _ -> true }
            }
        }
        .connectionSpecs(
            listOf(
                ConnectionSpec.MODERN_TLS,
                ConnectionSpec.COMPATIBLE_TLS,
                ConnectionSpec.CLEARTEXT,
            ),
        )
        // JVM 默认优先协商 HTTP/2；部分书源站点的 h2 TLS 握手会挂到
        // readTimeout，而强制 HTTP/1.1 时可立即返回。Android 通过 Cronet
        // 不暴露该差异，但 HTTP/1.1 对现有书源规则和响应体完全等价。
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}

/**
 * 一本书在**规则执行期**的上下文 —— 即开源阅读里 JS 能看到的那个 `book` 对象。
 *
 * 为什么必须显式传：`sourceContext()` 原本只装书源信息（sourceId/jsLib），于是书源 JS 里
 * `book.name` / `book.author` / `book.bookUrl` / `book.getVariable('custom')` 全是**空值**。
 * 实测代价最大的一处就是听书音色：`🍅大灰狼聚合` 源用 `book.getVariable('custom')` 取音色编号，
 * 空值 ⇒ 永远只能用默认音色，而用户在书籍变量里填什么都没用。
 *
 * [variables] 刻意是**可变**的：规则里可能 `book.putVariable(...)`（Legado 里这会随
 * `saveBook` 落库），调用方在规则跑完后比对并写回。
 */

private val SOURCE_GBK_RESPONSE_CHARSET = Charset.forName("x-mswin-936")
private val HTML_CHARSET_SCAN_BYTES = 256 * 1024
private val GBK_RESPONSE_CHARSET = Charset.forName("x-mswin-936")

internal fun RuleRunner.fetch(
    url: String,
    sourceId: String? = null,
    database: Database? = null,
    callTimeoutMillis: Long? = null,
    stateKind: SourceStateKind = SourceStateKind.BOOK,
): String {
    val (cleanUrl, options) = splitUrlOptions(url)
    val db = database ?: this.database
    val mergedOptions = if (db != null && !sourceId.isNullOrBlank()) {
        val headers = mutableMapOf<String, String>()
        val state = db.getSourceLoginState(sourceId, stateKind)
        state?.loginHeader?.takeIf { it.isNotBlank() }?.let { h ->
            runCatching {
                val elem = Json.parseToJsonElement(h)
                if (elem is JsonObject) {
                    elem.entries.filter { it.value is JsonPrimitive }.forEach {
                        headers[it.key] = (it.value as JsonPrimitive).contentOrNull ?: ""
                    }
                }
            }
        }
        val cookie = db.getSourceCookie(sourceId, cleanUrl, stateKind)
        if (!cookie.isNullOrBlank()) {
            headers["Cookie"] = cookie
        }
        mergeOptions(headers, options)
    } else {
        options
    }
    return fetchUrl(cleanUrl, mergedOptions, null, sourceId, db, callTimeoutMillis, stateKind)
}


internal fun RuleRunner.mergeOptions(sourceHeaders: Map<String, String>, options: UrlOptions?): UrlOptions {
    if (sourceHeaders.isEmpty()) return options ?: UrlOptions()
    val combined = sourceHeaders.toMutableMap()
    options?.headers?.let { combined.putAll(it) }
    return (options ?: UrlOptions()).copy(headers = combined)
}

internal data class UrlOptions(
    val method: String = "GET",
    val body: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val charset: Charset = Charsets.UTF_8,
    val charsetName: String? = null,
    val retry: Int? = null,
    val timeoutMillis: Long? = null,
    val useWebView: Boolean = false,
    val webJs: String = "",
    /** Android `ContentRule.sourceRegex`：WebView 嗅探资源地址用的正则。 */
    val sourceRegex: String = "",
    val bodyJs: String = "",
    val js: String = "",
    /**
     * Android `UrlOption.type`：非空时响应体是**原始字节的十六进制**
     * （`AnalyzeUrl.getStrResponseAwait` 的 `if (type != null)` 分支），聚合源靠它
     * 把 `data:` 载荷 / 上游响应转成 hex，再在规则里 `java.hexDecodeToString(result)` 解回文本。
     */
    val type: String? = null,
)

internal fun RuleRunner.splitUrlOptions(value: String): Pair<String, UrlOptions?> {
    val (url, optionsObject) = SourceUrlOptions.split(value)
    if (optionsObject == null) return url to null
    return url to UrlOptions(
        method = optionsObject.string("method")?.uppercase() ?: "GET",
        body = optionsObject.string("body"),
        headers = optionsObject.objectValue("headers")?.entries?.filter { it.value is JsonPrimitive }?.associate { it.key to ((it.value as JsonPrimitive).contentOrNull ?: "") } ?: emptyMap(),
        charset = optionsObject.string("charset")
            ?.takeUnless { it.equals("escape", ignoreCase = true) }
            ?.let { runCatching { Charset.forName(it) }.getOrDefault(Charsets.UTF_8) }
            ?: Charsets.UTF_8,
        charsetName = optionsObject.string("charset")?.takeIf { it.isNotBlank() },
        retry = optionsObject.string("retry")?.toIntOrNull(),
        useWebView = optionsObject.flag("webView") == true,
        webJs = optionsObject.string("webJs") ?: "",
        sourceRegex = optionsObject.string("sourceRegex") ?: "",
        bodyJs = optionsObject.string("bodyJs") ?: "",
        js = optionsObject.string("js") ?: "",
        type = optionsObject.string("type")?.takeIf { it.isNotBlank() },
    )
}

/** Android `HexUtil.encodeHexStr`：小写十六进制、无分隔符。 */
internal fun RuleRunner.hexEncodeBytes(bytes: ByteArray): String =
    bytes.joinToString("") { "%02x".format(it) }


internal fun RuleRunner.parseUri(url: String): URI {
    val trimmed = url.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        throw RuleExecutionException("URL 格式无效或包含未解析变量: $url")
    }
    // Legado 书源普遍把未转义的 JSON（含 { } " 等）直接拼进 query，Android 端 OkHttp 会自动编码，
    // 而 java.net.URI 严格按 RFC 3986 拒绝。这里先按原样解析，失败再对非法字符做百分号编码。
    runCatching { URI(trimmed) }.getOrNull()?.let { return it }
    val encoded = encodeIllegalUrlChars(trimmed)
    return runCatching { URI(encoded) }.getOrElse {
        throw RuleExecutionException("URL 解析失败: $url (${it.message})")
    }
}

internal fun RuleRunner.fetchUrl(
    url: String,
    options: UrlOptions?,
    keyword: String?,
    sourceId: String? = null,
    database: Database? = null,
    callTimeoutMillis: Long? = null,
    stateKind: SourceStateKind = SourceStateKind.BOOK,
): String = fetchResponse(
    url,
    keyword = keyword,
    sourceId = sourceId,
    options = options,
    database = database,
    callTimeoutMillis = callTimeoutMillis,
    stateKind = stateKind,
).body

/**
 * Android AnalyzeUrl/WebBook 兼容抓取：模板渲染、选项对象、每跳 Cookie 合并、
 * 301/302/303 转 GET、307/308 保留方法与请求体、有界解码（BOM/声明字符集/HTML meta 嗅探）。
 * 返回 [FetchedResponse]，保留 status/headers/最终 URL 供登录检查与后续 Chromium 通道复用。
 */
internal fun RuleRunner.fetchResponse(
    url: String,
    keyword: String? = null,
    page: Int? = null,
    sourceId: String? = null,
    source: JsonObject? = null,
    book: BookContext? = null,
    options: UrlOptions? = null,
    database: Database? = null,
    callTimeoutMillis: Long? = null,
    firstResponseOnly: Boolean = false,
    hostnamePolicy: SourceHostnamePolicy = SourceHostnamePolicy.ANDROID_OKHTTP,
    /**
     * Android `AnalyzeUrl.getStrResponseAwait(jsStr, sourceRegex)` 的两个规则级参数：
     * URL 选项里没有对应值时用它们兜底（Android 是 `webJs ?: jsStr`）。
     */
    webJsOverride: String? = null,
    sourceRegexOverride: String? = null,
    /**
     * Android `AnalyzeUrl.getStrResponseAwait` 走的是表单编码 POST；`java.post`
     * （`JsExtensions.post`）改用 OkHttp 的 `postJson`，不做表单编码。false 时按
     * Android `postJson` 语义处理 body 与 Content-Type。
     */
    formEncodeBody: Boolean = true,
    stateKind: SourceStateKind = inferStateKind(source),
): FetchedResponse {
    SearchCancellation.ensureActive()
    val (cleanUrl, parsedOptions) = if (options != null) url to options else splitUrlOptions(url)
    val jsOptions = if (callTimeoutMillis != null) {
        (parsedOptions ?: UrlOptions()).copy(timeoutMillis = callTimeoutMillis)
    } else {
        parsedOptions
    }
    val db = database ?: this.database
    val execContext = source?.let { sourceContext(it, sourceId, book, stateKind) }
    val effectiveOptions = if (source != null) {
        mergeOptions(
            parseSourceHeaders(
                source = source,
                sourceUrl = sourceId,
                stateKind = stateKind,
                hasLoginHeader = stateKind != SourceStateKind.RSS,
                execContext = execContext,
            ),
            jsOptions,
        )
    } else jsOptions ?: UrlOptions()
    // Android AnalyzeUrl：`javaScript = webJs ?: jsStr`（URL 选项优先，规则字段兜底），
    // 但**是否走 WebView 只由 URL 选项 useWebView 决定**——规则里的 webJs 不能自己开启浏览器通道，
    // 否则「规则带 webJs、但请求并不需要浏览器」的书源会被迫走 Chromium。
    val browserWebJs = effectiveOptions.webJs.ifBlank { webJsOverride.orEmpty() }
    val browserSourceRegex = effectiveOptions.sourceRegex.ifBlank { sourceRegexOverride.orEmpty() }
    val requestTimeout = effectiveCallTimeout(effectiveOptions)
    val sourceCookieJarEnabled = source?.let { parsedSource ->
        (parsedSource["enabledCookieJar"] as? JsonPrimitive)?.let { value ->
            if (value.isString) value.content.lowercase() != "false" else value.content == "true"
        }
    }
    val saveAutomaticCookies = source == null ||
        (if (stateKind == SourceStateKind.RSS) sourceCookieJarEnabled != false else sourceCookieJarEnabled == true)
    val hexTypedRequest = effectiveOptions.type != null
    dataUrlPayload(cleanUrl)?.let { payload ->
        // Android `getStrResponseAwait` 的 `type != null` 分支：`StrResponse(url, HexUtil.encodeHexStr(bytes))`。
        val body = if (hexTypedRequest) hexEncodeBytes(payload.toByteArray(Charsets.UTF_8)) else payload
        return FetchedResponse(cleanUrl, body, 200, emptyMap())
    }
    var requestUrl = renderTemplate(cleanUrl, keyword, page, cleanUrl, execContext)
    val bodyJsBaseUrl = if (
        requestUrl.startsWith("http://", ignoreCase = true) ||
        requestUrl.startsWith("https://", ignoreCase = true)
    ) {
        requestUrl.indexOf('/', 9).takeIf { it >= 0 }?.let { requestUrl.substring(0, it) } ?: requestUrl
    } else {
        requestUrl
    }
    if (effectiveOptions.js.isNotBlank()) {
        requestUrl = jsSandbox.eval(effectiveOptions.js, mapOf("baseUrl" to cleanUrl, "key" to keyword, "page" to page, "result" to requestUrl), execContext)
            ?.trim()?.takeUnless { it.isBlank() }
            ?: throw RuleExecutionException("URL 选项 js 计算失败：${execContext?.lastError ?: "脚本无返回值"}")
    }
    var method = effectiveOptions.method.ifBlank { "GET" }.uppercase()
    if (method !in listOf("GET", "POST", "HEAD")) throw RuleExecutionException("不支持的请求方法: $method")
    var requestBody: String? = effectiveOptions.body?.let {
        renderTemplate(
            it,
            keyword,
            page,
            requestUrl,
            execContext,
            requestUrl,
            encodeKeyword = false,
            replacePageAlternatives = false,
        )
    }
    val formContentTypeSupplied = effectiveOptions.headers.entries.any {
        it.key.equals("Content-Type", ignoreCase = true) && it.value.isNotEmpty()
    }
    val postPlan = planPostBody(
        method = method,
        body = requestBody,
        charset = effectiveOptions.charset,
        charsetName = effectiveOptions.charsetName,
        contentTypeSupplied = formContentTypeSupplied,
        formEncodeBody = formEncodeBody,
    )
    requestBody = postPlan.body
    val defaultPostContentType = postPlan.defaultContentType
    if (!hexTypedRequest && effectiveOptions.useWebView) {
        val runtime = browserRuntime ?: throw RuleExecutionException("该书源需要浏览器环境，但服务端浏览器运行时未启用")
        val browserResult = runtime.webViewSnapshot(
            sourceId = sourceId ?: requestUrl,
            url = requestUrl,
            js = browserWebJs.ifBlank { null },
            headers = effectiveOptions.headers,
            sourceRegex = browserSourceRegex.takeIf { it.isNotBlank() },
        )
        return FetchedResponse(browserResult.url, browserResult.body, browserResult.status, browserResult.headers)
    }
    applyConcurrentRateLimit(source, sourceId?.let { "${stateKind.name}:$it" })
    var current = parseUri(requestUrl)
    var redirects = 0
    val retryCount = effectiveOptions.retry ?: 0
    if (retryCount < 0) throw RuleExecutionException("retry 不能为负数")
    while (true) {
        validateTarget(current)
        val headers = LinkedHashMap<String, List<String>>()
        effectiveOptions.headers.forEach { (name, value) -> if (value.isNotBlank()) headers[name] = listOf(value) }
        val jarCookie = db?.getSourceCookie(sourceId.orEmpty(), current.toString(), stateKind)
        val explicitCookie = effectiveOptions.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
        val cookies = listOfNotNull(explicitCookie, jarCookie).filter { it.isNotBlank() }.distinct()
        if (cookies.isNotEmpty()) headers["Cookie"] = cookies
        defaultPostContentType?.let { contentType ->
            headers["Content-Type"] = listOf(contentType)
        }
        lateinit var response: SourceHttpResponse
        var statusAttempt = 0
        while (true) {
            response = try {
                sendOnce(
                    buildRequest(current, method, headers, requestBody, effectiveOptions),
                    retainRedirectBody = firstResponseOnly,
                    hostnamePolicy = hostnamePolicy,
                )
            } catch (error: java.io.IOException) {
                SearchCancellation.ensureActive()
                val hasLoginCheckJs =
                    (source?.get("loginCheckJs") as? JsonPrimitive)?.contentOrNull?.trim()?.isNotEmpty() == true
                if (hasLoginCheckJs) {
                    checkSourceLogin(
                        source,
                        FetchedResponse(
                            url = current.toString(),
                            body = error.message.orEmpty(),
                            status = 500,
                            headers = emptyMap(),
                        ),
                        execContext,
                        error.message ?: "请求失败",
                    )?.let { return it }
                }
                throw error
            }
            val isRetryableStatus = response.status !in 200..299 && response.status !in 300..399
            if (isRetryableStatus && statusAttempt < retryCount) {
                statusAttempt++
                continue
            }
            break
        }
        val contentType = response.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value?.joinToString(", ").orEmpty()
        val contentEncoding = response.headers.entries.firstOrNull { it.key.equals("content-encoding", true) }?.value?.joinToString(", ").orEmpty()
        val decompressedBytes = decompressBody(response.bytes, contentEncoding)
        val charset = resolveCharset(decompressedBytes, contentType)
        // Android 的 `type != null` 分支先返回：body 是**未解码字节的小写十六进制**
        // （`HexUtil.encodeHexStr`），不套 charset、XML 前缀与 bodyJs。
        val body = if (hexTypedRequest) {
            hexEncodeBytes(decompressedBytes)
        } else {
            decompressedBytes.toString(sourceResponseCharset(charset))
        }
        if (firstResponseOnly) {
            val setCookies = response.headers.filterKeys { it.equals("set-cookie", true) }.values.flatten()
            if (setCookies.isNotEmpty() && db != null && !sourceId.isNullOrBlank() && saveAutomaticCookies) {
                setCookies.forEach { db.setSourceCookieFromSetCookie(sourceId, current.toString(), it, stateKind) }
            }
            return FetchedResponse(response.finalUrl.toString(), body, response.status, response.headers)
        }
        val responseContentTypeRegex = Regex("""(application|text)/\w*\+?xml.*""")
        val responseString = when {
            hexTypedRequest -> body
            response.status in 300..399 -> body
            contentType.matches(responseContentTypeRegex) && !body.trim().startsWith("<?xml", true) -> {
                """<?xml version="1.0"?>""" + body
            }
            effectiveOptions.bodyJs.isNotBlank() -> {
                val transformed = jsSandbox.evalBodyJsCompletion(
                    effectiveOptions.bodyJs,
                    mapOf("baseUrl" to bodyJsBaseUrl, "key" to keyword, "page" to page, "result" to body),
                    execContext,
                )
                if (execContext?.lastError != null || (execContext == null && jsSandbox.lastError != null)) {
                    throw RuleExecutionException("bodyJs 计算失败：${execContext?.lastError ?: jsSandbox.lastError ?: "脚本无返回值"}")
                }
                if (transformed == null || transformed == Context.getUndefinedValue()) "null" else transformed.toString()
            }
            else -> body
        }
        val fetched = checkSourceLogin(
            source,
            FetchedResponse(
                response.finalUrl.toString(),
                responseString,
                response.status,
                response.headers,
            ),
            execContext,
            "上游返回 HTTP ${response.status}",
        ) ?: continue
        if (fetched.raw != null) return fetched
        val setCookies = response.headers.filterKeys { it.equals("set-cookie", true) }.values.flatten()
        if (setCookies.isNotEmpty() && db != null && !sourceId.isNullOrBlank() && saveAutomaticCookies) {
            setCookies.forEach { db.setSourceCookieFromSetCookie(sourceId, current.toString(), it) }
        }
        if (response.status in 300..399) {
            val location = response.headers.entries.firstOrNull { it.key.equals("location", true) }?.value?.firstOrNull()
                ?: throw RuleExecutionException("重定向缺少 Location")
            redirects++
            if (redirects > MAX_REDIRECTS) throw RuleExecutionException("重定向次数超过限制")
            if (response.status == 301 || response.status == 302 || response.status == 303) {
                method = "GET"
                requestBody = null
            }
            current = current.resolve(location)
            continue
        }
        return fetched
    }
}

/**
 * 二进制抓取：Android `AnalyzeUrl.getByteArray()` / `JsExtensions.downloadFile` 的等价物。
 *
 * 与 [fetchResponse] 共用 URL 选项、模板渲染、Cookie jar、重定向与重试语义，
 * 唯一区别是**不做字符集解码**（压缩包、字体、图片必须拿到原始字节）。
 */
internal fun RuleRunner.fetchBytes(
    url: String,
    keyword: String? = null,
    page: Int? = null,
    sourceId: String? = null,
    source: JsonObject? = null,
    book: BookContext? = null,
    options: UrlOptions? = null,
    database: Database? = null,
    callTimeoutMillis: Long? = null,
    hostnamePolicy: SourceHostnamePolicy = SourceHostnamePolicy.ANDROID_OKHTTP,
    stateKind: SourceStateKind = inferStateKind(source),
): ByteArray {
    SearchCancellation.ensureActive()
    val (cleanUrl, parsedOptions) = if (options != null) url to options else splitUrlOptions(url)
    val jsOptions = if (callTimeoutMillis != null) {
        (parsedOptions ?: UrlOptions()).copy(timeoutMillis = callTimeoutMillis)
    } else {
        parsedOptions
    }
    val db = database ?: this.database
    val execContext = source?.let { sourceContext(it, sourceId, book, stateKind) }
    val effectiveOptions = if (source != null) {
        mergeOptions(
            parseSourceHeaders(
                source = source,
                sourceUrl = sourceId,
                stateKind = stateKind,
                hasLoginHeader = stateKind != SourceStateKind.RSS,
                execContext = execContext,
            ),
            jsOptions,
        )
    } else jsOptions ?: UrlOptions()
    dataUrlPayload(cleanUrl)?.let { payload -> return payload.toByteArray(Charsets.UTF_8) }
    var requestUrl = renderTemplate(cleanUrl, keyword, page, cleanUrl, execContext)
    if (effectiveOptions.js.isNotBlank()) {
        requestUrl = jsSandbox.eval(
            effectiveOptions.js,
            mapOf("baseUrl" to cleanUrl, "key" to keyword, "page" to page, "result" to requestUrl),
            execContext,
        )?.trim()?.takeUnless { it.isBlank() }
            ?: throw RuleExecutionException("URL 选项 js 计算失败：${execContext?.lastError ?: "脚本无返回值"}")
    }
    var method = effectiveOptions.method.ifBlank { "GET" }.uppercase()
    if (method !in listOf("GET", "POST", "HEAD")) throw RuleExecutionException("不支持的请求方法: $method")
    var requestBody: String? = effectiveOptions.body?.let {
        renderTemplate(it, keyword, page, cleanUrl, execContext, keywordCharset = effectiveOptions.charset)
    }
    val formContentTypeSupplied = effectiveOptions.headers.entries.any {
        it.key.equals("Content-Type", ignoreCase = true) && it.value.isNotEmpty()
    }
    // 与 [fetchResponse] 同一套 Android POST 语义（表单编码 + Content-Type 兜底）。
    val postPlan = planPostBody(
        method = method,
        body = requestBody,
        charset = effectiveOptions.charset,
        charsetName = effectiveOptions.charsetName,
        contentTypeSupplied = formContentTypeSupplied,
        formEncodeBody = true,
    )
    requestBody = postPlan.body
    val defaultPostContentType = postPlan.defaultContentType
    applyConcurrentRateLimit(source, sourceId?.let { "${stateKind.name}:$it" })
    var current = parseUri(requestUrl)
    var redirects = 0
    val retryCount = effectiveOptions.retry ?: 0
    if (retryCount < 0) throw RuleExecutionException("retry 不能为负数")
    while (true) {
        validateTarget(current)
        val headers = LinkedHashMap<String, List<String>>()
        effectiveOptions.headers.forEach { (name, value) -> if (value.isNotBlank()) headers[name] = listOf(value) }
        val jarCookie = db?.getSourceCookie(sourceId.orEmpty(), current.toString(), stateKind)
        val explicitCookie = effectiveOptions.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
        val cookies = listOfNotNull(explicitCookie, jarCookie).filter { it.isNotBlank() }.distinct()
        if (cookies.isNotEmpty()) headers["Cookie"] = cookies
        defaultPostContentType?.let { contentType ->
            headers["Content-Type"] = listOf(contentType)
        }
        var response: SourceHttpResponse
        var statusAttempt = 0
        while (true) {
            response = sendOnce(buildRequest(current, method, headers, requestBody, effectiveOptions), hostnamePolicy = hostnamePolicy)
            if (response.status !in 200..299 && response.status !in 300..399 && statusAttempt < retryCount) {
                statusAttempt++
                continue
            }
            break
        }
        val contentEncoding = response.headers.entries
            .firstOrNull { it.key.equals("content-encoding", true) }?.value?.joinToString(", ").orEmpty()
        val bytes = decompressBody(response.bytes, contentEncoding)
        require(bytes.size <= MAX_BINARY_BYTES) { "上游响应超过二进制抓取上限 32 MiB" }
        val setCookies = response.headers.filterKeys { it.equals("set-cookie", true) }.values.flatten()
        if (setCookies.isNotEmpty() && db != null && !sourceId.isNullOrBlank()) {
            setCookies.forEach { db.setSourceCookieFromSetCookie(sourceId, current.toString(), it, stateKind) }
        }
        if (response.status in 300..399) {
            val location = response.headers.entries.firstOrNull { it.key.equals("location", true) }?.value?.firstOrNull()
                ?: throw RuleExecutionException("重定向缺少 Location")
            redirects++
            if (redirects > MAX_REDIRECTS) throw RuleExecutionException("重定向次数超过限制")
            if (response.status == 301 || response.status == 302 || response.status == 303) {
                method = "GET"
                requestBody = null
            }
            current = current.resolve(location)
            continue
        }
        return bytes
    }
}

/**
 * Android `AnalyzeUrl.getStrResponseAwait` 的并发率闸门：按书源 `concurrentRate`
 * 在发请求前排队。key 用书源地址（Android 用 `source.getKey()`），拿不到书源定义时不过闸。
 */
internal fun RuleRunner.applyConcurrentRateLimit(source: JsonObject?, sourceId: String?) {
    val key = source?.string("bookSourceUrl")?.takeIf { it.isNotBlank() } ?: sourceId?.takeIf { it.isNotBlank() } ?: return
    SourceRateLimiter.acquire(key, source?.string("concurrentRate"))
}

internal fun RuleRunner.sendOnce(
    request: Request,
    retainRedirectBody: Boolean = false,
    hostnamePolicy: SourceHostnamePolicy = SourceHostnamePolicy.ANDROID_OKHTTP,
): SourceHttpResponse {
    val baseClient = when (hostnamePolicy) {
        SourceHostnamePolicy.ANDROID_OKHTTP -> client
        SourceHostnamePolicy.ANDROID_JSOUP -> jsoupClient
    }
    val callTimeout = request.tag(SourceCallTimeout::class.java)?.timeout
    val sourceClient = baseClient.newBuilder()
        .callTimeout(callTimeout?.toMillis() ?: 0L, TimeUnit.MILLISECONDS)
        .build()
    val call = sourceClient.newCall(request)
    return SearchCancellation.withCall(call) {
        call.execute().use { response ->
            val status = response.code
            val allHeaders = response.headers.toMultimap()
            val finalUrl = response.request.url.toUri()
            val bytes = if (status in 300..399 && !retainRedirectBody) ByteArray(0)
                else response.body.byteStream().use(::readLimited)
            SourceHttpResponse(status, allHeaders, bytes, finalUrl)
        }
    }
}

internal fun RuleRunner.checkSourceLogin(
    source: JsonObject?,
    response: FetchedResponse,
    context: JsExecutionContext?,
    fallbackError: String,
): FetchedResponse? {
    if (source == null) {
        return response
    }
    val result = responseLogin.prepare(
        source.toString(),
        JsHttpResponse(response.url, response.body, response.status, fallbackError, response.headers, response.raw),
        context,
    )
    val checked = result.response ?: throw RuleExecutionException(result.error ?: fallbackError)
    return FetchedResponse(checked.url, checked.body ?: "", checked.code, checked.headers)
}

internal fun RuleRunner.buildRequest(
    target: URI,
    method: String,
    headers: Map<String, List<String>>,
    body: String?,
    options: UrlOptions,
): Request {
    validateTarget(target)
    val requestTimeout = effectiveCallTimeout(options)
    val builder = Request.Builder()
        .url(target.toURL())
        .tag(SourceCallTimeout::class.java, SourceCallTimeout(requestTimeout))
    var hasUserAgent = false
    var hasAcceptEncoding = false
    var hasKeepAlive = false
    var hasConnection = false
    var hasCacheControl = false
    var contentType: MediaType? = null
    headers.forEach { (name, values) ->
        val value = values.lastOrNull()?.takeIf { it.isNotBlank() } ?: return@forEach
        builder.header(name, value)
        when (name.lowercase()) {
            "user-agent" -> hasUserAgent = true
            "accept-encoding" -> hasAcceptEncoding = true
            "keep-alive" -> hasKeepAlive = true
            "connection" -> hasConnection = true
            "cache-control" -> hasCacheControl = true
            "content-type" -> contentType = value.toMediaTypeOrNull()
        }
    }
    // Android BaseSource.getHeaderMap 默认 UA；HTTP 头仅 set 一项，绝不追加 LegadoServer/0.1。
    if (!hasUserAgent) builder.header("User-Agent", DEFAULT_USER_AGENT)
    if (!hasAcceptEncoding) builder.header("Accept-Encoding", "gzip, deflate")
    // Android okHttpClient 拦截器固定补上的连接头。
    if (!hasKeepAlive) builder.header("Keep-Alive", "300")
    if (!hasConnection) builder.header("Connection", "Keep-Alive")
    if (!hasCacheControl) builder.header("Cache-Control", "no-cache")
    val normalizedMethod = method.ifBlank { "GET" }.uppercase()
    if (normalizedMethod == "POST") {
        val bytes = (body ?: "").toByteArray(options.charset)
        builder.method(normalizedMethod, bytes.toRequestBody(contentType, 0, bytes.size))
    } else {
        builder.method(normalizedMethod, null)
    }
    return builder.build()
}

internal fun RuleRunner.effectiveCallTimeout(options: UrlOptions): Duration? {
    val timeoutMillis = options.timeoutMillis
    require(timeoutMillis == null || timeoutMillis >= 0) { "callTimeout 不能为负数" }
    return when {
        timeoutMillis == null -> Duration.ofSeconds(60)
        timeoutMillis == 0L -> null
        else -> Duration.ofMillis(timeoutMillis)
    }
}

internal fun RuleRunner.decompressBody(bytes: ByteArray, contentEncoding: String): ByteArray {
    val encoding = contentEncoding.lowercase()
    return when {
        encoding.contains("gzip") -> GZIPInputStream(bytes.inputStream()).use(::readBounded)
        encoding.contains("deflate") -> InflaterInputStream(bytes.inputStream()).use(::readBounded)
        else -> bytes
    }
}

/** 解压后的 body 同样受本地资源护栏限制，防止解压炸弹绕过 wire 边界。 */
internal fun RuleRunner.readBounded(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= MAX_BODY_BYTES) { "上游响应超过本地资源上限 4 MiB" }
        output.write(buffer, 0, count)
    }
}

/** 字符集顺序：BOM → 源声明 charset → Content-Type → HTML meta 嗅探 → UTF-8。 */
/**
 * Android `ResponseBody.text()`（`help/http/OkHttpUtils.kt:79`）的响应解码顺序：
 *
 * 1. `encode` 参数**始终为 null** —— URL 选项里的 `charset` 只参与请求的
 *    query/form 编码（`AnalyzeUrl.kt:295/299` 的 `analyzeFields`/`analyzeQuery`），
 *    不参与响应解码。此前服务端让选项 charset 优先，遇到「声明 `charset: gbk`
 *    但站点实际是 UTF-8」的书源会整页乱码 ⇒ 列表规则取不到任何条目；
 * 2. `Content-Type` 里的 charset；
 * 3. `EncodingDetect.getHtmlEncode(bytes)`：先看 `<head>` 里的
 *    `<meta charset>` / `http-equiv=Content-Type` 的 `content`；
 * 4. 都没有时 Android 走 icu4j 统计探测（`CharsetDetector`）。服务端没有该依赖，
 *    退化为「UTF-8 合法性判定，不合法按 GBK 处理」，覆盖中文站点主流情形。
 */
internal fun RuleRunner.resolveCharset(bytes: ByteArray, contentType: String): Charset {
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) return Charsets.UTF_8
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return Charsets.UTF_16BE
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return Charsets.UTF_16LE
    Regex("charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE).find(contentType)
        ?.groupValues?.get(1)
        ?.let { declared -> runCatching { Charset.forName(declared) }.getOrNull() }
        ?.let { return it }
    detectHtmlCharset(bytes)?.let { return it }
    return if (isValidUtf8(bytes)) Charsets.UTF_8 else GBK_RESPONSE_CHARSET
}

/** Android `EncodingDetect.getHtmlEncode` 的 `<head>` meta 扫描（统计探测前的一步）。 */
internal fun RuleRunner.detectHtmlCharset(bytes: ByteArray): Charset? = runCatching {
    val window = String(bytes, 0, minOf(bytes.size, HTML_CHARSET_SCAN_BYTES), Charsets.ISO_8859_1)
    val headStart = window.indexOf("<head", ignoreCase = true)
    val headEnd = if (headStart >= 0) window.indexOf("</head", headStart, ignoreCase = true) else -1
    val head = if (headStart >= 0 && headEnd > headStart) {
        window.substring(headStart, minOf(window.length, headEnd + "</head".length))
    } else {
        window
    }
    Jsoup.parseBodyFragment(head).select("meta").firstNotNullOfOrNull { metaTag ->
        metaTag.attr("charset").trim().takeIf { it.isNotEmpty() }
            ?: metaTag.attr("content").takeIf { metaTag.attr("http-equiv").equals("content-type", true) }
                ?.let { content ->
                    val index = content.indexOf("charset=", ignoreCase = true)
                    (if (index >= 0) content.substring(index + "charset=".length) else content.substringAfter(';'))
                        .trim()
                        .trim('"', '\'')
                        .takeIf { it.isNotEmpty() }
                }
    }?.let { name -> runCatching { Charset.forName(name) }.getOrNull() }
}.getOrNull()

/** 统计探测的退化实现：合法 UTF-8 才算 UTF-8，否则交给 GBK（Android 用 icu4j 探测）。 */
internal fun RuleRunner.isValidUtf8(bytes: ByteArray): Boolean = runCatching {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
    true
}.getOrDefault(false)

internal fun RuleRunner.sourceResponseCharset(charset: Charset): Charset =
    if (charset.name() == "GBK") SOURCE_GBK_RESPONSE_CHARSET else charset

internal fun RuleRunner.readLimited(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= MAX_BODY_BYTES) { "上游响应超过本地资源上限 4 MiB" }
        output.write(buffer, 0, count)
    }
}

internal fun RuleRunner.validateTarget(uri: URI) {
    SearchCancellation.ensureActive()
    try {
        NetworkSecurity.resolveAndValidateSafeHttpTarget(uri, "书源")
    } catch (e: IllegalArgumentException) {
        throw RuleExecutionException(e.message ?: "拒绝访问内网或本机地址")
    }
}

/**
 * Android AnalyzeUrl 兼容模板渲染：内嵌 JS（{{js}}/<js>）→ 关键字占位 →
 * 页码备选 `<a,b,c>` → {{page}}/{{source.*}}/cookie 变量。
 */
internal fun RuleRunner.renderTemplate(
    template: String,
    keyword: String? = null,
    page: Int? = null,
    baseUrl: String,
    execContext: JsExecutionContext? = null,
    result: Any? = null,
    keywordCharset: Charset = Charsets.UTF_8,
    encodeKeyword: Boolean = true,
    replacePageAlternatives: Boolean = true,
): String = renderTemplatePlaceholders(
    renderTemplateExpressions(template, keyword, page, baseUrl, execContext, result),
    keyword = keyword,
    page = page,
    baseUrl = baseUrl,
    keywordCharset = keywordCharset,
    encodeKeyword = encodeKeyword,
    replacePageAlternatives = replacePageAlternatives,
)

/**
 * 模板的第一段：`{{...}}` 与 `<js></js>` 的 JS 求值。
 *
 * 单独拆出来是**顺序问题**，不是代码洁癖：Android `AnalyzeUrl.initUrl()` 的顺序是
 * `analyzeJs()` → `replaceKeyPageJs()`（先替换内嵌 `{{...}}`）→ `analyzeUrl()`（再用
 * `,{` 拆 URL 与 URL 选项）。二者必须同序 —— 模板里的 JS 参数自己就带逗号
 * （虫虫书屋 `java.post(url, body, {})`），先按逗号拆会把 JS 拦腰截断，剩下的半截既
 * 求不了值也解析不成 URL（旧实现报「URL 解析失败: …q={{JSON.parse…」）。
 */
internal fun RuleRunner.renderTemplateExpressions(
    template: String,
    keyword: String?,
    page: Int?,
    baseUrl: String,
    execContext: JsExecutionContext?,
    result: Any? = null,
): String {
    var rendered = template
    val bindings = templateBindings(keyword, page, baseUrl, result)
    rendered = Regex("\\{\\{(.*?)\\}\\}", RegexOption.DOT_MATCHES_ALL).replace(rendered) { match ->
        val code = match.groupValues[1].trim()
        // Android `AnalyzeUrl.replaceKeyPageJs`：`{{...}}` 一律当 JS 求值，`key`/`page`/
        // `baseUrl`/`source`/`cookie` 都是 evalJS 的绑定。只有后面会被**逐字替换**（关键字
        // 需要按 charset 编码）的那几个占位符必须保持原样：
        // `{{key}}`/`{{keyword}}`/`{{source.key}}` 交给 encodeKeywordValue，
        // `{{page}}` 交给下面的跳页替换，`{{source.bookSourceUrl}}` 交给末尾的 baseUrl 替换。
        val literalPlaceholder = code == "key" || code == "keyword" || code == "page" ||
            code == "source.key" || code == "source.bookSourceUrl"
        if (literalPlaceholder || execContext == null) match.value
        else jsSandbox.evalTemplateExpression(code, bindings, execContext) ?: match.value
    }
    rendered = Regex("<js>([\\s\\S]*?)</js>").replace(rendered) { match ->
        if (execContext == null) match.value
        else jsSandbox.eval(match.groupValues[1], bindings, execContext) ?: match.value
    }
    return rendered
}

/**
 * 模板的第二段：关键字占位 → 页码备选 `<a,b,c>` → `{{page}}`/`{{source.*}}`/cookie 变量。
 */
internal fun RuleRunner.renderTemplatePlaceholders(
    renderedTemplate: String,
    keyword: String?,
    page: Int?,
    baseUrl: String,
    keywordCharset: Charset = Charsets.UTF_8,
    encodeKeyword: Boolean = true,
    replacePageAlternatives: Boolean = true,
): String {
    var rendered = renderedTemplate
    val encodedKeyword = encodeKeywordValue(keyword, keywordCharset, encodeKeyword)
    rendered = rendered
        .replace("{{key}}", encodedKeyword)
        .replace("{{keyword}}", encodedKeyword)
        .replace("<key>", encodedKeyword)
        .replace("{{source.key}}", encodedKeyword)
    if (page != null && replacePageAlternatives) {
        rendered = Regex("<(.*?)>").replace(rendered) { match ->
            val choices = match.groupValues[1].split(",").map { it.trim() }
            if (choices.isEmpty()) match.value
            else choices.getOrElse(page - 1) { choices.last() }
        }
        rendered = Regex("\\{\\{\\s*page\\s*\\}\\}").replace(rendered, page.toString())
    }
    return rendered
        .replace("{{source.bookSourceUrl}}", baseUrl)
        .replace("{{cookie.removeCookie(source.key)}}", "")
}

internal fun RuleRunner.templateBindings(keyword: String?, page: Int?, baseUrl: String, result: Any?): Map<String, Any?> = buildMap {
    put("key", keyword ?: "")
    put("keyword", keyword ?: "")
    page?.let { put("page", it) }
    put("baseUrl", baseUrl)
    put("sourceId", baseUrl)
    result?.let { put("result", it) }
}

/**
 * 搜索关键字在 URL 模板里的编码。
 *
 * Android：`AnalyzeUrl.evalJS` 把 `key` 原样交给模板，真正的编码发生在
 * `analyzeQuery` 里 —— 若渲染后的 query **整体已符合 URL 编码规范**（字符都属于
 * `notNeedEncodingQuery` 或 `%xx`），`NetworkUtils.encodedQuery` 返回 true，
 * 整段 query 原样送出；否则用 RFC3986 编码器把它编码成 `%xx`。
 *
 * 服务端只替换关键字这一个占位符，因此等价判定为：
 * - 模板里关键字占位符本身已被百分号编码（源作者预先编码过）⇒ 原样保留，不做二次编码；
 * - 否则按 RFC3986 编码（空格必须是 `%20`，绝不能是 `URLEncoder` 的 `+`，
 *   否则编码后的关键字到上游会变成字面量 `+`）。
 */
internal fun RuleRunner.encodeKeywordValue(
    keyword: String?,
    charset: Charset,
    encodeKeyword: Boolean,
): String {
    if (keyword.isNullOrBlank()) return ""
    if (!encodeKeyword) return keyword
    return percentEncodeQueryValue(keyword, charset)
}

/**
 * Android `AnalyzeUrl.queryEncoder`（`RFC3986.UNRESERVED.orNew(PercentCodec.of(...))`）
 * 的等价实现：不在安全集里的字节一律 `%xx`，**空格编成 `%20`**（绝不是 `URLEncoder`
 * 的 `+`）。安全集本身包含 `%`，因此源作者预先写好的 `%E6%96%97` 不会被二次编码
 * —— 这正是 Android「已编码 query 原样透传」的实际效果。
 */
internal fun RuleRunner.percentEncodeQueryValue(value: String, charset: Charset): String {
    val output = StringBuilder()
    for (byte in value.toByteArray(charset)) {
        val code = byte.toInt() and 0xFF
        if (code < 128 && QUERY_ENCODE_SAFE_CHARS.get(code)) {
            output.append(code.toChar())
        } else {
            output.append('%')
            output.append(HEX_DIGITS[code ushr 4])
            output.append(HEX_DIGITS[code and 0x0F])
        }
    }
    return output.toString()
}


/**
 * Android `AnalyzeUrl` 的 POST body / Content-Type 决议。
 *
 * Android `getStrResponse()` 的 POST 分支是：
 * ```
 * if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) postForm(encodedForm ?: "")
 * else if (!contentType.isNullOrBlank()) post(body.toRequestBody(contentType.toMediaType()))
 * else postJson(body)
 * ```
 * 也就是：**没有显式 Content-Type 时，表单编码的 body 用 form-urlencoded，
 * 其余 body（JSON / XML / 纯文本）一律 `application/json`**。
 * 旧实现把「非 JSON/XML 的 body」也当作表单发出去，`encoding == "json"` 形式
 * 的 URL 选项请求因此被上游拒掉。
 *
 * @param contentTypeSupplied 源 header / URL 选项里已显式给出 Content-Type
 * @param formEncodeBody `AnalyzeUrl.getStrResponseAwait` 为 true；
 *   `java.post`（Jsoup `requestBody(body)`）为 false，不做表单编码
 */
internal fun RuleRunner.planPostBody(
    method: String,
    body: String?,
    charset: Charset,
    charsetName: String?,
    contentTypeSupplied: Boolean,
    formEncodeBody: Boolean,
): PostBodyPlan {
    if (!method.equals("POST", ignoreCase = true)) return PostBodyPlan(body, null)
    val wantsForm = formEncodeBody &&
        !contentTypeSupplied &&
        (body == null || body.isBlank() || (!body.isJsonLike() && !body.isXmlLike()))
    return PostBodyPlan(
        body = if (wantsForm) encodeForm(body.orEmpty(), charset, charsetName) else body,
        defaultContentType = when {
            contentTypeSupplied -> null
            wantsForm -> FORM_CONTENT_TYPE
            else -> JSON_CONTENT_TYPE
        },
    )
}

/**
 * POST body 决议结果：[body] 是最终要发出去的文本，
 * [defaultContentType] 非 null 表示请求头里需要补上的默认 Content-Type。
 */
internal data class PostBodyPlan(val body: String?, val defaultContentType: String?)


internal fun encodeForm(body: String, charset: Charset, charsetName: String?): String {
    val checkEncoded = charsetName.isNullOrBlank()
    val encodingCharset = when {
        checkEncoded -> Charsets.UTF_8
        charsetName.equals("escape", ignoreCase = true) -> null
        else -> charset
    }
    val output = StringBuilder()
    var position = 0
    while (position <= body.length) {
        if (output.isNotEmpty()) output.append('&')
        var ampersand = body.indexOf('&', position)
        if (ampersand == -1) ampersand = body.length
        val equals = body.indexOf('=', position)
        val key: String
        val value: String?
        if (equals == -1 || equals > ampersand) {
            key = body.substring(position, ampersand)
            value = null
        } else {
            key = body.substring(position, equals)
            value = body.substring(equals + 1, ampersand)
        }
        output.appendEncodedForm(key, checkEncoded, encodingCharset)
        if (value != null) {
            output.append('=')
            output.appendEncodedForm(value, checkEncoded, encodingCharset)
        }
        position = ampersand + 1
    }
    return output.toString()
}

private fun StringBuilder.appendEncodedForm(value: String, checkEncoded: Boolean, charset: Charset?) {
    when {
        checkEncoded && value.isAlreadyFormEncoded() -> append(value)
        charset == null -> append(escapeFormValue(value))
        else -> append(URLEncoder.encode(value, charset))
    }
}

/** 对照 Android `NetworkUtils.encodedForm` 的字符集判断。 */
private fun String.isAlreadyFormEncoded(): Boolean {
    var index = 0
    while (index < length) {
        val character = this[index]
        if (character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character in "*-._") {
            index++
            continue
        }
        if (character == '%' && index + 2 < length && this[index + 1].isHexDigit() && this[index + 2].isHexDigit()) {
            index += 3
            continue
        }
        return false
    }
    return true
}

internal fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** 对照 Android `EncoderUtils.escape`：非字母数字按 UTF-16 code unit 转为 `%xx`/`%uxxxx`。 */
private fun escapeFormValue(value: String): String = buildString {
    value.forEach { character ->
        val code = character.code
        if (code in 48..57 || code in 65..90 || code in 97..122) {
            append(character)
        } else {
            append(if (code < 16) "%0" else if (code < 256) "%" else "%u")
            append(code.toString(16))
        }
    }
}

