package me.manga.kira.presentation.home

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.home.SiteState
import me.manga.kira.domain.model.home.SourceTab
import me.manga.kira.domain.model.sources.Source
import me.manga.kira.domain.repository.MangaDetailsRepository
import me.manga.kira.domain.repository.SourcesRepository
import me.manga.kira.domain.usecase.details.FetchMangaDetailsUseCase
import me.manga.kira.domain.usecase.home.FetchFeaturedUseCase
import me.manga.kira.domain.usecase.home.FetchHomeFeedUseCase
import me.manga.kira.domain.usecase.home.FetchMoreHomeFeedUseCase
import me.manga.kira.domain.usecase.home.ObserveActiveTabIndexUseCase
import me.manga.kira.domain.usecase.home.ObserveSiteStateUseCase
import me.manga.kira.domain.usecase.home.ObserveSourceTabsUseCase
import me.manga.kira.domain.usecase.home.SelectSourceTabUseCase
import me.manga.kira.domain.usecase.library.ObserveLibraryUseCase
import me.manga.kira.domain.usecase.library.ToggleInLibraryUseCase
import me.manga.kira.domain.usecase.sources.ClearNewSourcesBadgeUseCase
import me.manga.kira.domain.usecase.sources.ObserveNewSourcesBadgeUseCase
import me.manga.kira.presentation.testing.FakeHomeFeedRepository
import me.manga.kira.presentation.testing.FakeLibraryRepository
import me.manga.kira.presentation.testing.sampleFeedItem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HomeCloudflareRecoveryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun homeFeed403EmitsSolveCloudflareChallengeAndRetriesOnReturn() =
        runTest {
            val homeRepo = FakeHomeFeedRepository()
            val tab =
                SourceTab(
                    api = "Azora",
                    language = "ar",
                    iconKey = null,
                    siteState = SiteState.WORKING,
                    baseUrl = "https://azoramoon.com",
                )
            homeRepo.sourceTabs.value = listOf(tab)
            homeRepo.homePages.addLast(AppResult.Failure(AppError.Network.Http(403)))
            homeRepo.homePages.addLast(AppResult.Success(listOf(sampleFeedItem(api = "Azora", title = "Recovered"))))

            val vm = createViewModel(homeRepo)
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(dispatcher) { vm.effects.collect { effects += it } }

            vm.submit(HomeIntent.OnEnter)

            val solve = assertIs<HomeEffect.SolveCloudflareChallenge>(effects.single())
            assertEquals("https://azoramoon.com", solve.url)
            assertEquals("Azora", solve.api)
            val requestId = assertNotNull(vm.cloudflareRecoveryRequestId(solve.url, solve.api))

            vm.submit(HomeIntent.OnCloudflareSolverReturned(requestId))

            assertEquals(
                listOf("Recovered"),
                vm.state.value.feed
                    .map { it.title },
            )
            assertTrue(effects.none { it is HomeEffect.ShowError })
            collector.cancel()
        }

    private fun createViewModel(homeRepo: FakeHomeFeedRepository): HomeViewModel {
        val libraryRepo = FakeLibraryRepository()
        val detailsRepo =
            object : MangaDetailsRepository {
                override suspend fun fetchDetails(manga: Manga): AppResult<MangaDetails> =
                    AppResult.Failure(
                        AppError.Unexpected("unused"),
                    )
            }
        val sourcesRepo =
            object : SourcesRepository {
                private val hasNew = MutableStateFlow(false)

                override fun observeSources(): Flow<List<Source>> = flowOf(emptyList())

                override suspend fun setSourceEnabled(
                    api: String,
                    enabled: Boolean,
                ) = Unit

                override suspend fun setLanguageEnabled(
                    language: String,
                    enabled: Boolean,
                ) = Unit

                override suspend fun setLanguageEnabledWithFallback(
                    primary: String,
                    fallback: String,
                    enabled: Boolean,
                ) = Unit

                override fun observeHasNewSources(): Flow<Boolean> = hasNew

                override suspend fun setHasNewSources(value: Boolean) {
                    hasNew.value = value
                }
            }
        return HomeViewModel(
            observeSourceTabs = ObserveSourceTabsUseCase(homeRepo),
            observeActiveTabIndex = ObserveActiveTabIndexUseCase(homeRepo),
            observeSiteState = ObserveSiteStateUseCase(homeRepo),
            selectSourceTab = SelectSourceTabUseCase(homeRepo),
            fetchHomeFeed = FetchHomeFeedUseCase(homeRepo),
            fetchMoreHomeFeed = FetchMoreHomeFeedUseCase(homeRepo),
            fetchFeatured = FetchFeaturedUseCase(homeRepo),
            observeLibrary = ObserveLibraryUseCase(libraryRepo),
            toggleInLibrary = ToggleInLibraryUseCase(libraryRepo),
            fetchDetails = FetchMangaDetailsUseCase(detailsRepo),
            observeNewSourcesBadge = ObserveNewSourcesBadgeUseCase(sourcesRepo),
            clearNewSourcesBadge = ClearNewSourcesBadgeUseCase(sourcesRepo),
        )
    }
}
