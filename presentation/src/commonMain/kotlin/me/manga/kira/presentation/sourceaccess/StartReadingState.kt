package me.manga.kira.presentation.sourceaccess

import me.manga.kira.core.error.AppError
import me.manga.kira.presentation.mvi.MviState

/** State for the redesigned minimal Start Reading / Source Setup onboarding surface. */
data class StartReadingState(
    val customRepoUrl: String = "",
    val isCustomRepoExpanded: Boolean = false,
    val keepDefaultCatalog: Boolean = true,
    val isSubmitting: Boolean = false,
    val urlValidationError: RepoUrlValidationError? = null,
    val submitError: AppError? = null,
    // Backward-compatible legacy activation fields.
    val activationLink: String = "",
    val isActivating: Boolean = false,
    val invalidLink: Boolean = false,
) : MviState
