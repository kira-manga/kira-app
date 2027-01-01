package me.manga.kira.sources.runtime

import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.data.repository.SourceUrlMigrator
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.sourceBaseUrlHost

/** Called only after the required queue/strict participant succeeds in the owning selection writer. */
class RoomSourceCatalogProjection(
    private val sources: SourcesDao,
    private val images: SourceUrlMigrator,
) {
    internal suspend fun project(
        configs: List<SourceConfig>,
        disabledApis: Set<String> = emptySet(),
    ) {
        val existing = sources.getAllSourcesOnce().associateBy { it.name }
        val activeConfigs = configs.filter { it.lifecycle == LIFECYCLE_ACTIVE }
        val allDisabledApis =
            buildSet {
                addAll(disabledApis)
                configs.filter { it.lifecycle == LIFECYCLE_DISABLED }.forEach { add(it.api) }
            }
        activeConfigs.forEachIndexed { order, config ->
            val row = existing[config.api]
            if (row == null) {
                sources.insert(config.toSourceEntity(order))
            } else {
                updateMetadata(config, row)
            }
            if (config.previousImageHosts.isNotEmpty() && config.imageBase.isNotBlank()) {
                images.migrateImageUrls(
                    apiName = config.api,
                    newImageBaseUrl = config.imageBase,
                    fromHosts = config.previousImageHosts.mapTo(mutableSetOf(), String::lowercase),
                )
            }
            sources.updateCatalogMetadata(
                api = config.api,
                priority = order,
                language = config.language,
                siteState = parseSourceStateSafely(config.siteState),
            )
        }
        allDisabledApis.forEach { api ->
            if (existing.containsKey(api)) {
                sources.setEnabledByName(api, false)
            }
        }
        val retainedApis = (activeConfigs.map { it.api } + allDisabledApis).distinct()
        if (retainedApis.isEmpty()) {
            existing.keys.forEach { sources.deleteSourceByName(it) }
        } else {
            sources.deleteOutsideCatalog(retainedApis)
        }
    }

    private suspend fun updateMetadata(
        config: SourceConfig,
        row: SourcesEntity,
    ) {
        if (
            config.baseUrl.isNotBlank() &&
            row.baseUrl != config.baseUrl &&
            !isUserMirrorSourceUrl(row.baseUrl, config.baseUrl, config.previousHosts)
        ) {
            check(row.baseVersion < Int.MAX_VALUE)
            // Page ownership/migration belongs exclusively to SourceCatalogSelectionMigration.
            sources.updateBaseUrlAndVersionByName(config.api, config.baseUrl, row.baseVersion + 1)
        }
        if (
            config.imageBase.isNotBlank() &&
            row.imageBaseUrl != config.imageBase &&
            !isUserMirrorSourceUrl(row.imageBaseUrl, config.imageBase, config.previousImageHosts)
        ) {
            check(row.imageUrlVersion < Int.MAX_VALUE)
            images.migrateImageUrls(
                apiName = config.api,
                newImageBaseUrl = config.imageBase,
                fromHosts = sourceBaseUrlHost(row.imageBaseUrl)?.let(::setOf),
            )
            sources.updateImageBaseUrlAndVersionByName(config.api, config.imageBase, row.imageUrlVersion + 1)
        }
    }

    private companion object {
        const val LIFECYCLE_ACTIVE = "active"
        const val LIFECYCLE_DISABLED = "disabled"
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
    )

/** Mirror metadata preserves an explicit user choice; it grants NO page alias/rewrite authority. */
internal fun isUserMirrorSourceUrl(
    rowUrl: String,
    configUrl: String,
    previousHosts: List<String>,
): Boolean {
    val rowHost = sourceBaseUrlHost(rowUrl)
    return previousHosts.isNotEmpty() &&
        rowHost != null &&
        rowHost != sourceBaseUrlHost(configUrl) &&
        previousHosts.none { it.lowercase() == rowHost }
}
