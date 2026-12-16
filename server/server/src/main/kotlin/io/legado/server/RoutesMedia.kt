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


private val MANGA_IMAGE_KEY_PATTERN = Regex("[0-9a-f]{64}")
/**
 * 音频 key 只接受 64 位小写十六进制。
 *
 * 与图片同样必须**先校验再落到 `Path.resolve`**：AGENTS.md 铁律——`Path.resolve()` 对非法字符
 * （换行、`..`、绝对路径…）会**抛异常**，而不是返回一个不存在的路径。
 */
private val AUDIO_KEY_PATTERN = Regex("[0-9a-f]{64}")

internal fun Route.registerMediaRoutes(ctx: ApiRouteContext) {
    val database = ctx.database
    val auth = ctx.auth
    val runner = ctx.runner
    val imageCache = ctx.imageCache
    val mangaImageFetcher = ctx.mangaImageFetcher
    val mangaPrefetch = ctx.mangaPrefetch
    val audioCache = ctx.audioCache
    val audioFetcher = ctx.audioFetcher
    val audioPrefetch = ctx.audioPrefetch
    val illustrationCache = ctx.illustrationCache

        post("/books/details") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookRequest>()
            val isLocal = request.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID
            // 「书源不存在」与「本地书不在书架」是两条既有 404 契约，先在这里区分，
            // 再把真正的取详情交给 [fetchBookDetails]（封面深度回源补抓复用同一份逻辑）。
            if (!isLocal && database.getSource(request.sourceId) == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                return@post
            }
            if (isLocal && database.listBookshelf().none { it.sourceId == request.sourceId && it.bookUrl == request.bookUrl }) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
                return@post
            }
            call.respondCatching {
                fetchBookDetails(database, runner, request.sourceId, request.bookUrl, request.toBookContextOverlay())!!
            }
        }
        post("/books/chapters") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookRequest>()
            val requestTocUrlHint = request.tocUrl?.takeIf { it.isNotBlank() && it != request.bookUrl }
            val cachedToc = if (requestTocUrlHint != null) {
                database.getTocCache(request.sourceId, requestTocUrlHint)
            } else {
                database.getTocCache(request.sourceId, request.bookUrl)
                    ?: database.getTocCache(request.sourceId, request.bookUrl.removeSuffix("/toc") + "/toc")
            }
            if (cachedToc != null && cachedToc.isNotEmpty()) {
                call.respond(cachedToc)
                return@post
            }
            val fallbackFromContent = database.getCachedChaptersFallback(request.sourceId, request.bookUrl)
            if (request.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) {
                if (fallbackFromContent.isNotEmpty()) {
                    call.respond(fallbackFromContent)
                } else {
                    call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍目录不存在"))
                }
                return@post
            }
            val source = database.getSource(request.sourceId) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                return@post
            }
            call.respondCatching {
                try {
                    withContext(Dispatchers.IO) {
                        withTimeout(CHAPTERS_TIMEOUT_MS) {
                            // 书籍上下文（含变量）同样要进目录规则：Legado 的 `getChapters(book)` 就带着 Book。
                            val book = database.bookContext(request.sourceId, request.bookUrl, request.toBookContextOverlay())
                            // 与后台缓存**共用同一个**取目录实现（含 details 回退），杜绝"能读不能缓存"。
                            val chapters = resolveBookChapters(
                                database, runner, request.sourceId, request.bookUrl, source.json, book,
                                tocUrlHint = book.tocUrl,
                            )
                            database.persistBookVariables(book)
                            chapters
                        }
                    }
                } catch (error: Throwable) {
                    // 客户端主动取消必须原样传播（协程取消协议）；120s 分页预算超时
                    // 是 TimeoutCancellationException，仍按既有行为转为 RuleExecutionException。
                    if (error is CancellationException && error !is TimeoutCancellationException) throw error
                    if (fallbackFromContent.isNotEmpty()) {
                        fallbackFromContent
                    } else {
                        throw (error as? RuleExecutionException ?: RuleExecutionException(error.message ?: "获取章节列表失败"))
                    }
                }
            }
        }
        post("/books/content") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<ContentRequest>()
            if (request.sourceId.isBlank() || request.chapterUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_content", "缺少书源或章节地址"))
                return@post
            }
            val bookUrl = request.bookUrl ?: if (request.chapterUrl.startsWith("local://")) {
                request.chapterUrl.substringBeforeLast('/')
            } else null
            val bookName = request.bookName ?: bookUrl?.let { url ->
                database.listBookshelf().firstOrNull { it.sourceId == request.sourceId && it.bookUrl == url }?.name
            }
            val cached = bookUrl?.let { database.cachedContent(request.sourceId, it, request.chapterUrl) }

            if (request.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) {
                if (cached != null) {
                    val rules = database.getEnabledReplaceRulesForScope(bookName, "local://")
                    val jsSandbox = JsSandbox(runner)
                    val cleaned = ContentProcessor.processContent(cached.content, rules, jsSandbox = jsSandbox, bookName = bookName, chapterTitle = cached.title)
                    val cleanedTitle = cached.title?.let { ContentProcessor.processTitle(it, rules, jsSandbox = jsSandbox, bookName = bookName) }
                    call.respond(ChapterContent(title = cleanedTitle ?: cached.title, content = cleaned))
                } else {
                    call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地章节内容不存在"))
                }
                return@post
            }

            val source = database.getSource(request.sourceId) ?: run {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                return@post
            }
            // 正文里的插图按**出现顺序**登记一次（序号定死的唯一时机）：
            // 离线缓存与在线代理都按这份登记表取序号，缺它就只能"追加到章末"。
            // 任何失败都静默 —— 登记只是索引，绝不该让正文接口失败。
            fun rememberIllustrations(content: ChapterContent) {
                illustrationCache?.let { cache ->
                    bookUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        runCatching { cache.registerFromContent(request.sourceId, url, request.chapterUrl, 0, content.content) }
                    }
                }
            }
            if (cached != null && cached.content.isNotBlank()) {
                rememberIllustrations(cached)
                call.respond(cached)
            } else call.respondCatching {
                try {
                    // 书籍上下文（含变量）：正文规则里 `book.getVariable('custom')` 与 `book.variable`
                    // 都靠它 —— 听书音色、按书切换线路的书源都依赖这一条。
                    // bookUrl 未知时传 null，保持与从前一致（book 各字段为空串）。
                    val book = bookUrl?.let { url -> database.bookContext(request.sourceId, url, request.toBookContextOverlay(url)) }
                    runner.content(source.json, request.chapterUrl, bookName, book).also { content ->
                        bookUrl?.let { database.cacheBookContent(request.sourceId, it, request.chapterUrl, content) }
                        rememberIllustrations(content)
                        book?.let { database.persistBookVariables(it) }
                    }
                } catch (error: Throwable) {
                    if (cached != null && cached.content.isNotBlank()) cached
                    else throw error
                }
            }
        }
        post("/books/images/manifest") {
            if (auth.requireSession(call) == null) return@post
            val request = call.receive<MangaManifestRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书源"))
                return@post
            }
            val chapterUrl = request.chapterUrl
            if (chapterUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少章节地址"))
                return@post
            }
            val source = database.getSource(request.sourceId)
                ?: return@post call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            val bookUrl = request.bookUrl ?: if (chapterUrl.startsWith("local://")) chapterUrl.substringBeforeLast('/') else ""

            // 书自身的类型说法（`tab=漫画`）或书源声明 ⇒ 顺手把书架类型修好
            // （修复「解析器识别之前加进书架的老漫画」——幂等回填）。
            // ⚠️ 必须让**书自己**优先：聚合源不声明 `bookSourceType`，只看源声明会把漫画判成小说。
            if (bookUrl.isNotBlank()) {
                BookKind.resolveOrNull(null, bookUrl, source.json)?.let { kind ->
                    database.setBookKindSilently(request.sourceId, bookUrl, kind)
                }
            }

            // ① L2 命中：清单已在本地 ⇒ **完全不再回源抓章节页**（二次打开零上游请求）
            val existing = database.getMangaChapter(request.sourceId, bookUrl, chapterUrl)
            val urls: List<String> = existing?.let { decodeMangaImageUrls(it.imagesJson) }
                ?: run {
                    // ② 首次解析：失败一律 502 `source_execution_failed` + 真实原因，与
                    // `/books/content` 一致（抛 500「服务器内部错误」会把「书源规则没配好」
                    // 伪装成「服务端故障」，是最容易误导排障的形态）。
                    val parsed = runCatching {
                        val book = bookUrl.takeIf { it.isNotBlank() }?.let { database.bookContext(request.sourceId, it) }
                        try {
                            runner.mangaImages(source.json, chapterUrl, bookName = null, book = book)
                        } finally {
                            book?.let { database.persistBookVariables(it) }
                        }
                    }
                    val failure = parsed.exceptionOrNull()
                    if (failure != null) {
                        call.respond(
                            HttpStatusCode.BadGateway,
                            ApiError("source_execution_failed", failure.message ?: "图片清单解析失败"),
                        )
                        return@post
                    }
                    val list = parsed.getOrThrow()
                    database.saveMangaChapter(
                        MangaChapterRecord(
                            sourceId = request.sourceId,
                            bookUrl = bookUrl,
                            chapterUrl = chapterUrl,
                            chapterIndex = request.chapterIndex,
                            imagesJson = encodeMangaImageUrls(list),
                            total = list.size,
                            state = "pending",
                        ),
                    )
                    list
                }

            // ③ 登记 (key → 上游地址) 并刷新整章就绪度。
            // 清单只回 **key**：上游 URL 留在服务端，否则前端会绕过字节缓存直连
            //（防盗链、离线、去重全部失效，属"死配置"类错误）。
            imageCache.registerChapter(request.sourceId, bookUrl, chapterUrl, request.chapterIndex, urls)
            imageCache.refreshChapterReadiness(request.sourceId, bookUrl, chapterUrl)
            val rows = imageCache.chapterRows(request.sourceId, bookUrl, chapterUrl)
            val chapter = database.getMangaChapter(request.sourceId, bookUrl, chapterUrl)

            call.respond(
                MangaChapterManifest(
                    sourceId = request.sourceId,
                    bookUrl = bookUrl,
                    chapterUrl = chapterUrl,
                    title = null, // 章节标题由前端从自己的目录里取，不必服务端回查
                    chapterIndex = request.chapterIndex,
                    total = rows.size,
                    ready = rows.count { it.state == "ready" },
                    state = chapter?.state ?: "pending",
                    images = rows.map {
                        MangaImageItem(
                            index = it.segmentIndex,
                            key = it.urlHash,
                            status = it.state,
                            width = it.width,
                            height = it.height,
                        )
                    },
                ),
            )
        }
        /**
         * 图片直出（**按需抓取 + 唯一字节副本**）。
         *
         * 首次请求某个 key 时服务端才去抓（受全局闸门约束），抓完落盘并直出；
         * 之后同 key 一律走本地文件。`ETag = cacheKey`（内容哈希）⇒ 可 `immutable`：
         * 内容变了 key 必变，所以浏览器/中间层可以放心长期缓存。
         */
        get("/images/{key}") {
            if (auth.requireSession(call) == null) return@get
            val key = call.parameters["key"].orEmpty()
            if (!key.matches(MANGA_IMAGE_KEY_PATTERN)) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "图片 key 无效"))
                return@get
            }

            var row = imageCache.getByKey(key)
            if (row == null) {
                // 未就绪 ⇒ 用登记时留下的上游地址按需抓取（这是 key 不可逆的代价，也是它的防护）
                val pending = imageCache.rowByKey(key)
                    ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "该 key 未登记（可能章节清单已清空）"))
                val sourceJson = database.getSource(pending.sourceId)?.json
                if (sourceJson == null) {
                    imageCache.markFailed(key, "书源不存在")
                    return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                }
                // 防盗链的命门：Referer 必须是**章节页**，并与书源 header/Cookie 一起发
                val fetched = mangaImageFetcher.fetch(
                    upstreamUrl = pending.upstreamUrl,
                    mediaHeaders = runner.mediaHeaders(sourceJson, pending.sourceId),
                    referer = pending.chapterUrl.takeIf { it.startsWith("http") },
                    // 书源声明的图片解密（Android `ImageUtils` 的 ruleContent.imageDecode）
                    decoder = runCatching { runner.imageDecoder(sourceJson, isCover = false) }.getOrNull(),
                )
                if (fetched == null) {
                    imageCache.markFailed(key, "上游抓取失败或内容不是图片")
                    imageCache.refreshChapterReadiness(pending.sourceId, pending.bookUrl, pending.chapterUrl)
                    call.respond(HttpStatusCode.BadGateway, ApiError("image_fetch_failed", "图片抓取失败"))
                    return@get
                }
                imageCache.put(
                    sourceId = pending.sourceId,
                    bookUrl = pending.bookUrl,
                    chapterUrl = pending.chapterUrl,
                    upstreamUrl = pending.upstreamUrl,
                    contentType = fetched.contentType,
                    bytes = fetched.bytes,
                    chapterIndex = pending.chapterIndex,
                    segmentIndex = pending.segmentIndex,
                )
                imageCache.refreshChapterReadiness(pending.sourceId, pending.bookUrl, pending.chapterUrl)
                row = imageCache.rowByKey(key)
                    ?: return@get call.respond(HttpStatusCode.InternalServerError, ApiError("cache_error", "图片落盘后索引丢失"))
            }

            val file = imageCache.fileFor(row)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "图片文件不存在"))
            call.response.headers.append(HttpHeaders.ETag, "\"${row.cacheKey}\"")
            call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            if (call.request.headers[HttpHeaders.IfNoneMatch]?.contains(row.cacheKey) == true) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respond(LocalFileContent(file.toFile(), ContentType.parse(row.contentType.ifBlank { "image/jpeg" })))
        }
        get("/books/images/cache/stats") {
            if (auth.requireSession(call) == null) return@get
            call.respond(imageCache.stats())
        }
        /**
         * 小说正文**插图代理 + 落盘缓存**）。
         *
         * 为什么前端必须打这里、不能直接 `<img src="上游URL">`：
         * 1. 防盗链 —— 上游判的是书源 `header` + **章节页 Referer** + Cookie，浏览器直连必裂图；
         * 2. 离线 —— 只有服务端落盘，断网才看得到图；
         * 3. 隐私 —— 直连会把用户 IP / UA 暴露给几十个图床；
         * 4. 一致性 —— gzip 假图片、错误页冒充 jpeg、超大文件都要在**唯一收口**里拦掉。
         *
         * 命中判据：`(sourceId, 上游URL)` 的 `url_hash` 行 `ready` **且文件确实在**。
         * 未命中 ⇒ 用书源头 + 章节 Referer 抓一次 → 落盘 → 直出；失败**明确报错**（4xx/502），
         * 绝不返回空 200（空 200 在浏览器里表现为"裂图且无任何线索"）。
         *
         * 落盘命名沿用 v3：`images/<书名 (书哈希)>/<章节名 (章节哈希)>/<8位序号>.<真实扩展名>`。
         */
        get("/books/images/illustration") {
            if (auth.requireSession(call) == null) return@get
            val params = call.request.queryParameters
            val sourceId = params["sourceId"]?.trim().orEmpty()
            val chapterUrl = params["chapterUrl"]?.trim().orEmpty()
            val upstreamUrl = params["url"]?.trim().orEmpty()
            val bookUrl = params["bookUrl"]?.trim().orEmpty()
            val chapterIndex = params["chapterIndex"]?.trim()?.toIntOrNull() ?: 0
            val cache = illustrationCache
            if (cache == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("illustration_disabled", "插图缓存未启用"))
                return@get
            }
            when {
                sourceId.isBlank() -> {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_illustration", "缺少书源"))
                    return@get
                }
                upstreamUrl.isBlank() -> {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_illustration", "缺少插图地址"))
                    return@get
                }
                // 只代理 http(s)：`data:`/`javascript:` 之类**永不代理**（服务端抓不到、浏览器侧又是注入面）
                !IllustrationMarkup.isHttpUrl(upstreamUrl) -> {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ApiError("invalid_illustration", "插图地址必须是 http(s) 绝对地址"),
                    )
                    return@get
                }
                chapterUrl.isBlank() -> {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_illustration", "缺少章节地址"))
                    return@get
                }
            }

            val urlHash = cache.urlHash(sourceId, upstreamUrl)
            var row = cache.getByKey(urlHash)
            if (row == null) {
                val source = database.getSource(sourceId)
                    ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                // 抓取收口：书源 header + 登录 Cookie + **章节页 Referer**，缺一必裂图
                val fetched = mangaImageFetcher.fetch(
                    upstreamUrl = upstreamUrl,
                    mediaHeaders = runner.mediaHeaders(source.json, sourceId),
                    referer = chapterUrl.takeIf { it.startsWith("http") },
                    // 书源声明的图片解密（Android `ImageUtils` 的 ruleContent.imageDecode）
                    decoder = runCatching { runner.imageDecoder(source.json, isCover = false) }.getOrNull(),
                )
                if (fetched == null) {
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ApiError(
                            "illustration_fetch_failed",
                            "插图抓取失败（上游不可达、返回的不是图片，或超过单图 ${ImageBytes.MAX_BYTES} 字节上限）",
                        ),
                    )
                    return@get
                }
                // 序号：优先按**正文里的出现顺序**分配（正文取回时已登记过），拿不到就追加到章末
                val pending = cache.ensureRow(sourceId, bookUrl, chapterUrl, chapterIndex, upstreamUrl)
                row = runCatching {
                    cache.put(
                        sourceId = sourceId,
                        bookUrl = bookUrl,
                        chapterUrl = chapterUrl,
                        upstreamUrl = upstreamUrl,
                        contentType = fetched.contentType,
                        bytes = fetched.bytes,
                        chapterIndex = chapterIndex,
                        segmentIndex = pending.segmentIndex,
                    )
                }.getOrElse { error ->
                    return@get call.respond(
                        HttpStatusCode.BadGateway,
                        ApiError("illustration_cache_failed", "插图落盘失败：${error.message}"),
                    )
                }
            }

            val file = cache.fileFor(row)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "插图文件不存在"))
            val etag = row.cacheKey.ifBlank { urlHash }
            call.response.headers.append(HttpHeaders.ETag, "\"$etag\"")
            // 内容变了 cache_key 必变 ⇒ 可以放心 immutable（与封面/漫画同一裁决）
            call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            if (call.request.headers[HttpHeaders.IfNoneMatch]?.contains(etag) == true) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respond(
                LocalFileContent(file.toFile(), ContentType.parse(row.contentType.ifBlank { "image/jpeg" })),
            )
        }
        /**
         * 后台预取（环节 E8）。
         *
         * **幂等且随时可重复调用**：同一本书的重复请求不会新起并行任务，而是让正在跑的循环改目标
         * （见 `MangaPrefetchService.drain`）。返回 `202 Accepted` 表示"已受理"而非"已完成"。
         *
         * 目录**还没缓存时也照样受理**（`chapters ≥ 1`）：预取会自己把目录抓进 `book_toc_cache`。
         * 返回的 `chapters` 只是"已受理的章数"（目录未知时无法先验知道真实章数，按 1 报），
         * 真实进度一律看 `GET /books/images/prefetch` 的 `done/planned`（**章**口径）。
         */
        post("/books/images/prefetch") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<MangaPrefetchRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书源"))
                return@post
            }
            val bookUrl = request.bookUrl?.takeIf { it.isNotBlank() }
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书籍地址"))
                    return@post
                }
            val service = mangaPrefetch
            if (service == null || !service.enabled) {
                // 关闭 ≠ 报错：阅读器对它的唯一正确反应是"什么都不做"
                call.respond(HttpStatusCode.Accepted, MangaPrefetchResponse(false, 0, "prefetch_disabled"))
                return@post
            }
            val chapters = service.enqueue(
                sourceId = request.sourceId,
                bookUrl = bookUrl,
                fromChapterIndex = request.fromChapterIndex,
                ahead = request.ahead,
                pin = request.pin,
            )
            if (request.pin && chapters > 0) {
                // 「整本离线」= 免死金牌，越早打越好：中途重启也不至于被 GC 从半本开始删
                database.setMangaBookPinned(request.sourceId, bookUrl, true)
            }
            call.respond(
                HttpStatusCode.Accepted,
                MangaPrefetchResponse(chapters > 0, chapters, if (chapters > 0) null else "nothing_to_prefetch"),
            )
        }
        get("/books/images/prefetch") {
            if (auth.requireSession(call) == null) return@get
            call.respond(mangaPrefetch?.status() ?: emptyList<MangaPrefetchStatus>())
        }
        /**
         * **只取消、不删缓存**的取消入口（目录底栏那个「取消缓存」按钮）。
         *
         * 为什么必须单开一条：`DELETE /books/images/cache` 里的 `cancel()` 是「清缓存顺带停任务」，
         * 直接拿它当取消按钮用，会把用户已经下好的图片连同清单一起删掉（语义不符、且不可恢复）。
         * 这里只停任务：字节、清单与 pin 一律**原样保留**，用户随时可以再点一次接着缓存。
         */
        post("/books/images/prefetch/cancel") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<MangaPrefetchRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书源"))
                return@post
            }
            val bookUrl = request.bookUrl?.takeIf { it.isNotBlank() }
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书籍地址"))
                    return@post
                }
            // 服务为 null（预取功能被 `LEGADO_MANGA_PREFETCH=false` 关掉）时"已经没在跑"，等价于取消成功。
            // ⚠️ 绝不调用 `imageCache.deleteBook` / `database.deleteMangaChapters`：那是 DELETE 的语义。
            mangaPrefetch?.cancel(request.sourceId, bookUrl)
            call.respond(HttpStatusCode.NoContent)
        }
        /**
         * 「整本离线」免死金牌开关（环节 E12）。
         *
         * 只有**用户显式动作**才配得上它：自动预取绝不会自己打 pin（否则配额很快被"永久保留"吃光）。
         */
        put("/books/images/cache/pin") {
            if (auth.requireSession(call, true) == null) return@put
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            val pinned = call.request.queryParameters["pinned"]?.toBooleanStrictOrNull() ?: true
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书籍标识"))
                return@put
            }
            database.setMangaBookPinned(sourceId, bookUrl, pinned)
            call.respond(MangaPinResponse(sourceId, bookUrl, pinned))
        }
        delete("/books/images/cache") {
            if (auth.requireSession(call, true) == null) return@delete
            if (call.request.queryParameters["all"]?.toBooleanStrictOrNull() == true) {
                // 先停预取再清：否则清理刚删完，还在跑的预取又把它抓回来（用户看到"清不干净"）
                mangaPrefetch?.cancelAll()
                imageCache.deleteAll()
                call.respond(HttpStatusCode.NoContent)
                return@delete
            }
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_manga", "缺少书籍标识"))
                return@delete
            }
            mangaPrefetch?.cancel(sourceId, bookUrl)
            imageCache.deleteBook(sourceId, bookUrl)
            // 清单也一起清：否则下次打开会拿着一张"零图片"的空清单
            database.deleteMangaChapters(sourceId, bookUrl)
            call.respond(HttpStatusCode.NoContent)
        }

        // ==================================================================
        // 有声书（方案 G2 ·  / ）
        //
        // 与漫画段**同构**（鉴权口径、契约形状、失败上报都对齐），只有三处刻意不同：
        // ① 清单项叫 track（一章可能多分段，前端按 segmentIndex 串播）；
        // ② 直出带 `ETag + immutable`（音频内容按 URL 寻址，key 稳定 ⇒ 可长期缓存）；
        // ③ 抓取失败**带原因**（整章听不了时，用户需要知道是"要登录"还是"格式不支持"）。
        // ==================================================================

        /**
         * 解析一章的音频清单。
         *
         * 与漫画同一条铁律：**只回 key + 状态，绝不回上游 URL**
         *（回了前端就会绕过字节缓存直连 ⇒ 防盗链、离线、Range 复用全部失效）。
         */
        post("/books/audio") {
            if (auth.requireSession(call) == null) return@post
            val request = call.receive<AudioManifestRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书源"))
                return@post
            }
            val chapterUrl = request.chapterUrl
            if (chapterUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少章节地址"))
                return@post
            }
            val source = database.getSource(request.sourceId)
                ?: return@post call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            val bookUrl = request.bookUrl ?: if (chapterUrl.startsWith("local://")) chapterUrl.substringBeforeLast('/') else ""

            // 书自身的类型说法（`tab=听书`）或源声明 ⇒ 顺手把书架类型修好（幂等回填）。
            // ⚠️ 必须让**书自己**优先：聚合源不声明 `bookSourceType`。
            if (bookUrl.isNotBlank()) {
                BookKind.resolveOrNull(null, bookUrl, source.json)?.let { kind ->
                    database.setBookKindSilently(request.sourceId, bookUrl, kind)
                }
            }

            // ① 本地已登记 ⇒ **完全不再回源抓章节页**（二次打开零上游请求）
            val registered = audioCache.chapterRows(request.sourceId, bookUrl, chapterUrl)
            val rows = if (registered.isNotEmpty()) {
                registered
            } else {
                // ② 首次解析：规则失败一律 502 `source_execution_failed` + 真实原因
                // ⚠️ 必须带书籍上下文：音频地址由 `book.getVariable('custom')`（听书音色）参与拼装，
                // 不传就等于变量的值永远为空 ⇒ 换了音色却毫无变化（实测踩过，静默无提示）。
                val book = if (bookUrl.isNotBlank()) database.bookContext(request.sourceId, bookUrl) else null
                val parsed = runCatching { runner.audioTracks(source.json, chapterUrl, bookName = null, book = book) }
                book?.let { database.persistBookVariables(it) }
                val failure = parsed.exceptionOrNull()
                if (failure != null) {
                    call.respond(
                        HttpStatusCode.BadGateway,
                        ApiError("source_execution_failed", failure.message ?: "音频清单解析失败"),
                    )
                    return@post
                }
                val list = parsed.getOrThrow()
                if (list.isEmpty()) {
                    // 明确回一个**空清单**：绝不静默留白（前端据此提示"该书源的音频规则没配好"）
                    call.respond(
                        AudioChapterManifest(
                            sourceId = request.sourceId, bookUrl = bookUrl, chapterUrl = chapterUrl,
                            chapterIndex = request.chapterIndex, total = 0, ready = 0,
                            state = "empty", tracks = emptyList(),
                        ),
                    )
                    return@post
                }
                audioCache.registerChapter(request.sourceId, bookUrl, chapterUrl, request.chapterIndex, list)
            }

            call.respond(
                AudioChapterManifest(
                    sourceId = request.sourceId,
                    bookUrl = bookUrl,
                    chapterUrl = chapterUrl,
                    chapterIndex = request.chapterIndex,
                    total = rows.size,
                    ready = rows.count { it.state == "ready" },
                    state = audioCache.chapterState(rows),
                    tracks = rows.map {
                        AudioTrack(
                            index = it.segmentIndex,
                            key = it.cacheKey,
                            segmentIndex = it.segmentIndex,
                            status = it.state,
                            durationMs = it.durationMs,
                            byteSize = it.byteSize,
                        )
                    },
                ),
            )
        }

        /**
         * 音频直出（**按需抓取 + 唯一字节副本 + 单段 Range**）。
         *
         * `ETag = cacheKey`（URL 派生的稳定哈希）⇒ 可 `immutable`：同一个 key 的内容在我们
         * 这一层不会变，浏览器与中间层可以放心长期缓存（这是"二次播放零上游请求"的关键）。
         *
         * Range 实现**复用 `respondFileRange`**（与 WebDAV 同一份手写实现）——
         * AGENTS.md 明文：Range 写错 ⇒ 播放器 seek 卡死 / 416。
         */
        get("/audio/{key}") {
            if (auth.requireSession(call) == null) return@get
            val key = call.parameters["key"].orEmpty()
            if (!key.matches(AUDIO_KEY_PATTERN)) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "音频 key 无效"))
                return@get
            }

            var row = audioCache.getByKey(key)
            if (row == null) {
                // 未就绪 ⇒ 用登记时留下的上游地址按需抓取（key 不可逆，这是它的代价也是防护）
                val pending = audioCache.rowByKey(key)
                    ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "该 key 未登记（可能章节清单已清空）"))
                val sourceJson = database.getSource(pending.sourceId)?.json
                if (sourceJson == null) {
                    audioCache.markFailed(key, "书源不存在")
                    return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                }
                // 防盗链的命门：Referer 必须是**章节页**，并与书源 header/Cookie 一起发
                val outcome = audioFetcher.fetchInto(
                    upstreamUrl = pending.upstreamUrl,
                    mediaHeaders = runner.mediaHeaders(sourceJson, pending.sourceId),
                    referer = pending.chapterUrl.takeIf { it.startsWith("http") },
                    trackHeadersJson = pending.headersJson,
                    store = audioCache.store,
                    target = audioCache.targetFor(pending),
                )
                when (outcome) {
                    is AudioFetchOutcome.Failure -> {
                        audioCache.markFailed(key, outcome.reason)
                        // 502 + **真实原因**：格式不支持 / 要登录 / 上游 404 是三种完全不同的动作
                        call.respond(HttpStatusCode.BadGateway, ApiError("audio_fetch_failed", outcome.reason))
                        return@get
                    }
                    is AudioFetchOutcome.Success -> {
                        audioCache.markReady(pending, outcome.contentType, outcome.byteSize, outcome.filePath)
                        row = audioCache.rowByKey(key)
                            ?: return@get call.respond(HttpStatusCode.InternalServerError, ApiError("cache_error", "音频落盘后索引丢失"))
                    }
                }
            }

            val file = audioCache.fileFor(row)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "音频文件不存在"))
            call.respondFileRange(
                file = file,
                contentType = ContentType.parse(row.contentType.ifBlank { "audio/mpeg" }),
                etag = row.cacheKey,
                cacheControl = "private, max-age=31536000, immutable",
            )
        }

        /** 前端 `loadedmetadata` 回传时长（服务端不引音频解析库）。顺带判一次"这一段听完了"。 */
        post("/audio/duration") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<AudioDurationRequest>()
            if (request.key.isBlank() || !request.key.matches(AUDIO_KEY_PATTERN)) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "音频 key 无效"))
                return@post
            }
            audioCache.updateDuration(request.key, request.durationMs)
            if (request.durationMs > 0 && request.positionMs > 0) {
                // 听完判据（> 80%）：GC 顺位 1 的输入之一。失败静默——这只是统计意义上的信息。
                runCatching { audioCache.markListened(request.key, request.positionMs * 100 >= request.durationMs * 80) }
            }
            call.respond(HttpStatusCode.NoContent)
        }

        /**
         * 批量缓存（G5）。
         *
         * **幂等且随时可重复调用**：同一本书的重复请求不会新起并行任务，而是让正在跑的循环改目标。
         * 返回 `202 Accepted` 表示"已受理"而非"已完成"。
         *
         * 目录**还没缓存时也照样受理**（与漫画端同一裁决）：缓存会自己把目录抓进 `book_toc_cache`。
         * 返回的 `chapters` 只是"已受理的章数"（目录未知时按 1 报），
         * 真实进度看 `GET /books/audio/prefetch` 的 `done/planned`（**章**口径）。
         */
        post("/books/audio/cache") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<AudioPrefetchRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书源"))
                return@post
            }
            val bookUrl = request.bookUrl?.takeIf { it.isNotBlank() }
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书籍地址"))
                    return@post
                }
            val service = audioPrefetch
            if (service == null || !service.enabled) {
                // 关闭 ≠ 报错：播放器对它的唯一正确反应是"什么都不做"
                call.respond(HttpStatusCode.Accepted, AudioPrefetchResponse(false, 0, "prefetch_disabled"))
                return@post
            }
            val chapters = service.enqueue(
                sourceId = request.sourceId,
                bookUrl = bookUrl,
                fromChapterIndex = request.fromChapterIndex,
                ahead = request.ahead,
                pin = request.pin,
            )
            call.respond(
                HttpStatusCode.Accepted,
                AudioPrefetchResponse(chapters > 0, chapters, if (chapters > 0) null else "nothing_to_cache"),
            )
        }
        get("/books/audio/prefetch") {
            if (auth.requireSession(call) == null) return@get
            call.respond(audioPrefetch?.status() ?: emptyList<AudioPrefetchStatus>())
        }
        /**
         * **只取消、不删缓存**的取消入口（目录底栏那个「取消缓存」按钮）。
         *
         * 为什么必须单开一条：`DELETE /audio/cache` 里的 `cancel()` 是「清缓存顺带停任务」，
         * 直接拿它当取消按钮用，会把用户已经下好的音频分段一起删掉（语义不符、且不可恢复）。
         * 这里只停任务：字节、清单与 pin 一律**原样保留**，用户随时可以再点一次接着缓存。
         */
        post("/books/audio/prefetch/cancel") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<AudioPrefetchRequest>()
            if (request.sourceId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书源"))
                return@post
            }
            val bookUrl = request.bookUrl?.takeIf { it.isNotBlank() }
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书籍地址"))
                    return@post
                }
            // 服务为 null（`LEGADO_AUDIO_PREFETCH=false`）时"已经没在跑"，等价于取消成功。
            // ⚠️ 绝不调用 `audioCache.deleteBook` / `deleteKey`：那是 DELETE /audio/cache 的语义。
            audioPrefetch?.cancel(request.sourceId, bookUrl)
            call.respond(HttpStatusCode.NoContent)
        }
        get("/books/audio/cached-chapters") {
            if (auth.requireSession(call, false) == null) return@get
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书籍标识"))
                return@get
            }
            val urls = database.readyAudioChapters(sourceId, bookUrl)
            val total = database.getTocCache(sourceId, bookUrl)?.size ?: 0
            call.respond(CachedChaptersResponse(sourceId, bookUrl, urls, urls.size, total))
        }
        get("/audio/cache/stats") {
            if (auth.requireSession(call) == null) return@get
            call.respond(audioCache.stats())
        }
        /** 「整本离线」免死金牌开关（G8）。只有**用户显式动作**才配得上它。 */
        put("/audio/cache/pin") {
            if (auth.requireSession(call, true) == null) return@put
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            val pinned = call.request.queryParameters["pinned"]?.toBooleanStrictOrNull() ?: true
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书籍标识"))
                return@put
            }
            database.setAudioBookPinned(sourceId, bookUrl, pinned)
            call.respond(AudioPinResponse(sourceId, bookUrl, pinned))
        }
        delete("/audio/cache") {
            if (auth.requireSession(call, true) == null) return@delete
            if (call.request.queryParameters["all"]?.toBooleanStrictOrNull() == true) {
                // 先停任务再清：否则清理刚删完，还在跑的缓存任务又把它抓回来（用户看到"清不干净"）
                audioPrefetch?.cancelAll()
                audioCache.deleteAll()
                call.respond(HttpStatusCode.NoContent)
                return@delete
            }
            val key = call.request.queryParameters["key"]
            if (!key.isNullOrBlank()) {
                audioCache.deleteKey(key)
                call.respond(HttpStatusCode.NoContent)
                return@delete
            }
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_audio", "缺少书籍标识或 key"))
                return@delete
            }
            audioPrefetch?.cancel(sourceId, bookUrl)
            audioCache.deleteBook(sourceId, bookUrl)
            call.respond(HttpStatusCode.NoContent)
        }
}
