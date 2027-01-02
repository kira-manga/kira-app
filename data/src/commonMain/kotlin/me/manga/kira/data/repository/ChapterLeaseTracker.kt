package me.manga.kira.data.repository

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Composite canonical lease key scoping reader extraction lifecycles per source and chapter. */
internal data class ChapterLeaseKey(
    val api: String,
    val mangaCanonicalKey: String,
    val chapterCanonicalKey: String,
)

/**
 * Tracks active reader leases and monotonic fetch epochs per [ChapterLeaseKey] so an outgoing
 * Reader's fire-and-forget `clearExtractedPages()` cannot delete CBZ-extracted files belonging to
 * an overlapping or immediately-following Reader for the same chapter.
 *
 * Zero-reader entries are evicted immediately using a global monotonic epoch counter so the map
 * never grows unbounded across a long reading session.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ChapterLeaseTracker {
    private data class LeaseState(
        val epoch: Long,
        val activeReaders: Int,
    )

    private val epochGenerator = AtomicLong(0L)
    private val states = AtomicReference<Map<ChapterLeaseKey, LeaseState>>(emptyMap())

    fun acquire(key: ChapterLeaseKey): Long {
        val nextEpoch = epochGenerator.addAndFetch(1L)
        while (true) {
            val current = states.load()
            val existing = current[key]
            val updated =
                LeaseState(
                    epoch = nextEpoch,
                    activeReaders = (existing?.activeReaders ?: 0) + 1,
                )
            if (states.compareAndSet(current, current + (key to updated))) return nextEpoch
        }
    }

    /**
     * Releases one active reader lease and returns the epoch to validate before deleting extracted
     * files, or `null` when another reader still holds an active lease for the same chapter.
     * Evicts the map entry immediately once [LeaseState.activeReaders] reaches zero.
     */
    fun releaseForCleanup(key: ChapterLeaseKey): Long? {
        while (true) {
            val current = states.load()
            val existing = current[key] ?: return 0L
            val remaining = (existing.activeReaders - 1).coerceAtLeast(0)
            val nextMap =
                if (remaining == 0) {
                    current - key
                } else {
                    current + (key to existing.copy(activeReaders = remaining))
                }
            if (states.compareAndSet(current, nextMap)) {
                return if (remaining == 0) existing.epoch else null
            }
        }
    }

    /** Returns true when [expectedEpoch] still matches (either evicted/idle or unchanged epoch). */
    fun canCleanup(
        key: ChapterLeaseKey,
        expectedEpoch: Long,
    ): Boolean {
        val current = states.load()[key] ?: return true
        return current.activeReaders == 0 && current.epoch == expectedEpoch
    }

    fun hasActiveLeases(): Boolean = states.load().isNotEmpty()

    internal fun entryCountForTest(): Int = states.load().size
}
