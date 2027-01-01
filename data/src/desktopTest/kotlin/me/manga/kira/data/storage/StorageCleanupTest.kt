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
import me.manga.kira.data.repository.SettingsRepositoryImpl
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
                val repo =
                    SettingsRepositoryImpl(
                        legacy = legacy,
                        dispatchers = TestDispatchers,
                        dataStore = DataStoreHelper(MapSettings()),
                        conversion = null,
                        httpCache = HttpCacheClearer { httpCleared++ },
                        imageCache = ImageCacheClearer { imageCleared++ },
                    )

                assertTrue(repo.clearCache().isSuccess)
                assertEquals(1, imageCleared)
                assertEquals(1, httpCleared)
                assertTrue(
                    FileSystem.SYSTEM.exists(unrelatedLargeFile),
                    "explicit API-based cache clear must not run blind clearFilesLargerThan1MB walk",
                )
            } finally {
                check(root.toFile().deleteRecursively())
            }
        }

    @Test
    fun orphanStorageGcDeletesStagingOrphansAndStaleCachesWhilePreservingCommittedDownloads() =
        runTest {
            val root = Files.createTempDirectory("kira-orphan-gc-")
            val db =
                Room
                    .inMemoryDatabaseBuilder<MangaDatabase>()
                    .setDriver(BundledSQLiteDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            try {
                val appFs = testFs(root)
                val fs = FileSystem.SYSTEM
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
                val committedRel = "downloads/1/chapter_keep.cbz"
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

                val keptFile = appFs.filesDir / committedRel
                val orphanTmp = appFs.filesDir / "downloads" / "stale.tmp"
                val orphanPart = appFs.filesDir / "downloads" / "dead.part"
                val orphanUnref = appFs.filesDir / "downloads" / "ghost.cbz"
                val staleExtract = appFs.cacheDir / "cbz_extract" / "1_1" / "page_0.jpg"
                val legacyOkhttp = appFs.cacheDir / "okhttp_cache" / "entry.0"
                listOf(keptFile, orphanTmp, orphanPart, orphanUnref, staleExtract, legacyOkhttp).forEach { p ->
                    fs.createDirectories(checkNotNull(p.parent))
                    fs.write(p) { writeUtf8("data") }
                }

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
                assertTrue(fs.exists(keptFile), "committed download file must be preserved")
                assertFalse(fs.exists(orphanTmp))
                assertFalse(fs.exists(orphanPart))
                assertFalse(fs.exists(orphanUnref))
                assertFalse(fs.exists(staleExtract))
                assertFalse(fs.exists(legacyOkhttp))
            } finally {
                db.close()
                check(root.toFile().deleteRecursively())
            }
        }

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
