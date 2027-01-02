package me.manga.kira.domain.usecase.sources

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Removes an installed external JSON source repository while keeping saved library items intact. */
class RemoveCustomRepoUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    suspend operator fun invoke(repoId: String): AppResult<Unit> = repository.removeRepo(repoId)
}
