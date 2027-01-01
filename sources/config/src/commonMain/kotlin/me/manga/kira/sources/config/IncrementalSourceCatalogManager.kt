package me.manga.kira.sources.config

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogDiagnostics
import me.manga.kira.sources.contracts.SourceCatalogDiagnosticsProvider
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogLimits
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/**
 * Manages verified bundled and signed remote source catalogs with O(1) domain activation.
 *
 * Host-independent canonical DB keys eliminate multi-table URL rewrites and download quiescence
 * locks on catalog activation: activating a catalog verifies Ed25519 signatures, enforces the
 * monotonic anti-rollback floor, persists verified manifests/artifacts (pruning history to active
 * + N-1), projects `sources` metadata, and publishes the active [SourceConfigDocument].
 */
class IncrementalSourceCatalogManager(
    private val store: SourceCatalogStore,
    verifier: SourceCatalogSignatureVerifier,
    validator: SourceConfigValidator,
    private val remote: RemoteSourceCatalog,
    private val onRejected: (String) -> Unit = {},
) : SourceUpdateManager, SourceCatalogDiagnosticsProvider {
    private val verification = SourceCatalogVerifier(store, verifier, validator, onRejected)
    private val bundled = verification.bundle()
    private val active = MutableStateFlow(bundled.document)
    private val catalogDiagnostics = MutableStateFlow(catalogDiagnostics(bundled, UpdateState.Origin.BUNDLED))
    private val updateState =
        MutableStateFlow<UpdateState>(UpdateState.Active(bundled.document.revision, UpdateState.Origin.BUNDLED))
    private val refreshLock = Mutex()
    private var retained: CatalogPublication? = null

    override val state: StateFlow<UpdateState> = updateState.asStateFlow()
    override val acceptedDocument: StateFlow<SourceConfigDocument> = active.asStateFlow()
    override val diagnostics: StateFlow<SourceCatalogDiagnostics> = catalogDiagnostics.asStateFlow()

    override fun activeDocument(): SourceConfigDocument = active.value

    override suspend fun refresh(): AppResult<SourceConfigDocument> = selectCatalog(fetchRemote = true, force = false)

    override suspend fun refresh(force: Boolean): AppResult<SourceConfigDocument> =
        selectCatalog(fetchRemote = true, force = force)

    override suspend fun restoreLocalSelection(): AppResult<SourceConfigDocument> =
        selectCatalog(fetchRemote = false, force = false)

    @Suppress("TooGenericExceptionCaught")
    private suspend fun selectCatalog(
        fetchRemote: Boolean,
        force: Boolean,
    ): AppResult<SourceConfigDocument> =
        refreshLock.withLock {
            updateState.value = UpdateState.Refreshing
            try {
                val base = loadLocalBase()
                activateAndPublish(base, advancesSignedFloor = false)
                if (fetchRemote) {
                    val result = remote.fetchManifest(base.etag, force)
                    if (result is SourceCatalogManifestResult.Modified) {
                        acceptRemote(result.manifest)
                    }
                }
                val currentOrigin = retained?.origin ?: UpdateState.Origin.BUNDLED
                updateState.value = UpdateState.Active(active.value.revision, currentOrigin)
                AppResult.Success(active.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onRejected("catalog refresh failed; retaining the complete previous execution catalog")
                updateState.value = UpdateState.Failed(REFRESH_FAILED)
                AppResult.Failure(AppError.Unexpected(REFRESH_FAILED, failure))
            }
        }

    private suspend fun loadLocalBase(): CatalogPublication {
        val warm = retained
        if (warm != null) return warm
        val cached =
            store
                .readActive()
                ?.let(verification::stored)
                ?.takeIf { it.document.revision > bundled.document.revision }
        return if (cached != null) {
            CatalogPublication(cached, UpdateState.Origin.CACHE)
        } else {
            CatalogPublication(bundled, UpdateState.Origin.BUNDLED)
        }
    }

    private suspend fun acceptRemote(signed: SignedSourceCatalogManifest) {
        val current = retained ?: CatalogPublication(bundled, UpdateState.Origin.BUNDLED)
        val manifest = verification.manifest(signed) ?: return
        val floor = store.readAcceptanceFloor()
        val accepted = acceptedManifest(floor)
        if (!eligible(signed, manifest, floor, accepted)) return
        val evolutionBase =
            if (floor?.catalogRevision == manifest.catalogRevision) {
                manifest
            } else {
                accepted ?: current.catalog.manifest
            }
        val errors = catalogEvolutionErrors(manifest, evolutionBase, current.catalog.document)
        if (errors.isNotEmpty()) {
            onRejected(errors.joinToString())
            return
        }
        val activeEntries = manifest.sources.filter { it.lifecycle == "active" }
        val artifacts = fetchRequiredSources(activeEntries, signed.payload)
        val catalog = verification.stored(StoredSourceCatalog(signed, artifacts)) ?: return
        activateAndPublish(CatalogPublication(catalog, UpdateState.Origin.REMOTE), advancesSignedFloor = true)
    }

    private fun eligible(
        signed: SignedSourceCatalogManifest,
        manifest: SourceCatalogManifest,
        floor: SourceCatalogAcceptanceFloor?,
        accepted: SourceCatalogManifest?,
    ): Boolean =
        when {
            manifest.catalogRevision <= bundled.document.revision -> false
            floor == null -> true
            manifest.catalogRevision < floor.catalogRevision -> false
            manifest.catalogRevision == floor.catalogRevision -> signed.metadata.checksum == floor.checksum
            else -> accepted != null && chainAdvances(signed, floor)
        }

    private suspend fun acceptedManifest(floor: SourceCatalogAcceptanceFloor?): SourceCatalogManifest? {
        if (floor == null) return null
        val signed = store.readAcceptedManifest() ?: return null
        val matchesFloor =
            signed.metadata.revision == floor.catalogRevision &&
                signed.metadata.checksum == floor.checksum
        return if (matchesFloor) verification.manifest(signed) else null
    }

    private suspend fun fetchRequiredSources(
        entries: List<SourceCatalogEntry>,
        manifest: String,
    ): List<SourceRevisionArtifact> =
        coroutineScope {
            val artifacts = mutableListOf<SourceRevisionArtifact>()
            for (chunk in entries.chunked(MAX_PARALLEL_DOWNLOADS)) {
                val batch = chunk.map { entry -> async { fetchRequiredSource(entry) } }.awaitAll()
                requireArtifactBudget(artifacts + batch, manifest)
                artifacts += batch
            }
            artifacts
        }

    private suspend fun fetchRequiredSource(entry: SourceCatalogEntry): SourceRevisionArtifact {
        val cached = store.findSource(entry.api, entry.sourceRevision, entry.checksum)
        return if (cached != null && verification.source(entry, cached) != null) {
            cached
        } else {
            remote.fetchSource(entry).also {
                require(verification.source(entry, it) != null) { "source revision signature verification failed" }
            }
        }
    }

    private suspend fun activateAndPublish(
        publication: CatalogPublication,
        advancesSignedFloor: Boolean,
    ) {
        store.activateCatalog(
            document = publication.catalog.document,
            stored = publication.catalog.stored,
            manifest = publication.catalog.manifest,
            advancesSignedFloor = advancesSignedFloor,
        )
        retained = publication
        active.value = publication.catalog.document
        catalogDiagnostics.value = catalogDiagnostics(publication.catalog, publication.origin)
    }

    private data class CatalogPublication(
        val catalog: VerifiedCatalog,
        val origin: UpdateState.Origin,
    ) {
        val etag: String?
            get() = catalog.stored?.manifest?.metadata?.checksum
    }

    private companion object {
        const val REFRESH_FAILED = "source catalog refresh failed"
        const val MAX_PARALLEL_DOWNLOADS = 4
    }
}

private fun requireArtifactBudget(
    artifacts: List<SourceRevisionArtifact>,
    manifest: String,
) {
    require(artifacts.all { bounded(it.payload, SourceCatalogLimits.ARTIFACT_BYTES) })
    val bytes =
        manifest.encodeToByteArray().size.toLong() +
            artifacts.sumOf { it.payload.encodeToByteArray().size.toLong() }
    require(bytes <= SourceCatalogLimits.EVIDENCE_BYTES)
}
