@file:OptIn(ExperimentalTime::class)

package me.manga.kira.data.backup

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.data.backup.model.BackupChapter
import me.manga.kira.data.backup.model.BackupHistoryItem
import me.manga.kira.data.backup.model.BackupManga
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Format version this build writes — and the highest it will accept on import. */
internal const val BACKUP_FORMAT_VERSION = 1

/** Name of the archive entry holding the [me.manga.kira.data.backup.model.BackupFile] JSON. */
internal const val BACKUP_JSON_ENTRY = "backup.json"

/** MangaDatabase version at authoring time — provenance only, import never gates on it. */
internal const val BACKUP_DB_VERSION = 18

/** Lenient on read (additive forward-compat), explicit on write (defaults serialized). */
internal val backupJson =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

internal fun SavedMangaEntity.toBackup(
    chapters: List<BackupChapter>,
    resolvedUrl: String = url,
): BackupManga =
    BackupManga(
        api = api,
        language = language,
        url = resolvedUrl,
        imageUrl = imageUrl,
        title = title,
        description = description,
        author = author,
        status = status,
        rating = rating,
        genres = genres,
        savedTimestamp = savedTimestamp,
        lastOpenTimestamp = lastOpenTimestamp,
        isLiked = isLiked,
        isWatchingNow = isWatchingNow,
        chapters = chapters,
        canonicalKey = canonicalKey.takeIf { it.isNotBlank() },
    )

internal fun BackupManga.toEntity(
    resolvedCanonicalKey: String = canonicalKey ?: CanonicalUrlNormalizer.canonicalizeUrl(url, baseUrl = ""),
): SavedMangaEntity =
    SavedMangaEntity(
        id = 0,
        api = api,
        language = language,
        url = url,
        imageUrl = imageUrl,
        title = title,
        description = description,
        author = author,
        status = status,
        rating = rating,
        genres = genres,
        savedTimestamp = savedTimestamp,
        lastOpenTimestamp = lastOpenTimestamp,
        isLiked = isLiked,
        isWatchingNow = isWatchingNow,
        canonicalKey = resolvedCanonicalKey,
        coverRef = imageUrl,
    )

internal fun SavedChapterEntity.toBackup(
    resumePage: Int?,
    downloadEntry: String?,
    resolvedUrl: String = url,
): BackupChapter =
    BackupChapter(
        name = name,
        number = number,
        url = resolvedUrl,
        dateEpochDay = date?.toEpochDays()?.toLong(),
        isRead = isRead,
        isBookmarked = isBookmarked,
        lastReadDate = lastReadDate,
        resumePage = resumePage,
        downloadEntry = downloadEntry,
        canonicalKey = canonicalKey.takeIf { it.isNotBlank() },
    )

internal fun BackupChapter.toEntity(
    resolvedCanonicalKey: String = canonicalKey ?: CanonicalUrlNormalizer.canonicalizeUrl(url, baseUrl = ""),
): SavedChapterEntity =
    SavedChapterEntity(
        id = 0,
        mangaId = 0,
        name = name,
        number = number,
        url = url,
        date = dateEpochDay?.let { LocalDate.fromEpochDays(it.toInt()) },
        isDownloaded = false,
        isBookmarked = isBookmarked,
        isRead = isRead,
        isNew = false,
        lastReadPage = 0,
        lastReadDate = lastReadDate,
        localImagePaths = emptyList(),
        fetchedAt = 0,
        canonicalKey = resolvedCanonicalKey,
    )

internal fun HistoryItemD.toBackup(
    resolvedMangaUrl: String = mangaUrl,
    resolvedChapterUrl: String = chapterUrl,
): BackupHistoryItem =
    BackupHistoryItem(
        api = api,
        language = language,
        mangaUrl = resolvedMangaUrl,
        mangaTitle = mangaTitle,
        mangaImageUrl = mangaImageUrl,
        chapterUrl = resolvedChapterUrl,
        chapterTitle = chapterTitle,
        lastReadDateEpochMs = lastReadDate.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
        lastReadPage = lastReadPage,
        totalPages = totalPages,
        canonicalKey = canonicalKey.takeIf { it.isNotBlank() },
    )

internal fun BackupHistoryItem.toEntity(
    resolvedMangaId: Long?,
    resolvedCanonicalKey: String = canonicalKey ?: CanonicalUrlNormalizer.canonicalizeUrl(mangaUrl, baseUrl = ""),
): HistoryItemD =
    HistoryItemD(
        id = 0,
        api = api,
        language = language,
        mangaId = resolvedMangaId ?: 0,
        mangaUrl = mangaUrl,
        mangaTitle = mangaTitle,
        mangaImageUrl = mangaImageUrl,
        chapterUrl = chapterUrl,
        chapterTitle = chapterTitle,
        isDownloaded = false,
        localImagePaths = emptyList(),
        lastReadDate =
            Instant
                .fromEpochMilliseconds(lastReadDateEpochMs)
                .toLocalDateTime(TimeZone.currentSystemDefault()),
        lastReadPage = lastReadPage,
        totalPages = totalPages,
        canonicalKey = resolvedCanonicalKey,
    )
