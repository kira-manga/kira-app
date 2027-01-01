package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.sources.contracts.HeaderStore

/**
 * In-memory cached [HeaderStore] over [DataStoreHelper].
 *
 * Avoids firing dozens of DataStore reads when cover grids compose simultaneously, while staying
 * immediately coherent whenever [save] or [DataStoreHelper.saveHeadersForApiChecked] updates a
 * source's captured cookies or User-Agent.
 */
class DataStoreHeaderStore(
    private val dataStore: DataStoreHelper,
) : HeaderStore {
    private val cache = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())

    val cachedHeaders: StateFlow<Map<String, Map<String, String>>> = cache.asStateFlow()

    /** Synchronous in-memory lookup (zero DataStore I/O) used by cover grids. */
    fun cachedHeadersFor(api: String): Map<String, String>? =
        dataStore.cachedHeadersForApi(api) ?: cache.value[api]

    override suspend fun headersFor(api: String): Map<String, String> {
        val fromStore = dataStore.cachedHeadersForApi(api)
        val resolved =
            when {
                fromStore != null -> {
                    if (cache.value[api] != fromStore) {
                        cache.update { it + (api to fromStore) }
                    }
                    fromStore
                }
                else ->
                    cache.value[api]
                        ?: dataStore.getHeadersForApi(api).orEmpty().also { loaded ->
                            cache.update { it + (api to loaded) }
                        }
            }
        return resolved
    }

    override suspend fun save(
        api: String,
        headers: Map<String, String>,
    ) {
        dataStore.saveHeadersForApi(api, headers)
        cache.update { it + (api to headers.toMap()) }
    }
}
