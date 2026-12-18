package io.legado.server

import io.ktor.websocket.CloseReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Post-commit mutation signals emitted by [Database] outside its write lock.
 */
enum class KindleChangeSignal {
    PLAN_CHANGED,
    CACHE_PROGRESS,
    CACHE_STATE,
    PUBLICATION_CHANGED,
    DEVICES_CHANGED,
    CONFLICTS_CHANGED,
}

enum class KindleRealtimeTopic(val wire: String) {
    AUTO("auto"),
    DRAFT("draft"),
    DEVICES("devices"),
    CONFLICTS("conflicts");

    companion object {
        val ALL: Set<KindleRealtimeTopic> = EnumSet.allOf(KindleRealtimeTopic::class.java)

        fun parseList(raw: Collection<String>?): Set<KindleRealtimeTopic> {
            if (raw.isNullOrEmpty()) return ALL
            val out = EnumSet.noneOf(KindleRealtimeTopic::class.java)
            for (item in raw) {
                val normalized = item.trim().lowercase()
                entries.firstOrNull { it.wire == normalized }?.let { out.add(it) }
            }
            return if (out.isEmpty()) ALL else out
        }
    }
}

@Serializable
data class KindleRealtimeData(
    val auto: KindleAutoPublishStatus? = null,
    val draft: KindleDraftResponse? = null,
    val devices: List<KindleDeviceSummary>? = null,
    val conflicts: List<KindleProgressConflict>? = null,
)

@Serializable
data class KindleRealtimeEnvelope(
    val type: String,
    val epoch: String,
    val revision: Long,
    val data: KindleRealtimeData? = null,
    val message: String? = null,
)

@Serializable
data class KindleRealtimeClientMessage(
    val type: String,
    val csrf: String? = null,
    val topics: List<String>? = null,
)

/**
 * Single-aggregator, partitioned-snapshot real-time hub for Kindle management state.
 *
 * - Shares cached snapshots and revisions across all connected WebUI clients.
 * - Never executes database queries or network IO while holding [Database] locks.
 * - Slow clients coalesce pending topics and always receive the latest snapshot per topic.
 */
