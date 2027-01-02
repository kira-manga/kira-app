package me.manga.kira.domain.model.sources

import me.manga.kira.core.error.AppError
import kotlin.time.Instant

/** User-installed external `kira-source-engine` JSON source repository. */
data class CustomSourceRepo(
    val repoId: String,
    val url: String,
    val name: String,
    val description: String? = null,
    val homepageUrl: String? = null,
    val authorName: String? = null,
    val sourceCount: Int = 0,
    val isEnabled: Boolean = true,
    val lastSyncedAt: Instant? = null,
    val lastError: AppError? = null,
    val addedAt: Instant? = null,
)
