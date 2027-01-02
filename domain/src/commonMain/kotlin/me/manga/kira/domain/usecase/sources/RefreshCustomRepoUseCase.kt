package me.manga.kira.domain.usecase.sources

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Refreshes a single installed external JSON repository, keeping its last good payload on error. */
class RefreshCustomRepoUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    suspend operator fun invoke(repoId: String): AppResult<CustomSourceRepo> = repository.refreshRepo(repoId)
}
