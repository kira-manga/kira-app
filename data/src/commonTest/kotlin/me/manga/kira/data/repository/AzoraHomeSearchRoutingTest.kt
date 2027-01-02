package me.manga.kira.data.repository

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.data.local.dao.SourcesDao
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.home.FeaturedManga
import me.manga.kira.domain.model.home.HomeChapterRef
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.presentation.features.repo_settings.domain.SourcesRepository
import me.manga.kira.sources.contracts.MangaSourceClient
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceCatalogSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies Home + Search routing through the generic [SourceRegistry], tab-index space alignment,
 * error classification, and concurrent fetch-more/reset accumulator isolation.
 */
@Suppress("TooManyFunctions")
class AzoraHomeSearchRoutingTest {
    private val testDispatchers =
        object : DispatcherProvider {
            override val main: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val mainImmediate: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val default: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val io: CoroutineDispatcher get() = Dispatchers.Unconfined
            override val unconfined: CoroutineDispatcher get() = Dispatchers.Unconfined
        }

    private val genericHomeItem =
        HomeFeedItem(
            api = "Azora",
            language = "(AR)",
            title = "GENERIC",
            url = "g-url",
            coverUrl = "",
            rating = TEST_RATING,
            genres = listOf("Action"),
            recentChapters = listOf(HomeChapterRef(number = "Chapter 9", url = "g-chapter-url", isDownloaded = false)),
        )

    private fun homeRepo(
        api: String,
        registry: SourceRegistry,
    ) = HomeFeedRepositoryImpl(
        sourcesRepository = seededSources(listOf(api)),
        dispatchers = testDispatchers,
        sourceRegistry = registry,
    )

    private fun searchRepo(
        api: String,
        registry: SourceRegistry,
    ) = SearchRepositoryImpl(
        sourcesRepository = seededSources(listOf(api)),
        dispatchers = testDispatchers,
        sourceRegistry = registry,
    )

