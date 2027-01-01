package me.manga.kira.sources.runtime

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.dao.SourceCatalogDao
import me.manga.kira.data.local.entity.ActiveSourceCatalogEntity
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/**
 * Atomic O(1) source-catalog persistence and projection commit.
 *
 * Persists verified signed manifests/entries/artifacts (pruning older history to active + N-1
 * rollback) and runs [RoomSourceCatalogProjection] inside one Room writer transaction — zero
 * multi-table URL rewrites and zero `DownloadOperationExclusion` quiescence lock.
 */
class RoomSourceSelectionCommit(
    private val database: MangaDatabase,
    private val catalog: SourceCatalogDao,
    private val projection: RoomSourceCatalogProjection,
) {
    internal suspend fun floor(): SourceCatalogAcceptanceFloor? {
        val row = catalog.activePointer()
        check(row != null || !catalog.activePointerExists()) { "signed floor corrupt" }
        check(row == null || CHECKSUM_REGEX.matches(row.checksum)) { "signed floor corrupt" }
        return row?.let { SourceCatalogAcceptanceFloor(it.catalogRevision, it.checksum) }
    }

    suspend fun activateCatalog(
        document: SourceConfigDocument,
        stored: StoredSourceCatalog?,
        manifest: SourceCatalogManifest?,
        advancesSignedFloor: Boolean,
    ) {
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                if (advancesSignedFloor && stored != null && manifest != null) {
                    persistSignedCatalog(stored, manifest)
                }
                projection.project(document.sources, disabledApisFrom(manifest))
            }
        }
    }

    private suspend fun persistSignedCatalog(
        stored: StoredSourceCatalog,
        manifest: SourceCatalogManifest,
    ) {
        val currentFloor = floor()
        val revision = stored.manifest.metadata.revision
        val checksum = stored.manifest.metadata.checksum
        if (currentFloor != null) {
            require(revision >= currentFloor.catalogRevision) { "signed catalog revision rollback" }
            if (revision == currentFloor.catalogRevision) {
                require(checksum == currentFloor.checksum) { "signed catalog checksum conflict" }
            }
        }
        val artifactsByApi = stored.sources.associateBy { it.api }
        val effectiveByApi = stored.effectiveEntries.associateBy { it.api }
        val persistedEntries =
            manifest.sources.map { entry ->
                val activeArtifact = artifactsByApi[entry.api]
                val effectiveFromStore = effectiveByApi[entry.api]
                val effective =
                    when {
                        entry.lifecycle == "active" && effectiveFromStore != null ->
                            effectiveFromStore.copy(lifecycle = entry.lifecycle, order = entry.order)
                        activeArtifact == null -> entry
                        activeArtifact.sourceRevision == entry.sourceRevision &&
                            activeArtifact.checksum == entry.checksum -> entry
                        entry.fallback?.let {
                            it.sourceRevision == activeArtifact.sourceRevision &&
                                it.checksum == activeArtifact.checksum
                        } == true -> requireNotNull(entry.asFallbackEntry())
                        else -> entry
                    }
                effective.toEntity(manifest.catalogRevision)
            }
        catalog.insertSources(stored.sources.map { it.toEntity() })
        catalog.insertManifest(stored.manifest.toEntity())
        catalog.deleteEntries(manifest.catalogRevision)
        catalog.insertEntries(persistedEntries)
        catalog.setActive(ActiveSourceCatalogEntity(catalogRevision = revision, checksum = checksum))
        val retainedRevisions =
            listOfNotNull(revision, stored.manifest.metadata.previousRevision).distinct()
        catalog.pruneManifestsOutside(retainedRevisions)
        catalog.pruneEntriesOutside(retainedRevisions)
        catalog.pruneUnreferencedArtifacts()
    }

    private companion object {
        val CHECKSUM_REGEX = Regex("[0-9a-f]{64}")
    }
}
