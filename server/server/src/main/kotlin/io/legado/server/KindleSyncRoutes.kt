package io.legado.server

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI

private const val KINDLE_WS_AUTH_TIMEOUT_MS = 5_000L
private const val KINDLE_WS_SEND_TIMEOUT_MS = 10_000L
private const val KINDLE_WS_SESSION_CHECK_MS = 25_000L
private const val KINDLE_WS_MAX_CLIENT_TEXT_BYTES = 16 * 1024
private const val KINDLE_WS_CLOSE_UNAUTHORIZED: Short = 4401
private const val KINDLE_WS_CLOSE_FORBIDDEN: Short = 4403
private const val KINDLE_WS_CLOSE_TOO_MANY: Short = 4429

private val kindleWireJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

private fun ApplicationCall.isTrustedOrigin(
    requireOrigin: Boolean,
    trustProxyHeaders: Boolean,
): Boolean {
    val rawOrigin = request.headers[HttpHeaders.Origin]
    if (rawOrigin == null) return !requireOrigin
    val origin = rawOrigin.trim()
    if (origin.isEmpty()) return false

    val uri = runCatching { URI(origin) }.getOrNull() ?: return false
    val originScheme = uri.scheme?.lowercase() ?: return false
    if (originScheme != "http" && originScheme != "https") return false
    // Strictly reject paths, query strings, fragments, userinfo, and explicit port 0 / invalid ports.
    if (uri.rawUserInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
        return false
    }
    val originHost = uri.host?.lowercase() ?: return false
    val rawAuthority = uri.rawAuthority ?: return false
    if (uri.port == 0 || uri.port < -1 || uri.port > 65535) return false
    val expectedAuthority = if (uri.port == -1) originHost else "$originHost:${uri.port}"
    if (rawAuthority.lowercase() != expectedAuthority) return false
    val originPort = if (uri.port > 0) uri.port else if (originScheme == "https") 443 else 80

    val expectedScheme = (
        if (trustProxyHeaders) {
            request.headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()?.lowercase()
                ?.takeIf { it == "http" || it == "https" }
        } else {
            null
        }
    ) ?: request.origin.scheme.lowercase().let { if (it == "https") "https" else "http" }

    val hostHeader = (
        if (trustProxyHeaders) {
            request.headers["X-Forwarded-Host"]?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
    ) ?: request.headers[HttpHeaders.Host]?.trim()?.takeIf { it.isNotEmpty() }
        ?: return false

    val parsedHost = runCatching { URI("$expectedScheme://$hostHeader") }.getOrNull() ?: return false
    if (parsedHost.rawUserInfo != null || !parsedHost.rawPath.isNullOrEmpty() || parsedHost.rawQuery != null || parsedHost.rawFragment != null) {
        return false
    }
    if (parsedHost.port == 0 || parsedHost.port < -1 || parsedHost.port > 65535) return false
    val expectedHost = parsedHost.host?.lowercase() ?: return false
    val expectedPort = if (parsedHost.port > 0) parsedHost.port else if (expectedScheme == "https") 443 else 80

    return originScheme == expectedScheme &&
        originHost == expectedHost &&
        originPort == expectedPort
}

private suspend inline fun <reified T> ApplicationCall.respondKindle(value: T, status: HttpStatusCode = HttpStatusCode.OK) {
    respondText(kindleWireJson.encodeToString(value), ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.kindleRequest(block: suspend () -> Unit) {
    try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: KindleSyncException) {
        respondKindle(KindleErrorEnvelope(KindleErrorDetail(error.code, error.message ?: error.code, error.status >= 500)), HttpStatusCode.fromValue(error.status))
    } catch (error: BadRequestException) {
        respondKindle(KindleErrorEnvelope(KindleErrorDetail("invalid_request", "请求格式无效")), HttpStatusCode.BadRequest)
    } catch (error: SerializationException) {
        respondKindle(KindleErrorEnvelope(KindleErrorDetail("invalid_request", "请求格式无效")), HttpStatusCode.BadRequest)
    } catch (error: Throwable) {
        application.log.error("Kindle protocol request failed", error)
        respondKindle(KindleErrorEnvelope(KindleErrorDetail("internal_error", "服务器内部错误", true)), HttpStatusCode.InternalServerError)
    }
}

/** Device Bearer credentials are deliberately not accepted as administrator credentials. */
private fun ApplicationCall.requireKindleAdmin(auth: AuthService, write: Boolean = false) {
    if (request.headers[HttpHeaders.Authorization] != null) throw KindleSyncException(401, "admin_session_required", "请使用管理会话")
    val session = sessions.get<UserSession>()
    val csrf = session?.let(auth::csrf) ?: throw KindleSyncException(401, "admin_session_required", "请先登录管理界面")
    if (write && request.headers[AuthService.CSRF_HEADER] != csrf) throw KindleSyncException(403, "csrf_invalid", "请求验证失败")
}

private fun ApplicationCall.requireKindleDevice(service: KindleSyncService): String {
    val header = request.headers[HttpHeaders.Authorization]
    if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) throw KindleSyncException(401, "device_unauthorized", "需要设备令牌")
    return service.authenticate(header.substring(7).trim())
}

/**
 * Reading-progress conflicts are readable and resolvable from both sides:
 * a paired Kindle may only see and resolve conflicts it created, while an
 * authenticated WebUI administrator may manage the complete set.
 */
private fun ApplicationCall.requireKindleReaderOrAdmin(
    auth: AuthService,
    service: KindleSyncService,
    write: Boolean = false,
): String? {
    if (request.headers[HttpHeaders.Authorization] != null) return requireKindleDevice(service)
    requireKindleAdmin(auth, write)
    return null
}

private fun ApplicationCall.deviceCapabilities(): KindleDeviceCapabilities =
    KindleDeviceCapabilities.fromHeaders(
        request.headers["X-Legado-Raw-Formats"],
        request.headers["X-Legado-Max-Artifact-Bytes"],
    )

fun Route.kindleSyncRoutes(
    auth: AuthService,
    service: KindleSyncService,
    autoPublish: KindleAutoPublishScheduler,
    realtimeHub: KindleRealtimeHub? = null,
    trustProxyHeaders: Boolean = false,
) {
    route("/api/v1") {
        if (realtimeHub != null) {
            get("/kindle/snapshot") { call.kindleRequest {
                if (!call.isTrustedOrigin(requireOrigin = false, trustProxyHeaders = trustProxyHeaders)) {
                    throw KindleSyncException(403, "origin_forbidden", "来源不受信任")
                }
                call.requireKindleAdmin(auth)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val rawTopics = call.request.queryParameters["topics"]
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                val topics = KindleRealtimeTopic.parseList(rawTopics)
                val forceRefresh = call.request.queryParameters["refresh"] == "1"
                val snapshot = realtimeHub.buildSnapshot(topics, forceRefresh = forceRefresh)
                call.respondKindle(snapshot.envelope)
            } }

            webSocket("/kindle/stream") {
                if (call.request.headers[HttpHeaders.Authorization] != null) {
                    close(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "请使用管理会话"))
                    return@webSocket
                }
                if (!call.isTrustedOrigin(requireOrigin = true, trustProxyHeaders = trustProxyHeaders)) {
                    close(CloseReason(KINDLE_WS_CLOSE_FORBIDDEN, "来源不受信任"))
                    return@webSocket
                }
                val session = call.sessions.get<UserSession>()
                val initialCsrf = session?.let(auth::csrf)
                if (session == null || initialCsrf == null) {
                    close(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "请先登录管理界面"))
                    return@webSocket
                }

                val firstFrame = withTimeoutOrNull(KINDLE_WS_AUTH_TIMEOUT_MS) {
                    incoming.receiveCatching().getOrNull()
                }
                val firstText = (firstFrame as? Frame.Text)?.readText()
                if (firstText == null || firstText.length > KINDLE_WS_MAX_CLIENT_TEXT_BYTES) {
                    close(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "订阅握手超时或无效"))
                    return@webSocket
                }
                val handshake = runCatching {
                    kindleWireJson.decodeFromString<KindleRealtimeClientMessage>(firstText)
                }.getOrNull()
                if (handshake == null || handshake.type != "subscribe") {
                    close(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "缺少订阅握手"))
                    return@webSocket
                }
                if (handshake.csrf.isNullOrBlank() || handshake.csrf != initialCsrf) {
                    close(CloseReason(KINDLE_WS_CLOSE_FORBIDDEN, "请求验证失败"))
                    return@webSocket
                }

                val initialTopics = KindleRealtimeTopic.parseList(handshake.topics)
                val wsSession = this
                val subscription = realtimeHub.tryRegister(session.id, initialTopics) { reason ->
                    launch { runCatching { wsSession.close(reason) } }
                }
                if (subscription == null) {
                    close(CloseReason(KINDLE_WS_CLOSE_TOO_MANY, "实时连接数已达上限"))
                    return@webSocket
                }

                val sendMutex = Mutex()
                suspend fun sendRawLocked(envelope: KindleRealtimeEnvelope): Boolean {
                    if (subscription.isDisconnected()) return false
                    val text = kindleWireJson.encodeToString(envelope)
                    return withTimeoutOrNull(KINDLE_WS_SEND_TIMEOUT_MS) {
                        send(Frame.Text(text))
                        true
                    } ?: false
                }

                try {
                    // Re-verify session AFTER subscription registration so a concurrent logout
                    // during the 5s handshake window can never slip past disconnectSession().
                    val currentCsrf = auth.csrf(session)
                    if (currentCsrf == null || currentCsrf != handshake.csrf || subscription.isDisconnected()) {
                        close(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "会话已失效"))
                        return@webSocket
                    }

                    realtimeHub.ensureTopicsReady(initialTopics, forceRefresh = false)
                    val initialSent = sendMutex.withLock {
                        if (subscription.isDisconnected() || auth.csrf(session) != currentCsrf) {
                            return@withLock false
                        }
                        val initial = realtimeHub.readCachedEnvelope("snapshot", initialTopics)
                        val ok = sendRawLocked(initial.envelope)
                        if (ok) {
                            subscription.markSent(initial.topicRevisions)
                        }
                        ok
                    }
                    if (!initialSent) {
                        val reason = if (subscription.isDisconnected() || auth.csrf(session) != currentCsrf) {
                            CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "会话已失效")
                        } else {
                            CloseReason(CloseReason.Codes.GOING_AWAY, "发送超时")
                        }
                        close(reason)
                        return@webSocket
                    }
                    subscription.wakeups.trySend(Unit)
                    realtimeHub.ensureDirtyTopicsRefreshedFor(initialTopics)

                    coroutineScope {
                        val sender = launch {
                            try {
                                for (_signal in subscription.wakeups) {
                                    val ok = sendMutex.withLock {
                                        if (subscription.isDisconnected()) return@withLock false
                                        val pending = realtimeHub.buildPendingUpdate(subscription) ?: return@withLock true
                                        val sent = sendRawLocked(pending.envelope)
                                        if (sent) {
                                            subscription.markSent(pending.topicRevisions)
                                        }
                                        sent
                                    }
                                    if (!ok) {
                                        if (!subscription.isDisconnected()) {
                                            runCatching { wsSession.close(CloseReason(CloseReason.Codes.GOING_AWAY, "发送超时")) }
                                        }
                                        break
                                    }
                                }
                            } catch (_: CancellationException) {
                                // Normal disconnect
                            } catch (_: Throwable) {
                                runCatching { wsSession.close(CloseReason(CloseReason.Codes.GOING_AWAY, "连接已断开")) }
                            }
                        }

                        val sessionGuard = launch {
                            try {
                                while (isActive) {
                                    delay(KINDLE_WS_SESSION_CHECK_MS)
                                    if (subscription.isDisconnected() || auth.csrf(session) != currentCsrf) {
                                        subscription.markDisconnected(CloseReason(KINDLE_WS_CLOSE_UNAUTHORIZED, "会话已失效"))
                                        break
                                    }
                                }
                            } catch (_: CancellationException) {
                                // Normal disconnect
                            }
                        }

                        try {
                            for (frame in incoming) {
                                if (subscription.isDisconnected()) break
                                if (frame !is Frame.Text) continue
                                val raw = frame.readText()
                                if (raw.length > KINDLE_WS_MAX_CLIENT_TEXT_BYTES) {
                                    close(CloseReason(CloseReason.Codes.TOO_BIG, "消息过大"))
                                    break
                                }
                                val msg = runCatching {
                                    kindleWireJson.decodeFromString<KindleRealtimeClientMessage>(raw)
                                }.getOrNull() ?: continue
                                when (msg.type) {
                                    "ping" -> {
                                        val pongOk = sendMutex.withLock {
                                            sendRawLocked(
                                                KindleRealtimeEnvelope(
                                                    type = "pong",
                                                    epoch = realtimeHub.epoch,
                                                    revision = 0L,
                                                ),
                                            )
                                        }
                                        if (!pongOk) {
                                            if (!subscription.isDisconnected()) {
                                                close(CloseReason(CloseReason.Codes.GOING_AWAY, "发送超时"))
                                            }
                                            break
                                        }
                                    }
                                    "subscribe" -> {
                                        val prevTopics = subscription.snapshotTopics()
                                        val nextTopics = KindleRealtimeTopic.parseList(msg.topics)
                                        val addedTopics = nextTopics - prevTopics
                                        if (addedTopics.isNotEmpty()) {
                                            realtimeHub.ensureTopicsReady(addedTopics, forceRefresh = false)
                                            val sent = sendMutex.withLock {
                                                if (subscription.isDisconnected()) return@withLock false
                                                val addedSnapshot = realtimeHub.readCachedEnvelope("snapshot", addedTopics)
                                                val ok = sendRawLocked(addedSnapshot.envelope)
                                                if (ok) {
                                                    subscription.updateTopics(nextTopics, addedSnapshot.topicRevisions)
                                                }
                                                ok
                                            }
                                            if (!sent) {
                                                if (!subscription.isDisconnected()) {
                                                    close(CloseReason(CloseReason.Codes.GOING_AWAY, "发送超时"))
                                                }
                                                break
                                            }
                                        } else {
                                            sendMutex.withLock {
                                                subscription.updateTopics(nextTopics)
                                            }
                                        }
                                        realtimeHub.ensureDirtyTopicsRefreshedFor(nextTopics)
                                    }
                                }
                            }
                        } finally {
                            sender.cancel()
                            sessionGuard.cancel()
                        }
                    }
                } finally {
                    realtimeHub.unregister(subscription)
                }
            }
        }
        post("/devices/pairing-codes") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            call.respondKindle(service.createPairingCode(call.receive<KindleDeviceName>().deviceName))
        } }
        post("/devices/pair") { call.kindleRequest {
            call.respondKindle(service.pair(call.receive<KindlePairRequest>(), call.request.origin.remoteHost))
        } }
        get("/devices") { call.kindleRequest {
            call.requireKindleAdmin(auth)
            call.respondKindle(service.devices())
        } }
        delete("/devices/{device_id}") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            val deviceId = call.parameters["device_id"]
                ?: throw KindleSyncException(400, "invalid_request", "缺少设备编号")
            if (call.request.queryParameters["purge"]?.toBooleanStrictOrNull() == true) {
                service.deleteRevoked(deviceId)
            } else {
                service.revoke(deviceId)
            }
            call.respond(HttpStatusCode.NoContent)
        } }
        get("/draft") { call.kindleRequest {
            call.requireKindleAdmin(auth)
            call.respondKindle(service.draft())
        } }
        post("/publish") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            call.respondKindle(service.publish(call.receive<KindlePublishRequest>()))
        } }
        get("/publish/auto-status") { call.kindleRequest {
            call.requireKindleAdmin(auth)
            call.respondKindle(autoPublish.status())
        } }
        post("/publish/auto-retry") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            call.respondKindle(autoPublish.retryNow())
        } }
        get("/sync") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            val params = call.request.queryParameters
            call.respondKindle(
                service.sync(
                    device,
                    params["cursor"],
                    includeShelfGroups = params["shelf_groups"] == "1",
                    capabilities = call.deviceCapabilities(),
                ),
            )
        } }
        get("/bundles/{bundle_id}") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            val bundleId = call.parameters["bundle_id"] ?: throw KindleSyncException(400, "invalid_request", "缺少同步包编号")
            val (descriptor, path) = service.bundle(device, bundleId)
            call.respondFileRange(path, ContentType.Application.Zip, descriptor.sha256, "private, max-age=31536000, immutable",
                strictRange = true, honorIfRange = true)
        } }
        get("/books/{book_id}/epub") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            val bookId = call.parameters["book_id"] ?: throw KindleSyncException(400, "invalid_request", "缺少书籍编号")
            val (descriptor, path) = service.publishedEpub(device, bookId)
            call.respondFileRange(
                path,
                ContentType.parse(descriptor.mediaType),
                descriptor.sha256,
                "private, max-age=31536000, immutable",
                strictRange = true,
                honorIfRange = true,
            )
        } }
        post("/sync/ack") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(service.ack(device, call.receive<KindleAckRequest>()))
        } }
        post("/progress") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(service.progress(device, call.receive<KindleProgressRequest>()))
        } }
        get("/updates") { call.kindleRequest {
            call.requireKindleAdmin(auth)
            call.respondKindle(service.updateTasks())
        } }
        post("/updates/pause") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            service.pausePublicationUpdate(call.receive<KindleUpdateTarget>().bookId)
            call.respond(HttpStatusCode.NoContent)
        } }
        post("/updates/retry") { call.kindleRequest {
            call.requireKindleAdmin(auth, write = true)
            service.retryPublicationUpdate(call.receive<KindleUpdateTarget>().bookId)
            call.respond(HttpStatusCode.NoContent)
        } }
        get("/books/{book_id}/export") { call.kindleRequest {
            call.requireKindleAdmin(auth)
            val bookId = call.parameters["book_id"] ?: throw KindleSyncException(400, "invalid_request", "缺少书籍编号")
            val exported = service.exportEpub(bookId)
            val path = service.exportPath(bookId, exported.filename)
            call.response.header(HttpHeaders.ContentType, exported.mediaType)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${exported.filename}\"")
            call.response.header(HttpHeaders.ETag, "\"${exported.sha256}\"")
            call.respondFile(path.toFile())
        } }
        get("/progress/conflicts") { call.kindleRequest {
            val deviceId = call.requireKindleReaderOrAdmin(auth, service)
            call.respondKindle(service.conflicts(deviceId))
        } }
        post("/progress/conflicts/{conflict_id}/resolve") { call.kindleRequest {
            val deviceId = call.requireKindleReaderOrAdmin(auth, service, write = true)
            val conflictId = call.parameters["conflict_id"]
                ?: throw KindleSyncException(400, "invalid_request", "缺少冲突编号")
            call.respondKindle(service.resolveConflict(deviceId, conflictId, call.receive<KindleConflictResolutionRequest>()))
        } }
    }
    route("/api/v2") {
        get("/capabilities") { call.kindleRequest {
            call.respondKindle(service.v2Capabilities())
        } }
        get("/sync/library") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(
                service.syncV2Library(
                    device,
                    call.request.queryParameters["cursor"],
                    capabilities = call.deviceCapabilities(),
                ),
            )
        } }
        post("/sync/library/ack") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(service.ackV2Library(device, call.receive<KindleV2AckRequest>()))
        } }
        get("/sync/progress") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(service.syncV2Progress(device, call.request.queryParameters["cursor"]))
        } }
        post("/sync/progress/ack") { call.kindleRequest {
            val device = call.requireKindleDevice(service)
            call.respondKindle(service.ackV2Progress(device, call.receive<KindleV2AckRequest>()))
        } }
    }
}
