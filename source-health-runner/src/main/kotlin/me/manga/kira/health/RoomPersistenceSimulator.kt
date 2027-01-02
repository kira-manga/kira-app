package me.manga.kira.health

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.download.artifacts.ChapterArtifactRecovery
import me.manga.kira.data.download.artifacts.ChapterArtifacts
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.identity.SourceOriginResolver
import me.manga.kira.data.local.MIGRATION_17_18
import me.manga.kira.data.local.MIGRATION_18_19
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.ReaderProgressConstraints
import me.manga.kira.data.local.RoomMangaWriteTransaction
import me.manga.kira.data.local.SourcesOriginConstraints
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.LibraryRepositoryImpl
import me.manga.kira.data.repository.library.LibraryChapterWriter
import me.manga.kira.data.repository.library.LibraryMetadataWriter
import me.manga.kira.data.repository.library.LibraryOwnerTransactions
import me.manga.kira.data.repository.library.LibraryRemovalGuard
import me.manga.kira.data.repository.library.LibraryRemovalStorage
import me.manga.kira.data.repository.library.LibraryRemovalWriter
import me.manga.kira.data.repository.library.LibraryWriteDependencies
import me.manga.kira.data.repository.progress.ProgressStorage
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.FetchedWorkDetails
import me.manga.kira.domain.service.FileService
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.media.DesktopPageMediaInspector
import me.manga.kira.sources.config.IncrementalSourceCatalogManager
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.engine.DefaultSourceConfigValidator
import me.manga.kira.sources.engine.DefaultStrategyRegistry
import me.manga.kira.sources.runtime.CONFIG_BACKED_SOURCES_JSON
import me.manga.kira.sources.runtime.RoomSourceCatalogProjection
import me.manga.kira.sources.runtime.RoomSourceCatalogStore
import me.manga.kira.sources.runtime.RoomSourceSelectionCommit
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ForeignKeysEnforcingDriver(
    private val delegate: SQLiteDriver = BundledSQLiteDriver(),
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection =
        delegate.open(fileName).also { connection ->
            connection.execSQL("PRAGMA foreign_keys = ON")
            connection.prepare("PRAGMA foreign_keys").use { stmt ->
                check(stmt.step() && stmt.getLong(0) == 1L) { "PRAGMA foreign_keys failed to activate" }
            }
        }
}

data class Stage3PersistenceCheck(
    val ok: Boolean,
    val canonicalKey: String,
    val savedRowCount: Int,
    val savedChapterCount: Int,
    val oldDomainResolvedO1: Boolean,
    val foreignKeyViolations: Int,
    val errorMessage: String? = null,
)

data class Stage6Inputs(
    val samples: List<HarvestedWorkSample>,
    val remoteCatalog: RemoteSourceCatalog,
    val signatureVerifier: SourceCatalogSignatureVerifier,
    val bundledJson: String = CONFIG_BACKED_SOURCES_JSON,
    val schema17File: File? = null,
)

/**
 * Executes real Room v18 persistence simulations (Stage 3) and real SQLite v17 -> `MIGRATION_17_18`
 * + `IncrementalSourceCatalogManager` upgrade dry-runs (Stage 6) using `BundledSQLiteDriver` with
 * `PRAGMA foreign_keys = ON`.
 */
@Suppress("TooManyFunctions", "MagicNumber", "LongParameterList")
object RoomPersistenceSimulator {
    private const val MAX_STAGE3_CHAPTERS = 10
    private const val SCHEME_SEP_LEN = 3
    private const val DEFAULT_SEED_TS = 1_700_000_000_000L
    private const val SYNTHETIC_LEGACY_HOST = "legacy-old-domain.example.invalid"

