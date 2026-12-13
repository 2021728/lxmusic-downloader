package app.lxmusic.core.download

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 分段协调器（大纲 2.2.3）。
 *
 * 关键点：固定 N 段平均分到底会让尾部慢段拖死整体（陷阱 7）。
 * 因此任一 worker 完成时调用 [complete] 会原子的把「最大剩余未开始段」对半拆开，
 * 把后半段交给该 worker 继续下，形成动态重分段。
 */
class SegmentationCoordinator(
    val totalBytes: Long,
    initialSegments: Int = defaultSegmentCount(totalBytes),
    private val minStealBytes: Long = MIN_STEAL_BYTES,
) {

    data class Snapshot(
        val index: Int,
        val start: Long,
        val endInclusive: Long,
        val downloaded: Long,
        val claimed: Boolean,
        val completed: Boolean,
    ) {
        val length: Long get() = endInclusive - start + 1
    }

    private class Segment(
        val index: Int,
        val start: Long,
        var endInclusive: Long,
        var downloaded: Long = 0,
        var claimed: Boolean = false,
        var completed: Boolean = false,
    ) {
        val length: Long get() = endInclusive - start + 1
    }

    private val mutex = Mutex()
    private val segments = mutableListOf<Segment>()

    init {
        require(totalBytes > 0) { "totalBytes must be > 0" }
        val count = initialSegments.coerceIn(1, MAX_SEGMENTS)
            .coerceAtMost((totalBytes / TARGET_CHUNK_BYTES).coerceAtLeast(1L).toInt())
        val chunk = (totalBytes + count - 1) / count
        var start = 0L
        var index = 0
        while (start < totalBytes && index < count) {
            val end = (start + chunk - 1).coerceAtMost(totalBytes - 1)
            segments += Segment(index = index, start = start, endInclusive = end)
            start = end + 1
            index++
        }
    }

    /** 领取下一个未开始的段；没有则返回 null（此时应等待其他 worker 或结束）。 */
    suspend fun claim(): Snapshot? = mutex.withLock {
        val seg = segments.firstOrNull { !it.claimed && !it.completed } ?: return@withLock null
        seg.claimed = true
        seg.toSnapshot()
    }

    /**
     * 标记段完成，并尝试窃取「最大剩余未开始段」的后半段。
     * @return 需要继续下载的新段（已置 claimed），或 null 表示没有可窃取的段。
     */
    suspend fun complete(index: Int): Snapshot? = mutex.withLock {
        segments.getOrNull(index)?.let {
            it.completed = true
            it.claimed = false
            it.downloaded = it.length
        }
        val victim = segments
            .filter { !it.completed && !it.claimed && it.downloaded == 0L && it.length >= minStealBytes * 2 }
            .maxByOrNull { it.length }
            ?: return@withLock null

        val mid = victim.start + victim.length / 2
        val tail = Segment(
            index = (segments.maxOf { it.index }) + 1,
            start = mid,
            endInclusive = victim.endInclusive,
            claimed = true,
        )
        victim.endInclusive = mid - 1
        segments += tail
        tail.toSnapshot()
    }

    /** worker 放弃该段（暂停/失败）：归还给调度池，保留已下字节以便续传。 */
    suspend fun release(index: Int) = mutex.withLock {
        segments.getOrNull(index)?.claimed = false
    }

    /** 记录已下载字节（worker 每秒/每块回报一次）。 */
    suspend fun addProgress(index: Int, bytes: Long) = mutex.withLock {
        val seg = segments.getOrNull(index) ?: return@withLock
        seg.downloaded = (seg.downloaded + bytes).coerceIn(0, seg.length)
    }

    suspend fun downloadedBytes(): Long = mutex.withLock { segments.sumOf { it.downloaded } }

    suspend fun isFinished(): Boolean = mutex.withLock { segments.all { it.completed } }

    suspend fun snapshot(): List<Snapshot> = mutex.withLock { segments.map { it.toSnapshot() } }

    /** 崩溃恢复：按 [snapshot] 重建，已下载字节与完成标记原样恢复（C3）。 */
    suspend fun restore(snapshot: List<Snapshot>) = mutex.withLock {
        if (snapshot.isEmpty()) return@withLock
        segments.clear()
        snapshot.sortedBy { it.index }.forEach {
            segments += Segment(
                index = it.index,
                start = it.start,
                endInclusive = it.endInclusive,
                downloaded = it.downloaded,
                claimed = false,
                completed = it.completed,
            )
        }
    }

    private fun Segment.toSnapshot() = Snapshot(
        index = index,
        start = start,
        endInclusive = endInclusive,
        downloaded = downloaded,
        claimed = claimed,
        completed = completed,
    )

    companion object {
        const val MAX_SEGMENTS = 64
        const val TARGET_CHUNK_BYTES = 1024L * 1024L
        const val MIN_STEAL_BYTES = 192L * 1024L

        fun defaultSegmentCount(totalBytes: Long, cores: Int = 4): Int {
            val byCores = (cores * 2).coerceIn(4, 16)
            val bySize = (totalBytes / TARGET_CHUNK_BYTES).coerceAtLeast(1L).toInt()
            return byCores.coerceAtMost(bySize).coerceIn(1, MAX_SEGMENTS)
        }
    }
}
