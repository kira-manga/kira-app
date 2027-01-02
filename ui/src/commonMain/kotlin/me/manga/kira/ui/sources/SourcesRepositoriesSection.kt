@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package me.manga.kira.ui.sources

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import me.manga.kira.core.error.AppError
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.presentation.sourceaccess.RepoUrlValidationError
import me.manga.kira.presentation.sources.SourcesIntent
import me.manga.kira.presentation.sources.SourcesState
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.cancel
import me.manga.kira.ui.generated.resources.onboarding_custom_repo_label
import me.manga.kira.ui.generated.resources.onboarding_custom_repo_placeholder
import me.manga.kira.ui.generated.resources.onboarding_error_https_required
import me.manga.kira.ui.generated.resources.onboarding_error_invalid_url
import me.manga.kira.ui.generated.resources.repos_add_button
import me.manga.kira.ui.generated.resources.repos_add_dialog_body
import me.manga.kira.ui.generated.resources.repos_add_dialog_confirm
import me.manga.kira.ui.generated.resources.repos_add_dialog_title
import me.manga.kira.ui.generated.resources.repos_deeplink_confirm_body
import me.manga.kira.ui.generated.resources.repos_deeplink_confirm_title
import me.manga.kira.ui.generated.resources.repos_default_name
import me.manga.kira.ui.generated.resources.repos_default_status_active
import me.manga.kira.ui.generated.resources.repos_default_status_disabled
import me.manga.kira.ui.generated.resources.repos_disable_action
import me.manga.kira.ui.generated.resources.repos_enable_action
import me.manga.kira.ui.generated.resources.repos_refresh_action
import me.manga.kira.ui.generated.resources.repos_refresh_all
import me.manga.kira.ui.generated.resources.repos_remove_action
import me.manga.kira.ui.generated.resources.repos_remove_dialog_body
import me.manga.kira.ui.generated.resources.repos_remove_dialog_title
import me.manga.kira.ui.generated.resources.repos_section_title
import me.manga.kira.ui.generated.resources.repos_source_count_format
import me.manga.kira.ui.generated.resources.repos_sync_error_format
import org.jetbrains.compose.resources.stringResource

/**
 * Compact Repositories management card rendered at the top of Settings -> Sources.
 * Uses only buttons and overflow menus (zero Role.Switch controls) so per-source Switch semantics
 * remain completely unambiguous.
 */
@Composable
internal fun RepositoriesCard(
    state: SourcesState,
    errorMessages: (AppError) -> String,
    onIntent: (SourcesIntent) -> Unit,
    paddingHorizontal: Dp,
    paddingVertical: Dp,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(Res.string.repos_section_title),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier.padding(
                    start = paddingHorizontal + paddingVertical,
                    end = paddingHorizontal + paddingVertical,
                    top = paddingVertical,
                ),
        )
        Card(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = paddingHorizontal, vertical = paddingVertical),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                DefaultCatalogRepoRow(
                    enabled = state.defaultCatalogEnabled,
                    onToggle = { next -> onIntent(SourcesIntent.OnToggleDefaultCatalog(next)) },
                    padding = paddingVertical,
                )

                state.customRepos.forEach { repo ->
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = DIVIDER_ALPHA),
                    )
                    CustomRepoRow(
                        repo = repo,
                        isRefreshing = repo.repoId in state.refreshingRepoIds,
                        errorMessages = errorMessages,
                        onRefresh = { onIntent(SourcesIntent.OnRefreshRepo(repo.repoId)) },
                        onToggle = { enabled -> onIntent(SourcesIntent.OnToggleCustomRepo(repo.repoId, enabled)) },
                        onRemove = { onIntent(SourcesIntent.OnRequestRemoveRepo(repo)) },
                        padding = paddingVertical,
                    )
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = DIVIDER_ALPHA),
                )
                RepositoriesCardFooter(
                    hasCustomRepos = state.customRepos.isNotEmpty(),
                    isRefreshingAll = state.isRefreshingAllRepos,
                    onAddRepo = { onIntent(SourcesIntent.OnOpenAddRepoDialog()) },
                    onRefreshAll = { onIntent(SourcesIntent.OnRefreshAllRepos) },
                    padding = paddingVertical,
                )
            }
        }
    }
}

@Composable
private fun DefaultCatalogRepoRow(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    padding: Dp,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = padding, vertical = padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(Res.string.repos_default_name),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text =
                    stringResource(
                        if (enabled) {
                            Res.string.repos_default_status_active
                        } else {
                            Res.string.repos_default_status_disabled
                        },
                    ),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = { onToggle(!enabled) },
            modifier = Modifier.testTag("kira.repos.default_toggle"),
        ) {
            Text(
                stringResource(
                    if (enabled) Res.string.repos_disable_action else Res.string.repos_enable_action,
                ),
            )
        }
    }
}

