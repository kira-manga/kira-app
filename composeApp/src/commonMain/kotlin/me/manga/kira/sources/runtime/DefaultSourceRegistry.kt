package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.toRuntimeDescriptor
import kotlin.concurrent.Volatile

/**
 * Generic-only source registry with per-`(revision, api)` [MangaSourceClient] caching.
 *
 * Caching avoids JSON-round-tripping [SourceConfig] and recompiling regexes on every verb call,
 * while automatically dropping stale revisions whenever the active [SourceConfigDocument] changes.
 */
class DefaultSourceRegistry(
    private val updateManager: SourceUpdateManager,
    private val genericClientFactory: (SourceConfig) -> MangaSourceClient,
) : SourceRegistry {
    @Volatile
    private var cache: RevisionClientCache? = null

    override val catalog: Flow<SourceCatalogSnapshot> =
        updateManager.acceptedDocument.map { document ->
            SourceCatalogSnapshot(document.revision, document.activeDescriptors())
        }

    override fun get(api: String): MangaSourceClient? {
        val document = updateManager.activeDocument()
        val config = document.executableConfigFor(api) ?: return null
        val current = cache
        if (current != null && current.matches(document)) {
            current.clients[api]?.let { return it }
        }
        val built = genericClientFactory(config)
        val baseMap = if (current != null && current.matches(document)) current.clients else emptyMap()
        cache = RevisionClientCache(revision = document.revision, document = document, clients = baseMap + (api to built))
        return built
    }

    override fun isConfigBacked(api: String): Boolean = updateManager.activeDocument().catalogConfigFor(api) != null

    override fun descriptor(api: String): RuntimeSourceDescriptor? =
        updateManager.activeDocument().catalogConfigFor(api)?.toRuntimeDescriptor()

    override fun genericDescriptors(): List<RuntimeSourceDescriptor> =
        updateManager.activeDocument().activeDescriptors()

    private fun SourceConfigDocument.activeDescriptors(): List<RuntimeSourceDescriptor> =
        sources
            .filter { it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }
            .map { it.toRuntimeDescriptor() }

    private fun SourceConfigDocument.catalogConfigFor(api: String): SourceConfig? =
        sources.firstOrNull { it.api == api && it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }

    private fun SourceConfigDocument.executableConfigFor(api: String): SourceConfig? =
        catalogConfigFor(api)?.takeIf { it.siteState == SITE_STATE_WORKING }

    private class RevisionClientCache(
        val revision: Long,
        val document: SourceConfigDocument,
        val clients: Map<String, MangaSourceClient>,
    ) {
        fun matches(activeDocument: SourceConfigDocument): Boolean =
            revision == activeDocument.revision && document === activeDocument
    }

    private companion object {
        const val ENGINE_GENERIC = "generic"
        const val LIFECYCLE_ACTIVE = "active"
        const val SITE_STATE_WORKING = "WORKING"
    }
}
