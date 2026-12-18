package io.legado.server

import io.ktor.http.CacheControl
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.cacheControl
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URI

internal fun Route.registerRssRoutes(ctx: ApiRouteContext) {
    val auth = ctx.auth
    val database = ctx.database
    val runner = ctx.runner
    val rssFeed = ctx.rssFeed
    val networkImport = ctx.networkImport

    route("/rss") {
        // ------------------------------------------------------------------
        // 订阅源管理 CRUD / 批量 / 分组 / 导入导出
        // ------------------------------------------------------------------
        get("/sources") {
            if (auth.requireSession(call) == null) return@get
            val q = call.request.queryParameters["q"]
            val group = call.request.queryParameters["group"]
            val enabled = call.request.queryParameters["enabled"]?.let {
                when (it.lowercase()) {
                    "true", "1" -> true
                    "false", "0" -> false
                    else -> null
                }
            }
            call.respond(database.listRssSources(query = q, group = group, enabled = enabled))
        }

        post("/sources/validate") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<SourceWriteRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            call.respond(RssSourceCodec.validate(req.json))
        }

        post("/sources") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<SourceWriteRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                val parsed = RssSourceCodec.parse(req.json)
                val saved = database.saveRssSource(parsed, req.version)
                call.respond(HttpStatusCode.Created, saved)
            } catch (_: VersionConflict) {
                call.respondApiError(HttpStatusCode.Conflict, "version_conflict", "订阅源版本冲突，请刷新后重试")
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_rss_source", error.message ?: "订阅源格式无效")
            }
        }

        post("/sources/batch") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<RssBatchSourcesRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(database.batchMutateRssSources(req))
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_batch", error.message ?: "批量操作无效")
            }
        }

        post("/sources/import") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<ImportRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            call.respond(database.importRssSources(req.sources, applyGroups = false))
        }

        post("/sources/import-url/preview") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<NetworkImportPreviewRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(networkImport.previewRss(req.url))
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            }
        }

        post("/sources/import-json/preview") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<LocalSourcePreviewRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(networkImport.previewRssLocal(req.content, req.label))
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            }
        }

        post("/sources/import-url/commit") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<NetworkImportCommitRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(networkImport.commitRss(req.token, req.selected, req.group))
            } catch (error: NetworkImportException) {
                call.respondApiError(HttpStatusCode.BadRequest, error.code, error.message)
            }
        }

        get("/sources/export") {
            if (auth.requireSession(call) == null) return@get
            val ids = call.request.queryParameters["ids"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            val payloads = database.exportRssSources(ids)
            val body = "[${payloads.joinToString(",")}]"
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "rssSources.json").toString(),
            )
            call.respondBytes(body.toByteArray(Charsets.UTF_8), ContentType.Application.Json)
        }

        get("/source-groups") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listRssSourceGroups())
        }

        put("/source-groups/rename") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@put
            val req = runCatching { call.receive<SourceGroupRenameRequest>() }.getOrNull()
                ?: return@put call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                call.respond(database.renameRssSourceGroup(req.from, req.to))
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_group", error.message ?: "分组名无效")
            }
        }

        delete("/source-groups/{group}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val group = call.parameters["group"]?.trim().orEmpty()
            try {
                call.respond(database.deleteRssSourceGroup(group))
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_group", error.message ?: "分组名无效")
            }
        }

        // ------------------------------------------------------------------
        // 单源操作 / 分类 / 列表 / 正文 / 变量 / 登录 / 调试
        // ------------------------------------------------------------------
        route("/sources/{id}") {
            get {
                if (auth.requireSession(call) == null) return@get
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@get call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                call.respond(source)
            }

            put {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@put
                val id = call.parameters["id"]!!
                val req = runCatching { call.receive<SourceWriteRequest>() }.getOrNull()
                    ?: return@put call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
                try {
                    val saved = database.saveRssSource(RssSourceCodec.parse(req.json), req.version, existingId = id)
                    call.respond(saved)
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在或已重命名，请刷新后重试")
                } catch (_: VersionConflict) {
                    call.respondApiError(HttpStatusCode.Conflict, "version_conflict", "订阅源版本冲突，请刷新后重试")
                } catch (error: IllegalArgumentException) {
                    call.respondApiError(HttpStatusCode.BadRequest, "invalid_rss_source", error.message ?: "订阅源格式无效")
                }
            }

            patch {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@patch
                val id = call.parameters["id"]!!
                val req = runCatching { call.receive<RssSourcePatchRequest>() }.getOrNull()
                    ?: return@patch call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
                val updated = database.patchRssSource(id, req)
                    ?: return@patch call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                call.respond(updated)
            }

            patch("/enabled") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@patch
                val id = call.parameters["id"]!!
                val req = runCatching { call.receive<RssSourcePatchRequest>() }.getOrNull()
                    ?: return@patch call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
                val updated = database.patchRssSource(id, RssSourcePatchRequest(enabled = req.enabled))
                    ?: return@patch call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                call.respond(updated)
            }

            post("/top") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val id = call.parameters["id"]!!
                call.respond(database.batchMutateRssSources(RssBatchSourcesRequest(listOf(id), "top")))
            }

            post("/bottom") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val id = call.parameters["id"]!!
                call.respond(database.batchMutateRssSources(RssBatchSourcesRequest(listOf(id), "bottom")))
            }

            delete {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
                val deleted = database.deleteRssSources(listOf(call.parameters["id"]!!))
                call.respond(mapOf("deleted" to deleted))
            }

            get("/sorts") {
                if (auth.requireSession(call) == null) return@get
                val refresh = call.request.queryParameters["refresh"] == "true"
                try {
                    val result = withContext(Dispatchers.IO) { rssFeed.resolveSorts(call.parameters["id"]!!, refresh) }
                    call.respond(result)
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                } catch (error: Exception) {
                    call.respondApiError(HttpStatusCode.BadRequest, "rss_sort_failed", error.message ?: "分类解析失败")
                }
            }

            post("/sorts/clear-cache") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                database.clearRssSortCache(source.sourceUrl)
                call.respond(mapOf("ok" to true))
            }

            get("/articles") {
                if (auth.requireSession(call) == null) return@get
                val sortName = call.request.queryParameters["sortName"].orEmpty()
                try {
                    call.respond(rssFeed.listCachedArticles(call.parameters["id"]!!, sortName))
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                }
            }

            post("/articles/refresh") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val req = runCatching { call.receive<RssArticlesRefreshRequest>() }.getOrElse { RssArticlesRefreshRequest() }
                try {
                    val resp = runInterruptible(Dispatchers.IO) {
                        rssFeed.refreshArticles(call.parameters["id"]!!, req)
                    }
                    call.respond(resp)
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    call.respondApiError(HttpStatusCode.BadRequest, "rss_fetch_failed", error.message ?: "订阅抓取失败")
                }
            }

            post("/articles/page") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val req = runCatching { call.receive<RssArticlesPageRequest>() }.getOrNull()
                    ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
                try {
                    val resp = runInterruptible(Dispatchers.IO) {
                        rssFeed.loadMoreArticles(call.parameters["id"]!!, req.cursor)
                    }
                    call.respond(resp)
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                } catch (error: IllegalArgumentException) {
                    call.respondApiError(HttpStatusCode.BadRequest, "invalid_cursor", error.message ?: "翻页游标无效")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    call.respondApiError(HttpStatusCode.BadRequest, "rss_page_failed", error.message ?: "加载更多失败")
                }
            }

            get("/articles/{articleId}/content") {
                if (auth.requireSession(call) == null) return@get
                val forceRefresh = call.request.queryParameters["refresh"] == "true"
                val markRead = call.request.queryParameters["markRead"] != "false"
                try {
                    val resp = runInterruptible(Dispatchers.IO) {
                        rssFeed.fetchArticleContent(call.parameters["id"]!!, call.parameters["articleId"]!!, forceRefresh, markRead)
                    }
                    call.respond(resp)
                } catch (error: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", error.message ?: "文章不存在")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    call.respondApiError(HttpStatusCode.BadRequest, "rss_content_failed", error.message ?: "正文获取失败")
                }
            }

            put("/articles/{articleId}/read") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@put
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@put call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val article = database.getRssArticleById(source.sourceUrl, call.parameters["articleId"]!!)
                    ?: return@put call.respondApiError(HttpStatusCode.NotFound, "not_found", "文章不存在")
                val req = runCatching { call.receive<RssArticleReadRequest>() }.getOrElse { RssArticleReadRequest() }
                database.upsertRssReadRecord(
                    record = article.link,
                    origin = source.sourceUrl,
                    sort = article.sort,
                    title = article.title,
                    image = article.image,
                    type = article.type,
                    durPos = req.durPos.coerceAtLeast(0),
                    pubDate = article.pubDate,
                )
                call.respond(mapOf("ok" to true))
            }

            // 变量与登录态（严格走 SourceStateKind.RSS 与 rss_source_login_state）
            get("/variable") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@get call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val comment = RssSourceCodec.extractStringField(source.json, "variableComment")
                val variable = database.getSourceVariable(source.sourceUrl, SourceStateKind.RSS)
                call.respond(SourceVariableResponse(sourceId = source.id, variable = variable, comment = comment))
            }

            put("/variable") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@put
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@put call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val req = call.receive<SourceVariableRequest>()
                val cleaned = req.variable?.takeIf { it.isNotEmpty() }
                database.saveSourceVariable(source.sourceUrl, cleaned, SourceStateKind.RSS)
                database.clearRssSortCache(source.sourceUrl)
                val comment = RssSourceCodec.extractStringField(source.json, "variableComment")
                call.respond(SourceVariableResponse(sourceId = source.id, variable = cleaned, comment = comment))
            }

            get("/login-ui") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@get call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val items = runCatching {
                    runner.parseLoginUi(
                        sourceJson = source.json,
                        stateKindOverride = SourceStateKind.RSS,
                        sourceUrlOverride = source.sourceUrl,
                    )
                }.getOrElse { error ->
                    return@get call.respondApiError(HttpStatusCode.BadRequest, "login_ui_invalid", error.message ?: "登录界面解析失败")
                }
                val state = database.getSourceLoginState(source.sourceUrl, SourceStateKind.RSS)
                val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                val loginUrl = (sourceObj?.get("loginUrl") as? JsonPrimitive)?.contentOrNull
                call.respond(
                    SourceLoginUiResponse(
                        sourceId = source.id,
                        sourceName = source.sourceName,
                        hasLogin = source.hasLogin || items.isNotEmpty(),
                        loginUi = items,
                        loginUrl = loginUrl,
                        loginInfo = state?.loginInfo ?: emptyMap(),
                        loginHeader = state?.loginHeader,
                        sourceVariable = state?.sourceVariable,
                    ),
                )
            }

            post("/login-info") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val req = call.receive<SourceLoginInfoUpdateRequest>()
                database.saveSourceLoginInfo(source.sourceUrl, req.loginInfo, SourceStateKind.RSS)
                database.clearRssSortCache(source.sourceUrl)
                call.respond(mapOf("ok" to true))
            }

            delete("/login-info") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@delete call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                database.removeSourceLoginInfo(source.sourceUrl, SourceStateKind.RSS)
                database.clearRssSortCache(source.sourceUrl)
                call.respond(mapOf("ok" to true))
            }

            post("/login-header") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val req = call.receive<SourceLoginHeaderUpdateRequest>()
                database.saveSourceLoginHeader(source.sourceUrl, req.loginHeader, kind = SourceStateKind.RSS)
                database.clearRssSortCache(source.sourceUrl)
                call.respond(mapOf("ok" to true))
            }

            post("/login-cookie") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val req = call.receive<SourceLoginCookieUpdateRequest>()
                val rawCookie = req.cookie.trim()
                var savedCount = 0
                if (rawCookie.isNotEmpty()) {
                    val cookieMap = database.parseCookieString(rawCookie)
                    savedCount = cookieMap.size
                    database.setSourceCookie(source.sourceUrl, req.url ?: source.sourceUrl, rawCookie, SourceStateKind.RSS)
                    val cookieStr = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    val state = database.getSourceLoginState(source.sourceUrl, SourceStateKind.RSS)
                    if (state?.loginHeader.isNullOrBlank() && cookieStr.isNotBlank()) {
                        database.saveSourceLoginHeader(source.sourceUrl, Json.encodeToString(mapOf("Cookie" to cookieStr)), syncCookie = false, kind = SourceStateKind.RSS)
                    }
                }
                database.clearRssSortCache(source.sourceUrl)
                call.respond(SourceLoginCookieResponse(ok = true, message = "Cookie 同步成功", count = savedCount))
            }

            delete("/login-header") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@delete call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                database.removeSourceLoginHeader(source.sourceUrl, SourceStateKind.RSS)
                database.clearRssSortCache(source.sourceUrl)
                call.respond(mapOf("ok" to true))
            }

            post("/login-action") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                val req = call.receive<SourceLoginActionRequest>()
                val targets = mutableSetOf<SourceLoginRefreshTarget>()
                val outcome = runInterruptible(Dispatchers.IO) {
                    runner.executeLoginAction(
                        sourceJson = source.json,
                        actionCode = req.action,
                        loginData = req.loginData,
                        isLongClick = req.isLongClick,
                        refreshTargets = targets,
                        stateKindOverride = SourceStateKind.RSS,
                        sourceUrlOverride = source.sourceUrl,
                    )
                }
                database.clearRssSortCache(source.sourceUrl)
                call.respond(outcome)
            }

            get("/login-check") {
                if (auth.requireSession(call) == null) return@get
                val source = database.getRssSource(call.parameters["id"]!!)
                    ?: return@get call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                call.respond(
                    runner.checkLoginStatus(
                        sourceJson = source.json,
                        stateKindOverride = SourceStateKind.RSS,
                        sourceUrlOverride = source.sourceUrl,
                    ),
                )
            }

            post("/debug") {
                if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
                val req = runCatching { call.receive<RssDebugRequest>() }.getOrElse { RssDebugRequest() }
                try {
                    call.respond(rssFeed.startDebug(call.parameters["id"]!!, req.key))
                } catch (_: NoSuchElementException) {
                    call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
                }
            }
        }

        // SSE 调试事件流 & 取消
        get("/debug/{runId}/events") {
            if (auth.requireRssSession(call, csrfRequired = false) == null) return@get
            val session = rssFeed.getDebugSession(call.parameters["runId"]!!)
                ?: return@get call.respondApiError(HttpStatusCode.NotFound, "not_found", "调试任务不存在")
            call.response.cacheControl(CacheControl.NoStore(null))
            call.response.headers.append(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
            call.respondTextWriter(ContentType.Text.EventStream) {
                var lastSeq = 0
                val snapshot = synchronized(session.events) { session.events.toList() }
                for (ev in snapshot) {
                    write("event: debug\ndata: ${rssDebugSseJson.encodeToString(ev)}\n\n")
                    lastSeq = ev.seq
                }
                flush()
                if (!session.finished) {
                    try {
                        session.flow.collect { ev ->
                            if (ev.seq <= lastSeq) return@collect
                            lastSeq = ev.seq
                            write("event: debug\ndata: ${rssDebugSseJson.encodeToString(ev)}\n\n")
                            flush()
                            if (ev.finished) throw StopDebugStreamSignal()
                        }
                    } catch (_: StopDebugStreamSignal) {
                    }
                }
            }
        }

        delete("/debug/{runId}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val cancelled = rssFeed.cancelDebug(call.parameters["runId"]!!)
            call.respond(mapOf("cancelled" to cancelled))
        }

        // ------------------------------------------------------------------
        // 收藏夹 CRUD
        // ------------------------------------------------------------------
        get("/stars") {
            if (auth.requireSession(call) == null) return@get
            val group = call.request.queryParameters["group"]
            val sourceId = call.request.queryParameters["sourceId"]
            val stars = database.listRssStars(group = group, sourceId = sourceId).map { rssFeed.attachImageProxy(it) }
            call.respond(stars)
        }

        post("/stars") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@post
            val req = runCatching { call.receive<RssStarCreateRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            val source = database.getRssSource(req.sourceId)
                ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "订阅源不存在")
            val article = database.getRssArticleById(source.sourceUrl, req.articleId)
                ?: return@post call.respondApiError(HttpStatusCode.NotFound, "not_found", "文章不存在，请先刷新列表")
            val saved = database.upsertRssStarFromArticle(source.sourceUrl, article, req.title, req.group)
            call.respond(HttpStatusCode.Created, rssFeed.attachImageProxy(saved))
        }

        get("/stars/{starId}/content") {
            if (auth.requireSession(call) == null) return@get
            try {
                val content = runInterruptible(Dispatchers.IO) { rssFeed.fetchStarContent(call.parameters["starId"]!!) }
                call.respond(content)
            } catch (_: NoSuchElementException) {
                call.respondApiError(HttpStatusCode.NotFound, "not_found", "收藏条目不存在")
            }
        }

        patch("/stars/{starId}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@patch
            val req = runCatching { call.receive<RssStarUpdateRequest>() }.getOrNull()
                ?: return@patch call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            val updated = database.updateRssStar(call.parameters["starId"]!!, req.title, req.group)
                ?: return@patch call.respondApiError(HttpStatusCode.NotFound, "not_found", "收藏条目不存在")
            call.respond(rssFeed.attachImageProxy(updated))
        }

        delete("/stars/{starId}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val deleted = database.deleteRssStarById(call.parameters["starId"]!!)
            call.respond(mapOf("deleted" to deleted))
        }

        delete("/stars") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val count = database.clearRssStars()
            call.respond(mapOf("deleted" to count))
        }

        get("/stars/export") {
            if (auth.requireSession(call) == null) return@get
            val items = database.exportRssStars()
            val body = Json.encodeToString(items)
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "rssStar.json").toString(),
            )
            call.respondBytes(body.toByteArray(Charsets.UTF_8), ContentType.Application.Json)
        }

        get("/star-groups") {
            if (auth.requireSession(call) == null) return@get
            call.respond(database.listRssStarGroups())
        }

        patch("/star-groups/{group}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@patch
            val group = call.parameters["group"]?.trim().orEmpty()
            val req = runCatching { call.receive<SourceGroupRenameRequest>() }.getOrNull()
                ?: return@patch call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            val affected = database.renameRssStarGroup(group, req.to)
            call.respond(SourceGroupMutationResponse(ok = true, affected = affected, message = "已重命名收藏分组"))
        }

        delete("/star-groups/{group}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val group = call.parameters["group"]?.trim().orEmpty()
            val affected = database.deleteRssStarsByGroup(group)
            call.respond(mapOf("deleted" to affected))
        }

        // ------------------------------------------------------------------
        // 阅读历史 CRUD
        // ------------------------------------------------------------------
        get("/history") {
            if (auth.requireSession(call) == null) return@get
            val sourceId = call.request.queryParameters["sourceId"]
            val list = database.listRssReadHistory(sourceId = sourceId).map { rssFeed.attachImageProxy(it) }
            call.respond(list)
        }

        delete("/history/{recordId}") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val deleted = database.deleteRssReadRecordById(call.parameters["recordId"]!!)
            call.respond(mapOf("deleted" to deleted))
        }

        delete("/history") {
            if (auth.requireRssSession(call, csrfRequired = true) == null) return@delete
            val sourceId = call.request.queryParameters["sourceId"]
            val deleted = database.clearRssReadHistory(sourceId)
            call.respond(mapOf("deleted" to deleted))
        }

        // ------------------------------------------------------------------
        // 受控图片代理（仅接收服务端签发句柄 token，不接受裸 URL）
        // ------------------------------------------------------------------
        get("/images/{token}") {
            if (auth.requireSession(call) == null) return@get
            val token = call.parameters["token"]?.trim().orEmpty()
            if (token.isEmpty()) return@get call.respond(HttpStatusCode.BadRequest)
            val result = withContext(Dispatchers.IO) { rssFeed.imageCache.fetchByToken(token) }
                ?: return@get call.respond(HttpStatusCode.NotFound)
            call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
            call.respondBytes(result.bytes, ContentType.parse(result.contentType))
        }
    }
}

