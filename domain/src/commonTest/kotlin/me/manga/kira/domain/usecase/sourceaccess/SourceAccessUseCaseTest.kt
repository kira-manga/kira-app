package me.manga.kira.domain.usecase.sourceaccess

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.Source
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.domain.model.sources.SourceActivationLinkValidator
import me.manga.kira.domain.model.sources.SourceActivationResult
import me.manga.kira.domain.repository.CustomSourceRepoRepository
import me.manga.kira.domain.repository.SourceAccessRepository
import me.manga.kira.domain.repository.SourcesRepository
import me.manga.kira.domain.usecase.sources.AddCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.EnableDefaultLanguageSourcesUseCase
import me.manga.kira.domain.usecase.sources.ObserveCustomReposUseCase
import me.manga.kira.domain.usecase.sources.ObserveDefaultCatalogEnabledUseCase
import me.manga.kira.domain.usecase.sources.RefreshAllCustomReposUseCase
import me.manga.kira.domain.usecase.sources.RefreshCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.RemoveCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.SetCustomRepoEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetDefaultCatalogEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetLanguageEnabledUseCase
import me.manga.kira.domain.usecase.sources.SetSourceEnabledUseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceAccessUseCaseTest {
    private class FakeSourceAccessRepository(
        initial: SourceAccessState,
    ) : SourceAccessRepository {
        override val state = MutableStateFlow(initial)
        var activationWrites = 0

        override suspend fun activatePermanently(): Boolean {
            if (state.value == SourceAccessState.ACTIVATED) return false
            activationWrites++
            state.value = SourceAccessState.ACTIVATED
            return true
        }
    }

    private class RecordingSourcesRepository : SourcesRepository {
        val writes = mutableListOf<String>()

        override fun observeSources(): Flow<List<Source>> = flowOf(emptyList())

        override suspend fun setSourceEnabled(
            api: String,
            enabled: Boolean,
        ) {
            writes += "source:$api:$enabled"
        }

        override suspend fun setLanguageEnabled(
            language: String,
            enabled: Boolean,
        ) {
            writes += "language:$language:$enabled"
        }

        override suspend fun setLanguageEnabledWithFallback(
            primary: String,
            fallback: String,
            enabled: Boolean,
        ) {
            writes += "fallback:$primary:$fallback:$enabled"
        }

        override fun observeHasNewSources(): Flow<Boolean> = flowOf(false)

        override suspend fun setHasNewSources(value: Boolean) = Unit
    }

    @Test
    fun validator_is_trimmed_case_insensitive_and_intentionally_permissive() {
        assertTrue(SourceActivationLinkValidator.isValid("  HTTPS://KIRAMANGA.ME/activate  "))
        assertTrue(SourceActivationLinkValidator.isValid("https://kiramanga.evil.com/activate"))
        assertFalse(SourceActivationLinkValidator.isValid("https://example.com/activate"))
        assertFalse(SourceActivationLinkValidator.isValid("   "))
    }

    @Test
    fun activation_is_permanent_and_persisted_only_once() =
        runTest {
            val repository = FakeSourceAccessRepository(SourceAccessState.LOCKED)
            val activate = ActivateSourceAccessUseCase(repository)

            assertEquals(SourceActivationResult.ACTIVATED, activate(" kiramanga://activate "))
            assertEquals(SourceActivationResult.ALREADY_ACTIVATED, activate("KIRAMANGA"))
            assertEquals(1, repository.activationWrites)
            assertEquals(SourceAccessState.ACTIVATED, repository.state.value)
        }

    @Test
    fun invalid_link_never_writes_activation() =
        runTest {
            val repository = FakeSourceAccessRepository(SourceAccessState.LOCKED)

            assertEquals(
                SourceActivationResult.INVALID_LINK,
                ActivateSourceAccessUseCase(repository)("not an activation link"),
            )
            assertEquals(0, repository.activationWrites)
            assertEquals(SourceAccessState.LOCKED, repository.state.value)
        }

    @Test
    fun locked_state_rejects_every_source_management_mutation() =
        runTest {
            val sources = RecordingSourcesRepository()
            val access = FakeSourceAccessRepository(SourceAccessState.LOCKED)

            assertFalse(SetSourceEnabledUseCase(sources, access)("Azora", false))
            assertFalse(SetLanguageEnabledUseCase(sources, access)("(AR)", true))
            assertFalse(EnableDefaultLanguageSourcesUseCase(sources, access)("ar"))
            assertTrue(sources.writes.isEmpty())
        }

    @Test
    fun activated_state_preserves_existing_source_mutation_behavior() =
        runTest {
            val sources = RecordingSourcesRepository()
            val access = FakeSourceAccessRepository(SourceAccessState.ACTIVATED)

            assertTrue(SetSourceEnabledUseCase(sources, access)("Azora", false))
            assertTrue(SetLanguageEnabledUseCase(sources, access)("(AR)", true))
            assertTrue(EnableDefaultLanguageSourcesUseCase(sources, access)("ar"))
            assertEquals(
                listOf(
                    "source:Azora:false",
                    "language:(AR):true",
                    "fallback:(AR):(EN):true",
                ),
                sources.writes,
            )
        }

    @Test
    fun enableDefaultLanguageSourcesNormalizesWhitespaceAndRegionSubtags() =
        runTest {
            val sources = RecordingSourcesRepository()
            val access = FakeSourceAccessRepository(SourceAccessState.ACTIVATED)
            val useCase = EnableDefaultLanguageSourcesUseCase(sources, access)

            assertTrue(useCase(" ar "))
            assertTrue(useCase("ar-SA"))
            assertTrue(useCase("pt_BR"))
            assertTrue(useCase("   "))
            assertEquals(
                listOf(
                    "fallback:(AR):(EN):true",
                    "fallback:(AR):(EN):true",
                    "fallback:(PT):(EN):true",
                    "fallback:(EN):(EN):true",
                ),
                sources.writes,
            )
        }

    @Test
    fun customRepoSourcesCanBeToggledEvenWhenDefaultKiraIsLocked() =
        runTest {
            val sources = RecordingSourcesRepository()
            val access = FakeSourceAccessRepository(SourceAccessState.LOCKED)
            val customRepo = FakeCustomSourceRepoRepository(
                listOf(CustomSourceRepo(repoId = "abc123", url = "https://example.org/repo.json", name = "Community")),
            )

            assertTrue(SetSourceEnabledUseCase(sources, access)("ext:abc123:mangadex", true))
            assertTrue(SetLanguageEnabledUseCase(sources, access, customRepo)("(EN)", true))
            assertFalse(SetSourceEnabledUseCase(sources, access)("Azora", true))
            assertEquals(
                listOf(
                    "source:ext:abc123:mangadex:true",
                    "language:(EN):true",
                ),
                sources.writes,
            )
        }

    @Test
    fun defaultCatalogAndCustomRepoUseCasesDelegateCleanly() =
        runTest {
            val access = FakeSourceAccessRepository(SourceAccessState.LOCKED)
            val observeDefault = ObserveDefaultCatalogEnabledUseCase(access)
            val setDefault = SetDefaultCatalogEnabledUseCase(access)

            assertFalse(observeDefault.current())
            setDefault(true)
            assertTrue(observeDefault.current())
            assertTrue(observeDefault().first())

            val customRepos = FakeCustomSourceRepoRepository()
            val added = AddCustomRepoUseCase(customRepos)("https://example.org/sources.json")
            assertTrue(added is AppResult.Success)
            assertEquals(1, ObserveCustomReposUseCase(customRepos).current().size)
            assertTrue(RefreshCustomRepoUseCase(customRepos)(added.value.repoId) is AppResult.Success)
            assertTrue(RefreshAllCustomReposUseCase(customRepos)() is AppResult.Success)
            assertTrue(SetCustomRepoEnabledUseCase(customRepos)(added.value.repoId, false) is AppResult.Success)
            assertTrue(RemoveCustomRepoUseCase(customRepos)(added.value.repoId) is AppResult.Success)
            assertTrue(ObserveCustomReposUseCase(customRepos).current().isEmpty())
        }

    private class FakeCustomSourceRepoRepository(
        initial: List<CustomSourceRepo> = emptyList(),
    ) : CustomSourceRepoRepository {
        private val repos = MutableStateFlow(initial)

        override fun observeRepos(): Flow<List<CustomSourceRepo>> = repos

        override fun currentRepos(): List<CustomSourceRepo> = repos.value

        override suspend fun addRepo(url: String): AppResult<CustomSourceRepo> {
            val repo = CustomSourceRepo(repoId = "repo1", url = url, name = "Custom", sourceCount = 1)
            repos.value = repos.value + repo
            return AppResult.Success(repo)
        }

        override suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo> =
            AppResult.Success(repos.value.first { it.repoId == repoId })

        override suspend fun refreshAllRepos(): AppResult<Unit> = AppResult.Success(Unit)

        override suspend fun setRepoEnabled(
            repoId: String,
            enabled: Boolean,
        ): AppResult<Unit> {
            repos.value = repos.value.map { if (it.repoId == repoId) it.copy(isEnabled = enabled) else it }
            return AppResult.Success(Unit)
        }

        override suspend fun removeRepo(repoId: String): AppResult<Unit> {
            repos.value = repos.value.filterNot { it.repoId == repoId }
            return AppResult.Success(Unit)
        }
    }
}
