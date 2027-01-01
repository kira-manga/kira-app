package me.manga.kira.core.cache

/**
 * Explicitly clears the image loader's disk and memory caches plus ephemeral CBZ extraction
 * directories without filesystem heuristics.
 */
fun interface ImageCacheClearer {
    suspend fun clear()
}
