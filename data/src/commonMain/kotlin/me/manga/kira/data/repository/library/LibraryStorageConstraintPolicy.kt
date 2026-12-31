package me.manga.kira.data.repository.library

import me.manga.kira.data.identity.WorkAliasRejection
import me.manga.kira.data.identity.WorkOwnerConflict

internal fun LibraryWriteException.storageConstraintDescription(): String {
    val rejected = conflict?.reason as? WorkOwnerConflict.RejectedRequest
    return if (
        rejection == LibraryWriteRejection.OWNER_CONFLICT &&
        conflict?.owners.isNullOrEmpty() &&
        rejected != null
    ) {
        when (rejected.rejection) {
            WorkAliasRejection.UndeclaredPageHost -> "UNDECLARED_PAGE_HOST"
            WorkAliasRejection.NonRootBaseUrl -> "NON_ROOT_BASE_URL"
            else -> rejection.name
        }
    } else {
        rejection.name
    }
}
