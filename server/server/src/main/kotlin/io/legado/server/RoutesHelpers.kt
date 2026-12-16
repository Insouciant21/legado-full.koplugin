package io.legado.server

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.http.content.streamProvider
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException


internal const val SEARCH_TIMEOUT_MS = 30_000L
internal const val CHAPTERS_TIMEOUT_MS = 120_000L

internal fun sourceSearchConcurrency(): Int = ANDROID_SEARCH_MAX_THREAD

private const val ANDROID_SEARCH_MAX_THREAD = 9

internal suspend fun <T, R> boundedConcurrentMap(values: List<T>, limit: Int, action: suspend (T) -> R): List<R> = coroutineScope {
    val semaphore = Semaphore(limit.coerceAtLeast(1))
    values.map { value -> async { semaphore.withPermit { action(value) } } }.awaitAll()
}

/** 图片 key = sha256 的十六进制（64 位）。非法 key 直接 404，绝不拿它去拼路径。 */

private val mangaImagesJson = Json { ignoreUnknownKeys = true }

/** 章节图片清单（有序上游 URL 数组）的序列化 —— **仅服务端可见**，绝不下发前端。 */
internal fun encodeMangaImageUrls(urls: List<String>): String =
    mangaImagesJson.encodeToString(ListSerializer(String.serializer()), urls)

internal fun decodeMangaImageUrls(json: String): List<String>? =
    runCatching { mangaImagesJson.decodeFromString(ListSerializer(String.serializer()), json) }.getOrNull()


internal suspend fun ApplicationCall.respondCatching(block: suspend () -> Any) {
    try { respond(block()) }
    catch (error: RuleExecutionException) { respond(HttpStatusCode.BadGateway, ApiError("source_execution_failed", error.message ?: "书源执行失败")) }
    catch (error: Exception) { respond(HttpStatusCode.BadGateway, ApiError("source_execution_failed", error.message ?: "书源执行失败")) }
}


internal fun tryFindCachedCover(coverCache: CoverCache, primaryUrl: String?, alternateSources: List<SearchResult>?, book: CoverBookRef? = null): CachedCover? {
    val candidates = buildList {
        primaryUrl?.takeIf { it.isNotBlank() }?.let { add(it) }
        alternateSources?.forEach { s ->
            s.coverUrl?.takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
        }
    }
    for (url in candidates) {
        val cached = coverCache.getIfCached(url, book)
        if (cached != null) return cached
    }
    return null
}

/**
 * 抓一张封面并按内容哈希落盘。
 *
 * 每个候选地址都按**它自己的书源**取 `coverDecodeJs`（候选源与本书源规则可能不同）：
 * 拿错规则去解一张没加密的图就是把好图解坏；解码器为空则完全不解密（Android `skipDecode`）。
 */
internal fun tryCacheCover(
    coverCache: CoverCache,
    primaryUrl: String?,
    alternateSources: List<SearchResult>?,
    book: CoverBookRef? = null,
    database: Database? = null,
    runner: RuleRunner? = null,
): CachedCover? {
    val candidates = buildList {
        primaryUrl?.takeIf { it.isNotBlank() }?.let { add(it to book?.sourceId) }
        alternateSources?.forEach { s ->
            s.coverUrl?.takeIf { it.isNotBlank() && it !in this.map { candidate -> candidate.first } }
                ?.let { add(it to s.sourceId) }
        }
    }
    for ((url, ownerSourceId) in candidates) {
        val decoder = ownerSourceId?.let { sourceId ->
            val record = database?.getSource(sourceId)
            if (record == null) null else runCatching { runner?.imageDecoder(record.json, isCover = true) }.getOrNull()
        }
        val cached = runCatching { coverCache.cache(url, book, emptyMap(), decoder) }.getOrNull()
        if (cached != null) return cached
    }
    return null
}

