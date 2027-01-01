package me.manga.kira.data.repository

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Covers the library/progress transaction seam using host-independent canonical keys. */
class LibraryRemovalAliasProgressTest {
    @Test
    fun removingSavedWorkClearsItsCanonicalProgressAnchorWithoutUrlRewrites() =
        runTest {
            LibraryIdentityFixture().use { fixture ->
                val seed = fixture.removalSeed(libraryParent(LIBRARY_PREVIOUS_URL))
                fixture.guard.grant(listOf(seed.owner))
                assertTrue(fixture.repository.removeFromLibrary(seed.owner).isSuccess)
                val dao = fixture.db.readerProgressDao()
                val current = assertNotNull(dao.findWorkByCanonicalKey(seed.parent.api, seed.parent.canonicalKey))
                assertEquals(seed.progress.workId, current.workId)
                assertEquals(seed.progress.workGeneration + 1L, current.workGeneration)
                assertEquals(1, dao.worksForApi(seed.parent.api).size)
                assertNull(dao.chaptersForWork(current.workId).single().pageIndex)
                assertFalse(dao.savePosition(seed.progress, 8))
                assertNull(fixture.db.mangaDao().getMangaById(seed.owner.id))
                assertFalse(fixture.files.exists(seed.owner))
            }
        }

    @Test
    fun lateParentDeleteFailureRollsBackProgressClearAfterOwnedFileCleanup() =
        runTest {
            LibraryIdentityFixture().use { fixture ->
                val seed = fixture.removalSeed()
                fixture.execute(
                    "CREATE TRIGGER reject_removal BEFORE DELETE ON saved_manga " +
                        "BEGIN SELECT RAISE(IGNORE); END",
                )
                fixture.guard.grant(listOf(seed.owner))
                assertTrue(fixture.repository.removeFromLibrary(seed.owner).isFailure)
                val dao = fixture.db.readerProgressDao()
                assertEquals(
                    seed.progress,
                    dao.findSnapshotByCanonicalKey(
                        seed.parent.api,
                        seed.parent.canonicalKey,
                        seed.chapter.canonicalKey,
                    ),
                )
                assertEquals(seed.parent, fixture.db.mangaDao().getMangaById(seed.owner.id))
                assertNull(fixture.db.chapterDownloadingDao().getDownloadByChapter(seed.chapter.id))
                assertEquals(
                    seed.chapter.copy(isDownloaded = false, localImagePaths = emptyList()),
                    fixture.db.chapterDao().getChapterByIdSuspend(seed.chapter.id),
                )
                assertFalse(fixture.files.exists(seed.owner), "owned file cleanup cannot be rolled back by SQLite")
            }
        }
}
