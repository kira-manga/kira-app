package me.manga.kira.domain.usecase.sources

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Refreshes all enabled external JSON source repositories independently. */
class RefreshAllCustomReposUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    suspend operator fun invoke(): AppResult<Unit> = repository.refreshAllRepos()
}
