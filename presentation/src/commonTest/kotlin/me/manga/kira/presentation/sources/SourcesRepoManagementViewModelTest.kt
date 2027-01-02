package me.manga.kira.presentation.sources

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
import me.manga.kira.domain.model.complaint.ComplaintType
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.Source
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.FeedbackRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.domain.repository.SourcesRepository
import me.manga.kira.domain.usecase.feedback.SubmitFeedbackUseCase
import me.manga.kira.domain.usecase.sources.AddCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.EnableDefaultLanguageSourcesUseCase
import me.manga.kira.domain.usecase.sources.ObserveCustomReposUseCase
import me.manga.kira.domain.usecase.sources.ObserveDefaultCatalogEnabledUseCase
import me.manga.kira.domain.usecase.sources.ObserveSourcesUseCase
import me.manga.kira.domain.usecase.sources.RefreshAllCustomReposUseCase
import me.manga.kira.domain.usecase.sources.RefreshCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.RemoveCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.SetCustomRepoEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetDefaultCatalogEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetLanguageEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetSourceEnabledUseCase
import me.manga.kira.presentation.sourceaccess.RepoUrlValidationError
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SourcesRepoManagementViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val models = mutableListOf<SourcesViewModel>()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private class NoopSourcesRepository : SourcesRepository {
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

        override fun observeHasNewSources(): Flow<Boolean> = flowOf(false)

        override suspend fun setHasNewSources(value: Boolean) = Unit
    }

    private class FakeAccessRepo(
        initialDefaultEnabled: Boolean = true,
    ) : SourceAccessRepository {
        override val state = MutableStateFlow(SourceAccessState.ACTIVATED)
        val defaultFlow = MutableStateFlow(initialDefaultEnabled)

        override val defaultCatalogEnabled: Flow<Boolean> get() = defaultFlow

        override fun isDefaultCatalogEnabled(): Boolean = defaultFlow.value

        override suspend fun setDefaultCatalogEnabled(enabled: Boolean) {
            defaultFlow.value = enabled
        }

        override suspend fun activatePermanently(): Boolean = false
    }

    private class FakeCustomRepoRepository(
        initialRepos: List<CustomSourceRepo> = emptyList(),
    ) : CustomSourceRepoRepository {
        val reposFlow = MutableStateFlow(initialRepos)
        var addResult: AppResult<CustomSourceRepo>? = null
        var refreshResult: AppResult<CustomSourceRepo>? = null
        var refreshAllResult: AppResult<Unit> = AppResult.Success(Unit)
        val calls = mutableListOf<String>()

        override fun observeRepos(): Flow<List<CustomSourceRepo>> = reposFlow

        override fun currentRepos(): List<CustomSourceRepo> = reposFlow.value

        override suspend fun addRepo(url: String): AppResult<CustomSourceRepo> {
            calls += "add:$url"
            val result =
                addResult ?: AppResult.Success(
                    CustomSourceRepo(
                        repoId = "0123456789abcdef",
                        url = url,
                        name = "Community Repo",
                        sourceCount = 2,
                    ),
                )
            if (result is AppResult.Success) {
                reposFlow.value = reposFlow.value + result.value
            }
            return result
        }

        override suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo> {
            calls += "refresh:$repoId"
            return refreshResult ?: AppResult.Success(
                reposFlow.value.first { it.repoId == repoId },
            )
        }

        override suspend fun refreshAllRepos(): AppResult<Unit> {
            calls += "refreshAll"
            return refreshAllResult
        }

        override suspend fun setRepoEnabled(
            repoId: String,
            enabled: Boolean,
        ): AppResult<Unit> {
            calls += "toggle:$repoId:$enabled"
            reposFlow.value = reposFlow.value.map { if (it.repoId == repoId) it.copy(isEnabled = enabled) else it }
            return AppResult.Success(Unit)
        }

        override suspend fun removeRepo(repoId: String): AppResult<Unit> {
            calls += "remove:$repoId"
            reposFlow.value = reposFlow.value.filterNot { it.repoId == repoId }
            return AppResult.Success(Unit)
        }
    }

    private object NoopFeedbackRepository : FeedbackRepository {
        override suspend fun submit(
            type: ComplaintType,
            subject: String,
            body: String,
        ): Result<Unit> = Result.success(Unit)
    }

    private fun buildVm(
        access: FakeAccessRepo = FakeAccessRepo(),
        customRepos: FakeCustomRepoRepository = FakeCustomRepoRepository(),
    ): SourcesViewModel {
        val sources = NoopSourcesRepository()
        return SourcesViewModel(
            observeSources = ObserveSourcesUseCase(sources),
            setSourceEnabled = SetSourceEnabledUseCase(sources, access),
            setLanguageEnabled = SetLanguageEnabledUseCase(sources, access),
            submitFeedback = SubmitFeedbackUseCase(NoopFeedbackRepository),
            enableDefaultLanguageSources = EnableDefaultLanguageSourcesUseCase(sources, access),
            observeCustomRepos = ObserveCustomReposUseCase(customRepos),
            observeDefaultCatalogEnabled = ObserveDefaultCatalogEnabledUseCase(access),
            setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
            addCustomRepo = AddCustomRepoUseCase(customRepos),
            refreshCustomRepo = RefreshCustomRepoUseCase(customRepos),
            refreshAllCustomRepos = RefreshAllCustomReposUseCase(customRepos),
            setCustomRepoEnabled = SetCustomRepoEnabledUseCase(customRepos),
            removeCustomRepo = RemoveCustomRepoUseCase(customRepos),
        ).also { models += it }
    }

    @Test
    fun initialState_seedsDefaultCatalogAndCustomReposSynchronously() =
        runTest {
            val repo = CustomSourceRepo("0123456789abcdef", "https://example.org/r.json", "Demo", sourceCount = 1)
            val vm =
                buildVm(
                    access = FakeAccessRepo(initialDefaultEnabled = false),
                    customRepos = FakeCustomRepoRepository(listOf(repo)),
                )

            assertFalse(vm.state.value.defaultCatalogEnabled)
            assertEquals(listOf(repo), vm.state.value.customRepos)
        }

    @Test
    fun addRepoDialog_validatesUrl_addsRepo_andEmitsRepoAddedEvenAfterLegacyRetirement() =
        runTest {
            val customRepos = FakeCustomRepoRepository()
            val vm = buildVm(customRepos = customRepos)
            vm.retireLegacyRequest()
            val effects = mutableListOf<SourcesEffect>()
            val collector = launch(dispatcher) { vm.screenEffects.collect { effects += it } }

            vm.submit(SourcesIntent.OnOpenAddRepoDialog())
            vm.submit(SourcesIntent.OnAddRepoUrlChange("http://insecure.org/sources.json"))
            vm.submit(SourcesIntent.OnSubmitAddRepo)
            assertEquals(RepoUrlValidationError.HTTPS_REQUIRED, vm.state.value.addRepoValidationError)
            assertTrue(vm.state.value.addRepoDialogOpen)

            vm.submit(SourcesIntent.OnAddRepoUrlChange("https://community.org/sources.json"))
            vm.submit(SourcesIntent.OnSubmitAddRepo)

            assertFalse(vm.state.value.addRepoDialogOpen)
            assertEquals("", vm.state.value.addRepoUrlInput)
            assertEquals(listOf<SourcesEffect>(SourcesEffect.RepoAdded("Community Repo")), effects)
            assertEquals(1, vm.state.value.customRepos.size)
            collector.cancel()
        }

    @Test
    fun refresh_toggle_andTwoStepRemove_workEndToEnd() =
        runTest {
            val repo = CustomSourceRepo("0123456789abcdef", "https://example.org/r.json", "Demo", sourceCount = 4)
            val access = FakeAccessRepo()
            val customRepos = FakeCustomRepoRepository(listOf(repo))
            val vm = buildVm(access = access, customRepos = customRepos)
            val effects = mutableListOf<SourcesEffect>()
            val collector = launch(dispatcher) { vm.screenEffects.collect { effects += it } }

            vm.submit(SourcesIntent.OnToggleDefaultCatalog(false))
            assertFalse(vm.state.value.defaultCatalogEnabled)

            vm.submit(SourcesIntent.OnRefreshRepo(repo.repoId))
            vm.submit(SourcesIntent.OnToggleCustomRepo(repo.repoId, false))
            vm.submit(SourcesIntent.OnRequestRemoveRepo(repo))
            assertEquals(repo, vm.state.value.pendingRemoveRepo)

            vm.submit(SourcesIntent.OnConfirmRemoveRepo)
            assertNull(vm.state.value.pendingRemoveRepo)
            assertTrue(
                vm.state.value.customRepos
                    .isEmpty(),
            )
            assertEquals(
                listOf<SourcesEffect>(
                    SourcesEffect.RepoRefreshed("Demo"),
                    SourcesEffect.RepoRemoved("Demo"),
                ),
                effects,
            )
            collector.cancel()
        }

    @Test
    fun deepLinkRepo_requiresExplicitConfirmationBeforeAdding() =
        runTest {
            val customRepos = FakeCustomRepoRepository()
            val vm = buildVm(customRepos = customRepos)
            val effects = mutableListOf<SourcesEffect>()
            val collector = launch(dispatcher) { vm.screenEffects.collect { effects += it } }

            vm.submit(SourcesIntent.OnReceiveDeepLinkRepo("https://community.org/sources.json"))
            assertEquals("https://community.org/sources.json", vm.state.value.pendingDeepLinkRepoUrl)
            assertTrue(customRepos.calls.isEmpty(), "deep link must not auto-install without user confirmation")

            vm.submit(SourcesIntent.OnConfirmDeepLinkRepo)
            assertNull(vm.state.value.pendingDeepLinkRepoUrl)
            assertEquals(listOf("add:https://community.org/sources.json"), customRepos.calls)
            assertEquals(listOf<SourcesEffect>(SourcesEffect.RepoAdded("Community Repo")), effects)

            customRepos.addResult = AppResult.Failure(AppError.SourcePolicy.EmptyRepository("https://empty.org/s.json"))
            vm.submit(SourcesIntent.OnReceiveDeepLinkRepo("https://empty.org/s.json"))
            vm.submit(SourcesIntent.OnConfirmDeepLinkRepo)
            assertIs<SourcesEffect.ShowRepoError>(effects.last())
            collector.cancel()
        }
}
