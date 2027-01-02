package me.manga.kira.presentation.features.download.domain.clean

import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight atomic holder tracking the chapter currently being produced by an in-process
 * Android `DownloadWorkerV2`. Startup `reconcileInterruptedDownloads()` passes [current] as
 * `excludeChapterId` so a live auto-rescheduled worker is never reset back to `QUEUED`.
 */
internal object ActiveAndroidDownload {
    private const val NONE = -1L
    private val activeChapterId = AtomicLong(NONE)

    fun current(): Long = activeChapterId.get()

    fun set(chapterId: Long) {
        activeChapterId.set(chapterId)
    }

    fun clear(chapterId: Long) {
        activeChapterId.compareAndSet(chapterId, NONE)
    }
}
