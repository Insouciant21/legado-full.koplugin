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


internal fun Route.registerSourceRoutes(ctx: ApiRouteContext) {
    val database = ctx.database
    val auth = ctx.auth
    val runner = ctx.runner
    val subscriptions = ctx.subscriptions
    val illustrationCache = ctx.illustrationCache
    val browserRuntime = ctx.browserRuntime
    val bookshelfRefresh = ctx.bookshelfRefresh
    val webView = ctx.webView
    val networkImport = ctx.networkImport

    suspend fun refreshSourceLoginBook(
        source: SourceRecord,
        book: BookContext,
        chapter: Chapter?,
        targets: Set<SourceLoginRefreshTarget>,
        previousVariables: Map<String, String>,
    ): SourceLoginBookRefresh? {
        if (book.variables != previousVariables) database.persistBookVariables(book)
        if (targets.isEmpty() && book.variables == previousVariables) return null

        val errors = mutableListOf<String>()
        suspend fun <T : Any> refresh(label: String, block: suspend () -> T): T? = try {
            withTimeoutOrNull(CHAPTERS_TIMEOUT_MS) { block() }
                ?: throw RuleExecutionException("请求超时")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            errors.add("$label：${error.message ?: "请求失败"}")
            null
        }

        val details = if (SourceLoginRefreshTarget.DETAILS in targets) refresh("刷新书籍详情失败") {
            runInterruptible(Dispatchers.IO) {
                fetchBookDetails(database, runner, source.id, book.bookUrl, book)
                    ?: throw RuleExecutionException("书籍详情不存在")
            }
        } else null
        details?.tocUrl?.takeIf { it.isNotBlank() }?.let { book.tocUrl = it }

        val content = if (SourceLoginRefreshTarget.CONTENT in targets && chapter != null &&
            !chapter.isVolume && book.kind != BookKind.COMIC.wire && book.kind != BookKind.AUDIO.wire
        ) refresh("刷新当前章节失败") {
            val fresh = runInterruptible(Dispatchers.IO) {
                runner.content(source.json, chapter.url, book.name, book)
            }
            if (fresh.content.isBlank()) throw RuleExecutionException("正文为空")
            currentCoroutineContext().ensureActive()
            database.cacheBookContent(source.id, book.bookUrl, chapter.url, fresh, reconcileProgress = true)
            runCatching {
                illustrationCache?.registerFromContent(source.id, book.bookUrl, chapter.url, chapter.index, fresh.content)
            }
            database.persistBookVariables(book)
            fresh
        } else null

        val chapters = if (SourceLoginRefreshTarget.TOC in targets) refresh("刷新目录失败") {
            bookshelfRefresh.refreshToc(source, book)
        } else null

        return SourceLoginBookRefresh(
            details = details,
            chapters = chapters,
            tocUrl = book.tocUrl.takeIf { chapters != null },
            content = content,
            variables = book.variables.toMap().takeIf { it != previousVariables },
            errors = errors,
        )
    }


        route("/settings") {
            get("/locale") {
                val locale = database.getSetting("locale")
                call.respond(LocaleSettingResponse(locale = locale))
            }
            put("/locale") {
                if (auth.requireSession(call, csrfRequired = true) == null) return@put
                val req = runCatching { call.receive<LocaleSettingRequest>() }.getOrNull()
                val normalized = ServerMessages.normalizeLocale(req?.locale)
                if (normalized == null) {
                    call.respondApiError(HttpStatusCode.BadRequest, "invalid_locale", "不支持的语言代码")
                    return@put
                }
                database.setSetting("locale", normalized)
                call.application.log.info("server locale setting updated to: {}", normalized)
                call.respond(LocaleSettingResponse(locale = normalized))
            }
        }
        get("/sources") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listSources(call.request.queryParameters["q"]))
        }
        post("/sources") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<SourceWriteRequest>()
            try {
                val parsed = SourceCodec.parse(request.json)
                if (database.getSource(parsed.id) != null) {
                    call.respond(HttpStatusCode.Conflict, ApiError("source_exists", "相同地址的书源已存在"))
                    return@post
                }
                val created = database.saveSource(parsed, null)
                runner.invalidateExploreCache(created.id)
                call.application.log.info("source created: {}", created.id)
                call.respond(HttpStatusCode.Created, created)
            } catch (error: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_source", error.message ?: "书源无效"))
            }
        }
        get("/sources/picker") {
            if (auth.requireSession(call) == null) return@get
            val groups = call.request.queryParameters.getAll("group").orEmpty()
            call.respond(database.searchSourcePicker(call.request.queryParameters["q"], groups))
        }
        post("/sources/batch") {
            if (auth.requireSession(call, true) == null) return@post
            val req = call.receive<BatchSourceRequest>()
            if (req.ids.isEmpty()) {
                call.respondApiError(HttpStatusCode.BadRequest, "empty_selection", "请先选择需要操作的书源")
                return@post
            }
            try {
                val count = database.batchUpdateSources(req.ids, req.action, req.group)
                if (req.action == "delete") {
                    runner.invalidateExploreMemoryCache(req.ids)
                }
                val msg = when (req.action) {
                    "enable" -> "已成功启用 $count 个书源"
                    "disable" -> "已成功停用 $count 个书源"
                    "delete" -> "已成功删除 $count 个书源"
                    "set_group" -> if (req.group.isNullOrBlank()) "已清空 $count 个书源的分组" else "已将 $count 个书源移至分组“${req.group}”"
                    else -> "已处理 $count 个书源"
                }
                call.application.log.info("source batch operation: action={}, count={}", req.action, count)
                call.respond(BatchSourceResponse(ok = true, affected = count, action = req.action, message = msg))
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_action", error.message ?: "无效的批量操作")
            } catch (error: Throwable) {
                call.application.log.error("source batch operation failed", error)
                call.respondApiError(HttpStatusCode.InternalServerError, "batch_failed", error.message ?: "批量操作失败")
            }
        }
        post("/sources/health-check") {
            if (auth.requireSession(call) == null) return@post
            val req = runCatching { call.receive<SourceHealthCheckRequest>() }.getOrElse { SourceHealthCheckRequest() }
            val timeoutMs = req.timeoutMs.coerceIn(1000L, 10000L)
            val allSources = database.listSources(null)
            val targetSources = if (!req.ids.isNullOrEmpty()) {
                val idSet = req.ids.toSet()
                allSources.filter { it.id in idSet }
            } else {
                allSources
            }

            val startTotalNs = System.nanoTime()
            val semaphore = Semaphore(8)
            val probeClient = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofMillis(timeoutMs))
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .build()

            val results = coroutineScope {
                targetSources.map { summary ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val record = database.getSource(summary.id)
                            if (record == null) {
                                SourceHealthCheckItem(
                                    id = summary.id,
                                    name = summary.name,
                                    ok = false,
                                    latencyMs = 0L,
                                    statusCode = 0,
                                    statusCategory = "failed",
                                    error = "书源记录不存在",
                                )
                            } else {
                                probeSingleSourceHealth(probeClient, summary.id, summary.name, record.json, timeoutMs)
                            }
                        }
                    }
                }.awaitAll()
            }
            val totalDurationMs = (System.nanoTime() - startTotalNs) / 1_000_000
            val successCount = results.count { it.statusCategory == "valid" }
            val slowCount = results.count { it.statusCategory == "slow" }
            val failedCount = results.count { it.statusCategory == "failed" || it.statusCategory == "blocked" }

            call.respond(
                SourceHealthCheckResponse(
                    total = results.size,
                    successCount = successCount,
                    slowCount = slowCount,
                    failedCount = failedCount,
                    durationMs = totalDurationMs,
                    results = results,
                )
            )
        }
        // Android「校验书源」：按 CheckSourceService 的完整链路校验（搜索→发现→详情→目录→正文），
        // 与只探连通性的 /sources/health-check 是两件事。默认把结论写回书源（失效分组 / respondTime /
        // `// Error:` 注释），可用 options.applyResult=false 只取报告。
        post("/sources/check") {
            if (auth.requireSession(call, true) == null) return@post
            val request = runCatching { call.receive<SourceCheckRequest>() }.getOrElse { SourceCheckRequest() }
            val allSources = database.listSources(null)
            val targetSources = if (!request.ids.isNullOrEmpty()) {
                val idSet = request.ids.toSet()
                allSources.filter { it.id in idSet }
            } else {
                allSources
            }

            val startTotalNs = System.nanoTime()
            val checker = SourceChecker(runner, database)
            val results = boundedConcurrentMap(targetSources, sourceSearchConcurrency()) { summary ->
                withContext(Dispatchers.IO) {
                    val record = database.getSource(summary.id)
                    if (record == null) {
                        SourceChecker.failureResult(summary.id, summary.name, request.options.keyword, "书源记录不存在")
                    } else {
                        runCatching { checker.check(record.json, request.options) }.getOrElse { error ->
                            SourceChecker.failureResult(
                                summary.id,
                                summary.name,
                                request.options.keyword,
                                error.message ?: error.javaClass.simpleName,
                            )
                        }
                    }
                }
            }
            val totalDurationMs = (System.nanoTime() - startTotalNs) / 1_000_000
            call.respond(
                SourceCheckResponse(
                    total = results.size,
                    passed = results.count { it.ok },
                    failed = results.count { !it.ok },
                    durationMs = totalDurationMs,
                    results = results,
                )
            )
        }
        get("/sources/export") {
            if (auth.requireSession(call) == null) return@get
            call.respondText(
                text = Json.encodeToString(database.exportSources(call.request.queryParameters.getAll("id"))),
                contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
            )
        }
        // 书源分组：列表 / 改名 / 删除。分组是书源自带的字符串元数据（Legado 的 `bookSourceGroup`），
        // 因此这里的写操作只改 `source.source_group`，**永不删除书源本身**。
        get("/source-groups") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listSourceGroups())
        }
        put("/source-groups/rename") {
            if (auth.requireSession(call, true) == null) return@put
            val request = call.receive<SourceGroupRenameRequest>()
            val from = request.from.trim()
            val to = request.to.trim()
            if (from.isEmpty() || to.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "分组名称不能为空"))
                return@put
            }
            if (to.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true)) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "不能使用系统保留字「$to」作为分组名称"))
                return@put
            }
            if (from.equals(to, ignoreCase = true)) {
                call.respond(SourceGroupMutationResponse(ok = true, affected = 0, message = "分组名未变化"))
                return@put
            }
            val affected = database.renameSourceGroup(from, to)
            if (affected == 0) {
                call.respond(HttpStatusCode.NotFound, ApiError("group_not_found", "分组「$from」不存在"))
                return@put
            }
            call.application.log.info("source group renamed: {} -> {} ({} sources)", from, to, affected)
            call.respond(SourceGroupMutationResponse(ok = true, affected = affected, message = "已将 $affected 个书源从「$from」移到分组「$to」"))
        }
        delete("/source-groups") {
            if (auth.requireSession(call, true) == null) return@delete
            val name = call.request.queryParameters["name"]?.trim()
            if (name.isNullOrEmpty()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_group", "分组名称不能为空"))
                return@delete
            }
            val affected = database.clearSourceGroup(name)
            if (affected == 0) {
                call.respond(HttpStatusCode.NotFound, ApiError("group_not_found", "分组「$name」不存在"))
                return@delete
            }
            call.application.log.info("source group cleared: {} ({} sources)", name, affected)
            call.respond(SourceGroupMutationResponse(ok = true, affected = affected, message = "已删除分组「$name」，$affected 个书源变为未分组（书源未被删除）"))
        }
        post("/sources/import") {
            if (auth.requireSession(call, true) == null) return@post
            // 新源沿用文件分组；已有源保留当前分组，仅用文件分组补齐空值。
            // （手机备份导入走 BackupImporter，那条路径仍以备份中的分组为准确覆盖。）
            val response = database.importSources(call.receive<ImportRequest>().sources, applyGroups = false)
            runner.invalidateExploreMemoryCache()
            call.application.log.info("source import completed: imported={}, updated={}, skipped={}", response.imported, response.updated, response.skipped)
            call.respond(response)
        }
        /**
         * 网络书源导入：**预览**。
         *
         * 由服务端代抓（浏览器跨域 + 信任边界）→ 逐条试解析 → 只回传元数据与
         * 一次性票据；完整书源原文留在 [networkImport] 的内存缓存里等 commit。
         */
        post("/sources/import-url/preview") {
            if (auth.requireSession(call, true) == null) return@post
            val request = runCatching { call.receive<NetworkImportPreviewRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(networkImport.preview(request.url))
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            }
        }
        /**
         * 本地书源文件：**预览**。
         *
         * 与网络导入共用 [NetworkSourceImport.buildPreview] 的解析与判定，只是内容来自
         * 浏览器读出的文件而不是服务端代抓 —— 两条路的「新增 / 更新 / 不可导入」口径、
         * 名称兜底的 id 改写、以及凭票据落库的流程完全一致。
         */
        post("/sources/import-json/preview") {
            if (auth.requireSession(call, true) == null) return@post
            val request = runCatching { call.receive<LocalSourcePreviewRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(networkImport.previewLocal(request.content, request.label))
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            }
        }
        /**
         * 网络书源导入：**确认落库**。
         *
         * `selected` 是预览列表下标；`group` 为空表示不改动分组（新源落「未分组」）。
         */
        post("/sources/import-url/commit") {
            if (auth.requireSession(call, true) == null) return@post
            val request = runCatching { call.receive<NetworkImportCommitRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                val resp = networkImport.commit(request.token, request.selected, request.group)
                runner.invalidateExploreMemoryCache()
                call.respond(resp)
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_source", error.message ?: "书源无效")
            }
        }
        route("/sources/{id}") {
            get {
                if (auth.requireSession(call) == null) return@get
                val source = database.getSource(call.parameters["id"]!!)
                if (source == null) call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")) else call.respond(source)
            }
            put {
                if (auth.requireSession(call, true) == null) return@put
                val request = call.receive<SourceWriteRequest>()
                try {
                    val saved = database.saveSource(SourceCodec.parse(request.json), request.version)
                    runner.invalidateExploreCache(saved.id)
                    call.respond(saved)
                    call.application.log.info("source updated: {}", call.parameters["id"])
                }
                catch (_: VersionConflict) { call.respond(HttpStatusCode.Conflict, ApiError("version_conflict", "书源已在其他页面更新，请刷新后重试")) }
                catch (error: IllegalArgumentException) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_source", error.message ?: "书源无效")) }
            }
            delete {
                if (auth.requireSession(call, true) == null) return@delete
                val sourceId = call.parameters["id"]!!
                if (database.deleteSource(sourceId)) {
                    runner.invalidateExploreCache(sourceId)
                    call.application.log.info("source deleted: {}", sourceId)
                    call.respond(HttpStatusCode.NoContent)
                } else call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            }
            post("/validate") {
                if (auth.requireSession(call, true) == null) return@post
                val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@post }
                call.respond(SourceCodec.validate(source.json))
            }
            get("/variable") {
                if (auth.requireSession(call) == null) return@get
                val sourceId = call.parameters["id"]!!
                val source = database.getSource(sourceId) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@get }
                val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                val comment = (sourceObj?.get("variableComment") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val variable = database.getSourceVariable(sourceId)
                call.respond(SourceVariableResponse(sourceId = sourceId, variable = variable, comment = comment))
            }
            put("/variable") {
                if (auth.requireSession(call, true) == null) return@put
                val sourceId = call.parameters["id"]!!
                val source = database.getSource(sourceId) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@put }
                val req = call.receive<SourceVariableRequest>()
                val cleaned = req.variable?.takeIf { it.isNotEmpty() }
                database.saveSourceVariable(sourceId, cleaned)
                runner.invalidateExploreCache(sourceId)
                val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                val comment = (sourceObj?.get("variableComment") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                call.respond(SourceVariableResponse(sourceId = sourceId, variable = cleaned, comment = comment))
            }
            get("/debug") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@get }
                call.response.cacheControl(CacheControl.NoStore(null)); call.response.headers.append(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
                call.respondTextWriter(ContentType.Text.EventStream) {
                    write("event: start\ndata: ${jsonEvent("开始调试 ${source.id}")}\n\n"); flush(); delay(20)
                    val validation = SourceCodec.validate(source.json)
                    if (!validation.valid) write("event: error\ndata: ${jsonEvent(validation.errors.joinToString())}\n\n")
                    else {
                        val keyword = call.request.queryParameters["keyword"] ?: "测试"
                        runCatching { runner.search(source.json, keyword) }
                            .onSuccess { results -> write("event: result\ndata: ${jsonEvent("搜索完成：${results.size} 项")}\n\n") }
                            .onFailure { error -> write("event: error\ndata: ${jsonEvent(error.message ?: "执行失败")}\n\n") }
                    }
                    flush()
                }
            }
            get("/login-ui") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@get }
                val items = runCatching { runner.parseLoginUi(source.json) }.getOrElse { error ->
                    call.respond(HttpStatusCode.BadRequest, ApiError("login_ui_invalid", error.message ?: "登录界面解析失败"))
                    return@get
                }
                val state = database.getSourceLoginState(source.id)
                val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                val sourceName = (sourceObj?.get("bookSourceName") as? JsonPrimitive)?.contentOrNull ?: source.id
                val loginUrl = (sourceObj?.get("loginUrl") as? JsonPrimitive)?.contentOrNull
                call.respond(
                    SourceLoginUiResponse(
                        sourceId = source.id,
                        sourceName = sourceName,
                        hasLogin = items.isNotEmpty() || !loginUrl.isNullOrBlank() || sourceObj?.get("loginCheckJs") != null,
                        loginUi = items,
                        loginUrl = loginUrl,
                        loginInfo = state?.loginInfo ?: emptyMap(),
                        loginHeader = state?.loginHeader,
                        sourceVariable = state?.sourceVariable,
                    )
                )
            }
            post("/login-info") {
                if (auth.requireSession(call, true) == null) return@post
                val sourceId = call.parameters["id"]!!
                val req = call.receive<SourceLoginInfoUpdateRequest>()
                database.saveSourceLoginInfo(sourceId, req.loginInfo)
                runner.invalidateExploreCache(sourceId)
                call.respond(mapOf("ok" to true))
            }
            delete("/login-info") {
                if (auth.requireSession(call, true) == null) return@delete
                val sourceId = call.parameters["id"]!!
                database.removeSourceLoginInfo(sourceId)
                runner.invalidateExploreCache(sourceId)
                call.respond(mapOf("ok" to true))
            }
            post("/login-header") {
                if (auth.requireSession(call, true) == null) return@post
                val sourceId = call.parameters["id"]!!
                val req = call.receive<SourceLoginHeaderUpdateRequest>()
                database.saveSourceLoginHeader(sourceId, req.loginHeader)
                runner.invalidateExploreCache(sourceId)
                call.respond(mapOf("ok" to true))
            }
            post("/login-cookie") {
                if (auth.requireSession(call, true) == null) return@post
                val source = database.getSource(call.parameters["id"]!!)
                    ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@post }
                val resolvedSourceId = source.id
                val req = call.receive<SourceLoginCookieUpdateRequest>()
                val rawCookie = req.cookie.trim()
                var savedCount = 0
                if (rawCookie.isNotEmpty()) {
                    val cookieMap = database.parseCookieString(rawCookie)
                    savedCount = cookieMap.size
                    database.setSourceCookie(resolvedSourceId, req.url ?: resolvedSourceId, rawCookie)
                    val cookieStr = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    val state = database.getSourceLoginState(resolvedSourceId)
                    if (state?.loginHeader.isNullOrBlank() && cookieStr.isNotBlank()) {
                        val headerMap = mapOf("Cookie" to cookieStr)
                        database.saveSourceLoginHeader(resolvedSourceId, Json.encodeToString(headerMap), syncCookie = false)
                    }
                    call.application.log.info("cookie synchronized for source: {}, count: {}", resolvedSourceId, savedCount)
                }
                runner.invalidateExploreCache(resolvedSourceId)
                call.respond(SourceLoginCookieResponse(ok = true, message = "Cookie 同步成功", count = savedCount))
            }
            delete("/login-header") {
                if (auth.requireSession(call, true) == null) return@delete
                val sourceId = call.parameters["id"]!!
                database.removeSourceLoginHeader(sourceId)
                runner.invalidateExploreCache(sourceId)
                call.respond(mapOf("ok" to true))
            }
            post("/login-action") {
                if (auth.requireSession(call, true) == null) return@post
                val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@post }
                val req = call.receive<SourceLoginActionRequest>()
                val bookRequest = req.book
                if (bookRequest != null && (bookRequest.sourceId != source.id ||
                    bookRequest.bookUrl.isBlank() || BookKind.isLocalRef(source.id, bookRequest.bookUrl))
                ) {
                    return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_book", "书籍与当前书源不匹配")
                }
                val book = bookRequest?.let {
                    database.bookContext(source.id, it.bookUrl, it.toBookContextOverlay())
                }
                val chapter = req.chapter?.takeIf { book != null && it.url.isNotBlank() }
                val previousVariables = book?.variables.orEmpty().toMap()
                val targets = mutableSetOf<SourceLoginRefreshTarget>()
                val outcome = runInterruptible(Dispatchers.IO) {
                    runner.executeLoginAction(
                        source.json,
                        req.action,
                        req.loginData,
                        req.isLongClick,
                        browserRuntime?.let(::SourceBrowserHook),
                        book,
                        chapter,
                        targets,
                    )
                }
                val refresh = if (outcome.success && book != null) {
                    refreshSourceLoginBook(source, book, chapter, targets, previousVariables)
                } else null
                runner.invalidateExploreCache(source.id)
                call.respond(outcome.copy(bookRefresh = refresh))
            }
            get("/login-check") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@get }
                val check = runner.checkLoginStatus(source.json)
                call.respond(check)
            }
            route("/browser") {
                post("/session") {
                    if (auth.requireSession(call, true) == null) return@post
                    val source = database.getSource(call.parameters["id"]!!) ?: run { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在")); return@post }
                    val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                    val loginUrl = (sourceObj?.get("loginUrl") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.startsWith("http") }
                    val sourceUrl = (sourceObj?.get("bookSourceUrl") as? JsonPrimitive)?.contentOrNull?.trim()
                    val homeUrl = sourceUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    // 书源 JS 里的 java.startBrowserAwait(url) 会给出真实入口，优先级最高
                    val requestedRaw = runCatching { call.receive<SourceBrowserSessionRequest>() }.getOrNull()?.url?.trim()
                    val requestedHttp = requestedRaw?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    val inlineOnly = requestedRaw != null && requestedHttp == null && webView.isInlineDataUrl(requestedRaw)
                    if (requestedRaw != null && requestedHttp == null && !inlineOnly) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("unsupported_url", "内置浏览器仅支持 HTTP(S) 地址或书源脚本生成的内置页面"))
                        return@post
                    }
                    val startUrl = requestedHttp ?: loginUrl ?: homeUrl ?: WebViewProxy.defaultStartUrl(source.json)
                    if (startUrl == null && !inlineOnly) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("no_login_url", "该书源未配置 loginUrl，且书源内容中没有任何网址，无法打开内置浏览器"))
                        return@post
                    }
                    val token = webView.issueTicket(source.id, source.json, startUrl)
                    call.application.log.info("webview session opened for source: {}, start: {}, inline: {}", source.id, startUrl ?: "(内置页面)", inlineOnly)
                    call.respond(
                        SourceBrowserSessionResponse(
                            token = token,
                            startUrl = startUrl ?: "",
                            expiresInSeconds = 1800,
                            inlineOnly = inlineOnly,
                        )
                    )
                }
                delete("/session") {
                    if (auth.requireSession(call, true) == null) return@delete
                    call.request.queryParameters["t"]?.let { webView.revokeTicket(it) }
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/cookies") {
                    if (auth.requireSession(call) == null) return@get
                    val sourceId = call.parameters["id"]!!
                    val jar = withContext(Dispatchers.IO) { webView.jarSnapshot(sourceId) }
                    call.respond(SourceBrowserCookieResponse(count = jar.size, domains = jar.keys.toList(), cookies = jar))
                }
                get("/page") {
                    val sourceId = call.parameters["id"]!!
                    val token = call.request.queryParameters["t"]
                    if (token.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("missing_parameter", "缺少 token 参数"))
                        return@get
                    }
                    // i = 服务端托管的内置页面（书源 JS 生成的数据地址，直接进 URL 会超出请求行上限）
                    val inlineKey = call.request.queryParameters["i"]
                    if (!inlineKey.isNullOrBlank()) {
                        call.respondProxied { webView.openInlinePage(sourceId, token, inlineKey) }
                        return@get
                    }
                    val target = call.request.queryParameters["u"]
                    if (target.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("missing_parameter", "缺少 u 参数"))
                        return@get
                    }
                    call.respondProxied { webView.openPage(sourceId, token, target) }
                }
                post("/inline") {
                    if (auth.requireSession(call, true) == null) return@post
                    val sourceId = call.parameters["id"]!!
                    val req = call.receive<SourceBrowserInlineRequest>()
                    try {
                        val key = webView.registerInlinePage(sourceId, req.token, req.url)
                        call.respond(SourceBrowserInlineResponse(key = key))
                    } catch (error: WebViewException) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("inline_page_failed", error.message ?: "内置页面无法打开"))
                    }
                }
                // 书源自生成页面（设置中心 / 段评气泡）的结果回传：等价于安卓端 startBrowserAwait 的返回体
                post("/result") {
                    if (auth.requireSession(call, true) == null) return@post
                    val sourceId = call.parameters["id"]!!
                    val req = runCatching { call.receive<SourceBrowserResultRequest>() }.getOrNull()
                        ?: run {
                            call.respondApiError(HttpStatusCode.BadRequest, "invalid_browser_result", "设置结果格式无效")
                            return@post
                        }
                    if (database.getSource(sourceId) == null) {
                        call.respondApiError(HttpStatusCode.NotFound, "not_found", "书源不存在")
                        return@post
                    }
                    if (!webView.hasTicket(sourceId, req.token)) {
                        call.respondApiError(HttpStatusCode.BadRequest, "browser_session_expired", "内置浏览器会话已失效，请重新打开设置中心")
                        return@post
                    }
                    val settings = WebViewProxy.normalizeSettingsResult(req.settings)
                        ?: run {
                            call.respondApiError(HttpStatusCode.BadRequest, "invalid_settings_result", "设置结果无法识别")
                            return@post
                        }
                    database.saveSourceVariable(sourceId, settings.toString())
                    runner.invalidateExploreCache(sourceId)
                    call.application.log.info(
                        "source settings saved: {} ({} keys, container={})",
                        sourceId, settings.size, req.resultId.ifBlank { "unknown" },
                    )
                    call.respond(SourceBrowserResultResponse(saved = true, keys = settings.size))
                }
                get("/res") {
                    val sourceId = call.parameters["id"]!!
                    val token = call.request.queryParameters["t"]
                    val target = call.request.queryParameters["u"]
                    if (token.isNullOrBlank() || target.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("missing_parameter", "缺少 token 或 u 参数"))
                        return@get
                    }
                    call.respondProxied { webView.openResource(sourceId, token, target) }
                }
                get("/submit") {
                    val sourceId = call.parameters["id"]!!
                    val token = call.request.queryParameters["t"]
                    val base = call.request.queryParameters["u"]
                    if (token.isNullOrBlank() || base.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("missing_parameter", "缺少 token 或 u 参数"))
                        return@get
                    }
                    val extras = call.request.queryParameters.entries()
                        .filter { it.key != "t" && it.key != "u" }
                        .flatMap { entry -> entry.value.map { "${URLEncoder.encode(entry.key, Charsets.UTF_8)}=${URLEncoder.encode(it, Charsets.UTF_8)}" } }
                    val target = if (extras.isEmpty()) base else base + (if (base.contains('?')) "&" else "?") + extras.joinToString("&")
                    call.respondProxied { webView.submitForm(sourceId, token, target, "GET", null, ByteArray(0)) }
                }
                post("/submit") {
                    val sourceId = call.parameters["id"]!!
                    val token = call.request.queryParameters["t"]
                    val target = call.request.queryParameters["u"]
                    if (token.isNullOrBlank() || target.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, ApiError("missing_parameter", "缺少 token 或 u 参数"))
                        return@post
                    }
                    val body = call.receiveStream().readBytes()
                    val contentType = call.request.headers[HttpHeaders.ContentType]
                    call.respondProxied { webView.submitForm(sourceId, token, target, "POST", contentType, body) }
                }
            }
        }
        post("/search") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<SearchRequest>()
            val kw = request.effectiveKeyword
            if (kw.isBlank()) { call.respond(HttpStatusCode.BadRequest, ApiError("invalid_keyword", "请输入搜索关键词")); return@post }
            val sourceRecords = database.listSearchSourceRecordsForScope(request.sourceIds, request.groups, request.group)
            // 未显式指定范围的「全部书源」搜索才封顶，避免一次搜索打满所有书源。
            // 用户一旦选了分组或书源，就是明确的收窄意图，应当整组都跑。
            val explicitScope = request.sourceIds.orEmpty().isNotEmpty() || request.groups.any { it.isNotBlank() } || !request.group.isNullOrBlank()
            val searchRecords = if (!explicitScope && sourceRecords.size > 20) sourceRecords.take(20) else sourceRecords
            val singleSource = explicitScope && searchRecords.size == 1
            if (singleSource) {
                // 单源搜索失败必须返回具体阶段原因，不允许吞成空数组冒充成功。
                val outcome = searchSourceOutcome(runner, searchRecords.first().json, kw, request.page)
                if (outcome.failed) {
                    call.respond(HttpStatusCode.BadGateway, ApiError("source_execution_failed", outcome.error ?: "书源搜索失败"))
                    return@post
                }
                call.respond(outcome.results)
                return@post
            }
            val results = boundedConcurrentMap(searchRecords, sourceSearchConcurrency()) { source -> readableSearchResults(runner, source.json, kw, request.page) }.flatten()
            call.respond(results)
        }
        webSocket("/search/stream") {
            val csrf = call.request.queryParameters["csrf"]
            if (!auth.hasWebSocketSession(call, csrf)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "请先登录"))
                return@webSocket
            }
            val request = (incoming.receive() as? Frame.Text)?.readText()?.let { text -> runCatching { Json.decodeFromString<SearchRequest>(text) }.getOrNull() }
            val kw = request?.effectiveKeyword
            if (kw.isNullOrBlank()) {
                send(Frame.Text(Json.encodeToString(SearchStreamEvent("error", message = "请输入搜索关键词"))))
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "搜索条件无效"))
                return@webSocket
            }
            val sourceRecords = database.listSearchSourceRecordsForScope(request.sourceIds, request.groups, request.group)
            send(Frame.Text(Json.encodeToString(SearchStreamEvent("start", totalSources = sourceRecords.size))))
            coroutineScope {
                val events = Channel<SearchStreamEvent>(Channel.BUFFERED)
                val counters = SearchStreamCounters(sourceRecords.size)
                val semaphore = Semaphore(sourceSearchConcurrency())
                val workers = sourceRecords.map { source -> async {
                    semaphore.withPermit {
                        if (!isActive) return@async
                        val outcome = searchSourceOutcome(runner, source.json, kw, request?.page ?: 1)
                        if (!isActive) return@async
                        runCatching {
                            if (outcome.results.isNotEmpty()) events.send(SearchStreamEvent("results", results = outcome.results))
                            if (outcome.failed) {
                                events.send(SearchStreamEvent("source_failed", sourceId = source.id, error = outcome.error))
                            }
                            events.send(counters.complete(outcome))
                        }
                    }
                } }
                val completionJob = launch {
                    try {
                        workers.awaitAll()
                        runCatching { events.send(counters.snapshot("done")) }
                    } catch (_: CancellationException) {
                        // Workers were cancelled
                    } finally {
                        events.close()
                    }
                }
                val cancellationMonitor = launch {
                    try {
                        for (frame in incoming) {
                            if (frame is Frame.Text && frame.readText().contains("\"cancel\"")) break
                        }
                    } catch (_: Throwable) {
                        // Incoming channel closed
                    } finally {
                        workers.forEach { it.cancel() }
                        completionJob.cancel()
                        events.close()
                    }
                }
                try {
                    for (event in events) send(Frame.Text(Json.encodeToString(event)))
                } catch (_: Throwable) {
                    // Socket closed or disconnected
                } finally {
                    cancellationMonitor.cancel()
                    completionJob.cancel()
                    workers.forEach { it.cancel() }
                    events.close()
                }
            }
        }
        get("/subscriptions") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listSubscriptions())
        }
        post("/subscriptions") {
            if (auth.requireSession(call, true) == null) return@post
            val request = call.receive<SubscriptionWriteRequest>()
            try {
                validateSubscriptionUrl(request.url)
                call.respond(database.saveSubscription(request))
            } catch (error: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("invalid_subscription", error.message ?: "订阅地址无效"))
            }
        }
        delete("/subscriptions/{id}") {
            if (auth.requireSession(call, true) == null) return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest, ApiError("invalid_subscription", "订阅标识无效"))
            if (database.deleteSubscription(id)) call.respond(HttpStatusCode.NoContent) else call.respond(HttpStatusCode.NotFound, ApiError("not_found", "订阅不存在"))
        }
        post("/subscriptions/{id}/update") {
            if (auth.requireSession(call, true) == null) return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest, ApiError("invalid_subscription", "订阅标识无效"))
            try { call.respond(subscriptions.updateOne(id)) }
            catch (_: NoSuchElementException) { call.respond(HttpStatusCode.NotFound, ApiError("not_found", "订阅不存在")) }
            catch (error: Throwable) { call.respond(HttpStatusCode.BadGateway, ApiError("subscription_update_failed", error.message ?: "订阅更新失败")) }
        }
        post("/subscriptions/update") {
            if (auth.requireSession(call, true) == null) return@post
            val results = subscriptions.updateAll()
            call.respond(mapOf("updated" to results.count { it.second.isSuccess }, "failed" to results.count { it.second.isFailure }))
        }
        route("/replace-rules") {
            get {
                if (auth.requireSession(call) == null) return@get
                val q = call.request.queryParameters["q"]
                val group = call.request.queryParameters["group"]
                val scope = call.request.queryParameters["scope"] ?: call.request.queryParameters["bookName"]
                call.respond(database.listReplaceRules(q, group, scope))
            }
            get("/{id}") {
                if (auth.requireSession(call) == null) return@get
                val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("invalid_id", "缺少规则 ID"))
                database.getReplaceRule(id)?.let { call.respond(it) } ?: call.respond(HttpStatusCode.NotFound, ApiError("not_found", "规则不存在"))
            }
            post {
                if (auth.requireSession(call, true) == null) return@post
                val rule = call.receive<ReplaceRule>()
                if (rule.pattern.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_rule", "匹配模式不能为空"))
                    return@post
                }
                call.respond(database.saveReplaceRule(rule))
            }
            put("/{id}") {
                if (auth.requireSession(call, true) == null) return@put
                val id = call.parameters["id"] ?: return@put call.respond(HttpStatusCode.BadRequest, ApiError("invalid_id", "缺少规则 ID"))
                val rule = call.receive<ReplaceRule>().copy(id = id)
                if (rule.pattern.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_rule", "匹配模式不能为空"))
                    return@put
                }
                call.respond(database.saveReplaceRule(rule))
            }
            delete("/{id}") {
                if (auth.requireSession(call, true) == null) return@delete
                val id = call.parameters["id"] ?: return@delete call.respond(HttpStatusCode.BadRequest, ApiError("invalid_id", "缺少规则 ID"))
                if (database.deleteReplaceRule(id)) call.respond(HttpStatusCode.NoContent)
                else call.respond(HttpStatusCode.NotFound, ApiError("not_found", "规则不存在"))
            }
            post("/delete-batch") {
                if (auth.requireSession(call, true) == null) return@post
                val ids = call.receive<List<String>>()
                val count = database.deleteReplaceRules(ids)
                call.respond(mapOf("deleted" to count))
            }
            post("/toggle") {
                if (auth.requireSession(call, true) == null) return@post
                val req = call.receive<ReplaceRuleToggleRequest>()
                val count = database.toggleReplaceRules(req.ids, req.enabled)
                call.respond(mapOf("updated" to count))
            }
            post("/batch") {
                if (auth.requireSession(call, true) == null) return@post
                val req = call.receive<BatchReplaceRuleRequest>()
                if (req.ids.isEmpty()) {
                    call.respond(BatchReplaceRuleResponse(ok = true, affected = 0, action = req.action))
                    return@post
                }
                when (req.action) {
                    "enable" -> {
                        val count = database.toggleReplaceRules(req.ids, true)
                        call.respond(BatchReplaceRuleResponse(ok = true, affected = count, action = req.action))
                    }
                    "disable" -> {
                        val count = database.toggleReplaceRules(req.ids, false)
                        call.respond(BatchReplaceRuleResponse(ok = true, affected = count, action = req.action))
                    }
                    "delete" -> {
                        val count = database.deleteReplaceRules(req.ids)
                        call.respond(BatchReplaceRuleResponse(ok = true, affected = count, action = req.action))
                    }
                    "set_group" -> {
                        val count = database.batchSetReplaceRulesGroup(req.ids, req.group)
                        call.respond(BatchReplaceRuleResponse(ok = true, affected = count, action = req.action))
                    }
                    else -> call.respond(HttpStatusCode.BadRequest, ApiError("invalid_action", "未知的批量操作: ${req.action}"))
                }
            }
            get("/export") {
                if (auth.requireSession(call) == null) return@get
                val ids = call.request.queryParameters.getAll("id")
                call.respondText(
                    text = Json.encodeToString(database.exportReplaceRules(ids)),
                    contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                )
            }
            post("/import") {
                if (auth.requireSession(call, true) == null) return@post
                val bodyText = call.receiveText()
                val parsedRules = parseImportedReplaceRules(bodyText)
                val response = database.importReplaceRules(parsedRules)
                call.respond(response)
            }
            post("/preview") {
                if (auth.requireSession(call) == null) return@post
                val req = call.receive<ReplaceRulePreviewRequest>()
                val rules = if (req.rule != null) listOf(req.rule) else database.getEnabledReplaceRulesForScope(req.bookName, req.sourceUrl)
                val jsSandbox = JsSandbox(runner)
                val cleaned = ContentProcessor.processContent(req.text, rules, jsSandbox = jsSandbox, bookName = req.bookName)
                val appliedNames = rules.filter { ContentProcessor.applyRule(req.text, it, jsSandbox = jsSandbox, bookName = req.bookName) != req.text }.map { it.name.ifBlank { it.pattern } }
                call.respond(ReplaceRulePreviewResponse(
                    originalText = req.text,
                    cleanedText = cleaned,
                    changed = cleaned != req.text,
                    appliedRules = appliedNames,
                ))
            }
        }
        route("/replace-rule-groups") {
            get {
                if (auth.requireSession(call) == null) return@get
                call.respond(database.listReplaceRuleGroups())
            }
            put("/rename") {
                if (auth.requireSession(call, true) == null) return@put
                val request = call.receive<ReplaceRuleGroupRenameRequest>()
                val from = request.from.trim()
                val to = request.to.trim()
                if (from.isBlank() || to.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("invalid_name", "原分组名与新分组名均不能为空"))
                    return@put
                }
                if (to.equals(SourceGroupFilter.UNGROUPED, ignoreCase = true)) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("reserved_name", "不能使用系统保留字「$to」作为分组名称"))
                    return@put
                }
                if (from.equals(to, ignoreCase = true)) {
                    call.respond(ReplaceRuleGroupMutationResponse(ok = true, affected = 0, message = "分组名未变化"))
                    return@put
                }
                val affected = database.renameReplaceRuleGroup(from, to)
                call.respond(ReplaceRuleGroupMutationResponse(ok = true, affected = affected, message = "已将 $affected 条规则从「$from」移到分组「$to」"))
            }
            delete {
                if (auth.requireSession(call, true) == null) return@delete
                val name = call.request.queryParameters["name"]?.trim().orEmpty()
                if (name.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("missing_name", "缺少分组名称"))
                    return@delete
                }
                val affected = database.clearReplaceRuleGroup(name)
                call.respond(ReplaceRuleGroupMutationResponse(ok = true, affected = affected, message = "已删除分组「$name」，$affected 条规则变为未分组（规则未被删除）"))
            }
        }
}

