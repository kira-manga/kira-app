package me.manga.kira.data.repository

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Tracks active reader leases and fetch epochs per `(mangaUrl, chapterUrl)` pair so an outgoing
 * Reader's fire-and-forget `clearExtractedPages()` cannot delete CBZ-extracted files belonging to
 * an overlapping or immediately-following Reader for the same chapter.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ChapterLeaseTracker {
    private data class LeaseState(
        val epoch: Long,
        val activeReaders: Int,
    )

    private val states = AtomicReference<Map<Pair<String, String>, LeaseState>>(emptyMap())

    fun acquire(
        mangaUrl: String,
        chapterUrl: String,
    ) {
        val key = mangaUrl to chapterUrl
        while (true) {
            val current = states.load()
            val existing = current[key]
            val updated =
                LeaseState(
                    epoch = (existing?.epoch ?: 0L) + 1L,
                    activeReaders = (existing?.activeReaders ?: 0) + 1,
                )
            if (states.compareAndSet(current, current + (key to updated))) return
        }
    }

    /**
     * Releases one active reader lease and returns the epoch to validate before deleting extracted
     * files, or `null` when another reader still holds an active lease for the same chapter.
     */
    fun releaseForCleanup(
        mangaUrl: String,
        chapterUrl: String,
    ): Long? {
        val key = mangaUrl to chapterUrl
        while (true) {
            val current = states.load()
            val existing = current[key]
            val remaining = ((existing?.activeReaders ?: 0) - 1).coerceAtLeast(0)
            val epoch = existing?.epoch ?: 0L
            val updated = LeaseState(epoch = epoch, activeReaders = remaining)
            if (states.compareAndSet(current, current + (key to updated))) {
                return if (remaining == 0) epoch else null
            }
        }
    }

    fun currentEpoch(
        mangaUrl: String,
        chapterUrl: String,
    ): Long = states.load()[mangaUrl to chapterUrl]?.epoch ?: 0L
}
