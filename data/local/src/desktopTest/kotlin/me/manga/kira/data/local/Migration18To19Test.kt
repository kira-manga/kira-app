@file:Suppress("MagicNumber")

package me.manga.kira.data.local

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.manga.kira.data.local.entity.ExternalSourceRepoEntity
import me.manga.kira.data.local.entity.SourcesEntity
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies `MIGRATION_18_19`, fresh v19 schema triggers, `external_source_repos` CRUD,
 * `SourcesOriginConstraints` anti-spoofing enforcement, and `SourcesDao` official/external scoping.
 */
class Migration18To19Test {
    @Test
    fun migratesExportedV18ToV19AndEnforcesNamespaceIsolation() =
        runBlocking {
            val root = Files.createTempDirectory("kira-mig-18-19-")
            val dbPath = root.resolve("v18.db")
            try {
                createExportedV18(dbPath)
                val db = openV19(dbPath)
                try {
                    val official = db.sourcesDao().getAllSourcesOnce().single()
                    assertEquals("Azora", official.name)
                    assertEquals(SourcesEntity.ORIGIN_OFFICIAL, official.origin)
                    assertEquals(null, official.repoId)

                    verifyExternalRepoAndSourceIsolation(db)
                    verifyOriginTriggerRejectsSpoofing(db)
                } finally {
                    db.close()
                }
                assertV19SchemaAndIndexes(dbPath)
            } finally {
                check(root.toFile().deleteRecursively())
            }
        }

    @Test
    fun freshV19InstallEnforcesSourcesOriginConstraints() =
        runBlocking {
            val root = Files.createTempDirectory("kira-fresh-v19-")
            val dbPath = root.resolve("fresh_v19.db")
            try {
                val db = openV19(dbPath)
                try {
                    assertTrue(
                        db.sourcesDao().insert(
                            SourcesEntity(
                                name = "Azora",
                                priority = 0,
                                language = "(AR)",
                                imageBaseUrl = "",
                                imageUrlVersion = 0,
                            ),
                        ) > 0L,
                    )
                    verifyOriginTriggerRejectsSpoofing(db)
                } finally {
                    db.close()
                }
                assertV19SchemaAndIndexes(dbPath)
            } finally {
                check(root.toFile().deleteRecursively())
            }
        }

    private suspend fun verifyExternalRepoAndSourceIsolation(db: MangaDatabase) {
        val repoId = "0123456789abcdef"
        val repoEntity =
            ExternalSourceRepoEntity(
                repoId = repoId,
                url = "https://example.org/repo.json",
                name = "Community Repo",
                description = "Test external repository",
                homepageUrl = "https://example.org",
                authorName = "Community",
                isEnabled = true,
                etag = "\"v1\"",
                lastGoodPayloadJson = "{}",
                lastGoodChecksum = "a".repeat(64),
                sourceCount = 1,
                lastSyncedAt = 1_000L,
                lastError = null,
                addedAt = 500L,
            )
        db.externalSourceRepoDao().upsert(repoEntity)
        assertEquals(repoEntity, db.externalSourceRepoDao().getById(repoId))
        assertEquals(repoEntity, db.externalSourceRepoDao().getByUrl(repoEntity.url))

        val extApi = "ext:$repoId:custom_src"
        val extSource =
            SourcesEntity(
                name = extApi,
                isEnabled = true,
                priority = 10,
                language = "(EN)",
                baseUrl = "https://custom.example.org",
                imageBaseUrl = "",
                imageUrlVersion = 0,
                origin = SourcesEntity.ORIGIN_EXTERNAL,
                repoId = repoId,
            )
        assertTrue(db.sourcesDao().insert(extSource) > 0L)

        // Official catalog pruning must NEVER touch EXTERNAL sources.
        db.sourcesDao().disableOutsideCatalog(listOf("NonExistentOfficial"))
        val afterDisable = db.sourcesDao().getExternalByRepoId(repoId).single()
        assertTrue(afterDisable.isEnabled, "disableOutsideCatalog must not disable EXTERNAL sources")

        db.sourcesDao().deleteOutsideCatalog(listOf("NonExistentOfficial"))
        assertEquals(1, db.sourcesDao().getExternalByRepoId(repoId).size)

        // External repo lifecycle helpers target only the matching repoId.
        db.sourcesDao().setEnabledByRepoId(repoId, false)
        assertEquals(false, db.sourcesDao().getExternalByRepoId(repoId).single().isEnabled)
        assertEquals(1, db.sourcesDao().deleteByRepoId(repoId))
        assertTrue(db.sourcesDao().getExternalByRepoId(repoId).isEmpty())
    }

