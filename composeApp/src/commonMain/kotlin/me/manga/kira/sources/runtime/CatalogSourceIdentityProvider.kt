package me.manga.kira.sources.runtime

import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.concurrent.Volatile

/**
 * Memoized O(1) [SourceIdentityProvider] backed by [SourceUpdateManager.activeDocument].
 * Never opens a Room writer lock or queries SQLite on read paths.
 */
class CatalogSourceIdentityProvider(
    private val updateManager: SourceUpdateManager,
) : SourceIdentityProvider {
    @Volatile
    private var cache: CachedDescriptors? = null

    override fun descriptorFor(api: String): SourceIdentityDescriptor? {
        if (api.isBlank()) return null
        return descriptorMap()[api]
    }

    private fun descriptorMap(): Map<String, SourceIdentityDescriptor> {
        val document = updateManager.activeDocument()
        val current = cache
        if (current != null && current.revision == document.revision && current.document === document) {
            return current.byApi
        }
        val built =
            document.sources
                .filter { it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }
                .associate { cfg ->
                    cfg.api to
                        SourceIdentityDescriptor(
                            api = cfg.api,
                            baseUrl = cfg.baseUrl,
                            identityHosts = cfg.identityHosts,
                            previousHosts = cfg.previousHosts,
                        )
                }
        cache = CachedDescriptors(document.revision, document, built)
        return built
    }

    private class CachedDescriptors(
        val revision: Long,
        val document: SourceConfigDocument,
        val byApi: Map<String, SourceIdentityDescriptor>,
    )

    private companion object {
        const val ENGINE_GENERIC = "generic"
        const val LIFECYCLE_ACTIVE = "active"
    }
}
