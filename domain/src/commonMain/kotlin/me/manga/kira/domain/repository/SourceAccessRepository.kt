package me.manga.kira.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import me.manga.kira.domain.model.sources.SourceAccessState

/** Persists and observes the permanent source-management UI gate and default catalog access. */
interface SourceAccessRepository {
    val state: StateFlow<SourceAccessState>

    /**
     * Reactive toggle indicating whether the built-in Default Kira signed catalog is enabled.
     * Defaults to observing `state == ACTIVATED` so existing fakes continue to compile unchanged.
     */
    val defaultCatalogEnabled: Flow<Boolean>
        get() = state.map { it == SourceAccessState.ACTIVATED }

    /** Synchronous snapshot of whether the built-in Default Kira catalog is enabled. */
    fun isDefaultCatalogEnabled(): Boolean = state.value == SourceAccessState.ACTIVATED

    /**
     * Enables or disables the built-in Default Kira catalog independently of custom external repos.
     * Enabling also activates source access when locked.
     */
    suspend fun setDefaultCatalogEnabled(enabled: Boolean) {
        if (enabled) {
            activatePermanently()
        }
    }

    /** Returns true only for the first successful permanent activation write. */
    suspend fun activatePermanently(): Boolean
}
