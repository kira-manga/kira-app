package me.manga.kira.data.download.artifacts

import me.manga.kira.data.local.dao.ArtifactRepairParent
import me.manga.kira.data.local.dao.ArtifactRepairSnapshot
import me.manga.kira.data.local.entity.ChapterArtifactEntity
import me.manga.kira.data.local.entity.ChapterArtifactOperation
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.filesystem.chapterDir
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.download.domain.clean.DownloadManifest
import me.manga.kira.presentation.features.download.domain.clean.DownloadManifestStore
import me.manga.kira.presentation.features.download.domain.clean.ManifestPage
import okio.FileSystem
import okio.Path
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for P1-1 mid-chapter jetsam/crash recovery admission in [missingMediaAdmission] and P1-6
 * orphaned `.cbz.tmp` / `.resume-manifest.json` cleanup in [DownloadManifestStore.cleanOrphanedStaging]
 * and [deleteUncommittedChapterFiles].
 */
class RestoredRunningCrashRecoveryTest {
    private val appFs = TempDirAppFileSystem()
    private val manifestStore = DownloadManifestStore(appFs)

    @AfterTest
    fun tearDown() = appFs.cleanUp()

    @Test
    fun runningChapterWithIntactAttemptManifestAndNoCommittedMediaReturnsReady() {
        val row = runningRow()
        val snapshot = uncommittedSnapshot(row, token = "attempt-token-1")
        val manifest = manifest(attemptToken = "attempt-token-1")
        val decision =
            missingMediaAdmission(
                media = RestoredDownloadMedia.Missing(pages = setOf(1, 2), manifestMissing = false),
                row = row,
                snapshot = snapshot,
                manifest = manifest,
                native = RestoredNativePages(inFlight = emptySet(), recovered = emptySet()),
            )
        assertEquals(RestoredDownloadAdmission.READY, decision)
    }

    @Test
    fun runningChapterWithMissingManifestAndNoCommittedMediaReturnsReady() {
        val row = runningRow()
        val snapshot = uncommittedSnapshot(row, token = "attempt-token-1")
        val decision =
            missingMediaAdmission(
                media = RestoredDownloadMedia.Missing(pages = emptySet(), manifestMissing = true),
                row = row,
                snapshot = snapshot,
                manifest = null,
                native = RestoredNativePages(inFlight = emptySet(), recovered = emptySet()),
            )
        assertEquals(RestoredDownloadAdmission.READY, decision)
    }

    @Test
    fun runningChapterWithMissingCommittedMediaReturnsFailed() {
        val row = runningRow()
        val committedCases =
            listOf(
                uncommittedSnapshot(row, token = "attempt-token-1").let { base ->
                    base.copy(chapter = base.chapter.copy(isDownloaded = true))
                },
                uncommittedSnapshot(row, token = "attempt-token-1").let { base ->
                    val pagePath = "/files/manga/7/chapter_42/image_0.png"
                    base.copy(chapter = base.chapter.copy(localImagePaths = listOf(pagePath)))
                },
                uncommittedSnapshot(row, token = "attempt-token-1").let { base ->
                    base.copy(artifact = base.artifact?.copy(committedToken = "prior-gen"))
                },
                uncommittedSnapshot(row, token = "attempt-token-1").let { base ->
                    base.copy(artifact = base.artifact?.copy(committedRelativePath = "restored/1111/chapter.cbz"))
                },
            )
        for (snapshot in committedCases) {
            assertEquals(
                RestoredDownloadAdmission.FAILED,
                missingMediaAdmission(
                    media = RestoredDownloadMedia.Missing(pages = setOf(1), manifestMissing = false),
                    row = row,
                    snapshot = snapshot,
                    manifest = manifest(attemptToken = "attempt-token-1"),
                    native = RestoredNativePages(inFlight = emptySet(), recovered = emptySet()),
                ),
            )
        }
    }

    @Test
    fun runningChapterWithMismatchedManifestTokenReturnsFailed() {
        val row = runningRow()
        val snapshot = uncommittedSnapshot(row, token = "attempt-token-1")
        val decision =
            missingMediaAdmission(
                media = RestoredDownloadMedia.Missing(pages = setOf(1), manifestMissing = false),
                row = row,
                snapshot = snapshot,
                manifest = manifest(attemptToken = "different-token"),
                native = RestoredNativePages(inFlight = emptySet(), recovered = emptySet()),
            )
        assertEquals(RestoredDownloadAdmission.FAILED, decision)
    }

