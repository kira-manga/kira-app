@file:Suppress("MagicNumber")

package me.manga.kira.data.local

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies `MIGRATION_17_18` edge cases in `:data:local` with `PRAGMA foreign_keys = ON`:
 * - Relative offline path normalization prefers `manga/` and `downloads/` subpaths even when an
 *   ancestor directory is named `files` or `Documents`, while preserving unresolvable legacy paths.
 * - Notification deduplication copies `localImagePaths` from the downloaded duplicate.
 */
class Migration17To18Test {
    @Test
    fun normalizeRelativeOfflinePathHandlesNestedFilesDirAndPreservesUnresolvableLegacyPaths() {
        assertEquals(
            "manga/7/chapter_11/chapter_11.cbz",
            Migration17To18Lookup.normalizeRelativeOfflinePath(
                "/home/user/files/Documents/app/files/manga/7/chapter_11/chapter_11.cbz",
            ),
        )
        assertEquals(
            "downloads/staging/11/page_01.jpg",
            Migration17To18Lookup.normalizeRelativeOfflinePath(
                "/var/files/container/downloads/staging/11/page_01.jpg",
            ),
        )
        assertEquals(
            "custom/item.cbz",
            Migration17To18Lookup.normalizeRelativeOfflinePath(
                "/mnt/files/app/files/custom/item.cbz",
            ),
        )
        assertEquals(
            "/old-container/chapter_11.cbz",
            Migration17To18Lookup.normalizeRelativeOfflinePath("/old-container/chapter_11.cbz"),
        )
    }

    @Test
    fun migratesExportedV17WithForeignKeysEnabledAndCopiesNotificationLocalImagePaths() =
        runBlocking {
            val root = Files.createTempDirectory("kira-local-mig-17-18-")
            val dbPath = root.resolve("v17.db")
            try {
                createExportedV17(dbPath)
                val db =
                    Room
                        .databaseBuilder<MangaDatabase>(dbPath.toString())
                        .addMigrations(MIGRATION_17_18, MIGRATION_18_19)
                        .addCallback(ReaderProgressConstraints)
                        .addCallback(SourcesOriginConstraints)
                        .setDriver(ForeignKeysDriver(BundledSQLiteDriver()))
                        .setQueryCoroutineContext(Dispatchers.IO)
                        .build()
                try {
                    val merged = db.mangaDao().getMangaByApi("Team X").single()
                    assertEquals("/series/alpha", merged.canonicalKey)

                    val notifications = db.notificationDao().getAllNotifications().first()
                    assertEquals(1, notifications.size)
                    val notification = notifications.single()
                    assertTrue(notification.isDownloaded)
                    assertTrue(notification.isRead)
                    assertEquals(
                        listOf("manga/1/chapter_10/chapter_10.cbz"),
                        notification.localImagePaths,
                    )
                } finally {
                    db.close()
                }
            } finally {
                check(root.toFile().deleteRecursively())
            }
        }

    private fun createExportedV17(path: Path) {
        val schemaPath = Path.of("schemas/me.manga.kira.data.local.MangaDatabase/17.json")
        val database =
            Json
                .parseToJsonElement(Files.readString(schemaPath))
                .jsonObject
                .getValue("database")
                .jsonObject
        ForeignKeysDriver(BundledSQLiteDriver()).open(path.toString()).use { conn ->
            database.getValue("entities").jsonArray.forEach { element ->
                val entity = element.jsonObject
                val table = entity.getValue("tableName").jsonPrimitive.content
                conn.execSQL(entity.sql().replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray?.forEach { index ->
                    conn.execSQL(index.jsonObject.sql().replace("\${TABLE_NAME}", table))
                }
            }
            database.getValue("setupQueries").jsonArray.forEach { conn.execSQL(it.jsonPrimitive.content) }
            conn.execSQL("PRAGMA user_version = 17")
            conn.execSQL(
                """
                INSERT INTO saved_manga
                    (id, api, language, url, imageUrl, title, description, author, status, rating, genres,
                     savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow)
                VALUES
                    (1, 'Team X', '(AR)', 'https://olympustaff.com/series/alpha', '', 'Alpha', '', '', '',
                     NULL, '[]', 10, 20, 0, 0),
                    (2, 'Team X', '(AR)', 'https://fareeqx.com/series/alpha', '', 'Alpha', '', '', '',
                     NULL, '[]', 30, 40, 1, 0)
                """.trimIndent(),
            )
            conn.execSQL(
                """
                INSERT INTO saved_chapters
                    (id, mangaId, name, number, url, date, isDownloaded, isBookmarked, isRead, isNew,
                     lastReadPage, lastReadDate, localImagePaths, fetchedAt)
                VALUES
                    (10, 1, 'Ch 1', '1', 'https://olympustaff.com/series/alpha/1', NULL, 1, 0, 0, 0, 0, 10,
                     '["/var/files/app/files/manga/1/chapter_10/chapter_10.cbz"]', 1),
                    (11, 2, 'Ch 1', '1', 'https://fareeqx.com/series/alpha/1', NULL, 0, 0, 1, 0, 0, 20, '[]', 2)
                """.trimIndent(),
            )
            // Newer notification row (id=2) is NOT downloaded, older row (id=1) IS downloaded.
            conn.execSQL(
                """
                INSERT INTO notifications
                    (id, api, language, mangaId, mangaTitle, mangaImageUrl, mangaUrl, chapterId,
                     chapterNumber, chapterUrl, notificationDate, isRead, isDownloaded, localImagePaths)
                VALUES
                    (1, 'Team X', '(AR)', 1, 'Alpha', '', 'https://olympustaff.com/series/alpha', 10,
                     '1', 'https://olympustaff.com/series/alpha/1', 100, 0, 1,
                     '["/var/files/app/files/manga/1/chapter_10/chapter_10.cbz"]'),
                    (2, 'Team X', '(AR)', 2, 'Alpha', '', 'https://fareeqx.com/series/alpha', 11,
                     '1', 'https://fareeqx.com/series/alpha/1', 200, 1, 0, '[]')
                """.trimIndent(),
            )
        }
    }

    private fun JsonObject.sql(): String = getValue("createSql").jsonPrimitive.content

    private class ForeignKeysDriver(
        private val delegate: SQLiteDriver,
    ) : SQLiteDriver by delegate {
        override fun open(fileName: String): SQLiteConnection {
            val connection = delegate.open(fileName)
            connection.execSQL("PRAGMA foreign_keys = ON")
            return connection
        }
    }
}
