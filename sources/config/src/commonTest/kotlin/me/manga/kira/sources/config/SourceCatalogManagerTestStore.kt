package me.manga.kira.sources.config

import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogStore
import me.manga.kira.sources.contracts.SourceRevisionArtifact
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/** Controlled lifecycle fake for unit-testing [IncrementalSourceCatalogManager]. */
internal class FakeCatalogStore(
    private var active: StoredSourceCatalog?,
    floor: SourceCatalogAcceptanceFloor? =
        active?.let { SourceCatalogAcceptanceFloor(it.manifest.metadata.revision, it.manifest.metadata.checksum) },
    private val failActivation: Boolean = false,
) : SourceCatalogStore {
    private val accepted =
        active?.let { mutableMapOf((it.manifest.metadata.revision to it.manifest.metadata.checksum) to it.manifest) }
            ?: mutableMapOf()
    private val artifacts =
        active?.sources?.associateBy { Triple(it.api, it.sourceRevision, it.checksum) }?.toMutableMap()
            ?: mutableMapOf()
    private var acceptanceFloor = floor
    var bundleJson = bundledJson()
    var activationCount = 0
        private set
    var bundleProjectionCount = 0
        private set
    var beforeActivate: suspend () -> Unit = {}

    override fun readBundled(): String = bundleJson

    override suspend fun readActive(): StoredSourceCatalog? = active

    override suspend fun readAcceptanceFloor(): SourceCatalogAcceptanceFloor? = acceptanceFloor

    override suspend fun readAcceptedManifest(): SignedSourceCatalogManifest? =
        acceptanceFloor?.let { accepted[it.catalogRevision to it.checksum] }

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
        beforeActivate()
        if (advancesSignedFloor) {
            if (failActivation) error("simulated projection failure")
            val catalog = requireNotNull(stored)
            val meta = catalog.manifest.metadata
            acceptanceFloor?.let { check(meta.revision >= it.catalogRevision) }
            active = catalog
            accepted[meta.revision to meta.checksum] = catalog.manifest
            catalog.sources.forEach { artifacts[Triple(it.api, it.sourceRevision, it.checksum)] = it }
            acceptanceFloor = SourceCatalogAcceptanceFloor(meta.revision, meta.checksum)
            activationCount++
        } else if (stored == null) {
            bundleProjectionCount++
        }
    }
}
