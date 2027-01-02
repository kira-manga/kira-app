package me.manga.kira.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitViewController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.cinterop.ExperimentalForeignApi
import me.manga.kira.composeapp.generated.resources.Res
import me.manga.kira.composeapp.generated.resources.action_open_in_browser
import me.manga.kira.composeapp.generated.resources.back
import me.manga.kira.composeapp.generated.resources.cancel
import me.manga.kira.composeapp.generated.resources.failed_to_load_image
import me.manga.kira.composeapp.generated.resources.reader_native_add_to_library_first
import me.manga.kira.composeapp.generated.resources.reader_native_bookmark
import me.manga.kira.composeapp.generated.resources.reader_native_bookmark_saved
import me.manga.kira.composeapp.generated.resources.reader_native_bookmark_unsaved
import me.manga.kira.composeapp.generated.resources.reader_native_couldnt_load_chapter
import me.manga.kira.composeapp.generated.resources.reader_native_finished_prefix
import me.manga.kira.composeapp.generated.resources.reader_native_hide_controls
import me.manga.kira.composeapp.generated.resources.reader_native_last_chapter
import me.manga.kira.composeapp.generated.resources.reader_native_next_chapter
import me.manga.kira.composeapp.generated.resources.reader_native_page_slider
import me.manga.kira.composeapp.generated.resources.reader_native_page_slider_value
import me.manga.kira.composeapp.generated.resources.reader_native_previous_chapter
import me.manga.kira.composeapp.generated.resources.reader_native_share
import me.manga.kira.composeapp.generated.resources.reader_native_show_controls
import me.manga.kira.composeapp.generated.resources.reading_mode
import me.manga.kira.composeapp.generated.resources.reading_mode_continuous
import me.manga.kira.composeapp.generated.resources.reading_mode_default
import me.manga.kira.composeapp.generated.resources.reading_mode_ltr
import me.manga.kira.composeapp.generated.resources.reading_mode_rtl
import me.manga.kira.composeapp.generated.resources.reading_mode_vertical
import me.manga.kira.composeapp.generated.resources.reading_mode_webtoon
import me.manga.kira.composeapp.generated.resources.retry
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.presentation.reader.ReaderViewModel
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.sources.runtime.SourceHeaderPersistence
import me.manga.kira.sources.runtime.sourceImageHeaders
import me.manga.kira.ui.common.rememberAppErrorMessageResolver
import me.manga.kira.ui.reader.LocalReaderHeaderRefreshKey
import me.manga.kira.ui.reader.ReaderScreen
import me.manga.kira.ui.theme.LocalIsDarkTheme
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import platform.UIKit.UIViewController

