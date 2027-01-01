package me.manga.kira.sources.config

import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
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
)

internal class SourceCatalogVerifier(
    private val store: SourceCatalogStore,
    private val signatures: SourceCatalogSignatureVerifier,
    private val validator: SourceConfigValidator,
    private val rejected: (String) -> Unit,
) {
    fun bundle(): VerifiedCatalog {
        val raw = requireNotNull(store.readBundled())
        val document =
            (SourceConfigParser.parse(raw) as? AppResult.Success)?.value
                ?: error("bundled source catalog is invalid")
        require(document.sources.isNotEmpty() && document.sources.all { it.engine == "generic" && it.lifecycle == "active" })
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

    fun stored(stored: StoredSourceCatalog): VerifiedCatalog? {
        if (!boundedStoredEvidence(stored)) return reject("catalog evidence exceeds local budget")
        val parsed = manifest(stored.manifest) ?: return null
        val entries = parsed.sources.filter { it.lifecycle == "active" }
        val byApi = stored.sources.associateBy { it.api }
        if (stored.sources.size != entries.size || byApi.size != entries.size) {
            return reject("catalog is incomplete")
        }
        val configs = verifyActiveConfigs(entries, byApi) ?: return null
        val document =
            SourceConfigDocument(
                schemaVersion = parsed.sourceSchemaVersion,
                generatedAt = parsed.generatedAt,
                revision = parsed.catalogRevision,
                sources = configs,
            )
        return if (validator.validate(document).isValid) {
            VerifiedCatalog(document = document, stored = stored, manifest = parsed)
        } else {
            reject("catalog validation failed")
        }
    }

    private fun verifyActiveConfigs(
        entries: List<SourceCatalogEntry>,
        byApi: Map<String, SourceRevisionArtifact>,
    ): List<SourceConfig>? {
        val configs = mutableListOf<SourceConfig>()
        var failure: String? = null
        for (entry in entries) {
            val artifact = byApi[entry.api]
            val verified = artifact?.let { source(entry, it) }
            failure =
                when {
                    artifact == null -> "catalog is incomplete"
                    verified == null -> "source verification failed"
                    else -> null
                }
            if (failure != null) break
            configs += checkNotNull(verified)
        }
        return failure?.let { reject(it) } ?: configs
    }

    private fun <T> reject(reason: String): T? {
        rejected(reason)
        return null
    }
}

private fun boundedStoredEvidence(stored: StoredSourceCatalog): Boolean {
    if (stored.sources.size > SourceCatalogLimits.SOURCES ||
        !bounded(stored.manifest.payload, SourceCatalogLimits.MANIFEST_BYTES)
    ) {
        return false
    }
    var bytes = stored.manifest.payload.encodeToByteArray().size.toLong()
    for (artifact in stored.sources) {
        if (!bounded(artifact.payload, SourceCatalogLimits.ARTIFACT_BYTES)) return false
        bytes += artifact.payload.encodeToByteArray().size
        if (bytes > SourceCatalogLimits.EVIDENCE_BYTES) return false
    }
    return true
}

internal fun bounded(
    raw: String,
    maxBytes: Int,
): Boolean = raw.length <= maxBytes && raw.encodeToByteArray().size <= maxBytes
