package me.manga.kira.presentation.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.usecase.home.LoadSearchFiltersUseCase
import me.manga.kira.domain.usecase.home.SearchAllReposUseCase
import me.manga.kira.domain.usecase.home.SearchSourceUseCase
import me.manga.kira.presentation.mvi.UiState
import me.manga.kira.presentation.testing.FakeHomeFeedRepository
import me.manga.kira.presentation.testing.FakeSearchRepository
import me.manga.kira.presentation.testing.sampleFeedItem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchCloudflareRecoveryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun singleSearch403EmitsSolveCloudflareChallengeAndRetriesQueryOnReturn() =
        runTest {
            val searchRepo = FakeSearchRepository()
            val homeRepo = FakeHomeFeedRepository()
            searchRepo.singleResult = AppResult.Failure(AppError.Network.Http(403))

            val vm =
                SearchViewModel(
                    searchSource = SearchSourceUseCase(searchRepo),
                    searchAllRepos = SearchAllReposUseCase(searchRepo),
                    loadFilters = LoadSearchFiltersUseCase(homeRepo),
                )
            val effects = mutableListOf<SearchEffect>()
            val collector = launch(dispatcher) { vm.effects.collect { effects += it } }

            vm.submit(SearchIntent.OnQueryChange("naruto"))
            vm.submit(SearchIntent.OnSubmit)

            assertIs<SearchEffect.SolveCloudflareChallenge>(effects.single())
            val requestId = assertNotNull(vm.cloudflareRecoveryRequestId("https://azoramoon.com", "Azora"))

            searchRepo.singleResult = AppResult.Success(listOf(sampleFeedItem(api = "Azora", title = "Naruto")))
            vm.submit(SearchIntent.OnCloudflareSolverReturned(requestId))

            val success = assertIs<UiState.Success<*>>(vm.state.value.single)
            assertEquals(1, (success.data as List<*>).size)
            assertTrue(effects.none { it is SearchEffect.ShowError })
            collector.cancel()
        }
}
