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


internal fun Route.registerVerificationRoutes(ctx: ApiRouteContext) {
    val database = ctx.database
    val auth = ctx.auth
    val browserRuntime = ctx.browserRuntime

        get("/verifications") {
            if (auth.requireSession(call) == null) return@get
            call.respond(browserRuntime?.listSessions() ?: emptyList<SourceVerificationSession>())
        }
        route("/sources/{id}/verifications") {
            post {
                if (auth.requireSession(call, true) == null) return@post
                val runtime = browserRuntime ?: run {
                    call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                    return@post
                }
                val sourceId = call.parameters["id"]!!
                val source = database.getSource(sourceId) ?: run {
                    call.respond(HttpStatusCode.NotFound, ApiError("not_found", "书源不存在"))
                    return@post
                }
                val request = call.receive<SourceVerificationStartRequest>()
                val sourceObj = runCatching { Json.parseToJsonElement(source.json).jsonObject }.getOrNull()
                val sourceHeaders = (sourceObj?.get("header") as? JsonPrimitive)?.contentOrNull?.let { header ->
                    runCatching { Json.parseToJsonElement(header).jsonObject }.getOrNull()?.entries
                        ?.filter { it.value is JsonPrimitive }
                        ?.associate { it.key to (it.value as JsonPrimitive).content }
                } ?: emptyMap()
                val session = runtime.startVerification(
                    sourceId = source.id,
                    url = request.url,
                    title = request.title,
                    webJs = request.webJs,
                    headers = sourceHeaders + request.headers,
                )
                call.respond(SourceVerificationSession(session.id, session.sourceId, session.url, session.title, session.state, session.mode, session.kind, session.error))
            }
            get("/{sessionId}") {
                if (auth.requireSession(call) == null) return@get
                val runtime = browserRuntime ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                val session = runtime.getSession(call.parameters["sessionId"]!!) ?: run {
                    call.respond(HttpStatusCode.NotFound, ApiError("not_found", "浏览器会话不存在或已结束"))
                    return@get
                }
                if (session.sourceId != call.parameters["id"]!!) {
                    call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                    return@get
                }
                call.respond(SourceVerificationSession(session.id, session.sourceId, session.url, session.title, session.state, session.mode, session.kind, session.error))
            }
            webSocket("/{sessionId}/stream") {
                val csrf = call.request.queryParameters["csrf"]
                if (!auth.hasWebSocketSession(call, csrf)) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "请先登录"))
                    return@webSocket
                }
                val runtime = browserRuntime
                val sourceId = call.parameters["id"]
                val sessionId = call.parameters["sessionId"]
                val view = if (runtime != null && sourceId != null && sessionId != null) {
                    runtime.getSession(sessionId)
                } else {
                    null
                }
                if (runtime == null) {
                    close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "浏览器运行时未启用"))
                    return@webSocket
                }
                if (view == null || view.sourceId != sourceId) {
                    close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "浏览器会话不存在或与书源不匹配"))
                    return@webSocket
                }
                val connection = runtime.attachStream(sessionId!!)
                if (connection == null) {
                    close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "浏览器会话已结束"))
                    return@webSocket
                }
                send(
                    Frame.Text(
                        Json.encodeToString(
                            SourceVerificationStreamMessage(
                                type = "ready",
                                state = view.state,
                                url = view.url,
                                title = view.title,
                                error = view.error,
                                width = connection.width,
                                height = connection.height,
                            ),
                        ),
                    ),
                )
                coroutineScope {
                    val sender = launch {
                        try {
                            for (event in connection.events) {
                                when (event) {
                                    is BrowserStreamEvent.Frame ->
                                        send(Frame.Binary(true, event.data))
                                    is BrowserStreamEvent.State ->
                                        send(
                                            Frame.Text(
                                                Json.encodeToString(
                                                    SourceVerificationStreamMessage(
                                                        type = "state",
                                                        state = event.state,
                                                        url = event.url,
                                                        title = event.title,
                                                        error = event.error,
                                                    ),
                                                ),
                                            ),
                                        )
                                    is BrowserStreamEvent.Error ->
                                        send(
                                            Frame.Text(
                                                Json.encodeToString(
                                                    SourceVerificationStreamMessage(type = "error", error = event.message),
                                                ),
                                            ),
                                        )
                                    is BrowserStreamEvent.Closed -> {
                                        send(
                                            Frame.Text(
                                                Json.encodeToString(
                                                    SourceVerificationStreamMessage(
                                                        type = "closed",
                                                        state = event.state,
                                                        error = event.error,
                                                    ),
                                                ),
                                            ),
                                        )
                                        break
                                    }
                                }
                            }
                        } catch (_: IOException) {
                            // 浏览器关闭标签页或网络断开时，WebSocket 写端会以 broken pipe 结束；
                            // 这是实时流的正常生命周期，不应作为未处理请求异常写入服务日志。
                        } finally {
                            close(CloseReason(CloseReason.Codes.NORMAL, "浏览器会话流已结束"))
                        }
                    }
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            val command = runCatching {
                                Json.decodeFromString<BrowserInteraction>(frame.readText())
                            }.getOrNull()
                            if (command == null) {
                                send(
                                    Frame.Text(
                                        Json.encodeToString(
                                            SourceVerificationStreamMessage(type = "error", error = "浏览器操作格式无效"),
                                        ),
                                    ),
                                )
                                continue
                            }
                            try {
                                withContext(Dispatchers.IO) {
                                    runtime.streamInteract(sessionId, command)
                                }
                            } catch (error: Exception) {
                                send(
                                    Frame.Text(
                                        Json.encodeToString(
                                            SourceVerificationStreamMessage(
                                                type = "error",
                                                error = error.message ?: "浏览器操作失败",
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                    } finally {
                        sender.cancelAndJoin()
                        connection.close()
                    }
                }
            }
            get("/{sessionId}/screenshot") {
                if (auth.requireSession(call) == null) return@get
                val runtime = browserRuntime ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                try {
                    if (runtime.getSessionSourceId(call.parameters["sessionId"]!!) != call.parameters["id"]!!) {
                        call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                        return@get
                    }
                    val bytes = runtime.screenshot(call.parameters["sessionId"]!!)
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondBytes(bytes, ContentType.Image.PNG)
                } catch (error: Exception) {
                    call.respond(HttpStatusCode.ServiceUnavailable, ApiError("screenshot_unavailable", error.message ?: "截图暂不可用"))
                }
            }
            post("/{sessionId}/interact") {
                if (auth.requireSession(call, true) == null) return@post
                val runtime = browserRuntime ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                val request = call.receive<BrowserInteraction>()
                try {
                    if (runtime.getSessionSourceId(call.parameters["sessionId"]!!) != call.parameters["id"]!!) {
                        call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                        return@post
                    }
                    runtime.interact(call.parameters["sessionId"]!!, request)
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("interaction_failed", error.message ?: "操作失败"))
                }
            }
            post("/{sessionId}/complete") {
                if (auth.requireSession(call, true) == null) return@post
                val runtime = browserRuntime ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                val request = call.receive<SourceVerificationCompleteRequest>()
                try {
                    if (runtime.getSessionSourceId(call.parameters["sessionId"]!!) != call.parameters["id"]!!) {
                        call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                        return@post
                    }
                    val session = runtime.complete(call.parameters["sessionId"]!!, request.input) ?: run {
                        call.respond(HttpStatusCode.NotFound, ApiError("not_found", "浏览器会话不存在或已结束"))
                        return@post
                    }
                    call.respond(SourceVerificationSession(session.id, session.sourceId, session.url, session.title, session.state, session.mode, session.kind, session.error))
                } catch (error: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("interaction_failed", error.message ?: "完成失败"))
                }
            }
            post("/{sessionId}/cancel") {
                if (auth.requireSession(call, true) == null) return@post
                val runtime = browserRuntime ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                try {
                    if (runtime.getSessionSourceId(call.parameters["sessionId"]!!) != call.parameters["id"]!!) {
                        call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                        return@post
                    }
                    if (!runtime.cancel(call.parameters["sessionId"]!!)) {
                        call.respond(HttpStatusCode.NotFound, ApiError("not_found", "浏览器会话不存在或已结束"))
                        return@post
                    }
                    call.respond(HttpStatusCode.NoContent)
                } catch (error: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("interaction_failed", error.message ?: "取消失败"))
                }
            }
            get("/{sessionId}/result") {
                if (auth.requireSession(call) == null) return@get
                val runtime = browserRuntime ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, ApiError("browser_unavailable", "浏览器运行时未启用"))
                try {
                    if (runtime.getSessionSourceId(call.parameters["sessionId"]!!) != call.parameters["id"]!!) {
                        call.respond(HttpStatusCode.Forbidden, ApiError("forbidden", "会话与书源不匹配"))
                        return@get
                    }
                    val result = runtime.result(call.parameters["sessionId"]!!)
                    if (result == null) {
                        call.respond(HttpStatusCode.Accepted, ApiError("pending", "浏览器验证尚未完成"))
                    } else {
                        call.respond(SourceVerificationResult(result.url, result.body, result.status, result.headers))
                    }
                } catch (error: Exception) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("result_failed", error.message ?: "查询结果失败"))
                }
            }
        }
}

internal suspend fun <T> CompletableFuture<T>.awaitCancellable(): T =
    suspendCancellableCoroutine { continuation ->
        whenComplete { value, error ->
            if (error == null) {
                continuation.resume(value) { _, _, _ -> }
            } else {
                val cause = (error as? CompletionException)?.cause ?: error
                continuation.resumeWithException(cause)
            }
        }
        continuation.invokeOnCancellation { cancel(true) }
    }

/**
 * Android SearchModel 使用 `min(AppConfig.threadCount, AppConst.MAX_THREAD)` 个线程，
 * 默认配置会落到 [ANDROID_SEARCH_MAX_THREAD]。
 */
