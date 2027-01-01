package me.manga.kira.data.repository.library

import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import me.manga.kira.data.local.dao.LibraryDeo
import me.manga.kira.data.local.entity.ChapterNotification
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.mapper.savedIdentity
import me.manga.kira.data.mapper.toDomainManga
import me.manga.kira.data.mapper.toNewSavedChapterEntity
import me.manga.kira.data.mapper.toSavedChapterEntity
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.library.LibraryChapterNotification
import me.manga.kira.domain.model.library.LibraryRefreshReceipt

/** Insert-only discovery for an already-resolved parent; deduplicates chapters by canonicalKey. */
class LibraryChapterWriter(
    private val libraryDao: LibraryDeo,
) {
    internal suspend fun missing(
        session: LibraryOwnerSession,
        owner: SavedMangaEntity,
        fetched: List<Chapter>,
    ): List<Chapter> {
        val savedKeys =
            libraryDao
                .getSavedChapterUrls(owner.id)
                .mapTo(mutableSetOf()) { session.canonicalKey(owner.api, it) }
        val distinct = fetched.distinctBy { session.canonicalKey(owner.api, it.url) }
        return distinct.filter { session.canonicalKey(owner.api, it.url) !in savedKeys }
    }

    @OptIn(ExperimentalTime::class)
    internal suspend fun insert(
        session: LibraryOwnerSession,
        owner: SavedMangaEntity,
        chapters: List<Chapter>,
        refreshing: Boolean,
        notify: Boolean,
    ): LibraryRefreshReceipt {
        val ordered = chapters.reversed()
        val now = Clock.System.now().toEpochMilliseconds()
        val rows =
            ordered.map { chapter ->
                val key = session.canonicalKey(owner.api, chapter.url)
                if (refreshing) {
                    chapter.toNewSavedChapterEntity(owner.id, now).copy(canonicalKey = key)
                } else {
                    chapter.toSavedChapterEntity(owner.id).copy(canonicalKey = key)
                }
            }
        val ids = if (rows.isEmpty()) emptyList() else libraryDao.insertNewLibraryChapters(rows)
        requireLibraryWrite(ids.size == rows.size && ids.all { it > 0 || it == -1L }, LibraryWriteRejection.WRITE_COUNT)
        val inserted =
            ordered.zip(ids).mapNotNull { (chapter, id) ->
                if (id > 0) InsertedLibraryChapter(chapter, id) else null
            }
        val notifications = if (notify) createNotifications(owner, inserted) else emptyList()
        return LibraryRefreshReceipt(owner.savedIdentity(), inserted.size, notifications)
    }

    private suspend fun createNotifications(
        owner: SavedMangaEntity,
        inserted: List<InsertedLibraryChapter>,
    ): List<LibraryChapterNotification> {
        if (inserted.isEmpty()) return emptyList()
        val rows = inserted.map { it.notification(owner) }
        val ids = libraryDao.insertNewLibraryNotifications(rows)
        requireLibraryWrite(ids.size == rows.size && ids.all { it > 0 }, LibraryWriteRejection.WRITE_COUNT)
        return inserted.zip(ids) { chapter, id ->
            LibraryChapterNotification(id, chapter.id, owner.toDomainManga(), chapter.chapter)
        }
    }
}

private data class InsertedLibraryChapter(
    val chapter: Chapter,
    val id: Long,
)

private fun InsertedLibraryChapter.notification(owner: SavedMangaEntity) =
    ChapterNotification(
        api = owner.api,
        language = owner.language,
        mangaId = owner.id,
        mangaTitle = owner.title,
        mangaImageUrl = owner.imageUrl,
        mangaUrl = owner.url,
        chapterId = id,
        chapterNumber = chapter.number,
        chapterUrl = chapter.url,
    )
