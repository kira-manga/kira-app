@file:Suppress("TooManyFunctions")

package me.manga.kira.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal data class V17DownloadRow(
    val id: Long,
    val number: String,
    val chapterId: Long,
    val mangaId: Long,
    val api: String,
    val mangaTitle: String?,
    val url: String,
    val state: String,
    val progress: Long,
    val errorMsg: String?,
    val sizeBytes: Long,
)

internal data class V17ArtifactRow(
    val chapterId: Long,
    val mangaId: Long,
    val chapterUrl: String,
    val token: String?,
    val operation: String?,
    val retiring: Long,
    val downloadId: Long?,
    val pendingRelativePath: String?,
    val pendingSizeBytes: Long?,
    val ownsPendingPath: Long,
    val committedToken: String?,
    val committedRelativePath: String?,
    val retiredRelativePath: String?,
    val conversionSourceRoster: String?,
)

internal data class V17NotificationRow(
    val id: Long,
    val api: String,
    val language: String,
    val mangaId: Long,
    val mangaTitle: String,
    val mangaImageUrl: String,
    val mangaUrl: String,
    val chapterId: Long,
    val chapterNumber: String,
    val chapterUrl: String,
    val notificationDate: Long,
    val isRead: Long,
    val isDownloaded: Long,
    val localImagePaths: String,
)

private data class V17ReaderWorkRow(
    val workId: Long,
    val api: String,
    val workUrl: String,
    val workGeneration: Long,
    val canonicalKey: String,
)

private data class V17ReaderChapterRow(
    val chapterId: Long,
    val workId: Long,
    val chapterUrl: String,
    val chapterGeneration: Long,
    val pageIndex: Long?,
    val canonicalKey: String,
)

private data class V17HistoryRow(
    val id: Long,
    val api: String,
    val language: String,
    val mangaId: Long,
    val mangaUrl: String,
    val mangaTitle: String,
    val mangaImageUrl: String,
    val chapterUrl: String,
    val chapterTitle: String,
    val isDownloaded: Long,
    val localImagePaths: String,
    val lastReadDate: Long,
    val lastReadPage: Long,
    val totalPages: Long,
    val canonicalKey: String,
)

