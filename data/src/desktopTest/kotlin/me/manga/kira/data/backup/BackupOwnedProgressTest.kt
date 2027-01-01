package me.manga.kira.data.backup

import kotlinx.coroutines.test.runTest
import me.manga.kira.data.backup.model.BackupChapter
import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.repository.libraryHistory
import me.manga.kira.data.repository.libraryParent
import me.manga.kira.data.repository.progress.PROGRESS_CHAPTER
import me.manga.kira.data.repository.progress.PROGRESS_WORK
import me.manga.kira.data.repository.progress.ProgressRuntimeFixture
import me.manga.kira.data.repository.progress.family
import me.manga.kira.data.repository.progress.progressValue
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.domain.model.identity.WorkLocator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Production progress merge logic over real Room v18 canonical identity. */
class BackupOwnedProgressTest {
    @Test
    fun resume_uses_date_before_merge_and_absence_not_max_page() =
        runTest {
            val cases = listOf(Triple(null, 302L, 7), Triple(0, 303L, 0), Triple(99, 304L, 7), Triple(8, 302L, 8))
            for ((localPage, incomingDate, expected) in cases) {
                ProgressRuntimeFixture().use { f ->
                    val family = f.family()
                    if (localPage != null) f.saveNative(localPage)
                    f.mergeBackup(backupDocument(page = 7, readAt = incomingDate))
                    assertEquals(expected, f.native.readPosition(PROGRESS_CHAPTER).progressValue())
                    val stored = f.db.backupDao().getChaptersForManga(family.work.id).single()
                    assertEquals(maxOf(303L, incomingDate), stored.lastReadDate)
                }
            }
        }

    @Test
    fun clears_and_unsaved_native_pages_survive_new_saved_children_and_readded_parents() =
        runTest {
            for (initial in NativeInitial.entries) {
                ProgressRuntimeFixture().use { f ->
                    f.prepareInitial(initial)
                    f.mergeBackup(backupDocument(page = 7))
                    val expected =
                        when (initial) {
                            NativeInitial.ZERO -> 0
                            NativeInitial.PAGE -> 4
                            else -> null
                        }
                    assertEquals(expected, f.native.readPosition(PROGRESS_CHAPTER).progressValue(), initial.name)
                    assertEquals(1, f.db.backupDao().getAllSavedManga().size)
                    if (initial == NativeInitial.WORK_CLEAR) {
                        val work =
                            assertNotNull(
                                f.db.readerProgressDao().findWorkByCanonicalKey(
                                    PROGRESS_WORK.api,
                                    "/work/one",
                                ),
                            )
                        assertEquals(1L, work.workGeneration)
                        assertTrue(f.db.readerProgressDao().chaptersForWork(work.workId).isEmpty())
                    }
                }
            }
        }

    @Test
    fun native_export_is_read_only_until_explicit_zero_import() =
        runTest {
            ProgressRuntimeFixture().use { f ->
                f.family()
                val exported = assertNotNull(f.backupWriter().export(BackupScope.FullLibrary) { false })
                assertNull(exported.single().chapters.single().pageIndex)
                assertTrue(f.db.readerProgressDao().worksForApi(PROGRESS_WORK.api).isEmpty())
                f.mergeBackup(backupDocument(page = 0))
                assertEquals(0, f.native.readPosition(PROGRESS_CHAPTER).progressValue())
            }
        }

    @Test
    fun late_group_failure_rolls_back_saved_history_and_native_progress() =
        runTest {
            ProgressRuntimeFixture().use { f ->
                val family = f.family(libraryParent().copy(isLiked = false, isWatchingNow = false))
                val document = backupDocument(page = 7).copy(history = listOf(libraryHistory(family.work).toBackup()))
                val writer = f.backupWriter()
                val batch = writer.batch(document)
                f.transactions.beforeCommit = { error("late group failure") }
                assertFailsWith<IllegalStateException> { writer.importGroup(batch, batch.groups.single()) }
                f.transactions.beforeCommit = {}
                assertEquals(listOf(family.work), f.db.backupDao().getAllSavedManga())
                assertEquals(listOf(family.chapter), f.db.backupDao().getChaptersForManga(family.work.id))
                assertTrue(f.db.backupDao().getAllHistoryOnce().isEmpty())
                assertTrue(f.db.readerProgressDao().worksForApi(PROGRESS_WORK.api).isEmpty())
            }
        }

    @Test
    fun ignored_child_insert_rolls_back_earlier_merges() =
        runTest {
            ProgressRuntimeFixture().use { f ->
                val family = f.family(libraryParent().copy(isLiked = false, isWatchingNow = false))
                val refusedUrl = "${PROGRESS_CHAPTER.chapterUrl}-refused"
                f.execute(
                    """
                    CREATE TRIGGER backup_refuse_child BEFORE INSERT ON saved_chapters
                    WHEN NEW.url = '$refusedUrl' BEGIN SELECT RAISE(IGNORE); END
                    """.trimIndent(),
                )
                val original = backupDocument(page = 7).mangas.single()
                val incoming = original.copy(chapters = original.chapters + BackupChapter(url = refusedUrl))
                val failure =
                    assertFailsWith<BackupOwnershipException> {
                        f.mergeBackup(BackupFile(mangas = listOf(incoming)))
                    }
                assertEquals("backup_chapter_insert_conflict", failure.message)
                assertEquals(listOf(family.work), f.db.backupDao().getAllSavedManga())
                assertEquals(listOf(family.chapter), f.db.backupDao().getChaptersForManga(family.work.id))
                assertTrue(f.db.readerProgressDao().worksForApi(PROGRESS_WORK.api).isEmpty())
            }
        }
}

private suspend fun ProgressRuntimeFixture.saveNative(page: Int) {
    native.save(native.beginSession(PROGRESS_CHAPTER).progressValue().handle, page).progressValue()
}

private enum class NativeInitial { ZERO, PAGE, WORK_CLEAR, CHAPTER_CLEAR, REMOVED_PARENT }

private suspend fun ProgressRuntimeFixture.prepareInitial(initial: NativeInitial) {
    when (initial) {
        NativeInitial.ZERO -> saveNative(0)
        NativeInitial.PAGE -> saveNative(4)
        NativeInitial.WORK_CLEAR -> native.clearWork(PROGRESS_WORK).progressValue()
        NativeInitial.CHAPTER_CLEAR -> native.clearChapter(PROGRESS_CHAPTER).progressValue()
        NativeInitial.REMOVED_PARENT -> removeForFixture(family().work.id)
    }
}

private suspend fun ProgressRuntimeFixture.removeForFixture(
    id: Long,
    work: WorkLocator = PROGRESS_WORK,
) = owners.write {
    clearWork(work)
    check(db.libraryDeo().deleteMangaForExactOwner(id, work.api, work.url) == 1)
}
