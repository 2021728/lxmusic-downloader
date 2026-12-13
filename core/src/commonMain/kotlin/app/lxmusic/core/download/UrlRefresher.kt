package app.lxmusic.core.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * URL 刷新单飞（大纲 2.2.4 / 陷阱 6）。
 *
 * 同一任务上并发的多个 worker 同时收到 403 时，只能发一次 musicUrl 请求，
 * 其余 worker 等待同一个结果后再从各自断点续传。
 */
class UrlRefresher {

    private class InFlight(val deferred: CompletableDeferred<String>)

    private val mutex = Mutex()
    private val inflight = mutableMapOf<String, InFlight>()

    /** 当前正在进行中的刷新任务数（诊断/测试用）。 */
    suspend fun inflightCount(): Int = mutex.withLock { inflight.size }

    suspend fun refresh(taskId: String, fetch: suspend () -> String): String {
        val (entry, isOwner) = mutex.withLock {
            val existing = inflight[taskId]
            if (existing != null) {
                existing to false
            } else {
                val created = InFlight(CompletableDeferred())
                inflight[taskId] = created
                created to true
            }
        }

        if (isOwner) {
            try {
                val url = fetch()
                entry.deferred.complete(url)
            } catch (t: Throwable) {
                entry.deferred.completeExceptionally(t)
            } finally {
                mutex.withLock { inflight.remove(taskId) }
            }
        }
        return entry.deferred.await()
    }
}

/** 刷新节奏：5s → 15s → 60s，禁止风暴式重试（大纲 2.2.4）。 */
data class RetryPolicy(
    val refreshDelaysMillis: List<Long> = listOf(5_000L, 15_000L, 60_000L),
    val maxRefreshPerTask: Int = 3,
    val transientRetryPerQuality: Int = 3,
) {
    fun delayFor(refreshIndex: Int): Long =
        refreshDelaysMillis.getOrElse(refreshIndex) { refreshDelaysMillis.lastOrNull() ?: 0L }
}
