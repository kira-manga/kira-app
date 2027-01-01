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
 * 2. Stale extracted page directories under `cacheDir/cbz_extract/`
 * 3. Legacy Android `cacheDir/okhttp_cache/` directory retired in Phase 2
 *
 * Strictly bounded by [maxEntriesPerPass] so startup latency stays negligible even with large
 * download libraries, and skips every file referenced by active downloads, committed artifacts, or
 * saved downloaded chapters.
 */
@Suppress("LongParameterList")
class OrphanStorageGc(
    private val appFileSystem: AppFileSystem,
    private val chapterDao: ChapterDao,
    private val downloadDao: ChapterDownloadDao,
    private val artifactDao: ChapterArtifactDao,
    private val backupDao: BackupDao,
    private val dispatchers: DispatcherProvider,
    private val maxEntriesPerPass: Int = DEFAULT_MAX_ENTRIES_PER_PASS,
) {
    suspend fun sweep(): OrphanStorageGcReport =
        withContext(dispatchers.io) {
            val fs = appFileSystem.fileSystem()
            val budget = SweepBudget(maxEntriesPerPass)
            val protectedPaths = collectProtectedPaths()
            sweepDownloadsDir(fs, appFileSystem.filesDir / DOWNLOADS_DIR, protectedPaths, budget)
            sweepStaleDir(fs, appFileSystem.cacheDir / CBZ_EXTRACT_DIR, budget)
            sweepStaleDir(fs, appFileSystem.cacheDir / LEGACY_OKHTTP_CACHE_DIR, budget)
            OrphanStorageGcReport(
                deletedEntries = budget.deleted,
                visitedEntries = budget.visited,
                hitBudget = budget.exhausted,
            )
        }

    private suspend fun collectProtectedPaths(): Set<String> {
        val protected = mutableSetOf<String>()
        val filesRoot = appFileSystem.filesDir.toString().trimEnd('/')
        chapterDao.getAllDownloadedChapters().forEach { chapter ->
            chapter.localImagePaths.forEach { raw ->
                addProtectedVariants(protected, filesRoot, raw)
            }
        }
        artifactDao.getUnsettled().forEach { artifact ->
            artifact.pendingRelativePath?.let { addProtectedVariants(protected, filesRoot, it) }
            artifact.committedRelativePath?.let { addProtectedVariants(protected, filesRoot, it) }
            artifact.retiredRelativePath?.let { addProtectedVariants(protected, filesRoot, it) }
        }
        backupDao.getAllSavedManga().forEach { manga ->
            artifactDao.getForManga(manga.id).forEach { artifact ->
                artifact.committedRelativePath?.let { addProtectedVariants(protected, filesRoot, it) }
                artifact.pendingRelativePath?.let { addProtectedVariants(protected, filesRoot, it) }
            }
            downloadDao.getActiveDownloadChapterIdsForManga(manga.id).forEach { chapterId ->
                protected += "$filesRoot/manga/${manga.id}/chapter_$chapterId"
                protected += "$filesRoot/$DOWNLOADS_DIR/${manga.id}/chapter_$chapterId"
            }
        }
        return protected
    }

    private fun addProtectedVariants(
        target: MutableSet<String>,
        filesRoot: String,
        rawPath: String,
    ) {
        val normalized = rawPath.replace('\\', '/').trim()
        if (normalized.isEmpty()) return
        target += normalized
        if (!normalized.startsWith("/")) {
            target += "$filesRoot/$normalized"
        }
    }

    private suspend fun sweepDownloadsDir(
        fs: FileSystem,
        downloadsDir: Path,
        protectedPaths: Set<String>,
        budget: SweepBudget,
    ) {
        if (budget.exhausted || !fs.exists(downloadsDir)) return
        val entries = runCatchingCancellable { fs.listRecursively(downloadsDir).toList() }.getOrElse { emptyList() }
        val dirs = mutableListOf<Path>()
        for (path in entries) {
            currentCoroutineContext().ensureActive()
            if (!budget.tryConsume()) break
            processDownloadEntry(fs, path, protectedPaths, dirs, budget)
        }
        pruneEmptyDirs(fs, dirs)
    }

    private suspend fun processDownloadEntry(
        fs: FileSystem,
        path: Path,
        protectedPaths: Set<String>,
        dirs: MutableList<Path>,
        budget: SweepBudget,
    ) {
        val meta = fs.metadataOrNull(path) ?: return
        val pathStr = path.toString().replace('\\', '/')
        if (isProtected(pathStr, protectedPaths)) return
        if (meta.isDirectory) {
            dirs += path
        } else if (meta.isRegularFile) {
            val isStaging =
                path.name.endsWith(".tmp", ignoreCase = true) ||
                    path.name.endsWith(".part", ignoreCase = true)
            val shouldDelete = isStaging || pathStr !in protectedPaths
            if (shouldDelete && runCatchingCancellable { fs.delete(path, mustExist = false) }.isSuccess) {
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
        val entries = runCatchingCancellable { fs.listRecursively(rootDir).toList() }.getOrElse { emptyList() }
        val dirs = mutableListOf<Path>()
        for (path in entries) {
            currentCoroutineContext().ensureActive()
            if (!budget.tryConsume()) break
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

    private fun isProtected(
        candidate: String,
        protectedPaths: Set<String>,
    ): Boolean =
        candidate in protectedPaths ||
            protectedPaths.any { p -> candidate.startsWith("$p/") || p.startsWith("$candidate/") }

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