private fun validateSubscriptionUrl(value: String) {
    val uri = runCatching { java.net.URI(value) }.getOrNull()
    require(uri?.scheme in setOf("http", "https") && !uri?.host.isNullOrBlank()) { "仅允许 HTTP(S) 订阅地址" }
}


private suspend fun readableSearchResults(runner: RuleRunner, sourceJson: String, keyword: String, page: Int): List<SearchResult> =
    searchSourceOutcome(runner, sourceJson, keyword, page).results

internal data class SearchSourceOutcome(
    val results: List<SearchResult>,
    val failed: Boolean,
    /** 单源失败 / WS source_failed 的具体阶段原因。 */
    val error: String? = null,
)

internal class SearchStreamCounters(private val totalSources: Int) {
    private val completed = AtomicInteger()
    private val matched = AtomicInteger()
    private val empty = AtomicInteger()
    private val failed = AtomicInteger()
    private val resultCount = AtomicInteger()

    fun complete(outcome: SearchSourceOutcome): SearchStreamEvent {
        when {
            outcome.results.isNotEmpty() -> {
                matched.incrementAndGet()
                resultCount.addAndGet(outcome.results.size)
            }
            outcome.failed -> failed.incrementAndGet()
            else -> empty.incrementAndGet()
        }
        completed.incrementAndGet()
        return snapshot()
    }

