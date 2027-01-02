package me.manga.kira.presentation.features.download.domain.clean

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.manga.kira.platform.download.BgDownloadLog
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.filesystem.chapterDir
import okio.IOException
import okio.buffer
import okio.use
import kotlin.random.Random

/**
 * Per-chapter download manifest, persisted as `chapter_<chapterId>/manifest.json` next to the
 * downloaded page files (background-downloads M3).
 *
 * It records the resolved page list (so a resume after suspension/force-quit never re-scrapes the
 * source), the expected page count (so completion can be decided without re-resolving), and per-page
 * failure counts (so retry is bounded). Written when a chapter is prepared; deleted on successful
 * finalize / chapter delete. Lives in `commonMain` (no platform types) so the reconciler that reads
 * it stays fully unit-testable.
 */
@Serializable
data class DownloadManifest(
    val mangaId: Long,
    val chapterId: Long,
    val api: String,
    val pages: List<ManifestPage>,
    /** Null identifies a pre-custody manifest; never adopt it as a current native attempt. */
    val attemptToken: String? = null,
)

@Serializable
data class ManifestPage(
    val index: Int,
    val url: String,
    val headers: Map<String, String>,
    /** Number of failed transfer attempts so far (drives bounded retry; see [BackgroundReconciler]). */
    val attempts: Int = 0,
    /** Durable refusal: relaunch reconciliation must not restart a policy-rejected transfer. */
    val policyRejected: Boolean = false,
)

/**
 * Reads/writes [DownloadManifest] files under each chapter directory. Only a genuinely missing file
 * reads as null. Unreadable/invalid state must not silently erase the durable transfer retry budget.
 */
