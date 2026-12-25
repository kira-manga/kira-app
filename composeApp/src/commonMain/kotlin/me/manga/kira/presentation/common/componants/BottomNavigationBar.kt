package me.manga.kira.presentation.common.componants

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import me.manga.kira.composeapp.generated.resources.Res
import me.manga.kira.composeapp.generated.resources.title_history
import me.manga.kira.composeapp.generated.resources.title_home
import me.manga.kira.composeapp.generated.resources.title_library
import me.manga.kira.composeapp.generated.resources.title_notifications
import me.manga.kira.composeapp.generated.resources.title_settings
import me.manga.kira.navigation.Screen
import me.manga.kira.ui.theme.KiraBrand
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Five-tab bottom navigation: Library / Updates / Home / History / Settings.
 *
 * Redesign 2026-06: a **floating capsule** (rounded, elevated, inset above the system nav bar /
 * home indicator). The active tab is a coral→amber gradient pill with icon + label; the other four
 * are icon-only in the muted tone. Same destinations, same tab-reselect / `popUpTo(Library)` /
 * save-restore navigation semantics as before — only the chrome changed from the flat M3
 * `NavigationBar` to this capsule.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
fun BottomNavigationBar(
    navController: NavHostController,
    modifier: Modifier = Modifier,
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val selectedScreen =
        bottomNavItems
            .firstOrNull { (screen, _, _) ->
                currentDestination?.hierarchy?.any { it.route == screen.route } == true
            }?.first

    BottomNavigationBarContent(
        selectedScreen = selectedScreen,
        onSelect = { screen ->
            // Re-tapping the selected tab is a launchSingleTop no-op. popUpTo(Library)
            // keeps a flat single-entry-per-tab stack (Library is the tab root in every
            // session — see git history for why findStartDestination() is wrong on first run).
            navController.navigate(screen) {
                popUpTo(Screen.Library) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        },
        modifier = modifier,
    )
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
internal fun BottomNavigationBarContent(
    selectedScreen: Screen?,
    onSelect: (Screen) -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaceBg = MaterialTheme.colorScheme.background
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        BOTTOM_SCRIM_MID_STOP to surfaceBg.copy(alpha = BOTTOM_SCRIM_MID_ALPHA),
                        BOTTOM_SCRIM_SOLID_STOP to surfaceBg,
                        1.0f to surfaceBg,
                    ),
                ).navigationBarsPadding()
                .padding(horizontal = 6.dp, vertical = 8.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            tonalElevation = 3.dp,
            shadowElevation = 12.dp,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 64.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .selectableGroup()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                bottomNavItems.forEach { (screen, icon, labelRes) ->
                    BottomNavigationTab(
                        icon = icon,
                        label = stringResource(labelRes),
                        tag = bottomNavTestTag(screen),
                        selected = selectedScreen == screen,
                        onClick = { onSelect(screen) },
                    )
                }
            }
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
private fun RowScope.BottomNavigationTab(
    icon: ImageVector,
    label: String,
    tag: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    if (selected) {
        Row(
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(KiraBrand.Gradient)
                    .testTag(tag)
                    .semantics { contentDescription = label }
                    .selectable(selected = true, role = Role.Tab, onClick = onClick)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = KiraBrand.OnGradient,
                modifier = Modifier.size(20.dp),
            )
            SelectedBottomNavLabel(label = label)
        }
    } else {
        Box(
            modifier =
                Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .testTag(tag)
                    .selectable(selected = false, role = Role.Tab, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
private fun SelectedBottomNavLabel(label: String) {
    BasicText(
        text = label,
        style =
            MaterialTheme.typography.labelLarge.copy(
                color = KiraBrand.OnGradient,
                fontWeight = FontWeight.Bold,
            ),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        autoSize =
            TextAutoSize.StepBased(
                minFontSize = 10.sp,
                maxFontSize = 13.sp,
                stepSize = 0.5.sp,
            ),
    )
}

private val bottomNavItems: List<Triple<Screen, ImageVector, StringResource>> =
    listOf(
        Triple(Screen.Library, Icons.AutoMirrored.Filled.LibraryBooks, Res.string.title_library),
        Triple(Screen.Updates, Icons.Default.Notifications, Res.string.title_notifications),
        Triple(Screen.Home, Icons.Default.Home, Res.string.title_home),
        Triple(Screen.History, Icons.Default.History, Res.string.title_history),
        Triple(Screen.Setting, Icons.Default.Settings, Res.string.title_settings),
    )

private fun bottomNavTestTag(screen: Screen): String =
    when (screen) {
        Screen.Library -> "kira.nav.library"
        Screen.Updates -> "kira.nav.updates"
        Screen.Home -> "kira.nav.home"
        Screen.History -> "kira.nav.history"
        Screen.Setting -> "kira.nav.settings"
        else -> "kira.nav.unknown"
    }

private const val BOTTOM_SCRIM_MID_STOP = 0.35f
private const val BOTTOM_SCRIM_MID_ALPHA = 0.88f
private const val BOTTOM_SCRIM_SOLID_STOP = 0.65f
