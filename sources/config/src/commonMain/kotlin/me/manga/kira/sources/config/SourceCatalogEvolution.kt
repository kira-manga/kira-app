package me.manga.kira.sources.config

import me.manga.kira.sources.contracts.ActiveSourceDiagnostics
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogDiagnostics
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogFallback
import me.manga.kira.sources.contracts.SourceCatalogLimits
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogSyncError
import me.manga.kira.sources.contracts.SourceSyncStatus
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument

internal data class SourceSyncMetadata(
    val status: SourceSyncStatus = SourceSyncStatus.UP_TO_DATE,
    val detail: String? = null,
    val effectiveEntry: SourceCatalogEntry? = null,
)

internal data class DiagnosticsRuntimeState(
    val lastAttemptAt: String? = null,
    val lastSuccessAt: String? = null,
    val nextScheduledRefreshAt: String? = null,
    val engineVersion: Int,
    val lastSyncError: SourceCatalogSyncError? = null,
    val sourceOutcomes: Map<String, SourceSyncMetadata> = emptyMap(),
)

private val CHECKSUM_PATTERN = Regex("[0-9a-f]{64}")
private val KEY_ID_PATTERN = Regex("[A-Za-z0-9._-]{1,64}")
private val SUPPORTED_MANIFEST_SCHEMAS = setOf(1, 2)
private val ALLOWED_LIFECYCLES = setOf("active", "disabled", "retired")

internal fun manifestErrors(
    manifest: SourceCatalogManifest,
    signed: SignedSourceCatalogManifest,
): List<String> =
    buildList {
        if (manifest.schemaVersion !in SUPPORTED_MANIFEST_SCHEMAS) add("unsupported manifest schema")
        if (manifest.sourceSchemaVersion != 1) add("unsupported source schema")
        if (manifest.catalogRevision <= 0) add("catalog revision must be positive")
        if (manifest.catalogRevision != signed.metadata.revision) add("catalog revision metadata mismatch")
        if (manifest.generatedAt != signed.metadata.createdAt) add("catalog timestamp metadata mismatch")
        if (manifest.sources.size > SourceCatalogLimits.SOURCES) add("catalog exceeds local source bound")
        if (manifest.removedSources.size > SourceCatalogLimits.SOURCES) add("catalog exceeds local tombstone bound")
        val uniqueApis = manifest.sources.map { it.api }.toSet()
        if (uniqueApis.size != manifest.sources.size) add("duplicate source api")
        if (manifest.sources.map { it.order } != manifest.sources.indices.toList()) {
            add("source order is not contiguous")
        }
        addAll(tombstoneErrors(manifest))
        manifest.sources.forEach { addAll(entryErrors(it)) }
    }

private fun tombstoneErrors(manifest: SourceCatalogManifest): List<String> =
    buildList {
        if (manifest.removedSources.any { it.lifecycle != "removed" }) add("invalid removed tombstone")
        val removed = manifest.removedSources.map { it.api }
        if (removed.any(String::isBlank)) add("blank removed source api")
        if (removed.distinct().size != removed.size) add("duplicate removed source api")
        if (manifest.sources.any { it.api in removed }) add("source is both present and removed")
    }

private fun entryErrors(entry: SourceCatalogEntry): List<String> =
    buildList {
        if (entry.api.isBlank() || entry.sourceRevision <= 0) add("invalid source identity")
        if (entry.api.isNotBlank() && !OpenSourceNamespace.isOfficialApiAllowed(entry.api)) {
            add("official catalog api must not use reserved external namespace")
        }
        if (!CHECKSUM_PATTERN.matches(entry.checksum)) add("invalid source checksum")
        if (entry.lifecycle !in ALLOWED_LIFECYCLES) add("invalid source lifecycle")
        if (entry.engine != "generic") add("non-generic source is forbidden")
        if (!KEY_ID_PATTERN.matches(entry.sourceSigningKeyId) || entry.sourceSignature.isBlank()) {
            add("invalid source signature metadata")
        }
        if (entry.minEngineVersion < 1) add("invalid minEngineVersion")
        entry.fallback?.let { addAll(fallbackErrors(it)) }
    }

private fun fallbackErrors(fallback: SourceCatalogFallback): List<String> =
    buildList {
        if (fallback.sourceRevision <= 0) add("invalid fallback source revision")
        if (fallback.minEngineVersion < 1) add("invalid fallback minEngineVersion")
        if (!CHECKSUM_PATTERN.matches(fallback.checksum)) add("invalid fallback source checksum")
        if (!KEY_ID_PATTERN.matches(fallback.sourceSigningKeyId) || fallback.sourceSignature.isBlank()) {
            add("invalid fallback signature metadata")
        }
    }