/**
 * 取一本书的详情（`POST /books/details` 与封面深度回源补抓**共用同一份逻辑**）。
 *
 * 返回 null 表示「取不到」——书源不存在，或本地书不在书架；
 * 书源侧的失败（[RuleExecutionException] 等）原样抛出，由调用方决定转成 HTTP 提示还是计入 failed。
 * **不要在这里把异常吞掉**：`/books/details` 依赖它把书源错误转成明确提示（`source_execution_failed`）。
 */
/**
 * 取一本书的目录 —— **阅读路径与后台缓存共用这一份**。
 *
 * 历史缺陷（2026-10-17 实测）：后台批量缓存过去直接 `runner.chapters(source, tocUrl)` 只试一次，
 * 而阅读路径 `/books/chapters` 在失败时会先 `details()` 拿到真正的 tocUrl 再重试。
 * 聚合源（`data:;base64,…` 的书号/书名）在书架里存的 `toc_url` 可能是一次性错误载荷，
 * 于是出现「**能读不能缓存**」：阅读器 200 拿到 462 章，缓存却 failed / 目录规则未提取到章节。
 *
 * 缓存优先级：有 distinct [tocUrlHint] 时只查 hint 缓存，避免旧 bookUrl 缓存截胡；
 * 无 hint 时查 [bookUrl] 及 `/toc` 变体。解析候选仍为 hint → bookUrl → details(bookUrl).tocUrl。
 * 命中后统一把目录写进 TOC 缓存，并返回章列表（空列表表示真的取不到）。
 */
/**
 * 换源时把旧书的阅读进度迁移到新书：按**章节下标**定位，越界时退化为**章节标题**匹配
 * （对齐 Android `BookHelp.getDurChapter` 的定位顺序）。
 *
 * 只有真的定位到章节才写进度 —— 宁可暂时没有进度，也不能留一个指向旧源的脏章节地址。
 * 目录取不到时抛错交给调用方兜底（调用方只记日志，不影响换源结果）。
 */
internal suspend fun adoptProgressOnSwitch(
    oldProgress: ReadingProgress,
    item: BookshelfItem,
    database: Database,
    runner: RuleRunner,
): BookshelfItem {
    val source = database.getSource(item.sourceId) ?: return item
    val context = database.bookContext(
        item.sourceId,
        item.bookUrl,
        BookContext(
            sourceId = item.sourceId,
            bookUrl = item.bookUrl,
            name = item.name,
            author = item.author,
            tocUrl = item.tocUrl,
            kind = item.bookKind,
            variables = mutableMapOf(),
        ),
    )
    val chapters = withContext(Dispatchers.IO) {
        resolveBookChapters(database, runner, item.sourceId, item.bookUrl, source.json, context, tocUrlHint = item.tocUrl)
    }
    if (chapters.isEmpty()) return item
    val byIndex = chapters.getOrNull(oldProgress.chapterIndex)
    val byTitle = oldProgress.chapterTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
        chapters.firstOrNull { chapter -> chapter.title.trim() == title }
    }
    val target = byIndex ?: byTitle ?: return item
    database.saveProgress(
        ReadingProgress(
            sourceId = item.sourceId,
            bookUrl = item.bookUrl,
            chapterUrl = target.url,
            chapterIndex = target.index,
            scrollPosition = oldProgress.scrollPosition,
            positionStarted = oldProgress.positionStarted,
            chapterTitle = target.title,
            positionMs = oldProgress.positionMs,
        ),
    )
    val catalogChapters = chapters.size
    return item.copy(
        chapterIndex = target.index,
        scrollPosition = oldProgress.scrollPosition,
        positionMs = oldProgress.positionMs ?: item.positionMs,
        catalogChapters = catalogChapters,
        isUnread = target.index == 0 && !oldProgress.positionStarted,
        isReading = target.index > 0 && target.index < catalogChapters - 1,
        isReadFinished = target.index >= catalogChapters - 1,
    )
}