internal fun planChapterDownloadsMigration(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17DownloadRow> {
    val rows = readDownloads(connection, mangaRemap, chapterRemap)
    return rows.groupBy { it.chapterId }.values.map { group ->
        group.minWith(
            compareBy<V17DownloadRow> { downloadStatePriority(it.state) }
                .thenByDescending { it.id },
        )
    }
}

private fun readDownloads(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17DownloadRow> =
    connection
        .prepare(
            """
            SELECT id, number, chapterId, mangaId, api, mangaTitle, url, state, progress, errorMsg, sizeBytes
            FROM `chapter_downloads` ORDER BY id ASC
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val id = stmt.getLong(c++)
                    val number = stmt.getText(c++)
                    val origChapterId = stmt.getLong(c++)
                    val origMangaId = stmt.getLong(c++)
                    val targetMangaId = mangaRemap[origMangaId] ?: continue
                    val targetChapterId = chapterRemap[origChapterId] ?: origChapterId
                    val api = stmt.getText(c++)
                    val mangaTitle = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val url = stmt.getText(c++)
                    val state = stmt.getText(c++)
                    val progress = stmt.getLong(c++)
                    val errorMsg = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val sizeBytes = stmt.getLong(c)
                    add(
                        V17DownloadRow(
                            id = id,
                            number = number,
                            chapterId = targetChapterId,
                            mangaId = targetMangaId,
                            api = api,
                            mangaTitle = mangaTitle,
                            url = url,
                            state = state,
                            progress = progress,
                            errorMsg = errorMsg,
                            sizeBytes = sizeBytes,
                        ),
                    )
                }
            }
        }

private fun downloadStatePriority(state: String): Int =
    when (state) {
        "SUCCESS" -> 0
        "RUNNING", "COMPRESSING", "DOWNLOADED", "QUEUED" -> 1
        else -> 2
    }

internal fun createAndPopulateDownloadsV18(
    connection: SQLiteConnection,
    rows: List<V17DownloadRow>,
) {
    connection.execSQL(
        """
        CREATE TABLE `chapter_downloads` (
            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `number` TEXT NOT NULL,
            `chapterId` INTEGER NOT NULL,
            `mangaId` INTEGER NOT NULL,
            `api` TEXT NOT NULL,
            `mangaTitle` TEXT,
            `url` TEXT NOT NULL,
            `state` TEXT NOT NULL,
            `progress` INTEGER NOT NULL,
            `errorMsg` TEXT,
            `sizeBytes` INTEGER NOT NULL,
            FOREIGN KEY(`mangaId`) REFERENCES `saved_manga`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
        )
        """.trimIndent(),
    )
    connection
        .prepare(
            """
            INSERT INTO `chapter_downloads`
                (id, number, chapterId, mangaId, api, mangaTitle, url, state, progress, errorMsg, sizeBytes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            for (row in rows) {
                var c = 1
                stmt.bindLong(c++, row.id)
                stmt.bindText(c++, row.number)
                stmt.bindLong(c++, row.chapterId)
                stmt.bindLong(c++, row.mangaId)
                stmt.bindText(c++, row.api)
                stmt.bindNullableText(c++, row.mangaTitle)
                stmt.bindText(c++, row.url)
                stmt.bindText(c++, row.state)
                stmt.bindLong(c++, row.progress)
                stmt.bindNullableText(c++, row.errorMsg)
                stmt.bindLong(c, row.sizeBytes)
                stmt.step()
                stmt.reset()
            }
        }
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_chapter_downloads_chapterId` ON `chapter_downloads` (`chapterId`)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_chapter_downloads_mangaId` ON `chapter_downloads` (`mangaId`)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_chapter_downloads_state_id` ON `chapter_downloads` (`state`, `id`)",
    )
}

internal fun planChapterArtifactsMigration(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17ArtifactRow> {
    val rows = readArtifacts(connection, mangaRemap, chapterRemap)
    return rows.groupBy { it.chapterId }.values.map { group ->
        group.minWith(
            compareBy<V17ArtifactRow> { if (it.committedRelativePath != null) 0 else 1 }
                .thenBy { if (it.token != null) 0 else 1 },
        )
    }
}

internal fun rewriteChapterArtifacts(
    connection: SQLiteConnection,
    deduplicated: List<V17ArtifactRow>,
) {
    connection.execSQL("DELETE FROM `chapter_artifacts`")
    connection
        .prepare(
            """
            INSERT INTO `chapter_artifacts` (
                chapterId, mangaId, chapterUrl, token, operation, retiring, downloadId,
                pendingRelativePath, pendingSizeBytes, ownsPendingPath, committedToken,
                committedRelativePath, retiredRelativePath, conversionSourceRoster
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            for (row in deduplicated) {
                var c = 1
                stmt.bindLong(c++, row.chapterId)
                stmt.bindLong(c++, row.mangaId)
                stmt.bindText(c++, row.chapterUrl)
                stmt.bindNullableText(c++, row.token)
                stmt.bindNullableText(c++, row.operation)
                stmt.bindLong(c++, row.retiring)
                stmt.bindNullableLong(c++, row.downloadId)
                stmt.bindNullableText(c++, row.pendingRelativePath)
                stmt.bindNullableLong(c++, row.pendingSizeBytes)
                stmt.bindLong(c++, row.ownsPendingPath)
                stmt.bindNullableText(c++, row.committedToken)
                stmt.bindNullableText(c++, row.committedRelativePath)
                stmt.bindNullableText(c++, row.retiredRelativePath)
                stmt.bindNullableText(c, row.conversionSourceRoster)
                stmt.step()
                stmt.reset()
            }
        }
}

private fun readArtifacts(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17ArtifactRow> =
    connection
        .prepare(
            """
            SELECT chapterId, mangaId, chapterUrl, token, operation, retiring, downloadId,
                   pendingRelativePath, pendingSizeBytes, ownsPendingPath, committedToken,
                   committedRelativePath, retiredRelativePath, conversionSourceRoster
            FROM `chapter_artifacts`
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val origChapter = stmt.getLong(c++)
                    val origManga = stmt.getLong(c++)
                    val url = stmt.getText(c++)
                    val token = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val op = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val retiring = stmt.getLong(c++)
                    val dlId = if (stmt.isNull(c)) null else stmt.getLong(c)
                    c++
                    val pendingRel = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val pendingSize = if (stmt.isNull(c)) null else stmt.getLong(c)
                    c++
                    val ownsPending = stmt.getLong(c++)
                    val committedTok = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val committedRel = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val retiredRel = if (stmt.isNull(c)) null else stmt.getText(c)
                    c++
                    val roster = if (stmt.isNull(c)) null else stmt.getText(c)
                    add(
                        V17ArtifactRow(
                            chapterId = chapterRemap[origChapter] ?: origChapter,
                            mangaId = mangaRemap[origManga] ?: origManga,
                            chapterUrl = url,
                            token = token,
                            operation = op,
                            retiring = retiring,
                            downloadId = dlId,
                            pendingRelativePath = pendingRel,
                            pendingSizeBytes = pendingSize,
                            ownsPendingPath = ownsPending,
                            committedToken = committedTok,
                            committedRelativePath = committedRel,
                            retiredRelativePath = retiredRel,
                            conversionSourceRoster = roster,
                        ),
                    )
                }
            }
        }

internal fun planNotificationsMigration(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17NotificationRow> {
    val rows = readNotifications(connection, mangaRemap, chapterRemap)
    return rows.groupBy { it.chapterId }.values.map { group ->
        val winner = group.maxBy { it.notificationDate }
        val isDownloaded = group.any { it.isDownloaded != 0L }
        val downloadedPaths =
            group
                .firstOrNull { it.isDownloaded != 0L && it.localImagePaths != "[]" && it.localImagePaths.isNotBlank() }
                ?.localImagePaths
        winner.copy(
            isRead = if (group.any { it.isRead != 0L }) 1L else 0L,
            isDownloaded = if (isDownloaded) 1L else 0L,
            localImagePaths = if (isDownloaded && downloadedPaths != null) downloadedPaths else winner.localImagePaths,
        )
    }
}

internal fun rewriteNotifications(
    connection: SQLiteConnection,
    deduplicated: List<V17NotificationRow>,
) {
    connection.execSQL("DELETE FROM `notifications`")
    connection
        .prepare(
            """
            INSERT INTO `notifications` (
                id, api, language, mangaId, mangaTitle, mangaImageUrl, mangaUrl,
                chapterId, chapterNumber, chapterUrl, notificationDate, isRead,
                isDownloaded, localImagePaths
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            for (row in deduplicated) {
                var c = 1
                stmt.bindLong(c++, row.id)
                stmt.bindText(c++, row.api)
                stmt.bindText(c++, row.language)
                stmt.bindLong(c++, row.mangaId)
                stmt.bindText(c++, row.mangaTitle)
                stmt.bindText(c++, row.mangaImageUrl)
                stmt.bindText(c++, row.mangaUrl)
                stmt.bindLong(c++, row.chapterId)
                stmt.bindText(c++, row.chapterNumber)
                stmt.bindText(c++, row.chapterUrl)
                stmt.bindLong(c++, row.notificationDate)
                stmt.bindLong(c++, row.isRead)
                stmt.bindLong(c++, row.isDownloaded)
                stmt.bindText(c, row.localImagePaths)
                stmt.step()
                stmt.reset()
            }
        }
}

private fun readNotifications(
    connection: SQLiteConnection,
    mangaRemap: Map<Long, Long>,
    chapterRemap: Map<Long, Long>,
): List<V17NotificationRow> =
    connection
        .prepare(
            """
            SELECT id, api, language, mangaId, mangaTitle, mangaImageUrl, mangaUrl,
                   chapterId, chapterNumber, chapterUrl, notificationDate, isRead,
                   isDownloaded, localImagePaths
            FROM `notifications` ORDER BY id ASC
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val id = stmt.getLong(c++)
                    val api = stmt.getText(c++)
                    val language = stmt.getText(c++)
                    val origManga = stmt.getLong(c++)
                    val mangaTitle = stmt.getText(c++)
                    val mangaImageUrl = stmt.getText(c++)
                    val mangaUrl = stmt.getText(c++)
                    val origChapter = stmt.getLong(c++)
                    val chapterNumber = stmt.getText(c++)
                    val chapterUrl = stmt.getText(c++)
                    val notifDate = stmt.getLong(c++)
                    val isRead = stmt.getLong(c++)
                    val isDownloaded = stmt.getLong(c++)
                    val paths = normalizeLocalPathsJson(stmt.getText(c))
                    add(
                        V17NotificationRow(
                            id = id,
                            api = api,
                            language = language,
                            mangaId = mangaRemap[origManga] ?: origManga,
                            mangaTitle = mangaTitle,
                            mangaImageUrl = mangaImageUrl,
                            mangaUrl = mangaUrl,
                            chapterId = chapterRemap[origChapter] ?: origChapter,
                            chapterNumber = chapterNumber,
                            chapterUrl = chapterUrl,
                            notificationDate = notifDate,
                            isRead = isRead,
                            isDownloaded = isDownloaded,
                            localImagePaths = paths,
                        ),
                    )
                }
            }
        }

internal fun migrateReaderProgress(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
) {
    val works = readReaderWorks(connection, dbBaseUrls)
    val workIdRemap = mutableMapOf<Long, Long>()
    val apiByWorkId = mutableMapOf<Long, String>()
    val mergedWorks =
        works.groupBy { it.api to it.canonicalKey }.values.map { group ->
            val winner = group.minBy { it.workId }
            val merged = winner.copy(workGeneration = group.maxOf { it.workGeneration })
            group.forEach { workIdRemap[it.workId] = winner.workId }
            apiByWorkId[winner.workId] = winner.api
            merged
        }
    val chapters = readReaderChapters(connection, dbBaseUrls, workIdRemap, apiByWorkId)
    val mergedChapters =
        chapters.groupBy { it.workId to it.canonicalKey }.values.map { group ->
            val winner = group.minBy { it.chapterId }
            val maxGen = group.maxOf { it.chapterGeneration }
            val maxPage = group.filter { it.chapterGeneration == maxGen }.mapNotNull { it.pageIndex }.maxOrNull()
            winner.copy(chapterGeneration = maxGen, pageIndex = maxPage)
        }
    rebuildReaderTables(connection, mergedWorks, mergedChapters)
    ReaderProgressConstraints.install(connection)
}

private fun readReaderWorks(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
): List<V17ReaderWorkRow> =
    connection
        .prepare("SELECT workId, api, workUrl, workGeneration FROM `reader_work_state` ORDER BY workId ASC")
        .use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val workId = stmt.getLong(c++)
                    val api = stmt.getText(c++)
                    val workUrl = stmt.getText(c++)
                    val gen = stmt.getLong(c)
                    add(
                        V17ReaderWorkRow(
                            workId = workId,
                            api = api,
                            workUrl = workUrl,
                            workGeneration = gen,
                            canonicalKey = Migration17To18Lookup.canonicalize(workUrl, api, dbBaseUrls),
                        ),
                    )
                }
            }
        }

private fun readReaderChapters(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
    workIdRemap: Map<Long, Long>,
    apiByWorkId: Map<Long, String>,
): List<V17ReaderChapterRow> =
    connection
        .prepare(
            "SELECT chapterId, workId, chapterUrl, chapterGeneration, pageIndex " +
                "FROM `reader_chapter_state` ORDER BY chapterId ASC",
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val chapterId = stmt.getLong(c++)
                    val origWorkId = stmt.getLong(c++)
                    val targetWorkId = workIdRemap[origWorkId] ?: continue
                    val api = apiByWorkId[targetWorkId].orEmpty()
                    val chapterUrl = stmt.getText(c++)
                    val gen = stmt.getLong(c++)
                    val pageIndex = if (stmt.isNull(c)) null else stmt.getLong(c)
                    add(
                        V17ReaderChapterRow(
                            chapterId = chapterId,
                            workId = targetWorkId,
                            chapterUrl = chapterUrl,
                            chapterGeneration = gen,
                            pageIndex = pageIndex,
                            canonicalKey = Migration17To18Lookup.canonicalize(chapterUrl, api, dbBaseUrls),
                        ),
                    )
                }
            }
        }

private fun rebuildReaderTables(
    connection: SQLiteConnection,
    works: List<V17ReaderWorkRow>,
    chapters: List<V17ReaderChapterRow>,
) {
    connection.execSQL("DROP TABLE IF EXISTS `reader_legacy_cleanup`")
    connection.execSQL("DROP TABLE `reader_chapter_state`")
    connection.execSQL("DROP TABLE `reader_work_state`")
    connection.execSQL(CREATE_READER_WORK_V18_SQL)
    insertReaderWorkRowsV18(connection, works)
    connection.execSQL(CREATE_READER_CHAPTER_V18_SQL)
    insertReaderChapterRowsV18(connection, chapters)
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_reader_work_state_api_canonicalKey` " +
            "ON `reader_work_state` (`api`, `canonicalKey`)",
    )
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_reader_chapter_state_workId_canonicalKey` " +
            "ON `reader_chapter_state` (`workId`, `canonicalKey`)",
    )
}

private fun insertReaderWorkRowsV18(
    connection: SQLiteConnection,
    works: List<V17ReaderWorkRow>,
) {
    connection
        .prepare(
            "INSERT INTO `reader_work_state` (workId, api, workUrl, workGeneration, canonicalKey) " +
                "VALUES (?, ?, ?, ?, ?)",
        ).use { stmt ->
            for (row in works) {
                var c = 1
                stmt.bindLong(c++, row.workId)
                stmt.bindText(c++, row.api)
                stmt.bindText(c++, row.workUrl)
                stmt.bindLong(c++, row.workGeneration)
                stmt.bindText(c, row.canonicalKey)
                stmt.step()
                stmt.reset()
            }
        }
}

private fun insertReaderChapterRowsV18(
    connection: SQLiteConnection,
    chapters: List<V17ReaderChapterRow>,
) {
    connection
        .prepare(
            "INSERT INTO `reader_chapter_state` " +
                "(chapterId, workId, chapterUrl, chapterGeneration, pageIndex, canonicalKey) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
        ).use { stmt ->
            for (row in chapters) {
                var c = 1
                stmt.bindLong(c++, row.chapterId)
                stmt.bindLong(c++, row.workId)
                stmt.bindText(c++, row.chapterUrl)
                stmt.bindLong(c++, row.chapterGeneration)
                stmt.bindNullableLong(c++, row.pageIndex)
                stmt.bindText(c, row.canonicalKey)
                stmt.step()
                stmt.reset()
            }
        }
}

private val CREATE_READER_WORK_V18_SQL =
    """
    CREATE TABLE `reader_work_state` (
        `workId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        `api` TEXT NOT NULL,
        `workUrl` TEXT NOT NULL,
        `workGeneration` INTEGER NOT NULL DEFAULT 0,
        `canonicalKey` TEXT NOT NULL DEFAULT ''
    )
    """.trimIndent()

private val CREATE_READER_CHAPTER_V18_SQL =
    """
    CREATE TABLE `reader_chapter_state` (
        `chapterId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        `workId` INTEGER NOT NULL,
        `chapterUrl` TEXT NOT NULL,
        `chapterGeneration` INTEGER NOT NULL DEFAULT 0,
        `pageIndex` INTEGER,
        `canonicalKey` TEXT NOT NULL DEFAULT '',
        FOREIGN KEY(`workId`) REFERENCES `reader_work_state`(`workId`) ON UPDATE NO ACTION ON DELETE CASCADE
    )
    """.trimIndent()

internal fun migrateHistoryItems(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
    mangaRemap: Map<Long, Long>,
) {
    val rows = readHistoryRows(connection, dbBaseUrls, mangaRemap)
    val deduplicated =
        rows.groupBy { it.api to it.canonicalKey }.values.map { group ->
            val winner = group.maxWith(compareBy<V17HistoryRow> { it.lastReadDate }.thenBy { it.id })
            val bestMangaId = winner.mangaId.takeIf { it > 0L } ?: group.firstOrNull { it.mangaId > 0L }?.mangaId ?: 0L
            winner.copy(mangaId = bestMangaId)
        }
    rebuildHistoryTable(connection, deduplicated)
}

private fun readHistoryRows(
    connection: SQLiteConnection,
    dbBaseUrls: Map<String, String>,
    mangaRemap: Map<Long, Long>,
): List<V17HistoryRow> =
    connection
        .prepare(
            """
            SELECT id, api, language, mangaId, mangaUrl, mangaTitle, mangaImageUrl,
                   chapterUrl, chapterTitle, isDownloaded, localImagePaths,
                   lastReadDate, lastReadPage, totalPages
            FROM `history_items` ORDER BY id ASC
            """.trimIndent(),
        ).use { stmt ->
            buildList {
                while (stmt.step()) {
                    var c = 0
                    val id = stmt.getLong(c++)
                    val api = stmt.getText(c++)
                    val language = stmt.getText(c++)
                    val origMangaId = stmt.getLong(c++)
                    val remappedMangaId = if (origMangaId == 0L) 0L else (mangaRemap[origMangaId] ?: origMangaId)
                    val mangaUrl = stmt.getText(c++)
                    val mangaTitle = stmt.getText(c++)
                    val mangaImageUrl = stmt.getText(c++)
                    val chapterUrl = stmt.getText(c++)
                    val chapterTitle = stmt.getText(c++)
                    val isDownloaded = stmt.getLong(c++)
                    val paths = normalizeLocalPathsJson(stmt.getText(c++))
                    val lastReadDate = stmt.getLong(c++)
                    val lastReadPage = stmt.getLong(c++)
                    val totalPages = stmt.getLong(c)
                    add(
                        V17HistoryRow(
                            id = id,
                            api = api,
                            language = language,
                            mangaId = remappedMangaId,
                            mangaUrl = mangaUrl,
                            mangaTitle = mangaTitle,
                            mangaImageUrl = mangaImageUrl,
                            chapterUrl = chapterUrl,
                            chapterTitle = chapterTitle,
                            isDownloaded = isDownloaded,
                            localImagePaths = paths,
                            lastReadDate = lastReadDate,
                            lastReadPage = lastReadPage,
                            totalPages = totalPages,
                            canonicalKey = Migration17To18Lookup.canonicalize(mangaUrl, api, dbBaseUrls),
                        ),
                    )
                }
            }
        }

private fun rebuildHistoryTable(
    connection: SQLiteConnection,
    rows: List<V17HistoryRow>,
) {
    connection.execSQL(CREATE_HISTORY_V18_SQL)
    insertHistoryRowsV18(connection, rows)
    connection.execSQL("DROP TABLE `history_items`")
    connection.execSQL("ALTER TABLE `history_items_v18` RENAME TO `history_items`")
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_history_items_api_canonicalKey` " +
            "ON `history_items` (`api`, `canonicalKey`)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_history_items_lastReadDate` ON `history_items` (`lastReadDate` DESC)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_history_items_mangaId` ON `history_items` (`mangaId`)",
    )
}

