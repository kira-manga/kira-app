package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.ExternalSourceProvenance
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.toRuntimeDescriptor
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Generic-only source registry with thread-safe atomic client caching keyed by `(api, SourceConfig)`
 * (and official catalog revision for official sources).
 *
 * Caching avoids JSON-round-tripping [SourceConfig] and recompiling regexes on every verb call,
 * keeps official clients warm when an external repo refreshes, and drops stale entries whenever an
 * active config or official revision changes.
 */
@OptIn(ExperimentalAtomicApi::class)
class DefaultSourceRegistry(
    private val catalogProvider: ActiveSourceCatalogProvider,
    private val genericClientFactory: (SourceConfig) -> MangaSourceClient,
) : SourceRegistry {
    constructor(
        updateManager: SourceUpdateManager,
        genericClientFactory: (SourceConfig) -> MangaSourceClient,
    ) : this(
        catalogProvider =
            object : ActiveSourceCatalogProvider {
                override val activeDocument: StateFlow<SourceConfigDocument> = updateManager.acceptedDocument

                override fun currentDocument(): SourceConfigDocument = updateManager.activeDocument()

                override fun originFor(api: String): ExternalSourceProvenance? = null
            },
        genericClientFactory = genericClientFactory,
    )

    private val cache = AtomicReference<Map<CacheKey, MangaSourceClient>>(emptyMap())

    override val catalog: Flow<SourceCatalogSnapshot> =
        catalogProvider.activeDocument.map { document ->
            SourceCatalogSnapshot(document.revision, document.activeDescriptors())
        }

    override fun get(api: String): MangaSourceClient? {
        val document = catalogProvider.currentDocument()
        val config = document.executableConfigFor(api) ?: return null
        val key = cacheKey(api, document.revision, config)
        return cache.load()[key] ?: installClient(key, config, document)
    }

    private fun installClient(
        key: CacheKey,
        config: SourceConfig,
        document: SourceConfigDocument,
    ): MangaSourceClient {
        val built = genericClientFactory(config)
        val liveKeys =
            document.sources
                .asSequence()
                .filter {
                    it.engine == ENGINE_GENERIC &&
                        it.lifecycle == LIFECYCLE_ACTIVE &&
                        it.siteState == SITE_STATE_WORKING
                }.map { cacheKey(it.api, document.revision, it) }
                .toHashSet()
        var resolved: MangaSourceClient? = null
        while (resolved == null) {
            val current = cache.load()
            val existing = current[key]
            if (existing != null) {
                resolved = existing
            } else {
                val next = LinkedHashMap<CacheKey, MangaSourceClient>(current.size + 1)
                current.filterKeys { it in liveKeys }.let(next::putAll)
                next[key] = built
                if (cache.compareAndSet(current, next)) {
                    resolved = built
                }
            }
        }
        return resolved
    }

    override fun isConfigBacked(api: String): Boolean =
        catalogProvider.currentDocument().catalogConfigFor(api) != null

    override fun descriptor(api: String): RuntimeSourceDescriptor? =
        catalogProvider.currentDocument().catalogConfigFor(api)?.toRuntimeDescriptor()

    override fun genericDescriptors(): List<RuntimeSourceDescriptor> =
        catalogProvider.currentDocument().activeDescriptors()

    private fun cacheKey(
        api: String,
        officialRevision: Long,
        config: SourceConfig,
    ): CacheKey =
        CacheKey(
            api = api,
            revision = if (OpenSourceNamespace.isExternalApi(api)) EXTERNAL_REVISION_SENTINEL else officialRevision,
            config = config,
        )

    private fun SourceConfigDocument.activeDescriptors(): List<RuntimeSourceDescriptor> =
        sources
            .filter { it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }
            .map { it.toRuntimeDescriptor() }

    private fun SourceConfigDocument.catalogConfigFor(api: String): SourceConfig? =
        sources.firstOrNull { it.api == api && it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }

    private fun SourceConfigDocument.executableConfigFor(api: String): SourceConfig? =
        catalogConfigFor(api)?.takeIf { it.siteState == SITE_STATE_WORKING }

    private data class CacheKey(
        val api: String,
        val revision: Long,
        val config: SourceConfig,
    )

    private companion object {
        const val ENGINE_GENERIC = "generic"
        const val LIFECYCLE_ACTIVE = "active"
        const val SITE_STATE_WORKING = "WORKING"
        const val EXTERNAL_REVISION_SENTINEL = -1L
    }
}
