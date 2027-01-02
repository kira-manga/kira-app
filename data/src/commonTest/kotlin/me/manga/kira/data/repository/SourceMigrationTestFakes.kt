package me.manga.kira.data.repository

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot

internal val testDispatchers =
    object : DispatcherProvider {
        override val main: CoroutineDispatcher get() = Dispatchers.Unconfined
        override val mainImmediate: CoroutineDispatcher get() = Dispatchers.Unconfined
        override val default: CoroutineDispatcher get() = Dispatchers.Unconfined
        override val io: CoroutineDispatcher get() = Dispatchers.Unconfined
        override val unconfined: CoroutineDispatcher get() = Dispatchers.Unconfined
    }

@Suppress("LongParameterList")
internal fun sourceRow(
    name: String,
    baseUrl: String,
    imageBaseUrl: String = "",
    isEnabled: Boolean = true,
    priority: Int = 0,
    language: String = "(AR)",
    baseVersion: Int = 0,
    imageUrlVersion: Int = 0,
): SourcesEntity =
    SourcesEntity(
        name = name,
        isEnabled = isEnabled,
        priority = priority,
        language = language,
        baseUrl = baseUrl,
        baseVersion = baseVersion,
        imageBaseUrl = imageBaseUrl,
        imageUrlVersion = imageUrlVersion,
    )

@Suppress("TooManyFunctions")
internal class StatefulSourcesDao(
    seed: List<SourcesEntity> = emptyList(),
) : SourcesDao {
    private val flow = MutableStateFlow(seed)
    val rows: List<SourcesEntity> get() = flow.value
    val inserts = mutableListOf<SourcesEntity>()
    val baseUpdates = mutableListOf<Triple<String, String, Int>>()
    val imageUpdates = mutableListOf<Triple<String, String, Int>>()
    val siteStateUpdates = mutableListOf<Pair<String, SourceState>>()
    val deletes = mutableListOf<String>()
    val enabledCalls = mutableListOf<Pair<String, Boolean>>()
    val bulkEnabledCalls = mutableListOf<Pair<List<String>, Boolean>>()

    fun current(): List<SourcesEntity> = flow.value

    override fun getAllSources(): Flow<List<SourcesEntity>> = flow

    override suspend fun getAllSourcesOnce(): List<SourcesEntity> = flow.value

    override suspend fun insert(source: SourcesEntity): Long {
        inserts += source
        flow.value = flow.value.filterNot { it.name == source.name } + source
        return 1L
    }

    override suspend fun updateBaseUrlAndVersionByName(
        name: String,
        baseUrl: String,
        version: Int,
    ): Int {
        baseUpdates += Triple(name, baseUrl, version)
        val before = flow.value
        flow.value = before.map { if (it.name == name) it.copy(baseUrl = baseUrl, baseVersion = version) else it }
        return if (before.any { it.name == name }) 1 else 0
    }

    override suspend fun updateBaseUrlWithUserFlag(
        name: String,
        baseUrl: String,
        version: Int,
        userEdited: Boolean,
    ): Int {
        baseUpdates += Triple(name, baseUrl, version)
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.name == name) {
                    row.copy(baseUrl = baseUrl, baseVersion = version, userEditedBaseUrl = userEdited)
                } else {
                    row
                }
            }
        return if (before.any { it.name == name }) 1 else 0
    }

    override suspend fun updateImageBaseUrlAndVersionByName(
        apiName: String,
        newImageBaseUrl: String,
        newImageVersion: Int,
    ): Int {
        imageUpdates += Triple(apiName, newImageBaseUrl, newImageVersion)
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.name == apiName) {
                    row.copy(imageBaseUrl = newImageBaseUrl, imageUrlVersion = newImageVersion)
                } else {
                    row
                }
            }
        return if (before.any { it.name == apiName }) 1 else 0
    }

    override suspend fun setEnabledByName(
        name: String,
        enabled: Boolean,
    ): Int {
        enabledCalls += name to enabled
        val before = flow.value
        flow.value = before.map { if (it.name == name) it.copy(isEnabled = enabled) else it }
        return if (before.any { it.name == name }) 1 else 0
    }

    override suspend fun setEnabledByNames(
        names: List<String>,
        enabled: Boolean,
    ): Int {
        bulkEnabledCalls += names.toList() to enabled
        val selected = names.toSet()
        val before = flow.value
        flow.value = before.map { if (it.name in selected) it.copy(isEnabled = enabled) else it }
        return before.count { it.name in selected }
    }

    override suspend fun updateSiteStateByName(
        name: String,
        siteState: SourceState,
    ): Int {
        siteStateUpdates += name to siteState
        val before = flow.value
        flow.value = before.map { if (it.name == name) it.copy(siteState = siteState) else it }
        return if (before.any { it.name == name }) 1 else 0
    }

    override suspend fun deleteSourceByName(name: String): Int {
        deletes += name
        val before = flow.value
        flow.value = before.filterNot { it.name == name }
        return if (before.any { it.name == name }) 1 else 0
    }

    override suspend fun disableOutsideCatalog(activeApis: List<String>): Int {
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.origin != SourcesEntity.ORIGIN_OFFICIAL || row.name in activeApis) {
                    row
                } else {
                    row.copy(isEnabled = false)
                }
            }
        return before.count {
            it.origin == SourcesEntity.ORIGIN_OFFICIAL && it.name !in activeApis && it.isEnabled
        }
    }

    override suspend fun deleteOutsideCatalog(activeApis: List<String>): Int {
        val before = flow.value
        flow.value =
            before.filter { row ->
                row.origin != SourcesEntity.ORIGIN_OFFICIAL || row.name in activeApis
            }
        return before.size - flow.value.size
    }

    override suspend fun deleteByRepoId(repoId: String): Int {
        val before = flow.value
        flow.value =
            before.filterNot { row ->
                row.origin == SourcesEntity.ORIGIN_EXTERNAL && row.repoId == repoId
            }
        return before.size - flow.value.size
    }

    override suspend fun setEnabledByRepoId(
        repoId: String,
        enabled: Boolean,
    ): Int {
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.origin == SourcesEntity.ORIGIN_EXTERNAL && row.repoId == repoId) {
                    row.copy(isEnabled = enabled)
                } else {
                    row
                }
            }
        return before.count { it.origin == SourcesEntity.ORIGIN_EXTERNAL && it.repoId == repoId }
    }

    override suspend fun getExternalByRepoId(repoId: String): List<SourcesEntity> =
        flow.value
            .filter { it.origin == SourcesEntity.ORIGIN_EXTERNAL && it.repoId == repoId }
            .sortedBy { it.priority }

    override suspend fun disableExternalOutsideCatalog(
        repoId: String,
        activeApis: List<String>,
    ): Int {
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.origin == SourcesEntity.ORIGIN_EXTERNAL &&
                    row.repoId == repoId &&
                    row.name !in activeApis
                ) {
                    row.copy(isEnabled = false)
                } else {
                    row
                }
            }
        return before.count {
            it.origin == SourcesEntity.ORIGIN_EXTERNAL &&
                it.repoId == repoId &&
                it.name !in activeApis &&
                it.isEnabled
        }
    }

    override suspend fun deleteExternalOutsideCatalog(
        repoId: String,
        activeApis: List<String>,
    ): Int {
        val before = flow.value
        flow.value =
            before.filterNot { row ->
                row.origin == SourcesEntity.ORIGIN_EXTERNAL &&
                    row.repoId == repoId &&
                    row.name !in activeApis
            }
        return before.size - flow.value.size
    }

    override suspend fun updateCatalogMetadata(
        api: String,
        priority: Int,
        language: String,
        siteState: SourceState,
    ): Int {
        val before = flow.value
        flow.value =
            before.map { row ->
                if (row.name == api) {
                    row.copy(priority = priority, language = language, siteState = siteState)
                } else {
                    row
                }
            }
        return if (before.any { it.name == api }) 1 else 0
    }

    override suspend fun getBaseUrlFor(name: String): String? = flow.value.firstOrNull { it.name == name }?.baseUrl

    override fun getSiteStateByName(name: String) = flowOf(flow.value.firstOrNull { it.name == name }?.siteState)

    override suspend fun getSiteStateByNameSync(name: String) = flow.value.firstOrNull { it.name == name }?.siteState
}

