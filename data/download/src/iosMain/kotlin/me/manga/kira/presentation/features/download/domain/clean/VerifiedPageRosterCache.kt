package me.manga.kira.presentation.features.download.domain.clean

import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.filesystem.chapterDir
import me.manga.kira.platform.media.PageByteLimitExceeded
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageInspection
import me.manga.kira.platform.media.PageMediaInspector
import okio.FileSystem
import okio.IOException
import okio.Path

/**
 * In-memory cache of verified `(pageIndex -> (path, sizeBytes))` per active chapter for the
 * current process session (P0-6).
 *
 * Populated on initial cold-start [inspectPageRoster] and incrementally as pages pass
 * `StagedDownloadPage.publish(...)`. Periodic 5-second reconcile ticks and [isPageOnDisk] checks
 * verify only regular-file stat + exact byte size for already-verified pages (O(1) stat, zero
 * ImageIO/zlib decode), falling back to [PageMediaInspector.inspect] only for uncached or
 * size-changed files. Cold recovery and pre-finalize verification still run full
 * [inspectPageRoster].
 */
internal class VerifiedPageRosterCache(
    private val appFileSystem: AppFileSystem,
    private val mediaInspector: PageMediaInspector,
    private val pageBytePolicy: PageBytePolicy,
) {
    private data class VerifiedPageFile(
        val path: Path,
        val sizeBytes: Long,
    )

    private val entries = HashMap<Long, MutableMap<Int, VerifiedPageFile>>()

    fun clear(chapterId: Long) {
        entries.remove(chapterId)
    }

    fun recordPublished(
        chapterId: Long,
        publishedPath: Path,
        pageIndex: Int,
    ) {
        val meta = appFileSystem.fileSystem().metadataOrNull(publishedPath)
        val size = meta?.size
        if (meta?.isRegularFile == true && meta.symlinkTarget == null && size != null) {
            entries.getOrPut(chapterId) { HashMap() }[pageIndex] = VerifiedPageFile(publishedPath, size)
        }
    }

    fun pagesOnDiskSet(
        mangaId: Long,
        chapterId: Long,
        manifest: DownloadManifest,
    ): Set<Int> {
        val system = appFileSystem.fileSystem()
        val directory = appFileSystem.chapterDir(mangaId, chapterId)
        val existingCache = entries[chapterId]
        return if (existingCache == null) {
            seedFromFullInspection(system, directory, chapterId, manifest)
        } else {
            verifyWarmRoster(system, directory, manifest, existingCache)
        }
    }

    fun isPageOnDisk(
        mangaId: Long,
        chapterId: Long,
        index: Int,
        manifest: DownloadManifest,
    ): Boolean {
        val system = appFileSystem.fileSystem()
        val cached = entries[chapterId]?.get(index)
        val cachedMeta = cached?.let { system.metadataOrNull(it.path) }
        val cacheHit =
            cached != null &&
                cachedMeta?.isRegularFile == true &&
                cachedMeta.symlinkTarget == null &&
                cachedMeta.size == cached.sizeBytes
        if (cacheHit) return true
        entries[chapterId]?.remove(index)
        val directory = appFileSystem.chapterDir(mangaId, chapterId)
        val verified =
            if (manifest.pages.any { it.policyRejected } || !system.exists(directory)) {
                null
            } else {
                val matches =
                    system.list(directory).filter { path ->
                        PageFileNames.pageIndexFromName(path.name) == index
                    }
                verifyIndexCandidates(system, matches, cached = null)
            }
        if (verified != null) {
            entries.getOrPut(chapterId) { HashMap() }[index] = verified
        }
        return verified != null
    }

    private fun seedFromFullInspection(
        system: FileSystem,
        directory: Path,
        chapterId: Long,
        manifest: DownloadManifest,
    ): Set<Int> {
        val roster = inspectPageRoster(system, directory, manifest, mediaInspector, pageBytePolicy)
        val seeded = HashMap<Int, VerifiedPageFile>(roster.validated.size)
        roster.validated.forEach { (idx, path) ->
            val size = system.metadataOrNull(path)?.size
            if (size != null) seeded[idx] = VerifiedPageFile(path, size)
        }
        entries[chapterId] = seeded
        return roster.indices
    }

    private fun verifyWarmRoster(
        system: FileSystem,
        directory: Path,
        manifest: DownloadManifest,
        cache: MutableMap<Int, VerifiedPageFile>,
    ): Set<Int> {
        if (manifest.pages.any { it.policyRejected } || !system.exists(directory)) {
            cache.clear()
            return emptySet()
        }
        val expected = manifest.pages.map { it.index }.toSet()
        val candidates =
            system
                .list(directory)
                .mapNotNull { path ->
                    PageFileNames.pageIndexFromName(path.name)?.takeIf { it in expected }?.let { it to path }
                }.groupBy({ it.first }, { it.second })
        val valid = mutableSetOf<Int>()
        for (index in expected) {
            val matches = candidates[index].orEmpty()
            val verified = if (matches.isEmpty()) null else verifyIndexCandidates(system, matches, cache[index])
            if (verified != null) {
                cache[index] = verified
                valid += index
            } else {
                cache.remove(index)
            }
        }
        return valid
    }

    private fun verifyIndexCandidates(
        system: FileSystem,
        matches: List<Path>,
        cached: VerifiedPageFile?,
    ): VerifiedPageFile? =
        if (matches.size == 1) {
            verifyCandidate(system, matches.single(), cached)
        } else {
            matches.mapNotNull { verifyCandidate(system, it, cached = null) }.singleOrNull()
        }

    private fun verifyCandidate(
        system: FileSystem,
        candidate: Path,
        cached: VerifiedPageFile?,
    ): VerifiedPageFile? {
        val meta = system.metadataOrNull(candidate)
        val size = meta?.size
        val regular =
            meta?.isRegularFile == true &&
                meta.symlinkTarget == null &&
                size != null &&
                isWithinPageBytePolicy(size)
        return when {
            !regular -> null
            cached != null && cached.path == candidate && cached.sizeBytes == size -> cached
            mediaInspector.inspect(candidate) is PageInspection.Valid -> VerifiedPageFile(candidate, checkNotNull(size))
            else -> null
        }
    }

    private fun isWithinPageBytePolicy(size: Long?): Boolean =
        try {
            pageBytePolicy.checkFileSize(size)
            true
        } catch (_: PageByteLimitExceeded) {
            false
        } catch (_: IOException) {
            false
        }
}
