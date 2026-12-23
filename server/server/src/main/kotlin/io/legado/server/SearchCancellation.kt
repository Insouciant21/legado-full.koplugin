package io.legado.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class SearchCancellation private constructor(timeoutMillis: Long) {
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    private val cancelled = CountDownLatch(1)
    @Volatile private var activeCall: Call? = null

    private fun cancel() {
        cancelled.countDown()
        activeCall?.cancel()
    }

    private fun checkActive() {
        if (cancelled.count == 0L || deadline - System.nanoTime() <= 0L) {
            throw RuleExecutionException("书源搜索超时")
        }
    }

    companion object {
        private val current = ThreadLocal<SearchCancellation>()

        suspend fun <T> run(timeoutMillis: Long, block: () -> T): T = suspendCancellableCoroutine { continuation ->
            val search = SearchCancellation(timeoutMillis)
            continuation.invokeOnCancellation { search.cancel() }
            Dispatchers.IO.asExecutor().execute {
                if (!continuation.isActive) return@execute
                current.set(search)
                val result = try {
                    runCatching {
                        search.checkActive()
                        block().also { search.checkActive() }
                    }
                } finally {
                    current.remove()
                }
                continuation.resumeWith(result)
            }
        }

        fun ensureActive() {
            current.get()?.checkActive()
        }

        fun isActive(): Boolean = current.get() != null

        fun awaitRateLimit(nanos: Long) {
            val search = current.get() ?: return TimeUnit.NANOSECONDS.sleep(nanos)
            search.cancelled.await(minOf(nanos, search.deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
            search.checkActive()
        }

        fun <T> withCall(call: Call, block: () -> T): T {
            val search = current.get() ?: return block()
            search.activeCall = call
            try {
                search.checkActive()
                return block()
            } finally {
                search.activeCall = null
            }
        }
    }
}