    @Test
    fun orphanStagingCleanupDeletesCbzTmpAndResumeManifestWhilePreservingValidArchiveAndSymlinks() {
        val fs = appFs.fileSystem()
        val dir = appFs.chapterDir(7L, 42L)
        fs.createDirectories(dir)

        val orphanCbzTmp = dir / ".chapter_42-550E8400-E29B-41D4-A716-446655440000.cbz.tmp"
        val orphanResumeManifest = dir / ".resume-manifest.json"
        val validArchive = dir / "chapter_42.cbz"
        val externalTarget = appFs.filesDir / "outside-target.bin"
        val symlinkCbzTmp = dir / ".chapter_42-symlink.cbz.tmp"
        val dirNamedCbzTmp = dir / ".chapter_42-dir.cbz.tmp"

        fs.write(orphanCbzTmp) { writeUtf8("partial zip") }
        fs.write(orphanResumeManifest) { writeUtf8("{}") }
        fs.write(validArchive) { writeUtf8("valid archive bytes") }
        fs.write(externalTarget) { writeUtf8("external target") }
        fs.createSymlink(symlinkCbzTmp, externalTarget)
        fs.createDirectories(dirNamedCbzTmp)
        fs.write(dirNamedCbzTmp / "keep") { writeUtf8("keep") }

        manifestStore.cleanOrphanedStaging(7L, 42L)

        assertFalse(fs.exists(orphanCbzTmp))
        assertFalse(fs.exists(orphanResumeManifest))
        assertTrue(fs.exists(validArchive))
        assertTrue(fs.exists(externalTarget))
        assertTrue(fs.metadataOrNull(symlinkCbzTmp)?.symlinkTarget != null)
        assertTrue(fs.exists(dirNamedCbzTmp / "keep"))
    }

    @Test
    fun deleteUncommittedChapterFilesDeletesCbzTmpAndResumeManifestWhilePreservingValidArchiveAndSymlinks() {
        val fs = appFs.fileSystem()
        val dir = appFs.chapterDir(7L, 43L)
        fs.createDirectories(dir)

        val orphanCbzTmp = dir / ".chapter_43-ABCD1234.cbz.tmp"
        val orphanResumeManifest = dir / ".resume-manifest.json"
        val pageFile = dir / "image_0.png"
        val validArchive = dir / "chapter_43.cbz"
        val externalTarget = appFs.filesDir / "outside-keep.bin"
        val symlinkResume = dir / ".resume-manifest.json.link"
        val symlinkCbzTmp = dir / ".chapter_43-link.cbz.tmp"

        fs.write(orphanCbzTmp) { writeUtf8("partial zip") }
        fs.write(orphanResumeManifest) { writeUtf8("{}") }
        fs.write(pageFile) { writeUtf8("page") }
        fs.write(validArchive) { writeUtf8("valid cbz") }
        fs.write(externalTarget) { writeUtf8("keep") }
        fs.createSymlink(symlinkCbzTmp, externalTarget)
        fs.write(symlinkResume) { writeUtf8("unrelated") }

        deleteUncommittedChapterFiles(fs, dir)

        assertFalse(fs.exists(orphanCbzTmp))
        assertFalse(fs.exists(orphanResumeManifest))
        assertFalse(fs.exists(pageFile))
        assertTrue(fs.exists(validArchive))
        assertTrue(fs.exists(externalTarget))
        assertTrue(fs.metadataOrNull(symlinkCbzTmp)?.symlinkTarget != null)
        assertTrue(fs.exists(symlinkResume))
    }

    private fun runningRow(): ChapterDownloadEntity =
        ChapterDownloadEntity(
            id = 10L,
            number = "42",
            chapterId = 42L,
            mangaId = 7L,
            api = "test",
            url = "https://example.test/chapter/42",
            state = DownloadingState.RUNNING,
            progress = 33,
        )

    private fun uncommittedSnapshot(
        row: ChapterDownloadEntity,
        token: String,
    ): ArtifactRepairSnapshot =
        ArtifactRepairSnapshot(
            chapter =
                SavedChapterEntity(
                    id = row.chapterId,
                    mangaId = row.mangaId,
                    name = "Chapter 42",
                    number = row.number,
                    url = row.url,
                    date = null,
                    isDownloaded = false,
                    localImagePaths = emptyList(),
                ),
            download = row,
            artifact =
                ChapterArtifactEntity(
                    chapterId = row.chapterId,
                    mangaId = row.mangaId,
                    chapterUrl = row.url,
                    token = token,
                    operation = ChapterArtifactOperation.DOWNLOAD,
                    downloadId = row.id,
                ),
            parent =
                ArtifactRepairParent(
                    id = row.mangaId,
                    api = row.api,
                    url = "https://example.test/manga/7",
                ),
        )

    private fun manifest(attemptToken: String): DownloadManifest =
        DownloadManifest(
            mangaId = 7L,
            chapterId = 42L,
            api = "test",
            attemptToken = attemptToken,
            pages =
                List(3) { index ->
                    ManifestPage(index = index, url = "https://cdn.example/$index.png", headers = emptyMap())
                },
        )

    private class TempDirAppFileSystem : AppFileSystem {
        private val fs: FileSystem = FileSystem.SYSTEM
        private val root: Path =
            FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
                "yami-crash-recovery-test-${Random.nextLong().toString().trimStart('-')}"
        override val filesDir: Path = root
        override val cacheDir: Path = root / "cache"

        override fun fileSystem(): FileSystem = fs

        fun cleanUp() = fs.deleteRecursively(root, mustExist = false)
    }
}
