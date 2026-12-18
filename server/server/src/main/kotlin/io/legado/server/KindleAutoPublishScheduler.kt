package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Event-driven debounced automatic shelf scheduler.
 *
 * Each changed network book becomes visible to Kindle as soon as that book reports a
 * complete text cache. A failed or slow cache for another book only keeps that other
 * book off the shelf and never blocks books that are already ready.
 */
class KindleAutoPublishScheduler(
    private val service: KindleSyncService,
    private val database: Database,
    private val enabled: Boolean = true,
    private val debounceMs: Long = 15_000,
    private val retryDelayMs: Long = 60_000,
    private val scanIntervalMs: Long = 5 * 60_000L,
    private val planRefreshMs: Long = 5 * 60_000L,
    private val cacheProgressThrottleMs: Long = 300L,
    private val afterPublish: suspend () -> Unit = {},
    private val now: () -> Instant = Instant::now,
    private val log: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val retryRequested = AtomicBoolean(false)
    private val planDirty = AtomicBoolean(true)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    private val cacheProgressDirty = AtomicBoolean(false)
    private val cacheProgressFlushScheduled = AtomicBoolean(false)
    private val lastCacheProgressWakeMs = AtomicLong(0L)

    @Volatile
    private var draftObserver: ((KindleDraftResponse, Long) -> Unit)? = null

    @Volatile
    private var planSeqProvider: (() -> Long)? = null

    @Volatile
    private var draftRefreshSerializer: (suspend (suspend () -> KindleAutoPublishPlan) -> KindleAutoPublishPlan)? = null

    private val _statusFlow = MutableStateFlow(
        KindleAutoPublishStatus(
            enabled = enabled,
            state = if (enabled) "observing" else "disabled",
        ),
    )
    val statusFlow: StateFlow<KindleAutoPublishStatus> = _statusFlow.asStateFlow()

    private fun updateStatus(next: KindleAutoPublishStatus) {
        _statusFlow.value = next
    }

    internal fun attachDraftObserver(
        planSeqProvider: () -> Long,
        observer: (KindleDraftResponse, Long) -> Unit,
        serializer: (suspend (suspend () -> KindleAutoPublishPlan) -> KindleAutoPublishPlan)? = null,
    ) {
        this.planSeqProvider = planSeqProvider
        this.draftObserver = observer
        this.draftRefreshSerializer = serializer
    }

    fun start() {
        if (!enabled || started.getAndSet(true)) return
        planDirty.set(true)
        wakeups.trySend(Unit)
        scope.launch { runLoop() }
    }

    fun stop() {
        started.set(false)
        scope.cancel()
    }

    fun status(): KindleAutoPublishStatus = _statusFlow.value

    /** Mark draft/auto-publish plan stale and wake the loop immediately. */
    fun invalidatePlan() {
        if (!enabled) return
        planDirty.set(true)
        wakeups.trySend(Unit)
    }

    /** Wake immediately on discrete cache state transitions (ready/failed/paused/pending/idle). */
    fun wakeForCacheState() {
        if (!enabled) return
        cacheProgressDirty.set(false)
        lastCacheProgressWakeMs.set(now().toEpochMilli())
        wakeups.trySend(Unit)
    }

    /**
     * Fixed-window throttled wakeup for high-frequency chapter cache progress writes.
     * Guarantees trailing flush so the latest chapter count is never dropped.
     */
    fun wakeForCacheProgress() {
        if (!enabled) return
        val currentMs = now().toEpochMilli()
        val lastMs = lastCacheProgressWakeMs.get()
        val elapsed = currentMs - lastMs
        if (elapsed >= cacheProgressThrottleMs && lastCacheProgressWakeMs.compareAndSet(lastMs, currentMs)) {
            cacheProgressDirty.set(false)
            wakeups.trySend(Unit)
            return
        }
        cacheProgressDirty.set(true)
        if (started.get() && cacheProgressFlushScheduled.compareAndSet(false, true)) {
            val waitMs = (cacheProgressThrottleMs - elapsed).coerceIn(50L, cacheProgressThrottleMs)
            scope.launch {
                try {
                    delay(waitMs)
                } finally {
                    cacheProgressFlushScheduled.set(false)
                }
                if (cacheProgressDirty.getAndSet(false)) {
                    lastCacheProgressWakeMs.set(now().toEpochMilli())
                    wakeups.trySend(Unit)
                }
            }
        }
    }

    /** Finish the current debounce immediately. Cache readiness remains mandatory. */
    fun retryNow(): KindleAutoPublishStatus {
        if (enabled) {
            retryRequested.set(true)
            planDirty.set(true)
            wakeups.trySend(Unit)
        }
        return _statusFlow.value
    }

    private suspend fun awaitWakeup(remainingMs: Long?) {
        when {
            remainingMs == null -> wakeups.receive()
            remainingMs <= 0L -> return
            else -> withTimeoutOrNull(remainingMs) {
                wakeups.receive()
            }
        }
    }

    private suspend fun runLoop() {
        var armedDraftVersion: String? = null
        var armedAt = 0L
        var draining = false
        var singleBookFallback = false
        var consecutiveScanErrors = 0
        var scanErrorUntilMs = 0L
        val deferredUntil = mutableMapOf<String, Long>()
        val deferredErrors = mutableMapOf<String, String>()
        val failureCounts = mutableMapOf<String, Int>()
        var cachedPlan: KindleAutoPublishPlan? = null
        var cachedPlanAt = 0L

        fun deferFailure(key: String, message: String, currentMillis: Long): Long {
            val failures = (failureCounts[key] ?: 0) + 1
            failureCounts[key] = failures
            val exponent = (failures - 1).coerceAtMost(5)
            val delayMs = minOf(MAX_RETRY_DELAY_MS, retryDelayMs * (1L shl exponent))
            val nextRetryAt = currentMillis + delayMs
            deferredUntil[key] = nextRetryAt
            deferredErrors[key] = message
            return nextRetryAt
        }

        while (scope.isActive) {
            // Respect scan error backoff unless an explicit retryNow() requested immediate wake.
            if (scanErrorUntilMs > 0L && !retryRequested.get()) {
                val remainingErr = scanErrorUntilMs - now().toEpochMilli()
                if (remainingErr > 0L) {
                    awaitWakeup(remainingErr)
                    continue
                }
                scanErrorUntilMs = 0L
            }
            // Drain coalesced wakeups before this evaluation pass so any new signal arriving
            // during evaluation will wake the next awaitWakeup immediately.
            while (wakeups.tryReceive().isSuccess) { /* drained */ }
            try {
                val force = retryRequested.getAndSet(false)
                if (force) {
                    scanErrorUntilMs = 0L
                    deferredUntil.clear()
                    deferredErrors.clear()
                    failureCounts.clear()
                    singleBookFallback = false
                    if (armedDraftVersion != null) armedAt = now().toEpochMilli() - debounceMs
                }
                val currentMillis = now().toEpochMilli()
                val shouldRecomputePlan = planDirty.getAndSet(false) ||
                    force ||
                    cachedPlan == null ||
                    currentMillis - cachedPlanAt >= planRefreshMs
                if (shouldRecomputePlan) {
                    try {
                        val serializer = draftRefreshSerializer
                        val evaluatePlan: suspend () -> KindleAutoPublishPlan = {
                            val seqBefore = planSeqProvider?.invoke() ?: 0L
                            val freshPlan = service.autoPublishPlan()
                            draftObserver?.invoke(freshPlan.draft, seqBefore)
                            freshPlan
                        }
                        val freshPlan = if (serializer != null) {
                            serializer(evaluatePlan)
                        } else {
                            evaluatePlan()
                        }
                        cachedPlan = freshPlan
                        cachedPlanAt = currentMillis
                    } catch (error: Throwable) {
                        planDirty.set(true)
                        throw error
                    }
                }

                val plan = checkNotNull(cachedPlan)
                val draft = plan.draft
                if (draft.changes.isEmpty()) {
                    consecutiveScanErrors = 0
                    armedDraftVersion = null
                    draining = false
                    singleBookFallback = false
                    deferredUntil.clear()
                    deferredErrors.clear()
                    failureCounts.clear()
                    updateStatus(
                        _statusFlow.value.copy(
                            enabled = true,
                            state = "observing",
                            draftVersion = null,
                            changes = 0,
                            blockers = emptyList(),
                            currentBookId = null,
                            currentBookTitle = null,
                            waitingSince = null,
                            lastError = null,
                            nextRetryAt = null,
                        ),
                    )
                    awaitWakeup(scanIntervalMs)
                    continue
                }

                val blockers = cacheBlockers(plan.targets)
                consecutiveScanErrors = 0
                val blockedIds = blockers.mapTo(hashSetOf()) { it.bookId }
                val readyTargets = plan.targets.filter { it.bookId !in blockedIds }
                if (readyTargets.isEmpty()) {
                    armedDraftVersion = null
                    draining = false
                    singleBookFallback = false
                    val hardBlocked = blockers.any { it.state == "failed" || it.state == "paused" }
                    updateStatus(
                        _statusFlow.value.copy(
                            enabled = true,
                            state = if (hardBlocked) "blocked" else "caching",
                            draftVersion = draft.draftVersion,
                            changes = draft.changes.size,
                            blockers = blockers,
                            currentBookId = null,
                            currentBookTitle = null,
                            waitingSince = null,
                            lastError = null,
                            nextRetryAt = null,
                        ),
                    )
                    awaitWakeup(scanIntervalMs)
                    continue
                }

                fun key(target: KindleAutoPublishTarget): String =
                    "${target.bookId}\u0000${target.sourceId}\u0000${target.bookUrl}\u0000${target.operation}"

                val activeKeys = plan.targets.mapTo(hashSetOf(), ::key)
                failureCounts.keys.retainAll(activeKeys)
                deferredUntil.keys.retainAll(activeKeys)
                deferredErrors.keys.retainAll(activeKeys)

                val dueTargets = readyTargets.filter { target ->
                    force || currentMillis >= (deferredUntil[key(target)] ?: 0L)
                }
                if (dueTargets.isEmpty()) {
                    armedDraftVersion = null
                    draining = false
                    singleBookFallback = false
                    val nextRetryAt = readyTargets.minOf { deferredUntil[key(it)] ?: Long.MAX_VALUE }
                    val firstError = readyTargets.firstNotNullOfOrNull { deferredErrors[key(it)] }
                    updateStatus(
                        _statusFlow.value.copy(
                            state = "failed",
                            draftVersion = draft.draftVersion,
                            changes = draft.changes.size,
                            blockers = blockers,
                            currentBookId = null,
                            currentBookTitle = null,
                            waitingSince = null,
                            lastError = firstError,
                            nextRetryAt = Instant.ofEpochMilli(nextRetryAt).toString(),
                        ),
                    )
                    val remainingRetry = (nextRetryAt - now().toEpochMilli()).coerceAtLeast(0L)
                    awaitWakeup(minOf(remainingRetry, scanIntervalMs))
                    continue
                }

                // Prefer targets without prior failures so one broken item cannot starve newly ready books.
                val orderedTargets = dueTargets.sortedBy { failureCounts[key(it)] ?: 0 }
                val retryingDueTarget = (failureCounts[key(orderedTargets.first())] ?: 0) > 0
                val batch = if (singleBookFallback || retryingDueTarget) {
                    listOf(orderedTargets.first())
                } else {
                    orderedTargets
                        .filter { (failureCounts[key(it)] ?: 0) == 0 }
                        .take(MAX_BATCH_SIZE)
                }
                val batchLabel = if (batch.size == 1) {
                    batch.first().title
                } else {
                    "${batch.first().title} 等 ${batch.size} 本"
                }

                if (!draining && armedDraftVersion != draft.draftVersion) {
                    armedDraftVersion = draft.draftVersion
                    armedAt = currentMillis
                }
                if (force || draining || retryingDueTarget || currentMillis - armedAt >= debounceMs) {
                    draining = true
                    updateStatus(
                        _statusFlow.value.copy(
                            state = "publishing",
                            draftVersion = draft.draftVersion,
                            changes = draft.changes.size,
                            blockers = blockers,
                            currentBookId = batch.first().bookId,
                            currentBookTitle = batchLabel,
                            waitingSince = Instant.ofEpochMilli(armedAt).toString(),
                            lastError = null,
                            nextRetryAt = null,
                        ),
                    )
                    try {
                        val publication = service.publishSelectedBooks(
                            requestId = "auto_" + UUID.randomUUID().toString().replace("-", ""),
                            draftVersion = draft.draftVersion,
                            bookIds = batch.map { it.bookId },
                            updateDueNow = true,
                        )
                        val remainingChanges = (draft.changes.size - batch.size).coerceAtLeast(0)
                        armedDraftVersion = null
                        cachedPlan = null
                        planDirty.set(true)
                        singleBookFallback = false
                        batch.forEach { target ->
                            val k = key(target)
                            failureCounts.remove(k)
                            deferredUntil.remove(k)
                            deferredErrors.remove(k)
                        }
                        if (remainingChanges == 0) {
                            draining = false
                        }
                        updateStatus(
                            _statusFlow.value.copy(
                                state = "observing",
                                draftVersion = null,
                                changes = remainingChanges,
                                blockers = blockers,
                                currentBookId = null,
                                currentBookTitle = null,
                                waitingSince = null,
                                lastPublicationId = publication.publicationId,
                                lastPublishedAt = publication.publishedAt,
                                lastError = null,
                                nextRetryAt = null,
                            ),
                        )
                        log("automatic shelf completed: $batchLabel")
                        try {
                            afterPublish()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            log("automatic shelf cache refresh failed: ${error.message}")
                        }
                        // Immediately re-evaluate to pick up remaining targets or fresh empty draft.
                        continue
                    } catch (error: KindleSyncException) {
                        if (error.code == "draft_conflict") {
                            armedDraftVersion = null
                            cachedPlan = null
                            planDirty.set(true)
                            draining = false
                            singleBookFallback = false
                            updateStatus(
                                _statusFlow.value.copy(
                                    state = "observing",
                                    draftVersion = draft.draftVersion,
                                    changes = draft.changes.size,
                                    blockers = blockers,
                                    currentBookId = null,
                                    currentBookTitle = null,
                                    lastError = null,
                                ),
                            )
                            continue
                        } else if (batch.size > 1) {
                            // Isolate failing book individually instead of penalizing healthy books in this batch.
                            singleBookFallback = true
                            log("automatic shelf batch failed ($batchLabel), isolating single book: ${error.code}: ${error.message}")
                            continue
                        } else {
                            val candidate = batch.first()
                            val nextRetryAt = deferFailure(
                                key(candidate),
                                error.message ?: error.code,
                                now().toEpochMilli(),
                            )
                            armedDraftVersion = null
                            singleBookFallback = false
                            updateStatus(
                                _statusFlow.value.copy(
                                    state = "failed",
                                    draftVersion = draft.draftVersion,
                                    changes = draft.changes.size,
                                    blockers = blockers,
                                    currentBookId = candidate.bookId,
                                    currentBookTitle = candidate.title,
                                    lastError = error.message ?: error.code,
                                    nextRetryAt = Instant.ofEpochMilli(nextRetryAt).toString(),
                                ),
                            )
                            log("automatic shelf failed: ${candidate.title}, ${error.code}: ${error.message}")
                            // Re-enter loop so dueTargets / earliest nextRetryAt across ALL ready targets is used.
                            continue
                        }
                    } catch (error: Throwable) {
                        if (batch.size > 1) {
                            singleBookFallback = true
                            log("automatic shelf batch failed ($batchLabel), isolating single book: ${error.message}")
                            continue
                        }
                        val candidate = batch.first()
                        val nextRetryAt = deferFailure(
                            key(candidate),
                            error.message ?: error.javaClass.simpleName,
                            now().toEpochMilli(),
                        )
                        armedDraftVersion = null
                        singleBookFallback = false
                        updateStatus(
                            _statusFlow.value.copy(
                                state = "failed",
                                draftVersion = draft.draftVersion,
                                changes = draft.changes.size,
                                blockers = blockers,
                                currentBookId = candidate.bookId,
                                currentBookTitle = candidate.title,
                                lastError = error.message ?: error.javaClass.simpleName,
                                nextRetryAt = Instant.ofEpochMilli(nextRetryAt).toString(),
                            ),
                        )
                        log("automatic shelf failed: ${candidate.title}, ${error.message}")
                        // Re-enter loop so dueTargets / earliest nextRetryAt across ALL ready targets is used.
                        continue
                    }
                } else {
                    updateStatus(
                        _statusFlow.value.copy(
                            state = "waiting",
                            draftVersion = draft.draftVersion,
                            changes = draft.changes.size,
                            blockers = blockers,
                            currentBookId = batch.first().bookId,
                            currentBookTitle = batchLabel,
                            waitingSince = Instant.ofEpochMilli(armedAt).toString(),
                            lastError = null,
                            nextRetryAt = null,
                        ),
                    )
                    val remainingDebounce = (armedAt + debounceMs - now().toEpochMilli()).coerceAtLeast(0L)
                    awaitWakeup(minOf(remainingDebounce, scanIntervalMs))
                    continue
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                consecutiveScanErrors = (consecutiveScanErrors + 1).coerceAtMost(4)
                updateStatus(
                    _statusFlow.value.copy(
                        state = "failed",
                        lastError = error.message ?: error.javaClass.simpleName,
                    ),
                )
                log("automatic shelf scan failed: ${error.message}")
                val backoffMs = (SCAN_ERROR_BASE_DELAY_MS shl (consecutiveScanErrors - 1))
                    .coerceAtMost(SCAN_ERROR_MAX_DELAY_MS)
                scanErrorUntilMs = now().toEpochMilli() + backoffMs
                awaitWakeup(backoffMs)
            }
        }
    }

    private fun cacheBlockers(targets: List<KindleAutoPublishTarget>): List<KindleAutoPublishBlocker> =
        targets.mapNotNull { target ->
            if (target.operation == "delete_book" || target.local) return@mapNotNull null
            val readiness = database.bookCacheReadiness(target.sourceId, target.bookUrl)
            val ready = readiness?.state == "ready" &&
                readiness.totalChapters > 0 &&
                readiness.fullBook
            val state = if (readiness?.state == "ready" && !ready) "partial" else readiness?.state ?: "not_started"
            if (ready) null else KindleAutoPublishBlocker(
                bookId = target.bookId,
                title = target.title,
                state = state,
                cachedChapters = readiness?.cachedChapters ?: 0,
                totalChapters = readiness?.totalChapters ?: 0,
                lastError = readiness?.lastError,
            )
        }

    private companion object {
        const val MAX_BATCH_SIZE = 20
        const val MAX_RETRY_DELAY_MS = 30L * 60 * 1000
        const val SCAN_ERROR_BASE_DELAY_MS = 5_000L
        const val SCAN_ERROR_MAX_DELAY_MS = 60_000L
    }
}
