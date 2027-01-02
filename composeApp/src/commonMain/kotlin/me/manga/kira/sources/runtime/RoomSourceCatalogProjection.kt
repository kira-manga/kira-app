package me.manga.kira.sources.runtime

import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.model.SourceConfig

/**
 * Projects verified official source catalog metadata into the `sources` table scoped strictly to
 * `origin = "OFFICIAL"` (never touching external `ext:*` rows), and projects restored external
 * repository sources scoped per `repoId`.
 *
 * Uses the explicit `SourcesEntity.userEditedBaseUrl` flag instead of host-list heuristics, and
 * performs zero multi-table URL rewrites (host-independent canonical DB identity makes domain
 * moves O(1)).
 */
class RoomSourceCatalogProjection(
    private val sources: SourcesDao,
) {
    internal suspend fun project(
        configs: List<SourceConfig>,
        disabledApis: Set<String> = emptySet(),
    ) {
        val existingOfficial =
            sources
                .getAllSourcesOnce()
                .filter { it.origin == SourcesEntity.ORIGIN_OFFICIAL }
                .associateBy { it.name }
        val officialConfigs = configs.filter { OpenSourceNamespace.isOfficialApiAllowed(it.api) }
        val activeConfigs = officialConfigs.filter { it.lifecycle == LIFECYCLE_ACTIVE }
        val allDisabledApis =
            buildSet {
                disabledApis.filter(OpenSourceNamespace::isOfficialApiAllowed).forEach(::add)
                officialConfigs.filter { it.lifecycle == LIFECYCLE_DISABLED }.forEach { add(it.api) }
            }
        activeConfigs.forEachIndexed { order, config ->
            val row = existingOfficial[config.api]
            if (row == null) {
                sources.insert(config.toSourceEntity(order))
            } else {
                updateMetadata(config, row)
            }
            sources.updateCatalogMetadata(
                api = config.api,
                priority = order,
                language = config.language,
                siteState = parseSourceStateSafely(config.siteState),
            )
        }
        allDisabledApis.forEach { api ->
            if (existingOfficial.containsKey(api)) {
                sources.setEnabledByName(api, false)
            }
        }
        val retainedApis = (activeConfigs.map { it.api } + allDisabledApis).distinct()
        if (retainedApis.isEmpty()) {
            existingOfficial.keys.forEach { sources.deleteSourceByName(it) }
        } else {
            sources.deleteOutsideCatalog(retainedApis)
        }
    }

    /** Ensures restored external repositories' sources are present in Room without altering official rows. */
    internal suspend fun projectExternalRepos(
        repos: List<ExternalRepoRecord>,
        activeConfigsByRepo: (repoId: String) -> List<SourceConfig>,
    ) {
        for (repo in repos) {
            if (!repo.isEnabled) {
                sources.setEnabledByRepoId(repo.repoId, false)
                continue
            }
            val configs = activeConfigsByRepo(repo.repoId)
            val expectedPrefix = "${OpenSourceNamespace.EXTERNAL_PREFIX}${repo.repoId}:"
            val activeApis = mutableListOf<String>()
            configs.forEachIndexed { index, config ->
                if (!config.api.startsWith(expectedPrefix)) return@forEachIndexed
                activeApis += config.api
                val siteState = parseSourceStateSafely(config.siteState)
                val inserted =
                    sources.insert(
                        SourcesEntity(
                            name = config.api,
                            isEnabled = config.enabled,
                            priority = EXTERNAL_PRIORITY_BASE + index,
                            language = config.language,
                            siteState = siteState,
                            baseUrl = config.baseUrl,
                            baseVersion = 0,
                            imageBaseUrl = config.imageBase,
                            imageUrlVersion = 0,
                            userEditedBaseUrl = false,
                            origin = SourcesEntity.ORIGIN_EXTERNAL,
                            repoId = repo.repoId,
                        ),
                    )
                if (inserted == -1L) {
                    sources.updateCatalogMetadata(
                        api = config.api,
                        priority = EXTERNAL_PRIORITY_BASE + index,
                        language = config.language,
                        siteState = siteState,
                    )
                }
            }
            if (activeApis.isNotEmpty()) {
                sources.deleteExternalOutsideCatalog(repo.repoId, activeApis)
            }
        }
    }

    private suspend fun updateMetadata(
        config: SourceConfig,
        row: SourcesEntity,
    ) {
        if (!row.userEditedBaseUrl && config.baseUrl.isNotBlank() && row.baseUrl != config.baseUrl) {
            check(row.baseVersion < Int.MAX_VALUE)
            sources.updateBaseUrlAndVersionByName(config.api, config.baseUrl, row.baseVersion + 1)
        }
        if (!row.userEditedBaseUrl && config.imageBase.isNotBlank() && row.imageBaseUrl != config.imageBase) {
            check(row.imageUrlVersion < Int.MAX_VALUE)
            sources.updateImageBaseUrlAndVersionByName(config.api, config.imageBase, row.imageUrlVersion + 1)
        }
    }

    private companion object {
        const val LIFECYCLE_ACTIVE = "active"
        const val LIFECYCLE_DISABLED = "disabled"
        const val EXTERNAL_PRIORITY_BASE = 10_000
    }
}

internal fun disabledApisFrom(manifest: SourceCatalogManifest?): Set<String> =
    manifest
        ?.sources
        .orEmpty()
        .filter { it.lifecycle == "disabled" }
        .mapTo(mutableSetOf()) { it.api }

internal fun parseSourceStateSafely(raw: String): SourceState =
    SourceState.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: SourceState.WORKING

private fun SourceConfig.toSourceEntity(order: Int): SourcesEntity =
    SourcesEntity(
        name = api,
        isEnabled = enabled,
        priority = order,
        language = language,
        siteState = parseSourceStateSafely(siteState),
        baseUrl = baseUrl,
        imageBaseUrl = imageBase,
        imageUrlVersion = 0,
        userEditedBaseUrl = false,
        origin = SourcesEntity.ORIGIN_OFFICIAL,
        repoId = null,
    )
