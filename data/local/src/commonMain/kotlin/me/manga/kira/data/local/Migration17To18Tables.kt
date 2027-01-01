@file:Suppress("TooManyFunctions")

package me.manga.kira.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal data class MangaMergeResult(
    val idRemap: Map<Long, Long>,
    val apiByMangaId: Map<Long, String>,
)

internal data class ChapterMergeResult(
    val idRemap: Map<Long, Long>,
)

internal data class SavedMangaMigrationPlan(
    val merge: MangaMergeResult,
    val rows: List<V17MangaRow>,
)

internal data class SavedChaptersMigrationPlan(
    val merge: ChapterMergeResult,
    val rows: List<V17ChapterRow>,
)

internal data class V17MangaRow(
    val id: Long,
    val api: String,
    val language: String,
    val url: String,
    val imageUrl: String,
    val title: String,
    val description: String,
    val author: String,
    val status: String,
    val rating: String?,
    val genres: String,
    val savedTimestamp: Long,
    val lastOpenTimestamp: Long,
    val isLiked: Long,
    val isWatchingNow: Long,
    val canonicalKey: String,
)

internal data class V17ChapterRow(
    val id: Long,
    val mangaId: Long,
    val name: String,
    val number: String,
    val url: String,
    val date: Long?,
    val isDownloaded: Long,
    val isBookmarked: Long,
    val isRead: Long,
    val isNew: Long,
    val lastReadPage: Long,
    val lastReadDate: Long,
    val localImagePaths: String,
    val fetchedAt: Long,
    val canonicalKey: String,
)

internal fun planSavedMangaMigration(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
): SavedMangaMigrationPlan {
    val rows = readV17MangaRows(connection, dbBaseUrls)
    val idRemap = mutableMapOf<Long, Long>()
    val apiByMangaId = mutableMapOf<Long, String>()
    val mergedRows = mutableListOf<V17MangaRow>()

    rows.groupBy { it.api to it.canonicalKey }.values.forEach { group ->
        val winner =
            group.minWith(
                compareBy<V17MangaRow> {
                    if (Migration17To18Lookup.isCurrentHost(it.url, it.api, dbBaseUrls)) 0 else 1
                }.thenBy { it.id },
            )
        val merged = mergeMangaGroup(winner, group)
        group.forEach { idRemap[it.id] = winner.id }
        apiByMangaId[winner.id] = winner.api
        mergedRows += merged
    }

    return SavedMangaMigrationPlan(
        merge = MangaMergeResult(idRemap = idRemap, apiByMangaId = apiByMangaId),
        rows = mergedRows,
    )
}

