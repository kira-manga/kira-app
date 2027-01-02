package me.manga.kira.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import me.manga.kira.data.local.entity.ReaderChapterStateEntity
import me.manga.kira.data.local.entity.ReaderWorkStateEntity
import me.manga.kira.data.local.entity.defaultCanonicalKey

/**
 * Durable host-independent reader progress primitives keyed by `(api, canonicalKey)` and
 * `(workId, canonicalKey)`, kept separate from `saved_manga` so reading progress survives
 * unsaved reading and library removal/re-adds.
 */
@Dao
abstract class ReaderProgressDao {
    /** Read-only lookup by host-independent canonical key. */
    @Query("SELECT * FROM reader_work_state WHERE api = :api AND canonicalKey = :canonicalKey LIMIT 1")
    abstract suspend fun findWorkByCanonicalKey(
        api: String,
        canonicalKey: String,
    ): ReaderWorkStateEntity?

    /** Read-only fallback lookup by raw workUrl (ordered deterministically). */
    @Query("SELECT * FROM reader_work_state WHERE api = :api AND workUrl = :workUrl ORDER BY workId ASC LIMIT 1")
    abstract suspend fun findWorkByRawUrl(
        api: String,
        workUrl: String,
    ): ReaderWorkStateEntity?

    /** Read-only lookup; uses indexed canonicalKey first, falling back to exact workUrl. */
    @Transaction
    open suspend fun findWork(
        api: String,
        workUrl: String,
    ): ReaderWorkStateEntity? = findWorkByCanonicalKey(api, workUrl) ?: findWorkByRawUrl(api, workUrl)

    /** Complete source candidates for diagnostics and tests. */
    @Query("SELECT * FROM reader_work_state WHERE api = :api ORDER BY workId")
    abstract suspend fun worksForApi(api: String): List<ReaderWorkStateEntity>

    /** Looks up one chapter under a durable work anchor by canonical key. */
    @Query("SELECT * FROM reader_chapter_state WHERE workId = :workId AND canonicalKey = :canonicalKey LIMIT 1")
    abstract suspend fun findChapterByCanonicalKey(
        workId: Long,
        canonicalKey: String,
    ): ReaderChapterStateEntity?

    /** Fallback lookup by raw chapterUrl under a durable work anchor. */
    @Query(
        "SELECT * FROM reader_chapter_state WHERE workId = :workId AND chapterUrl = :chapterUrl " +
            "ORDER BY chapterId ASC LIMIT 1",
    )
    abstract suspend fun findChapterByRawUrl(
        workId: Long,
        chapterUrl: String,
    ): ReaderChapterStateEntity?

    /** Looks up one chapter under a durable work anchor by canonicalKey first, then raw chapterUrl. */
    @Transaction
    open suspend fun findChapter(
        workId: Long,
        chapterUrl: String,
    ): ReaderChapterStateEntity? {
        return findChapterByCanonicalKey(workId, chapterUrl) ?: findChapterByRawUrl(workId, chapterUrl)
    }

    /** Complete scoped chapter anchors for a work. */
    @Query("SELECT * FROM reader_chapter_state WHERE workId = :workId ORDER BY chapterId")
    abstract suspend fun chaptersForWork(workId: Long): List<ReaderChapterStateEntity>

    /** Read-only export/read primitive keyed by canonical keys. */
    @Query(
        """
        SELECT w.workId, c.chapterId, w.workGeneration, c.chapterGeneration, c.pageIndex
        FROM reader_work_state AS w JOIN reader_chapter_state AS c ON c.workId = w.workId
        WHERE w.api = :api AND w.canonicalKey = :workCanonicalKey AND c.canonicalKey = :chapterCanonicalKey
        LIMIT 1
        """,
    )
    abstract suspend fun findSnapshotByCanonicalKey(
        api: String,
        workCanonicalKey: String,
        chapterCanonicalKey: String,
    ): ReaderProgressSnapshot?

    /** Read-only export/read primitive using indexed canonicalKey first, then raw URL fallback. */
    @Transaction
    open suspend fun findSnapshot(
        api: String,
        workUrl: String,
        chapterUrl: String,
    ): ReaderProgressSnapshot? =
        findSnapshotByCanonicalKey(api, workUrl, chapterUrl)
            ?: findWork(api, workUrl)?.let { work ->
                findChapter(work.workId, chapterUrl)?.let { chapter ->
                    ReaderProgressSnapshot(
                        workId = work.workId,
                        chapterId = chapter.chapterId,
                        workGeneration = work.workGeneration,
                        chapterGeneration = chapter.chapterGeneration,
                        pageIndex = chapter.pageIndex,
                    )
                }
            }

