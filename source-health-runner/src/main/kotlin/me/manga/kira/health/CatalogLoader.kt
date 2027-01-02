package me.manga.kira.health

import androidx.room.Room
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.Dispatchers
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.ReaderProgressConstraints
import me.manga.kira.data.local.SourcesOriginConstraints
import me.manga.kira.sources.config.IncrementalSourceCatalogManager
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.engine.DefaultSourceConfigValidator
import me.manga.kira.sources.engine.DefaultStrategyRegistry
import me.manga.kira.sources.runtime.CONFIG_BACKED_SOURCES_JSON
import me.manga.kira.sources.runtime.Ed25519ConfigSignatureVerifier
import me.manga.kira.sources.runtime.KtorRemoteSourceCatalog
import me.manga.kira.sources.runtime.RoomSourceCatalogProjection
import me.manga.kira.sources.runtime.RoomSourceCatalogStore
import me.manga.kira.sources.runtime.RoomSourceSelectionCommit
import me.manga.kira.sources.runtime.SourceRemoteConfiguration
import java.io.File
import java.nio.file.Files

data class LoadedCatalog(
    val document: SourceConfigDocument,
    val origin: String,
    val remoteCatalog: RemoteSourceCatalog,
    val signatureVerifier: SourceCatalogSignatureVerifier,
    val httpClient: HttpClient?,
) : AutoCloseable {
    override fun close() {
        httpClient?.close()
    }
}

object CatalogLoader {
    fun parsePinnedKeys(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val pairs =
            raw.split(',').mapNotNull { entry ->
                val trimmed = entry.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) null else trimmed.substring(0, eq).trim() to trimmed.substring(eq + 1).trim()
            }
        return pairs.toMap()
    }

    @Suppress("LongMethod")
    suspend fun load(options: RunnerCliOptions): LoadedCatalog {
        val pinnedKeys = parsePinnedKeys(options.pinnedKeysRaw)
        val verifier = Ed25519ConfigSignatureVerifier(pinnedKeys)
        if (options.mode != RunnerMode.LIVE) {
            val bundled =
                when (val parsed = SourceConfigParser.parse(CONFIG_BACKED_SOURCES_JSON)) {
                    is AppResult.Success -> parsed.value
                    is AppResult.Failure -> error("Bundled config failed to parse: ${parsed.error}")
                }
            return LoadedCatalog(
                document = bundled,
                origin = "BUNDLED",
                remoteCatalog = UnavailableRemoteCatalog,
                signatureVerifier = verifier,
                httpClient = null,
            )
        }

        val remoteConfig =
            object : SourceRemoteConfiguration {
                override val baseUrl: String = options.catalogBaseUrl
                override val appVersion: String = options.appVersion
                override val pinnedPublicKeys: Map<String, String> = pinnedKeys
                override val enabled: Boolean = baseUrl.isNotBlank() && pinnedPublicKeys.isNotEmpty()
            }
        val httpClient = HttpClient(CIO)
        var ownershipTransferred = false
        val remoteCatalog = KtorRemoteSourceCatalog(httpClient, remoteConfig)

        val tempDir = Files.createTempDirectory("kira-catalog-load-").toFile()
        val dbFile = File(tempDir, "catalog.db")
        val db =
            Room
                .databaseBuilder<MangaDatabase>(name = dbFile.absolutePath)
                .addCallback(ReaderProgressConstraints)
                .addCallback(SourcesOriginConstraints)
                .setDriver(ForeignKeysEnforcingDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        return try {
            val store =
                RoomSourceCatalogStore(
                    catalogDao = db.sourceCatalogDao(),
                    commits =
                        RoomSourceSelectionCommit(
                            database = db,
                            catalog = db.sourceCatalogDao(),
                            projection = RoomSourceCatalogProjection(db.sourcesDao()),
                        ),
                    bundledJson = CONFIG_BACKED_SOURCES_JSON,
                )
            val manager =
                IncrementalSourceCatalogManager(
                    store = store,
                    verifier = verifier,
                    validator = DefaultSourceConfigValidator(DefaultStrategyRegistry()),
                    remote = remoteCatalog,
                )
            val refreshResult = manager.refresh(force = true)
            val diag = manager.diagnostics.value
            if (refreshResult is AppResult.Failure) {
                error(
                    "Live catalog refresh failed (origin=${diag.origin}, error=${refreshResult.error}, " +
                        "lastSyncError=${diag.lastSyncError})",
                )
            }
            if (remoteConfig.enabled && diag.origin.name != "REMOTE") {
                System.err.println(
                    "WARNING: --mode live did not activate REMOTE catalog (origin=${diag.origin}, " +
                        "lastSyncError=${diag.lastSyncError})",
                )
            }
            val doc = manager.activeDocument()
            val origin = diag.origin.name
            val loaded =
                LoadedCatalog(
                    document = doc,
                    origin = origin,
                    remoteCatalog = remoteCatalog,
                    signatureVerifier = verifier,
                    httpClient = httpClient,
                )
            ownershipTransferred = true
            loaded
        } finally {
            if (!ownershipTransferred) {
                runCatching { httpClient.close() }
            }
            runCatching { db.close() }
            tempDir.deleteRecursively()
        }
    }

    private object UnavailableRemoteCatalog : RemoteSourceCatalog {
        override suspend fun fetchManifest(etag: String?): SourceCatalogManifestResult {
            val result = SourceCatalogManifestResult.Unavailable
            return result
        }

        override suspend fun fetchSource(entry: SourceCatalogEntry): SourceRevisionArtifact {
            error("Offline/bundled mode does not fetch remote source revisions")
        }
    }
}