    @Suppress("TooGenericExceptionCaught", "LongMethod")
    suspend fun verifyStage3Persistence(
        config: SourceConfig,
        details: MangaDetails,
    ): Stage3PersistenceCheck {
        val tempDir = Files.createTempDirectory("kira-stage3-").toFile()
        val dbFile = File(tempDir, "stage3.db")
        val driver = ForeignKeysEnforcingDriver()
        val db =
            Room
                .databaseBuilder<MangaDatabase>(name = dbFile.absolutePath)
                .addCallback(ReaderProgressConstraints)
                .addCallback(SourcesOriginConstraints)
                .setDriver(driver)
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        return try {
            val descriptor =
                SourceIdentityDescriptor(
                    api = config.api,
                    baseUrl = config.baseUrl,
                    identityHosts = config.identityHosts,
                    previousHosts = (config.previousHosts + SYNTHETIC_LEGACY_HOST).distinct(),
                )
            val provider = SourceIdentityProvider { api -> descriptor.takeIf { it.api == api } }
            val repo = buildLibraryRepository(db, tempDir, provider)
            val workKey = SourceCanonicalIdentity.workKey(config.api, details.url, descriptor)
            val trimmedDetails = details.copy(chapters = details.chapters.take(MAX_STAGE3_CHAPTERS))
            val fetched = FetchedWorkDetails(WorkLocator(config.api, details.url), trimmedDetails)

            val firstAdd = repo.addToLibrary(fetched)
            check(firstAdd is AppResult.Success) { "Brand-new addToLibrary failed: $firstAdd" }
            val secondAdd = repo.addToLibrary(fetched)
            check(secondAdd is AppResult.Success) { "Idempotent second addToLibrary failed: $secondAdd" }
            check(firstAdd.value.id == secondAdd.value.id) {
                "Duplicate saved_manga rows created: ${firstAdd.value.id} vs ${secondAdd.value.id}"
            }

            val savedByKey = db.mangaDao().getMangaByCanonicalKey(config.api, workKey.canonicalKey)
            check(savedByKey != null) { "Canonical lookup returned null for ${workKey.canonicalKey}" }
            val allForApi = db.mangaDao().getMangaByApi(config.api)
            check(allForApi.size == 1) { "Expected 1 saved_manga row, found ${allForApi.size}" }
            val savedChapters = db.backupDao().getChaptersForManga(savedByKey.id)

            val oldHost = config.previousHosts.firstOrNull()?.takeIf { it.isNotBlank() } ?: SYNTHETIC_LEGACY_HOST
            val oldDomainOk = verifyOldDomainResolution(db, repo, config, descriptor, oldHost)

            db.close()
            val fkViolations = countForeignKeyViolations(dbFile)
            Stage3PersistenceCheck(
                ok = fkViolations == 0 && oldDomainOk,
                canonicalKey = workKey.canonicalKey,
                savedRowCount = allForApi.size,
                savedChapterCount = savedChapters.size,
                oldDomainResolvedO1 = oldDomainOk,
                foreignKeyViolations = fkViolations,
            )
        } catch (failure: Exception) {
            runCatching { db.close() }
            Stage3PersistenceCheck(
                ok = false,
                canonicalKey = "",
                savedRowCount = 0,
                savedChapterCount = 0,
                oldDomainResolvedO1 = false,
                foreignKeyViolations = -1,
                errorMessage = "${failure::class.simpleName}: ${failure.message}",
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun verifyOldDomainResolution(
        db: MangaDatabase,
        repo: LibraryRepositoryImpl,
        config: SourceConfig,
        descriptor: SourceIdentityDescriptor,
        oldHost: String,
    ): Boolean {
        val slugPath = "/series/stage3-legacy-host-check"
        val oldUrl = "https://$oldHost$slugPath"
        val liveUrl = SourceOriginResolver.materialize(slugPath, config.baseUrl)
        val canonical =
            SourceCanonicalIdentity.canonicalizeUrl(
                rawUrl = oldUrl,
                api = config.api,
                baseUrl = config.baseUrl,
                previousHosts = descriptor.previousHosts,
            )
        val seededId =
            db.libraryDeo().insertManga(
                SavedMangaEntity(
                    api = config.api,
                    language = config.language,
                    url = oldUrl,
                    imageUrl = "https://$oldHost/cover.jpg",
                    title = "Legacy Host Continuity",
                    description = "Pre-existing old-domain row",
                    status = "Ongoing",
                    rating = "4.5",
                    genres = listOf("Action"),
                    canonicalKey = canonical,
                ),
            )
        check(seededId > 0) { "Failed to seed pre-existing old-domain row" }
        val chapterId =
            db.backupDao().insertChapterRow(
                SavedChapterEntity(
                    mangaId = seededId,
                    name = "Chapter 1",
                    number = "1",
                    url = "$oldUrl/ch-1",
                    date = null,
                    canonicalKey = "$slugPath/ch-1",
                ),
            )
        check(chapterId > 0) { "Failed to seed pre-existing old-domain chapter" }

        val lookedUp = repo.get(WorkLocator(config.api, liveUrl))
        check(lookedUp is AppResult.Success && lookedUp.value != null) {
            "O(1) lookup by live URL failed for old-domain row ($oldUrl -> $liveUrl)"
        }
        val resolvedLive = SourceOriginResolver.resolve(oldUrl, canonical, descriptor)
        val liveHost = CanonicalUrlNormalizer.extractOrigin(config.baseUrl)?.host
        val resolvedHost = CanonicalUrlNormalizer.extractOrigin(resolvedLive)?.host
        return liveHost == null || resolvedHost == liveHost
    }

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    suspend fun runStage6MigrationDryRun(inputs: Stage6Inputs): MigrationDryRunReport {
        val startedNs = System.nanoTime()
        val tempDir = Files.createTempDirectory("kira-stage6-migration-").toFile()
        val dbFile = File(tempDir, "migration_v17_to_v18.db")
        var db: MangaDatabase? = null
        return try {
            val schemaFile = inputs.schema17File ?: locateSchema17File()
            val seedCounts = createAndSeedV17Database(dbFile, schemaFile, inputs.samples)

            val activeDb =
                Room
                    .databaseBuilder<MangaDatabase>(name = dbFile.absolutePath)
                    .addMigrations(MIGRATION_17_18, MIGRATION_18_19)
                    .addCallback(ReaderProgressConstraints)
                    .addCallback(SourcesOriginConstraints)
                    .setDriver(ForeignKeysEnforcingDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            db = activeDb

            // Trigger MIGRATION_17_18 and verify post-migration state.
            val migratedMangas = activeDb.backupDao().getAllSavedManga()
            val migratedChapters = migratedMangas.flatMap { activeDb.backupDao().getChaptersForManga(it.id) }
            val migratedDownloads = activeDb.chapterDownloadingDao().observeAllDownloads().first()
            val fkAfterMigration = countForeignKeyViolationsOnOpenDb(dbFile)

            val store =
                RoomSourceCatalogStore(
                    catalogDao = activeDb.sourceCatalogDao(),
                    commits =
                        RoomSourceSelectionCommit(
                            database = activeDb,
                            catalog = activeDb.sourceCatalogDao(),
                            projection = RoomSourceCatalogProjection(activeDb.sourcesDao()),
                        ),
                    bundledJson = inputs.bundledJson,
                )
            val manager =
                IncrementalSourceCatalogManager(
                    store = store,
                    verifier = inputs.signatureVerifier,
                    validator = DefaultSourceConfigValidator(DefaultStrategyRegistry()),
                    remote = inputs.remoteCatalog,
                )
            val refreshResult = manager.refresh(force = true)
            val catalogOk = refreshResult is AppResult.Success
            val diag = manager.diagnostics.value

            val postCatalogMangas = activeDb.backupDao().getAllSavedManga()
            val postCatalogChapters = postCatalogMangas.flatMap { activeDb.backupDao().getChaptersForManga(it.id) }
            val postCatalogDownloads = activeDb.chapterDownloadingDao().observeAllDownloads().first()

            activeDb.close()
            db = null

            val fkAfterCatalog = countForeignKeyViolations(dbFile)
            val preserved =
                migratedMangas.isNotEmpty() &&
                    migratedMangas.all { it.canonicalKey.isNotBlank() && it.storageUuid.isNotBlank() } &&
                    postCatalogMangas.size == migratedMangas.size &&
                    postCatalogChapters.size == migratedChapters.size &&
                    postCatalogDownloads.size == migratedDownloads.size &&
                    migratedDownloads.size >= seedCounts.expectedUniqueDownloads

            val totalFkViolations = fkAfterMigration + fkAfterCatalog
            val status =
                if (totalFkViolations == 0 && catalogOk && preserved) {
                    StageStatus.PASS
                } else {
                    StageStatus.FAIL_HARD
                }
            MigrationDryRunReport(
                status = status,
                seededMangaCount = seedCounts.seededManga,
                seededChapterCount = seedCounts.seededChapters,
                seededDownloadCount = seedCounts.seededDownloads,
                migratedMangaCount = postCatalogMangas.size,
                migratedChapterCount = postCatalogChapters.size,
                migratedDownloadCount = postCatalogDownloads.size,
                foreignKeyViolations = totalFkViolations,
                catalogUpgradeSucceeded = catalogOk,
                catalogOrigin = diag.origin.name,
                catalogRevision = diag.catalogRevision,
                preservedRowChecksPassed = preserved,
                errorMessage =
                    if (status == StageStatus.PASS) {
                        null
                    } else {
                        "fkViolations=$totalFkViolations catalogOk=$catalogOk preserved=$preserved " +
                            "lastSyncError=${diag.lastSyncError}"
                    },
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } catch (failure: Exception) {
            runCatching { db?.close() }
            MigrationDryRunReport(
                status = StageStatus.FAIL_HARD,
                seededMangaCount = 0,
                seededChapterCount = 0,
                seededDownloadCount = 0,
                migratedMangaCount = 0,
                migratedChapterCount = 0,
                migratedDownloadCount = 0,
                foreignKeyViolations = -1,
                catalogUpgradeSucceeded = false,
                catalogOrigin = "FAILED",
                catalogRevision = 0L,
                preservedRowChecksPassed = false,
                errorMessage = "${failure::class.simpleName}: ${failure.message}",
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Suppress("LongMethod", "NestedBlockDepth")
    private fun createAndSeedV17Database(
        dbFile: File,
        schemaFile: File,
        samples: List<HarvestedWorkSample>,
    ): V17SeedCounts {
        val schemaJson =
            Json
                .parseToJsonElement(schemaFile.readText())
                .jsonObject
                .getValue("database")
                .jsonObject
        val effectiveSamples = if (samples.isNotEmpty()) samples else defaultOfflineSamples()
        var seededManga = 0
        var seededChapters = 0
        var seededDownloads = 0
        var uniqueDownloads = 0

        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            conn.execSQL("PRAGMA foreign_keys = ON")
            schemaJson.getValue("entities").jsonArray.forEach { entityEl ->
                createEntityFromSchema(conn, entityEl.jsonObject)
            }
            schemaJson.getValue("setupQueries").jsonArray.forEach { q ->
                conn.execSQL(q.jsonPrimitive.content)
            }
            conn.execSQL("PRAGMA user_version = 17")

            var nextMangaId = 1L
            var nextChapterId = 1L
            var nextDownloadId = 1L
            val seededApis = mutableSetOf<String>()

            for (sample in effectiveSamples) {
                if (seededApis.add(sample.api)) {
                    insertV17Source(
                        conn = conn,
                        api = sample.api,
                        language = sample.language,
                        baseUrl = sample.baseUrl,
                        imageBaseUrl = sample.imageBase.ifBlank { sample.baseUrl },
                        priority = seededApis.size,
                    )
                }
                val mangaId = nextMangaId++
                insertV17Manga(conn, mangaId, sample, sample.mangaUrl, sample.coverUrl)
                seededManga++

                val chapterId = nextChapterId++
                insertV17Chapter(conn, chapterId, mangaId, sample.chapterTitle, sample.chapterNumber, sample.chapterUrl)
                seededChapters++

                val downloadId = nextDownloadId++
                insertV17Download(
                    conn = conn,
                    id = downloadId,
                    chapterId = chapterId,
                    mangaId = mangaId,
                    api = sample.api,
                    mangaTitle = sample.title,
                    number = sample.chapterNumber,
                    url = sample.chapterUrl,
                )
                seededDownloads++
                uniqueDownloads++

                // Also seed a historical previousHosts row for sources with previousHosts to prove deduplication!
                val legacyHost = sample.previousHosts.firstOrNull()?.takeIf { it.isNotBlank() }
                val activeHost = CanonicalUrlNormalizer.extractOrigin(sample.baseUrl)?.host
                if (legacyHost != null && activeHost != null) {
                    val legacyMangaUrl = replaceUrlHost(sample.mangaUrl, activeHost, legacyHost)
                    val legacyCoverUrl = replaceUrlHost(sample.coverUrl, activeHost, legacyHost)
                    val legacyChapterUrl = replaceUrlHost(sample.chapterUrl, activeHost, legacyHost)
                    if (legacyMangaUrl != sample.mangaUrl) {
                        val dupMangaId = nextMangaId++
                        insertV17Manga(conn, dupMangaId, sample, legacyMangaUrl, legacyCoverUrl)
                        seededManga++
                        val dupChapterId = nextChapterId++
                        insertV17Chapter(
                            conn = conn,
                            id = dupChapterId,
                            mangaId = dupMangaId,
                            name = sample.chapterTitle,
                            number = sample.chapterNumber,
                            url = legacyChapterUrl,
                        )
                        seededChapters++
                    }
                }
            }
        }
        return V17SeedCounts(seededManga, seededChapters, seededDownloads, uniqueDownloads)
    }

    private fun createEntityFromSchema(
        connection: SQLiteConnection,
        entity: JsonObject,
    ) {
        val table = entity.getValue("tableName").jsonPrimitive.content

        fun expand(sql: String): String = sql.replace("\${TABLE_NAME}", table)
        connection.execSQL(expand(entity.getValue("createSql").jsonPrimitive.content))
        entity["indices"]?.jsonArray?.forEach { index ->
            val createSql =
                index.jsonObject
                    .getValue("createSql")
                    .jsonPrimitive
                    .content
            connection.execSQL(expand(createSql))
        }
    }

    internal fun replaceUrlHost(
        url: String,
        fromHost: String,
        toHost: String,
    ): String {
        val schemeSep = url.indexOf("://")
        if (schemeSep <= 0) return url
        val authorityStart = schemeSep + SCHEME_SEP_LEN
        val rest = url.substring(authorityStart)
        val authorityEnd =
            rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        val atIdx = authority.lastIndexOf('@')
        val userInfoPrefix = if (atIdx >= 0) authority.substring(0, atIdx + 1) else ""
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        val colonIdx =
            if (hostPort.startsWith('[')) {
                val close = hostPort.indexOf(']')
                if (close >= 0) hostPort.indexOf(':', close) else -1
            } else {
                hostPort.indexOf(':')
            }
        val host = if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
        val portSuffix = if (colonIdx >= 0) hostPort.substring(colonIdx) else ""
        return if (host.equals(fromHost, ignoreCase = true)) {
            url.substring(0, authorityStart) + userInfoPrefix + toHost + portSuffix + rest.substring(authorityEnd)
        } else {
            url
        }
    }

    @Suppress("LongParameterList")
    private fun insertV17Source(
        conn: SQLiteConnection,
        api: String,
        language: String,
        baseUrl: String,
        imageBaseUrl: String,
        priority: Int,
    ) {
        conn
            .prepare(
                """
                INSERT OR IGNORE INTO sources
                    (name, isEnabled, priority, language, siteState, baseUrl, baseVersion,
                     imageBaseUrl, imageUrlVersion)
                VALUES (?, 1, ?, ?, 'WORKING', ?, 1, ?, 1)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, api)
                stmt.bindLong(2, priority.toLong())
                stmt.bindText(3, language)
                stmt.bindText(4, baseUrl)
                stmt.bindText(5, imageBaseUrl)
                stmt.step()
            }
    }

    private fun insertV17Manga(
        conn: SQLiteConnection,
        id: Long,
        sample: HarvestedWorkSample,
        url: String,
        coverUrl: String,
    ) {
        conn
            .prepare(
                """
                INSERT INTO saved_manga
                    (id, api, language, url, imageUrl, title, description, author, status, rating,
                     genres, savedTimestamp, lastOpenTimestamp, isLiked, isWatchingNow)
                VALUES (?, ?, ?, ?, ?, ?, 'Seeded description', 'Author', 'Ongoing', '4.5',
                        '["Action"]', ?, ?, 1, 0)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindLong(1, id)
                stmt.bindText(2, sample.api)
                stmt.bindText(3, sample.language)
                stmt.bindText(4, url)
                stmt.bindText(5, coverUrl)
                stmt.bindText(6, sample.title)
                stmt.bindLong(7, DEFAULT_SEED_TS)
                stmt.bindLong(8, DEFAULT_SEED_TS)
                stmt.step()
            }
    }

    private fun insertV17Chapter(
        conn: SQLiteConnection,
        id: Long,
        mangaId: Long,
        name: String,
        number: String,
        url: String,
    ) {
        conn
            .prepare(
                """
                INSERT INTO saved_chapters
                    (id, mangaId, name, number, url, date, isDownloaded, isBookmarked, isRead,
                     lastReadPage, lastReadDate, localImagePaths, isNew, fetchedAt)
                VALUES (?, ?, ?, ?, ?, NULL, 1, 1, 1, 3, ?, '["/offline/ch1.cbz"]', 0, ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindLong(1, id)
                stmt.bindLong(2, mangaId)
                stmt.bindText(3, name)
                stmt.bindText(4, number)
                stmt.bindText(5, url)
                stmt.bindLong(6, DEFAULT_SEED_TS)
                stmt.bindLong(7, DEFAULT_SEED_TS)
                stmt.step()
            }
    }

    @Suppress("LongParameterList")
    private fun insertV17Download(
        conn: SQLiteConnection,
        id: Long,
        chapterId: Long,
        mangaId: Long,
        api: String,
        mangaTitle: String,
        number: String,
        url: String,
    ) {
        conn
            .prepare(
                """
                INSERT INTO chapter_downloads
                    (id, number, chapterId, mangaId, api, mangaTitle, url, state, progress, errorMsg, sizeBytes)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'SUCCESS', 100, NULL, 4096)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindLong(1, id)
                stmt.bindText(2, number)
                stmt.bindLong(3, chapterId)
                stmt.bindLong(4, mangaId)
                stmt.bindText(5, api)
                stmt.bindText(6, mangaTitle)
                stmt.bindText(7, url)
                stmt.step()
            }
    }

    fun locateSchema17File(): File {
        val candidates =
            listOf(
                File("data/local/schemas/me.manga.kira.data.local.MangaDatabase/17.json"),
                File("../data/local/schemas/me.manga.kira.data.local.MangaDatabase/17.json"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate Room schema 17.json in ${candidates.map { it.absolutePath }}")
    }

    internal fun countForeignKeyViolations(dbFile: File): Int =
        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            conn.execSQL("PRAGMA foreign_keys = ON")
            conn.prepare("PRAGMA foreign_key_check").use { stmt ->
                var count = 0
                while (stmt.step()) count++
                count
            }
        }

    private fun countForeignKeyViolationsOnOpenDb(dbFile: File): Int = countForeignKeyViolations(dbFile)

    private fun defaultOfflineSamples(): List<HarvestedWorkSample> =
        listOf(
            HarvestedWorkSample(
                api = "Team X",
                language = "(AR)",
                baseUrl = "https://fareeqx.com",
                previousHosts = listOf("olympustaff.com"),
                identityHosts = emptyList(),
                title = "Offline Team X Sample",
                mangaUrl = "https://fareeqx.com/series/sample-work",
                coverUrl = "https://fareeqx.com/uploads/cover.jpg",
                chapterTitle = "Chapter 1",
                chapterNumber = "1",
                chapterUrl = "https://fareeqx.com/series/sample-work/1",
            ),
            HarvestedWorkSample(
                api = "3asq",
                language = "(AR)",
                baseUrl = "https://3asq.online",
                previousHosts = listOf("3asq.org"),
                identityHosts = emptyList(),
                title = "Offline 3asq Sample",
                mangaUrl = "https://3asq.online/manga/sample-work/",
                coverUrl = "https://3asq.online/wp-content/uploads/cover.jpg",
                chapterTitle = "Chapter 1",
                chapterNumber = "1",
                chapterUrl = "https://3asq.online/manga/sample-work/1/",
            ),
        )

    internal fun buildLibraryRepository(
        db: MangaDatabase,
        tempDir: File,
        identityProvider: SourceIdentityProvider,
    ): LibraryRepositoryImpl {
        val rootPath = tempDir.absolutePath.toPath()
        val fileSystem =
            object : AppFileSystem {
                override val filesDir: Path = rootPath / "files"
                override val cacheDir: Path = rootPath / "cache"

                override fun fileSystem(): FileSystem = FileSystem.SYSTEM
            }
        val dispatchers =
            object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.IO
                override val mainImmediate: CoroutineDispatcher = Dispatchers.IO
                override val default: CoroutineDispatcher = Dispatchers.Default
                override val io: CoroutineDispatcher = Dispatchers.IO
                override val unconfined: CoroutineDispatcher = Dispatchers.Unconfined
            }
        val artifacts =
            ChapterArtifacts(
                db.chapterArtifactDao(),
                ChapterArtifactRecovery(
                    db.chapterArtifactDao(),
                    db.chapterArtifactCommitDao(),
                    fileSystem,
                    DesktopPageMediaInspector(),
                ),
            )
        val owners = LibraryOwnerTransactions(RoomMangaWriteTransaction(db), identityProvider, db.mangaDao())
        val progress = ProgressStorage(db.readerProgressDao(), db.mangaDao(), db.chapterDao(), db.backupDao())
        val removalGuard =
            object : LibraryRemovalGuard {
                override suspend fun <T> withQuiescentWorks(
                    owners: List<SavedWorkIdentity>,
                    block: suspend () -> T,
                ): T = block()

                override suspend fun checkInTransaction(owners: List<SavedWorkIdentity>) = Unit
            }
        val writes =
            LibraryWriteDependencies(
                owners = owners,
                libraryDao = db.libraryDeo(),
                metadata = LibraryMetadataWriter(db.mangaDao(), db.libraryDeo()),
                chapters = LibraryChapterWriter(db.libraryDeo()),
                removal =
                    LibraryRemovalWriter(
                        owners = owners,
                        storage = LibraryRemovalStorage(db.libraryDeo(), progress, db.chapterDownloadingDao()),
                        guard = removalGuard,
                        files = FileService(fileSystem),
                        artifacts = artifacts,
                    ),
            )
        return LibraryRepositoryImpl(db.mangaDao(), writes, dispatchers)
    }

    private data class V17SeedCounts(
        val seededManga: Int,
        val seededChapters: Int,
        val seededDownloads: Int,
        val expectedUniqueDownloads: Int,
    )
}
