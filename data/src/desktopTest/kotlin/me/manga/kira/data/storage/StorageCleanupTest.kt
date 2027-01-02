@file:Suppress("MagicNumber")

package me.manga.kira.data.storage

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.cache.HttpCacheClearer
import me.manga.kira.core.cache.ImageCacheClearer
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.entity.ChapterArtifactEntity
import me.manga.kira.data.local.entity.ChapterArtifactOperation
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.ArtifactTestRuntime
import me.manga.kira.data.repository.DownloadedChapterConversion
import me.manga.kira.data.repository.SettingsRepositoryImpl
import me.manga.kira.platform.cbz.DesktopCbzWriter
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.storage.DataStoreHelper
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Verifies API-based cache clear (replacing `clearFilesLargerThan1MB`) and bounded [OrphanStorageGc]. */
class StorageCleanupTest {
    @Test
    fun clearCacheInvokesExplicitImageAndHttpApisWithoutBlindSizeWalk() =
        runTest {
            val root = Files.createTempDirectory("kira-cache-clear-")
            val db = inMemoryDb()
            try {
                val appFs = testFs(root)
                val unrelatedLargeFile = appFs.cacheDir / "keep_unrelated_2mb.bin"
                FileSystem.SYSTEM.createDirectories(appFs.cacheDir)
                FileSystem.SYSTEM.write(unrelatedLargeFile) { write(ByteArray(2 * 1024 * 1024)) }

                var imageCleared = 0
                var httpCleared = 0
                val legacy =
                    me.manga.kira.presentation.features.settings.domain.SettingsRepository(
                        SharedPrefsHelper(MapSettings()),
                        DataStoreHelper(MapSettings()),
                        appFs,
                    )
                val artifactRuntime = ArtifactTestRuntime(db, appFs)
                val conversion =
                    DownloadedChapterConversion(
                        chapters = db.chapterDao(),
                        archives = DesktopCbzWriter(appFs),
                        manga = db.mangaDao(),
                        downloads = db.chapterDownloadingDao(),
                        files = appFs,
                        artifacts = artifactRuntime.ownership,
                        commits = artifactRuntime.commits,
                        operations = DownloadOperationExclusion(),
                    )
                val repo =
                    SettingsRepositoryImpl(
                        legacy = legacy,
                        dispatchers = TestDispatchers,
                        dataStore = DataStoreHelper(MapSettings()),
                        conversion = conversion,
                        httpCache = HttpCacheClearer { httpCleared++ },
                        imageCache = ImageCacheClearer { imageCleared++ },
                    )

                assertTrue(repo.clearLargeCache().isSuccess)
                assertEquals(1, imageCleared)
                assertEquals(1, httpCleared)
                assertTrue(
                    FileSystem.SYSTEM.exists(unrelatedLargeFile),
                    "explicit API-based cache clear must not run blind clearFilesLargerThan1MB walk",
                )
            } finally {
                db.close()
                check(root.toFile().deleteRecursively())
            }
        }

    @Test
    fun orphanStorageGcDeletesStagingOrphansAndStaleCachesWhilePreservingCommittedDownloads() =
        runTest {
            val root = Files.createTempDirectory("kira-orphan-gc-")
            val db = inMemoryDb()
            try {
                val appFs = testFs(root)
                val committedRel = "downloads/1/chapter_keep.cbz"
                seedCommittedChapter(db, committedRel)
                val files = seedOrphanFiles(appFs, committedRel)
                val gc =
                    OrphanStorageGc(
                        appFileSystem = appFs,
                        chapterDao = db.chapterDao(),
                        downloadDao = db.chapterDownloadingDao(),
                        artifactDao = db.chapterArtifactDao(),
                        backupDao = db.backupDao(),
                        dispatchers = TestDispatchers,
                        maxEntriesPerPass = 128,
                    )
                val report = gc.sweep()
                assertFalse(report.hitBudget)
                assertTrue(report.deletedEntries >= 5)
                assertTrue(FileSystem.SYSTEM.exists(files.first), "committed download file must be preserved")
                files.second.forEach { orphan -> assertFalse(FileSystem.SYSTEM.exists(orphan)) }
            } finally {
                db.close()
                check(root.toFile().deleteRecursively())
            }
        }