    fun snapshot(type: String = "progress") = SearchStreamEvent(
        type = type,
        totalSources = totalSources,
        completedSources = completed.get(),
        matchedSources = matched.get(),
        emptySources = empty.get(),
        failedSources = failed.get(),
        resultCount = resultCount.get(),
    )
}

internal suspend fun searchSourceOutcome(
    runner: RuleRunner,
    sourceJson: String,
    keyword: String,
    page: Int = 1,
    timeoutMillis: Long = SEARCH_TIMEOUT_MS,
): SearchSourceOutcome {
    val results = try {
        val future = CompletableFuture.supplyAsync(
            { runner.search(sourceJson, keyword, page, callTimeoutMillis = timeoutMillis) },
            Dispatchers.IO.asExecutor(),
        )
        withTimeout(timeoutMillis) { future.awaitCancellable() }
    } catch (error: Throwable) {
        if (error is TimeoutCancellationException) {
            return SearchSourceOutcome(emptyList(), failed = true, error = "书源搜索超时")
        }
        if (error is CancellationException) throw error
        return SearchSourceOutcome(emptyList(), failed = true, error = error.message ?: error.javaClass.simpleName)
    }
    return SearchSourceOutcome(results, failed = false)
}

/**
 * 等待阻塞式规则执行，但允许协程超时立即取消。
 *
 * `runInterruptible` 遇到 OkHttp 同步调用时，外层可能仍要等网络线程退出，
 * 导致 Android 的 30 秒搜索边界失效。Future 本身可以立即取消等待，网络调用
 * 也使用同一个 call timeout 作为兜底。
 */

