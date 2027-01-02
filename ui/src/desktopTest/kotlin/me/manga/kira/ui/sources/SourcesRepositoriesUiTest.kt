package me.manga.kira.ui.sources

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.flow.emptyFlow
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.Source
import me.manga.kira.domain.model.sources.SourceOrigin
import me.manga.kira.presentation.sources.SourcesIntent
import me.manga.kira.presentation.sources.SourcesState
import me.manga.kira.ui.theme.KiraTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SourcesRepositoriesUiTest {
    @Test
    fun addRepoDialog_dispatchesOpenInputAndSubmitIntents() =
        runComposeUiTest {
            val state = mutableStateOf(SourcesState(isLoading = false))
            val intents = mutableListOf<SourcesIntent>()
            setContent {
                KiraTheme(darkTheme = false) {
                    SourcesScreenContent(
                        state = state.value,
                        effects = emptyFlow(),
                        onIntent = { intent ->
                            intents += intent
                            when (intent) {
                                is SourcesIntent.OnOpenAddRepoDialog ->
                                    state.value = state.value.copy(addRepoDialogOpen = true)
                                is SourcesIntent.OnAddRepoUrlChange ->
                                    state.value = state.value.copy(addRepoUrlInput = intent.url)
                                else -> Unit
                            }
                        },
                        onImportFromStorage = {},
                    )
                }
            }

            onNodeWithTag("kira.repos.add_button").assertIsDisplayed().performClick()
            onNodeWithTag("kira.repos.add_dialog").assertIsDisplayed()
            onNodeWithTag("kira.repos.url_input").performTextInput("https://community.org/sources.json")
            onNodeWithTag("kira.repos.confirm_add").performClick()

            assertTrue(intents.any { it is SourcesIntent.OnOpenAddRepoDialog })
            assertTrue(intents.contains(SourcesIntent.OnSubmitAddRepo))
        }

    @Test
    fun externalSourceRow_displaysOriginBadgeAndCustomRepoRow() =
        runComposeUiTest {
            val repo =
                CustomSourceRepo(
                    repoId = "0123456789abcdef",
                    url = "https://community.org/sources.json",
                    name = "Community Catalog",
                    sourceCount = 1,
                )
            val externalSource =
                Source(
                    api = "ext:0123456789abcdef:demo",
                    language = "(en)",
                    priority = 0,
                    isEnabled = true,
                    displayName = "Demo External",
                    origin = SourceOrigin.CustomRepo(repo.repoId),
                    repoDisplayName = "Community",
                )
            setContent {
                KiraTheme(darkTheme = false) {
                    SourcesScreenContent(
                        state =
                            SourcesState(
                                isLoading = false,
                                items = listOf(externalSource),
                                customRepos = listOf(repo),
                            ),
                        effects = emptyFlow(),
                        onIntent = {},
                        onImportFromStorage = {},
                    )
                }
            }

            onNodeWithText("Community Catalog").assertIsDisplayed()
            onNodeWithText("Demo External").assertIsDisplayed()
            onNodeWithText("Community").assertIsDisplayed()
        }
}
