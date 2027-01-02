package me.manga.kira.domain.usecase.sources

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.repository.CustomSourceRepoRepository

/** Validates, fetches, and installs an external HTTPS `kira-source-engine` JSON repository. */
class AddCustomRepoUseCase(
    private val repository: CustomSourceRepoRepository,
) {
    suspend operator fun invoke(url: String): AppResult<CustomSourceRepo> = repository.addRepo(url)
}