private suspend fun ApplicationCall.respondProxied(block: () -> ProxiedPayload) {
    // iframe 处于 sandbox 不透明源下，页面内 JS 发起的请求需要 CORS 放行；
    // 这些端点本身由一次性令牌鉴权，不依赖管理会话，因此放开 * 不会泄露权限。
    response.headers.append(HttpHeaders.AccessControlAllowOrigin, "*")
    try {
        val payload = withContext(Dispatchers.IO) { block() }
        // 透传上游的缓存元数据：此前一个都不转发，浏览器什么都缓存不了，
        // 连 CDN 明确声明 `max-age=30672000, immutable` 的字体/JS/CSS 也被迫每次重下。
        payload.cacheHeaders.forEach { (name, value) -> response.headers.append(name, value) }
        respondBytes(
            bytes = payload.body,
            contentType = runCatching { ContentType.parse(payload.contentType) }.getOrNull(),
            status = HttpStatusCode.fromValue(payload.status),
        )
    } catch (error: WebViewException) {
        application.log.warn("webview proxy failed: {}", error.message)
        respondText(
            text = webViewErrorPage(error.message ?: "内置浏览器请求失败"),
            contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.BadGateway,
        )
    }
}

private fun webViewErrorPage(message: String): String {
    val escaped = message
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return """
        <!doctype html>
        <html lang="zh-CN"><head><meta charset="utf-8"><title>内置浏览器无法打开页面</title>
        <style>
          body{margin:0;padding:32px;font-family:system-ui,-apple-system,"Segoe UI",sans-serif;
               background:#0f1115;color:#e6e8eb;display:flex;align-items:center;justify-content:center;min-height:100vh}
          .card{max-width:520px;background:#171a21;border:1px solid #262b36;border-radius:12px;padding:24px}
          h1{margin:0 0 12px;font-size:16px;color:#f87171}
          p{margin:0;font-size:13px;line-height:1.7;color:#9aa4b2;word-break:break-all}
        </style></head>
        <body><div class="card"><h1>无法打开该页面</h1><p>$escaped</p></div></body></html>
    """.trimIndent()
}

