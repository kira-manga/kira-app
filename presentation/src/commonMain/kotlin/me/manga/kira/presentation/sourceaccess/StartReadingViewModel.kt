package me.manga.kira.presentation.sourceaccess

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.sources.SourceActivationResult
import me.manga.kira.domain.usecase.sourceaccess.ActivateSourceAccessUseCase
import me.manga.kira.domain.usecase.sources.AddCustomRepoUseCase
import me.manga.kira.domain.usecase.sources.SetDefaultCatalogEnabledUseCase
import me.manga.kira.presentation.mvi.MviViewModel

/**
 * Coordinates source setup (Default Kira catalog + optional custom JSON repository URL)
 * and navigation from the Start Reading screen.
 */
class StartReadingViewModel(
    private val activateSourceAccess: ActivateSourceAccessUseCase,
    private val addCustomRepo: AddCustomRepoUseCase? = null,
    private val setDefaultCatalogEnabled: SetDefaultCatalogEnabledUseCase? = null,
) : MviViewModel<StartReadingState, StartReadingIntent, StartReadingEffect>(StartReadingState()) {
    private var submitJob: Job? = null

    override suspend fun handle(intent: StartReadingIntent) {
        when (intent) {
            StartReadingIntent.OnToggleCustomRepoExpanded ->
                updateState {
                    it.copy(
                        isCustomRepoExpanded = !it.isCustomRepoExpanded,
                        urlValidationError = null,
                        submitError = null,
                    )
                }
            is StartReadingIntent.OnCustomRepoUrlChange ->
                updateState {
                    it.copy(
                        customRepoUrl = intent.value,
                        urlValidationError = null,
                        submitError = null,
                    )
                }
            is StartReadingIntent.OnKeepDefaultCatalogChange ->
                updateState { it.copy(keepDefaultCatalog = intent.enabled) }
            StartReadingIntent.OnContinueWithDefault -> continueWithDefault()
            StartReadingIntent.OnAddCustomRepoAndContinue -> addCustomRepoAndContinue()
            StartReadingIntent.OnPrimaryAction -> {
                if (state.value.customRepoUrl.isBlank()) {
                    continueWithDefault()
                } else {
                    addCustomRepoAndContinue()
                }
            }
            StartReadingIntent.OnImport -> {
                cancelInFlightSubmit()
                emit(StartReadingEffect.OpenImport)
            }
            StartReadingIntent.OnContinueToLibrary -> {
                cancelInFlightSubmit()
                emit(StartReadingEffect.ContinueToLibrary)
            }
            is StartReadingIntent.OnActivationLinkChanged ->
                updateState {
                    it.copy(
                        activationLink = intent.value,
                        invalidLink = false,
                        submitError = null,
                    )
                }
            StartReadingIntent.OnActivate -> activateLegacyLink()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun continueWithDefault() {
        if (state.value.isSubmitting || submitJob?.isActive == true) return
        updateState {
            it.copy(
                isSubmitting = true,
                isActivating = true,
                urlValidationError = null,
                submitError = null,
            )
        }
        submitJob =
            launchSafely {
                try {
                    setDefaultCatalogEnabled?.invoke(true)
                    activateSourceAccess(DEFAULT_ACTIVATION_LINK)
                    emit(StartReadingEffect.ActivationSucceeded)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    updateState {
                        it.copy(
                            submitError =
                                AppError.Unexpected(
                                    message = t.message ?: "activation failed",
                                    cause = t,
                                ),
                        )
                    }
                } finally {
                    updateState { it.copy(isSubmitting = false, isActivating = false) }
                }
            }
    }

    @Suppress("ReturnCount")
    private fun addCustomRepoAndContinue() {
        if (state.value.isSubmitting || submitJob?.isActive == true) return
        val rawUrl = state.value.customRepoUrl.trim()

        // Gracefully handle explicit legacy activation links pasted into the URL field
        // without hijacking arbitrary custom repo URLs that happen to contain "kiramanga".
        if (isExplicitActivationLink(rawUrl)) {
            continueWithDefault()
            return
        }

        val validationError = RepoUrlValidator.validate(rawUrl)
        if (validationError != null) {
            updateState { it.copy(urlValidationError = validationError, submitError = null) }
            return
        }

        val addRepo = addCustomRepo
        if (addRepo == null) {
            updateState {
                it.copy(
                    submitError = AppError.Platform.FeatureUnavailable(feature = "custom_repositories"),
                )
            }
            return
        }

        launchAddCustomRepo(
            addRepo = addRepo,
            rawUrl = rawUrl,
            keepDefault = state.value.keepDefaultCatalog,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchAddCustomRepo(
        addRepo: AddCustomRepoUseCase,
        rawUrl: String,
        keepDefault: Boolean,
    ) {
        updateState {
            it.copy(
                isSubmitting = true,
                isActivating = true,
                urlValidationError = null,
                submitError = null,
            )
        }
        submitJob =
            launchSafely {
                try {
                    when (val result = addRepo(rawUrl)) {
                        is AppResult.Success -> {
                            setDefaultCatalogEnabled?.invoke(keepDefault)
                            activateSourceAccess(DEFAULT_ACTIVATION_LINK)
                            updateState {
                                it.copy(
                                    customRepoUrl = "",
                                    urlValidationError = null,
                                    submitError = null,
                                )
                            }
                            emit(StartReadingEffect.ActivationSucceeded)
                        }
                        is AppResult.Failure -> {
                            updateState { it.copy(submitError = result.error) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    updateState {
                        it.copy(
                            submitError =
                                AppError.Unexpected(
                                    message = t.message ?: "repository setup failed",
                                    cause = t,
                                ),
                        )
                    }
                } finally {
                    updateState { it.copy(isSubmitting = false, isActivating = false) }
                }
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun activateLegacyLink() {
        if (state.value.isActivating || state.value.isSubmitting) return
        updateState { it.copy(isActivating = true, isSubmitting = true, invalidLink = false, submitError = null) }
        try {
            when (activateSourceAccess(state.value.activationLink)) {
                SourceActivationResult.INVALID_LINK -> updateState { it.copy(invalidLink = true) }
                SourceActivationResult.ACTIVATED,
                SourceActivationResult.ALREADY_ACTIVATED,
                -> {
                    updateState { it.copy(activationLink = "") }
                    emit(StartReadingEffect.ActivationSucceeded)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            updateState {
                it.copy(
                    submitError = AppError.Unexpected(message = t.message ?: "activation failed", cause = t),
                )
            }
        } finally {
            updateState { it.copy(isActivating = false, isSubmitting = false) }
        }
    }

    private fun cancelInFlightSubmit() {
        submitJob?.cancel()
        submitJob = null
        if (state.value.isSubmitting || state.value.isActivating) {
            updateState { it.copy(isSubmitting = false, isActivating = false) }
        }
    }

    private fun isExplicitActivationLink(raw: String): Boolean {
        val normalized = raw.trim().trimEnd('/').lowercase()
        return normalized in EXPLICIT_ACTIVATION_LINKS
    }

    private companion object {
        const val DEFAULT_ACTIVATION_LINK = "https://kiramanga.me/activate"
        val EXPLICIT_ACTIVATION_LINKS =
            setOf(
                "kiramanga",
                "kiramanga://activate",
                "https://kiramanga.me/activate",
                "https://www.kiramanga.me/activate",
                "https://kiramanga.me/ar/activate",
                "https://www.kiramanga.me/ar/activate",
            )
    }
}
