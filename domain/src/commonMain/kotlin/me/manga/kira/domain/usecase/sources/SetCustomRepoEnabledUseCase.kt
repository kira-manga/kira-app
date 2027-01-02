package me.manga.kira.domain.usecase.sources

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Enables or disables an installed external JSON source repository. */
class SetCustomRepoEnabledUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    suspend operator fun invoke(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit> = repository.setRepoEnabled(repoId, enabled)
}
