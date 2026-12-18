package io.legado.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.log
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 限制同时进行的发现 JS/网络请求并发，避免切源风暴拖慢整个服务端。 */
private val exploreRequestSemaphore = Semaphore(4)

internal fun Route.registerExploreRoutes(ctx: ApiRouteContext) {
    val database = ctx.database
    val auth = ctx.auth
    val runner = ctx.runner
    val browserRuntime = ctx.browserRuntime

    get("/explore/sources") {
        if (auth.requireSession(call) == null) return@get
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val q = call.request.queryParameters["q"]
        val group = call.request.queryParameters["group"]
        call.respond(database.listExploreSources(q, group))
    }

    route("/sources/{id}/explore") {
        get("/categories") {
            if (auth.requireSession(call) == null) return@get
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val sourceId = call.parameters["id"]!!
            val source = database.getSource(sourceId)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            val result = exploreRequestSemaphore.withPermit {
                runInterruptible(Dispatchers.IO) {
                    runner.exploreKindsForUi(source.id, source.json, source.version, source.updatedAt, forceRefresh = false)
                }
            }
            call.respond(result)
        }

        post("/categories/refresh") {
            if (auth.requireSession(call, true) == null) return@post
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val sourceId = call.parameters["id"]!!
            val source = database.getSource(sourceId)
                ?: return@post call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            runner.invalidateExploreCache(source.id)
            val result = exploreRequestSemaphore.withPermit {
                runInterruptible(Dispatchers.IO) {
                    runner.exploreKindsForUi(source.id, source.json, source.version, source.updatedAt, forceRefresh = true)
                }
            }
            call.respond(result)
        }

        get("/books") {
            if (auth.requireSession(call) == null) return@get
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val sourceId = call.parameters["id"]!!
            val catId = call.request.queryParameters["catId"]?.trim()
            if (catId.isNullOrEmpty()) {
                return@get call.respondApiError(HttpStatusCode.BadRequest, "missing_category", "缺少分类标识 catId")
            }
            val page = call.request.queryParameters["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val source = database.getSource(sourceId)
                ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            try {
                val result = exploreRequestSemaphore.withPermit {
                    runInterruptible(Dispatchers.IO) {
                        runner.exploreBooksByCategoryId(source.id, source.json, source.version, source.updatedAt, catId, page)
                    }
                }
                call.respond(result)
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_category", error.message ?: "无效分类")
            } catch (error: Throwable) {
                call.application.log.warn("explore books failed: source={}, catId={}, page={}: {}", source.id, catId, page, error.message)
                call.respondApiError(HttpStatusCode.BadGateway, "explore_failed", error.message ?: "获取发现书籍失败")
            }
        }

        post("/action") {
            if (auth.requireSession(call, true) == null) return@post
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val sourceId = call.parameters["id"]!!
            val source = database.getSource(sourceId)
                ?: return@post call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            val req = runCatching { call.receive<ExploreActionRequest>() }.getOrNull()
                ?: return@post call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            try {
                val outcome = exploreRequestSemaphore.withPermit {
                    runInterruptible(Dispatchers.IO) {
                        runner.executeExploreAction(
                            sourceId = source.id,
                            sourceJson = source.json,
                            sourceVersion = source.version,
                            sourceUpdatedAt = source.updatedAt,
                            request = req,
                            browserHook = browserRuntime?.let(::SourceBrowserHook),
                        )
                    }
                }
                call.respond(outcome)
            } catch (error: IllegalArgumentException) {
                call.respondApiError(HttpStatusCode.BadRequest, "invalid_control", error.message ?: "无效控件")
            } catch (error: Throwable) {
                call.application.log.warn("explore action failed: source={}, controlId={}: {}", source.id, req.controlId, error.message)
                call.respondApiError(HttpStatusCode.BadGateway, "explore_action_failed", error.message ?: "执行发现动作失败")
            }
        }

        patch("/settings") {
            if (auth.requireSession(call, true) == null) return@patch
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val sourceId = call.parameters["id"]!!
            val req = runCatching { call.receive<ExploreSettingsRequest>() }.getOrNull()
                ?: return@patch call.respondApiError(HttpStatusCode.BadRequest, "invalid_request", "请求格式无效")
            val updated = database.updateSourceExploreSettings(
                id = sourceId,
                enabledExplore = req.enabledExplore,
                pinToTop = req.pinToTop,
                customOrder = req.customOrder,
            ) ?: return@patch call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
            call.application.log.info(
                "explore settings updated: source={}, enabledExplore={}, customOrder={}",
                sourceId, updated.enabledExplore, updated.customOrder,
            )
            call.respond(updated)
        }
    }
}
