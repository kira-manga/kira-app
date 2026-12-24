@file:Suppress("MagicNumber")

package me.manga.kira.presentation.common.componants

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.manga.kira.composeapp.generated.resources.Res
import me.manga.kira.composeapp.generated.resources.title_history
import me.manga.kira.composeapp.generated.resources.title_home
import me.manga.kira.composeapp.generated.resources.title_library
import me.manga.kira.composeapp.generated.resources.title_notifications
import me.manga.kira.composeapp.generated.resources.title_settings
import me.manga.kira.navigation.Screen
import me.manga.kira.ui.theme.KiraTheme
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BottomNavigationBarTest {
    @Test
    fun allFiveTabsRemainReachableWithLargeGermanTextAtCompactWidth() =
        assertReachable(
            locale = Locale.GERMAN,
            width = 320.dp,
            fontScale = 2f,
            direction = LayoutDirection.Ltr,
            initialSelected = Screen.Updates,
        )

    @Test
    fun allFiveTabsRemainReachableAt360dpWithLargeRtlLayout() =
        assertReachable(
            locale = Locale.forLanguageTag("ar"),
            width = 360.dp,
            fontScale = 2f,
            direction = LayoutDirection.Rtl,
            initialSelected = Screen.Setting,
        )

    private fun assertReachable(
        locale: Locale,
        width: Dp,
        fontScale: Float,
        direction: LayoutDirection,
        initialSelected: Screen,
    ) {
        val previousLocale = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            runComposeUiTest {
                var selected by mutableStateOf<Screen>(initialSelected)
                var labels by mutableStateOf<List<Pair<Screen, String>>>(emptyList())
                setContent {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = 1f, fontScale = fontScale),
                        LocalLayoutDirection provides direction,
                    ) {
                        KiraTheme(darkTheme = false) {
                            labels =
                                listOf(
                                    Screen.Library to stringResource(Res.string.title_library),
                                    Screen.Updates to stringResource(Res.string.title_notifications),
                                    Screen.Home to stringResource(Res.string.title_home),
                                    Screen.History to stringResource(Res.string.title_history),
                                    Screen.Setting to stringResource(Res.string.title_settings),
                                )
                            Box(modifier = Modifier.width(width)) {
                                BottomNavigationBarContent(
                                    selectedScreen = selected,
                                    onSelect = { selected = it },
                                )
                            }
                        }
                    }
                }
                awaitIdle()

                onAllNodes(selectableGroupMatcher).assertCountEquals(1)
                onAllNodes(tabRoleMatcher).assertCountEquals(labels.size)

                val containerWidthPx = width.value
                labels.forEach { (screen, label) ->
                    val node = onNodeWithContentDescription(label)
                    node
                        .assertIsDisplayed()
                        .assertWidthIsAtLeast(48.dp)
                        .assertHeightIsAtLeast(48.dp)
                        .assert(hasAnyAncestor(selectableGroupMatcher))
                        .assert(tabRoleMatcher)
                        .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, selected == screen))

                    val bounds = node.fetchSemanticsNode().boundsInRoot
                    assertTrue(bounds.left >= 0f, "Tab $label clipped on left: $bounds")
                    assertTrue(bounds.right <= containerWidthPx + 0.5f, "Tab $label clipped on right: $bounds")
                }

                val target = labels.first { (screen, _) -> screen != initialSelected }
                onNodeWithContentDescription(target.second).performClick()
                awaitIdle()
                assertEquals(target.first, selected)
                onNodeWithContentDescription(target.second)
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            }
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    private companion object {
        val tabRoleMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val selectableGroupMatcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)
    }
}
