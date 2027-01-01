package me.manga.kira.sources.runtime

import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/** Shared in-memory [SourceCatalogStore] test double for catalog activation & retention tests. */
internal open class SourceSelectionTestStore(
    private val bundle: String,
) : SourceCatalogStore {
    private var active: StoredSourceCatalog? = null
    private var floor: SourceCatalogAcceptanceFloor? = null
    private val accepted = mutableMapOf<Pair<Long, String>, SignedSourceCatalogManifest>()
    private val artifacts = mutableMapOf<Triple<String, Long, String>, SourceRevisionArtifact>()

    var activeRevision: Long? = null
        private set
    var activationCount = 0
        private set
    var bundleProjectionCount = 0
        private set
    var bundledProjection: SourceConfigDocument? = null
        private set

    override fun readBundled(): String = bundle

    override suspend fun readActive(): StoredSourceCatalog? = active

    override suspend fun readAcceptanceFloor(): SourceCatalogAcceptanceFloor? = floor

    override suspend fun readAcceptedManifest(): SignedSourceCatalogManifest? {
        val current = floor
        return if (current == null) null else accepted[current.catalogRevision to current.checksum]
    }

    override suspend fun findSource(
        api: String,
        sourceRevision: Long,
        checksum: String,
    ): SourceRevisionArtifact? = artifacts[Triple(api, sourceRevision, checksum)]

    override suspend fun activateCatalog(
        document: SourceConfigDocument,
        stored: StoredSourceCatalog?,
        manifest: SourceCatalogManifest?,
        advancesSignedFloor: Boolean,
    ) {
        if (advancesSignedFloor && stored != null) {
            val meta = stored.manifest.metadata
            val key = meta.revision to meta.checksum
            accepted[key]?.let { check(it == stored.manifest) }
            stored.sources.forEach { artifact ->
                val artifactKey = Triple(artifact.api, artifact.sourceRevision, artifact.checksum)
                artifacts[artifactKey]?.let { check(it == artifact) }
                artifacts[artifactKey] = artifact
            }
            accepted[key] = stored.manifest
            active = stored
            floor = SourceCatalogAcceptanceFloor(meta.revision, meta.checksum)
            activationCount++
        } else if (stored == null) {
            bundledProjection = document
            bundleProjectionCount++
        }
        activeRevision = document.revision
    }
}
