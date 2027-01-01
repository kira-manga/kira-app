package me.manga.kira.sources.runtime

import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.dao.SourceCatalogDao
import me.manga.kira.data.local.entity.SourceCatalogEntryEntity
import me.manga.kira.data.local.entity.SourceCatalogManifestEntity
import me.manga.kira.data.local.entity.SourceRevisionArtifactEntity
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogLimits
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/** Room-backed [SourceCatalogStore] delegating atomic commits to [RoomSourceSelectionCommit]. */
class RoomSourceCatalogStore(
    private val catalogDao: SourceCatalogDao,
    private val commits: RoomSourceSelectionCommit,
    private val bundledJson: String,
) : SourceCatalogStore {
    override fun readBundled(): String = bundledJson

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    override suspend fun readActive(): StoredSourceCatalog? {
        val floor = readAcceptanceFloor() ?: return null
        val signed = readAcceptedManifest() ?: return null
        if (signed.metadata.revision != floor.catalogRevision || signed.metadata.checksum != floor.checksum) {
            return null
        }
        val manifest = (SourceConfigParser.parseManifest(signed.payload) as? AppResult.Success)?.value ?: return null
        if (manifest.sources.size > SourceCatalogLimits.SOURCES) return null
        val storedEntriesByApi = catalogDao.entries(manifest.catalogRevision).associateBy { it.api }
        val activeEntries = manifest.sources.filter { it.lifecycle == "active" }
        val allowPartialV3 = manifest.schemaVersion >= V3_MANIFEST_SCHEMA_VERSION
        val artifacts = mutableListOf<SourceRevisionArtifact>()
        val effectiveEntries = mutableListOf<SourceCatalogEntry>()
        var bytes =
            signed.payload
                .encodeToByteArray()
                .size
                .toLong()
        for (entry in activeEntries) {
            val storedEntry = storedEntriesByApi[entry.api]
            val resolved = resolveStoredArtifact(entry, storedEntry)
            if (resolved == null) {
                if (allowPartialV3) continue
                return null
            }
            val (effectiveEntry, artifact) = resolved
            bytes += artifact.payload.encodeToByteArray().size
            if (bytes > SourceCatalogLimits.EVIDENCE_BYTES) return null
            artifacts += artifact
            effectiveEntries += effectiveEntry
        }
        val allMatchPrimary =
            artifacts.size == activeEntries.size &&
                activeEntries.zip(effectiveEntries).all { (manifestEntry, effective) ->
                    manifestEntry.api == effective.api &&
                        manifestEntry.sourceRevision == effective.sourceRevision &&
                        manifestEntry.checksum == effective.checksum
                }
        return StoredSourceCatalog(
            manifest = signed,
            sources = artifacts,
            effectiveEntries = if (allMatchPrimary) emptyList() else effectiveEntries,
        )
    }

    private suspend fun resolveStoredArtifact(
        entry: SourceCatalogEntry,
        storedEntry: SourceCatalogEntryEntity?,
    ): Pair<SourceCatalogEntry, SourceRevisionArtifact>? {
        val fromStored =
            storedEntry?.let { entity ->
                findSource(entry.api, entity.sourceRevision, entity.checksum)?.let { artifact ->
                    entity.toContract() to artifact
                }
            }
        val fromPrimary =
            if (fromStored == null) {
                findSource(entry.api, entry.sourceRevision, entry.checksum)?.let { entry to it }
            } else {
                null
            }
        val fromFallback =
            if (fromStored == null && fromPrimary == null) {
                entry.asFallbackEntry()?.let { fallbackEntry ->
                    findSource(entry.api, fallbackEntry.sourceRevision, fallbackEntry.checksum)?.let {
                        fallbackEntry to it
                    }
                }
            } else {
                null
            }
        return fromStored ?: fromPrimary ?: fromFallback
    }

    private companion object {
        const val V3_MANIFEST_SCHEMA_VERSION = 2
    }

    override suspend fun findSource(
        api: String,
        sourceRevision: Long,
        checksum: String,
    ): SourceRevisionArtifact? = catalogDao.source(api, sourceRevision, checksum)?.toContract()

    override suspend fun readAcceptanceFloor(): SourceCatalogAcceptanceFloor? = commits.floor()

    override suspend fun readAcceptedManifest(): SignedSourceCatalogManifest? = catalogDao.activeManifest()?.toContract()

    override suspend fun activateCatalog(
        document: SourceConfigDocument,
        stored: StoredSourceCatalog?,
        manifest: SourceCatalogManifest?,
        advancesSignedFloor: Boolean,
    ) = commits.activateCatalog(document, stored, manifest, advancesSignedFloor)
}

internal fun SignedSourceCatalogManifest.toEntity() =
    SourceCatalogManifestEntity(
        catalogRevision = metadata.revision,
        rawPayload = payload,
        format = metadata.format,
        algorithm = metadata.algorithm,
        signingKeyId = metadata.keyId,
        signatureBase64 = metadata.signatureBase64,
        checksum = metadata.checksum,
        createdAt = metadata.createdAt,
        previousRevision = metadata.previousRevision,
        previousChecksum = metadata.previousChecksum,
    )

internal fun SourceCatalogManifestEntity.toContract() =
    SignedSourceCatalogManifest(
        rawPayload,
        ConfigSignatureMetadata(
            format = format,
            algorithm = algorithm,
            keyId = signingKeyId,
            signatureBase64 = signatureBase64,
            revision = catalogRevision,
            checksum = checksum,
            createdAt = createdAt,
            previousRevision = previousRevision,
            previousChecksum = previousChecksum,
        ),
    )

internal fun SourceRevisionArtifact.toEntity() = SourceRevisionArtifactEntity(api, sourceRevision, checksum, canonVersion, payload)

internal fun SourceRevisionArtifactEntity.toContract() = SourceRevisionArtifact(api, sourceRevision, checksum, canonVersion, rawPayload)

internal fun SourceCatalogEntry.toEntity(catalogRevision: Long) =
    SourceCatalogEntryEntity(
        catalogRevision,
        api,
        sourceRevision,
        checksum,
        order,
        lifecycle,
        engine,
        sourceSigningKeyId,
        sourceSignature,
    )

internal fun SourceCatalogEntryEntity.toContract() =
    SourceCatalogEntry(
        api = api,
        sourceRevision = sourceRevision,
        checksum = checksum,
        order = displayOrder,
        lifecycle = lifecycle,
        engine = engine,
        sourceSigningKeyId = sourceSigningKeyId,
        sourceSignature = sourceSignature,
    )
