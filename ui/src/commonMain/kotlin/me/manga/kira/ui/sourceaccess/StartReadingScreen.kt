@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package me.manga.kira.ui.sourceaccess

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import me.manga.kira.presentation.sourceaccess.RepoUrlValidationError
import me.manga.kira.presentation.sourceaccess.StartReadingEffect
import me.manga.kira.presentation.sourceaccess.StartReadingIntent
import me.manga.kira.presentation.sourceaccess.StartReadingState
import me.manga.kira.presentation.sourceaccess.StartReadingViewModel
import me.manga.kira.ui.common.rememberAppErrorMessageResolver
import me.manga.kira.ui.components.KiraIconButton
import me.manga.kira.ui.components.KiraIcons
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.back
import me.manga.kira.ui.generated.resources.onboarding_add_and_continue
import me.manga.kira.ui.generated.resources.onboarding_continue_default
import me.manga.kira.ui.generated.resources.onboarding_custom_repo_label
import me.manga.kira.ui.generated.resources.onboarding_custom_repo_placeholder
import me.manga.kira.ui.generated.resources.onboarding_custom_repo_toggle
import me.manga.kira.ui.generated.resources.onboarding_default_repo_subtitle
import me.manga.kira.ui.generated.resources.onboarding_default_repo_title
import me.manga.kira.ui.generated.resources.onboarding_error_https_required
import me.manga.kira.ui.generated.resources.onboarding_error_invalid_url
import me.manga.kira.ui.generated.resources.onboarding_keep_default_toggle
import me.manga.kira.ui.generated.resources.onboarding_skip_to_library
import me.manga.kira.ui.generated.resources.onboarding_sources_subtitle
import me.manga.kira.ui.generated.resources.onboarding_sources_title
import me.manga.kira.ui.generated.resources.onboarding_validating_repo
import me.manga.kira.ui.generated.resources.source_import_from_storage
import me.manga.kira.ui.theme.LocalSpacing
import me.manga.kira.ui.theme.pureBlackBorderStroke
import org.jetbrains.compose.resources.stringResource

