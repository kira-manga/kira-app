package me.manga.kira.presentation.sourceaccess

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.domain.usecase.sourceaccess.ActivateSourceAccessUseCase
import me.manga.kira.domain.usecase.sources.AddCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.SetDefaultCatalogEnabledUseCase
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StartReadingViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class FakeSourceAccessRepository : SourceAccessRepository {
        override val state = MutableStateFlow(SourceAccessState.LOCKED)
        val defaultEnabledFlow = MutableStateFlow(true)
        var writes = 0
        var lastDefaultEnabled: Boolean? = null

        override val defaultCatalogEnabled: Flow<Boolean> get() = defaultEnabledFlow

        override fun isDefaultCatalogEnabled(): Boolean = defaultEnabledFlow.value

        override suspend fun setDefaultCatalogEnabled(enabled: Boolean) {
            lastDefaultEnabled = enabled
            defaultEnabledFlow.value = enabled
        }

        override suspend fun activatePermanently(): Boolean {
            if (state.value == SourceAccessState.ACTIVATED) return false
            writes++
            state.value = SourceAccessState.ACTIVATED
            return true
        }
    }

    private class FakeCustomSourceRepoRepository(
        var addResult: AppResult<CustomSourceRepo> =
            AppResult.Success(
                CustomSourceRepo(
                    repoId = "0123456789abcdef",
                    url = "https://example.org/sources.json",
                    name = "Community",
                    sourceCount = 3,
                ),
            ),
    ) : CustomSourceRepoRepository {
        val addedUrls = mutableListOf<String>()
        var gate: CompletableDeferred<Unit>? = null

        override fun observeRepos(): Flow<List<CustomSourceRepo>> = MutableStateFlow(emptyList())

        override suspend fun addRepo(url: String): AppResult<CustomSourceRepo> {
            addedUrls += url
            gate?.await()
            return addResult
        }

        override suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo> = addResult

        override suspend fun refreshAllRepos(): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun setRepoEnabled(
            repoId: String,
            enabled: Boolean,
        ): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun removeRepo(repoId: String): AppResult<Unit> = AppResult.Success(Unit)
    }

    @Test
    fun primaryAction_withBlankUrl_activatesDefaultCatalogAndEmitsSuccess() =
        runTest {
            val access = FakeSourceAccessRepository()
            val repos = FakeCustomSourceRepoRepository()
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )
            val effects = mutableListOf<StartReadingEffect>()
            val collector = launch(dispatcher) { vm.effects.collect { effects += it } }

            vm.submit(StartReadingIntent.OnPrimaryAction)

            assertEquals(listOf<StartReadingEffect>(StartReadingEffect.ActivationSucceeded), effects)
            assertEquals(true, access.lastDefaultEnabled)
            assertEquals(1, access.writes)
            assertTrue(repos.addedUrls.isEmpty())
            assertFalse(vm.state.value.isSubmitting)
            collector.cancel()
        }

    @Test
    fun customRepoUrl_rejectsHttpAndInvalidUrlsBeforeNetwork() =
        runTest {
            val access = FakeSourceAccessRepository()
            val repos = FakeCustomSourceRepoRepository()
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )

            vm.submit(StartReadingIntent.OnCustomRepoUrlChange("http://example.org/sources.json"))
            vm.submit(StartReadingIntent.OnPrimaryAction)
            assertEquals(RepoUrlValidationError.HTTPS_REQUIRED, vm.state.value.urlValidationError)
            assertTrue(repos.addedUrls.isEmpty())

            vm.submit(StartReadingIntent.OnCustomRepoUrlChange("https://localhost/sources.json"))
            assertNull(vm.state.value.urlValidationError, "editing clears prior validation error")
            vm.submit(StartReadingIntent.OnPrimaryAction)
            assertEquals(RepoUrlValidationError.INVALID_URL, vm.state.value.urlValidationError)
            assertTrue(repos.addedUrls.isEmpty())
        }

    @Test
    fun customRepoUrl_validHttps_addsRepoAppliesDefaultToggleAndActivates() =
        runTest {
            val access = FakeSourceAccessRepository()
            val repos = FakeCustomSourceRepoRepository()
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )
            val effects = mutableListOf<StartReadingEffect>()
            val collector = launch(dispatcher) { vm.effects.collect { effects += it } }

            vm.submit(StartReadingIntent.OnToggleCustomRepoExpanded)
            assertTrue(vm.state.value.isCustomRepoExpanded)
            vm.submit(StartReadingIntent.OnCustomRepoUrlChange("https://example.org/sources.json"))
            vm.submit(StartReadingIntent.OnKeepDefaultCatalogChange(false))
            vm.submit(StartReadingIntent.OnPrimaryAction)

            assertEquals(listOf("https://example.org/sources.json"), repos.addedUrls)
            assertEquals(false, access.lastDefaultEnabled)
            assertEquals(1, access.writes)
            assertEquals("", vm.state.value.customRepoUrl)
            assertNull(vm.state.value.submitError)
            assertEquals(listOf<StartReadingEffect>(StartReadingEffect.ActivationSucceeded), effects)
            collector.cancel()
        }

    @Test
    fun customRepoUrl_containingKiramanga_isAddedAsCustomRepoNotHijackedToDefault() =
        runTest {
            val access = FakeSourceAccessRepository()
            val repos = FakeCustomSourceRepoRepository()
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )
            val customUrl = "https://raw.githubusercontent.com/user/kiramanga-sources/main/repo.json"
            vm.submit(StartReadingIntent.OnCustomRepoUrlChange(customUrl))
            vm.submit(StartReadingIntent.OnKeepDefaultCatalogChange(false))
            vm.submit(StartReadingIntent.OnPrimaryAction)

            assertEquals(listOf(customUrl), repos.addedUrls)
            assertEquals(false, access.lastDefaultEnabled)
        }

    @Test
    fun customRepoUrl_failure_surfacesTypedSubmitErrorWithoutActivating() =
        runTest {
            val access = FakeSourceAccessRepository()
            val repos =
                FakeCustomSourceRepoRepository(
                    addResult = AppResult.Failure(AppError.SourcePolicy.UnsupportedSchema("bad manifest")),
                )
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )

            vm.submit(StartReadingIntent.OnCustomRepoUrlChange("https://example.org/sources.json"))
            vm.submit(StartReadingIntent.OnAddCustomRepoAndContinue)

            assertIs<AppError.SourcePolicy.UnsupportedSchema>(vm.state.value.submitError)
            assertFalse(vm.state.value.isSubmitting)
            assertEquals(0, access.writes)
        }

    @Test
    fun continueToLibrary_cancelsInFlightSubmitAndNavigates() =
        runTest {
            val access = FakeSourceAccessRepository()
            val gate = CompletableDeferred<Unit>()
            val repos = FakeCustomSourceRepoRepository().apply { this.gate = gate }
            val vm =
                StartReadingViewModel(
                    activateSourceAccess = ActivateSourceAccessUseCase(access),
                    addCustomRepo = AddCustomRepoUseCase(repos),
                    setDefaultCatalogEnabled = SetDefaultCatalogEnabledUseCase(access),
                )
            val effects = mutableListOf<StartReadingEffect>()
            val collector = launch(dispatcher) { vm.effects.collect { effects += it } }

            vm.submit(StartReadingIntent.OnCustomRepoUrlChange("https://example.org/sources.json"))
            vm.submit(StartReadingIntent.OnAddCustomRepoAndContinue)
            assertTrue(vm.state.value.isSubmitting)

            vm.submit(StartReadingIntent.OnContinueToLibrary)
            assertFalse(vm.state.value.isSubmitting)
            assertEquals(listOf<StartReadingEffect>(StartReadingEffect.ContinueToLibrary), effects)
            assertEquals(0, access.writes)
            gate.complete(Unit)
            collector.cancel()
        }

    @Test
    fun legacyActivationLink_invalidStaysOnScreen_validEmitsSuccess() =
        runTest {
            val repository = FakeSourceAccessRepository()
            val viewModel = StartReadingViewModel(ActivateSourceAccessUseCase(repository))
            val effects = mutableListOf<StartReadingEffect>()
            val collector = launch(dispatcher) { viewModel.effects.collect { effects += it } }

            viewModel.submit(StartReadingIntent.OnActivationLinkChanged("https://example.com"))
            viewModel.submit(StartReadingIntent.OnActivate)
            assertTrue(viewModel.state.value.invalidLink)
            assertEquals(0, repository.writes)

            viewModel.submit(StartReadingIntent.OnActivationLinkChanged("  HTTPS://KIRAMANGA.ME/activate  "))
            viewModel.submit(StartReadingIntent.OnActivate)
            assertEquals(listOf<StartReadingEffect>(StartReadingEffect.ActivationSucceeded), effects)
            assertEquals("", viewModel.state.value.activationLink)
            assertFalse(viewModel.state.value.invalidLink)
            assertEquals(1, repository.writes)
            collector.cancel()
        }

    @Test
    fun continue_and_import_are_navigation_only_and_do_not_activate() =
        runTest {
            val repository = FakeSourceAccessRepository()
            val viewModel = StartReadingViewModel(ActivateSourceAccessUseCase(repository))
            val effects = mutableListOf<StartReadingEffect>()
            val collector = launch(dispatcher) { viewModel.effects.collect { effects += it } }

            viewModel.submit(StartReadingIntent.OnContinueToLibrary)
            viewModel.submit(StartReadingIntent.OnImport)

            assertEquals(
                listOf<StartReadingEffect>(
                    StartReadingEffect.ContinueToLibrary,
                    StartReadingEffect.OpenImport,
                ),
                effects,
            )
            assertEquals(SourceAccessState.LOCKED, repository.state.value)
            assertEquals(0, repository.writes)
            collector.cancel()
        }
}
