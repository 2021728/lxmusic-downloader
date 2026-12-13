package app.lxmusic.core.download

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentationCoordinatorTest {

    @Test
    fun dynamicResplitHandsBackTailOfLargestRemainingSegment() = runTest {
        // 4MB，初始 4 段，每段 1MB
        val total = 4L * 1024 * 1024
        val coordinator = SegmentationCoordinator(total, initialSegments = 4)

        val first = coordinator.claim()
        assertNotNull(first)
        assertEquals(0, first.start)

        // worker 完成第一段后请求窃取：最大剩余段（1MB）被对半拆开
        val stolen = coordinator.complete(first.index)
        assertNotNull(stolen, "应能窃取到剩余段的后半段")

        val seg1Start = 1024L * 1024
        val seg1Mid = seg1Start + (1024L * 1024) / 2
        assertEquals(seg1Mid, stolen.start, "后半段应从被拆段的中点开始")
        assertTrue(stolen.index > first.index)

        val snapshot = coordinator.snapshot()
        val victim = snapshot.first { it.start == seg1Start && !it.completed }
        assertEquals(seg1Mid - 1, victim.endInclusive, "原段应收缩到中点前")

        // 全部分段首尾相接且覆盖整个文件
        val ordered = snapshot.sortedBy { it.start }
        var expected = 0L
        for (seg in ordered) {
            assertEquals(expected, seg.start)
            expected = seg.endInclusive + 1
        }
        assertEquals(total, expected)
    }

    @Test
    fun restoreKeepsDownloadedBytesAndResumes() = runTest {
        val coordinator = SegmentationCoordinator(1024L * 1024 * 3, initialSegments = 3)
        val seg = coordinator.claim()!!
        coordinator.addProgress(seg.index, 100_000)
        val snapshot = coordinator.snapshot()
        assertEquals(100_000, coordinator.downloadedBytes())

        val restored = SegmentationCoordinator(1024L * 1024 * 3, initialSegments = 3)
        restored.restore(snapshot)
        assertEquals(100_000, restored.downloadedBytes(), "恢复后已下载字节不得重算（C3）")

        val next = restored.claim()
        assertNotNull(next)
        assertEquals(seg.start, next.start, "已完成/已开始的段不应被重复从头请求")
    }

    @Test
    fun singleSegmentWhenSmall() = runTest {
        val coordinator = SegmentationCoordinator(1024L, initialSegments = 8)
        assertEquals(1, coordinator.snapshot().size)
        val only = coordinator.claim()!!
        assertNull(coordinator.complete(only.index), "只剩一段时无可窃取段")
        assertTrue(coordinator.isFinished())
    }

    @Test
    fun defaultSegmentCountIsBounded() {
        assertEquals(1, SegmentationCoordinator.defaultSegmentCount(1L), "小文件不拆分")
        assertEquals(16, SegmentationCoordinator.defaultSegmentCount(1000L * 1024 * 1024, cores = 32))
    }
}

class UrlRefresherTest {

    @Test
    fun concurrentRefreshesShareSingleFetch() = runTest {
        val refresher = UrlRefresher()
        var calls = 0
        val results = coroutineScope {
            (1..5).map {
                async {
                    refresher.refresh("task-1") {
                        calls++
                        kotlinx.coroutines.delay(50)
                        "https://cdn.example.com/a.mp3?t=1"
                    }
                }
            }.map { it.await() }
        }

        assertEquals(1, calls, "5 个 worker 同时 403 只能发一次 musicUrl 请求（C4）")
        assertEquals(1, results.distinct().size)
        assertEquals(0, refresher.inflightCount())
    }

    @Test
    fun failurePropagatesToAllWaitersAndAllowsRetry() = runTest {
        val refresher = UrlRefresher()
        var calls = 0
        val failing = runCatching { refresher.refresh("t2") { calls++; error("boom") } }
        assertTrue(failing.isFailure)

        val retry = refresher.refresh("t2") { calls++; "ok" }
        assertEquals("ok", retry)
        assertEquals(2, calls)
    }
}
