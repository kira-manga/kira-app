package me.manga.kira.data.storage

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.util.runCatchingCancellable
import me.manga.kira.data.local.dao.BackupDao
import me.manga.kira.data.local.dao.ChapterArtifactDao
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.platform.filesystem.AppFileSystem
import okio.FileSystem
import okio.Path

/** Summary of one bounded orphan-storage sweep pass. */
data class OrphanStorageGcReport(
    val deletedEntries: Int,
    val visitedEntries: Int,
    val hitBudget: Boolean,
)

/**
 * Lazy bounded startup garbage collector for orphaned offline/cache artifacts:
 * 1. Stale `*.tmp` / `*.part` staging files and unreferenced files under `filesDir/downloads/`
 * 2. Stale extracted page directories under `cacheDir/cbz_extract/` (skipped when readers hold leases)
 * 3. Legacy Android `cacheDir/okhttp_cache/` directory retired in Phase 2
 *
 * Strictly bounded by [maxEntriesPerPass] with lazy recursive traversal, bulk DAO queries,
 * `HashSet` ancestor lookup, and [DownloadOperationExclusion] coordination so live downloads and
 * open CBZ readers can never be raced.
 */
@Suppress("LongParameterList")
class OrphanStorageGc(
    private val appFileSystem: AppFileSystem,
    private val chapterDao: ChapterDao,
    private val downloadDao: ChapterDownloadDao,
    private val artifactDao: ChapterArtifactDao,
    @Suppress("UnusedPrivateProperty")
    private val backupDao: BackupDao,
    private val dispatchers: DispatcherProvider,
    private val maxEntriesPerPass: Int = DEFAULT_MAX_ENTRIES_PER_PASS,
    private val operations: DownloadOperationExclusion? = null,
    private val hasActiveCbzLeases: () -> Boolean = { false },
) {
    suspend fun sweep(): OrphanStorageGcReport =
        withContext(dispatchers.io) {
            if (operations != null) {
                operations.withOperation { runSweep() }
            } else {
                runSweep()
            }
        }

    private suspend fun runSweep(): OrphanStorageGcReport {
        val fs = appFileSystem.fileSystem()
        val budget = SweepBudget(maxEntriesPerPass)
        val protection = collectProtectedPaths()
        sweepDownloadsDir(fs, appFileSystem.filesDir / DOWNLOADS_DIR, protection, budget)
        if (!hasActiveCbzLeases()) {
            sweepStaleDir(fs, appFileSystem.cacheDir / CBZ_EXTRACT_DIR, budget)
        }
        sweepStaleDir(fs, appFileSystem.cacheDir / LEGACY_OKHTTP_CACHE_DIR, budget)
        return OrphanStorageGcReport(
            deletedEntries = budget.deleted,
            visitedEntries = budget.visited,
            hitBudget = budget.exhausted,
        )
    }

    private suspend fun collectProtectedPaths(): ProtectedPathIndex {
        val exact = hashSetOf<String>()
        val ancestors = hashSetOf<String>()
        val filesRoot = appFileSystem.filesDir.toString().trimEnd('/')
        chapterDao.getAllDownloadedChapters().forEach { chapter ->
            chapter.localImagePaths.forEach { raw ->
                addProtectedVariants(exact, ancestors, filesRoot, raw)
            }
        }
        artifactDao.getAll().forEach { artifact ->
            artifact.pendingRelativePath?.let { addProtectedVariants(exact, ancestors, filesRoot, it) }
            artifact.committedRelativePath?.let { addProtectedVariants(exact, ancestors, filesRoot, it) }
            artifact.retiredRelativePath?.let { addProtectedVariants(exact, ancestors, filesRoot, it) }
        }
        downloadDao.getAllActiveDownloadPairs().forEach { pair ->
            addWithAncestors(exact, ancestors, "$filesRoot/manga/${pair.mangaId}/chapter_${pair.chapterId}")
            addWithAncestors(exact, ancestors, "$filesRoot/$DOWNLOADS_DIR/${pair.mangaId}/chapter_${pair.chapterId}")
        }
        return ProtectedPathIndex(exact, ancestors)
    }

    private fun addProtectedVariants(
        exact: MutableSet<String>,
        ancestors: MutableSet<String>,
        filesRoot: String,
        rawPath: String,
    ) {
        val normalized = rawPath.replace('\\', '/').trim().trimEnd('/')
        if (normalized.isEmpty()) return
        addWithAncestors(exact, ancestors, normalized)
        if (!normalized.startsWith("/")) {
            addWithAncestors(exact, ancestors, "$filesRoot/$normalized")
        }
    }

    private fun addWithAncestors(
        exact: MutableSet<String>,
        ancestors: MutableSet<String>,
        path: String,
    ) {
        exact += path
        var idx = path.lastIndexOf('/')
        while (idx > 0) {
            val prefix = path.substring(0, idx)
            if (!ancestors.add(prefix)) break
            idx = prefix.lastIndexOf('/')
        }
    }

    private suspend fun sweepDownloadsDir(
        fs: FileSystem,
        downloadsDir: Path,
        protection: ProtectedPathIndex,
        budget: SweepBudget,
    ) {
        if (budget.exhausted || !fs.exists(downloadsDir)) return
        val entries = runCatchingCancellable { fs.listRecursively(downloadsDir) }.getOrNull() ?: return
        val dirs = mutableListOf<Path>()
        val iterator = entries.iterator()
        while (!budget.exhausted && runCatchingCancellable { iterator.hasNext() }.getOrDefault(false)) {
            val path = runCatchingCancellable { iterator.next() }.getOrNull() ?: break
            currentCoroutineContext().ensureActive()
            budget.tryConsume()
            processDownloadEntry(fs, path, protection, dirs, budget)
        }
        pruneEmptyDirs(fs, dirs)
    }

    private suspend fun processDownloadEntry(
        fs: FileSystem,
        path: Path,
        protection: ProtectedPathIndex,
        dirs: MutableList<Path>,
        budget: SweepBudget,
    ) {
        val meta = fs.metadataOrNull(path) ?: return
        val pathStr = path.toString().replace('\\', '/').trimEnd('/')
        if (protection.isProtected(pathStr)) return
        if (meta.isDirectory) {
            dirs += path
        } else if (meta.isRegularFile) {
            if (runCatchingCancellable { fs.delete(path, mustExist = false) }.isSuccess) {
                budget.deleted++
            }
        }
    }

    private suspend fun sweepStaleDir(
        fs: FileSystem,
        rootDir: Path,
        budget: SweepBudget,
    ) {
        if (budget.exhausted || !fs.exists(rootDir)) return
        val entries = runCatchingCancellable { fs.listRecursively(rootDir) }.getOrNull() ?: return
        val dirs = mutableListOf<Path>()
        val iterator = entries.iterator()
        while (!budget.exhausted && runCatchingCancellable { iterator.hasNext() }.getOrDefault(false)) {
            val path = runCatchingCancellable { iterator.next() }.getOrNull() ?: break
            currentCoroutineContext().ensureActive()
            budget.tryConsume()
            val meta = fs.metadataOrNull(path)
            if (meta?.isDirectory == true) {
                dirs += path
            } else if (meta?.isRegularFile == true &&
                runCatchingCancellable { fs.delete(path, mustExist = false) }.isSuccess
            ) {
                budget.deleted++
            }
        }
        pruneEmptyDirs(fs, dirs + rootDir)
    }

    private fun pruneEmptyDirs(
        fs: FileSystem,
        dirs: List<Path>,
    ) {
        dirs
            .sortedByDescending { it.segments.size }
            .forEach { dir ->
                val children = runCatching { fs.list(dir) }.getOrNull()
                if (children != null && children.isEmpty()) {
                    runCatching { fs.delete(dir, mustExist = false) }
                }
            }
    }

    private class ProtectedPathIndex(
        private val exact: Set<String>,
        private val ancestors: Set<String>,
    ) {
        fun isProtected(candidate: String): Boolean {
            var matched = candidate in exact || candidate in ancestors
            var idx = candidate.lastIndexOf('/')
            while (!matched && idx > 0) {
                matched = candidate.substring(0, idx) in exact
                idx = candidate.lastIndexOf('/', idx - 1)
            }
            return matched
        }
    }

    private class SweepBudget(
        private val limit: Int,
    ) {
        var visited: Int = 0
            private set
        var deleted: Int = 0
        val exhausted: Boolean get() = visited >= limit

        fun tryConsume(): Boolean {
            if (visited >= limit) return false
            visited++
            return true
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES_PER_PASS = 256
        const val DOWNLOADS_DIR = "downloads"
        const val CBZ_EXTRACT_DIR = "cbz_extract"
        const val LEGACY_OKHTTP_CACHE_DIR = "okhttp_cache"
    }
}
