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
import me.manga.kira.sources.contracts.SourceCatalogEngineCapabilities
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogErrorCategory
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceCatalogRateLimitedException
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceCatalogSyncError
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.SourceSyncStatus
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Manages verified bundled and signed remote source catalogs with two-layer fail-closed isolation:
 *
 * - **Layer 1 (Manifest Authority):** Verifies Ed25519 manifest signature, monotonic anti-rollback
 *   floor (with self-healing when the cached manifest body is missing/corrupt while the floor
 *   exists), and manifest-level lifecycle kill-switches (`disabled`/`retired`/`removed`).
 * - **Layer 2 (Per-Source Isolation):** Processes each active entry independently (never letting
 *   one failing source abort sibling `async` tasks): enforces per-source monotonic revision floor,
 *   checks local engine/capability compatibility (falling back to a signed `fallback` revision or
 *   retaining the previously accepted revision), verifies per-source Ed25519 signature + SHA-256,
 *   and runs per-source validation (`validateSingleSource`).
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class IncrementalSourceCatalogManager(
    private val store: SourceCatalogStore,
    verifier: SourceCatalogSignatureVerifier,
    private val validator: SourceConfigValidator,
    private val remote: RemoteSourceCatalog,
    private val onRejected: (String) -> Unit = {},
    private val localEngineVersion: Int = SourceCatalogEngineCapabilities.LOCAL_ENGINE_VERSION,
    private val supportedCapabilities: Set<String> = SourceCatalogEngineCapabilities.SUPPORTED_CAPABILITIES,
    private val wallClockIso: () -> String = ::currentIsoTimestamp,
) : SourceUpdateManager,
    SourceCatalogDiagnosticsProvider {
    private val verification =
        SourceCatalogVerifier(
            store = store,
            signatures = verifier,
            validator = validator,
            rejected = onRejected,
            localEngineVersion = localEngineVersion,
            supportedCapabilities = supportedCapabilities,
        )
    private val bundled = verification.bundle()
    private val active = MutableStateFlow(bundled.document)
    private var runtimeState = DiagnosticsRuntimeState(engineVersion = localEngineVersion)
    private val catalogDiagnostics =
        MutableStateFlow(catalogDiagnostics(bundled, UpdateState.Origin.BUNDLED, runtimeState))
    private val updateState =
        MutableStateFlow<UpdateState>(UpdateState.Active(bundled.document.revision, UpdateState.Origin.BUNDLED))
    private val refreshLock = Mutex()
    private var retained: CatalogPublication? = null
    private val activeSourceFloors = mutableMapOf<String, SourceRevisionFloor>()
    private val quarantinedSources = mutableSetOf<QuarantinedSourceKey>()

    override val state: StateFlow<UpdateState> = updateState.asStateFlow()
    override val acceptedDocument: StateFlow<SourceConfigDocument> = active.asStateFlow()
    override val diagnostics: StateFlow<SourceCatalogDiagnostics> = catalogDiagnostics.asStateFlow()

    override fun activeDocument(): SourceConfigDocument = active.value

    internal fun recordNextScheduledRefreshAt(isoTimestamp: String?) {
        runtimeState = runtimeState.copy(nextScheduledRefreshAt = isoTimestamp)
        publishDiagnostics()
    }

    override suspend fun refresh(): AppResult<SourceConfigDocument> = selectCatalog(fetchRemote = true, force = false)

    override suspend fun refresh(force: Boolean): AppResult<SourceConfigDocument> =
        selectCatalog(
            fetchRemote = true,
            force = force,
        )

    override suspend fun restoreLocalSelection(): AppResult<SourceConfigDocument> =
        selectCatalog(
            fetchRemote = false,
            force = false,
        )

    @Suppress("TooGenericExceptionCaught")
    private suspend fun selectCatalog(
        fetchRemote: Boolean,
        force: Boolean,
    ): AppResult<SourceConfigDocument> =
        refreshLock.withLock {
            updateState.value = UpdateState.Refreshing
            if (fetchRemote) {
                runtimeState = runtimeState.copy(lastAttemptAt = wallClockIso())
            }
            try {
                val base = loadLocalBase()
                activateAndPublish(base, advancesSignedFloor = false)
                val remoteOutcome =
                    if (fetchRemote) {
                        fetchAndApplyRemote(base, force)
                    } else {
                        RemoteSyncOutcome.Success
                    }
                finishSelection(remoteOutcome)
            } catch (cancelled: CancellationException) {
                val currentOrigin = retained?.origin ?: UpdateState.Origin.BUNDLED
                updateState.value = UpdateState.Active(active.value.revision, currentOrigin)
                throw cancelled
            } catch (failure: Exception) {
                recordFailureAndFail(failure)
            }
        }

    private suspend fun fetchAndApplyRemote(
        base: CatalogPublication,
        force: Boolean,
    ): RemoteSyncOutcome {
        val pendingRetry = hasPendingRejectedSources(base, ignoreQuarantine = force)
        return when (val result = remote.fetchManifest(base.etag, force)) {
            SourceCatalogManifestResult.Unavailable -> {
                if (!pendingRetry) {
                    runtimeState = runtimeState.copy(lastSuccessAt = wallClockIso(), lastSyncError = null)
                    publishDiagnostics()
                }
                RemoteSyncOutcome.Success
            }
            SourceCatalogManifestResult.NotModified -> {
                if (pendingRetry && base.catalog.stored != null) {
                    acceptRemote(base.catalog.stored.manifest)
                } else {
                    runtimeState = runtimeState.copy(lastSuccessAt = wallClockIso(), lastSyncError = null)
                    publishDiagnostics()
                    RemoteSyncOutcome.Success
                }
            }
            is SourceCatalogManifestResult.Modified -> acceptRemote(result.manifest)
        }
    }

    private fun hasPendingRejectedSources(
        base: CatalogPublication,
        ignoreQuarantine: Boolean,
    ): Boolean {
        val manifest = base.catalog.manifest
        val activeManifestTargets =
            manifest
                ?.sources
                ?.filter { it.lifecycle == "active" }
                ?.mapNotNull { entry -> resolveCompatibleTarget(entry)?.let { entry.api to it } }
                ?.toMap()
                .orEmpty()
        val hasUnquarantinedRejected =
            runtimeState.sourceOutcomes.any { (api, outcome) ->
                if (outcome.status != SourceSyncStatus.REJECTED) return@any false
                val target = activeManifestTargets[api]
                ignoreQuarantine || target == null || !isQuarantined(target)
            }
        val hasLaggingActive =
            activeManifestTargets.any { (api, target) ->
                if (!ignoreQuarantine && isQuarantined(target)) return@any false
                val effective = base.catalog.effectiveEntriesByApi[api]
                val sameRevMismatch =
                    effective != null &&
                        effective.sourceRevision == target.sourceRevision &&
                        effective.checksum != target.checksum
                effective == null || effective.sourceRevision < target.sourceRevision || sameRevMismatch
            }
        return hasUnquarantinedRejected || hasLaggingActive
    }

    private fun isQuarantined(entry: SourceCatalogEntry): Boolean =
        QuarantinedSourceKey(entry.api, entry.sourceRevision, entry.checksum) in quarantinedSources

    private fun resolveCompatibleTarget(entry: SourceCatalogEntry): SourceCatalogEntry? =
        if (isEntryCompatible(entry, localEngineVersion, supportedCapabilities)) {
            entry
        } else {
            entry.asFallbackEntry()?.takeIf { it.minEngineVersion <= localEngineVersion }
        }

    private fun finishSelection(outcome: RemoteSyncOutcome): AppResult<SourceConfigDocument> =
        when (outcome) {
            RemoteSyncOutcome.Success -> {
                val currentOrigin = retained?.origin ?: UpdateState.Origin.BUNDLED
                updateState.value = UpdateState.Active(active.value.revision, currentOrigin)
                AppResult.Success(active.value)
            }
            is RemoteSyncOutcome.Failed -> {
                onRejected(outcome.syncError.reason)
                runtimeState = runtimeState.copy(lastSyncError = outcome.syncError)
                publishDiagnostics()
                updateState.value = UpdateState.Failed(REFRESH_FAILED)
                AppResult.Failure(AppError.Unexpected(REFRESH_FAILED, outcome.cause))
            }
        }

    private fun recordFailureAndFail(failure: Exception): AppResult<SourceConfigDocument> {
        onRejected("catalog refresh failed; retaining the complete previous execution catalog")
        runtimeState = runtimeState.copy(lastSyncError = classifyException(failure))
        publishDiagnostics()
        updateState.value = UpdateState.Failed(REFRESH_FAILED)
        return AppResult.Failure(AppError.Unexpected(REFRESH_FAILED, failure))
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
            seedSourceFloors(cached.effectiveEntriesByApi.values)
            CatalogPublication(cached, UpdateState.Origin.CACHE)
        } else {
            CatalogPublication(bundled, UpdateState.Origin.BUNDLED)
        }
    }

    private suspend fun acceptRemote(signed: SignedSourceCatalogManifest): RemoteSyncOutcome {
        val current = retained ?: CatalogPublication(bundled, UpdateState.Origin.BUNDLED)
        val manifest = verification.manifest(signed)
        val floor = if (manifest != null) store.readAcceptanceFloor() else null
        val accepted = if (manifest != null) acceptedManifest(floor) else null
        return when {
            manifest == null ->
                recordManifestRejection(SourceCatalogErrorCategory.SIGNATURE, "manifest verification failed")
            !eligible(signed, manifest, floor) ->
                recordManifestRejection(
                    SourceCatalogErrorCategory.ROLLBACK,
                    "catalog revision ${manifest.catalogRevision} rejected by anti-rollback floor",
                )
            else -> acceptVerifiedManifest(signed, manifest, floor, accepted, current)
        }
    }

    private suspend fun acceptVerifiedManifest(
        signed: SignedSourceCatalogManifest,
        manifest: SourceCatalogManifest,
        floor: SourceCatalogAcceptanceFloor?,
        accepted: SourceCatalogManifest?,
        current: CatalogPublication,
    ): RemoteSyncOutcome {
        val evolutionErrors = checkManifestEvolution(manifest, floor, accepted, current)
        return if (evolutionErrors.isNotEmpty()) {
            val reason = evolutionErrors.joinToString()
            onRejected(reason)
            recordManifestRejection(SourceCatalogErrorCategory.VALIDATION, reason)
        } else {
            val activeEntries = manifest.sources.filter { it.lifecycle == "active" }
            val isolated = processActiveEntries(activeEntries, current, accepted)
            applyIsolatedResult(signed, manifest, isolated, current, accepted)
        }
    }

    private fun checkManifestEvolution(
        manifest: SourceCatalogManifest,
        floor: SourceCatalogAcceptanceFloor?,
        accepted: SourceCatalogManifest?,
        current: CatalogPublication,
    ): List<String> {
        val selfHealingWithoutManifest =
            floor != null && accepted == null && manifest.catalogRevision > floor.catalogRevision
        if (selfHealingWithoutManifest) return emptyList()
        val evolutionBase =
            if (floor?.catalogRevision == manifest.catalogRevision) {
                manifest
            } else {
                accepted ?: current.catalog.manifest
            }
        return catalogEvolutionErrors(manifest, evolutionBase, current.catalog.document)
    }

    private fun recordManifestRejection(
        category: SourceCatalogErrorCategory,
        reason: String,
    ): RemoteSyncOutcome {
        runtimeState = runtimeState.copy(lastSyncError = SourceCatalogSyncError(category, reason))
        publishDiagnostics()
        return RemoteSyncOutcome.Success
    }

    private fun eligible(
        signed: SignedSourceCatalogManifest,
        manifest: SourceCatalogManifest,
        floor: SourceCatalogAcceptanceFloor?,
    ): Boolean =
        when {
            manifest.catalogRevision <= bundled.document.revision -> false
            floor == null -> true
            manifest.catalogRevision < floor.catalogRevision -> false
            manifest.catalogRevision == floor.catalogRevision -> signed.metadata.checksum == floor.checksum
            else -> chainAdvances(signed, floor)
        }

    private suspend fun acceptedManifest(floor: SourceCatalogAcceptanceFloor?): SourceCatalogManifest? {
        if (floor == null) return null
        val signed = store.readAcceptedManifest() ?: return null
        val matchesFloor =
            signed.metadata.revision == floor.catalogRevision &&
                signed.metadata.checksum == floor.checksum
        return if (matchesFloor) verification.manifest(signed) else null
    }

    private suspend fun processActiveEntries(
        entries: List<SourceCatalogEntry>,
        current: CatalogPublication,
        accepted: SourceCatalogManifest?,
    ): List<EntryOutcome> {
        val priorFloors = buildPriorSourceFloors(current, accepted)
        val priorConfigs =
            current.catalog.document.sources
                .associateBy { it.api }
        val priorArtifacts =
            current.catalog.stored
                ?.sources
                ?.associateBy { it.api }
                .orEmpty()
        val priorEntries = current.catalog.effectiveEntriesByApi
        return coroutineScope {
            val results = mutableListOf<EntryOutcome>()
            for (chunk in entries.chunked(MAX_PARALLEL_DOWNLOADS)) {
                val batch =
                    chunk
                        .map { entry ->
                            async {
                                val prior =
                                    PriorSourceSnapshot(
                                        config = priorConfigs[entry.api],
                                        artifact = priorArtifacts[entry.api],
                                        entry = priorEntries[entry.api],
                                    )
                                evaluateSingleEntry(
                                    entry = entry,
                                    priorFloor = priorFloors[entry.api],
                                    prior = prior,
                                )
                            }
                        }.awaitAll()
                results += batch
            }
            results
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun evaluateSingleEntry(
        entry: SourceCatalogEntry,
        priorFloor: SourceRevisionFloor?,
        prior: PriorSourceSnapshot,
    ): EntryOutcome {
        val rollbackError = checkSourceFloor(entry.sourceRevision, entry.checksum, priorFloor)
        if (rollbackError != null) {
            return rejectedOutcome(
                entry = entry,
                category = SourceCatalogErrorCategory.ROLLBACK,
                reason = rollbackError,
                prior = prior,
            )
        }
        return if (isEntryCompatible(entry, localEngineVersion, supportedCapabilities)) {
            fetchAndVerifyEntry(
                candidate = entry,
                status = SourceSyncStatus.UP_TO_DATE,
                detail = null,
                prior = prior,
            )
        } else {
            evaluateIncompatibleEntry(entry, priorFloor, prior)
        }
    }

    private suspend fun evaluateIncompatibleEntry(
        entry: SourceCatalogEntry,
        priorFloor: SourceRevisionFloor?,
        prior: PriorSourceSnapshot,
    ): EntryOutcome {
        val fallbackEntry =
            entry
                .asFallbackEntry()
                ?.takeIf { it.minEngineVersion <= localEngineVersion }
        if (fallbackEntry != null) {
            val floorError = checkSourceFloor(fallbackEntry.sourceRevision, fallbackEntry.checksum, priorFloor)
            if (floorError == null) {
                val detail =
                    "Using signed fallback rev ${fallbackEntry.sourceRevision} " +
                        "(primary requires engine ${entry.minEngineVersion})"
                return fetchAndVerifyEntry(
                    candidate = fallbackEntry,
                    status = SourceSyncStatus.FALLBACK_ACTIVE,
                    detail = detail,
                    prior = prior,
                )
            }
        }
        val detail =
            "Requires engine ${entry.minEngineVersion}" +
                if (entry.requiredCapabilities.isNotEmpty()) {
                    " (${entry.requiredCapabilities.joinToString()})"
                } else {
                    ""
                }
        return EntryOutcome.KeptPrevious(
            entry = entry,
            status = SourceSyncStatus.INCOMPATIBLE_KEPT_PREVIOUS,
            detail = detail,
            priorConfig = prior.config?.copy(lifecycle = entry.lifecycle, priority = entry.order),
            priorArtifact = prior.artifact,
            priorEntry = prior.entry,
            changedFromPrior =
                prior.entry == null ||
                    prior.config?.priority != entry.order ||
                    prior.config?.lifecycle != entry.lifecycle,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchAndVerifyEntry(
        candidate: SourceCatalogEntry,
        status: SourceSyncStatus,
        detail: String?,
        prior: PriorSourceSnapshot,
    ): EntryOutcome =
        when (val fetchResult = fetchArtifactSafely(candidate)) {
            is ArtifactFetchResult.Failed -> {
                val classified = classifyException(fetchResult.cause)
                rejectedOutcome(
                    entry = candidate,
                    category = classified.category,
                    reason = classified.reason,
                    prior = prior,
                    fetchCause = fetchResult.cause,
                )
            }
            is ArtifactFetchResult.Loaded ->
                verifyLoadedArtifact(candidate, fetchResult.artifact, status, detail, prior)
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchArtifactSafely(candidate: SourceCatalogEntry): ArtifactFetchResult =
        try {
            ArtifactFetchResult.Loaded(fetchOrLoadArtifact(candidate))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ArtifactFetchResult.Failed(failure)
        }

    private fun verifyLoadedArtifact(
        candidate: SourceCatalogEntry,
        artifact: SourceRevisionArtifact,
        status: SourceSyncStatus,
        detail: String?,
        prior: PriorSourceSnapshot,
    ): EntryOutcome {
        val config = verification.source(candidate, artifact)
        val validation = config?.let(validator::validateSingleSource)
        return when {
            config == null ->
                rejectedOutcome(
                    entry = candidate,
                    category = SourceCatalogErrorCategory.SIGNATURE,
                    reason = "source revision signature verification failed",
                    prior = prior,
                )
            validation == null || !validation.isValid ->
                rejectedOutcome(
                    entry = candidate,
                    category = SourceCatalogErrorCategory.VALIDATION,
                    reason =
                        validation
                            ?.errors
                            ?.joinToString()
                            .orEmpty()
                            .ifBlank { "source validation failed" },
                    prior = prior,
                )
            else ->
                EntryOutcome.Activated(
                    config = config,
                    artifact = artifact,
                    effectiveEntry = candidate,
                    status = status,
                    detail = detail,
                    changedFromPrior =
                        prior.entry == null ||
                            prior.entry.sourceRevision != candidate.sourceRevision ||
                            prior.entry.checksum != candidate.checksum,
                )
        }
    }

    private suspend fun fetchOrLoadArtifact(entry: SourceCatalogEntry): SourceRevisionArtifact {
        val cached = store.findSource(entry.api, entry.sourceRevision, entry.checksum)
        return if (cached != null && verification.source(entry, cached) != null) {
            cached
        } else {
            remote.fetchSource(entry)
        }
    }

    private suspend fun applyIsolatedResult(
        signed: SignedSourceCatalogManifest,
        manifest: SourceCatalogManifest,
        outcomes: List<EntryOutcome>,
        current: CatalogPublication,
        accepted: SourceCatalogManifest?,
    ): RemoteSyncOutcome {
        val rejected = outcomes.filterIsInstance<EntryOutcome.Rejected>()
        rejected.forEach { rejection ->
            onRejected("${rejection.entry.api}: ${rejection.reason}")
            if (rejection.fetchCause == null && rejection.category in DETERMINISTIC_REJECTION_CATEGORIES) {
                quarantinedSources +=
                    QuarantinedSourceKey(
                        api = rejection.entry.api,
                        sourceRevision = rejection.entry.sourceRevision,
                        checksum = rejection.entry.checksum,
                    )
            }
        }
        outcomes.filterIsInstance<EntryOutcome.Activated>().forEach { activated ->
            quarantinedSources.removeAll { it.api == activated.api }
        }
        val hasTransientFetchFailure = rejected.any { it.fetchCause != null }
        val hasKeptPreviousChange = outcomes.any { it is EntryOutcome.KeptPrevious && it.changedFromPrior }
        val hasProgress =
            hasLifecycleKillSwitch(manifest, current, accepted) ||
                outcomes.any { it is EntryOutcome.Activated && it.changedFromPrior } ||
                (hasKeptPreviousChange && !hasTransientFetchFailure)
        val sourceOutcomes = buildSourceOutcomesMap(outcomes)

        return if (rejected.isNotEmpty() && !hasProgress) {
            runtimeState = runtimeState.copy(sourceOutcomes = sourceOutcomes)
            val first = rejected.first()
            if (first.fetchCause != null) {
                RemoteSyncOutcome.Failed(SourceCatalogSyncError(first.category, first.reason), first.fetchCause)
            } else {
                recordManifestRejection(first.category, first.reason)
            }
        } else {
            commitIsolatedCatalog(signed, manifest, outcomes, rejected, sourceOutcomes)
        }
    }

    @Suppress("LongMethod")
    private suspend fun commitIsolatedCatalog(
        signed: SignedSourceCatalogManifest,
        manifest: SourceCatalogManifest,
        outcomes: List<EntryOutcome>,
        rejected: List<EntryOutcome.Rejected>,
        sourceOutcomes: Map<String, SourceSyncMetadata>,
    ): RemoteSyncOutcome {
        val configs = outcomes.mapNotNull { it.activeConfig }
        val artifacts = outcomes.mapNotNull { it.activeArtifact }
        val effectiveEntries = outcomes.mapNotNull { it.activeEffectiveEntry }.associateBy { it.api }
        val activeManifestEntries = manifest.sources.filter { it.lifecycle == "active" }
        val allMatchPrimary =
            activeManifestEntries.all { entry ->
                val effective = effectiveEntries[entry.api]
                effective != null &&
                    effective.sourceRevision == entry.sourceRevision &&
                    effective.checksum == entry.checksum
            }
        val stored =
            StoredSourceCatalog(
                manifest = signed,
                sources = artifacts,
                effectiveEntries = if (allMatchPrimary) emptyList() else effectiveEntries.values.toList(),
            )
        val document =
            SourceConfigDocument(
                schemaVersion = manifest.sourceSchemaVersion,
                generatedAt = manifest.generatedAt,
                revision = manifest.catalogRevision,
                sources = configs,
            )
        val validation = if (boundedStoredEvidence(stored)) validator.validate(document) else null
        return when {
            validation == null ->
                recordManifestRejection(
                    SourceCatalogErrorCategory.VALIDATION,
                    "catalog evidence exceeds local budget",
                )
            !validation.isValid -> {
                val reason = validation.errors.joinToString().ifBlank { "catalog validation failed" }
                onRejected(reason)
                recordManifestRejection(SourceCatalogErrorCategory.VALIDATION, reason)
            }
            else -> {
                val verifiedCatalog =
                    VerifiedCatalog(
                        document = document,
                        stored = stored,
                        manifest = manifest,
                        effectiveEntriesByApi = effectiveEntries,
                    )
                val firstRejection = rejected.firstOrNull()
                runtimeState =
                    runtimeState.copy(
                        lastSuccessAt = wallClockIso(),
                        lastSyncError = firstRejection?.let { SourceCatalogSyncError(it.category, it.reason) },
                        sourceOutcomes = sourceOutcomes,
                    )
                seedSourceFloors(effectiveEntries.values)
                activateAndPublish(
                    publication = CatalogPublication(verifiedCatalog, UpdateState.Origin.REMOTE),
                    advancesSignedFloor = true,
                )
                RemoteSyncOutcome.Success
            }
        }
    }

    private fun hasLifecycleKillSwitch(
        manifest: SourceCatalogManifest,
        current: CatalogPublication,
        accepted: SourceCatalogManifest?,
    ): Boolean {
        val previousActiveApis =
            current.catalog.document.sources
                .mapTo(hashSetOf()) { it.api }
        val newActiveApis = manifest.sources.filter { it.lifecycle == "active" }.mapTo(hashSetOf()) { it.api }
        val deactivatedAny = previousActiveApis.any { it !in newActiveApis }
        val previousRemoved = accepted?.removedSources?.mapTo(hashSetOf()) { it.api }.orEmpty()
        val newRemoved = manifest.removedSources.mapTo(hashSetOf()) { it.api }
        val previousInactive =
            accepted
                ?.sources
                ?.filter { it.lifecycle != "active" }
                ?.mapTo(hashSetOf()) { it.api }
                .orEmpty()
        val newInactive = manifest.sources.filter { it.lifecycle != "active" }.mapTo(hashSetOf()) { it.api }
        return deactivatedAny || !previousRemoved.containsAll(newRemoved) || !previousInactive.containsAll(newInactive)
    }

    private fun buildPriorSourceFloors(
        current: CatalogPublication,
        accepted: SourceCatalogManifest?,
    ): Map<String, SourceRevisionFloor> {
        val floors = LinkedHashMap<String, SourceRevisionFloor>(activeSourceFloors)
        accepted?.sources?.forEach { entry ->
            if (entry.api !in floors) {
                floors[entry.api] = SourceRevisionFloor(entry.sourceRevision, entry.checksum)
            }
        }
        current.catalog.effectiveEntriesByApi.values.forEach { entry ->
            floors[entry.api] = SourceRevisionFloor(entry.sourceRevision, entry.checksum)
        }
        return floors
    }

    private fun seedSourceFloors(entries: Collection<SourceCatalogEntry>) {
        entries.forEach { entry ->
            val current = activeSourceFloors[entry.api]
            if (current == null || entry.sourceRevision >= current.sourceRevision) {
                activeSourceFloors[entry.api] = SourceRevisionFloor(entry.sourceRevision, entry.checksum)
            }
        }
    }

    private fun checkSourceFloor(
        candidateRevision: Long,
        candidateChecksum: String,
        priorFloor: SourceRevisionFloor?,
    ): String? =
        when {
            priorFloor == null -> null
            candidateRevision < priorFloor.sourceRevision -> "source revision rollback is forbidden"
            candidateRevision == priorFloor.sourceRevision && candidateChecksum != priorFloor.checksum ->
                "immutable source revision checksum changed"
            else -> null
        }

    private fun buildSourceOutcomesMap(outcomes: List<EntryOutcome>): Map<String, SourceSyncMetadata> =
        outcomes.associate { outcome ->
            outcome.api to
                SourceSyncMetadata(
                    status = outcome.syncStatus,
                    detail = outcome.syncDetail,
                    effectiveEntry = outcome.activeEffectiveEntry,
                )
        }

    private fun rejectedOutcome(
        entry: SourceCatalogEntry,
        category: SourceCatalogErrorCategory,
        reason: String,
        prior: PriorSourceSnapshot,
        fetchCause: Exception? = null,
    ): EntryOutcome.Rejected =
        EntryOutcome.Rejected(
            entry = entry,
            category = category,
            reason = reason,
            priorConfig = prior.config?.copy(lifecycle = entry.lifecycle, priority = entry.order),
            priorArtifact = prior.artifact,
            priorEntry = prior.entry,
            fetchCause = fetchCause,
        )

    private fun classifyException(failure: Exception): SourceCatalogSyncError =
        when (failure) {
            is SourceCatalogRateLimitedException ->
                SourceCatalogSyncError(
                    SourceCatalogErrorCategory.RATE_LIMITED,
                    failure.message ?: "catalog rate limited (HTTP ${failure.statusCode})",
                )
            else ->
                SourceCatalogSyncError(
                    SourceCatalogErrorCategory.NETWORK,
                    failure.message?.takeIf(String::isNotBlank) ?: REFRESH_FAILED,
                )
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
        publishDiagnostics()
    }

    private fun publishDiagnostics() {
        val current = retained ?: CatalogPublication(bundled, UpdateState.Origin.BUNDLED)
        catalogDiagnostics.value = catalogDiagnostics(current.catalog, current.origin, runtimeState)
    }

    private data class SourceRevisionFloor(
        val sourceRevision: Long,
        val checksum: String,
    )

    private sealed interface RemoteSyncOutcome {
        data object Success : RemoteSyncOutcome

        data class Failed(
            val syncError: SourceCatalogSyncError,
            val cause: Exception,
        ) : RemoteSyncOutcome
    }

    private sealed interface EntryOutcome {
        val api: String
        val syncStatus: SourceSyncStatus
        val syncDetail: String?
        val activeConfig: SourceConfig?
        val activeArtifact: SourceRevisionArtifact?
        val activeEffectiveEntry: SourceCatalogEntry?

        data class Activated(
            val config: SourceConfig,
            val artifact: SourceRevisionArtifact,
            val effectiveEntry: SourceCatalogEntry,
            val status: SourceSyncStatus,
            val detail: String?,
            val changedFromPrior: Boolean,
        ) : EntryOutcome {
            override val api: String get() = effectiveEntry.api
            override val syncStatus: SourceSyncStatus get() = status
            override val syncDetail: String? get() = detail
            override val activeConfig: SourceConfig get() = config
            override val activeArtifact: SourceRevisionArtifact get() = artifact
            override val activeEffectiveEntry: SourceCatalogEntry get() = effectiveEntry
        }

        data class KeptPrevious(
            val entry: SourceCatalogEntry,
            val status: SourceSyncStatus,
            val detail: String,
            val priorConfig: SourceConfig?,
            val priorArtifact: SourceRevisionArtifact?,
            val priorEntry: SourceCatalogEntry?,
            val changedFromPrior: Boolean = false,
        ) : EntryOutcome {
            override val api: String get() = entry.api
            override val syncStatus: SourceSyncStatus get() = status
            override val syncDetail: String get() = detail
            override val activeConfig: SourceConfig? get() = priorConfig
            override val activeArtifact: SourceRevisionArtifact? get() = priorArtifact
            override val activeEffectiveEntry: SourceCatalogEntry? get() = priorEntry
        }

        data class Rejected(
            val entry: SourceCatalogEntry,
            val category: SourceCatalogErrorCategory,
            val reason: String,
            val priorConfig: SourceConfig?,
            val priorArtifact: SourceRevisionArtifact?,
            val priorEntry: SourceCatalogEntry?,
            val fetchCause: Exception? = null,
        ) : EntryOutcome {
            override val api: String get() = entry.api
            override val syncStatus: SourceSyncStatus get() = SourceSyncStatus.REJECTED
            override val syncDetail: String get() = reason
            override val activeConfig: SourceConfig? get() = priorConfig
            override val activeArtifact: SourceRevisionArtifact? get() = priorArtifact
            override val activeEffectiveEntry: SourceCatalogEntry? get() = priorEntry
        }
    }

    private data class PriorSourceSnapshot(
        val config: SourceConfig?,
        val artifact: SourceRevisionArtifact?,
        val entry: SourceCatalogEntry?,
    )

    private sealed interface ArtifactFetchResult {
        data class Loaded(
            val artifact: SourceRevisionArtifact,
        ) : ArtifactFetchResult

        data class Failed(
            val cause: Exception,
        ) : ArtifactFetchResult
    }

    private data class CatalogPublication(
        val catalog: VerifiedCatalog,
        val origin: UpdateState.Origin,
    ) {
        val etag: String?
            get() =
                catalog.stored
                    ?.manifest
                    ?.metadata
                    ?.checksum
    }

    private data class QuarantinedSourceKey(
        val api: String,
        val sourceRevision: Long,
        val checksum: String,
    )

    private companion object {
        const val REFRESH_FAILED = "source catalog refresh failed"
        const val MAX_PARALLEL_DOWNLOADS = 4
        val DETERMINISTIC_REJECTION_CATEGORIES =
            setOf(
                SourceCatalogErrorCategory.SIGNATURE,
                SourceCatalogErrorCategory.VALIDATION,
                SourceCatalogErrorCategory.ROLLBACK,
            )
    }
}

@OptIn(ExperimentalTime::class)
private fun currentIsoTimestamp(): String = Clock.System.now().toString()
