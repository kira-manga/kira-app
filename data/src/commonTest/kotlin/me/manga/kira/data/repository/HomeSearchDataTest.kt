package me.manga.kira.data.repository

import app.cash.turbine.test
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.data.mapper.toSiteState
import me.manga.kira.data.mapper.toSourceTab
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.home.SiteState
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.manga.kira.presentation.features.repo_settings.domain.SourcesRepository as LegacySourcesRepository

/**
 * Unit tests for the Home + Search `:data` slice: tab/site-state mapping plus generic-catalog
 * routing backed by the Room source-selection store.
 */
class HomeSearchDataTest {
    private val testDispatchers =
        object : DispatcherProvider {
            override val main: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val mainImmediate: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val default: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val io: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val unconfined: CoroutineDispatcher get() = Dispatchers.Unconfined
        }

    private class FakeSourcesDao(
        apis: List<String>,
    ) : SourcesDao {
        private val rows =
            apis.mapIndexed { i, api ->
                SourcesEntity(
                    name = api,
                    isEnabled = true,
                    priority = i,
                    language = "en",
                    siteState = SourceState.WORKING,
                    baseUrl = "https://$api/",
                    baseVersion = 0,
                    imageBaseUrl = "https://$api/img/",
                    imageUrlVersion = 0,
                )
            }

        override fun getAllSources(): Flow<List<SourcesEntity>> = flowOf(rows)

        override suspend fun getAllSourcesOnce(): List<SourcesEntity> = rows

        override suspend fun insert(source: SourcesEntity): Long = 1L

        override suspend fun setEnabledByName(
            name: String,
            enabled: Boolean,
        ): Int = 1

        override suspend fun setEnabledByNames(
            names: List<String>,
            enabled: Boolean,
        ): Int = 0

        override suspend fun getBaseUrlFor(name: String): String? = rows.firstOrNull { it.name == name }?.baseUrl

        override fun getSiteStateByName(name: String): Flow<SourceState?> =
            flowOf(
                rows.firstOrNull { it.name == name }?.siteState,
            )

        override suspend fun getSiteStateByNameSync(name: String): SourceState? =
            rows
                .firstOrNull { it.name == name }
                ?.siteState

        override suspend fun updateBaseUrlAndVersionByName(
            name: String,
            baseUrl: String,
            version: Int,
        ): Int = 0

        override suspend fun updateBaseUrlWithUserFlag(
            name: String,
            baseUrl: String,
            version: Int,
            userEdited: Boolean,
        ): Int = 0

        override suspend fun updateImageBaseUrlAndVersionByName(
            apiName: String,
            newImageBaseUrl: String,
            newImageVersion: Int,
        ): Int = 0

        override suspend fun updateSiteStateByName(
            name: String,
            siteState: SourceState,
        ): Int = 0

        override suspend fun deleteSourceByName(name: String): Int = 0

        override suspend fun disableOutsideCatalog(activeApis: List<String>): Int = 0

        override suspend fun deleteOutsideCatalog(activeApis: List<String>): Int = 0

        override suspend fun deleteByRepoId(repoId: String): Int = 0

        override suspend fun setEnabledByRepoId(
            repoId: String,
            enabled: Boolean,
        ): Int = 0

        override suspend fun getExternalByRepoId(repoId: String): List<SourcesEntity> = emptyList()

        override suspend fun disableExternalOutsideCatalog(
            repoId: String,
            activeApis: List<String>,
        ): Int = 0

        override suspend fun deleteExternalOutsideCatalog(
            repoId: String,
            activeApis: List<String>,
        ): Int = 0

        override suspend fun updateCatalogMetadata(
            api: String,
            priority: Int,
            language: String,
            siteState: SourceState,
        ): Int = 0
    }

    private fun legacySources(apis: List<String>): LegacySourcesRepository =
        LegacySourcesRepository(
            sourcesDao = FakeSourcesDao(apis),
            prefs = SharedPrefsHelper(MapSettings()),
        )

    @Test
    fun sourceTabInvalidPersistedBaseUrlUsesValidatedDescriptorUrl() {
        val row =
            SourcesEntity(
                name = "Azora",
                isEnabled = true,
                priority = 0,
                language = "(AR)",
                siteState = SourceState.WORKING,
                baseUrl = "about:about",
                baseVersion = 0,
                imageBaseUrl = "",
                imageUrlVersion = 0,
            )
        val descriptor =
            RuntimeSourceDescriptor(
                api = "Azora",
                displayName = "Azora",
                language = "(AR)",
                engine = "generic",
                baseUrl = "https://api.azorafly.com",
                priority = 0,
                enabledByDefault = true,
                siteState = "WORKING",
                lifecycle = "active",
                iconResourceKey = "azora",
                iconRemoteUrl = null,
                blacklistGenres = emptyList(),
                headers = emptyMap(),
            )

        assertEquals("https://api.azorafly.com", row.toSourceTab(descriptor).baseUrl)
    }

