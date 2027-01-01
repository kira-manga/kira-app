package me.manga.kira.presentation.details

import me.manga.kira.core.error.AppError

internal fun AppError.isUnownedHostPolicyRejection(): Boolean =
    this is AppError.Storage.Constraint &&
        (description == "UNDECLARED_PAGE_HOST" || description == "NON_ROOT_BASE_URL")

private fun AppError.isUnownedHost(): Boolean = isUnownedHostPolicyRejection()

internal fun DetailsState.blockingLibraryError(): AppError? = libraryError?.takeUnless(AppError::isUnownedHost)
