package me.manga.kira.data.mapper

import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.MangaDetails
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Room saved-chapter row -> domain [Chapter] for the offline/local Details path.
 */
internal fun SavedChapterEntity.toDomainChapter(): Chapter =
    Chapter(
        number = number,
        name = name,
        url = url,
        date = date,
        isDownloaded = isDownloaded,
        isBookmarked = isBookmarked,
        isRead = isRead,
        isNew = isNew,
        fetchedAt = fetchedAt,
        lastReadAtEpochMillis = lastReadDate,
    )

/**
 * Room saved-manga row + its saved chapters -> domain [MangaDetails] for the offline library projection.
 */
internal fun SavedMangaEntity.toDomainDetails(chapters: List<SavedChapterEntity>): MangaDetails =
    MangaDetails(
        api = api,
        language = language,
        title = title,
        url = url,
        coverUrl = imageUrl,
        description = description,
        author = author,
        rating = rating ?: "",
        status = status,
        genres = genres,
        chapters = chapters.map { it.toDomainChapter() },
    )

/**
 * Domain [Chapter] -> Room [SavedChapterEntity] for the add-to-library persist path.
 */
@OptIn(ExperimentalTime::class)
internal fun Chapter.toSavedChapterEntity(mangaId: Long = 0L): SavedChapterEntity =
    SavedChapterEntity(
        id = 0L,
        mangaId = mangaId,
        name = name,
        number = number,
        url = url,
        date = date ?: Clock.System.todayIn(TimeZone.currentSystemDefault()),
        isDownloaded = isDownloaded,
        isBookmarked = isBookmarked,
    )

/**
 * Domain [Chapter] -> Room [SavedChapterEntity] for the refresh-discovered NEW-chapter persist path.
 */
@OptIn(ExperimentalTime::class)
internal fun Chapter.toNewSavedChapterEntity(
    mangaId: Long,
    fetchedAt: Long,
): SavedChapterEntity =
    SavedChapterEntity(
        id = 0L,
        mangaId = mangaId,
        name = name,
        number = number,
        url = url,
        date = date ?: Clock.System.todayIn(TimeZone.currentSystemDefault()),
        isDownloaded = isDownloaded,
        isBookmarked = isBookmarked,
        isNew = true,
        fetchedAt = fetchedAt,
    )