/**
 * iOS: choose the native Swift reader (flag ON + Swift factory registered) or the Compose reader.
 *
 * The native path reuses the route-scoped [ReaderViewModel] and embeds Swift via `UIKitViewController`.
 * Its attachment combines confirmed visibility with the owning scene's activation; the Compose
 * fallback observes its lifecycle owner. Both dispatch the same idempotent VM session intents.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList", "ktlint:standard:function-naming")
internal actual fun ReaderHostSwitch(
    viewModel: ReaderViewModel,
    manga: Manga,
    chapter: Chapter,
    onNavigateBack: () -> Unit,
    onOpenInWebView: (url: String, api: String) -> Unit,
    onSharePage: (capture: suspend () -> ImageBitmap?) -> Unit,
    isSharing: Boolean,
    onSolveCloudflareChallenge: (url: String, api: String) -> Unit,
) {
    if (IosReaderFlags.NATIVE_READER_ENABLED && ReaderNativeBridge.hasFactory()) {
        NativeReaderHost(
            viewModel = viewModel,
            manga = manga,
            chapter = chapter,
            onNavigateBack = onNavigateBack,
            onOpenInWebView = onOpenInWebView,
            onSolveCloudflareChallenge = onSolveCloudflareChallenge,
        )
    } else {
        ReaderScreen(
            viewModel = viewModel,
            manga = manga,
            chapter = chapter,
            onNavigateBack = onNavigateBack,
            onOpenInWebView = onOpenInWebView,
            onSharePage = onSharePage,
            isSharing = isSharing,
            onSolveCloudflareChallenge = onSolveCloudflareChallenge,
        )
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
@Suppress("FunctionNaming", "LongParameterList", "ktlint:standard:function-naming")
private fun NativeReaderHost(
    viewModel: ReaderViewModel,
    manga: Manga,
    chapter: Chapter,
    onNavigateBack: () -> Unit,
    onOpenInWebView: (url: String, api: String) -> Unit,
    onSolveCloudflareChallenge: (url: String, api: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val configHostTrust: ConfigHostTrust = koinInject()
    val sourceRegistry: SourceRegistry = koinInject()
    val headerStore: HeaderStore = koinInject()
    val headerPersistence: SourceHeaderPersistence = koinInject()
    val routeHeaderRefreshKey = LocalReaderHeaderRefreshKey.current
    val currentOnNavigateBack by rememberUpdatedState(onNavigateBack)
    val errorMessageResolver = rememberAppErrorMessageResolver()
    val currentErrorMessageResolver by rememberUpdatedState(errorMessageResolver)
    val webViewTransition = rememberWebViewTransition(onOpenInWebView, onSolveCloudflareChallenge)
    val session =
        remember(viewModel, configHostTrust) {
            ReaderNativeSession(
                viewModel = viewModel,
                scope = scope,
                onNavigateBack = { currentOnNavigateBack() },
                // A UIKitViewController from the outgoing destination can remain above Compose during
                // the navigation transition and swallow every touch on the incoming WKWebView screen.
                // Stage the request in Compose state first; the effect below unmounts the native reader
                // for a full frame before it asks Navigation to push the WebView.
                onOpenInWebViewEffect = webViewTransition.requestOpen,
                onSolveCloudflare = webViewTransition.requestSolveCloudflare,
                hostTrust = configHostTrust,
                tierATrustedHostsForApi = configHostTrust::tierATrustedHostsForApi,
                formatError = { error -> currentErrorMessageResolver(error) },
            )
        }
    val effectiveRefreshKey = routeHeaderRefreshKey + webViewTransition.resumeCount
    LaunchedEffect(session, manga.api, effectiveRefreshKey) {
        if (effectiveRefreshKey > 0 && manga.api.isNotBlank()) {
            headerPersistence.awaitPending(manga.api)
            val freshHeaders =
                sourceImageHeaders(sourceRegistry.descriptor(manga.api)) {
                    headerStore.headersFor(manga.api)
                }
            session.applyRefreshedHeaders(effectiveRefreshKey, freshHeaders)
        }
    }
    val isDarkTheme = LocalIsDarkTheme.current
    ReaderNativeBridge.setDarkTheme(isDarkTheme)
    syncReaderNativeStrings()
    // Kotlin drives OnEnter (it holds the domain models); Swift never constructs Manga/Chapter.
    LaunchedEffect(session, manga, chapter) {
        session.onEnter(manga, chapter)
    }
    if (webViewTransition.readerMounted) {
        DisposableEffect(session) {
            // Composition owns pause/close, including the temporary native unmount before WebView
            // navigation. Do not wait for a delayed VC deinit. The remembered session is restartable;
            // an old VC can only detach its own already-revoked attachment after a replacement starts.
            onDispose { session.close() }
        }
        UIKitViewController(
            factory = { ReaderNativeBridge.create(session) ?: UIViewController() },
            modifier = Modifier.fillMaxSize(),
            update = { controller -> ReaderNativeBridge.applyTheme(controller, isDarkTheme) },
            // Migrated off the deprecated androidx.compose.ui.interop.UIKitViewController; preserves the
            // old defaults accessibilityEnabled=true (isNativeAccessibilityEnabled=true) and
            // interactive=true (default Cooperative interactionMode).
            properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true),
        )
    } else {
        // Occupy the reader bounds while UIKit teardown commits. The WebView destination replaces
        // this on the next frame; no second interactive native surface remains underneath it.
        Box(Modifier.fillMaxSize())
    }
}

private data class PendingWebViewRequest(
    val url: String,
    val api: String,
    val isCloudflareChallenge: Boolean,
)

private data class NativeReaderWebViewTransition(
    val readerMounted: Boolean,
    val resumeCount: Int,
    val requestOpen: (url: String, api: String) -> Unit,
    val requestSolveCloudflare: (url: String, api: String) -> Unit,
)

@Composable
private fun rememberWebViewTransition(
    onOpen: (String, String) -> Unit,
    onSolveCloudflare: (String, String) -> Unit,
): NativeReaderWebViewTransition {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnOpenInWebView by rememberUpdatedState(onOpen)
    val currentOnSolveCloudflare by rememberUpdatedState(onSolveCloudflare)
    var pendingWebView by remember { mutableStateOf<PendingWebViewRequest?>(null) }
    var navigationDispatched by remember { mutableStateOf(false) }
    var resumeCount by remember { mutableIntStateOf(0) }
    val requestOpen: (String, String) -> Unit =
        remember {
            { url, api -> pendingWebView = PendingWebViewRequest(url, api, isCloudflareChallenge = false) }
        }
    val requestSolveCloudflare: (String, String) -> Unit =
        remember {
            { url, api -> pendingWebView = PendingWebViewRequest(url, api, isCloudflareChallenge = true) }
        }

    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                // Keep the native reader unmounted while WebView owns the foreground. Re-mount it only
                // after Back returns this destination to RESUMED.
                if (event == Lifecycle.Event.ON_RESUME && navigationDispatched) {
                    navigationDispatched = false
                    pendingWebView = null
                    resumeCount++
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(pendingWebView) {
        val request = pendingWebView ?: return@LaunchedEffect
        // One frame commits removal of UIKitViewController before the next destination installs
        // WKWebView. This avoids overlapping UIKit interop views during the NavHost transition.
        withFrameNanos { }
        navigationDispatched = true
        if (request.isCloudflareChallenge) {
            currentOnSolveCloudflare(request.url, request.api)
        } else {
            currentOnOpenInWebView(request.url, request.api)
        }
        withFrameNanos { }
        // Fail open to the reader if Navigation rejected the push (the lifecycle never left
        // RESUMED); the user must never be stranded on the temporary empty interop slot.
        if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED) {
            navigationDispatched = false
            pendingWebView = null
        }
    }

    return NativeReaderWebViewTransition(
        readerMounted = pendingWebView == null,
        resumeCount = resumeCount,
        requestOpen = requestOpen,
        requestSolveCloudflare = requestSolveCloudflare,
    )
}

@Composable
private fun syncReaderNativeStrings() {
    // Resolve the reader's localized strings from compose-resources (matching the Compose reader's
    // translations) and hand them to Swift. The assignment is idempotent across recompositions.
    ReaderNativeBridge.setStrings(
        IosReaderStrings(
            readingMode = stringResource(Res.string.reading_mode),
            modeDefault = stringResource(Res.string.reading_mode_default),
            modeRtl = stringResource(Res.string.reading_mode_rtl),
            modeLtr = stringResource(Res.string.reading_mode_ltr),
            modeVertical = stringResource(Res.string.reading_mode_vertical),
            modeWebtoon = stringResource(Res.string.reading_mode_webtoon),
            modeContinuous = stringResource(Res.string.reading_mode_continuous),
            retry = stringResource(Res.string.retry),
            failedToLoadImage = stringResource(Res.string.failed_to_load_image),
            openInWebView = stringResource(Res.string.action_open_in_browser),
            nextChapter = stringResource(Res.string.reader_native_next_chapter),
            lastChapter = stringResource(Res.string.reader_native_last_chapter),
            finishedPrefix = stringResource(Res.string.reader_native_finished_prefix),
            couldntLoadChapter = stringResource(Res.string.reader_native_couldnt_load_chapter),
            addToLibraryFirst = stringResource(Res.string.reader_native_add_to_library_first),
            cancel = stringResource(Res.string.cancel),
            back = stringResource(Res.string.back),
            bookmark = stringResource(Res.string.reader_native_bookmark),
            bookmarkSaved = stringResource(Res.string.reader_native_bookmark_saved),
            bookmarkUnsaved = stringResource(Res.string.reader_native_bookmark_unsaved),
            previousChapter = stringResource(Res.string.reader_native_previous_chapter),
            share = stringResource(Res.string.reader_native_share),
            pageSlider = stringResource(Res.string.reader_native_page_slider),
            pageSliderValueTemplate = stringResource(Res.string.reader_native_page_slider_value),
            showControls = stringResource(Res.string.reader_native_show_controls),
            hideControls = stringResource(Res.string.reader_native_hide_controls),
        ),
    )
}