@Composable
@Suppress("LongMethod", "LongParameterList")
private fun CustomRepoRow(
    repo: CustomSourceRepo,
    isRefreshing: Boolean,
    errorMessages: (AppError) -> String,
    onRefresh: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onRemove: () -> Unit,
    padding: Dp,
) {
    var menuExpanded by remember(repo.repoId) { mutableStateOf(false) }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = padding, vertical = padding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = repo.name,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color =
                    if (repo.isEnabled) {
                        MaterialTheme.colorScheme.onBackground
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = repo.url,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(Res.string.repos_source_count_format, repo.sourceCount),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            repo.lastError?.let { error ->
                Text(
                    text = stringResource(Res.string.repos_sync_error_format, errorMessages(error)),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isRefreshing) {
            CircularProgressIndicator(
                modifier = Modifier.padding(horizontal = 12.dp).size(18.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("kira.repos.menu.${repo.repoId}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = repo.name,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.repos_refresh_action)) },
                        onClick = {
                            menuExpanded = false
                            onRefresh()
                        },
                        modifier = Modifier.testTag("kira.repos.refresh.${repo.repoId}"),
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (repo.isEnabled) {
                                        Res.string.repos_disable_action
                                    } else {
                                        Res.string.repos_enable_action
                                    },
                                ),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onToggle(!repo.isEnabled)
                        },
                        modifier = Modifier.testTag("kira.repos.toggle.${repo.repoId}"),
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(Res.string.repos_remove_action),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onRemove()
                        },
                        modifier = Modifier.testTag("kira.repos.remove.${repo.repoId}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun RepositoriesCardFooter(
    hasCustomRepos: Boolean,
    isRefreshingAll: Boolean,
    onAddRepo: () -> Unit,
    onRefreshAll: () -> Unit,
    padding: Dp,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = padding / 2, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TextButton(
            onClick = onAddRepo,
            modifier = Modifier.testTag("kira.repos.add_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(Res.string.repos_add_button))
        }
        IconButton(
            onClick = onRefreshAll,
            enabled = hasCustomRepos && !isRefreshingAll,
            modifier = Modifier.testTag("kira.repos.refresh_all"),
        ) {
            if (isRefreshingAll) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = stringResource(Res.string.repos_refresh_all),
                )
            }
        }
    }
}

@Composable
@Suppress("LongMethod", "LongParameterList")
internal fun AddRepoDialog(
    urlInput: String,
    validationError: RepoUrlValidationError?,
    submitError: AppError?,
    isSubmitting: Boolean,
    errorMessages: (AppError) -> String,
    onUrlChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val inlineError =
        when (validationError) {
            RepoUrlValidationError.HTTPS_REQUIRED -> stringResource(Res.string.onboarding_error_https_required)
            RepoUrlValidationError.INVALID_URL -> stringResource(Res.string.onboarding_error_invalid_url)
            null -> submitError?.let(errorMessages)
        }
    AlertDialog(
        modifier = Modifier.testTag("kira.repos.add_dialog"),
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        properties =
            DialogProperties(
                dismissOnBackPress = !isSubmitting,
                dismissOnClickOutside = !isSubmitting,
            ),
        title = { Text(stringResource(Res.string.repos_add_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(Res.string.repos_add_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlChange,
                    enabled = !isSubmitting,
                    modifier = Modifier.fillMaxWidth().testTag("kira.repos.url_input"),
                    label = { Text(stringResource(Res.string.onboarding_custom_repo_label)) },
                    placeholder = { Text(stringResource(Res.string.onboarding_custom_repo_placeholder)) },
                    isError = inlineError != null,
                    supportingText = inlineError?.let { msg -> { Text(msg) } },
                    singleLine = true,
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                    keyboardActions = KeyboardActions(onDone = { onConfirm() }),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !isSubmitting && urlInput.isNotBlank(),
                modifier = Modifier.testTag("kira.repos.confirm_add"),
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(stringResource(Res.string.repos_add_dialog_confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
internal fun RemoveRepoConfirmationDialog(
    repo: CustomSourceRepo,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.repos_remove_dialog_title)) },
        text = { Text(stringResource(Res.string.repos_remove_dialog_body, repo.name)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("kira.repos.confirm_remove"),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
            ) {
                Text(stringResource(Res.string.repos_remove_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
internal fun DeepLinkAddRepoConfirmationDialog(
    url: String,
    isSubmitting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        properties =
            DialogProperties(
                dismissOnBackPress = !isSubmitting,
                dismissOnClickOutside = !isSubmitting,
            ),
        title = { Text(stringResource(Res.string.repos_deeplink_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(Res.string.repos_deeplink_confirm_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !isSubmitting) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(stringResource(Res.string.repos_add_dialog_confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

private const val DIVIDER_ALPHA = 0.45f