private suspend fun parseImportedReplaceRules(bodyText: String): List<ReplaceRule> {
    val cleanText = bodyText.trim().removePrefix("\uFEFF")
    if (cleanText.isBlank()) return emptyList()

    val json = Json { ignoreUnknownKeys = true; isLenient = true }
    val jsonElement = runCatching { json.parseToJsonElement(cleanText) }.getOrNull() ?: return emptyList()

    // Check if it's an object with "url"
    if (jsonElement is kotlinx.serialization.json.JsonObject) {
        val url = jsonElement["url"]?.let { if (it is JsonPrimitive) it.contentOrNull else null }
        if (!url.isNullOrBlank()) {
            validateSubscriptionUrl(url)
            val client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build()
            val req = java.net.http.HttpRequest.newBuilder().uri(java.net.URI(url)).GET().build()
            val resp = withContext(Dispatchers.IO) { client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)) }
            return parseImportedReplaceRules(resp.body())
        }
    }

    val array = when (jsonElement) {
        is kotlinx.serialization.json.JsonArray -> jsonElement
        is kotlinx.serialization.json.JsonObject -> {
            (jsonElement["rules"] ?: jsonElement["data"] ?: jsonElement["replaceRules"] ?: jsonElement["items"]) as? kotlinx.serialization.json.JsonArray
        }
        else -> null
    } ?: return emptyList()

    return array.mapNotNull { item ->
        if (item !is kotlinx.serialization.json.JsonObject) return@mapNotNull null
        val pattern = item["pattern"]?.let { if (it is JsonPrimitive) it.contentOrNull else null } ?: return@mapNotNull null
        if (pattern.isBlank()) return@mapNotNull null
        val id = item["id"]?.let { if (it is JsonPrimitive) it.contentOrNull else null } ?: ""
        val name = item["name"]?.let { if (it is JsonPrimitive) it.contentOrNull else null } ?: pattern
        val group = item["group"]?.let { if (it is JsonPrimitive) it.contentOrNull else null } ?: item["groupName"]?.let { if (it is JsonPrimitive) it.contentOrNull else null }
        val replacement = item["replacement"]?.let { if (it is JsonPrimitive) it.contentOrNull else null } ?: ""
        val isRegex = item["isRegex"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toBooleanStrictOrNull() ?: (it.contentOrNull?.toIntOrNull() != 0) else null } ?: true
        val scope = item["scope"]?.let { if (it is JsonPrimitive) it.contentOrNull else null }
        val excludeScope = item["excludeScope"]?.let { if (it is JsonPrimitive) it.contentOrNull else null }
        val scopeTitle = item["scopeTitle"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toBooleanStrictOrNull() ?: (it.contentOrNull?.toIntOrNull() == 1) else null } ?: false
        val scopeContent = item["scopeContent"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toBooleanStrictOrNull() ?: (it.contentOrNull?.toIntOrNull() != 0) else null } ?: true
        val isEnabled = item["isEnabled"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toBooleanStrictOrNull() ?: (it.contentOrNull?.toIntOrNull() != 0) else null } ?: true
        val order = item["order"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toIntOrNull() else null } ?: item["sortOrder"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toIntOrNull() else null } ?: 0
        val timeoutMs = item["timeoutMillisecond"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toLongOrNull() else null } ?: item["timeout_ms"]?.let { if (it is JsonPrimitive) it.contentOrNull?.toLongOrNull() else null } ?: 3000L

        ReplaceRule(
            id = id,
            name = name,
            group = group,
            pattern = pattern,
            replacement = replacement,
            isRegex = isRegex,
            scope = scope,
            excludeScope = excludeScope,
            scopeTitle = scopeTitle,
            scopeContent = scopeContent,
            isEnabled = isEnabled,
            order = order,
            timeoutMillisecond = timeoutMs,
        )
    }
}