    @Test
    fun azoraHomeRoutesThroughRegistryAndPreservesRecentChapters() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, home = { AppResult.Success(listOf(genericHomeItem)) })
                }
            val repo = homeRepo("Azora", registry)

            val result = repo.fetchHome(reset = true).valueOrFail()
            assertEquals(listOf("GENERIC"), result.map { it.title })
            assertEquals(listOf("Chapter 9"), result[0].recentChapters.map { it.number })
            assertEquals(listOf("Azora"), registry.getCalls)
        }

    @Test
    fun azoraSearchRoutesThroughRegistry() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, search = { AppResult.Success(listOf(genericHomeItem)) })
                }
            val repo = searchRepo("Azora", registry)

            val result = repo.searchSource("one piece", FilterSelections()).valueOrFail()
            assertEquals(listOf("GENERIC"), result.map { it.title })
            assertEquals(listOf("Azora"), registry.getCalls)
        }

    @Test
    fun sourceAbsentFromCatalogIsNotAvailableToHome() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { error("inactive source must not have a client") }
            val repo = homeRepo("Other", registry)

            val result = repo.fetchHome(reset = true)
            assertTrue(result is AppResult.Failure && result.error is AppError.Validation.NoEnabledSources)
            assertEquals(emptyList(), registry.getCalls)
        }

    @Test
    fun sourceAbsentFromCatalogIsNotAvailableToSearch() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { error("inactive source must not have a client") }
            val repo = searchRepo("Other", registry)

            val result = repo.searchSource("q", FilterSelections())
            assertTrue(result is AppResult.Failure && result.error is AppError.Validation.NoEnabledSources)
            assertEquals(emptyList(), registry.getCalls)
        }

    @Test
    fun azoraHomeRegistryFailureIsSurfacedThroughData() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, home = { AppResult.Failure(AppError.Network.Http(HTTP_FORBIDDEN)) })
                }
            val repo = homeRepo("Azora", registry)

            val result = repo.fetchHome(reset = true)
            val err = (result as? AppResult.Failure)?.error as? AppError.Network.Http
            assertEquals(HTTP_FORBIDDEN, err?.statusCode)
        }

    @Test
    fun azoraSearchRegistryFailureIsSurfacedThroughData() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, search = { AppResult.Failure(AppError.Network.Http(HTTP_FORBIDDEN)) })
                }
            val repo = searchRepo("Azora", registry)

            val result = repo.searchSource("q", FilterSelections())
            val err = (result as? AppResult.Failure)?.error as? AppError.Network.Http
            assertEquals(HTTP_FORBIDDEN, err?.statusCode)
        }

    @Test
    fun thrownActiveSourceResolutionIsClassifiedNotRaw() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { error("unused") }
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository =
                        SourcesRepository(
                            sourcesDao = ThrowingSourcesDao,
                            prefs = SharedPrefsHelper(MapSettings()),
                        ),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )
            val result = repo.fetchHome(reset = true)
            assertTrue(result is AppResult.Failure)
            assertEquals(emptyList(), registry.getCalls)
        }

    @Test
    fun zeroEnabledSourcesSurfacesFailureInsteadOfSilentEmptyHome() =
        runTest {
            val registry = FakeRegistry(piloted = emptySet()) { error("no sources to serve") }
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository = seededSources(emptyList()),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            val result = repo.fetchHome(reset = true)

            assertTrue(result is AppResult.Failure, "expected a typed Failure, got $result")
            assertTrue(result.error is AppError.Validation.NoEnabledSources)
            assertEquals(emptyList(), registry.getCalls)
        }

    @Test
    fun configuredButDisabledSourcesReturnNoEnabledSourcesError() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { error("disabled source must not fetch") }
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository =
                        seededSources(
                            apis = listOf("Azora", "Other"),
                            enabledByApi = mapOf("Azora" to false, "Other" to true),
                        ),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            val result = repo.fetchHome(reset = true)

            assertTrue(result is AppResult.Failure)
            assertTrue(result.error is AppError.Validation.NoEnabledSources)
            assertEquals(emptyList(), registry.getCalls)
        }

    @Test
    fun homeTabsExcludeUncatalogedSources() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { StubClient(it) }
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository = seededSources(listOf("Azora", "Other")),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            val tabs = repo.observeSourceTabs().first()

            assertEquals(listOf("Azora"), tabs.map { it.api })
        }

    @Test
    fun homeActiveSourceFallsBackToPilotedWhenPersistedActiveIsUncataloged() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, home = { AppResult.Success(listOf(genericHomeItem)) })
                }
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository = seededSources(listOf("Other", "Azora")),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            val result = repo.fetchHome(reset = true).valueOrFail()

            assertEquals(listOf("GENERIC"), result.map { it.title })
            assertEquals(listOf("Azora"), registry.getCalls)
        }

    @Test
    fun tabTapsAndHighlightUseFilteredSpaceWhenUncatalogedRowsShiftEnabledList() =
        runTest {
            val registry = FakeRegistry(piloted = setOf("Azora")) { StubClient(it) }
            val sources = seededSources(listOf("Other", "Azora"))
            val repo =
                HomeFeedRepositoryImpl(
                    sourcesRepository = sources,
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            repo.selectTab(0)

            assertEquals("Azora", sources.activeApiFlow.value)
            assertEquals(0, repo.observeActiveTabIndex().first())
        }

    @Test
    fun searchAllReposOnlyFansOutToPilotedSources() =
        runTest {
            val registry =
                FakeRegistry(piloted = setOf("Azora")) {
                    StubClient(it, search = { AppResult.Success(listOf(genericHomeItem)) })
                }
            val repo =
                SearchRepositoryImpl(
                    sourcesRepository = seededSources(listOf("Azora", "Other")),
                    dispatchers = testDispatchers,
                    sourceRegistry = registry,
                )

            val emissions = mutableListOf<Map<String, AppResult<List<HomeFeedItem>>?>>()
            repo.searchAllRepos("q").collect { emissions += it }
            val finalMap = emissions.last()

            assertEquals(setOf("Azora"), finalMap.keys)
            assertEquals(listOf("GENERIC"), (finalMap.getValue("Azora") as AppResult.Success).value.map { it.title })
        }

    @Test
    fun staleFetchMoreWriteBackIsDiscardedAfterReset() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val client =
                GatedClient("Azora") { page ->
                    when (page) {
                        1 -> AppResult.Success(listOf(feedItem("fresh-1")))
                        2 -> {
                            gate.await()
                            AppResult.Success(listOf(feedItem("stale-2")))
                        }
                        else -> AppResult.Success(emptyList())
                    }
                }
            val repo = homeRepo("Azora", FakeRegistry(piloted = setOf("Azora")) { client })
            repo.fetchHome(reset = true)
            val zombie = launch(start = CoroutineStart.UNDISPATCHED) { repo.fetchMore(2) }
            repo.fetchHome(reset = true)
            gate.complete(Unit)
            zombie.join()

            val probe = (repo.fetchMore(PROBE_PAGE) as AppResult.Success).value
            assertEquals(listOf("fresh-1"), probe.map { it.title })
        }

    @Test
    fun overlappingFetchMoresUnderOneGenerationBothPagesSurvive() =
        runTest {
            val gate2 = CompletableDeferred<Unit>()
            val gate3 = CompletableDeferred<Unit>()
            val client =
                GatedClient("Azora") { page ->
                    when (page) {
                        1 -> AppResult.Success(listOf(feedItem("a")))
                        2 -> {
                            gate2.await()
                            AppResult.Success(listOf(feedItem("b")))
                        }
                        PAGE_THREE -> {
                            gate3.await()
                            AppResult.Success(listOf(feedItem("c")))
                        }
                        else -> AppResult.Success(emptyList())
                    }
                }
            val repo = homeRepo("Azora", FakeRegistry(piloted = setOf("Azora")) { client })
            repo.fetchHome(reset = true)
            val fetch2 = launch(start = CoroutineStart.UNDISPATCHED) { repo.fetchMore(2) }
            val fetch3 = launch(start = CoroutineStart.UNDISPATCHED) { repo.fetchMore(PAGE_THREE) }
            gate3.complete(Unit)
            fetch3.join()
            gate2.complete(Unit)
            fetch2.join()

            val probe = (repo.fetchMore(PROBE_PAGE) as AppResult.Success).value
            assertEquals(listOf("a", "c", "b"), probe.map { it.title })
        }

    @Test
    fun concurrentFetchesAndResetsNeverMixDuplicateOrLeakAcrossRounds() =
        runTest {
            var round = 0
            val client =
                GatedClient("Azora") { page ->
                    when (page) {
                        1 -> AppResult.Success(listOf(feedItem("r$round-fresh")))
                        PROBE_PAGE -> AppResult.Success(emptyList())
                        else -> AppResult.Success(listOf(feedItem("r$round-p$page")))
                    }
                }
            val repo = homeRepo("Azora", FakeRegistry(piloted = setOf("Azora")) { client })
            withContext(Dispatchers.Default) {
                repeat(STRESS_ROUNDS) { r ->
                    round = r
                    repo.fetchHome(reset = true)
                    val fetches = (2..PAGE_FOUR).map { p -> launch { repo.fetchMore(p) } }
                    val racingReset = launch { repo.fetchHome(reset = true) }
                    fetches.forEach { it.join() }
                    racingReset.join()

                    val probe = (repo.fetchMore(PROBE_PAGE) as AppResult.Success).value
                    val titles = probe.map { it.title }
                    assertEquals(titles.distinct(), titles, "round $r: duplicated rows: $titles")
                    assertTrue(
                        titles.all { it.startsWith("r$r-") },
                        "round $r: stale rows from a previous round leaked: $titles",
                    )
                    val freshCount = titles.count { it == "r$r-fresh" }
                    assertEquals(1, freshCount, "round $r: fresh row missing/duplicated: $titles")
                }
            }
        }

    private fun <T> AppResult<T>.valueOrFail(): T = (this as AppResult.Success).value

    private fun seededSources(
        apis: List<String>,
        enabled: Boolean = true,
        enabledByApi: Map<String, Boolean> = emptyMap(),
    ) = SourcesRepository(
        sourcesDao = SeededSourcesDao(apis, enabled, enabledByApi),
        prefs = SharedPrefsHelper(MapSettings()),
    )

    private class FakeRegistry(
        private val piloted: Set<String>,
        private val client: (String) -> MangaSourceClient?,
    ) : SourceRegistry {
        override val catalog: Flow<SourceCatalogSnapshot> = flowOf(SourceCatalogSnapshot(1, genericDescriptors()))
        val getCalls = mutableListOf<String>()

        override fun get(api: String): MangaSourceClient? {
            getCalls += api
            return if (api in piloted) client(api) else null
        }

        override fun isConfigBacked(api: String): Boolean = api in piloted

        override fun descriptor(api: String): RuntimeSourceDescriptor? =
            if (api in piloted) {
                fakeDescriptor(api)
            } else {
                null
            }

        override fun genericDescriptors(): List<RuntimeSourceDescriptor> = piloted.map(::fakeDescriptor)
    }

    private class StubClient(
        override val api: String,
        private val home: () -> AppResult<List<HomeFeedItem>> = { AppResult.Success(emptyList()) },
        private val search: () -> AppResult<List<HomeFeedItem>> = { AppResult.Success(emptyList()) },
    ) : MangaSourceClient {
        override suspend fun home(page: Int) = home()

        override suspend fun featured(page: Int) = AppResult.Success(emptyList<FeaturedManga>())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ) = search()

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = error("not used")

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = error("not used")
    }

    private class GatedClient(
        override val api: String,
        private val homeByPage: suspend (Int) -> AppResult<List<HomeFeedItem>>,
    ) : MangaSourceClient {
        override suspend fun home(page: Int) = homeByPage(page)

        override suspend fun featured(page: Int) = AppResult.Success(emptyList<FeaturedManga>())

        override suspend fun search(
            query: String,
            page: Int,
            filters: FilterSelections,
        ) = AppResult.Success(emptyList<HomeFeedItem>())

        override suspend fun details(manga: Manga): AppResult<MangaDetails> = error("not used")

        override fun pages(
            manga: Manga,
            chapter: Chapter,
        ): Flow<AppResult<List<Page>>> = error("not used")
    }

    private fun feedItem(title: String) =
        HomeFeedItem(
            api = "Azora",
            language = "(AR)",
            title = title,
            url = "u/$title",
            coverUrl = "",
            rating = TEST_RATING,
            genres = emptyList(),
            recentChapters = emptyList(),
        )

    private object ThrowingSourcesDao : SourcesDao {
        override fun getAllSources(): Flow<List<SourcesEntity>> = flow { error("db read error") }

        override suspend fun getAllSourcesOnce(): List<SourcesEntity> = error("db read error")

        override suspend fun insert(source: SourcesEntity): Long = 1L

        override suspend fun setEnabledByName(
            name: String,
            enabled: Boolean,
        ): Int = 0

        override suspend fun setEnabledByNames(
            names: List<String>,
            enabled: Boolean,
        ): Int = 0

        override suspend fun getBaseUrlFor(name: String): String? = null

        override fun getSiteStateByName(name: String): Flow<SourceState?> = flowOf(null)

        override suspend fun getSiteStateByNameSync(name: String): SourceState? = null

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

    private class SeededSourcesDao(
        apis: List<String>,
        enabled: Boolean = true,
        enabledByApi: Map<String, Boolean> = emptyMap(),
    ) : SourcesDao {
        private val rows =
            apis.mapIndexed { i, api ->
                SourcesEntity(
                    name = api,
                    isEnabled = enabledByApi[api] ?: enabled,
                    priority = i,
                    language = "(AR)",
                    siteState = SourceState.WORKING,
                    baseUrl = "https://$api.test/",
                    baseVersion = 1,
                    imageBaseUrl = "https://$api.test/",
                    imageUrlVersion = 0,
                )
            }

        override fun getAllSources(): Flow<List<SourcesEntity>> = flowOf(rows)

        override suspend fun getAllSourcesOnce(): List<SourcesEntity> = rows

        override suspend fun insert(source: SourcesEntity): Long = 1L

        override suspend fun setEnabledByName(
            name: String,
            enabled: Boolean,
        ): Int = 0

        override suspend fun setEnabledByNames(
            names: List<String>,
            enabled: Boolean,
        ): Int = 0

        override suspend fun getBaseUrlFor(name: String): String? = rows.firstOrNull { it.name == name }?.baseUrl

        override fun getSiteStateByName(name: String): Flow<SourceState?> = flowOf(rows.firstOrNull { it.name == name }?.siteState)

        override suspend fun getSiteStateByNameSync(name: String): SourceState? = rows.firstOrNull { it.name == name }?.siteState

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

    private companion object {
        const val TEST_RATING = 7
        const val HTTP_FORBIDDEN = 403
        const val PAGE_THREE = 3
        const val PAGE_FOUR = 4
        const val PROBE_PAGE = 99
        const val STRESS_ROUNDS = 100
    }
}
