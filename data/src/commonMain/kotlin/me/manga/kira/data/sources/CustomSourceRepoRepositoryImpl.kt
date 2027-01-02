package me.manga.kira.data.sources

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.SourceConfig
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Narrow catalog-lifecycle seam bridging `:sources:config`'s `ExternalRepoCatalogManager` into
 * `:data` without introducing a `:data -> :sources:config` Gradle dependency.
 */
interface ExternalRepoCatalogOperations {
    val repos: StateFlow<List<ExternalRepoRecord>>

    suspend fun addRepo(rawUrl: String): AppResult<ExternalRepoRecord>

    suspend fun refreshRepo(repoId: String): AppResult<ExternalRepoRecord>

    suspend fun refreshAllRepos(): AppResult<Unit>

    suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit>

    suspend fun removeRepo(repoId: String): AppResult<Unit>

    /** Returns the validated, namespaced [SourceConfig] list currently active for [repoId]. */
    fun activeSourceConfigsForRepo(repoId: String): List<SourceConfig>
}

/**
 * [CustomSourceRepoRepository] implementation bridging [ExternalRepoCatalogOperations] with
 * Room `sources` table projection (`origin = "EXTERNAL"`, `repoId`) and [DataStoreHelper]
 * per-API header cleanup on repository removal.
 */
@OptIn(ExperimentalTime::class)
class CustomSourceRepoRepositoryImpl(
    private val catalog: ExternalRepoCatalogOperations,
    private val sourcesDao: SourcesDao,
    private val dataStoreHelper: DataStoreHelper? = null,
) : CustomSourceRepoRepository {
    override fun observeRepos(): Flow<List<CustomSourceRepo>> =
        catalog.repos.map { list -> list.map { it.toDomain() } }

    override fun currentRepos(): List<CustomSourceRepo> =
        catalog.repos.value.map { it.toDomain() }

    override suspend fun addRepo(url: String): AppResult<CustomSourceRepo> =
        when (val result = catalog.addRepo(url)) {
            is AppResult.Failure -> result
            is AppResult.Success -> {
                projectExternalSources(result.value)
                AppResult.Success(result.value.toDomain())
            }
        }

    override suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo> =
        when (val result = catalog.refreshRepo(repoId)) {
            is AppResult.Failure -> result
            is AppResult.Success -> {
                projectExternalSources(result.value)
                AppResult.Success(result.value.toDomain())
            }
        }

    override suspend fun refreshAllRepos(): AppResult<Unit> {
        val result = catalog.refreshAllRepos()
        catalog.repos.value.forEach { record ->
            if (record.isEnabled) {
                projectExternalSources(record)
            }
        }
        return result
    }

    override suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit> {
        val result = catalog.setRepoEnabled(repoId, enabled)
        if (result is AppResult.Success) {
            if (enabled) {
                catalog.repos.value.firstOrNull { it.repoId == repoId }?.let { record ->
                    projectExternalSources(record)
                }
            }
            sourcesDao.setEnabledByRepoId(repoId, enabled)
        }
        return result
    }

    override suspend fun removeRepo(repoId: String): AppResult<Unit> {
        val removedApis = sourcesDao.getExternalByRepoId(repoId).map { it.name }
        val result = catalog.removeRepo(repoId)
        if (result is AppResult.Success) {
            sourcesDao.deleteByRepoId(repoId)
            dataStoreHelper?.let { store ->
                removedApis.forEach { api -> store.saveHeadersForApi(api, emptyMap()) }
            }
        }
        return result
    }

    private suspend fun projectExternalSources(record: ExternalRepoRecord) {
        val configs = catalog.activeSourceConfigsForRepo(record.repoId)
        if (configs.isEmpty()) {
            if (!record.isEnabled) {
                sourcesDao.setEnabledByRepoId(record.repoId, false)
            }
            return
        }
        val activeApis = mutableListOf<String>()
        configs.forEachIndexed { index, config ->
            val expectedPrefix = "${OpenSourceNamespace.EXTERNAL_PREFIX}${record.repoId}:"
            if (!config.api.startsWith(expectedPrefix)) return@forEachIndexed
            activeApis += config.api
            val siteState = parseSourceState(config.siteState)
            val inserted =
                sourcesDao.insert(
                    SourcesEntity(
                        name = config.api,
                        isEnabled = record.isEnabled && config.enabled,
                        priority = EXTERNAL_PRIORITY_BASE + index,
                        language = config.language,
                        siteState = siteState,
                        baseUrl = config.baseUrl,
                        baseVersion = 0,
                        imageBaseUrl = config.imageBase,
                        imageUrlVersion = 0,
                        userEditedBaseUrl = false,
                        origin = SourcesEntity.ORIGIN_EXTERNAL,
                        repoId = record.repoId,
                    ),
                )
            if (inserted == -1L) {
                sourcesDao.updateCatalogMetadata(
                    api = config.api,
                    priority = EXTERNAL_PRIORITY_BASE + index,
                    language = config.language,
                    siteState = siteState,
                )
            }
        }
        if (activeApis.isNotEmpty()) {
            sourcesDao.deleteExternalOutsideCatalog(record.repoId, activeApis)
        }
    }

    private fun parseSourceState(raw: String): SourceState =
        SourceState.entries.firstOrNull { it.name == raw } ?: SourceState.WORKING

    private fun ExternalRepoRecord.toDomain(): CustomSourceRepo =
        CustomSourceRepo(
            repoId = repoId,
            url = url,
            name = name,
            description = description,
            homepageUrl = homepageUrl,
            authorName = authorName,
            sourceCount = sourceCount,
            isEnabled = isEnabled,
            lastSyncedAt = lastSyncedAtEpochMillis?.takeIf { it > 0L }?.let(Instant::fromEpochMilliseconds),
            lastError = lastError?.takeIf { it.isNotBlank() }?.let { AppError.Unexpected(message = it) },
            addedAt = addedAtEpochMillis.takeIf { it > 0L }?.let(Instant::fromEpochMilliseconds),
        )

    private companion object {
        const val EXTERNAL_PRIORITY_BASE = 10_000
    }
}