    @Test
    fun orphanStorageGcPreservesCbzExtractDirectoryWhenReaderLeaseIsActive() =
        runTest {
            val root = Files.createTempDirectory("kira-orphan-gc-lease-")
            val db = inMemoryDb()
            try {
                val appFs = testFs(root)
                val extractedPage = appFs.cacheDir / "cbz_extract" / "1_1" / "page_0.jpg"
                FileSystem.SYSTEM.createDirectories(checkNotNull(extractedPage.parent))
                FileSystem.SYSTEM.write(extractedPage) { writeUtf8("page") }

                val gc =
                    OrphanStorageGc(
                        appFileSystem = appFs,
                        chapterDao = db.chapterDao(),
                        downloadDao = db.chapterDownloadingDao(),
                        artifactDao = db.chapterArtifactDao(),
                        backupDao = db.backupDao(),
                        dispatchers = TestDispatchers,
                        hasActiveCbzLeases = { true },
                    )
                gc.sweep()
                assertTrue(
                    FileSystem.SYSTEM.exists(extractedPage),
                    "active reader lease must prevent OrphanStorageGc from deleting extracted CBZ pages",
                )
            } finally {
                db.close()
                check(root.toFile().deleteRecursively())
            }
        }

    private suspend fun seedCommittedChapter(
        db: MangaDatabase,
        committedRel: String,
    ) {
        val mangaId =
            db.backupDao().insertMangaRow(
                SavedMangaEntity(
                    api = "Team X",
                    language = "(AR)",
                    url = "https://fareeqx.com/series/1",
                    imageUrl = "",
                    title = "Title",
                    description = "",
                    status = "ongoing",
                    rating = null,
                    genres = emptyList(),
                    canonicalKey = "/series/1",
                ),
            )
        val chapterId =
            db.backupDao().insertChapterRow(
                SavedChapterEntity(
                    mangaId = mangaId,
                    name = "Ch 1",
                    number = "1",
                    url = "https://fareeqx.com/series/1/ch-1",
                    date = null,
                    isDownloaded = true,
                    localImagePaths = listOf(committedRel),
                    canonicalKey = "/series/1/ch-1",
                ),
            )
        db.chapterArtifactDao().insert(
            ChapterArtifactEntity(
                chapterId = chapterId,
                mangaId = mangaId,
                chapterUrl = "https://fareeqx.com/series/1/ch-1",
                token = "t1",
                operation = ChapterArtifactOperation.DOWNLOAD,
                committedRelativePath = committedRel,
            ),
        )
    }

    private fun seedOrphanFiles(
        appFs: AppFileSystem,
        committedRel: String,
    ): Pair<Path, List<Path>> {
        val fs = FileSystem.SYSTEM
        val kept = appFs.filesDir / committedRel
        val orphans =
            listOf(
                appFs.filesDir / "downloads" / "stale.tmp",
                appFs.filesDir / "downloads" / "dead.part",
                appFs.filesDir / "downloads" / "ghost.cbz",
                appFs.cacheDir / "cbz_extract" / "1_1" / "page_0.jpg",
                appFs.cacheDir / "okhttp_cache" / "entry.0",
            )
        (orphans + kept).forEach { path ->
            fs.createDirectories(checkNotNull(path.parent))
            fs.write(path) { writeUtf8("data") }
        }
        return kept to orphans
    }

    private fun inMemoryDb(): MangaDatabase =
        Room
            .inMemoryDatabaseBuilder<MangaDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    private fun testFs(root: java.nio.file.Path): AppFileSystem =
        object : AppFileSystem {
            override val filesDir: Path = root.resolve("files").toString().toPath()
            override val cacheDir: Path = root.resolve("cache").toString().toPath()

            override fun fileSystem(): FileSystem = FileSystem.SYSTEM
        }

    private object TestDispatchers : DispatcherProvider {
        override val main = Dispatchers.Unconfined
        override val mainImmediate = Dispatchers.Unconfined
        override val default = Dispatchers.Unconfined
        override val io = Dispatchers.Unconfined
        override val unconfined = Dispatchers.Unconfined
    }
}