internal class PilotRegistry(
    private val piloted: Set<String>,
    private val descriptors: Map<String, RuntimeSourceDescriptor> = emptyMap(),
    private val client: (String) -> MangaSourceClient? = { null },
) : SourceRegistry {
    override val catalog: Flow<SourceCatalogSnapshot> =
        flowOf(
            SourceCatalogSnapshot(
                revision = 1,
                descriptors = genericDescriptors().filter { it.isGeneric && it.lifecycle == "active" },
            ),
        )

    override fun get(api: String): MangaSourceClient? = if (api in piloted) client(api) else null

    override fun isConfigBacked(api: String): Boolean = api in piloted

    override fun descriptor(api: String): RuntimeSourceDescriptor? = descriptors[api] ?: fakeIfPiloted(api)

    override fun genericDescriptors(): List<RuntimeSourceDescriptor> = piloted.map(::resolveDescriptor)

    private fun resolveDescriptor(api: String): RuntimeSourceDescriptor = descriptors[api] ?: fakeDescriptor(api)

    private fun fakeIfPiloted(api: String): RuntimeSourceDescriptor? = if (api in piloted) fakeDescriptor(api) else null
}

/** Descriptor a fake registry synthesizes for a piloted api — mirrors `toRuntimeDescriptor` defaults. */
internal fun fakeDescriptor(
    api: String,
    language: String = "(AR)",
): RuntimeSourceDescriptor =
    RuntimeSourceDescriptor(
        api = api,
        displayName = api,
        language = language,
        engine = "generic",
        baseUrl = "https://$api.test",
        priority = 0,
        enabledByDefault = false,
        siteState = "WORKING",
        lifecycle = "active",
        iconResourceKey = null,
        iconRemoteUrl = null,
        blacklistGenres = emptyList(),
        headers = emptyMap(),
    )
