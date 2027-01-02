package me.manga.kira.domain.model.library

import kotlin.time.Instant

/**
 * Synchronous snapshot of persisted Library display preferences used to seed initial ViewModel
 * state without a first-frame flash before reactive preference flows emit.
 */
data class LibraryPrefsSnapshot(
    val sort: LibrarySort = LibrarySort.ALPHABETIC,
    val randomSeed: Long = DEFAULT_RANDOM_SEED,
    val sortDirection: SortDirection = SortDirection.ASCENDING,
    val filter: LibraryFilter = LibraryFilter.ALL,
    val gridDensity: GridDensity = GridDensity.COMFORTABLE,
    val itemsPerRow: Int = 0,
    val category: LibraryCategory = LibraryCategory.NAN,
    val lastUpdated: Instant? = null,
    val display: LibraryDisplay = LibraryDisplay(),
) {
    companion object {
        const val DEFAULT_RANDOM_SEED: Long = 64464L
    }
}