private fun readV17MangaRows(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
): List<V17MangaRow> =
    connection
        .prepare(
            """
            SELECT id, api, language, url, imageUrl, title, description, author, status, rating,
                   genres, savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow
            FROM `saved_manga` ORDER BY id ASC
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val id = stmt.getLong(c++)
                    val api = stmt.getText(c++)
                    val language = stmt.getText(c++)
                    val url = stmt.getText(c++)
                    val imageUrl = stmt.getText(c++)
                    val title = stmt.getText(c++)
                    val description = stmt.getText(c++)
                    val author = stmt.getText(c++)
                    val status = stmt.getText(c++)
                    val rating = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val genres = stmt.getText(c++)
                    val savedTimestamp = stmt.getLong(c++)
                    val lastOpenTimestamp = stmt.getLong(c++)
                    val isLiked = stmt.getLong(c++)
                    val isWatchingNow = stmt.getLong(c)
                    add(
                        V17MangaRow(
                            id = id,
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
                            canonicalKey = Migration17To18Lookup.canonicalize(url, api, dbBaseUrls),
                        ),
                    )
                }
            }
        }

private fun mergeMangaGroup(
    winner: V17MangaRow,
    group: List<V17MangaRow>,
): V17MangaRow {
    val minSaved = group.map { it.savedTimestamp }.filter { it > 0L }.minOrNull() ?: winner.savedTimestamp
    val maxOpened = group.maxOf { it.lastOpenTimestamp }
    val liked = if (group.any { it.isLiked != 0L }) 1L else 0L
    val watching = if (group.any { it.isWatchingNow != 0L }) 1L else 0L
    return winner.copy(
        title = winner.title.ifBlank { group.firstOrNull { it.title.isNotBlank() }?.title.orEmpty() },
        imageUrl = winner.imageUrl.ifBlank { group.firstOrNull { it.imageUrl.isNotBlank() }?.imageUrl.orEmpty() },
        description =
            winner.description.ifBlank { group.firstOrNull { it.description.isNotBlank() }?.description.orEmpty() },
        author = winner.author.ifBlank { group.firstOrNull { it.author.isNotBlank() }?.author.orEmpty() },
        status = winner.status.ifBlank { group.firstOrNull { it.status.isNotBlank() }?.status.orEmpty() },
        rating = winner.rating ?: group.firstNotNullOfOrNull { it.rating },
        genres =
            winner.genres.takeIf { it != "[]" && it.isNotBlank() }
                ?: group.firstOrNull { it.genres != "[]" && it.genres.isNotBlank() }?.genres
                ?: "[]",
        savedTimestamp = minSaved,
        lastOpenTimestamp = maxOpened,
        isLiked = liked,
        isWatchingNow = watching,
    )
}

internal fun createAndPopulateSavedMangaV18(
    connection: SQLiteConnection,
    rows: List<V17MangaRow>,
) {
    connection.execSQL(CREATE_SAVED_MANGA_V18_SQL)
    insertSavedMangaRowsV18(connection, rows)
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_saved_manga_api_canonicalKey` " +
            "ON `saved_manga` (`api`, `canonicalKey`)",
    )
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_saved_manga_storageUuid` ON `saved_manga` (`storageUuid`)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_saved_manga_isInLibrary_lastOpenTimestamp` " +
            "ON `saved_manga` (`isInLibrary` ASC, `lastOpenTimestamp` DESC)",
    )
}

private fun insertSavedMangaRowsV18(
    connection: SQLiteConnection,
    rows: List<V17MangaRow>,
) {
    connection
        .prepare(
            """
            INSERT INTO `saved_manga` (
                id, api, language, url, imageUrl, title, description, author, status, rating,
                genres, savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow,
                canonicalKey, storageUuid, coverRef, isInLibrary
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
            """.trimIndent(),
        ).use { stmt ->
            for (row in rows) {
                var c = 1
                stmt.bindLong(c++, row.id)
                stmt.bindText(c++, row.api)
                stmt.bindText(c++, row.language)
                stmt.bindText(c++, row.url)
                stmt.bindText(c++, row.imageUrl)
                stmt.bindText(c++, row.title)
                stmt.bindText(c++, row.description)
                stmt.bindText(c++, row.author)
                stmt.bindText(c++, row.status)
                stmt.bindNullableText(c++, row.rating)
                stmt.bindText(c++, row.genres)
                stmt.bindLong(c++, row.savedTimestamp)
                stmt.bindLong(c++, row.lastOpenTimestamp)
                stmt.bindLong(c++, row.isLiked)
                stmt.bindLong(c++, row.isWatchingNow)
                stmt.bindText(c++, row.canonicalKey)
                stmt.bindText(c++, Migration17To18Lookup.deterministicStorageUuid(row.id, row.api, row.canonicalKey))
                stmt.bindText(c, row.imageUrl)
                stmt.step()
                stmt.reset()
            }
        }
}

private val CREATE_SAVED_MANGA_V18_SQL =
    """
    CREATE TABLE `saved_manga` (
        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        `api` TEXT NOT NULL,
        `language` TEXT NOT NULL,
        `url` TEXT NOT NULL,
        `imageUrl` TEXT NOT NULL,
        `title` TEXT NOT NULL,
        `description` TEXT NOT NULL,
        `author` TEXT NOT NULL DEFAULT '',
        `status` TEXT NOT NULL,
        `rating` TEXT,
        `genres` TEXT NOT NULL,
        `savedTimestamp` INTEGER NOT NULL,
        `lastOpenTimestamp` INTEGER NOT NULL,
        `isLiked` INTEGER NOT NULL,
        `isWatchingNow` INTEGER NOT NULL,
        `canonicalKey` TEXT NOT NULL DEFAULT '',
        `storageUuid` TEXT NOT NULL DEFAULT '',
        `coverRef` TEXT NOT NULL DEFAULT '',
        `isInLibrary` INTEGER NOT NULL DEFAULT 1
    )
    """.trimIndent()

internal fun planSavedChaptersMigration(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
    mangaMerge: MangaMergeResult,
): SavedChaptersMigrationPlan {
    val artifactChapterIds = readArtifactChapterIds(connection)
    val rows = readV17ChapterRows(connection, dbBaseUrls, mangaMerge)
    val idRemap = mutableMapOf<Long, Long>()
    val mergedRows = mutableListOf<V17ChapterRow>()

    rows.groupBy { it.mangaId to it.canonicalKey }.values.forEach { group ->
        val winner = selectWinningChapter(group, artifactChapterIds, mangaMerge.apiByMangaId, dbBaseUrls)
        val merged = mergeChapterGroup(winner, group)
        group.forEach { idRemap[it.id] = winner.id }
        mergedRows += merged
    }

    return SavedChaptersMigrationPlan(
        merge = ChapterMergeResult(idRemap = idRemap),
        rows = mergedRows,
    )
}

private fun readArtifactChapterIds(connection: SQLiteConnection): Set<Long> =
    connection.prepare("SELECT `chapterId` FROM `chapter_artifacts`").use { stmt ->
        buildSet {
            while (stmt.step()) add(stmt.getLong(0))
        }
    }

private fun readV17ChapterRows(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
    mangaMerge: MangaMergeResult,
): List<V17ChapterRow> =
    connection
        .prepare(
            """
            SELECT id, mangaId, name, number, url, date, isDownloaded, isBookmarked, isRead,
                   isNew, lastReadPage, lastReadDate, localImagePaths, fetchedAt
            FROM `saved_chapters` ORDER BY id ASC
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val id = stmt.getLong(c++)
                    val originalMangaId = stmt.getLong(c++)
                    val targetMangaId = mangaMerge.idRemap[originalMangaId] ?: continue
                    val api = mangaMerge.apiByMangaId[targetMangaId].orEmpty()
                    val name = stmt.getText(c++)
                    val number = stmt.getText(c++)
                    val url = stmt.getText(c++)
                    val date = if (stmt.isNull(c)) null else stmt.getLong(c)
                    c++
                    val isDownloaded = stmt.getLong(c++)
                    val isBookmarked = stmt.getLong(c++)
                    val isRead = stmt.getLong(c++)
                    val isNew = stmt.getLong(c++)
                    val lastReadPage = stmt.getLong(c++)
                    val lastReadDate = stmt.getLong(c++)
                    val paths = normalizeLocalPathsJson(stmt.getText(c++))
                    val fetchedAt = stmt.getLong(c)
                    add(
                        V17ChapterRow(
                            id = id,
                            mangaId = targetMangaId,
                            name = name,
                            number = number,
                            url = url,
                            date = date,
                            isDownloaded = isDownloaded,
                            isBookmarked = isBookmarked,
                            isRead = isRead,
                            isNew = isNew,
                            lastReadPage = lastReadPage,
                            lastReadDate = lastReadDate,
                            localImagePaths = paths,
                            fetchedAt = fetchedAt,
                            canonicalKey = Migration17To18Lookup.canonicalize(url, api, dbBaseUrls),
                        ),
                    )
                }
            }
        }