    private suspend fun verifyOriginTriggerRejectsSpoofing(db: MangaDatabase) {
        val repoId = "0123456789abcdef"
        // 1. Official source cannot use ext: prefix or ':' character.
        assertFails {
            db.sourcesDao().insert(
                SourcesEntity(
                    name = "ext:$repoId:spoof",
                    priority = 1,
                    language = "(EN)",
                    imageBaseUrl = "",
                    imageUrlVersion = 0,
                    origin = SourcesEntity.ORIGIN_OFFICIAL,
                    repoId = null,
                ),
            )
        }
        assertFails {
            db.sourcesDao().insert(
                SourcesEntity(
                    name = "bad:colon",
                    priority = 1,
                    language = "(EN)",
                    imageBaseUrl = "",
                    imageUrlVersion = 0,
                    origin = SourcesEntity.ORIGIN_OFFICIAL,
                    repoId = null,
                ),
            )
        }
        // 2. External source cannot impersonate official bare name or another repoId.
        assertFails {
            db.sourcesDao().insert(
                SourcesEntity(
                    name = "AzoraSpoof",
                    priority = 1,
                    language = "(EN)",
                    imageBaseUrl = "",
                    imageUrlVersion = 0,
                    origin = SourcesEntity.ORIGIN_EXTERNAL,
                    repoId = repoId,
                ),
            )
        }
        assertFails {
            db.sourcesDao().insert(
                SourcesEntity(
                    name = "ext:fedcba9876543210:wrong_repo",
                    priority = 1,
                    language = "(EN)",
                    imageBaseUrl = "",
                    imageUrlVersion = 0,
                    origin = SourcesEntity.ORIGIN_EXTERNAL,
                    repoId = repoId,
                ),
            )
        }
        // 3. Unknown origin value rejected.
        assertFails {
            db.sourcesDao().insert(
                SourcesEntity(
                    name = "BogusOrigin",
                    priority = 1,
                    language = "(EN)",
                    imageBaseUrl = "",
                    imageUrlVersion = 0,
                    origin = "OTHER",
                    repoId = null,
                ),
            )
        }
    }

    private fun openV19(path: Path): MangaDatabase =
        Room
            .databaseBuilder<MangaDatabase>(path.toString())
            .addMigrations(MIGRATION_18_19)
            .addCallback(ReaderProgressConstraints)
            .addCallback(SourcesOriginConstraints)
            .setDriver(ForeignKeysDriver(BundledSQLiteDriver()))
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    private fun createExportedV18(path: Path) {
        val schemaPath = Path.of("schemas/me.manga.kira.data.local.MangaDatabase/18.json")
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
            conn.execSQL("PRAGMA user_version = 18")
            conn.execSQL(
                """
                INSERT INTO sources
                    (name, isEnabled, priority, language, siteState, baseUrl, baseVersion,
                     imageBaseUrl, imageUrlVersion, userEditedBaseUrl)
                VALUES ('Azora', 1, 0, '(AR)', 'WORKING', 'https://api.azorafly.com', 1, '', 0, 0)
                """.trimIndent(),
            )
        }
    }

    private fun assertV19SchemaAndIndexes(path: Path) {
        val exportedHash =
            Json
                .parseToJsonElement(
                    Files.readString(Path.of("schemas/me.manga.kira.data.local.MangaDatabase/19.json")),
                ).jsonObject
                .getValue("database")
                .jsonObject
                .getValue("identityHash")
                .jsonPrimitive
                .content
        ForeignKeysDriver(BundledSQLiteDriver()).open(path.toString()).use { conn ->
            conn.prepare("PRAGMA user_version").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(19L, stmt.getLong(0))
            }
            conn.prepare("SELECT identity_hash FROM room_master_table WHERE id = 42").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(exportedHash, stmt.getText(0))
            }
            val indexes = mutableSetOf<String>()
            conn.prepare("SELECT name FROM sqlite_master WHERE type = 'index'").use { stmt ->
                while (stmt.step()) indexes += stmt.getText(0)
            }
            assertTrue("index_external_source_repos_url" in indexes)
            assertTrue("index_sources_origin_repoId" in indexes)
            assertTrue("index_notifications_mangaId" in indexes)
            assertTrue("index_notifications_notificationDate" in indexes)
            assertNotNull(indexes)
        }
    }

    private fun JsonObject.sql(): String = getValue("createSql").jsonPrimitive.content

    private class ForeignKeysDriver(
        private val delegate: SQLiteDriver,
    ) : SQLiteDriver by delegate {
        override fun open(fileName: String): SQLiteConnection =
            delegate.open(fileName).also { it.execSQL("PRAGMA foreign_keys = ON") }
    }
}
