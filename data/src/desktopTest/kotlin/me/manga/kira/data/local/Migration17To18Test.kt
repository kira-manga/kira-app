@file:Suppress("MagicNumber", "TooManyFunctions")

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
import me.manga.kira.data.backup.BackupTestFileSystem
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.repository.ArtifactTestRuntime
import me.manga.kira.data.repository.LibraryTestRuntime
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.presentation.features.download.data.DownloadingState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Genuine v17 -> v18 SQLite migration proof using the exported `17.json` schema and dirty user data
 * across Team X, Lekmanga, SwatManga, Mangamello + Mangamello Plus, Mangabuddy, history, unsaved
 * reader progress, notifications, artifacts, and an O(1) post-migration domain move with an active download.
 */
class Migration17To18Test {
    @Test
    fun migratesDirtyV17DatabaseZeroLossAndMovesDomainInO1WithActiveDownload() =
        runBlocking {
            val root = Files.createTempDirectory("kira-mig-17-18-")
            val dbPath = root.resolve("dirty_v17.db")
            try {
                seedGenuineV17Database(dbPath)
                val db =
                    Room
                        .databaseBuilder<MangaDatabase>(dbPath.toString())
                        .addMigrations(MIGRATION_17_18, MIGRATION_18_19)
                        .addCallback(ReaderProgressConstraints)
                        .addCallback(SourcesOriginConstraints)
                        .setDriver(ForeignKeysOnDriver(BundledSQLiteDriver()))
                        .setQueryCoroutineContext(Dispatchers.IO)
                        .build()
                try {
                    assertTeamXMergedWithoutLoss(db)
                    assertExportedV19SchemaMatchesRuntimeIdentityHash(dbPath)
                    assertForeignKeyCheckClean(dbPath)
                    assertLekmangaSwatMelloAndBuddyMigrated(db)
                    assertHistoryUnsavedProgressAndNotificationsMigrated(db)
                    assertCatalogPrunedAndDeadTablesDropped(dbPath, db)
                    assertO1DomainMoveWithActiveDownload(db)
                    assertForeignKeyCheckClean(dbPath)
                } finally {
                    db.close()
                }
            } finally {
                check(root.toFile().deleteRecursively())
            }
        }

    private suspend fun assertTeamXMergedWithoutLoss(db: MangaDatabase) {
        val teamXRows = db.mangaDao().getMangaByApi("Team X")
        assertEquals(1, teamXRows.size, "Team X olympustaff + fareeqx duplicates must merge")
        val merged = teamXRows.single()
        assertEquals("/series/foo", merged.canonicalKey)
        assertTrue(merged.storageUuid.isNotBlank())
        assertTrue(merged.isLiked, "MAX(isLiked) must preserve liked flag")
        assertTrue(merged.isWatchingNow, "MAX(isWatchingNow) must preserve watching flag")
        assertEquals(100L, merged.savedTimestamp, "MIN(savedTimestamp) preserved")
        assertEquals(500L, merged.lastOpenTimestamp, "MAX(lastOpenTimestamp) preserved")

        val chapters = db.backupDao().getChaptersForManga(merged.id).associateBy { it.canonicalKey }
        assertEquals(setOf("/series/foo/ch-1", "/series/foo/ch-2"), chapters.keys)
        val ch1 = assertNotNull(chapters["/series/foo/ch-1"])
        assertTrue(ch1.isRead, "merged chapter must OR isRead")
        assertTrue(ch1.isBookmarked, "merged chapter must OR isBookmarked")
        assertTrue(ch1.isDownloaded, "downloaded chapter must be preserved")
        assertEquals(
            listOf("manga/1/chapter_10/chapter_10.cbz"),
            ch1.localImagePaths,
            "absolute Android path normalized to relative path without file copy",
        )
        val artifact = assertNotNull(db.chapterArtifactDao().get(ch1.id))
        assertEquals(merged.id, artifact.mangaId)
        val download = assertNotNull(db.chapterDownloadingDao().getDownloadByChapter(ch1.id))
        assertEquals(merged.id, download.mangaId)

        val progress =
            assertNotNull(
                db.readerProgressDao().findSnapshotByCanonicalKey("Team X", "/series/foo", "/series/foo/ch-1"),
            )
        assertEquals(12, progress.pageIndex, "merged reader progress must keep highest page index")
    }

