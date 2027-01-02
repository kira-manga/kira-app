package me.manga.kira.ui.sourceaccess

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.flow.emptyFlow
import me.manga.kira.presentation.sourceaccess.RepoUrlValidationError
import me.manga.kira.presentation.sourceaccess.StartReadingIntent
import me.manga.kira.presentation.sourceaccess.StartReadingState
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.onboarding_add_and_continue
import me.manga.kira.ui.generated.resources.onboarding_continue_default
import me.manga.kira.ui.generated.resources.onboarding_error_https_required
import me.manga.kira.ui.theme.KiraTheme
import org.jetbrains.compose.resources.stringResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StartReadingScreenTest {
    private val noopActions =
        StartReadingActions(
            onActivationSucceeded = {},
            onImport = {},
            onContinueToLibrary = {},
            onOpenUrl = {},
        )

    @Test
    fun defaultCtaImportAndSkipDispatchExpectedIntents() =
        runComposeUiTest {
            val intents = mutableListOf<StartReadingIntent>()
            var continueDefaultLabel = ""
            setContent {
                KiraTheme(darkTheme = false) {
                    continueDefaultLabel = stringResource(Res.string.onboarding_continue_default)
                    StartReadingScreenContent(
                        state = StartReadingState(),
                        effects = emptyFlow(),
                        onIntent = intents::add,
                        actions = noopActions,
                    )
                }
            }

            onNodeWithTag("kira.onboarding.primary_cta")
                .assertIsDisplayed()
                .assertTextContains(continueDefaultLabel)
                .performClick()
            onNodeWithTag("kira.onboarding.import").assertIsDisplayed().performClick()
            onNodeWithTag("kira.onboarding.skip").assertIsDisplayed().performClick()

            assertEquals(
                listOf<StartReadingIntent>(
                    StartReadingIntent.OnPrimaryAction,
                    StartReadingIntent.OnImport,
                    StartReadingIntent.OnContinueToLibrary,
                ),
                intents,
            )
        }

    @Test
    fun customRepoExpansionUpdatesCtaLabelAndSurfacesHttpsValidationError() =
        runComposeUiTest {
            val state = mutableStateOf(StartReadingState())
            val intents = mutableListOf<StartReadingIntent>()
            var addAndContinueLabel = ""
            var httpsErrorLabel = ""
            setContent {
                KiraTheme(darkTheme = false) {
                    addAndContinueLabel = stringResource(Res.string.onboarding_add_and_continue)
                    httpsErrorLabel = stringResource(Res.string.onboarding_error_https_required)
                    StartReadingScreenContent(
                        state = state.value,
                        effects = emptyFlow(),
                        onIntent = { intent ->
                            intents += intent
                            when (intent) {
                                StartReadingIntent.OnToggleCustomRepoExpanded ->
                                    state.value =
                                        state.value.copy(
                                            isCustomRepoExpanded = !state.value.isCustomRepoExpanded,
                                        )
                                is StartReadingIntent.OnCustomRepoUrlChange ->
                                    state.value =
                                        state.value.copy(
                                            customRepoUrl = intent.value,
                                            urlValidationError = null,
                                        )
                                StartReadingIntent.OnPrimaryAction ->
                                    state.value =
                                        state.value.copy(
                                            urlValidationError = RepoUrlValidationError.HTTPS_REQUIRED,
                                        )
                                else -> Unit
                            }
                        },
                        actions = noopActions,
                    )
                }
            }

            onNodeWithTag("kira.onboarding.custom_toggle").performClick()
            onNodeWithTag("kira.onboarding.repo_url_input").assertIsDisplayed()
            onNodeWithTag("kira.onboarding.repo_url_input").performTextInput("http://example.org/sources.json")
            onNodeWithTag("kira.onboarding.primary_cta").assertTextContains(addAndContinueLabel).performClick()

            onNodeWithText(httpsErrorLabel).assertIsDisplayed()
            assertTrue(intents.contains(StartReadingIntent.OnToggleCustomRepoExpanded))
            assertTrue(intents.contains(StartReadingIntent.OnPrimaryAction))
        }
}
