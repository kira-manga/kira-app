@file:Suppress("ktlint:standard:package-name", "PackageNaming")

package me.manga.kira.presentation.features.repo_settings.domain

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import me.manga.kira.core.dispatchers.platformIoDispatcher
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.core.storage.StorageKeys
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity

/**
 * Room- and preference-backed source selection/state facade relocated from `:sources:legacy` into
 * `:data`. The retired `Set<BaseMangaRepository>` and `hostCache` lookup paths have been stripped;
 * all live source execution routes through `SourceRegistry` / generic configs.
 */
class SourcesRepository(
    private val sourcesDao: SourcesDao,
    private val prefs: SharedPrefsHelper,
) {
    private val activeApiState = MutableStateFlow(prefs.getString(StorageKeys.ACTIVE_SOURCE_API, ""))
    val activeApiFlow: StateFlow<String> = activeApiState

    val allSources: Flow<List<SourcesEntity>> by lazy { sourcesDao.getAllSources() }

    val enabledStates: Flow<Map<String, Boolean>> =
        allSources
            .map { entities ->
                entities.associate { it.name to it.isEnabled }
            }.flowOn(platformIoDispatcher)

    fun getSiteStateFlow(sourceName: String): Flow<SourceState> =
        sourcesDao
            .getSiteStateByName(sourceName)
            .map {
                Logger.withTag(TAG).v { "getSiteStateFlow emit for $sourceName" }
                it ?: SourceState.WORKING
            }.distinctUntilChanged()
            .flowOn(platformIoDispatcher)

    @Suppress("TooGenericExceptionCaught")
    suspend fun getSiteState(sourceName: String): SourceState =
        try {
            sourcesDao.getSiteStateByNameSync(sourceName) ?: SourceState.WORKING
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.withTag(TAG).e(e) { "Failed to get site state for $sourceName: ${e.message}" }
            SourceState.WORKING
        }

    suspend fun updateActiveByApi(apiName: String) {
        prefs.putString(StorageKeys.ACTIVE_SOURCE_API, apiName)
        activeApiState.value = apiName
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun enableDisAbleSource(
        name: String,
        enabled: Boolean,
    ) {
        try {
            val result = sourcesDao.setEnabledByName(name, enabled)
            if (result == 0) {
                Logger.withTag(TAG).w { "No source found with name: $name" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.withTag(TAG).e(e) { "Failed to enable/disable source $name: ${e.message}" }
        }
    }

    private companion object {
        const val TAG = "SourcesRepository"
    }
}
