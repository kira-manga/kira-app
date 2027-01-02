package me.manga.kira.domain.usecase.sources

import kotlinx.coroutines.flow.Flow
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Observes user-added external JSON source repositories and exposes a synchronous snapshot. */
class ObserveCustomReposUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    fun current(): List<CustomSourceRepo> = repository.currentRepos()

    operator fun invoke(): Flow<List<CustomSourceRepo>> = repository.observeRepos()
}
