package me.manga.kira.presentation.sourceaccess

import me.manga.kira.presentation.mvi.MviIntent

/** User actions on the Start Reading / Source Setup screen. */
sealed interface StartReadingIntent : MviIntent {
    data object OnToggleCustomRepoExpanded : StartReadingIntent

    data class OnCustomRepoUrlChange(
        val value: String,
    ) : StartReadingIntent

    data class OnKeepDefaultCatalogChange(
        val enabled: Boolean,
    ) : StartReadingIntent

    data object OnContinueWithDefault : StartReadingIntent

    data object OnAddCustomRepoAndContinue : StartReadingIntent

    data object OnPrimaryAction : StartReadingIntent

    data object OnImport : StartReadingIntent

    data object OnContinueToLibrary : StartReadingIntent

    // Backward-compatible legacy activation intents.
    data class OnActivationLinkChanged(
        val value: String,
    ) : StartReadingIntent

    data object OnActivate : StartReadingIntent
}