    private suspend fun assertLekmangaSwatMelloAndBuddyMigrated(db: MangaDatabase) {
        val lekmanga = db.mangaDao().getMangaByApi("Lekmanga")
        assertEquals(1, lekmanga.size, "Lekmanga lek-manga.net + mangalik.net duplicates must merge")
        assertEquals("/manga/bar", lekmanga.single().canonicalKey)

        val swat = db.mangaDao().getMangaByApi("SwatManga").single()
        assertEquals("/series/42", swat.canonicalKey, "SwatManga must strip /v2/api/v1 basePath")

        val mello = db.mangaDao().getMangaByApi("Mangamello").single()
        val melloPlus = db.mangaDao().getMangaByApi("Mangamello Plus").single()
        assertEquals("/api/v1/mangas/7", mello.canonicalKey)
        assertEquals("/api/v1/mangas/7", melloPlus.canonicalKey)
        assertTrue(mello.id != melloPlus.id, "Mangamello and Mangamello Plus must coexist cleanly")

        val buddy = db.mangaDao().getMangaByApi("Mangabuddy").single()
        assertEquals("/titles/99", buddy.canonicalKey, "Mangabuddy must strip api.mangak.io identityHost")
    }

    private suspend fun assertHistoryUnsavedProgressAndNotificationsMigrated(db: MangaDatabase) {
        val history = db.backupDao().getAllHistoryOnce()
        val teamXHistory = history.filter { it.api == "Team X" }
        assertEquals(1, teamXHistory.size, "Team X duplicate history rows must deduplicate")
        assertEquals("/series/foo", teamXHistory.single().canonicalKey)
        assertEquals(9, teamXHistory.single().lastReadPage, "latest lastReadDate history row must win")

        val unsavedHistory = assertNotNull(history.firstOrNull { it.api == "Azora" })
        assertEquals(0L, unsavedHistory.mangaId)
        assertEquals("/series/unsaved-azora", unsavedHistory.canonicalKey)

        val unsavedProgress =
            assertNotNull(
                db.readerProgressDao().findSnapshotByCanonicalKey(
                    "Azora",
                    "/series/unsaved-azora",
                    "/series/unsaved-azora/1",
                ),
            )
        assertEquals(5, unsavedProgress.pageIndex)

        val notifications = db.notificationDao().getAllNotifications().first()
        val teamXId =
            db
                .mangaDao()
                .getMangaByApi("Team X")
                .single()
                .id
        assertTrue(notifications.all { it.mangaId == teamXId })
    }

