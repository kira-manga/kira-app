package me.manga.kira.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.manga.kira.data.mapper.savedIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.LibraryRefreshRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryIdentityRuntimeTest {
    @Test
    fun same_title_distinct_works_resolve_and_mutate_by_owner_only() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val first = f.parent()
                val second = f.parent(libraryParent("https://current.test/work/two").copy(language = "ar"))
                assertEquals(first.title, second.title)
                assertNotEquals(first.language, second.language)
                assertNotEquals(first.id, second.id)
                assertEquals(first.id, f.repository.get(first.savedIdentity().locator).getOrNull()?.identity?.id)
                assertEquals(second.id, f.repository.get(second.savedIdentity().locator).getOrNull()?.identity?.id)
                assertTrue(f.repository.toggleLiked(second.savedIdentity()).isSuccess)
                assertEquals(first, f.db.mangaDao().getMangaById(first.id))
                assertEquals(second.copy(isLiked = false), f.db.mangaDao().getMangaById(second.id))
                assertNull(f.repository.get(WorkLocator(first.api, "https://current.test/work/missing")).getOrNull())
            }
        }

    @Test
    fun previousHostWorkResolvesToSameParentAndMaterializesLiveUrlWithoutWriterLock() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val parent = f.parent(libraryParent(LIBRARY_PREVIOUS_URL))
                val current = WorkLocator(parent.api, LIBRARY_CURRENT_URL)
                val fetched =
                    libraryFetched(parent, title = "A different title", language = "ja").copy(requested = current)
                val owner = assertNotNull(f.repository.addToLibrary(fetched).getOrNull())
                assertEquals(parent.id, owner.id)

                var writerEntered = false
                f.transactions.onAttempt = { writerEntered = true }
                val observed = assertNotNull(f.savedDetails.observeSavedDetails(current).first().getOrNull())
                val membership = assertNotNull(f.repository.observeMembership(current).first().getOrNull())
                assertEquals(false, writerEntered, "read-path observations must not acquire a writer transaction")
                assertEquals(parent.id, observed.owner.id)
                assertEquals(parent.id, membership.id)
                assertEquals(LIBRARY_CURRENT_URL, observed.details.url)
                assertEquals("A different title", observed.details.title)
                assertEquals("ja", observed.details.language)
                assertEquals(1, f.db.backupDao().getAllSavedManga().size)
            }
        }

    @Test
    fun metadata_after_affinity_open_and_child_writes_preserves_all_user_state() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val parent = f.parent()
                val child = f.chapter(librarySavedChapter(parent))
                val download = libraryDownload(parent, child)
                val downloadId = f.db.chapterDownloadingDao().insert(download)
                val fetched = libraryFetched(parent, listOf(libraryChapter(child.url)))
                f.repository.toggleLiked(parent.savedIdentity())
                f.repository.toggleWatchingNow(parent.savedIdentity())
                f.repository.markOpened(parent.savedIdentity())
                val local = assertNotNull(f.db.mangaDao().getMangaById(parent.id))
                assertTrue(f.repository.refresh(listOf(LibraryRefreshRequest(parent.savedIdentity(), fetched)), false).isSuccess)
                val actual = assertNotNull(f.db.mangaDao().getMangaById(parent.id))
                assertEquals(local.savedTimestamp, actual.savedTimestamp)
                assertEquals(local.lastOpenTimestamp, actual.lastOpenTimestamp)
                assertEquals(local.isLiked, actual.isLiked)
                assertEquals(local.isWatchingNow, actual.isWatchingNow)
                assertEquals(fetched.details.title, actual.title)
                assertEquals(fetched.details.language, actual.language)
                assertEquals(child, f.db.chapterDao().getChapterByIdSuspend(child.id))
                assertEquals(
                    download.copy(id = downloadId),
                    f.db.chapterDownloadingDao().getDownloadByChapter(child.id),
                )
            }
        }

    @Test
    fun crossApiSameUrlWorksCoexistCleanlyUnderScopedCanonicalIdentity() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val foreign = f.parent(libraryParent(api = "foreign"))
                val work = WorkLocator(LIBRARY_TEST_API, foreign.url)
                assertNull(f.repository.get(work).getOrNull())
                assertNull(f.repository.observeMembership(work).first().getOrNull())
                assertNull(f.savedDetails.observeSavedDetails(work).first().getOrNull())
                val added = assertNotNull(f.repository.addToLibrary(libraryFetched()).getOrNull())
                assertNotEquals(foreign.id, added.id)
                assertEquals(2, f.db.backupDao().getAllSavedManga().size)
            }
        }

    @Test
    fun returned_work_change_and_deleted_readded_owner_cannot_retarget_refresh() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val original = f.parent()
                val wrong = libraryFetched(original, url = "https://current.test/work/unrelated")
                assertTrue(f.repository.refresh(listOf(LibraryRefreshRequest(original.savedIdentity(), wrong)), true).isFailure)
                assertEquals(original, f.db.mangaDao().getMangaById(original.id))
                assertEquals(1, f.db.libraryDeo().deleteMangaForExactOwner(original.id, original.api, original.url))
                val replacement = f.parent(original.copy(id = 0L))
                assertNotEquals(original.id, replacement.id)
                assertTrue(f.repository.refresh(listOf(libraryRequest(original)), true).isFailure)
                assertTrue(f.repository.toggleLiked(original.savedIdentity()).isFailure)
                assertTrue(f.covers.updateCoverIfChanged(original.savedIdentity(), original.savedIdentity().locator, "new").isFailure)
                assertEquals(listOf(replacement), f.db.backupDao().getAllSavedManga())
            }
        }

    @Test
    fun blankCoverKeepsEverythingAndValidCoverOnlyUpdatesMatchingApiRows() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val parent = f.parent()
                val chapter = f.chapter(librarySavedChapter(parent))
                val aliasHistory = libraryHistory(parent, 0L).copy(mangaUrl = LIBRARY_PREVIOUS_URL)
                f.db.historyDao().insertHistory(aliasHistory)
                f.db.historyDao().insertHistory(libraryHistory(parent.copy(api = "foreign"), 0L))
                f.db.notificationDao().insertNotificationsList(listOf(libraryNotification(parent, chapter)))
                val histories = f.db.backupDao().getAllHistoryOnce()
                val notifications = f.db.notificationDao().getAllNotifications().first()
                val owner = parent.savedIdentity()
                assertTrue(f.covers.updateCoverIfChanged(owner, owner.locator, "").isSuccess)
                assertEquals(parent, f.db.mangaDao().getMangaById(parent.id))
                assertEquals(histories, f.db.backupDao().getAllHistoryOnce())
                assertTrue(f.covers.updateCoverIfChanged(owner, owner.locator, "https://images.test/new").isSuccess)
                assertEquals(parent.copy(imageUrl = "https://images.test/new"), f.db.mangaDao().getMangaById(parent.id))
                assertEquals(
                    histories.map {
                        if (it.api == parent.api) it.copy(mangaImageUrl = "https://images.test/new") else it
                    },
                    f.db.backupDao().getAllHistoryOnce(),
                )
                assertEquals(
                    notifications.map { it.copy(mangaImageUrl = "https://images.test/new") },
                    f.db.notificationDao().getAllNotifications().first(),
                )
                assertEquals(chapter, f.db.chapterDao().getChapterByIdSuspend(chapter.id))
            }
        }

    @Test
    fun chapterFromNewHostDeduplicatesAgainstPreviousHostChapterViaCanonicalKey() =
        runTest {
            LibraryIdentityFixture().use { f ->
                val parent = f.parent()
                val chapter = f.chapter(librarySavedChapter(parent, "$LIBRARY_PREVIOUS_URL/chapter/one"))
                val request = libraryRequest(parent, listOf(libraryChapter("$LIBRARY_CURRENT_URL/chapter/one")))
                val receipt = assertNotNull(f.repository.refresh(listOf(request), true).getOrNull()).single()
                assertEquals(0, receipt.addedChapters)
                assertEquals(listOf(chapter), f.db.backupDao().getChaptersForManga(parent.id))
            }
        }
}