private fun insertHistoryRowsV18(
    connection: SQLiteConnection,
    rows: List<V17HistoryRow>,
) {
    connection
        .prepare(
            """
            INSERT INTO `history_items_v18` (
                id, api, language, mangaId, mangaUrl, mangaTitle, mangaImageUrl,
                chapterUrl, chapterTitle, isDownloaded, localImagePaths,
                lastReadDate, lastReadPage, totalPages, canonicalKey
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            for (row in rows) {
                var c = 1
                stmt.bindLong(c++, row.id)
                stmt.bindText(c++, row.api)
                stmt.bindText(c++, row.language)
                stmt.bindLong(c++, row.mangaId)
                stmt.bindText(c++, row.mangaUrl)
                stmt.bindText(c++, row.mangaTitle)
                stmt.bindText(c++, row.mangaImageUrl)
                stmt.bindText(c++, row.chapterUrl)
                stmt.bindText(c++, row.chapterTitle)
                stmt.bindLong(c++, row.isDownloaded)
                stmt.bindText(c++, row.localImagePaths)
                stmt.bindLong(c++, row.lastReadDate)
                stmt.bindLong(c++, row.lastReadPage)
                stmt.bindLong(c++, row.totalPages)
                stmt.bindText(c, row.canonicalKey)
                stmt.step()
                stmt.reset()
            }
        }
}

private val CREATE_HISTORY_V18_SQL =
    """
    CREATE TABLE `history_items_v18` (
        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
        `api` TEXT NOT NULL,
        `language` TEXT NOT NULL,
        `mangaId` INTEGER NOT NULL,
        `mangaUrl` TEXT NOT NULL,
        `mangaTitle` TEXT NOT NULL,
        `mangaImageUrl` TEXT NOT NULL,
        `chapterUrl` TEXT NOT NULL,
        `chapterTitle` TEXT NOT NULL,
        `isDownloaded` INTEGER NOT NULL,
        `localImagePaths` TEXT NOT NULL,
        `lastReadDate` INTEGER NOT NULL,
        `lastReadPage` INTEGER NOT NULL,
        `totalPages` INTEGER NOT NULL,
        `canonicalKey` TEXT NOT NULL DEFAULT ''
    )
    """.trimIndent()
