package me.manga.kira.data.repository

import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import me.manga.kira.data.mapper.toDomainManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Indexed canonical-key bookmark observation tests over real Room. */
class LibraryChildObservationTest {
    @Test
    fun one_subscription_rebinds_after_late_save_removal_reinsert_and_source_change() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val request = libraryParent().toDomainManga()
                val chapterUrl = "${request.url}/chapter/one"
                val bookmarks = ChapterBookmarkRepositoryImpl(f.owners, f.db.chapterDao())
                bookmarks.observeBookmark(request, chapterUrl).test {
                    assertFalse(awaitItem())
                    val parent = f.parent()
                    f.chapter(librarySavedChapter(parent, chapterUrl))
                    assertTrue(awaitItem())
                    assertEquals(1, f.db.libraryDeo().deleteMangaById(parent.id))
                    assertFalse(awaitItem())
                    val replacement = f.parent()
                    assertTrue(replacement.id != parent.id)
                    f.chapter(librarySavedChapter(replacement, chapterUrl))
                    assertTrue(awaitItem())
                    f.db.mangaDao().update(replacement.copy(api = "other-source"))
                    assertFalse(awaitItem())
                    f.db.mangaDao().update(replacement)
                    assertTrue(awaitItem())
                    cancelAndIgnoreRemainingEvents()
                }
            }
        }

    @Test
    fun bookmark_observation_matches_previous_host_urls_via_canonical_key() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val parent = f.parent(libraryParent(LIBRARY_PREVIOUS_URL))
                val child = f.chapter(librarySavedChapter(parent, "$LIBRARY_PREVIOUS_URL/chapter/one"))
                val currentWork = parent.toDomainManga().copy(url = LIBRARY_CURRENT_URL)
                val currentChapterUrl = "$LIBRARY_CURRENT_URL/chapter/one"
                val bookmarks = ChapterBookmarkRepositoryImpl(f.owners, f.db.chapterDao())
                bookmarks.observeBookmark(currentWork, currentChapterUrl).test {
                    assertTrue(awaitItem())
                    f.db.chapterDao().toggleChapterBookmark(child.id)
                    assertFalse(awaitItem())
                    f.db.chapterDao().toggleChapterBookmark(child.id)
                    assertTrue(awaitItem())
                    cancelAndIgnoreRemainingEvents()
                }
            }
        }
}