class KindleRealtimeHub(
    private val service: KindleSyncService,
    private val autoPublish: KindleAutoPublishScheduler,
    val epoch: String = UUID.randomUUID().toString(),
    private val maxGlobalConnections: Int = 64,
    private val maxSessionConnections: Int = 6,
    private val log: (String) -> Unit = {},
) {
    class Subscription internal constructor(
        val id: String,
        val sessionId: String,
        initialTopics: Set<KindleRealtimeTopic>,
        internal val onDisconnect: (CloseReason) -> Unit,
    ) {
        internal val lock = Any()
        internal val topics: EnumSet<KindleRealtimeTopic> = EnumSet.copyOf(initialTopics)
        internal val sentRevisions: MutableMap<KindleRealtimeTopic, Long> = mutableMapOf()
        internal val wakeups: Channel<Unit> = Channel(Channel.CONFLATED)

        fun updateTopics(
            next: Set<KindleRealtimeTopic>,
            sentNow: Map<KindleRealtimeTopic, Long> = emptyMap(),
        ) {
            synchronized(lock) {
                topics.clear()
                topics.addAll(next)
                for ((topic, rev) in sentNow) {
                    val prev = sentRevisions[topic] ?: 0L
                    if (rev > prev) sentRevisions[topic] = rev
                }
            }
            wakeups.trySend(Unit)
        }

        internal fun snapshotTopics(): Set<KindleRealtimeTopic> = synchronized(lock) {
            EnumSet.copyOf(topics)
        }

        internal fun markSent(revisions: Map<KindleRealtimeTopic, Long>) {
            synchronized(lock) {
                for ((topic, rev) in revisions) {
                    val prev = sentRevisions[topic] ?: 0L
                    if (rev > prev) sentRevisions[topic] = rev
                }
            }
        }

        internal fun pendingTopics(currentRevisions: Map<KindleRealtimeTopic, Long>): Set<KindleRealtimeTopic> =
            synchronized(lock) {
                val out = EnumSet.noneOf(KindleRealtimeTopic::class.java)
                for (topic in topics) {
                    val latest = currentRevisions[topic] ?: 0L
                    val sent = sentRevisions[topic] ?: 0L
                    if (latest > sent) out.add(topic)
                }
                out
            }

        internal fun isInterestedIn(topic: KindleRealtimeTopic): Boolean = synchronized(lock) {
            topic in topics
        }
    }

    internal data class SnapshotResult(
        val envelope: KindleRealtimeEnvelope,
        val topicRevisions: Map<KindleRealtimeTopic, Long>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val stateLock = Any()

    private var globalRevision = 0L
    private var cachedAuto: KindleAutoPublishStatus = autoPublish.status()
    private var autoRev = 1L
    private var cachedDraft: KindleDraftResponse? = null
    private var draftRev = 0L
    private var cachedDevices: List<KindleDeviceSummary>? = null
    private var devicesRev = 0L
    private var cachedConflicts: List<KindleProgressConflict>? = null
    private var conflictsRev = 0L

    private val dirtyTopics: EnumSet<KindleRealtimeTopic> = EnumSet.of(
        KindleRealtimeTopic.DRAFT,
        KindleRealtimeTopic.DEVICES,
        KindleRealtimeTopic.CONFLICTS,
    )
    private val planSignalSeq = AtomicLong(0L)
    private val aggregatorWakeups = Channel<Unit>(Channel.CONFLATED)

    private val subscribers = CopyOnWriteArraySet<Subscription>()
    private val totalConnections = AtomicInteger(0)
    private val sessionConnections = ConcurrentHashMap<String, AtomicInteger>()

    init {
        globalRevision = 1L
    }

    fun start() {
        if (started.getAndSet(true)) return
        scope.launch {
            autoPublish.statusFlow.collect { nextStatus ->
                var changed = false
                synchronized(stateLock) {
                    if (nextStatus != cachedAuto) {
                        cachedAuto = nextStatus
                        globalRevision++
                        autoRev = globalRevision
                        changed = true
                    }
                }
                if (changed) notifySubscribers(EnumSet.of(KindleRealtimeTopic.AUTO))
            }
        }
        scope.launch { aggregatorLoop() }
    }

    fun stop() {
        started.set(false)
        val reason = CloseReason(CloseReason.Codes.GOING_AWAY, "服务正在关闭")
        for (sub in subscribers.toList()) {
            runCatching { sub.onDisconnect(reason) }
        }
        subscribers.clear()
        totalConnections.set(0)
        sessionConnections.clear()
        scope.cancel()
    }

    /**
     * Entry point wired into [Database.setKindleChangeListener].
     * Always called outside [Database] locks; strictly non-blocking.
     */
    fun onDatabaseChanges(signals: Set<KindleChangeSignal>) {
        if (signals.isEmpty()) return
        val planChanged = KindleChangeSignal.PLAN_CHANGED in signals ||
            KindleChangeSignal.PUBLICATION_CHANGED in signals
        val cacheStateChanged = KindleChangeSignal.CACHE_STATE in signals
        val cacheProgressChanged = KindleChangeSignal.CACHE_PROGRESS in signals

        if (planChanged) {
            planSignalSeq.incrementAndGet()
            autoPublish.invalidatePlan()
        } else if (cacheStateChanged) {
            autoPublish.wakeForCacheState()
        } else if (cacheProgressChanged) {
            autoPublish.wakeForCacheProgress()
        }

        val toDirty = EnumSet.noneOf(KindleRealtimeTopic::class.java)
        if (planChanged) toDirty.add(KindleRealtimeTopic.DRAFT)
        if (KindleChangeSignal.DEVICES_CHANGED in signals) toDirty.add(KindleRealtimeTopic.DEVICES)
        if (KindleChangeSignal.CONFLICTS_CHANGED in signals) toDirty.add(KindleRealtimeTopic.CONFLICTS)

        if (toDirty.isNotEmpty()) {
            synchronized(stateLock) {
                dirtyTopics.addAll(toDirty)
            }
            if (hasSubscriberForAny(toDirty)) {
                aggregatorWakeups.trySend(Unit)
            }
        }
    }

    /**
     * Reuse the draft already evaluated by [KindleAutoPublishScheduler] to avoid redundant queries.
     */
    internal fun onSchedulerDraftEvaluated(draft: KindleDraftResponse, planSeqBeforeEval: Long) {
        var changed = false
        synchronized(stateLock) {
            if (draft != cachedDraft) {
                cachedDraft = draft
                globalRevision++
                draftRev = globalRevision
                changed = true
            }
            if (planSignalSeq.get() == planSeqBeforeEval) {
                dirtyTopics.remove(KindleRealtimeTopic.DRAFT)
            }
        }
        if (changed) notifySubscribers(EnumSet.of(KindleRealtimeTopic.DRAFT))
    }

    internal fun currentPlanSignalSeq(): Long = planSignalSeq.get()

    fun tryRegister(
        sessionId: String,
        topics: Set<KindleRealtimeTopic>,
        onDisconnect: (CloseReason) -> Unit,
    ): Subscription? {
        while (true) {
            val currentTotal = totalConnections.get()
            if (currentTotal >= maxGlobalConnections) return null
            if (totalConnections.compareAndSet(currentTotal, currentTotal + 1)) break
        }
        val sessionCounter = sessionConnections.computeIfAbsent(sessionId) { AtomicInteger(0) }
        val sessionCount = sessionCounter.incrementAndGet()
        if (sessionCount > maxSessionConnections) {
            sessionCounter.decrementAndGet()
            totalConnections.decrementAndGet()
            return null
        }
        val subscription = Subscription(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            initialTopics = topics,
            onDisconnect = onDisconnect,
        )
        subscribers.add(subscription)
        return subscription
    }

    fun unregister(subscription: Subscription) {
        if (!subscribers.remove(subscription)) return
        totalConnections.updateAndGet { (it - 1).coerceAtLeast(0) }
        sessionConnections.computeIfPresent(subscription.sessionId) { _, counter ->
            val next = counter.decrementAndGet()
            if (next <= 0) null else counter
        }
        subscription.wakeups.close()
    }

    fun disconnectSession(sessionId: String, reason: CloseReason = CloseReason(4401, "会话已失效")) {
        for (sub in subscribers.toList()) {
            if (sub.sessionId == sessionId) {
                runCatching { sub.onDisconnect(reason) }
            }
        }
    }

    internal suspend fun buildSnapshot(
        topics: Set<KindleRealtimeTopic>,
        forceRefresh: Boolean = false,
    ): SnapshotResult {
        val toRefresh = EnumSet.noneOf(KindleRealtimeTopic::class.java)
        synchronized(stateLock) {
            for (topic in topics) {
                if (topic == KindleRealtimeTopic.AUTO) continue
                val missing = when (topic) {
                    KindleRealtimeTopic.DRAFT -> cachedDraft == null
                    KindleRealtimeTopic.DEVICES -> cachedDevices == null
                    KindleRealtimeTopic.CONFLICTS -> cachedConflicts == null
                    KindleRealtimeTopic.AUTO -> false
                }
                if (forceRefresh || missing || topic in dirtyTopics) {
                    toRefresh.add(topic)
                }
            }
        }
        if (toRefresh.isNotEmpty()) {
            refreshTopics(toRefresh)
        }
        return readCachedEnvelope("snapshot", topics)
    }

    internal fun buildPendingUpdate(subscription: Subscription): SnapshotResult? {
        val revs = currentTopicRevisions()
        val pending = subscription.pendingTopics(revs)
        if (pending.isEmpty()) return null
        return readCachedEnvelope("update", pending)
    }

    internal fun ensureDirtyTopicsRefreshedFor(topics: Set<KindleRealtimeTopic>) {
        val needed = synchronized(stateLock) {
            topics.any { it != KindleRealtimeTopic.AUTO && it in dirtyTopics }
        }
        if (needed) aggregatorWakeups.trySend(Unit)
    }

    private fun currentTopicRevisions(): Map<KindleRealtimeTopic, Long> = synchronized(stateLock) {
        mapOf(
            KindleRealtimeTopic.AUTO to autoRev,
            KindleRealtimeTopic.DRAFT to draftRev,
            KindleRealtimeTopic.DEVICES to devicesRev,
            KindleRealtimeTopic.CONFLICTS to conflictsRev,
        )
    }

    private fun readCachedEnvelope(type: String, topics: Set<KindleRealtimeTopic>): SnapshotResult =
        synchronized(stateLock) {
            val revisions = mutableMapOf<KindleRealtimeTopic, Long>()
            var auto: KindleAutoPublishStatus? = null
            var draft: KindleDraftResponse? = null
            var devices: List<KindleDeviceSummary>? = null
            var conflicts: List<KindleProgressConflict>? = null
            var maxRev = 0L

            if (KindleRealtimeTopic.AUTO in topics) {
                auto = cachedAuto
                revisions[KindleRealtimeTopic.AUTO] = autoRev
                if (autoRev > maxRev) maxRev = autoRev
            }
            if (KindleRealtimeTopic.DRAFT in topics && cachedDraft != null) {
                draft = cachedDraft
                revisions[KindleRealtimeTopic.DRAFT] = draftRev
                if (draftRev > maxRev) maxRev = draftRev
            }
            if (KindleRealtimeTopic.DEVICES in topics && cachedDevices != null) {
                devices = cachedDevices
                revisions[KindleRealtimeTopic.DEVICES] = devicesRev
                if (devicesRev > maxRev) maxRev = devicesRev
            }
            if (KindleRealtimeTopic.CONFLICTS in topics && cachedConflicts != null) {
                conflicts = cachedConflicts
                revisions[KindleRealtimeTopic.CONFLICTS] = conflictsRev
                if (conflictsRev > maxRev) maxRev = conflictsRev
            }
            val effectiveRev = globalRevision
            SnapshotResult(
                envelope = KindleRealtimeEnvelope(
                    type = type,
                    epoch = epoch,
                    revision = effectiveRev,
                    data = KindleRealtimeData(
                        auto = auto,
                        draft = draft,
                        devices = devices,
                        conflicts = conflicts,
                    ),
                ),
                topicRevisions = revisions,
            )
        }

    private suspend fun aggregatorLoop() {
        while (scope.isActive) {
            aggregatorWakeups.receive()
            // Brief coalescing window so bursts of DB mutations collapse into one query per topic.
            delay(AGGREGATOR_COALESCE_MS)
            // Drain any extra wakeups queued during coalescing window.
            while (aggregatorWakeups.tryReceive().isSuccess) { /* drained */ }

            val toRefresh = synchronized(stateLock) {
                val activeInterest = activeSubscribedTopics()
                val out = EnumSet.noneOf(KindleRealtimeTopic::class.java)
                for (topic in dirtyTopics) {
                    if (topic != KindleRealtimeTopic.AUTO && topic in activeInterest) {
                        out.add(topic)
                    }
                }
                out
            }
            if (toRefresh.isEmpty()) continue
            try {
                refreshTopics(toRefresh)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log("Kindle realtime aggregator failed: ${error.message}")
                delay(1_000)
            }
        }
    }

    private suspend fun refreshTopics(topics: Set<KindleRealtimeTopic>) {
        val changed = EnumSet.noneOf(KindleRealtimeTopic::class.java)

        if (KindleRealtimeTopic.DRAFT in topics) {
            val seqBefore = planSignalSeq.get()
            val freshDraft = withContext(Dispatchers.IO) { service.draft() }
            synchronized(stateLock) {
                if (freshDraft != cachedDraft) {
                    cachedDraft = freshDraft
                    globalRevision++
                    draftRev = globalRevision
                    changed.add(KindleRealtimeTopic.DRAFT)
                }
                if (planSignalSeq.get() == seqBefore) {
                    dirtyTopics.remove(KindleRealtimeTopic.DRAFT)
                }
            }
        }

        if (KindleRealtimeTopic.DEVICES in topics) {
            synchronized(stateLock) { dirtyTopics.remove(KindleRealtimeTopic.DEVICES) }
            try {
                val freshDevices = withContext(Dispatchers.IO) { service.devices().devices }
                synchronized(stateLock) {
                    if (freshDevices != cachedDevices) {
                        cachedDevices = freshDevices
                        globalRevision++
                        devicesRev = globalRevision
                        changed.add(KindleRealtimeTopic.DEVICES)
                    }
                }
            } catch (error: Throwable) {
                synchronized(stateLock) { dirtyTopics.add(KindleRealtimeTopic.DEVICES) }
                throw error
            }
        }

        if (KindleRealtimeTopic.CONFLICTS in topics) {
            synchronized(stateLock) { dirtyTopics.remove(KindleRealtimeTopic.CONFLICTS) }
            try {
                val freshConflicts = withContext(Dispatchers.IO) { service.conflicts().conflicts }
                synchronized(stateLock) {
                    if (freshConflicts != cachedConflicts) {
                        cachedConflicts = freshConflicts
                        globalRevision++
                        conflictsRev = globalRevision
                        changed.add(KindleRealtimeTopic.CONFLICTS)
                    }
                }
            } catch (error: Throwable) {
                synchronized(stateLock) { dirtyTopics.add(KindleRealtimeTopic.CONFLICTS) }
                throw error
            }
        }

        if (changed.isNotEmpty()) {
            notifySubscribers(changed)
        }
    }

    private fun activeSubscribedTopics(): EnumSet<KindleRealtimeTopic> {
        val out = EnumSet.noneOf(KindleRealtimeTopic::class.java)
        for (sub in subscribers) {
            out.addAll(sub.snapshotTopics())
        }
        return out
    }

    private fun hasSubscriberForAny(topics: Set<KindleRealtimeTopic>): Boolean {
        for (sub in subscribers) {
            for (topic in topics) {
                if (sub.isInterestedIn(topic)) return true
            }
        }
        return false
    }

    private fun notifySubscribers(changedTopics: Set<KindleRealtimeTopic>) {
        for (sub in subscribers) {
            var match = false
            for (topic in changedTopics) {
                if (sub.isInterestedIn(topic)) {
                    match = true
                    break
                }
            }
            if (match) sub.wakeups.trySend(Unit)
        }
    }

    private companion object {
        const val AGGREGATOR_COALESCE_MS = 120L
    }
}
