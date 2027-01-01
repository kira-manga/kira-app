package me.manga.kira.sources.runtime

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.ReaderProgressConstraints
import me.manga.kira.sources.config.IncrementalSourceCatalogManager
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.ValidationResult
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Real Room + SQLite cold-restart round-trip tests proving partial/isolated OTA v3 commits persist
 * genuine per-source signatures in `source_catalog_entries`, survive process restart without
 * reverting to `BUNDLED`, preserve kill-switches, and recover rejected sources on `304 NotModified`.
 */
@Suppress("FunctionNaming", "MagicNumber")
class RoomSourceCatalogV3ColdRestartTest {
    @Suppress("LongMethod")
    @Test
    fun room_cold_restart_preserves_isolated_v3_commit_kill_switches_and_recovers_on_304() =
        runTest {
            val tempDir = Files.createTempDirectory("kira-room-v3-restart-").toFile()
            val dbFile = File(tempDir, "catalog.db")
            try {
                val expectedSignatures =
                    mapOf(
                        ("alpha" to 1L) to "sig-alpha-r1",
                        ("alpha" to 2L) to "sig-alpha-r2",
                        ("beta" to 1L) to "sig-beta-r1",
                        ("beta" to 2L) to "sig-beta-r2",
                        ("killed" to 1L) to "sig-killed-r1",
                    )
                val verifier = strictVerifier(expectedSignatures)
                val manifest10 =
                    v3Manifest(
                        revision = 10L,
                        entries =
                            listOf(
                                v3Entry("alpha", 1L, "sig-alpha-r1"),
                                v3Entry("beta", 1L, "sig-beta-r1"),
                                v3Entry("killed", 1L, "sig-killed-r1"),
                            ),
                    )
                val manifest11 =
                    v3Manifest(
                        revision = 11L,
                        previousRevision = 10L,
                        entries =
                            listOf(
                                v3Entry("alpha", 2L, "sig-alpha-r2"),
                                v3Entry("beta", 2L, "sig-beta-r2"),
                                v3Entry("killed", 1L, "sig-killed-r1", lifecycle = "disabled"),
                                v3Entry("brand_new", 1L, "sig-new-r1", minEngineVersion = 99),
                            ),
                    )

                // Session 1: activate rev 10 completely, then rev 11 with alpha failing transiently.
                openRoomDb(dbFile).also { db ->
                    try {
                        val store = roomStore(db)
                        val remote10 =
                            mapRemote(
                                SourceCatalogManifestResult.Modified(manifest10),
                                mapOf(
                                    "alpha" to v3Artifact("alpha", 1L),
                                    "beta" to v3Artifact("beta", 1L),
                                    "killed" to v3Artifact("killed", 1L),
                                ),
                            )
                        val mgr10 = IncrementalSourceCatalogManager(store, verifier, AcceptAllValidator, remote10)
                        assertIs<AppResult.Success<SourceConfigDocument>>(mgr10.refresh())
                        assertEquals(10L, mgr10.activeDocument().revision)

                        val remote11 =
                            mapRemote(
                                SourceCatalogManifestResult.Modified(manifest11),
                                mapOf("beta" to v3Artifact("beta", 2L)),
                            )
                        val mgr11 = IncrementalSourceCatalogManager(store, verifier, AcceptAllValidator, remote11)
                        assertIs<AppResult.Success<SourceConfigDocument>>(mgr11.refresh())
                        assertEquals(11L, mgr11.activeDocument().revision)
                        assertEquals(listOf("alpha", "beta"), mgr11.activeDocument().sources.map { it.api })
                    } finally {
                        db.close()
                    }
                }

                // Session 2 (cold restart): restore from SQLite only, verify rev 11 + genuine sigs + kill-switch.
                openRoomDb(dbFile).also { db ->
                    try {
                        val store = roomStore(db)
                        val remote304 =
                            mapRemote(
                                SourceCatalogManifestResult.NotModified,
                                mapOf("alpha" to v3Artifact("alpha", 2L)),
                            )
                        val restarted = IncrementalSourceCatalogManager(store, verifier, AcceptAllValidator, remote304)
                        assertIs<AppResult.Success<SourceConfigDocument>>(restarted.restoreLocalSelection())
                        assertEquals(11L, restarted.activeDocument().revision)
                        assertEquals(UpdateState.Origin.CACHE, restarted.diagnostics.value.origin)
                        assertEquals(listOf("alpha", "beta"), restarted.activeDocument().sources.map { it.api })
                        val byApi =
                            restarted.diagnostics.value.activeSources
                                .associateBy { it.api }
                        assertEquals(1L, byApi.getValue("alpha").sourceRevision)
                        assertEquals(2L, byApi.getValue("beta").sourceRevision)
                        assertEquals(1, restarted.diagnostics.value.inactiveSourceCount)

                        // Next refresh receives 304 NotModified -> retries lagging "alpha" and upgrades it to rev 2!
                        assertIs<AppResult.Success<SourceConfigDocument>>(restarted.refresh())
                        val afterRetry =
                            restarted.diagnostics.value.activeSources
                                .associateBy { it.api }
                        assertEquals(2L, afterRetry.getValue("alpha").sourceRevision)
                        assertEquals(2L, afterRetry.getValue("beta").sourceRevision)
                        assertEquals(null, restarted.diagnostics.value.lastSyncError)
                    } finally {
                        db.close()
                    }
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }

    private fun openRoomDb(dbFile: File): MangaDatabase {
        val base = BundledSQLiteDriver()
        val driver =
            object : SQLiteDriver by base {
                override fun open(fileName: String): SQLiteConnection {
                    val conn = base.open(fileName)
                    conn.execSQL("PRAGMA foreign_keys = ON")
                    return conn
                }
            }
        return Room
            .databaseBuilder<MangaDatabase>(name = dbFile.absolutePath)
            .addCallback(ReaderProgressConstraints)
            .setDriver(driver)
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()
    }

    private fun roomStore(db: MangaDatabase): RoomSourceCatalogStore =
        RoomSourceCatalogStore(
            catalogDao = db.sourceCatalogDao(),
            commits =
                RoomSourceSelectionCommit(
                    database = db,
                    catalog = db.sourceCatalogDao(),
                    projection = RoomSourceCatalogProjection(db.sourcesDao()),
                ),
            bundledJson = BUNDLED_FLOOR_JSON,
        )

    private fun strictVerifier(expected: Map<Pair<String, Long>, String>) =
        object : SourceCatalogSignatureVerifier {
            override fun verifyManifest(manifest: SignedSourceCatalogManifest): Boolean = true

            override fun verifySource(
                entry: SourceCatalogEntry,
                artifact: SourceRevisionArtifact,
            ): Boolean =
                entry.api == artifact.api &&
                    entry.sourceRevision == artifact.sourceRevision &&
                    entry.checksum == artifact.checksum &&
                    expected[entry.api to entry.sourceRevision] == entry.sourceSignature
        }

    private fun mapRemote(
        manifestResult: SourceCatalogManifestResult,
        artifacts: Map<String, SourceRevisionArtifact>,
    ) = object : RemoteSourceCatalog {
        override suspend fun fetchManifest(etag: String?): SourceCatalogManifestResult = manifestResult

        override suspend fun fetchSource(entry: SourceCatalogEntry): SourceRevisionArtifact =
            requireNotNull(artifacts[entry.api]) { "missing artifact ${entry.api}" }
    }

    private fun v3Entry(
        api: String,
        revision: Long,
        signature: String,
        lifecycle: String = "active",
        minEngineVersion: Int = 1,
    ) = SourceCatalogEntry(
        api = api,
        sourceRevision = revision,
        checksum = hexChecksum(revision),
        order = 0,
        lifecycle = lifecycle,
        engine = "generic",
        sourceSigningKeyId = "prod-key",
        sourceSignature = signature,
        minEngineVersion = minEngineVersion,
    )

    private fun v3Artifact(
        api: String,
        revision: Long,
    ) = SourceRevisionArtifact(
        api = api,
        sourceRevision = revision,
        checksum = hexChecksum(revision),
        canonVersion = "kcj-1",
        payload = """{"api":"$api","language":"en","baseUrl":"https://$api.test","engine":"generic"}""",
    )

    private fun v3Manifest(
        revision: Long,
        entries: List<SourceCatalogEntry>,
        previousRevision: Long? = null,
    ): SignedSourceCatalogManifest {
        val sourcesJson =
            entries
                .mapIndexed { idx, e ->
                    """{"api":"${e.api}","sourceRevision":${e.sourceRevision},"checksum":"${e.checksum}",""" +
                        """"order":$idx,"lifecycle":"${e.lifecycle}","engine":"${e.engine}",""" +
                        """"sourceSigningKeyId":"${e.sourceSigningKeyId}","sourceSignature":"${e.sourceSignature}",""" +
                        """"minEngineVersion":${e.minEngineVersion}}"""
                }.joinToString(",")
        val payload =
            """{"schemaVersion":2,"sourceSchemaVersion":1,"catalogRevision":$revision,""" +
                """"generatedAt":"2026-07-23T00:00:00Z","sources":[$sourcesJson],"removedSources":[]}"""
        return SignedSourceCatalogManifest(
            payload = payload,
            metadata =
                ConfigSignatureMetadata(
                    format = "kira-source-catalog-manifest-v1",
                    algorithm = "Ed25519",
                    keyId = "prod-key",
                    signatureBase64 = "manifest-sig",
                    revision = revision,
                    checksum = hexChecksum(revision),
                    createdAt = "2026-07-23T00:00:00Z",
                    previousRevision = previousRevision,
                    previousChecksum = previousRevision?.let(::hexChecksum),
                ),
        )
    }

    private fun hexChecksum(value: Long): String = value.toString(HEX_RADIX).padStart(CHECKSUM_LEN, '0')

    private object AcceptAllValidator : SourceConfigValidator {
        override fun validate(document: SourceConfigDocument): ValidationResult = ValidationResult.OK
    }

    private companion object {
        const val HEX_RADIX = 16
        const val CHECKSUM_LEN = 64
        const val BUNDLED_FLOOR_JSON =
            """{"schemaVersion":1,"revision":5,"sources":[{"api":"alpha","language":"en",""" +
                """"baseUrl":"https://alpha.test","engine":"generic"}]}"""
    }
}