    /** Creates only a missing anchor keyed by `(api, canonicalKey)`. */
    @Transaction
    open suspend fun ensureWork(
        api: String,
        workUrl: String,
        canonicalKey: String = defaultCanonicalKey(workUrl),
    ): ReaderWorkStateEntity {
        findWorkByCanonicalKey(api, canonicalKey)?.let { return it }
        val id = insertWork(ReaderWorkStateEntity(api = api, workUrl = workUrl, canonicalKey = canonicalKey))
        check(id > 0) { "Reader work anchor was not inserted" }
        return checkNotNull(findWorkByCanonicalKey(api, canonicalKey)).also { check(it.workId == id) }
    }

    /** Acquires current local anchors/epochs keyed by canonical keys. */
    @Transaction
    open suspend fun ensureSnapshot(
        api: String,
        workUrl: String,
        chapterUrl: String,
        workCanonicalKey: String = defaultCanonicalKey(workUrl),
        chapterCanonicalKey: String = defaultCanonicalKey(chapterUrl),
    ): ReaderProgressSnapshot {
        val work = ensureWork(api, workUrl, workCanonicalKey)
        if (findChapterByCanonicalKey(work.workId, chapterCanonicalKey) == null) {
            val id =
                insertChapter(
                    ReaderChapterStateEntity(
                        workId = work.workId,
                        chapterUrl = chapterUrl,
                        canonicalKey = chapterCanonicalKey,
                    ),
                )
            check(id > 0) { "Reader chapter anchor was not inserted" }
        }
        return checkNotNull(findSnapshotByCanonicalKey(api, workCanonicalKey, chapterCanonicalKey))
    }

    /** Conditional write only: false is stale, never permission to acquire replacement epochs. */
    suspend fun savePosition(
        snapshot: ReaderProgressSnapshot,
        pageIndex: Int,
    ): Boolean {
        require(pageIndex >= 0)
        val changed =
            writePosition(
                snapshot.workId,
                snapshot.chapterId,
                snapshot.workGeneration,
                snapshot.chapterGeneration,
                pageIndex,
            )
        check(changed in 0..1) { "Unexpected reader position update count" }
        return changed == 1
    }

    /** Fences all chapters, including unknown ones, even for an empty/unsaved work. */
    @Transaction
    open suspend fun clearWork(
        api: String,
        workUrl: String,
        canonicalKey: String = defaultCanonicalKey(workUrl),
    ): ReaderWorkStateEntity {
        val work = ensureWork(api, workUrl, canonicalKey)
        val next = nextReaderGeneration(work.workGeneration)
        val children = countChapters(work.workId)
        check(advanceWork(work.workId, work.workGeneration, next) == 1) { "Reader work fence was not advanced" }
        check(clearWorkPositions(work.workId).toLong() == children) { "Reader work clear was incomplete" }
        return work.copy(workGeneration = next)
    }

    /** Fences only this chapter; sibling generations/positions remain untouched. */
    @Transaction
    open suspend fun clearChapter(
        api: String,
        workUrl: String,
        chapterUrl: String,
        workCanonicalKey: String = defaultCanonicalKey(workUrl),
        chapterCanonicalKey: String = defaultCanonicalKey(chapterUrl),
    ): ReaderProgressSnapshot {
        val snapshot = ensureSnapshot(api, workUrl, chapterUrl, workCanonicalKey, chapterCanonicalKey)
        val next = nextReaderGeneration(snapshot.chapterGeneration)
        check(advanceChapter(snapshot.workId, snapshot.chapterId, snapshot.chapterGeneration, next) == 1) {
            "Reader chapter fence was not advanced"
        }
        return snapshot.copy(chapterGeneration = next, pageIndex = null)
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertWork(work: ReaderWorkStateEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertChapter(chapter: ReaderChapterStateEntity): Long

    @Query("SELECT COUNT(*) FROM reader_chapter_state WHERE workId = :workId")
    protected abstract suspend fun countChapters(workId: Long): Long

    @Query(
        """
        UPDATE reader_chapter_state SET pageIndex = :pageIndex
        WHERE workId = :workId AND chapterId = :chapterId AND chapterGeneration = :chapterGeneration
          AND EXISTS (SELECT 1 FROM reader_work_state
                      WHERE workId = :workId AND workGeneration = :workGeneration)
        """,
    )
    protected abstract suspend fun writePosition(
        workId: Long,
        chapterId: Long,
        workGeneration: Long,
        chapterGeneration: Long,
        pageIndex: Int,
    ): Int

    @Query("UPDATE reader_work_state SET workGeneration = :next WHERE workId = :workId AND workGeneration = :expected")
    protected abstract suspend fun advanceWork(
        workId: Long,
        expected: Long,
        next: Long,
    ): Int

    @Query("UPDATE reader_chapter_state SET pageIndex = NULL WHERE workId = :workId")
    protected abstract suspend fun clearWorkPositions(workId: Long): Int

    @Query(
        """
        UPDATE reader_chapter_state SET chapterGeneration = :next, pageIndex = NULL
        WHERE workId = :workId AND chapterId = :chapterId AND chapterGeneration = :expected
        """,
    )
    protected abstract suspend fun advanceChapter(
        workId: Long,
        chapterId: Long,
        expected: Long,
        next: Long,
    ): Int
}
