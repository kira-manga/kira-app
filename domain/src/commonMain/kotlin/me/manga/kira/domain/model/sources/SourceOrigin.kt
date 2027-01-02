package me.manga.kira.domain.model.sources

/** Origin of a content source, isolating built-in Kira sources from user-added custom repos. */
sealed interface SourceOrigin {
    data object BuiltInKira : SourceOrigin

    data class CustomRepo(
        val repoId: String,
    ) : SourceOrigin
}
