package me.manga.kira.domain.repository

import kotlinx.coroutines.flow.Flow
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.CustomSourceRepo

/** Manages user-added external `kira-source-engine` JSON source repositories. */
interface CustomSourceRepoRepository {
    fun observeRepos(): Flow<List<CustomSourceRepo>>

    fun currentRepos(): List<CustomSourceRepo> = emptyList()

    suspend fun addRepo(url: String): AppResult<CustomSourceRepo>

    suspend fun refreshRepo(repoId: String): AppResult<CustomSourceRepo>

    suspend fun refreshAllRepos(): AppResult<Unit>

    suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit>

    suspend fun removeRepo(repoId: String): AppResult<Unit>
}