private suspend fun probeSingleSourceHealth(
    client: java.net.http.HttpClient,
    sourceId: String,
    sourceName: String,
    rawJson: String,
    timeoutMs: Long,
): SourceHealthCheckItem {
    val validation = SourceCodec.validate(rawJson)
    if (!validation.valid) {
        return SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = 0L,
            statusCode = 0,
            statusCategory = "failed",
            error = validation.errors.firstOrNull() ?: "书源规则语法无效",
        )
    }

    val sourceObj = runCatching { Json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
    val isJs = sourceObj?.get("mainJs")?.let { (it as? JsonPrimitive)?.contentOrNull?.isNotBlank() } == true
    val bookSourceUrl = (sourceObj?.get("bookSourceUrl") as? JsonPrimitive)?.contentOrNull?.trim()
    val searchUrl = (sourceObj?.get("searchUrl") as? JsonPrimitive)?.contentOrNull?.trim()

    val candidateUrl = when {
        bookSourceUrl?.startsWith("http://", ignoreCase = true) == true || bookSourceUrl?.startsWith("https://", ignoreCase = true) == true -> bookSourceUrl
        searchUrl?.startsWith("http://", ignoreCase = true) == true || searchUrl?.startsWith("https://", ignoreCase = true) == true -> searchUrl.substringBefore("{{").substringBefore("@").substringBefore(",")
        else -> null
    }

    if (candidateUrl == null) {
        return if (isJs) {
            SourceHealthCheckItem(
                id = sourceId,
                name = sourceName,
                ok = true,
                latencyMs = 1L,
                statusCode = 200,
                statusCategory = "valid",
                error = null,
            )
        } else {
            SourceHealthCheckItem(
                id = sourceId,
                name = sourceName,
                ok = false,
                latencyMs = 0L,
                statusCode = 0,
                statusCategory = "failed",
                error = "未配置可达的 HTTP(S) 地址",
            )
        }
    }

    val startNs = System.nanoTime()
    return try {
        val cleanUrl = candidateUrl.substringBefore("#").trim()
        val targetUri = java.net.URI.create(cleanUrl)
        try {
            NetworkSecurity.resolveAndValidateSafeHttpTarget(targetUri, "书源")
        } catch (ssrfEx: IllegalArgumentException) {
            return SourceHealthCheckItem(
                id = sourceId,
                name = sourceName,
                ok = false,
                latencyMs = 0L,
                statusCode = 0,
                statusCategory = "failed",
                error = ssrfEx.message ?: "安全校验未通过",
            )
        }

        val req = java.net.http.HttpRequest.newBuilder(targetUri)
            .timeout(java.time.Duration.ofMillis(timeoutMs))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .GET()
            .build()

        val resp = withContext(Dispatchers.IO) {
            client.send(req, java.net.http.HttpResponse.BodyHandlers.discarding())
        }
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000
        val code = resp.statusCode()

        when (code) {
            in 200..399 -> {
                val category = if (latencyMs > 2500) "slow" else "valid"
                SourceHealthCheckItem(
                    id = sourceId,
                    name = sourceName,
                    ok = true,
                    latencyMs = latencyMs,
                    statusCode = code,
                    statusCategory = category,
                    error = null,
                )
            }
            401, 403 -> {
                SourceHealthCheckItem(
                    id = sourceId,
                    name = sourceName,
                    ok = false,
                    latencyMs = latencyMs,
                    statusCode = code,
                    statusCategory = "blocked",
                    error = "访问受限 (HTTP $code)",
                )
            }
            else -> {
                SourceHealthCheckItem(
                    id = sourceId,
                    name = sourceName,
                    ok = false,
                    latencyMs = latencyMs,
                    statusCode = code,
                    statusCategory = "failed",
                    error = "响应异常 (HTTP $code)",
                )
            }
        }
    } catch (ex: java.net.http.HttpTimeoutException) {
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000
        SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = latencyMs,
            statusCode = 0,
            statusCategory = "failed",
            error = "连接超时 (>${timeoutMs}ms)",
        )
    } catch (ex: java.net.UnknownHostException) {
        SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = 0L,
            statusCode = 0,
            statusCategory = "failed",
            error = "域名解析失败 (${ex.message ?: "DNS Error"})",
        )
    } catch (ex: javax.net.ssl.SSLException) {
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000
        SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = latencyMs,
            statusCode = 0,
            statusCategory = "failed",
            error = "SSL证书或握手失败 (${ex.message ?: "SSL Error"})",
        )
    } catch (ex: java.net.ConnectException) {
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000
        SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = latencyMs,
            statusCode = 0,
            statusCategory = "failed",
            error = "连接被拒绝 (${ex.message ?: "Connection Refused"})",
        )
    } catch (ex: Throwable) {
        val latencyMs = (System.nanoTime() - startNs) / 1_000_000
        SourceHealthCheckItem(
            id = sourceId,
            name = sourceName,
            ok = false,
            latencyMs = latencyMs,
            statusCode = 0,
            statusCategory = "failed",
            error = ex.message ?: "探测异常",
        )
    }
}