internal suspend fun resolveBookChapters(
    database: Database,
    runner: RuleRunner,
    sourceId: String,
    bookUrl: String,
    sourceJson: String,
    bookContext: BookContext,
    tocUrlHint: String? = null,
    forceRefresh: Boolean = false,
): List<Chapter> {
    val tocUrlCacheHint = tocUrlHint?.takeIf { it.isNotBlank() && it != bookUrl }
    val callerContext = currentCoroutineContext()
    val cancellationCheck = { callerContext.ensureActive() }
    val cacheKeys = if (tocUrlCacheHint != null) {
        listOf(tocUrlCacheHint)
    } else {
        listOfNotNull(
            bookUrl,
            bookUrl.removeSuffix("/toc") + "/toc",
        )
    }
    if (!forceRefresh) {
        for (key in cacheKeys) {
            val cached = database.getTocCache(sourceId, key)
            if (!cached.isNullOrEmpty()) {
                callerContext.ensureActive()
                return database.applyIgnoredBookCacheChapters(sourceId, bookUrl, cached)
            }
        }
    }

    val hintRaw = tocUrlHint?.takeIf { it.isNotBlank() }
    // Android 的调用点（ReadBookViewModel:126、CacheBookService:112、MainViewModel:192 …）在
    // **book.tocUrl 为空**时一律先 `loadBookInfo(book)` 把 tocUrl 补出来再解析目录；只有详情规则
    // 也取不到 tocUrl 时才回退成详情页地址（BookInfo.kt:158）。少了这一步，「详情页上的最新章节块」
    // 会被当成完整目录：爱丽丝书屋实测只解析出 5 章，而真机同一本书是 647 章。
    // 已经带 tocUrl 的调用（前端、详情页流程）不受影响，仍按 hint → 书链顺序走。
    val preResolvedDetails = if (hintRaw == null) {
        try {
            runInterruptible(Dispatchers.IO) { runner.details(sourceJson, bookUrl, bookContext) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
    val candidates = listOfNotNull(
        hintRaw?.takeIf { it != bookUrl },
        preResolvedDetails?.tocUrl?.takeIf { it.isNotBlank() },
        bookUrl,
    ).distinct()
    for (url in candidates) {
        // 单次失败不抛出：继续试下一个候选（最后还有 details 回退），
        // 这样"某个 url 不可用"不会让整本书的缓存直接失败。
        val chapters = try {
            runInterruptible(Dispatchers.IO) {
                // 这是真正的网络取目录（缓存未命中/主动刷新），对齐 Android 刷新目录时
                // `runPerJs = true` 的语义：先执行 ruleToc.preUpdateJs 再解析列表。
                runner.chapters(sourceJson, url, bookContext, cancellationCheck, runPreUpdateJs = true)
            }.also { callerContext.ensureActive() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }.orEmpty()
        if (chapters.isNotEmpty()) {
            callerContext.ensureActive()
            val effectiveChapters = database.applyIgnoredBookCacheChapters(sourceId, bookUrl, chapters)
            // The shelf refresher commits the new TOC and queued cache work together.
            if (!forceRefresh) {
                database.saveTocCache(sourceId, url, effectiveChapters)
                callerContext.ensureActive()
                if (url != bookUrl) database.saveTocCache(sourceId, bookUrl, effectiveChapters)
            }
            return effectiveChapters
        }
    }

    callerContext.ensureActive()
    val details = preResolvedDetails
        ?: runInterruptible(Dispatchers.IO) { runner.details(sourceJson, bookUrl, bookContext) }
    callerContext.ensureActive()
    val toc = runInterruptible(Dispatchers.IO) {
        // 详情规则刚在本请求里解析完就顺势取目录：对齐 Android `getChapterListAwait(isFromBookInfo = true)`，
        // 这样 preUpdateJs 里的 `refreshTocUrl()` 只记日志跳过重解析（避免详情→目录自递归）。
        runner.chapters(
            sourceJson,
            details.tocUrl,
            bookContext,
            cancellationCheck,
            runPreUpdateJs = true,
            fromBookInfo = true,
        )
    }
    callerContext.ensureActive()
    if (toc.isNotEmpty()) {
        callerContext.ensureActive()
        val effectiveToc = database.applyIgnoredBookCacheChapters(sourceId, bookUrl, toc)
        if (!forceRefresh) {
            database.saveTocCache(sourceId, details.tocUrl, effectiveToc)
            callerContext.ensureActive()
            // `preUpdateJs` 的 `reGetBook()` 可能就地换掉书链，缓存与变量同时按当前地址保存。
            if (bookContext.bookUrl != bookUrl) {
                database.saveTocCache(sourceId, bookContext.bookUrl, effectiveToc)
                database.persistBookVariables(bookContext)
            }
            callerContext.ensureActive()
            database.saveTocCache(sourceId, bookUrl, effectiveToc)
        }
        return effectiveToc
    }
    return toc
}

internal fun fetchBookDetails(
    database: Database,
    runner: RuleRunner,
    sourceId: String,
    bookUrl: String,
    bookContext: BookContext? = null,
): BookDetails? {
    if (sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) {
        val shelf = database.listBookshelf().firstOrNull { it.sourceId == sourceId && it.bookUrl == bookUrl } ?: return null
        return BookDetails(
            sourceId = LocalBookParser.LOC_BOOK_SOURCE_ID,
            name = shelf.name,
            author = shelf.author,
            intro = null,
            coverUrl = shelf.coverKey?.let { "/api/covers/$it" },
            tocUrl = shelf.tocUrl,
            variables = database.getBookVariables(sourceId, bookUrl),
            bookKind = BookKind.LOCAL.wire,
        )
    }
    val source = database.getSource(sourceId) ?: return null
    // 详情规则也带书籍上下文：Legado 的 `getBookInfo(book)` 里 `book.getVariable(...)` 是常见写法
    // （音色/线路参数往往在详情步骤就参与拼 URL）。
    val book = bookContext ?: database.bookContext(sourceId, bookUrl)
    val details = runner.details(source.json, bookUrl, book)
    database.persistBookVariables(book)
    // 详情页必须吐出变量表：前端「编辑书籍信息」的变量栏据此回显，且**未入架的书**
    // （`saveBookVariables` 只更新已有书架行，写不进去）也要靠响应把变量带回给客户端，
    // 下一步目录/正文才能用 `@get:{...}` 读到详情步骤 `@put` 的值 —— Android 里这份
    // 变量本来就挂在内存中的 Book 对象上，服务端无状态，只能靠响应往返。
    return details.copy(variables = book.variables.toMap())
}

/**
 * 深度补抓的第一步：回书源取**新的**封面地址。
 *
 * [fetchDetails] 使用 [fetchBookDetails] 获取书源详情；
 * 任何失败（回源异常、书源没配封面规则、取到空值）都静默返回 null。
 */
internal fun resolveFreshCoverUrl(item: BookshelfItem, fetchDetails: (BookshelfItem) -> BookDetails?): String? =
    runCatching { fetchDetails(item)?.coverUrl }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 深度补抓的第二步：把新地址物化成服务端本地副本，并**同时**把 `cover_url` 更新成新地址。
 *
 * 注意这里走的是 [CoverCache.cache]——内置下载路径的魔数校验与 gzip 兜底解压都在它内部，
 * 不要绕过（历史踩坑：gzip 字节当 JPEG 落盘 ⇒ 接口 200 但 `<img>` 是裂图）。
 * 下载失败静默返回 null，由调用方计入 failed 并继续处理下一本。
 *
 * @param headers 书源自带的 `header` / `Cookie`（回源下载必须带上，否则防盗链 403）。
 */
internal fun materializeCover(
    database: Database,
    coverCache: CoverCache,
    item: BookshelfItem,
    url: String,
    headers: Map<String, String> = emptyMap(),
    decoder: ImageByteDecoder? = null,
): CachedCover? =
    runCatching {
        // 带着书籍身份去落盘：文件名就是 `书名 (书哈希).扩展名`（哈希与书目录同源）
        val identity = CoverBookRef(item.name, item.sourceId, item.bookUrl)
        coverCache.getIfCached(url, identity) ?: coverCache.cache(url, identity, headers, decoder)
    }.getOrNull()
        ?.takeIf { database.updateBookshelfCover(item.sourceId, item.bookUrl, it.key, it.contentType, coverUrl = url) }


internal fun jsonEvent(message: String): String = Json.encodeToString(message)

/**
 * 书架列表 + **按书型**的缓存进度。
 *
 * 背景：列表里的 `cacheState`/`cachedChapters` 过去只来自 `book_cache_status`（正文缓存表），
 * 而漫画/有声的缓存是**媒体预取**（图片 / 音频）⇒ 列表永远显示"0 章 / 重试离线缓存"，
 * 与目录抽屉里绿点在涨自相矛盾（用户反馈"书架弹窗里缓存不动"）。
 * 这里对 COMIC/AUDIO 用媒体口径覆盖：
 *   - 有在跑的预取任务 → `caching` + done/planned（列表进度条能动）
 *   - 否则按"整章就绪章数"给 `ready`/`idle`，且**不再透出正文缓存的错误**（那不是它们的缓存）
 * 小说保持原样（正文缓存）。
 */
internal fun bookshelfWithMediaCache(
    database: Database,
    mangaPrefetch: MangaPrefetchService?,
    audioPrefetch: AudioPrefetchService?,
): List<BookshelfItem> {
    val books = database.listBookshelf()
    if (books.isEmpty()) return books
    val mangaReady = database.readyMangaChapterCountsByBook()
    val audioReady = database.readyAudioChapterCountsByBook()
    val mangaRunning = mangaPrefetch?.status()?.filter { it.running }?.associateBy { "${it.sourceId}\u0000${it.bookUrl}" }.orEmpty()
    val audioRunning = audioPrefetch?.status()?.filter { it.running }?.associateBy { "${it.sourceId}\u0000${it.bookUrl}" }.orEmpty()

    return books.map { item ->
        val key = "${item.sourceId}\u0000${item.bookUrl}"
        when (BookKind.from(item.bookKind)) {
            BookKind.COMIC -> {
                val running = mangaRunning[key]
                val ready = mangaReady[key] ?: 0
                item.copy(
                    cachedChapters = running?.done ?: ready,
                    totalChapters = running?.planned?.takeIf { it > 0 } ?: item.totalChapters.coerceAtLeast(ready),
                    cacheState = when {
                        running != null -> "caching"
                        ready > 0 -> "ready"
                        else -> "idle"
                    },
                    // 正文缓存的错误对漫画没有意义，别在列表里报"重试离线缓存"
                    cacheError = null,
                )
            }
            BookKind.AUDIO -> {
                val running = audioRunning[key]
                val ready = audioReady[key] ?: 0
                item.copy(
                    cachedChapters = running?.done ?: ready,
                    totalChapters = running?.planned?.takeIf { it > 0 } ?: item.totalChapters.coerceAtLeast(ready),
                    cacheState = when {
                        running != null -> "caching"
                        ready > 0 -> "ready"
                        else -> "idle"
                    },
                    cacheError = null,
                )
            }
            BookKind.NOVEL -> item
            // 本地书（issue #66）：缓存进度就是导入时落库的正文行数（`book_cache_status` 已是 ready），
            // 列表原样透出即可 —— 这是 `when` 的表达式分支，漏写会直接编译不过。
            BookKind.LOCAL -> item
        }
    }
}