/** Minimal, single-viewport Start Reading / Source Setup onboarding surface. */
@Composable
fun StartReadingScreen(
    viewModel: StartReadingViewModel,
    actions: StartReadingActions,
) {
    val state by viewModel.state.collectAsState()
    StartReadingScreenContent(
        state = state,
        effects = viewModel.effects,
        onIntent = viewModel::submit,
        actions = actions,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StartReadingScreenContent(
    state: StartReadingState,
    effects: Flow<StartReadingEffect>,
    onIntent: (StartReadingIntent) -> Unit,
    actions: StartReadingActions,
) {
    val currentActions by rememberUpdatedState(actions)
    LaunchedEffect(effects) {
        effects.collect { effect ->
            when (effect) {
                StartReadingEffect.ActivationSucceeded -> currentActions.onActivationSucceeded()
                StartReadingEffect.OpenImport -> currentActions.onImport()
                StartReadingEffect.ContinueToLibrary -> currentActions.onContinueToLibrary()
            }
        }
    }

    Scaffold(
        topBar = {
            if (actions.onBack != null) {
                CenterAlignedTopAppBar(
                    title = {},
                    navigationIcon = {
                        KiraIconButton(
                            icon = KiraIcons.Back,
                            contentDescription = stringResource(Res.string.back),
                            onClick = actions.onBack,
                        )
                    },
                )
            }
        },
    ) { innerPadding ->
        StartReadingBody(
            state = state,
            onIntent = onIntent,
            modifier = Modifier.padding(innerPadding).imePadding(),
        )
    }
}

@Composable
@Suppress("LongMethod")
private fun StartReadingBody(
    state: StartReadingState,
    onIntent: (StartReadingIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = LocalSpacing.current
    val errorMessages = rememberAppErrorMessageResolver()
    val hasCustomUrl = state.customRepoUrl.isNotBlank()
    val inlineError =
        when (state.urlValidationError) {
            RepoUrlValidationError.HTTPS_REQUIRED -> stringResource(Res.string.onboarding_error_https_required)
            RepoUrlValidationError.INVALID_URL -> stringResource(Res.string.onboarding_error_invalid_url)
            null -> state.submitError?.let(errorMessages)
        }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.lg, vertical = spacing.md),
        verticalArrangement = Arrangement.spacedBy(spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.weight(1f, fill = true))

        Icon(
            imageVector = Icons.Outlined.AutoStories,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(EMBLEM_SIZE_DP.dp),
        )
        Text(
            text = stringResource(Res.string.onboarding_sources_title),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(Res.string.onboarding_sources_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        DefaultCatalogCard()

        CustomRepoDisclosureCard(
            state = state,
            inlineError = inlineError,
            onIntent = onIntent,
        )

        if (!state.isCustomRepoExpanded && inlineError != null) {
            Text(
                text = inlineError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(modifier = Modifier.weight(1f, fill = true))

        Button(
            onClick = { onIntent(StartReadingIntent.OnPrimaryAction) },
            enabled = !state.isSubmitting,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(PRIMARY_CTA_HEIGHT_DP.dp)
                    .testTag("kira.onboarding.primary_cta"),
        ) {
            if (state.isSubmitting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(SPINNER_SIZE_DP.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(spacing.sm))
                Text(stringResource(Res.string.onboarding_validating_repo))
            } else {
                Text(
                    stringResource(
                        if (hasCustomUrl) {
                            Res.string.onboarding_add_and_continue
                        } else {
                            Res.string.onboarding_continue_default
                        },
                    ),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = { onIntent(StartReadingIntent.OnImport) },
                modifier = Modifier.testTag("kira.onboarding.import"),
            ) {
                Text(stringResource(Res.string.source_import_from_storage))
            }
            TextButton(
                onClick = { onIntent(StartReadingIntent.OnContinueToLibrary) },
                modifier = Modifier.testTag("kira.onboarding.skip"),
            ) {
                Text(stringResource(Res.string.onboarding_skip_to_library))
            }
        }
    }
}

@Composable
private fun DefaultCatalogCard() {
    val spacing = LocalSpacing.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = pureBlackBorderStroke(),
    ) {
        Row(
            modifier = Modifier.padding(spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.md),
        ) {
            Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(Res.string.onboarding_default_repo_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(Res.string.onboarding_default_repo_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun CustomRepoDisclosureCard(
    state: StartReadingState,
    inlineError: String?,
    onIntent: (StartReadingIntent) -> Unit,
) {
    val spacing = LocalSpacing.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = pureBlackBorderStroke(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        .clickable(
                            enabled = !state.isSubmitting,
                            role = Role.Button,
                            onClick = { onIntent(StartReadingIntent.OnToggleCustomRepoExpanded) },
                        ).padding(horizontal = spacing.md, vertical = spacing.md)
                        .testTag("kira.onboarding.custom_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(Res.string.onboarding_custom_repo_toggle),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector =
                        if (state.isCustomRepoExpanded) {
                            Icons.Outlined.ExpandLess
                        } else {
                            Icons.Outlined.ExpandMore
                        },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = state.isCustomRepoExpanded) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(start = spacing.md, end = spacing.md, bottom = spacing.md),
                    verticalArrangement = Arrangement.spacedBy(spacing.sm),
                ) {
                    OutlinedTextField(
                        value = state.customRepoUrl,
                        onValueChange = { onIntent(StartReadingIntent.OnCustomRepoUrlChange(it)) },
                        enabled = !state.isSubmitting,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .testTag("kira.onboarding.repo_url_input"),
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
                        keyboardActions =
                            KeyboardActions(
                                onDone = { onIntent(StartReadingIntent.OnPrimaryAction) },
                            ),
                    )
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable(
                                    enabled = !state.isSubmitting,
                                    role = Role.Checkbox,
                                    onClick = {
                                        onIntent(
                                            StartReadingIntent.OnKeepDefaultCatalogChange(!state.keepDefaultCatalog),
                                        )
                                    },
                                ).padding(vertical = spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = state.keepDefaultCatalog,
                            onCheckedChange = null,
                            enabled = !state.isSubmitting,
                        )
                        Spacer(modifier = Modifier.width(spacing.sm))
                        Text(
                            text = stringResource(Res.string.onboarding_keep_default_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

private const val EMBLEM_SIZE_DP = 44
private const val PRIMARY_CTA_HEIGHT_DP = 48
private const val SPINNER_SIZE_DP = 18
