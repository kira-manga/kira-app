package me.manga.kira.sources.config

import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogEngineCapabilities
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogLimits
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument

internal data class VerifiedCatalog(
    val document: SourceConfigDocument,
    val stored: StoredSourceCatalog?,
    val manifest: SourceCatalogManifest?,
    val effectiveEntriesByApi: Map<String, SourceCatalogEntry> =
        manifest
            ?.sources
            ?.filter { it.lifecycle == "active" }
            ?.associateBy { it.api }
            .orEmpty(),
)

internal class SourceCatalogVerifier(
    private val store: SourceCatalogStore,
    private val signatures: SourceCatalogSignatureVerifier,
    private val validator: SourceConfigValidator,
    private val rejected: (String) -> Unit,
    private val localEngineVersion: Int = SourceCatalogEngineCapabilities.LOCAL_ENGINE_VERSION,
    private val supportedCapabilities: Set<String> = SourceCatalogEngineCapabilities.SUPPORTED_CAPABILITIES,
) {
    fun bundle(): VerifiedCatalog {
        val raw = requireNotNull(store.readBundled())
        val document =
            (SourceConfigParser.parse(raw) as? AppResult.Success)?.value
                ?: error("bundled source catalog is invalid")
        require(
            document.sources.isNotEmpty() &&
                document.sources.all { it.engine == "generic" && it.lifecycle == "active" },
        )
        require(validator.validate(document).isValid)
        return VerifiedCatalog(document = document, stored = null, manifest = null)
    }

    fun manifest(signed: SignedSourceCatalogManifest): SourceCatalogManifest? {
        if (!bounded(signed.payload, SourceCatalogLimits.MANIFEST_BYTES) || !signatures.verifyManifest(signed)) {
            return reject("manifest signature is invalid")
        }
        val parsed =
            (SourceConfigParser.parseManifest(signed.payload) as? AppResult.Success)?.value
                ?: return reject("manifest JSON is invalid")
        val errors = manifestErrors(parsed, signed)
        return parsed.takeIf { errors.isEmpty() } ?: reject(errors.joinToString())
    }

    fun source(
        entry: SourceCatalogEntry,
        artifact: SourceRevisionArtifact,
    ): SourceConfig? {
        val identityMatches =
            artifact.api == entry.api &&
                artifact.sourceRevision == entry.sourceRevision &&
                artifact.checksum == entry.checksum &&
                artifact.canonVersion == "kcj-1"
        val validArtifact =
            identityMatches &&
                bounded(artifact.payload, SourceCatalogLimits.ARTIFACT_BYTES) &&
                signatures.verifySource(entry, artifact)
        val parsed =
            if (validArtifact) {
                (SourceConfigParser.parseSource(artifact.payload) as? AppResult.Success)?.value
            } else {
                null
            }
        return parsed
            ?.takeIf { it.api == entry.api && it.engine == "generic" }
            ?.copy(lifecycle = entry.lifecycle, priority = entry.order)
    }

    fun validateSingle(config: SourceConfig): Boolean = validator.validateSingleSource(config).isValid

    fun stored(stored: StoredSourceCatalog): VerifiedCatalog? {
        if (!boundedStoredEvidence(stored)) return reject("catalog evidence exceeds local budget")
        val parsed = manifest(stored.manifest) ?: return null
        val entries = parsed.sources.filter { it.lifecycle == "active" }
        val activeApis = entries.mapTo(hashSetOf()) { it.api }
        val byApi = stored.sources.associateBy { it.api }
        val allowPartialV3 = parsed.schemaVersion >= V3_MANIFEST_SCHEMA_VERSION || stored.effectiveEntries.isNotEmpty()
        val invalidShape =
            byApi.size != stored.sources.size ||
                byApi.keys.any { it !in activeApis } ||
                (!allowPartialV3 && byApi.size != entries.size)
        if (invalidShape) {
            return reject("catalog is incomplete")
        }
        val effectiveByApi = stored.effectiveEntries.associateBy { it.api }
        val verified = verifyStoredEntries(entries, byApi, effectiveByApi, allowPartialV3) ?: return null
        val document =
            SourceConfigDocument(
                schemaVersion = parsed.sourceSchemaVersion,
                generatedAt = parsed.generatedAt,
                revision = parsed.catalogRevision,
                sources = verified.configs,
            )
        return if (validator.validate(document).isValid) {
            VerifiedCatalog(
                document = document,
                stored = stored,
                manifest = parsed,
                effectiveEntriesByApi = verified.effectiveEntries,
            )
        } else {
            reject("catalog validation failed")
        }
    }

    @Suppress("LoopWithTooManyJumpStatements")
    private fun verifyStoredEntries(
        entries: List<SourceCatalogEntry>,
        byApi: Map<String, SourceRevisionArtifact>,
        effectiveByApi: Map<String, SourceCatalogEntry>,
        allowPartialV3: Boolean,
    ): VerifiedEntries? {
        val configs = mutableListOf<SourceConfig>()
        val effectiveEntries = LinkedHashMap<String, SourceCatalogEntry>()
        var failure: String? = null
        for (entry in entries) {
            val artifact = byApi[entry.api]
            if (artifact == null) {
                if (allowPartialV3) continue
                failure = "catalog is incomplete"
                break
            }
            val resolved = resolveStoredEntry(entry, artifact, effectiveByApi[entry.api])
            if (resolved == null) {
                failure = "source verification failed"
                break
            }
            val (effectiveEntry, config) = resolved
            effectiveEntries[entry.api] = effectiveEntry
            configs += config
        }
        return failure?.let { reject(it) } ?: VerifiedEntries(configs, effectiveEntries)
    }

    private fun resolveStoredEntry(
        entry: SourceCatalogEntry,
        artifact: SourceRevisionArtifact,
        persistedEffective: SourceCatalogEntry?,
    ): Pair<SourceCatalogEntry, SourceConfig>? {
        val primary =
            if (isEntryCompatible(entry, localEngineVersion, supportedCapabilities)) {
                source(entry, artifact)?.let { entry to it }
            } else {
                null
            }
        val fallbackResolved =
            if (primary == null) {
                entry
                    .asFallbackEntry()
                    ?.takeIf { it.minEngineVersion <= localEngineVersion }
                    ?.let { fb -> source(fb, artifact)?.let { fb to it } }
            } else {
                null
            }
        val keptResolved =
            if (primary == null && fallbackResolved == null) {
                persistedEffective
                    ?.takeIf { it.api == entry.api && it.engine == "generic" }
                    ?.copy(lifecycle = entry.lifecycle, order = entry.order)
                    ?.let { kept ->
                        source(kept, artifact)
                            ?.takeIf(::validateSingle)
                            ?.let { kept to it }
                    }
            } else {
                null
            }
        return primary ?: fallbackResolved ?: keptResolved
    }

    private companion object {
        const val V3_MANIFEST_SCHEMA_VERSION = 2
    }

    private fun <T> reject(reason: String): T? {
        rejected(reason)
        return null
    }

    private data class VerifiedEntries(
        val configs: List<SourceConfig>,
        val effectiveEntries: Map<String, SourceCatalogEntry>,
    )
}

internal fun boundedStoredEvidence(stored: StoredSourceCatalog): Boolean {
    val headerOk =
        stored.sources.size <= SourceCatalogLimits.SOURCES &&
            bounded(stored.manifest.payload, SourceCatalogLimits.MANIFEST_BYTES)
    var bytes =
        stored.manifest.payload
            .encodeToByteArray()
            .size
            .toLong()
    return headerOk &&
        stored.sources.all { artifact ->
            val ok = bounded(artifact.payload, SourceCatalogLimits.ARTIFACT_BYTES)
            bytes += artifact.payload.encodeToByteArray().size
            ok && bytes <= SourceCatalogLimits.EVIDENCE_BYTES
        }
}

internal fun bounded(
    raw: String,
    maxBytes: Int,
): Boolean = raw.length <= maxBytes && raw.encodeToByteArray().size <= maxBytes
