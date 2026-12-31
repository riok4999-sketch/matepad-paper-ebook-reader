package com.paperreader.kindle

import com.paperreader.kindle.data.ProgressSnapshot
import com.paperreader.kindle.data.ReadingProgressWriteQueue
import com.paperreader.kindle.ui.ReaderActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

class ReaderSpeedOptimizationsTest {

    private class ManualExecutor : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var shutdownFlag = false

        override fun shutdown() {
            shutdownFlag = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownFlag = true
            val rem = tasks.toMutableList()
            tasks.clear()
            return rem
        }

        override fun isShutdown(): Boolean = shutdownFlag
        override fun isTerminated(): Boolean = shutdownFlag && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) {
                tasks.removeFirst().run()
            }
        }
    }

    @Test
    fun singleTapGuardRejectsUnsafeOrInteractiveTouches() {
        assertTrue(
            ReaderActivity.shouldTriggerSingleTap(
                isTouchscreenDisabled = false,
                sawMultiTouch = false,
                wasCancelled = false,
                startedOnInteractive = false,
                isAnchorHit = false,
                heldDurationMs = 95L,
                longPressTimeoutMs = 500
            )
        )
        assertFalse(ReaderActivity.shouldTriggerSingleTap(true, false, false, false, false, 50L, 500))
        assertFalse(ReaderActivity.shouldTriggerSingleTap(false, true, false, false, false, 50L, 500))
        assertFalse(ReaderActivity.shouldTriggerSingleTap(false, false, true, false, false, 50L, 500))
        assertFalse(ReaderActivity.shouldTriggerSingleTap(false, false, false, true, false, 50L, 500))
        assertFalse(ReaderActivity.shouldTriggerSingleTap(false, false, false, false, true, 50L, 500))
        assertFalse(ReaderActivity.shouldTriggerSingleTap(false, false, false, false, false, 500L, 500))
    }

    @Test
    fun progressQueueCoalescesPerBookAndNeverLetsStaleWriteWin() {
        val executor = ManualExecutor()
        val written = mutableListOf<ProgressSnapshot>()
        val queue = ReadingProgressWriteQueue(
            executor = executor,
            writer = { written.add(it) }
        )

        val p1 = ProgressSnapshot(bookId = 1L, chapterIndex = 0, pageIndex = 1, totalPages = 100, progress = 2f, markFinished = false)
        val p2 = ProgressSnapshot(bookId = 1L, chapterIndex = 0, pageIndex = 2, totalPages = 100, progress = 3f, markFinished = false)
        val p3 = ProgressSnapshot(bookId = 1L, chapterIndex = 1, pageIndex = 0, totalPages = 100, progress = 10f, markFinished = false)
        val otherBook = ProgressSnapshot(bookId = 2L, chapterIndex = 3, pageIndex = 4, totalPages = 50, progress = 60f, markFinished = false)

        queue.enqueue(p1)
        queue.enqueue(p2)
        queue.enqueue(otherBook)
        queue.enqueue(p3)

        executor.runAll()

        assertEquals(listOf(otherBook, p3), written)
    }

    @Test
    fun progressQueueReportsWriteErrorsInsteadOfSwallowingThem() {
        val executor = ManualExecutor()
        val errors = mutableListOf<Pair<ProgressSnapshot, Exception>>()
        val queue = ReadingProgressWriteQueue(
            executor = executor,
            writer = { throw IllegalStateException("disk full") },
            onError = { snap, ex -> errors.add(snap to ex) }
        )

        val snap = ProgressSnapshot(bookId = 9L, chapterIndex = 2, pageIndex = 5, totalPages = 40, progress = 50f, markFinished = false)
        queue.enqueue(snap)
        executor.runAll()

        assertEquals(1, errors.size)
        assertEquals(snap, errors[0].first)
        assertEquals("disk full", errors[0].second.message)
    }

    @Test
    fun progressQueueFlushCommitsPendingWrites() {
        val written = mutableListOf<ProgressSnapshot>()
        val queue = ReadingProgressWriteQueue(writer = { written.add(it) })
        val snap = ProgressSnapshot(bookId = 4L, chapterIndex = 0, pageIndex = 7, totalPages = 20, progress = 40f, markFinished = false)
        queue.enqueue(snap)
        queue.shutdown(1500L)
        assertEquals(listOf(snap), written)
    }

    @Test
    fun bookmarkSnapshotGuardRejectsStaleBookAndStaleSequence() {
        assertTrue(ReaderActivity.shouldApplyBookmarkSnapshot(10L, 10L, 5L, 5L))
        assertFalse(ReaderActivity.shouldApplyBookmarkSnapshot(10L, 11L, 5L, 5L))
        assertFalse(ReaderActivity.shouldApplyBookmarkSnapshot(10L, null, 5L, 5L))
        assertFalse(ReaderActivity.shouldApplyBookmarkSnapshot(10L, 10L, 4L, 5L))
    }

    @Test
    fun adjacentChapterPreloadPrioritizesNextThenPrevious() {
        assertEquals(listOf(1), ReaderActivity.adjacentChaptersToPreload(0, 5))
        assertEquals(listOf(3, 1), ReaderActivity.adjacentChaptersToPreload(2, 5))
        assertEquals(listOf(3), ReaderActivity.adjacentChaptersToPreload(4, 5))
        assertEquals(emptyList<Int>(), ReaderActivity.adjacentChaptersToPreload(0, 1))
        assertEquals(emptyList<Int>(), ReaderActivity.adjacentChaptersToPreload(0, 0))
    }
}
