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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException


/**
 * multipart 表单上限（覆盖最大固定版式/漫画原文件 + multipart 开销）。
 * 实际单文件上限由 [LocalBookFormats.maxBytesFor] 在流式落盘时按格式精准控制。
 */
private const val LOCAL_UPLOAD_MULTIPART_LIMIT = LocalBookFormats.MAX_FIXED_MEDIA_BYTES + 16L * 1024 * 1024

/** 手动触发封面自愈时的单轮上限硬顶（防止一次管理请求把整架书都丢给上游）。 */
private const val MAX_SELF_HEAL_LIMIT = 500


internal fun Route.registerBookshelfRoutes(ctx: ApiRouteContext) {
    val database = ctx.database
    val auth = ctx.auth
    val runner = ctx.runner
    val coverCache = ctx.coverCache
    val bookCache = ctx.bookCache
    val localBooksDirectory = ctx.localBooksDirectory
    val progressSync = ctx.progressSync
    val webDavStorage = ctx.webDavStorage
    val mangaPrefetch = ctx.mangaPrefetch
    val audioPrefetch = ctx.audioPrefetch
    val imageCache = ctx.imageCache
    val audioCache = ctx.audioCache
    val illustrationCache = ctx.illustrationCache
    val bookExport = ctx.bookExport
    val coverSelfHeal = ctx.coverSelfHeal
    val kindleSync = ctx.kindleSync
    val bookshelfRefresh = ctx.bookshelfRefresh
    val localBookImporter = ctx.localBookImport

    suspend fun stageMultipartLocalFiles(call: ApplicationCall): Triple<List<LocalBookImportService.StageResult>, String?, Pair<String, String?>> {
        var deliveryMode = call.request.queryParameters["deliveryMode"]
        var duplicateAction = call.request.queryParameters["duplicateAction"] ?: LocalBookFormats.DUPLICATE_SKIP
        var replaceBookUrl = call.request.queryParameters["replaceBookUrl"]
        val staged = mutableListOf<LocalBookImportService.StageResult>()
        var fileCount = 0
        var stagedBytes = 0L
        try {
            val multipart = call.receiveMultipart(formFieldLimit = LOCAL_UPLOAD_MULTIPART_LIMIT)
            multipart.forEachPart { part ->
                try {
                    when (part) {
                        is PartData.FormItem -> {
                            when (part.name) {
                                "deliveryMode" -> deliveryMode = part.value.trim().ifBlank { null }
                                "duplicateAction" -> duplicateAction = part.value.trim().ifBlank { LocalBookFormats.DUPLICATE_SKIP }
                                "replaceBookUrl" -> replaceBookUrl = part.value.trim().ifBlank { null }
                            }
                        }
                        is PartData.FileItem -> {
                            val originalFilename = part.originalFileName ?: "book.txt"
                            fileCount++
                            if (fileCount > LocalBookImportService.MAX_FILES_PER_REQUEST) {
                                staged.add(
                                    LocalBookImportService.StageResult.Failed(
                                        LocalBookImportItem(
                                            filename = originalFilename.replace('\\', '/').substringAfterLast('/'),
                                            success = false,
                                            status = "failed",
                                            error = "单次批量上传最多支持 ${LocalBookImportService.MAX_FILES_PER_REQUEST} 个文件",
                                        ),
                                    ),
                                )
                            } else {
                                val remaining = (LocalBookImportService.MAX_BATCH_STAGING_BYTES - stagedBytes).coerceAtLeast(0L)
                                val stageResult = withContext(Dispatchers.IO) {
                                    part.streamProvider().use { input ->
                                        localBookImporter.stageStream(originalFilename, input, remaining)
                                    }
                                }
                                if (stageResult is LocalBookImportService.StageResult.Ok) {
                                    stagedBytes += stageResult.staged.sizeBytes
                                }
                                staged.add(stageResult)
                            }
                        }
                        else -> Unit
                    }
                } finally {
                    part.dispose()
                }
            }
            return Triple(staged, deliveryMode, duplicateAction to replaceBookUrl)
        } catch (error: Throwable) {
            // 连接断开或 multipart 解析异常时统一回收已落盘暂存文件
            staged.forEach { if (it is LocalBookImportService.StageResult.Ok) it.staged.cleanup() }
            throw error
        }
    }

    fun fileSha256(path: Path): String = LocalBookImportService.computeFileSha256(path)

    /**
     * 把已保存的进度镜像到手机端进度文件。
     *
     * 章节标题从目录缓存里取（前端只传 URL/index，不带标题）。
     * **任何失败都静默**：进度文件只是镜像，权威数据永远是本地 SQLite。
     */
    fun syncProgressToFile(saved: ReadingProgress, fallbackTitle: String?) {
        runCatching {
            val shelf = database.getShelfBookByUrl(saved.bookUrl) ?: return@runCatching
            val title = fallbackTitle?.takeIf { it.isNotBlank() }
                ?: database.getChapterTitle(saved.sourceId, saved.bookUrl, saved.chapterUrl)
                ?: return@runCatching
            // 与手机端行为**完全对齐（含倒退）**：照当前进度写，不做"防倒退"。
            //
            // 用户明确要求：**手机倒退 → 同步也倒退**。
            // 手机自己回翻时也会把 idx 写小（实测 云游异世界 326 → 329 → 328 → 323），
            // 因此这里保持同样语义，不做任何"只增不减"的额外保护。
            // 另外按 bookKind 进行类型隔离（有声加 _audio，漫画加 _comic，小说保持无后缀），
            // 避免同名书籍互相覆盖，手机端开源阅读只同步小说。
            val kind = saved.bookKind?.takeIf { it.isNotBlank() } ?: shelf.bookKind
            progressSync.write(
                bookName = shelf.name,
                author = shelf.author,
                chapterIndex = saved.chapterIndex,
                chapterTitle = title,
                // 有声书：把我们负责的毫秒位置镜像成 `durChapterPos`（同语义直传）；
                // 其它类型为 null ⇒ 沿用文件里手机端写的值（我们无权改写字符偏移量）
                positionMs = saved.positionMs,
                bookKind = kind,
            )
        }
    }

    suspend fun ApplicationCall.startBookshelfExport(forcedFormat: String? = null) {
        if (auth.requireSession(this, csrfRequired = true) == null) return
        val request = try {
            receive<BookshelfExportRequest>()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "导出请求格式无效"))
            return
        }
        try {
            respond(HttpStatusCode.Accepted, bookExport.start(request, forcedFormat))
        } catch (error: BookExportException) {
            respond(HttpStatusCode.fromValue(error.status), ApiError(error.code, error.message ?: error.code))
        }
    }

    suspend fun ApplicationCall.downloadBookshelfExport(jobId: String, fileId: String? = null) {
        if (auth.requireSession(this) == null) return
        val exported = try {
            bookExport.download(jobId, fileId)
        } catch (error: BookExportException) {
            respond(HttpStatusCode.fromValue(error.status), ApiError(error.code, error.message ?: error.code))
            return
        }
        val fallback = "book-${jobId.take(12)}.${exported.file.fileName.substringAfterLast('.', "bin")}"
        val encoded = URLEncoder.encode(exported.file.fileName, Charsets.UTF_8.name()).replace("+", "%20")
        response.header(
            HttpHeaders.ContentDisposition,
            "attachment; filename=\"$fallback\"; filename*=UTF-8''$encoded",
        )
        response.header(HttpHeaders.ETag, "\"${exported.file.sha256}\"")
        response.header(HttpHeaders.CacheControl, "private, no-store")
        respond(
            LocalFileContent(
                exported.path.toFile(),
                ContentType.parse(exported.file.contentType),
            )
        )
    }

        get("/bookshelf") {
            if (auth.requireSession(call) == null) return@get
            call.respond(bookshelfWithMediaCache(database, mangaPrefetch, audioPrefetch))
        }
        post("/bookshelf/refresh") {
            if (auth.requireSession(call, true) == null) return@post
            val request = try {
                call.receive<BookshelfRefreshRequest>()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_refresh", "刷新请求格式无效"))
                return@post
            }
            call.respond(HttpStatusCode.Accepted, bookshelfRefresh.start(request))
        }
        get("/bookshelf/refresh/status") {
            if (auth.requireSession(call) == null) return@get
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(bookshelfRefresh.status())
        }
        put("/bookshelf/update-enabled") {
            if (auth.requireSession(call, true) == null) return@put
            val request = try {
                call.receive<BookshelfUpdateEnabledRequest>()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "更新设置格式无效"))
                return@put
            }
            if (request.sourceId.isBlank() || request.bookUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识"))
                return@put
            }
            database.setBookshelfCanUpdate(request.sourceId, request.bookUrl, request.canUpdate)?.let { call.respond(it) }
                ?: call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书籍不在书架中"))
        }
        post("/bookshelf") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookshelfWriteRequest>()
            if (request.sourceId.isBlank() || request.bookUrl.isBlank() || request.name.isBlank() || request.tocUrl.isBlank()) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "书架数据无效")); return@post }
            val immediateCover = tryFindCachedCover(
                coverCache, request.coverUrl, request.alternateSources,
                CoverBookRef(request.name, request.sourceId, request.bookUrl),
            )
            // 类型判定：**本地书身份优先，其次书自己的说法，源声明兜底**（issue #66）。
            // ⚠️ 实测教训：聚合源（大灰狼）不声明 `bookSourceType`，但它里面有漫画频道；
            // 只看源声明会把这些漫画判成小说 ⇒ 进文字阅读器 ⇒ 用户看到的是"漫画打不开"。
            // ⚠️ 本地书（`loc_book` / `local://`）不能被 `tab`/源声明推导：它自成一类 `local`，
            // 且「加入书架」会被重复调用（每次开书都会调），若这里推导成 `novel`，
            // upsert 的 `book_kind = coalesce(excluded.book_kind, book_shelf.book_kind)` 会把已有的
            // `local` 冲成 `novel` ⇒ 本地书角标与导出 `type=264` 全丢。
            val bookKind = if (BookKind.isLocalRef(request.sourceId, request.bookUrl)) {
                BookKind.LOCAL.wire
            } else {
                BookKind.resolve(
                    explicit = request.bookKind,
                    bookUrl = request.bookUrl,
                    sourcePayload = database.getSource(request.sourceId)?.json,
                )
            }
            val item = database.saveBookshelf(request.copy(bookKind = bookKind), immediateCover)
            // 漫画/有声书**不进文本章节缓存队列**：那是给文字阅读器用的（拉章节页→抽正文）。
            // 实测：一本漫画被误判成小说时会跑 10 章文本缓存、10 章全失败，白刷上游还污染缓存状态。
            val localBook = BookKind.isLocalRef(request.sourceId, request.bookUrl)
            // 入架请求本身只保存元数据；旧客户端即使发送 `autoCache=true` 也会被忽略。
            // 后台按书源逐章补齐网络小说，显式缓存入口仍可指定范围与并发。
            if (localBook) {
                database.ensureLocalBookStatusReady(request.sourceId, request.bookUrl)
            }
            // 只在「这本书现在还没有本地副本」时才去补抓一次。
            //
            // 语义边界（用户明确要求）：封面只在**导入 / 加入书架 / 手动修改**这三种时机获取，
            // 重复添加或打开阅读都不许刷新。原判断只看 `immediateCover == null`，
            // 于是给一本**已有封面**的书重新「加入书架」时，后台下载会绕过 saveBookshelf 的
            // 「已有 cover_key 优先」保护、直接把封面顶掉（手动选好的封面也会被顶掉）。
            // item 是 upsert 之后的结果，coverKey 非空即代表这本书已经有封面可用 ⇒ 不必再抓。
            if (item.coverKey == null && (!request.coverUrl.isNullOrBlank() || !request.alternateSources.isNullOrEmpty())) {
                application.launch(Dispatchers.IO) {
                    val cached = tryCacheCover(
                        coverCache, request.coverUrl, request.alternateSources,
                        CoverBookRef(request.name, request.sourceId, request.bookUrl),
                        database, runner,
                    )
                    if (cached != null) {
                        database.updateBookshelfCover(request.sourceId, request.bookUrl, cached.key, cached.contentType)
                    }
                }
            }
            // Android `SourceCallBack.callBackBook(ADD_BOOK_SHELF)`：书源开了 `eventListener` 时，
            // 加入书架要通知书源（脚本自己决定做什么，例如给站点"添加追更"）。
            // 与 Android 一致是**后台触发、结果不参与响应**：脚本慢/失败都不影响这次加入书架。
            val callbackSourceJson = database.getSource(request.sourceId)?.json
            if (callbackSourceJson != null && request.sourceId != LocalBookParser.LOC_BOOK_SOURCE_ID) {
                val bookContext = database.bookContext(request.sourceId, request.bookUrl)
                application.launch(Dispatchers.IO) {
                    runCatching { runner.runSourceCallback(callbackSourceJson, "addBookShelf", bookContext) }
                }
            }
            call.respond(item)
        }
        /**
         * 创建书架导出任务。字段默认值、并发、范围、TXT/EPUB 与章节失败语义均对齐 Android。
         * `export-epub` 保留为 EPUB 快捷别名，其余能力走通用入口。
         */
        post("/bookshelf/export") { call.startBookshelfExport() }
        post("/bookshelf/export-epub") { call.startBookshelfExport(forcedFormat = "epub") }
        get("/bookshelf/export/{jobId}") {
            if (auth.requireSession(call) == null) return@get
            val jobId = call.parameters["jobId"].orEmpty()
            try {
                call.respond(bookExport.status(jobId))
            } catch (error: BookExportException) {
                call.respond(HttpStatusCode.fromValue(error.status), ApiError(error.code, error.message ?: error.code))
            }
        }
        get("/bookshelf/export-epub/{jobId}") {
            if (auth.requireSession(call) == null) return@get
            val jobId = call.parameters["jobId"].orEmpty()
            try {
                call.respond(bookExport.status(jobId))
            } catch (error: BookExportException) {
                call.respond(HttpStatusCode.fromValue(error.status), ApiError(error.code, error.message ?: error.code))
            }
        }
        get("/bookshelf/export/{jobId}/download") {
            call.downloadBookshelfExport(call.parameters["jobId"].orEmpty())
        }
        get("/bookshelf/export/{jobId}/download/{fileId}") {
            call.downloadBookshelfExport(
                jobId = call.parameters["jobId"].orEmpty(),
                fileId = call.parameters["fileId"],
            )
        }
        get("/bookshelf/export-epub/{jobId}/download") {
            call.downloadBookshelfExport(call.parameters["jobId"].orEmpty())
        }
        post("/bookshelf/import-local") {
            if (auth.requireSession(call, true) == null) return@post
            val (staged, deliveryMode, dedupPair) = stageMultipartLocalFiles(call)
            val (duplicateAction, replaceBookUrl) = dedupPair
            val isSingleFile = staged.size == 1
            val results = withContext(Dispatchers.IO) {
                staged.map { stageResult ->
                    when (stageResult) {
                        is LocalBookImportService.StageResult.Failed -> stageResult.item
                        is LocalBookImportService.StageResult.Ok -> localBookImporter.importStagedFile(
                            staged = stageResult.staged,
                            requestedDeliveryMode = deliveryMode,
                            duplicateAction = duplicateAction,
                            replaceBookUrl = replaceBookUrl,
                            isSingleFileBatch = isSingleFile,
                        )
                    }
                }
            }
            call.respond(LocalBookImportService.summarize(results))
        }
        post("/bookshelf/import-local/jobs") {
            if (auth.requireSession(call, true) == null) return@post
            val (staged, deliveryMode, dedupPair) = stageMultipartLocalFiles(call)
            val (duplicateAction, replaceBookUrl) = dedupPair
            val status = localBookImporter.startAsyncJob(
                stagedItems = staged,
                requestedDeliveryMode = deliveryMode,
                duplicateAction = duplicateAction,
                replaceBookUrl = replaceBookUrl,
            )
            if (status == null) {
                call.respond(HttpStatusCode.TooManyRequests, ApiError("too_many_jobs", "后台导入任务过多，请稍后再试"))
            } else {
                call.respond(HttpStatusCode.Accepted, status)
            }
        }
        get("/bookshelf/import-local/jobs/{jobId}") {
            if (auth.requireSession(call) == null) return@get
            val jobId = call.parameters["jobId"].orEmpty()
            val status = localBookImporter.jobStatus(jobId)
            if (status == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "导入任务不存在或已过期"))
            } else {
                call.respond(status)
            }
        }
        get("/bookshelf/local-file") {
            if (auth.requireSession(call) == null) return@get
            val bookUrl = call.request.queryParameters["bookUrl"].orEmpty()
            val bookId = LocalBookFormats.extractBookId(bookUrl)
                ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("invalid_book", "无效的本地书籍标识"))
            val shelf = database.getBookshelf(LocalBookParser.LOC_BOOK_SOURCE_ID, bookUrl)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
            val file = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, shelf.localFileExt)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("file_missing", "原始文件不存在"))
            val ext = LocalBookFormats.normalizeExtension(shelf.localFileExt ?: file.fileName.toString()) ?: "bin"
            val mediaType = runCatching { ContentType.parse(LocalBookFormats.mediaTypeFor(ext)) }
                .getOrDefault(ContentType.Application.OctetStream)
            val download = call.request.queryParameters["download"] == "1"
            val dispositionType = if (download) "attachment" else "inline"
            val displayName = "${shelf.name.replace(Regex("""[\r\n"\\/]"""), "_").ifBlank { bookId }}.$ext"
            val encodedName = URLEncoder.encode(displayName, StandardCharsets.UTF_8).replace("+", "%20")
            call.response.header(
                HttpHeaders.ContentDisposition,
                "$dispositionType; filename=\"$bookId.$ext\"; filename*=UTF-8''$encodedName",
            )
            val etag = shelf.localFileSha256 ?: withContext(Dispatchers.IO) { fileSha256(file) }
            val requestedVersion = call.request.queryParameters["v"]?.trim()?.lowercase()
            val cacheControl = if (requestedVersion != null && requestedVersion == etag.lowercase()) {
                "private, max-age=31536000, immutable"
            } else {
                "private, no-cache"
            }
            call.respondFileRange(
                file = file,
                contentType = mediaType,
                etag = etag,
                cacheControl = cacheControl,
                honorIfRange = true,
            )
        }
        get("/bookshelf/local-comic/pages") {
            if (auth.requireSession(call) == null) return@get
            val bookUrl = call.request.queryParameters["bookUrl"].orEmpty()
            val bookId = LocalBookFormats.extractBookId(bookUrl)
                ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("invalid_book", "无效的本地书籍标识"))
            val shelf = database.getBookshelf(LocalBookParser.LOC_BOOK_SOURCE_ID, bookUrl)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
            val file = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, shelf.localFileExt)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("file_missing", "原始文件不存在"))
            val ext = LocalBookFormats.normalizeExtension(shelf.localFileExt ?: file.fileName.toString())
            if (!LocalBookFormats.isComicArchive(ext)) {
                return@get call.respond(HttpStatusCode.BadRequest, ApiError("not_comic", "该书籍不是 CBZ/CBR 漫画归档"))
            }
            val fileVersion = shelf.localFileSha256 ?: withContext(Dispatchers.IO) { fileSha256(file) }
            val encodedBookUrl = URLEncoder.encode(bookUrl, StandardCharsets.UTF_8)
            val entries = withContext(Dispatchers.IO) {
                LocalBookExtendedParsers.listComicImageEntries(file, ext!!, fileVersion)
            }
            val pages = entries.mapIndexed { idx, name ->
                LocalComicPage(
                    index = idx,
                    name = name.replace('\\', '/').substringAfterLast('/'),
                    url = "/api/bookshelf/local-comic/page?bookUrl=$encodedBookUrl&index=$idx&v=$fileVersion",
                )
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-cache")
            call.respond(
                LocalComicPagesResponse(
                    bookUrl = bookUrl,
                    name = shelf.name,
                    totalPages = pages.size,
                    pages = pages,
                ),
            )
        }
        get("/bookshelf/local-comic/page") {
            if (auth.requireSession(call) == null) return@get
            val bookUrl = call.request.queryParameters["bookUrl"].orEmpty()
            val index = call.request.queryParameters["index"]?.toIntOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("invalid_index", "缺少有效页码"))
            val bookId = LocalBookFormats.extractBookId(bookUrl)
                ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("invalid_book", "无效的本地书籍标识"))
            val shelf = database.getBookshelf(LocalBookParser.LOC_BOOK_SOURCE_ID, bookUrl)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "本地书籍不存在"))
            val file = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, shelf.localFileExt)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("file_missing", "原始文件不存在"))
            val ext = LocalBookFormats.normalizeExtension(shelf.localFileExt ?: file.fileName.toString())
            if (!LocalBookFormats.isComicArchive(ext)) {
                return@get call.respond(HttpStatusCode.BadRequest, ApiError("not_comic", "该书籍不是 CBZ/CBR 漫画归档"))
            }
            val fileVersion = shelf.localFileSha256 ?: withContext(Dispatchers.IO) { fileSha256(file) }
            val requestedVersion = call.request.queryParameters["v"]?.trim()?.lowercase()
            if (requestedVersion != null && requestedVersion != fileVersion.lowercase()) {
                return@get call.respond(HttpStatusCode.Conflict, ApiError("version_mismatch", "本地漫画文件已更新，请刷新页面"))
            }
            val page = withContext(Dispatchers.IO) {
                LocalBookExtendedParsers.readComicPageBytes(file, ext!!, index, fileVersion)
            } ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("page_not_found", "漫画页不存在"))
            val cacheControl = if (requestedVersion != null) {
                "private, max-age=31536000, immutable"
            } else {
                "private, no-cache"
            }
            call.response.header(HttpHeaders.CacheControl, cacheControl)
            call.respondBytes(page.first, ContentType.parse(page.second))
        }
        /**
         * 从 **WebDAV 存储区**导入本地书籍（支持全部本地格式，复用流式校验与去重）。
         */
        post("/bookshelf/import-webdav") {
            if (auth.requireSession(call, true) == null) return@post
            val request = runCatching { call.receive<WebDavBookImportRequest>() }.getOrNull()
                ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_book", "缺少文件路径"))
                    return@post
                }
            val target = webDavStorage.resolve(request.path.trim('/'))
                ?: run {
                    call.respond(HttpStatusCode.Forbidden, ApiError("invalid_path", "文件路径不合法"))
                    return@post
                }
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "文件不存在"))
                return@post
            }
            val filename = target.fileName.toString()
            if (!LocalBookParser.isSupported(filename)) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("unsupported_format", "不支持的格式（仅支持 ${LocalBookParser.SUPPORTED_FORMATS}）：$filename"),
                )
                return@post
            }
            val ext = LocalBookFormats.normalizeExtension(filename)
            val maxBytes = LocalBookFormats.maxBytesFor(ext)
            val size = runCatching { Files.size(target) }.getOrDefault(0L)
            if (size > maxBytes) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("too_large", "文件超过 ${maxBytes / 1024 / 1024} MiB 上限"),
                )
                return@post
            }
            val item = withContext(Dispatchers.IO) {
                when (val stageResult = localBookImporter.stageExistingFile(filename, target)) {
                    is LocalBookImportService.StageResult.Failed -> stageResult.item
                    is LocalBookImportService.StageResult.Ok -> localBookImporter.importStagedFile(
                        staged = stageResult.staged,
                        requestedDeliveryMode = request.deliveryMode,
                        duplicateAction = request.duplicateAction,
                    )
                }
            }
            call.respond(LocalBookImportService.summarize(listOf(item)))
        }
        delete("/bookshelf") {
            if (auth.requireSession(call, true) == null) return@delete
            val sourceId = call.request.queryParameters["sourceId"]; val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识")); return@delete }
            bookCache.cancel(sourceId, bookUrl)
            if (sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) {
                val bookId = LocalBookFormats.extractBookId(bookUrl)
                localBookImporter.withLocalLock {
                    database.removeBookshelf(sourceId, bookUrl)?.let(coverCache::delete)
                    if (bookId != null) {
                        runCatching {
                            if (Files.isDirectory(localBooksDirectory, LinkOption.NOFOLLOW_LINKS)) {
                                Files.list(localBooksDirectory).use { stream ->
                                    stream.filter { it.fileName.toString().startsWith("$bookId.") }
                                        .forEach { Files.deleteIfExists(it) }
                                }
                            }
                        }
                    }
                }
                call.respond(HttpStatusCode.NoContent)
                return@delete
            }
            // Android `SourceCallBack.callBackBook(DEL_BOOK_SHELF)`：移出书架要通知书源。
            // 书上下文与书源定义必须在**删行之前**取（删完书名/变量就读不到了）；
            // 与 Android 一致，事件在后台触发、结果不参与响应。
            val callbackSourceJson = if (sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID) {
                null
            } else {
                database.getSource(sourceId)?.json
            }
            val callbackBookContext = callbackSourceJson?.let { runCatching { database.bookContext(sourceId, bookUrl) }.getOrNull() }
            database.removeBookshelf(sourceId, bookUrl)?.let(coverCache::delete)
            if (callbackSourceJson != null && callbackBookContext != null) {
                application.launch(Dispatchers.IO) {
                    runCatching { runner.runSourceCallback(callbackSourceJson, "delBookShelf", callbackBookContext) }
                }
            }
            // 媒体缓存（漫画图片 / 有声音频 / 正文插图）同样是"这本书的私有数据"：不跟着一起清，
            // 行与字节就会永久占盘，且书已不在书架 ⇒ 用户再也无法从任何界面回收
            // （反馈：「为什么书移出书架后漫画，音频，插图没有同步删了」）。
            // 单一入口见 [purgeBookMediaCaches]（批量移出也走它）；任何一类失败只记日志，不阻断移出书架。
            purgeBookMediaCaches(
                sourceId = sourceId,
                bookUrl = bookUrl,
                database = database,
                imageCache = imageCache,
                audioCache = audioCache,
                illustrationCache = illustrationCache,
                mangaPrefetch = mangaPrefetch,
                audioPrefetch = audioPrefetch,
                log = { message -> application.log.info(message) },
            )
            call.respond(HttpStatusCode.NoContent)
        }
        post("/bookshelf/cache") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookCacheRangeRequest>()
            if (
                request.chapterConcurrency != null &&
                request.chapterConcurrency !in BOOK_CACHE_MIN_CONCURRENCY..BOOK_CACHE_MAX_CONCURRENCY
            ) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError(
                        "invalid_cache_concurrency",
                        "章节并发数必须在 $BOOK_CACHE_MIN_CONCURRENCY 到 $BOOK_CACHE_MAX_CONCURRENCY 之间",
                    ),
                )
                return@post
            }
            val item = database.getBookshelf(request.sourceId, request.bookUrl)
                ?: return@post call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书籍不在书架中"))
            if (item.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID || item.bookUrl.startsWith("local://")) {
                database.ensureLocalBookStatusReady(item.sourceId, item.bookUrl)
                call.respond(HttpStatusCode.Accepted, mapOf("status" to "ready"))
                return@post
            }
            // 「缓存全本」必须按**书型**分发：漫画/有声的内容是图片/音频，正文缓存对它们
            // 只会去抓不存在的"正文"（实测:书架里漫画点缓存 ⇒ 0 章 + "N 章未缓存"）。
            // 与 GET /bookshelf/cached-chapters 的口径保持一致（那里也是按 kind 换数据源）。
            val from = request.startIndex ?: 0
            val ahead = when {
                request.endIndex != null -> (request.endIndex - from).coerceAtLeast(0)
                request.count != null -> (request.count - 1).coerceAtLeast(0)
                else -> Int.MAX_VALUE // 「全本」：服务端另有 MAX_AHEAD 上限
            }
            val pin = request.endIndex == null && request.count == null
            when (BookKind.from(database.getBookKind(item.sourceId, item.bookUrl))) {
                BookKind.COMIC -> {
                    val service = mangaPrefetch
                    if (service == null || !service.enabled) {
                        call.respond(HttpStatusCode.Accepted, mapOf("status" to "prefetch_disabled"))
                        return@post
                    }
                    val queued = service.enqueue(item.sourceId, item.bookUrl, from, ahead, pin)
                    if (pin && queued > 0) database.setMangaBookPinned(item.sourceId, item.bookUrl, true)
                    call.respond(
                        HttpStatusCode.Accepted,
                        mapOf("status" to if (queued > 0) "queued" else "nothing_to_prefetch"),
                    )
                }
                BookKind.AUDIO -> {
                    val service = audioPrefetch
                    if (service == null || !service.enabled) {
                        call.respond(HttpStatusCode.Accepted, mapOf("status" to "prefetch_disabled"))
                        return@post
                    }
                    val queued = service.enqueue(item.sourceId, item.bookUrl, from, ahead, pin)
                    call.respond(
                        HttpStatusCode.Accepted,
                        mapOf("status" to if (queued > 0) "queued" else "nothing_to_prefetch"),
                    )
                }
                BookKind.NOVEL -> {
                    bookCache.enqueue(CachedBookRequest(
                        item.sourceId,
                        item.bookUrl,
                        item.tocUrl,
                        request.startIndex,
                        request.endIndex,
                        request.count,
                        request.chapterConcurrency,
                    ))
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to "queued"))
                }
                // 本地书正文在导入时就已全部落库（上面的 isLocal 分支已经拦下），这里是**兜底**：
                // `book_kind='local'` 绝不能掉进 NOVEL 分支被排进"网络抓正文"队列。
                BookKind.LOCAL -> {
                    database.ensureLocalBookStatusReady(item.sourceId, item.bookUrl)
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to "ready"))
                }
            }
        }
        post("/bookshelf/cache/pause") {
            if (auth.requireSession(call, true) == null) return@post
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "缺少书籍标识"))
                return@post
            }
            if (BookKind.from(database.getBookKind(sourceId, bookUrl)) != BookKind.NOVEL) {
                call.respond(HttpStatusCode.BadRequest, ApiError("unsupported_book_kind", "仅文本书支持此缓存任务控制"))
                return@post
            }
            if (bookCache.pause(sourceId, bookUrl)) call.respond(mapOf("status" to "paused"))
            else call.respond(HttpStatusCode.NotFound, ApiError("cache_task_not_found", "缓存任务不存在"))
        }
        post("/bookshelf/cache/retry") {
            if (auth.requireSession(call, true) == null) return@post
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "缺少书籍标识"))
                return@post
            }
            if (BookKind.from(database.getBookKind(sourceId, bookUrl)) != BookKind.NOVEL) {
                call.respond(HttpStatusCode.BadRequest, ApiError("unsupported_book_kind", "仅文本书支持此缓存任务控制"))
                return@post
            }
            if (bookCache.retry(sourceId, bookUrl)) call.respond(HttpStatusCode.Accepted, mapOf("status" to "queued"))
            else call.respond(HttpStatusCode.NotFound, ApiError("cache_task_not_found", "可重试缓存任务不存在"))
        }
        post("/bookshelf/cache/ignore-failed-empty") {
            if (auth.requireSession(call, true) == null) return@post
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "缺少书籍标识"))
                return@post
            }
            val cacheError = database.bookCacheLastError(sourceId, bookUrl)
            if (cacheError.isNullOrBlank() || "正文规则未提取到内容" !in cacheError) {
                call.respond(
                    HttpStatusCode.Conflict,
                    ApiError("not_empty_content_failure", "当前缓存失败不是明确的空正文错误"),
                )
                return@post
            }
            val chapterUrl = cacheError
                .substringAfter("首条原因：", "")
                .substringBefore(": ")
                .trim()
            if (!chapterUrl.startsWith("http://", true) && !chapterUrl.startsWith("https://", true)) {
                call.respond(
                    HttpStatusCode.Conflict,
                    ApiError("failed_chapter_unresolved", "无法从缓存错误中定位失败章节"),
                )
                return@post
            }
            val title = database.ignoreBookCacheChapter(sourceId, bookUrl, chapterUrl, cacheError)
            if (title == null) {
                call.respond(
                    HttpStatusCode.NotFound,
                    ApiError("failed_chapter_not_in_toc", "当前目录中找不到该失败章节"),
                )
                return@post
            }
            if (!bookCache.retry(sourceId, bookUrl)) {
                database.setBookCacheState(sourceId, bookUrl, "idle", null)
            }
            call.respond(
                HttpStatusCode.Accepted,
                mapOf("status" to "queued", "title" to title),
            )
        }
        get("/bookshelf/cached-chapters") {
            if (auth.requireSession(call, false) == null) return@get
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识"))
                return@get
            }
            // 绿点的唯一口径：文本书看 "正文已缓存"，漫画看 "整章图片全部落盘"，
            // 有声书看 "整章音频分段全部落盘"（三者都是 state='ready' 的同一语义）。
            // 契约（路径 / 字段名）**完全不变**，只是服务端按 kind 换数据源 —— 前端与 SW 无需改。
            val cachedUrls = when (BookKind.from(database.getBookKind(sourceId, bookUrl))) {
                BookKind.COMIC -> database.listReadyMangaChapterUrls(sourceId, bookUrl)
                BookKind.AUDIO -> database.readyAudioChapters(sourceId, bookUrl)
                BookKind.NOVEL -> database.cachedChapterUrls(sourceId, bookUrl).toList()
                // 本地书（issue #66）：正文同样落在 `book_content_cache`（导入即写满），
                // 所以"已缓存章节"的绿点口径与文本一致 —— 不新增数据源、不让前端退化。
                BookKind.LOCAL -> database.cachedChapterUrls(sourceId, bookUrl).toList()
            }
            val total = database.getTocCache(sourceId, bookUrl)?.size ?: 0
            call.respond(CachedChaptersResponse(sourceId, bookUrl, cachedUrls, cachedUrls.size, total))
        }
        delete("/bookshelf/cache") {
            if (auth.requireSession(call, true) == null) return@delete
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            val clearData = call.request.queryParameters["clearData"]?.toBooleanStrictOrNull() ?: false
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识"))
                return@delete
            }
            // 取消也要按书型分发，否则漫画/有声"取消缓存"只是取消了一个并不存在的正文任务。
            when (BookKind.from(database.getBookKind(sourceId, bookUrl))) {
                BookKind.COMIC -> mangaPrefetch?.cancel(sourceId, bookUrl)
                BookKind.AUDIO -> audioPrefetch?.cancel(sourceId, bookUrl)
                BookKind.NOVEL -> bookCache.cancel(sourceId, bookUrl)
                // 本地书没有可取消的网络任务；真正的正文保护在 data 层
                // （`Database.clearBookCacheContent` 对本地书恒返回 0，防 UI 绕过）。
                BookKind.LOCAL -> Unit
            }
            if (clearData) {
                database.clearBookCacheContent(sourceId, bookUrl)
                // 正文的插图副本也一起清（只在服务器侧清缓存时做：浏览器侧缓存由前端自己清）
                illustrationCache?.deleteBook(sourceId, bookUrl)
            }
            call.respond(HttpStatusCode.NoContent)
        }
        post("/bookshelf/reclean") {
            if (auth.requireSession(call, true) == null) return@post
            val req = call.receive<BookRecleanRequest>()
            if (req.sourceId.isBlank() || req.bookUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_request", "缺少书籍标识"))
                return@post
            }
            val res = database.recleanBookCache(req.sourceId, req.bookUrl, runner.jsSandbox)
            call.respond(res)
        }
        post("/bookshelf/batch-reclean") {
            if (auth.requireSession(call, true) == null) return@post
            val req = call.receive<BatchBookRecleanRequest>()
            var totalRecleaned = 0
            val results = req.books.map { book ->
                val res = database.recleanBookCache(book.sourceId, book.bookUrl, runner.jsSandbox)
                totalRecleaned += res.recleanedChapters
                res
            }
            call.respond(BatchBookRecleanResponse(totalRecleaned, results))
        }
        /**
         * 补抓封面到本地缓存，并回写 `cover_key`。
         *
         * 用于修复「封面补抓逻辑上线之前导入的书架」——那些书的 `cover_key` 全为空，
         * 前端只能靠 `coverUrl` 直连；补抓完成后即切换为本地副本，不再依赖外部图床。
         * 传入 sourceId/bookUrl 则只补一本，否则补整架。
         *
         * `deep = true` 时改走**深度回源补抓**：这类书的 `cover_url` 往往是番茄（fqnovelpic）等
         * CDN 的**带签名地址、早已过期**，直接抓必然失败 ⇒ 先回书源取一份新地址再物化，
         * 并把新地址一并写回 `cover_url`（外链兜底也随之复活）。
         */
        post("/bookshelf/refresh-covers") {
            if (auth.requireSession(call, true) == null) return@post
            val req = runCatching { call.receive<CoverRefreshRequest>() }.getOrDefault(CoverRefreshRequest())
            val shelf = database.listBookshelf()
            val targets = shelf.filter { item ->
                item.coverKey.isNullOrBlank() &&
                    !item.coverUrl.isNullOrBlank() &&
                    (req.sourceId == null || item.sourceId == req.sourceId) &&
                    (req.bookUrl == null || item.bookUrl == req.bookUrl)
            }
            val skipped = shelf.size - targets.size
            // 封面可能有数 MB，串行补抓整架会很久；这里用信号量限并发，
            // 既压住耗时又不至于把图床/线程池打满。
            // 深度模式还会对每个目标各发一次「回源取详情」请求，同一上限一并约束。
            val refreshed = AtomicInteger()
            val failed = AtomicInteger()
            val resourced = AtomicInteger()
            val fetchDetailsForCover: (BookshelfItem) -> BookDetails? = { item ->
                fetchBookDetails(database, runner, item.sourceId, item.bookUrl)
            }
            // 封面解密（`coverDecodeJs`）与请求头都按**该书的书源**取：缺 Referer/Cookie 会 403，
            // 缺解密规则则解密封面直接落盘成坏图。
            val coverContextOf: (BookshelfItem) -> Pair<Map<String, String>, ImageByteDecoder?> = { item ->
                val record = database.getSource(item.sourceId)
                if (record == null) {
                    emptyMap<String, String>() to null
                } else {
                    runCatching { runner.mediaHeaders(record.json, item.sourceId) }.getOrDefault(emptyMap()) to
                        runCatching { runner.imageDecoder(record.json, isCover = true) }.getOrNull()
                }
            }
            coroutineScope {
                val gate = Semaphore(6)
                targets.map { item ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            if (req.deep) {
                                // 回源失败 / 取不到新地址 / 下载失败 ⇒ 只计失败并静默继续，绝不中断整批。
                                val freshUrl = resolveFreshCoverUrl(item, fetchDetailsForCover)
                                if (freshUrl == null) {
                                    failed.incrementAndGet()
                                } else {
                                    if (freshUrl != item.coverUrl) resourced.incrementAndGet()
                                    val (headers, decoder) = coverContextOf(item)
                                    val cached = materializeCover(database, coverCache, item, freshUrl, headers, decoder)
                                    if (cached != null) refreshed.incrementAndGet() else failed.incrementAndGet()
                                }
                            } else {
                                val url = item.coverUrl!!
                                // deep=false 也要带身份落盘：文件名与书目录用同一个书哈希
                                val identity = CoverBookRef(item.name, item.sourceId, item.bookUrl)
                                val (headers, decoder) = coverContextOf(item)
                                val cached = runCatching {
                                    coverCache.getIfCached(url, identity) ?: coverCache.cache(url, identity, headers, decoder)
                                }.getOrNull()
                                if (cached != null && database.updateBookshelfCover(item.sourceId, item.bookUrl, cached.key, cached.contentType)) {
                                    refreshed.incrementAndGet()
                                } else {
                                    failed.incrementAndGet()
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            call.respond(
                CoverRefreshResponse(
                    total = targets.size,
                    refreshed = refreshed.get(),
                    failed = failed.get(),
                    skipped = skipped,
                    resourced = resourced.get(),
                )
            )
        }
        /**
         * 封面**常驻自愈**：手动触发一轮（运维/验收入口）。
         *
         * 与 `POST /bookshelf/refresh-covers` 的区别（两者刻意分开，语义不同）：
         * - `refresh-covers` 是**一次性修复历史数据**，条件是「`cover_key` 为空**且**有 `cover_url`」；
         * - 本接口跑的是**常驻 worker 的同一轮逻辑**（[CoverSelfHeal.runOnce]），条件是
         *   「`cover_key` 为空 **或** `cover_key` 定位不到文件」—— 后者正是「后期封面丢了」
         *   （磁盘清理/误删/换卷），`refresh-covers` 永远修不到它（它按 `cover_key` 为空过滤）。
         *
         * 参数：`?limit=N` 覆盖单轮上限（默认 20，上限 500）。手动触发**忽略失败退避**
         * （用户点了"现在就补"不该被退避挡住），但不忽略单轮上限（那是防拖垮服务的资源上限）。
         *
         * 同步返回本轮结果（每轮最多 20 本、并发 6、单本 15s ⇒ 最坏约 50s，且只阻塞**这一次**管理请求）。
         */
        post("/bookshelf/self-heal-covers") {
            if (auth.requireSession(call, true) == null) return@post
            val worker = coverSelfHeal
                ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("selfheal_disabled", "封面自愈未启用"))
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, MAX_SELF_HEAL_LIMIT)
            val result = withContext(Dispatchers.IO) { worker.runOnce(force = true, limitOverride = limit) }
            call.respond(result)
        }
        /**
         * 用**存量原始文件**重新解析本地书，覆盖目录与正文缓存。
         *
         * 用于修复「解析器缺陷修复之前导入的本地书」：本地书的目录与正文是在**导入那一刻**
         * 解析落库的，因此解析器修好后老数据不会自动变好——EPUB 的正文段落在导入时已被
         * 压成单行、边界信息不可逆丢失，替换净化规则也救不回来，**只能重新解析**。
         * 原始文件一直保留在 [localBooksDirectory]（文件名 `<bookId>.<ext>`），
         * 所以就地重解析即可：用户不用重新上传，`local://<bookId>` 不变
         * ⇒ 书架元数据、分组、封面、阅读进度与书签全部延续。
         *
         * 幂等；默认处理全部本地书，传 `sourceId`/`bookUrl` 则只处理一本。
         */
        post("/bookshelf/reparse-local") {
            if (auth.requireSession(call, true) == null) return@post
            val req = runCatching { call.receive<LocalReparseRequest>() }.getOrDefault(LocalReparseRequest())
            val targets = database.listBookshelf().filter { item ->
                item.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID &&
                    item.bookUrl.startsWith("local://") &&
                    (req.sourceId == null || item.sourceId == req.sourceId) &&
                    (req.bookUrl == null || item.bookUrl == req.bookUrl)
            }
            // 一次重新解析要把整本书读进内存（EPUB 解压后可能上百 MB），串行执行即可；
            // 并发只会让多本大书同时展开，收益为零、内存风险实打实。
            val items = mutableListOf<LocalReparseItem>()
            for (item in targets) {
                val bookId = LocalBookFormats.extractBookId(item.bookUrl)
                if (bookId == null) {
                    items += LocalReparseItem(item.bookUrl, item.name, 0, "skipped", "本地书籍标识无效")
                    continue
                }
                val result = localBookImporter.withLocalLock {
                    val file = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, item.localFileExt)
                    if (file == null) {
                        LocalReparseItem(item.bookUrl, item.name, 0, "skipped", "原始文件已不在 local_books 目录")
                    } else {
                        runCatching {
                            val fileExt = LocalBookFormats.normalizeExtension(file.fileName.toString())
                            val size = Files.size(file)
                            val sha = fileSha256(file)
                            val parsed = LocalBookParser.parseFile(file.fileName.toString(), file)
                            Triple(parsed, sha, fileExt to size)
                        }.mapCatching { (parsed, sha, extSize) ->
                            database.replaceLocalBookCache(bookId, parsed, sha, extSize.first, extSize.second)
                        }.fold(
                            onSuccess = { chapters ->
                                if (chapters > 0) {
                                    LocalReparseItem(item.bookUrl, item.name, chapters, "reparsed")
                                } else {
                                    LocalReparseItem(item.bookUrl, item.name, 0, "skipped", "书籍不在书架中")
                                }
                            },
                            onFailure = { error ->
                                LocalReparseItem(item.bookUrl, item.name, 0, "failed", error.message ?: "重新解析失败")
                            },
                        )
                    }
                }
                items += result
            }
            call.respond(
                LocalReparseResponse(
                    total = targets.size,
                    reparsed = items.count { it.status == "reparsed" },
                    skipped = items.count { it.status == "skipped" },
                    failed = items.count { it.status == "failed" },
                    chapters = items.sumOf { it.chapters },
                    items = items,
                )
            )
        }
        put("/bookshelf/status") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<BookshelfStatusRequest>()
            if (request.sourceId.isBlank() || request.bookUrl.isBlank()) return@put call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识"))
            database.setBookshelfCompleted(request.sourceId, request.bookUrl, request.completed)?.let { call.respond(it) }
                ?: call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书籍不在书架中"))
        }
        put("/bookshelf/info") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<BookshelfInfoUpdateRequest>()
            if (request.sourceId.isBlank() || request.bookUrl.isBlank() || request.name.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "书名不能为空"))
                return@put
            }
            val identity = CoverBookRef(request.name, request.sourceId, request.bookUrl)
            val cover = request.coverUrl?.takeIf { it.isNotBlank() }?.let { url ->
                val record = database.getSource(request.sourceId)
                // 用户手填了封面地址 ⇒ 用本书源的 header/Cookie 与 `coverDecodeJs` 抓一次
                // （规则为空时 decoder 为 null，行为与之前一致）。
                val headers = record?.let { source -> runCatching { runner.mediaHeaders(source.json, request.sourceId) }.getOrDefault(emptyMap()) }.orEmpty()
                val decoder = record?.let { source -> runCatching { runner.imageDecoder(source.json, isCover = true) }.getOrNull() }
                runCatching { coverCache.cache(url, identity, headers, decoder) }.getOrNull()
            }
            // 改「书籍变量」= 换听书音色 ⇒ **必须让该书已登记的音频清单失效**。
            //
            // 为什么非做不可：音频是按 **URL 寻址**缓存的（换音色 ⇒ 换地址 ⇒ 换 key），
            // 而清单路由对「已登记」的章节**直接返回旧行、不再回源解析**
            // —— 不失效的话，用户切了音色却发现**已打开过的章节还是旧音色**（且毫无提示）。
            // 这里只在值**确实变了**时才删，避免"只改书名点保存"白清一遍缓存。
            val beforeCustom = if (request.customVariable != null) {
                database.getBookVariables(request.sourceId, request.bookUrl)[Database.CUSTOM_VARIABLE_KEY]
            } else null
            database.updateBookshelfInfo(request, cover)?.let { updated ->
                // 上传的封面在写入那一刻还不知道属于哪本书（文件名是 `未命名 (key).扩展名`），
                // 与书籍关联的这一刻才知道 ⇒ 在这里归位成 `书名 (书哈希).扩展名`（只改名，不重写内容）。
                request.coverKey?.takeIf { it.isNotBlank() }?.let { coverCache.adopt(it, identity) }
                if (request.customVariable != null) {
                    val afterCustom = database.getBookVariables(request.sourceId, request.bookUrl)[Database.CUSTOM_VARIABLE_KEY]
                    if (beforeCustom != afterCustom) {
                        // 连磁盘文件一起释放（AudioCache.deleteBook 内部会 releaseFiles）
                        runCatching { audioCache.deleteBook(request.sourceId, request.bookUrl) }
                    }
                }
                call.respond(updated)
            } ?: call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书籍不在书架中"))
        }
        post("/bookshelf/switch-source") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookshelfSourceSwitchRequest>()
            val book = request.book
            if (request.oldSourceId.isBlank() || request.oldBookUrl.isBlank() || book.sourceId.isBlank() || book.bookUrl.isBlank() || book.name.isBlank() || book.tocUrl.isBlank()) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "书架数据无效")); return@post }
            val altList = (request.alternateSources ?: emptyList()) + (book.alternateSources ?: emptyList())
            val cover = tryCacheCover(
                coverCache, book.coverUrl, altList,
                CoverBookRef(book.name, book.sourceId, book.bookUrl),
                database, runner,
            )
            val bookKind = database.getSource(book.sourceId)?.let { BookKind.fromSourcePayload(it.json).name.lowercase() } ?: "novel"
            val bookWithKind = book.copy(bookKind = bookKind)
            bookCache.cancel(request.oldSourceId, request.oldBookUrl)
            // 换源要把阅读进度带过去（Android `BookInfoViewModel.saveBook` 用同名同作者的书
            // 回填 `durChapterIndex`/`durChapterPos`）。库内重映射（靠新源目录缓存）在
            // `switchBookshelf` 里做；这里先取旧进度，供"新源目录尚未缓存"时现场补一次。
            val oldProgress = database.getProgress(request.oldSourceId, request.oldBookUrl)
            val (item, orphan) = try {
                database.switchBookshelf(request.oldSourceId, request.oldBookUrl, bookWithKind, cover, request.alternateSources,
                    kindleSync?.sourceSwitchIdentity(request.oldSourceId, request.oldBookUrl, book.sourceId, book.bookUrl))
            } catch (error: KindleSyncException) {
                call.respond(HttpStatusCode.fromValue(error.status), ApiError(error.code, error.message ?: error.code))
                return@post
            }
            orphan?.let(coverCache::delete)
            // 新源目录还没缓存时，进度没法在库内重映射（没有章节地址可写）。此时用新源目录
            // **现场定位**同下标（退化为同标题）章节；取目录失败只丢进度，绝不阻断换源本身。
            val switched = if (oldProgress != null && item.chapterIndex == null) {
                runCatching { adoptProgressOnSwitch(oldProgress, item, database, runner) }.getOrNull() ?: item
            } else {
                item
            }
            call.respond(switched)
        }
        get("/bookshelf/groups") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listBookGroups())
        }
        post("/bookshelf/groups") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookGroupCreateRequest>()
            if (request.name.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "分组名称不能为空"))
                return@post
            }
            try {
                val group = database.createBookGroup(request.name)
                call.respond(HttpStatusCode.Created, group)
            } catch (e: Exception) {
                call.respond(HttpStatusCode.Conflict, ApiError("group_exists", e.message ?: "分组已存在或创建失败"))
            }
        }
        put("/bookshelf/groups/rename") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<BookGroupRenameRequest>()
            if (request.oldName.isBlank() || request.newName.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "分组名称不能为空"))
                return@put
            }
            try {
                val updated = database.renameBookGroup(request.oldName, request.newName)
                call.respond(updated)
            } catch (_: NoSuchElementException) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "原分组不存在"))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadRequest, ApiError("group_error", e.message ?: "重命名分组失败"))
            }
        }
        put("/bookshelf/groups/order") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<BookGroupsOrderRequest>()
            val groups = database.updateBookGroupsOrder(request.groupNames)
            call.respond(groups)
        }
        delete("/bookshelf/groups") {
            if (auth.requireSession(call, true) == null) return@delete
            val name = call.request.queryParameters["name"]
            if (name.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "分组名称不能为空"))
                return@delete
            }
            if (database.deleteBookGroup(name)) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "分组不存在"))
            }
        }
        put("/bookshelf/group") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<BookGroupUpdateRequest>()
            if (request.sourceId.isBlank() || request.bookUrl.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_bookshelf", "缺少书籍标识"))
                return@put
            }
            database.updateBookGroup(request.sourceId, request.bookUrl, request.groupName)?.let { call.respond(it) }
                ?: call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书籍不在书架中"))
        }
        post("/bookshelf/batch") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<BookshelfBatchRequest>()
            if (request.items.isEmpty()) {
                call.respond(mapOf("affected" to 0))
                return@post
            }
            if (request.action == "delete") {
                for (item in request.items) {
                    bookCache.cancel(item.sourceId, item.bookUrl)
                }
            }
            val affected = database.batchBookshelfOperation(request) { orphanKey ->
                coverCache.delete(orphanKey)
            }
            // 批量移出与单本移出是**同一语义**（这本书不再属于书架）⇒ 媒体缓存必须一起清，
            // 且必须复用同一个入口（见 [purgeBookMediaCaches]），否则两条路径迟早再次分叉。
            if (request.action == "delete") {
                request.items.forEach { item ->
                    purgeBookMediaCaches(
                        sourceId = item.sourceId,
                        bookUrl = item.bookUrl,
                        database = database,
                        imageCache = imageCache,
                        audioCache = audioCache,
                        illustrationCache = illustrationCache,
                        mangaPrefetch = mangaPrefetch,
                        audioPrefetch = audioPrefetch,
                        log = { message -> application.log.info(message) },
                    )
                }
            }
            call.respond(mapOf("affected" to affected))
        }
        post("/covers/upload") {
            if (auth.requireSession(call, true) == null) return@post
            val multipart = call.receiveMultipart()
            var uploadedKey: String? = null
            var uploadedType: String? = null
            var errorMsg: String? = null

            multipart.forEachPart { part ->
                if (part is PartData.FileItem && uploadedKey == null) {
                    val bytes = part.streamProvider().readBytes()
                    if (bytes.size > 5 * 1024 * 1024) {
                        errorMsg = "封面文件不能超过 5MB"
                    } else if (bytes.isEmpty()) {
                        errorMsg = "封面文件不能为空"
                    } else {
                        val detectedType = coverCache.detectImageContentType(bytes)
                        if (detectedType == null) {
                            errorMsg = "仅支持常见图片格式（JPG、PNG、GIF、WebP、BMP）"
                        } else {
                            val key = coverCache.saveCoverBytes(bytes, detectedType)
                            database.recordCoverCache(key, detectedType)
                            uploadedKey = key
                            uploadedType = detectedType
                        }
                    }
                }
                part.dispose()
            }

            if (errorMsg != null) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_cover", errorMsg))
            } else if (uploadedKey != null && uploadedType != null) {
                call.respond(CoverUploadResponse(
                    coverKey = uploadedKey,
                    contentType = uploadedType,
                    url = "/api/covers/$uploadedKey"
                ))
            } else {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_cover", "未选择上传的封面文件"))
            }
        }
        get("/covers/{key}") {
            if (auth.requireSession(call) == null) return@get
            val key = call.parameters["key"] ?: return@get call.respond(HttpStatusCode.NotFound)
            val file = coverCache.file(key) ?: return@get call.respond(HttpStatusCode.NotFound)
            val type = database.coverContentType(key)?.let(ContentType::parse) ?: ContentType.Application.OctetStream
            // 封面 URL 里带的就是**内容哈希**（`cover_key = sha256(字节)`）⇒ 同一个 key 的内容永不改变，
            // 因此这里可以声明「永不过期」：一年 + immutable，浏览器与中间层都不再回源校验。
            // 之前是 7 天，纯属白跑请求；服务端本地副本本身也不会被淘汰（CoverCache 只有单文件 5 MiB 上限，
            // delete() 只用于孤儿清理）⇒ 真正意义的「服务器缓存、永不过期」。
            // 注：直接写头值，避免依赖 Ktor 版本里 CacheControl 的 immutable 支持差异。
            call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            call.respond(LocalFileContent(file.toFile(), type))
        }
        get("/reading-progress") {
            if (auth.requireSession(call) == null) return@get
            val sourceId = call.request.queryParameters["sourceId"]
            val bookUrl = call.request.queryParameters["bookUrl"]
            if (sourceId.isNullOrBlank() || bookUrl.isNullOrBlank()) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_progress", "缺少 sourceId 或 bookUrl")); return@get }
            database.getProgress(sourceId, bookUrl)?.let { call.respond(it) } ?: call.respond(HttpStatusCode.NoContent)
        }
        put("/reading-progress") {
            if (auth.requireSession(call, true) == null) return@put
            val progress = call.receive<ReadingProgress>()
            // 有声书走 `position_ms`（毫秒），**因此这里刻意不动既有的 0..1 校验**
            // ——`scrollPosition` 仍然是比例语义，毫秒绝不塞进它（G2 §8 的裁决）。
            if (progress.sourceId.isBlank() || progress.bookUrl.isBlank() || progress.chapterUrl.isBlank() || progress.chapterIndex < 0 || !progress.scrollPosition.isFinite() || progress.scrollPosition !in 0.0..1.0 || (progress.positionMs != null && progress.positionMs < 0)) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_progress", "阅读进度无效")); return@put }
            val saved = database.saveProgress(progress)
            // 顺带把进度镜像到手机端的 bookProgress 文件（失败静默，绝不影响阅读保存）
            syncProgressToFile(saved, progress.chapterTitle)
            call.respond(saved)
        }

        // ------------------------------------------------------------------
        // 书籍进度同步（Legado 手机端 bookProgress 文件夹）
        // ------------------------------------------------------------------
        get("/progress-sync/settings") {
            if (auth.requireSession(call) == null) return@get
            val dir = progressSync.directory()
            call.respond(
                ProgressSyncSettings(
                    directoryName = progressSync.directoryName(),
                    directoryPath = dir?.toString(),
                    available = dir != null,
                    fileCount = dir?.let { d -> runCatching { Files.list(d).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.count().toInt() } }.getOrDefault(0) } ?: 0,
                )
            )
        }
        put("/progress-sync/settings") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<ProgressSyncSettingsUpdate>()
            val saved = progressSync.setDirectoryName(request.directoryName)
            val dir = progressSync.directory()
            call.respond(
                ProgressSyncSettings(
                    directoryName = saved,
                    directoryPath = dir?.toString(),
                    available = dir != null,
                    fileCount = dir?.let { d -> runCatching { Files.list(d).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.count().toInt() } }.getOrDefault(0) } ?: 0,
                )
            )
        }
        /**
         * 打开书时合并进度：比较数据库与进度文件的时间戳，取更新的那个。
         *
         * 章节对齐用 `BookProgressSync.alignChapter`（index 为主 + 标题规范化匹配），
         * 因为换源后章节数可能不同，单纯按下标会错位。
         */
        post("/progress-sync/merge") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<ProgressMergeRequest>()
            val shelf = database.getShelfBookByUrl(request.bookUrl)
            val dbProgress = database.getProgress(request.sourceId, request.bookUrl)
            val kind = request.bookKind?.takeIf { it.isNotBlank() } ?: shelf?.bookKind

            // 没有章节列表就无法做标题对齐；此时直接返回数据库进度
            val chapters = request.chapters
            val fileProgress = if (shelf != null) progressSync.read(shelf.name, shelf.author, kind) else null

            if (fileProgress == null || chapters.isEmpty()) {
                call.respond(ProgressMergeResponse(source = "database", progress = dbProgress, fileFound = fileProgress != null))
                return@post
            }

            val fileIndex = progressSync.alignChapter(chapters, fileProgress.chapterIndex, fileProgress.chapterTitle)

            if (fileIndex == null) {
                call.respond(ProgressMergeResponse(source = "database", progress = dbProgress, fileFound = true))
                return@post
            }

            // ------------------------------------------------------------------
            // 冲突消解：**与手机端 `syncBookProgress`（ReadBookLoadDelegate.kt:297）完全一致**
            //
            // 手机端原逻辑：
            //   if (远端 idx < 本地 idx || (idx 相同 && 远端 pos < 本地 pos)) → 不采纳
            //   else                                                       → setProgress(远端)
            // 即「**取更大的 idx**；idx 相同则取更大的 pos；两者都相等则视为无变化」。
            //
            // 为什么不比 `durChapterTime`（实测 ）：
            // 手机的 `durChapterTime` 是「阅读时刻」而非「写入时刻」，
            // 且**全仓 90+ 处引用无一处用它做冲突比较**（只用于书架排序与写库防抖）。
            // 观测到云游异世界 `326 → 329 → 328`：用户回翻时**时间戳更新但 idx 倒退**，
            // 若按"时间戳更新就采纳"，网页进度会跟着往回跳。
            // ------------------------------------------------------------------
            val dbIndex = dbProgress?.chapterIndex
            // 手机侧「本地 pos」对应我们的 scrollPosition（两者语义不同，`> 0` 视为"有进度"）
            val localHasPosition = dbProgress?.positionStarted == true || (dbProgress?.scrollPosition ?: 0.0) > 0.0
            val remoteHasPosition = fileProgress.chapterPos > 0
            val fileWins = when {
                dbIndex == null -> true                                  // 本地没有进度 → 用文件的
                fileIndex > dbIndex -> true                              // 远端更靠后 → 采纳
                fileIndex < dbIndex -> false                             // 远端更靠前 → 保留本地
                else -> remoteHasPosition && !localHasPosition           // idx 相同 → 比 pos
            }

            if (fileWins) {
                // 采纳文件进度并写回数据库
                val aligned = chapters[fileIndex]
                val merged = database.saveProgress(
                    ReadingProgress(
                        sourceId = request.sourceId,
                        bookUrl = request.bookUrl,
                        chapterUrl = aligned.url,
                        chapterIndex = fileIndex,
                        scrollPosition = dbProgress?.scrollPosition ?: 0.0,
                        positionStarted = remoteHasPosition,
                        positionMs = if (kind == "audio") fileProgress.chapterPos.toLong().takeIf { it > 0 } ?: dbProgress?.positionMs else null,
                        chapterTitle = aligned.title,
                        bookKind = kind,
                    )
                )
                call.respond(ProgressMergeResponse(source = "file", progress = merged, fileFound = true, alignedIndex = fileIndex))
            } else {
                call.respond(ProgressMergeResponse(source = "database", progress = dbProgress, fileFound = true, alignedIndex = fileIndex))
            }
        }
}