/**
 * Manifest-level evolution invariants (tombstone preservation and no silent disappearances).
 * Per-source revision monotonicity is enforced per-entry in Layer 2 so one downgraded source
 * cannot block healthy sibling updates or emergency kill-switches.
 */
internal fun catalogEvolutionErrors(
    candidate: SourceCatalogManifest,
    previous: SourceCatalogManifest?,
    previousDocument: SourceConfigDocument,
): List<String> =
    buildList {
        val entries = candidate.sources.associateBy { it.api }
        val removed = candidate.removedSources.mapTo(hashSetOf()) { it.api }
        val oldApis = previous?.sources?.map { it.api } ?: previousDocument.sources.map { it.api }
        if ((oldApis.toSet() - entries.keys - removed).isNotEmpty()) {
            add("previous source is absent without a removed tombstone")
        }
        val oldRemoved = previous?.removedSources?.mapTo(hashSetOf()) { it.api }.orEmpty()
        if (!removed.containsAll(oldRemoved)) add("removed tombstone was discarded")
        if (entries.keys.any { it in oldRemoved }) add("removed source was reintroduced")
    }

internal fun chainAdvances(
    signed: SignedSourceCatalogManifest,
    floor: SourceCatalogAcceptanceFloor?,
): Boolean {
    val previous = signed.metadata.previousRevision
    return when {
        floor == null -> true
        previous == null -> false
        else ->
            previous >= floor.catalogRevision &&
                (previous != floor.catalogRevision || signed.metadata.previousChecksum == floor.checksum)
    }
}

internal fun isEntryCompatible(
    entry: SourceCatalogEntry,
    localEngineVersion: Int,
    supportedCapabilities: Set<String>,
): Boolean =
    entry.minEngineVersion <= localEngineVersion &&
        entry.requiredCapabilities.all { it in supportedCapabilities }

internal fun catalogDiagnostics(
    catalog: VerifiedCatalog,
    origin: UpdateState.Origin,
    runtime: DiagnosticsRuntimeState,
): SourceCatalogDiagnostics {
    val document = catalog.document
    val signed = catalog.stored?.manifest
    val manifest = catalog.manifest
    val manifestEntriesByApi = manifest?.sources?.associateBy { it.api }.orEmpty()
    val effectiveEntriesByApi = catalog.effectiveEntriesByApi
    return SourceCatalogDiagnostics(
        origin = origin,
        catalogRevision = document.revision,
        catalogSchemaVersion = manifest?.schemaVersion ?: document.schemaVersion,
        sourceSchemaVersion = document.schemaVersion,
        generatedAt = document.generatedAt,
        manifestChecksum = signed?.metadata?.checksum,
        manifestSigningKeyId = signed?.metadata?.keyId,
        signatureAlgorithm = signed?.metadata?.algorithm,
        signatureFormat = signed?.metadata?.format,
        previousCatalogRevision = signed?.metadata?.previousRevision,
        previousCatalogChecksum = signed?.metadata?.previousChecksum,
        removedSourceCount = manifest?.removedSources?.size ?: 0,
        inactiveSourceCount = manifest?.sources?.count { it.lifecycle != "active" } ?: 0,
        activeSources =
            document.sources.mapIndexed { index, config ->
                val outcome = runtime.sourceOutcomes[config.api]
                val effectiveEntry =
                    if (outcome != null) {
                        outcome.effectiveEntry
                    } else {
                        effectiveEntriesByApi[config.api] ?: manifestEntriesByApi[config.api]
                    }
                sourceDiagnostics(
                    config = config,
                    entry = effectiveEntry,
                    index = index,
                    syncStatus = outcome?.status ?: SourceSyncStatus.UP_TO_DATE,
                    syncDetail = outcome?.detail,
                )
            },
        lastAttemptAt = runtime.lastAttemptAt,
        lastSuccessAt = runtime.lastSuccessAt,
        nextScheduledRefreshAt = runtime.nextScheduledRefreshAt,
        engineVersion = runtime.engineVersion,
        lastSyncError = runtime.lastSyncError,
    )
}

private fun sourceDiagnostics(
    config: SourceConfig,
    entry: SourceCatalogEntry?,
    index: Int,
    syncStatus: SourceSyncStatus,
    syncDetail: String?,
): ActiveSourceDiagnostics =
    ActiveSourceDiagnostics(
        api = config.api,
        displayName = config.displayName,
        language = config.language,
        baseUrl = config.baseUrl,
        engine = config.engine,
        lifecycle = config.lifecycle,
        order = entry?.order ?: config.priority.takeIf { it >= 0 } ?: index,
        sourceRevision = entry?.sourceRevision,
        checksum = entry?.checksum,
        signingKeyId = entry?.sourceSigningKeyId,
        syncStatus = syncStatus,
        syncDetail = syncDetail,
    )
