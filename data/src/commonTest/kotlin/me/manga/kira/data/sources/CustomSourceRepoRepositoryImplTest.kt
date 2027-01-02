package me.manga.kira.data.sources

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.data.repository.StatefulSourcesDao
import me.manga.kira.data.repository.sourceRow
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CustomSourceRepoRepositoryImplTest {
    private val repoUrl = "https://community.example.org/kira-repo.json"
    private val repoId = OpenSourceNamespace.repoIdForUrl(repoUrl)
    private val extApiAlpha = OpenSourceNamespace.namespacedApi(repoId, "alpha")
    private val extApiBeta = OpenSourceNamespace.namespacedApi(repoId, "beta")

    private fun externalConfig(
        api: String,
        enabled: Boolean = true,
    ): SourceConfig =
        SourceConfig(
            api = api,
            language = "en",
            displayName = api,
            baseUrl = "https://manga.example.org",
            enabled = enabled,
            engine = "generic",
        )

    private class FakeCatalogOperations(
        private val repoId: String,
        private val url: String,
        var configs: List<SourceConfig>,
    ) : ExternalRepoCatalogOperations {
        private val mutableRepos = MutableStateFlow<List<ExternalRepoRecord>>(emptyList())
        override val repos: StateFlow<List<ExternalRepoRecord>> = mutableRepos.asStateFlow()

        override suspend fun addRepo(rawUrl: String): AppResult<ExternalRepoRecord> {
            val record =
                ExternalRepoRecord(
                    repoId = repoId,
                    url = url,
                    name = "Community Repo",
                    sourceCount = configs.size,
                    isEnabled = true,
                    addedAtEpochMillis = 1_000L,
                    lastSyncedAtEpochMillis = 2_000L,
                )
            mutableRepos.value = listOf(record)
            return AppResult.Success(record)
        }

        override suspend fun refreshRepo(repoId: String): AppResult<ExternalRepoRecord> {
            val updated =
                mutableRepos.value.first { it.repoId == repoId }.copy(
                    sourceCount = configs.size,
                    lastSyncedAtEpochMillis = 3_000L,
                )
            mutableRepos.value = listOf(updated)
            return AppResult.Success(updated)
        }

        override suspend fun refreshAllRepos(): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun setRepoEnabled(
            repoId: String,
            enabled: Boolean,
        ): AppResult<Unit> {
            mutableRepos.value =
                mutableRepos.value.map { if (it.repoId == repoId) it.copy(isEnabled = enabled) else it }
            return AppResult.Success(Unit)
        }

        override suspend fun removeRepo(repoId: String): AppResult<Unit> {
            mutableRepos.value = mutableRepos.value.filterNot { it.repoId == repoId }
            configs = emptyList()
            return AppResult.Success(Unit)
        }

        override fun activeSourceConfigsForRepo(repoId: String): List<SourceConfig> {
            val matches = repoId == this.repoId
            return if (matches) configs else emptyList()
        }
    }

    @Test
    fun addRefreshToggleAndRemoveProjectExternalSourcesAndCleanHeadersWithoutTouchingOfficial() =
        runTest {
            val official = sourceRow(name = "OfficialSource", baseUrl = "https://official.example.org")
            val sourcesDao = StatefulSourcesDao(seed = listOf(official))
            val dataStore = DataStoreHelper(MapSettings())
            dataStore.saveHeadersForApi("OfficialSource", mapOf("Cookie" to "keep=1"))
            dataStore.saveHeadersForApi(extApiAlpha, mapOf("Cookie" to "drop=1"))
            dataStore.saveHeadersForApi(extApiBeta, mapOf("Cookie" to "drop=2"))

            val ops =
                FakeCatalogOperations(
                    repoId = repoId,
                    url = repoUrl,
                    configs = listOf(externalConfig(extApiAlpha), externalConfig(extApiBeta)),
                )
            val repo = CustomSourceRepoRepositoryImpl(ops, sourcesDao, dataStore)

            val added = repo.addRepo(repoUrl)
            assertTrue(added is AppResult.Success)
            assertEquals(
                setOf("OfficialSource", extApiAlpha, extApiBeta),
                sourcesDao.current().map { it.name }.toSet(),
            )
            val extRows = sourcesDao.getExternalByRepoId(repoId)
            assertEquals(2, extRows.size)
            assertTrue(extRows.all { it.origin == SourcesEntity.ORIGIN_EXTERNAL && it.repoId == repoId })

            // Disable repo: only external rows are disabled; official remains enabled.
            assertTrue(repo.setRepoEnabled(repoId, enabled = false) is AppResult.Success)
            assertTrue(sourcesDao.current().first { it.name == "OfficialSource" }.isEnabled)
            assertTrue(sourcesDao.getExternalByRepoId(repoId).none { it.isEnabled })

            // Refresh after beta is removed from the upstream JSON: beta row is pruned, official intact.
            assertTrue(repo.setRepoEnabled(repoId, enabled = true) is AppResult.Success)
            ops.configs = listOf(externalConfig(extApiAlpha))
            assertTrue(repo.refreshRepo(repoId) is AppResult.Success)
            assertEquals(listOf(extApiAlpha), sourcesDao.getExternalByRepoId(repoId).map { it.name })
            assertTrue(sourcesDao.current().any { it.name == "OfficialSource" })

            // Remove repo: deletes external rows and wipes their stored headers, preserving official headers.
            assertTrue(repo.removeRepo(repoId) is AppResult.Success)
            assertTrue(sourcesDao.getExternalByRepoId(repoId).isEmpty())
            assertEquals(listOf("OfficialSource"), sourcesDao.current().map { it.name })
            assertEquals(mapOf("Cookie" to "keep=1"), dataStore.getHeadersForApi("OfficialSource"))
            assertTrue(dataStore.getHeadersForApi(extApiAlpha).isNullOrEmpty())
        }
}
