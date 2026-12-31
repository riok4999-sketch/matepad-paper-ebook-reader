package com.paperreader.kindle.data

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ProgressSnapshot(
    val bookId: Long,
    val chapterIndex: Int,
    val pageIndex: Int,
    val totalPages: Int,
    val progress: Float,
    val markFinished: Boolean
)

/**
 * Serializes reading-progress persistence onto a background single-thread executor while
 * coalescing rapid page turns per book so an older write can never overwrite a newer position.
 */
class ReadingProgressWriteQueue(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val writer: (ProgressSnapshot) -> Unit,
    private val onError: (ProgressSnapshot, Exception) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private val latestSeqByBook = HashMap<Long, Long>()
    private var seqCounter = 0L

    fun enqueue(snapshot: ProgressSnapshot) {
        val seq = synchronized(lock) {
            val next = ++seqCounter
            latestSeqByBook[snapshot.bookId] = next
            next
        }
        if (executor.isShutdown) return
        try {
            executor.execute {
                val isLatest = synchronized(lock) { latestSeqByBook[snapshot.bookId] == seq }
                if (!isLatest) return@execute
                try {
                    writer(snapshot)
                } catch (e: Exception) {
                    onError(snapshot, e)
                }
            }
        } catch (e: Exception) {
            onError(snapshot, e)
        }
    }

    fun flush(timeoutMs: Long = 1500L) {
        if (executor.isShutdown) return
        runCatching {
            executor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun shutdown(flushTimeoutMs: Long = 1500L) {
        flush(flushTimeoutMs)
        executor.shutdown()
    }
}