class DownloadManifestStore(
    private val appFileSystem: AppFileSystem,
) {
    private val system get() = appFileSystem.fileSystem()

    private fun path(
        mangaId: Long,
        chapterId: Long,
    ) = appFileSystem.chapterDir(mangaId, chapterId) / MANIFEST_NAME

    /** True when a manifest file exists for the chapter — a cheap fs probe, no read/parse. Used by
     *  the resolve-ahead window check, which runs per pump and must not pay JSON parsing. */
    fun exists(
        mangaId: Long,
        chapterId: Long,
    ): Boolean = system.exists(path(mangaId, chapterId))

    fun read(
        mangaId: Long,
        chapterId: Long,
    ): DownloadManifest? {
        val p = path(mangaId, chapterId)
        val metadata = system.metadataOrNull(p)
        if (metadata == null) {
            BgDownloadLog.log("manifest.store.read.miss", "chapterId" to chapterId, "path" to p.toString())
            return null
        }
        val manifest =
            runCatching {
                require(metadata.isRegularFile && metadata.symlinkTarget == null)
                val text = system.source(p).buffer().use { it.readUtf8() }
                json.decodeFromString(DownloadManifest.serializer(), text).also {
                    require(it.mangaId == mangaId && it.chapterId == chapterId && it.hasValidPageRoster())
                }
            }.getOrElse {
                if (it is CancellationException) throw it
                BgDownloadLog.warn("manifest.store.read.unreadable", "chapterId" to chapterId, "path" to p.toString())
                throw IOException("Download manifest is unreadable", it)
            }
        BgDownloadLog.log("manifest.store.read.hit", "chapterId" to chapterId, "pages" to manifest.pages.size, "path" to p.toString())
        return manifest
    }

    /** Caller holds the existing chapter file pin shared by EVERY writer; never an age-based sweep. */
    fun cleanOrphanedStaging(
        mangaId: Long,
        chapterId: Long,
    ) {
        var directory = appFileSystem.filesDir
        if (system.metadataOrNull(directory) == null) return
        check(system.metadata(directory).isDirectory)
        var canonical = system.canonicalize(directory)
        for (part in listOf("manga", mangaId.toString(), "chapter_$chapterId")) {
            directory /= part
            canonical /= part
            val metadata = system.metadataOrNull(directory) ?: return
            check(metadata.isDirectory && metadata.symlinkTarget == null && system.canonicalize(directory) == canonical)
        }
        check(directory == appFileSystem.chapterDir(mangaId, chapterId))
        for (stage in system.list(directory)) {
            if (stage.parent != directory || !isOrphanedStagingName(stage.name)) continue
            val metadata = system.metadataOrNull(stage) ?: continue
            if (metadata.isRegularFile && metadata.symlinkTarget == null) system.delete(stage, mustExist = false)
        }
    }

    /** Atomic write; callers must handle failure, never treat a merely attempted refusal as durable. */
    fun write(manifest: DownloadManifest) {
        require(manifest.hasValidPageRoster()) { "Invalid chapter page roster" }
        val dir = appFileSystem.chapterDir(manifest.mangaId, manifest.chapterId)
        runCatching {
            system.createDirectories(dir)
            val text = json.encodeToString(DownloadManifest.serializer(), manifest)
            val temporary = dir / ".manifest-${Random.nextLong().toULong().toString(TEMPORARY_NAME_RADIX)}.tmp"
            var owned = false
            // Cleanup precedes propagation even when writing was cancelled.
            val writeResult =
                runCatching {
                    val sink = system.sink(temporary, mustCreate = true)
                    owned = true
                    sink.buffer().use { it.writeUtf8(text) }
                    system.atomicMove(temporary, dir / MANIFEST_NAME)
                    owned = false
                }
            val cleanupFailure =
                if (owned) {
                    runCatching { system.delete(temporary, mustExist = false) }.exceptionOrNull()
                } else {
                    null
                }
            cleanupFailure?.let { cleanup ->
                writeResult.exceptionOrNull()?.addSuppressed(cleanup) ?: throw cleanup
            }
            writeResult.getOrThrow()
            BgDownloadLog.log(
                "manifest.store.write",
                "chapterId" to manifest.chapterId,
                "pages" to manifest.pages.size,
                "path" to (dir / MANIFEST_NAME).toString(),
            )
        }.onFailure {
            if (it is CancellationException) throw it
            BgDownloadLog.error(it, "manifest.store.write.failed", "chapterId" to manifest.chapterId)
        }.getOrThrow()
    }

    fun delete(
        mangaId: Long,
        chapterId: Long,
    ) {
        val p = path(mangaId, chapterId)
        runCatching {
            if (system.exists(p)) {
                system.delete(p)
                BgDownloadLog.log("manifest.store.delete", "chapterId" to chapterId, "path" to p.toString())
            }
        }
    }

    /** Returns only a committed count. Missing/unreadable/mismatched custody cannot grant a new budget. */
    fun incrementAttempt(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        policyRejected: Boolean = false,
        attemptToken: String? = null,
    ): Int {
        val manifest = read(mangaId, chapterId) ?: throw IOException("Download retry manifest is missing")
        if (manifest.attemptToken != attemptToken) throw IOException("Download retry manifest custody changed")
        var newCount = 0
        val updated =
            manifest.copy(
                pages =
                    manifest.pages.map { page ->
                        if (page.index == pageIndex) {
                            newCount = if (page.attempts == Int.MAX_VALUE) Int.MAX_VALUE else page.attempts + 1
                            page.copy(attempts = newCount, policyRejected = page.policyRejected || policyRejected)
                        } else {
                            page
                        }
                    },
            )
        write(updated)
        BgDownloadLog.log("manifest.store.attemptIncremented", "chapterId" to chapterId, "pageIndex" to pageIndex, "attempt" to newCount)
        return newCount
    }

    private fun isOrphanedStagingName(name: String): Boolean =
        STAGING_NAME.matches(name) || CBZ_TMP_NAME.matches(name) || name == RESUME_MANIFEST_NAME

    private companion object {
        const val MANIFEST_NAME = "manifest.json"
        const val RESUME_MANIFEST_NAME = ".resume-manifest.json"
        const val TEMPORARY_NAME_RADIX = 16
        val STAGING_NAME = Regex("\\.manifest-[0-9a-f]{1,16}\\.tmp")
        val CBZ_TMP_NAME = Regex("\\.chapter_\\d+-[0-9a-zA-Z-]+\\.cbz\\.tmp")
        val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}
