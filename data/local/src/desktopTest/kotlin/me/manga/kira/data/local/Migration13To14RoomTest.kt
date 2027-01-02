package me.manga.kira.data.local

import kotlinx.coroutines.test.runTest
import me.manga.kira.data.local.dao.READER_API
import me.manga.kira.data.local.dao.READER_CHAPTER_URL
import me.manga.kira.data.local.dao.READER_WORK_URL
import me.manga.kira.data.local.dao.ReaderProgressFixture
import me.manga.kira.data.local.dao.ReaderProgressSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Retains the original v13/v16 controls through the v14-v18 migration chain. */
class Migration13To14RoomTest {
    @Test
    fun retainedVersion13MigratesAndReopensPreservingExistingRows() = runTest {
        assertRetainedVersion(13)
    }

    @Test
    fun retainedVersion16MigratesAndReopensPreservingExistingRows() = runTest {
        assertRetainedVersion(16)
    }

    private suspend fun assertRetainedVersion(version: Int) {
        ReaderProgressFixture().use { fixture ->
            createReaderVersion(fixture.file, version)
            assertOldLibrary(fixture)
            assertEquals(V19_VERSION, fixture.number("PRAGMA user_version"))
            assertNull(fixture.progress.findWork(READER_API, READER_WORK_URL))
            assertEquals(0L, fixture.number("SELECT COUNT(*) FROM reader_chapter_state"))
            fixture.reopen()
            assertOldLibrary(fixture)
            assertEquals(V19_VERSION, fixture.number("PRAGMA user_version"))
            assertNull(fixture.progress.findSnapshot(READER_API, READER_WORK_URL, READER_CHAPTER_URL))
        }
    }

    @Test
    fun freshAndMigratedCreationHaveIdenticalGuardsAndAbortTheWholeWriter() = runTest {
        listOf(13, 16).forEach { version ->
            ReaderProgressFixture().use { fresh ->
                ReaderProgressFixture().use { migrated ->
                    createReaderVersion(migrated.file, version)
                    assertValidationAndRollback(fresh)
                    assertValidationAndRollback(migrated)
                    val triggers = fresh.definitions("trigger")
                    assertEquals(EXPECTED_TRIGGER_COUNT, triggers.size)
                    assertEquals(triggers, migrated.definitions("trigger"))
                    fresh.reopen()
                    migrated.reopen()
                    assertEquals(triggers, fresh.definitions("trigger"))
                    assertEquals(triggers, migrated.definitions("trigger"))
                }
            }
        }
    }

    private suspend fun assertOldLibrary(fixture: ReaderProgressFixture) {
        val work = assertNotNull(fixture.db.mangaDao().getMangaById(7))
        assertEquals("Preserved title", work.title)
        assertEquals("Preserved description", work.description)
        assertEquals("Preserved author", work.author)
        assertEquals(listOf("action"), work.genres)
        assertEquals(101L, work.savedTimestamp)
        assertEquals(202L, work.lastOpenTimestamp)
        assertTrue(work.isLiked && work.isWatchingNow)
        val chapter = assertNotNull(fixture.db.chapterDao().getChapterByIdSuspend(11))
        assertEquals(work.id, chapter.mangaId)
        assertEquals("Preserved chapter", chapter.name)
        assertEquals(4, chapter.lastReadPage)
        assertEquals(303L, chapter.lastReadDate)
        assertEquals(404L, chapter.fetchedAt)
        assertTrue(chapter.isRead && chapter.isBookmarked && chapter.isDownloaded && chapter.isNew)
        assertEquals(listOf("/offline/chapter.cbz"), chapter.localImagePaths)
    }

    private suspend fun assertValidationAndRollback(fixture: ReaderProgressFixture) {
        val before = fixture.anchor()
        assertTrue(fixture.progress.savePosition(before, 0))
        invalidProgressSql(before).forEach { sql ->
            assertFails(sql) {
                fixture.writer {
                    assertTrue(fixture.progress.savePosition(before, 8))
                    fixture.execute(sql)
                }
            }
            assertEquals(before.copy(pageIndex = 0), fixture.anchor())
        }
        assertEquals(1L, fixture.number("SELECT COUNT(*) FROM reader_work_state"))
        assertEquals(1L, fixture.number("SELECT COUNT(*) FROM reader_chapter_state"))
        assertTrue(fixture.progress.savePosition(before, Int.MAX_VALUE))
        assertEquals(Int.MAX_VALUE, fixture.anchor().pageIndex)
    }

    private fun invalidProgressSql(snapshot: ReaderProgressSnapshot): List<String> =
        listOf(
            "INSERT INTO reader_work_state (api, workUrl, workGeneration, canonicalKey) " +
                "VALUES ('bad', 'bad', -1, 'bad')",
            "UPDATE reader_work_state SET workGeneration = ${Long.MAX_VALUE} + 1",
            "INSERT INTO reader_chapter_state (workId, chapterUrl, chapterGeneration, canonicalKey) " +
                "VALUES (${snapshot.workId}, 'bad', 1.5, 'bad')",
            "UPDATE reader_chapter_state SET chapterGeneration = -1",
            "UPDATE reader_chapter_state SET pageIndex = -1",
            "UPDATE reader_chapter_state SET pageIndex = 1.5",
            "UPDATE reader_chapter_state SET pageIndex = ${Int.MAX_VALUE.toLong() + 1}",
        )

    private companion object {
        const val V19_VERSION = 19L
        const val EXPECTED_TRIGGER_COUNT = 6
    }
}