private class StopDebugStreamSignal : RuntimeException()

private val rssDebugSseJson = Json { encodeDefaults = true }

private suspend fun AuthService.requireRssSession(call: ApplicationCall, csrfRequired: Boolean): UserSession? {
    val session = requireSession(call, csrfRequired = csrfRequired) ?: return null
    val origin = call.request.header(HttpHeaders.Origin)?.trim()?.takeIf { it.isNotEmpty() }
    if (origin != null && !matchesCallOrigin(call, origin)) {
        call.respondApiError(HttpStatusCode.Forbidden, "origin_invalid", "非法跨源请求")
        return null
    }
    return session
}

private fun matchesCallOrigin(call: ApplicationCall, originHeader: String): Boolean {
    val originUri = runCatching { URI(originHeader) }.getOrNull() ?: return false
    val scheme = originUri.scheme?.lowercase() ?: return false
    val host = originUri.host?.lowercase() ?: return false
    val originPort = if (originUri.port > 0) originUri.port else if (scheme == "https") 443 else 80

    val expectedScheme = call.request.origin.scheme.lowercase()
    val expectedHost = call.request.header(HttpHeaders.Host)?.substringBefore(':')?.lowercase()
        ?: call.request.origin.serverHost.lowercase()
    val hostHeaderPort = call.request.header(HttpHeaders.Host)?.substringAfter(':', "")?.toIntOrNull()
    val expectedPort = hostHeaderPort ?: call.request.origin.serverPort
    return scheme == expectedScheme && host == expectedHost && originPort == expectedPort
}
