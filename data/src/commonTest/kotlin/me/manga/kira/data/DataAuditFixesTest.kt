package me.manga.kira.data

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.locale.LocaleSwitcher
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.data.backup.admitBackupJson
import me.manga.kira.data.repository.AboutRepositoryImpl
import me.manga.kira.data.repository.ChapterLeaseKey
import me.manga.kira.data.repository.ChapterLeaseTracker
import me.manga.kira.data.repository.LanguageRepositoryImpl
import me.manga.kira.data.repository.LibraryPrefsRepositoryImpl
import me.manga.kira.data.repository.ThemeRepositoryImpl
import me.manga.kira.domain.model.library.LibraryCategory
import me.manga.kira.domain.model.library.LibrarySort
import me.manga.kira.domain.model.library.SortDirection
import me.manga.kira.domain.model.theme.AppTheme
import me.manga.kira.platform.backup.BackupImportPolicy
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.platform.version.AppVersionProvider
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import me.manga.kira.presentation.features.settings.domain.SettingsRepository as LegacySettingsRepository

class DataAuditFixesTest {
    @Test
    fun chapterLeaseTrackerScopesByCanonicalKeyAndEvictsIdleEntries() {
        val tracker = ChapterLeaseTracker()
        val keyA = ChapterLeaseKey(api = "SourceA", mangaCanonicalKey = "/m/1", chapterCanonicalKey = "/m/1/c1")
        val keyB = ChapterLeaseKey(api = "SourceB", mangaCanonicalKey = "/m/1", chapterCanonicalKey = "/m/1/c1")

        assertFalse(tracker.hasActiveLeases())
        val firstEpoch = tracker.acquire(keyA)
        val overlapEpoch = tracker.acquire(keyA)
        assertTrue(overlapEpoch > firstEpoch)
        assertTrue(tracker.hasActiveLeases())
        assertEquals(1, tracker.entryCountForTest())

        // Releasing one of two overlapping readers returns null (cleanup suppressed).
        assertNull(tracker.releaseForCleanup(keyA))
        assertTrue(tracker.hasActiveLeases())

        // Distinct source sharing the same canonical path has its own lease entry.
        val epochB = tracker.acquire(keyB)
        assertEquals(2, tracker.entryCountForTest())

        // Releasing the final reader on keyA returns its epoch and evicts the entry immediately.
        assertEquals(overlapEpoch, tracker.releaseForCleanup(keyA))
        assertEquals(1, tracker.entryCountForTest())
        assertTrue(tracker.canCleanup(keyA, overlapEpoch))

        // Re-acquiring keyA bumps global monotonic epoch so an older cleanup epoch can no longer delete.
        val reacquiredEpoch = tracker.acquire(keyA)
        assertTrue(reacquiredEpoch > overlapEpoch)
        assertFalse(tracker.canCleanup(keyA, overlapEpoch))

        assertEquals(reacquiredEpoch, tracker.releaseForCleanup(keyA))
        assertEquals(epochB, tracker.releaseForCleanup(keyB))
        assertFalse(tracker.hasActiveLeases())
        assertEquals(0, tracker.entryCountForTest())
    }

    @Test
    fun backupJsonAdmissionAcceptsCanonicalKeyFields() {
        val json =
            """
            {
              "formatVersion": 1,
              "appVersion": "1.1.0",
              "platform": "desktop",
              "exportedAtEpochMs": 1700000000000,
              "mangas": [
                {
                  "api": "SourceA",
                  "language": "en",
                  "url": "https://example.org/m/1",
                  "canonicalKey": "/m/1",
                  "title": "Demo",
                  "chapters": [
                    {
                      "name": "Ch 1",
                      "number": "1",
                      "url": "https://example.org/m/1/ch1",
                      "canonicalKey": "/m/1/ch1"
                    }
                  ]
                }
              ],
              "history": [
                {
                  "api": "SourceA",
                  "mangaUrl": "https://example.org/m/1",
                  "canonicalKey": "/m/1",
                  "chapterUrl": "https://example.org/m/1/ch1"
                }
              ]
            }
            """.trimIndent()
        val admitted = admitBackupJson(json.encodeToByteArray(), BackupImportPolicy()) {}
        assertEquals(json, admitted)
    }

    @Test
    fun synchronousSnapshotMethodsReturnCurrentValuesImmediately() =
        runTest {
            val settings = MapSettings()
            val unusedFs =
                object : AppFileSystem {
                    override val filesDir: Path = "/tmp/unused/files".toPath()
                    override val cacheDir: Path = "/tmp/unused/cache".toPath()

                    override fun fileSystem(): FileSystem = FileSystem.SYSTEM
                }
            val legacySettings =
                LegacySettingsRepository(
                    prefsHelper = SharedPrefsHelper(settings),
                    ds = DataStoreHelper(settings),
                    fs = unusedFs,
                )

            val themeRepo = ThemeRepositoryImpl(legacySettings)
            themeRepo.setAppTheme(AppTheme.Dark)
            themeRepo.setPureBlack(true)
            assertEquals(AppTheme.Dark, themeRepo.currentTheme())
            assertTrue(themeRepo.currentPureBlack())

            var appliedLocale = ""
            val languageRepo =
                LanguageRepositoryImpl(
                    legacy = legacySettings,
                    localeSwitcher =
                        object : LocaleSwitcher {
                            override fun applyApplicationLocale(languageTag: String) {
                                appliedLocale = languageTag
                            }
                        },
                )
            languageRepo.setLanguage("in")
            assertEquals("in", languageRepo.currentLanguageCode())
            assertEquals("in", appliedLocale)

            val libraryPrefsRepo = LibraryPrefsRepositoryImpl(settings)
            libraryPrefsRepo.setSort(LibrarySort.DATE_ADDED)
            libraryPrefsRepo.setSortDirection(SortDirection.DESCENDING)
            libraryPrefsRepo.setCategory(LibraryCategory.LIKED)
            val snapshot = libraryPrefsRepo.currentSnapshot()
            assertEquals(LibrarySort.DATE_ADDED, snapshot.sort)
            assertEquals(SortDirection.DESCENDING, snapshot.sortDirection)
            assertEquals(LibraryCategory.LIKED, snapshot.category)

            val aboutRepo =
                AboutRepositoryImpl(
                    object : AppVersionProvider {
                        override val versionName: String = "2.0.0"
                        override val packageName: String = "me.manga.kira"
                    },
                )
            val metadata = assertNotNull(aboutRepo.current())
            assertEquals("2.0.0", metadata.versionName)
            assertEquals("me.manga.kira", metadata.packageName)
        }
}
