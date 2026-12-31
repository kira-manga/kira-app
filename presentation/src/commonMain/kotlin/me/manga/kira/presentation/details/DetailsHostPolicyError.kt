package me.manga.kira.presentation.details

import me.manga.kira.core.error.AppError

internal fun AppError.isUnownedHostPolicyRejection(): Boolean =
    this is AppError.Storage.Constraint &&
        (description == "UNDECLARED_PAGE_HOST" || description == "NON_ROOT_BASE_URL")

internal fun DetailsState.blockingLibraryError(): AppError? {
    return libraryError?.takeUnless(AppError::isUnownedHostPolicyRejection)
}
