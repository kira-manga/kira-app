@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package me.manga.kira.ui.sourceaccess

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.home_edit_sources
import me.manga.kira.ui.generated.resources.home_no_sources_activated_body
import me.manga.kira.ui.generated.resources.home_no_sources_activated_title
import me.manga.kira.ui.generated.resources.home_no_sources_locked_body
import me.manga.kira.ui.generated.resources.home_no_sources_locked_title
import me.manga.kira.ui.generated.resources.source_import_from_storage
import me.manga.kira.ui.generated.resources.start_reading_title
import me.manga.kira.ui.theme.LocalBottomBarPadding
import me.manga.kira.ui.theme.LocalSpacing
import me.manga.kira.ui.theme.pureBlackBorderStroke
import org.jetbrains.compose.resources.stringResource

/** Home replacement shown only for the typed no-enabled-source error while access is locked. */
@Composable
fun LockedHomeSourcePrompt(
    onStartReading: () -> Unit,
    startReadingEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    HomeSourcePrompt(
        title = stringResource(Res.string.home_no_sources_locked_title),
        body = stringResource(Res.string.home_no_sources_locked_body),
        actionLabel = stringResource(Res.string.start_reading_title),
        onAction = onStartReading,
        actionEnabled = startReadingEnabled,
        modifier = modifier,
    )
}

/** Home replacement shown when source access is active but the user has enabled no sources. */
@Composable
fun ActivatedHomeSourcePrompt(
    onEditSources: () -> Unit,
    onImportFromStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HomeSourcePrompt(
        title = stringResource(Res.string.home_no_sources_activated_title),
        body = stringResource(Res.string.home_no_sources_activated_body),
        actionLabel = stringResource(Res.string.home_edit_sources),
        onAction = onEditSources,
        secondaryActionLabel = stringResource(Res.string.source_import_from_storage),
        onSecondaryAction = onImportFromStorage,
        modifier = modifier,
    )
}

@Composable
private fun HomeSourcePrompt(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    actionEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val spacing = LocalSpacing.current
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = spacing.lg,
                    top = spacing.lg,
                    end = spacing.lg,
                    bottom = spacing.lg + LocalBottomBarPadding.current,
                ),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = pureBlackBorderStroke(),
        ) {
            Column(
                modifier = Modifier.padding(spacing.xl),
                verticalArrangement = Arrangement.spacedBy(spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoStories,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onAction,
                    enabled = actionEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(actionLabel)
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    OutlinedButton(
                        onClick = onSecondaryAction,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(secondaryActionLabel)
                    }
                }
            }
        }
    }
}