private fun selectWinningChapter(
    group: List<V17ChapterRow>,
    artifactChapterIds: Set<Long>,
    apiByMangaId: Map<Long, String>,
    dbBaseUrls: Map<String, String>,
): V17ChapterRow =
    group.minWith(
        compareBy<V17ChapterRow> { if (it.isDownloaded != 0L) 0 else 1 }
            .thenBy { if (it.id in artifactChapterIds) 0 else 1 }
            .thenBy {
                val api = apiByMangaId[it.mangaId].orEmpty()
                if (Migration17To18Lookup.isCurrentHost(it.url, api, dbBaseUrls)) 0 else 1
            }.thenBy { it.id },
    )

private fun mergeChapterGroup(
    winner: V17ChapterRow,
    group: List<V17ChapterRow>,
): V17ChapterRow {
    val downloaded =
        group.firstOrNull {
            it.isDownloaded != 0L && it.localImagePaths != "[]" && it.localImagePaths.isNotBlank()
        }
    return winner.copy(
        isDownloaded = if (group.any { it.isDownloaded != 0L }) 1L else 0L,
        localImagePaths = downloaded?.localImagePaths ?: winner.localImagePaths,
        isBookmarked = if (group.any { it.isBookmarked != 0L }) 1L else 0L,
        isRead = if (group.any { it.isRead != 0L }) 1L else 0L,
        isNew = if (group.all { it.isNew != 0L }) 1L else 0L,
        lastReadPage = group.maxOf { it.lastReadPage },
        lastReadDate = group.maxOf { it.lastReadDate },
        fetchedAt = group.maxOf { it.fetchedAt },
    )
}