    private suspend fun assertCatalogPrunedAndDeadTablesDropped(
        dbPath: Path,
        db: MangaDatabase,
    ) {
        val activeManifest = assertNotNull(db.sourceCatalogDao().activeManifest())
        assertEquals(4L, activeManifest.catalogRevision)
        assertNotNull(db.sourceCatalogDao().source("Team X", 4L, "4".repeat(64)))
        assertNotNull(db.sourceCatalogDao().source("Team X", 3L, "3".repeat(64)))
        assertEquals(null, db.sourceCatalogDao().source("Team X", 1L, "1".repeat(64)))
        assertEquals(null, db.sourceCatalogDao().source("Team X", 2L, "2".repeat(64)))

        BundledSQLiteDriver().open(dbPath.toString()).use { conn ->
            val tables = mutableSetOf<String>()
            conn.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").use { stmt ->
                while (stmt.step()) tables += stmt.getText(0)
            }
            assertFalse("source_config_cache" in tables)
            assertFalse("effective_source_selection" in tables)
            assertFalse("source_selection_generation" in tables)
            assertFalse("reader_legacy_cleanup" in tables)
        }
    }

    private suspend fun assertO1DomainMoveWithActiveDownload(db: MangaDatabase) {
        val teamX = db.mangaDao().getMangaByApi("Team X").single()
        val ch2 = db.backupDao().getChaptersForManga(teamX.id).first { it.canonicalKey == "/series/foo/ch-2" }
        db.chapterDownloadingDao().insert(
            ChapterDownloadEntity(
                number = ch2.number,
                chapterId = ch2.id,
                mangaId = teamX.id,
                api = "Team X",
                mangaTitle = teamX.title,
                url = ch2.url,
                state = DownloadingState.RUNNING,
                progress = 50,
            ),
        )
        val rawBefore = db.mangaDao().getMangaById(teamX.id)
        val fs = BackupTestFileSystem("mig-o1")
        try {
            val runtime = LibraryTestRuntime(db, fs, ArtifactTestRuntime(db, fs).ownership)
            runtime.identities.set(
                SourceIdentityDescriptor(
                    api = "Team X",
                    baseUrl = "https://fareeqx2.com",
                    previousHosts = listOf("fareeqx.com", "olympustaff.com"),
                ),
            )
            val newLocator = WorkLocator("Team X", "https://fareeqx2.com/series/foo")
            val observed =
                assertNotNull(
                    runtime.savedDetails
                        .observeSavedDetails(newLocator)
                        .first()
                        .getOrNull(),
                )
            assertEquals(teamX.id, observed.owner.id)
            assertEquals("https://fareeqx2.com/series/foo", observed.details.url)
            assertEquals(
                rawBefore,
                db.mangaDao().getMangaById(teamX.id),
                "domain move must succeed in O(1) with ZERO saved_manga row rewrites even with RUNNING download",
            )
        } finally {
            fs.cleanUp()
        }
    }

    private fun seedGenuineV17Database(dbPath: Path) {
        val schemaPath =
            listOf(
                Path.of("local/schemas/me.manga.kira.data.local.MangaDatabase/17.json"),
                Path.of("data/local/schemas/me.manga.kira.data.local.MangaDatabase/17.json"),
            ).first { Files.exists(it) }
        val database =
            Json
                .parseToJsonElement(Files.readString(schemaPath))
                .jsonObject
                .getValue("database")
                .jsonObject

        BundledSQLiteDriver().open(dbPath.toString()).use { conn ->
            createV17Schema(conn, database)
            seedTeamXAndLekmanga(conn)
            seedSwatMelloAndBuddy(conn)
            seedHistoryProgressNotificationsAndCatalog(conn)
        }
    }

    private fun createV17Schema(
        conn: SQLiteConnection,
        database: JsonObject,
    ) {
        database.getValue("entities").jsonArray.forEach { element ->
            val entity = element.jsonObject
            val table = entity.getValue("tableName").jsonPrimitive.content
            val createSql =
                entity
                    .getValue("createSql")
                    .jsonPrimitive
                    .content
                    .replace("\${TABLE_NAME}", table)
            conn.execSQL(createSql)
            entity["indices"]?.jsonArray?.forEach { index ->
                val idxSql =
                    index.jsonObject
                        .getValue("createSql")
                        .jsonPrimitive
                        .content
                        .replace("\${TABLE_NAME}", table)
                conn.execSQL(idxSql)
            }
        }
        database.getValue("setupQueries").jsonArray.forEach { conn.execSQL(it.jsonPrimitive.content) }
        conn.execSQL("PRAGMA user_version = 17")
    }

    private fun seedTeamXAndLekmanga(conn: SQLiteConnection) {
        conn.execSQL(
            """
            INSERT INTO saved_manga
                (id, api, language, url, imageUrl, title, description, author, status, rating, genres,
                 savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow)
            VALUES
                (1, 'Team X', '(AR)', 'https://olympustaff.com/series/foo', 'https://olympustaff.com/c.jpg',
                 'Foo', 'desc', 'auth', 'ongoing', '5', '["Action"]', 100, 200, 1, 0),
                (2, 'Team X', '(AR)', 'https://fareeqx.com/series/foo', 'https://fareeqx.com/c.jpg',
                 'Foo', 'desc', 'auth', 'ongoing', '5', '["Action"]', 300, 500, 0, 1),
                (3, 'Lekmanga', '(AR)', 'https://lek-manga.net/manga/bar', 'https://lek-manga.net/b.jpg',
                 'Bar', 'desc', 'auth', 'ongoing', '4', '[]', 10, 20, 1, 0),
                (4, 'Lekmanga', '(AR)', 'https://mangalik.net/manga/bar', 'https://mangalik.net/b.jpg',
                 'Bar', 'desc', 'auth', 'ongoing', '4', '[]', 15, 30, 0, 1)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO saved_chapters
                (id, mangaId, name, number, url, date, isDownloaded, isBookmarked, isRead, isNew,
                 lastReadPage, lastReadDate, localImagePaths, fetchedAt)
            VALUES
                (10, 1, 'Ch 1', '1', 'https://olympustaff.com/series/foo/ch-1', NULL, 1, 1, 0, 0, 0, 100,
                 '["/data/user/0/me.manga.kira/files/manga/1/chapter_10/chapter_10.cbz"]', 1),
                (11, 2, 'Ch 1', '1', 'https://fareeqx.com/series/foo/ch-1', NULL, 0, 0, 1, 0, 0, 250, '[]', 2),
                (12, 2, 'Ch 2', '2', 'https://fareeqx.com/series/foo/ch-2', NULL, 0, 0, 0, 1, 0, 0, '[]', 3)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO chapter_downloads
                (id, number, chapterId, mangaId, api, url, state, progress, errorMsg, mangaTitle, sizeBytes)
            VALUES (100, '1', 10, 1, 'Team X', 'https://olympustaff.com/series/foo/ch-1', 'SUCCESS', 100, NULL, 'Foo', 2048)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO chapter_artifacts
                (chapterId, mangaId, chapterUrl, token, operation, retiring, downloadId,
                 committedRelativePath, ownsPendingPath)
            VALUES (10, 1, 'https://olympustaff.com/series/foo/ch-1', 'tok-1', 'download', 0, 100,
                    'manga/1/chapter_10/chapter_10.cbz', 0)
            """.trimIndent(),
        )
    }

    private fun seedSwatMelloAndBuddy(conn: SQLiteConnection) {
        conn.execSQL(
            """
            INSERT INTO saved_manga
                (id, api, language, url, imageUrl, title, description, author, status, rating, genres,
                 savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow)
            VALUES
                (5, 'SwatManga', '(AR)', 'https://appswat.com/v2/api/v1/series/42/', 'https://appswat.com/c.jpg',
                 'Swat 42', '', '', 'ongoing', NULL, '[]', 1, 1, 0, 0),
                (6, 'Mangamello', '(AR)', 'https://plus.mangamello.com/api/v1/mangas/7', '',
                 'Mello 7', '', '', 'ongoing', NULL, '[]', 1, 1, 0, 0),
                (7, 'Mangamello Plus', '(AR)', 'https://plus.mangamello.com/api/v1/mangas/7/', '',
                 'Mello Plus 7', '', '', 'ongoing', NULL, '[]', 1, 1, 0, 0),
                (8, 'Mangabuddy', '(EN)', 'https://api.mangak.io/titles/99', '',
                 'Buddy 99', '', '', 'ongoing', NULL, '[]', 1, 1, 0, 0)
            """.trimIndent(),
        )
    }

    private fun seedHistoryProgressNotificationsAndCatalog(conn: SQLiteConnection) {
        conn.execSQL(
            """
            INSERT INTO history_items
                (id, api, language, mangaId, mangaUrl, mangaTitle, mangaImageUrl, chapterUrl, chapterTitle,
                 isDownloaded, localImagePaths, lastReadDate, lastReadPage, totalPages)
            VALUES
                (1, 'Team X', '(AR)', 1, 'https://olympustaff.com/series/foo', 'Foo', '',
                 'https://olympustaff.com/series/foo/ch-1', '1', 0, '[]', 1000, 3, 20),
                (2, 'Team X', '(AR)', 2, 'https://fareeqx.com/series/foo', 'Foo', '',
                 'https://fareeqx.com/series/foo/ch-1', '1', 0, '[]', 2000, 9, 20),
                (3, 'Azora', '(AR)', 0, 'https://azoramoon.com/series/unsaved-azora', 'Unsaved', '',
                 'https://azoramoon.com/series/unsaved-azora/1', '1', 0, '[]', 1500, 5, 10)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO reader_work_state (workId, api, workUrl, workGeneration)
            VALUES
                (1, 'Team X', 'https://olympustaff.com/series/foo', 0),
                (2, 'Team X', 'https://fareeqx.com/series/foo', 1),
                (3, 'Azora', 'https://azoramoon.com/series/unsaved-azora', 0)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO reader_chapter_state (chapterId, workId, chapterUrl, pageIndex, chapterGeneration)
            VALUES
                (1, 1, 'https://olympustaff.com/series/foo/ch-1', 12, 0),
                (2, 2, 'https://fareeqx.com/series/foo/ch-1', 4, 0),
                (3, 3, 'https://azoramoon.com/series/unsaved-azora/1', 5, 0)
            """.trimIndent(),
        )
        conn.execSQL(
            """
            INSERT INTO notifications
                (id, api, language, mangaId, mangaTitle, mangaImageUrl, mangaUrl, chapterId,
                 chapterNumber, chapterUrl, notificationDate, isRead, isDownloaded, localImagePaths)
            VALUES
                (1, 'Team X', '(AR)', 2, 'Foo', '', 'https://fareeqx.com/series/foo', 11,
                 '1', 'https://fareeqx.com/series/foo/ch-1', 1, 0, 0, '[]')
            """.trimIndent(),
        )
        seedCatalogHistory(conn)
    }

    private fun assertExportedV19SchemaMatchesRuntimeIdentityHash(dbPath: Path) {
        val v19SchemaPath =
            listOf(
                Path.of("local/schemas/me.manga.kira.data.local.MangaDatabase/19.json"),
                Path.of("data/local/schemas/me.manga.kira.data.local.MangaDatabase/19.json"),
            ).firstOrNull { Files.exists(it) }
        assertNotNull(v19SchemaPath, "exported Room v19 schema 19.json must be committed")
        val exportedHash =
            Json
                .parseToJsonElement(Files.readString(v19SchemaPath))
                .jsonObject
                .getValue("database")
                .jsonObject
                .getValue("identityHash")
                .jsonPrimitive
                .content
        ForeignKeysOnDriver(BundledSQLiteDriver()).open(dbPath.toString()).use { conn ->
            val runtimeHash =
                conn.prepare("SELECT identity_hash FROM room_master_table WHERE id = 42").use { stmt ->
                    if (stmt.step()) stmt.getText(0) else null
                }
            assertEquals(exportedHash, runtimeHash, "19.json identityHash must match Room KSP runtime hash")
        }
    }

    private fun assertForeignKeyCheckClean(dbPath: Path) {
        ForeignKeysOnDriver(BundledSQLiteDriver()).open(dbPath.toString()).use { conn ->
            val violations = mutableListOf<String>()
            conn.prepare("PRAGMA foreign_key_check").use { stmt ->
                while (stmt.step()) {
                    violations += "${stmt.getText(0)}:${stmt.getLong(1)}->${stmt.getText(2)}"
                }
            }
            assertEquals(emptyList(), violations, "PRAGMA foreign_key_check must return zero violations")
        }
    }

    private class ForeignKeysOnDriver(
        private val delegate: SQLiteDriver,
    ) : SQLiteDriver by delegate {
        override fun open(fileName: String): SQLiteConnection {
            val connection = delegate.open(fileName)
            connection.execSQL("PRAGMA foreign_keys = ON")
            return connection
        }
    }

    private fun seedCatalogHistory(conn: SQLiteConnection) {
        for (rev in 1L..4L) {
            val hash = rev.toString().repeat(64)
            val prevRev = if (rev > 1L) "${rev - 1}" else "NULL"
            val prevHash = if (rev > 1L) "'${(rev - 1).toString().repeat(64)}'" else "NULL"
            conn.execSQL(
                """
                INSERT INTO source_catalog_manifests
                    (catalogRevision, rawPayload, format, algorithm, signingKeyId, signatureBase64,
                     checksum, createdAt, previousRevision, previousChecksum)
                VALUES ($rev, '{}', 'v1', 'ed25519', 'k1', 'sig', '$hash', '2026-01-01', $prevRev, $prevHash)
                """.trimIndent(),
            )
            conn.execSQL(
                """
                INSERT INTO source_catalog_entries
                    (catalogRevision, api, sourceRevision, checksum, displayOrder, lifecycle, engine,
                     sourceSigningKeyId, sourceSignature)
                VALUES ($rev, 'Team X', $rev, '$hash', 0, 'active', 'generic', 'k1', 'sig')
                """.trimIndent(),
            )
            conn.execSQL(
                """
                INSERT INTO source_revision_artifacts (api, sourceRevision, checksum, canonVersion, rawPayload)
                VALUES ('Team X', $rev, '$hash', 1, '{}')
                """.trimIndent(),
            )
        }
        conn.execSQL(
            "INSERT INTO active_source_catalog (id, catalogRevision, checksum) VALUES (0, 4, '${"4".repeat(64)}')",
        )
    }
}