    @Test
    fun sourceStateMapsValueForValueToSiteState() {
        assertEquals(SiteState.WORKING, SourceState.WORKING.toSiteState())
        assertEquals(SiteState.UNDER_MAINTENANCE, SourceState.UNDER_MAINTENANCE.toSiteState())
        assertEquals(SiteState.STOPPED, SourceState.STOPPED.toSiteState())
        assertEquals(SiteState.ADULT_18_PLUS, SourceState.ADULT_18_PLUS.toSiteState())
    }

    private class PilotedRegistry(
        private val clients: Map<String, MangaSourceClient>,
    ) : SourceRegistry {
        override val catalog: Flow<SourceCatalogSnapshot> = flowOf(SourceCatalogSnapshot(1, genericDescriptors()))

        override fun get(api: String): MangaSourceClient? = clients[api]

        override fun isConfigBacked(api: String): Boolean = api in clients

        override fun descriptor(api: String): RuntimeSourceDescriptor? =
            if (api in clients) {
                fakeDescriptor(api)
            } else {
                null
            }

        override fun genericDescriptors(): List<RuntimeSourceDescriptor> = clients.keys.map(::fakeDescriptor)
    }

    private class StubSourceClient(
        override val api: String,
        private val homeResult: AppResult<List<HomeFeedItem>> = AppResult.Success(emptyList()),
        private val searchResult: AppResult<List<HomeFeedItem>> = AppResult.Success(emptyList()),
    ) : MangaSourceClient {
        override suspend fun home(page: Int) = homeResult

        override suspend fun featured(page: Int) = AppResult.Success(emptyList<FeaturedManga>())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ) = searchResult

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = error("unused")

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = error("unused")
    }

    private fun homeRepo(
        api: String,
        result: AppResult<List<HomeFeedItem>>,
    ): HomeFeedRepositoryImpl =
        HomeFeedRepositoryImpl(
            sourcesRepository = legacySources(listOf(api)),
            dispatchers = testDispatchers,
            sourceRegistry = PilotedRegistry(mapOf(api to StubSourceClient(api, homeResult = result))),
        )

    @Test
    fun fetchHomeSuccessMapsItems() =
        runTest {
            val expected =
                listOf(
                    HomeFeedItem("src", "en", "A", "ua", "ia", null, emptyList(), emptyList()),
                    HomeFeedItem("src", "en", "B", "ub", "ib", RATING_FIVE, listOf("g"), emptyList()),
                )
            val result = homeRepo("src", AppResult.Success(expected)).fetchHome(reset = true)
            assertTrue(result is AppResult.Success)
            assertEquals(2, result.value.size)
            assertEquals("A", result.value[0].title)
            assertEquals("ib", result.value[1].coverUrl)
        }

    @Test
    fun fetchHomeErrorMapsToAppErrorBucket() =
        runTest {
            val result =
                homeRepo(
                    "src",
                    AppResult.Failure(AppError.Network.Http(statusCode = HTTP_SERVICE_UNAVAILABLE)),
                ).fetchHome(reset = true)
            assertTrue(result is AppResult.Failure)
            val err = result.error
            assertTrue(err is AppError.Network.Http)
            assertEquals(HTTP_SERVICE_UNAVAILABLE, err.statusCode)
        }

    @Test
    fun fetchHomeConnectivityErrorMapsToNoConnectivity() =
        runTest {
            val result =
                homeRepo(
                    "src",
                    AppResult.Failure(AppError.Network.NoConnectivity()),
                ).fetchHome(reset = false)
            assertTrue(result is AppResult.Failure)
            assertTrue(result.error is AppError.Network.NoConnectivity)
        }

    @Test
    fun searchAllReposEmitsPerRepoMap() =
        runTest {
            val registry =
                PilotedRegistry(
                    mapOf(
                        "A" to
                            StubSourceClient(
                                "A",
                                searchResult =
                                    AppResult.Success(
                                        listOf(
                                            HomeFeedItem("A", "en", "ra", "u", "i", null, emptyList(), emptyList()),
                                        ),
                                    ),
                            ),
                        "B" to StubSourceClient("B", searchResult = AppResult.Failure(AppError.Network.Timeout())),
                    ),
                )
            val impl =
                SearchRepositoryImpl(
                    sourcesRepository = legacySources(listOf("A", "B")),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            impl.searchAllRepos("naruto").test {
                val seed = awaitItem()
                assertEquals(setOf("A", "B"), seed.keys)
                assertTrue(seed.values.all { it == null })
                var last = awaitItem()
                while (last.size < 2 || last.values.any { it == null }) last = awaitItem()
                assertEquals(setOf("A", "B"), last.keys)
                assertTrue(last.getValue("A") is AppResult.Success)
                assertEquals(1, (last.getValue("A") as AppResult.Success).value.size)
                assertTrue(last.getValue("B") is AppResult.Failure)
                assertTrue((last.getValue("B") as AppResult.Failure).error is AppError.Network.Timeout)
                cancelAndIgnoreRemainingEvents()
            }
        }

    private companion object {
        const val RATING_FIVE = 5
        const val HTTP_SERVICE_UNAVAILABLE = 503
    }
}