internal fun createAndPopulateSavedChaptersV18(
    connection: SQLiteConnection,
    rows: List<V17ChapterRow>,
) {
    connection.execSQL(CREATE_SAVED_CHAPTERS_V18_SQL)
    insertSavedChapterRowsV18(connection, rows)
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_saved_chapters_mangaId_canonicalKey` " +
            "ON `saved_chapters` (`mangaId`, `canonicalKey`)",
    )
}

private fun insertSavedChapterRowsV18(
    connection: SQLiteConnection,
    rows: List<V17ChapterRow>,
) {
    connection
        .prepare(
            """
            INSERT INTO `saved_chapters` (
                id, mangaId, name, number, url, date, isDownloaded, isBookmarked, isRead,
                isNew, lastReadPage, lastReadDate, localImagePaths, fetchedAt, canonicalKey
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            for (row in rows) {
                var c = 1
                stmt.bindLong(c++, row.id)
                stmt.bindLong(c++, row.mangaId)
                stmt.bindText(c++, row.name)
                stmt.bindText(c++, row.number)
                stmt.bindText(c++, row.url)
                stmt.bindNullableLong(c++, row.date)
                stmt.bindLong(c++, row.isDownloaded)
                stmt.bindLong(c++, row.isBookmarked)
                stmt.bindLong(c++, row.isRead)
                stmt.bindLong(c++, row.isNew)
                stmt.bindLong(c++, row.lastReadPage)
                stmt.bindLong(c++, row.lastReadDate)
                stmt.bindText(c++, row.localImagePaths)
                stmt.bindLong(c++, row.fetchedAt)
                stmt.bindText(c, row.canonicalKey)
                stmt.step()
                stmt.reset()
            }
        }
}

private val CREATE_SAVED_CHAPTERS_V18_SQL =
    """
    CREATE TABLE `saved_chapters` (
        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        `mangaId` INTEGER NOT NULL,
        `name` TEXT NOT NULL,
        `number` TEXT NOT NULL,
        `url` TEXT NOT NULL,
        `date` INTEGER,
        `isDownloaded` INTEGER NOT NULL,
        `isBookmarked` INTEGER NOT NULL,
        `isRead` INTEGER NOT NULL,
        `isNew` INTEGER NOT NULL,
        `lastReadPage` INTEGER NOT NULL,
        `lastReadDate` INTEGER NOT NULL,
        `localImagePaths` TEXT NOT NULL,
        `fetchedAt` INTEGER NOT NULL,
        `canonicalKey` TEXT NOT NULL DEFAULT '',
        FOREIGN KEY(`mangaId`) REFERENCES `saved_manga`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
    )
    """.trimIndent()
