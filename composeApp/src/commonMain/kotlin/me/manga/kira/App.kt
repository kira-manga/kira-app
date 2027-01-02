package me.manga.kira

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import me.manga.kira.ui.theme.LocalBottomBarPadding
import me.manga.kira.ui.theme.KiraTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLayoutDirection
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.sources.config.ExternalRepoCatalogManager
import me.manga.kira.sources.config.SourceCatalogRefreshScheduler
import me.manga.kira.sources.config.SourceSelectionBootstrap
import me.manga.kira.sources.contracts.HeaderStore
import me.manga.kira.sources.contracts.SourceRegistry
import me.manga.kira.sources.runtime.RoomSourceCatalogProjection
import me.manga.kira.sources.runtime.SourceIconRegistry
import me.manga.kira.ui.common.LocalSourceIconResolver
import me.manga.kira.ui.common.SourceIconResolution
import me.manga.kira.ui.complaint.ComplaintUnavailableScreen
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.request.maxBitmapSize
import coil3.size.Size
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.image.ImageDecoderRegistry
import me.manga.kira.data.storage.OrphanStorageGc
import me.manga.kira.presentation.common.componants.images.CbzPageFetcher
import me.manga.kira.presentation.common.componants.images.CoilImageCacheClearer
import me.manga.kira.presentation.common.componants.images.PageProgressInterceptor
import me.manga.kira.platform.intent.IntentLauncher
import me.manga.kira.presentation.common.componants.images.platformCoilMemoryCacheMaxBytes
import me.manga.kira.presentation.common.componants.images.platformNetworkFetcherFactory
import me.manga.kira.domain.repository.PageProgressRepository
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavHostController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import me.manga.kira.platform.toast.ToastRelay
import me.manga.kira.core.platform.SystemBarsEffect
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.core.storage.StorageKeys
import me.manga.kira.di.ComplaintBackendEntrypoint
import me.manga.kira.di.ComplaintBackendHostOwner
import me.manga.kira.fixture.UiFixtureRouteEffect
import me.manga.kira.fixture.UiFixtureRuntime
import me.manga.kira.semantics.enableTestTagsAsResourceId
import kotlinx.coroutines.launch
import me.manga.kira.domain.usecase.downloads.ReconcileDownloadsUseCase
import me.manga.kira.domain.usecase.language.ObserveSelectedLanguageUseCase
import me.manga.kira.domain.usecase.analytics.LogAppOpenUseCase
import me.manga.kira.domain.model.sources.SourceActivationResult
import me.manga.kira.domain.usecase.sourceaccess.ActivateSourceAccessUseCase
import me.manga.kira.domain.usecase.sources.SetDefaultCatalogEnabledUseCase
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.sources.runtime.sourceImageHeaders
import me.manga.kira.sources.runtime.CoilSourceHeaderInterceptor
import me.manga.kira.locale.LocalAppLocale
import me.manga.kira.navigation.Screen
import me.manga.kira.navigation.safePopBackStack
import me.manga.kira.navigation.shouldShowBottomBar
import me.manga.kira.navigation.push.NotificationRouter
import me.manga.kira.navigation.push.PushDestination
import me.manga.kira.navigation.push.isHostTrustedFor
import me.manga.kira.navigation.push.toScreen
import me.manga.kira.navigation.sourceaccess.ExternalLinkAction
import me.manga.kira.navigation.sourceaccess.PendingExternalLink
import me.manga.kira.navigation.sourceaccess.SourceActivationRequestRouter
import me.manga.kira.navigation.routes.AboutReworkScreenRoute
import me.manga.kira.navigation.routes.ChapterImagesByLegacyArgsReworkScreenRoute
import me.manga.kira.navigation.routes.ComplaintBackendDetailRoute
import me.manga.kira.navigation.routes.CrashDiagnosticsScreenRoute
import me.manga.kira.navigation.routes.DownloadsReworkScreenRoute
import me.manga.kira.navigation.routes.HistoryScreenRoute
import me.manga.kira.navigation.routes.HomeReworkScreenRoute
import me.manga.kira.navigation.routes.LanguageReworkScreenRoute
import me.manga.kira.navigation.routes.ChapterImagesReworkScreenRoute
import me.manga.kira.navigation.routes.LibraryScreenRoute
import me.manga.kira.navigation.routes.MangaDetailsByUrlReworkScreenRoute
import me.manga.kira.navigation.routes.MangaDetailsReworkScreenRoute
import me.manga.kira.navigation.routes.RepoSettingsScreenRoute
import me.manga.kira.navigation.routes.SettingsRoute
import me.manga.kira.navigation.routes.SourceCatalogDiagnosticsScreenRoute
import me.manga.kira.navigation.routes.StartReadingScreenRoute
import me.manga.kira.navigation.routes.SourcesScreenRoute
import me.manga.kira.navigation.routes.BackupReworkScreenRoute
import me.manga.kira.navigation.routes.StatisticsReworkScreenRoute
import me.manga.kira.navigation.routes.ThemeReworkScreenRoute
import me.manga.kira.navigation.routes.ThemeSelectionScreenRoute
import me.manga.kira.navigation.routes.WhatsNewReworkScreenRoute
import me.manga.kira.navigation.routes.UpdatesScreenRoute
import me.manga.kira.navigation.routes.WebViewScreenRoute
import me.manga.kira.navigation.routes.WelcomeScreenRoute
import me.manga.kira.navigation.routes.WhatsNewScreenRoute
import me.manga.kira.presentation.common.componants.BottomNavigationBar
import me.manga.kira.presentation.features.settings.ui.viewmodel.SettingsViewModel
import org.koin.compose.getKoin
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

/**
 * Cross-platform root composable. Each platform host (Android, iOS, Desktop) wires its entry
 * point into this composable.
 *
 * Phase 10.4 wiring — port of upstream `app/.../navigation/NavGraphV2.kt` + `MainActivity.MainScreen`:
 *  1. Hosts a Material 3 [Scaffold] with the [BottomNavigationBar] for the five primary tabs
 *     (Library / Updates / Home / History / Setting). The active destination hierarchy is the
 *     single source of truth for bar visibility, including while NavHost transitions compose both
 *     the outgoing and incoming destinations.
 *  2. Chooses the start destination based on the `first_launch` boolean in [SharedPrefsHelper]
 *     (defaults to `true`, i.e. first-run users land on [Screen.Welcome]; subsequent launches go
 *     straight to [Screen.Library]). Persists nothing here — the Welcome→Theme→Sources→RepoSettings
 *     onboarding chain is responsible for flipping the flag (see `RepoSettingsScreenRoute.onFinish`).
 *  3. (Historical) The NavHost formerly owned NavHost-scoped shared dependencies — the legacy
 *     `SharedChaptersViewModel` (reader chapter list) and `DownloadViewModelv2` (global download
 *     queue). Both were retired (`DownloadViewModelv2` in §439; `SharedChaptersViewModel` in
 *     Reader-convergence slice R5 alongside the legacy reader surface). The NavHost no longer
 *     resolves any VM at its own scope; each `composable<...>` block resolves its own via Koin.
 *
 *  3b. Phase 9.x.libdetails.retire (2026-05-28): the legacy `Screen.LibraryMangaDetails` route was
 *      retired as a cascade orphan — the route-key constructor was never instantiated anywhere in
 *      the source tree (confirmed by 3-pass reacher audit). Its host adapter
 *      `LibraryMangaScreenRoute` + the entire `presentation/features/library_details/` UI subtree
 *      + the legacy `LibraryDetailsViewModel` + Koin binding were all transitively dead. See
 *      ARCHITECTURE.md §-libdetails.retire for the full audit chain.
 *  4. `BackHandler`: FULFILLED (was a Phase 10.x TODO) — a commonMain expect/actual seam now
 *     exists at `:ui`'s `me.manga.kira.ui.util.BackHandler` and is consumed by the Home / Search /
 *     Library screens (search-overlay close, selection-mode clear). Android's system back
 *     otherwise pops the back stack normally; the upstream's `BackHandler(enabled = false)` on
 *     Library was a no-op and stays dropped.
 *  5. `Screen.Sources` is wired (Phase 10.x) — `SourcesScreenRoute.kt` lives in
 *     `commonMain/.../navigation/routes/`. Onboarding flows Welcome → Theme → Sources → Library
 *     (3-step, native-parity). The `first_launch` flag is flipped to `false` inside
 *     `SourcesScreenRoute.onFinish` (the final step), which then navigates straight to Library.
 *     `Screen.RepoSettings` is now only the in-settings edit-sources entry (reached from Home).
 *  6. `Handle403Error`, `AdViewModel` plumbing, and the `HomeTabReselectedHandler` plumbing from
 *     the upstream's Home block are deferred — they live in their respective route hosts already
 *     (or are stubbed pending ad-network expect/actual). The NavHost remains a pure dispatcher.
 *  7. `HelpVideoDialog`, `WebViewDialog`, and any other transient dialogs the upstream surfaced
 *     from the NavGraph level are owned by individual route hosts (see Wave 2B Cluster E).
 *
 * Deltas vs upstream NavGraphV2:
 *  - `hiltViewModel()` → `koinViewModel()` everywhere. The four shared VMs the upstream named at
 *    NavGraph scope are reduced to the two whose state actually needs to be shared across
 *    destinations (`SharedChaptersViewModel`, `DownloadViewModelv2`); the rest (`WhatsNewViewModel`,
 *    `RepoSettingsViewModel`, `AdViewModel`) are now resolved inside their route hosts via Koin —
 *    same instance because the Koin `viewModel { … }` binding is process-scoped.
 *  - `PrefsDelegate(context = …, key = "first_launch", defaultValue = true)` → direct
 *    [SharedPrefsHelper.getBoolean] read at NavHost composition time. The key string is unchanged so
 *    existing installs round-trip without migration.
 *  - `R.string.*` references are absent here — the NavHost dispatches to route hosts which own
 *    their own `Res.string.*` lookups via compose-resources.
 *  - The reader `ReadingScreenRoute(sharedChaptersVm = sharedChaptersVm)` upstream call first
 *    became the legacy `ChapterImagesScreenRoute` (a NavHost-scoped `SharedChaptersViewModel` was
 *    passed in explicitly). Reader-convergence slice R5 retired that legacy route +
 *    `SharedChaptersViewModel` entirely; `Screen.ChapterImagesFragment` now hosts the rework Reader
 *    via [ChapterImagesByLegacyArgsReworkScreenRoute], which resolves the rework `ReaderViewModel`
 *    via Koin and does not route chapter lists through any shared chapter-list VM.
 *
 * **Audit-trail postscript** (Phase 9.x.cluster93.staleKdocSweep.cascade,
 * Task #549, 2026-05-28): the 7-item Phase 10.4 wiring manifest
 * plus the embedded §286-287 sub-postscript plus the 4-bullet
 * Deltas-vs-NavGraphV2 section plus the L143-170 sibling KDoc on
 * the [CoilSourceHeaderInterceptor] (Bug 4 layer 3 strategy) are
 * jointly classified as follows after recursive symbol verification
 * across the KMP graph (thirty-fifth sibling of the cluster57-92
 * sweep — last file visited in the `composeApp` root cluster,
 * structurally distinct as the cross-platform NavGraphV2 host plus
 * singleton-ImageLoader factory plus Bug-4-layer-3 source-header
 * Coil interceptor):
 *  (a) Item 1 — Material 3 Scaffold + BottomNavigationBar for five
 *  primary tabs — LIVE-NOT-STALE. L13 plus L15 plus L80 imports
 *  (`material3.HorizontalDivider` plus `Scaffold` plus
 *  `presentation.common.componants.BottomNavigationBar`) plus L248-
 *  274 (`Scaffold` plus `BottomNavigationBar(navController)`) plus
 *  route-derived visibility from the active destination hierarchy.
 *  (b) Item 2 — start destination from `first_launch` SharedPrefs
 *  flag — LIVE-NOT-STALE. L300-301 (`val firstLaunch = remember {
 *  prefs.getBoolean("first_launch", true) }` plus `val rootStart:
 *  Screen = if (firstLaunch) Screen.Welcome else Screen.Library`).
 *  (c) Item 3 — NavHost-scoped shared deps `[SharedChaptersView-
 *  Model]` plus `[DownloadViewModelv2]` — MIXED-with-inherited-
 *  staleness. `[SharedChaptersViewModel]` is LIVE-NOT-STALE
 *  (L81 import plus L294 `koinViewModel()`). `[DownloadViewModelv2]`
 *  is STALE-SYMBOL-REFERENCE (retired in Phase 9.x.downloadvmv2.
 *  retire §439); this is already partially documented in the
 *  inline sub-postscript at L288-294. Per §253 audit-trail-
 *  preservation convention the stale reference inside Item 3 prose
 *  stands as historical record without rewriting the original
 *  manifest.
 *  (d) Sub-Item 3b — `Phase 9.x.libdetails.retire (2026-05-28)`
 *  inline sub-postscript at L106-111 — LIVE-NOT-STALE. The §-
 *  libdetails.retire ARCHITECTURE.md cite documents the
 *  `Screen.LibraryMangaDetails` cascade-orphan retire (route key
 *  plus host adapter plus VM plus Koin binding).
 *  (e) Item 4 — `BackHandler` dropped, TODO Phase 10.x commonMain
 *  expect/actual — FORECAST-NOT-YET-FULFILLED. Recursive Grep for
 *  `BackHandler` across `:composeApp/commonMain` matches ZERO live
 *  references file-wide; the upstream's `BackHandler(enabled =
 *  false)` no-op holds as documented.
 *  (f) Item 5 — `Screen.Sources` wired with onboarding chain
 *  Welcome → Theme → Sources → Library — LIVE-NOT-STALE. L68-69
 *  imports (`SourcesReworkScreenRoute` plus `SourcesScreenRoute`)
 *  plus L77 `WelcomeScreenRoute` confirm the onboarding chain hosts
 *  are wired. The `first_launch` flag flip rationale stands.
 *  (g) Item 6 — Handle403Error plus AdViewModel plus HomeTab-
 *  ReselectedHandler deferred to route hosts — LIVE-NOT-STALE
 *  design rationale. Cluster44 already verified the HomeTab-
 *  Reselected wiring; the deferred items live in their respective
 *  route hosts (or are stubbed pending ad-network expect/actual).
 *  (h) Item 7 — HelpVideoDialog plus WebViewDialog owned by route
 *  hosts — LIVE-NOT-STALE. Cluster53 already verified HelpVideoDialog
 *  LIVE at `presentation/features/home/ui/components/HelpVideoDialog.
 *  kt`; the WebViewDialog reference is the inline interstitial-style
 *  legacy 403-handler that lives in the route-host cluster.
 *  (i) Delta bullet 1 — hiltViewModel rename to koinViewModel —
 *  FULFILLED-PREDICTION. Recursive Grep for `hiltViewModel` matches
 *  ZERO live references file-wide; L84 (`org.koin.compose.
 *  viewmodel.koinViewModel`) plus L83 (`org.koin.compose.koinInject`)
 *  are the live Koin entry points.
 *  (j) Delta bullet 2 — PrefsDelegate rename to SharedPrefsHelper.
 *  getBoolean — FULFILLED-PREDICTION. L44 import (`core.storage.
 *  SharedPrefsHelper`) plus L282 (`val prefs: SharedPrefsHelper =
 *  koinInject()`) plus L300 (`prefs.getBoolean("first_launch",
 *  true)`). Recursive Grep for `PrefsDelegate` matches ZERO live
 *  references file-wide.
 *  (k) Delta bullet 3 — `R.string.` references absent — LIVE-NOT-
 *  STALE. Recursive Grep for `R\.string` across this file matches
 *  ZERO live references; route hosts own their `Res.string.` lookups.
 *  (l) Delta bullet 4 — ReadingScreenRoute rename to ChapterImages-
 *  ScreenRoute — FULFILLED-PREDICTION. L50 import (`navigation.
 *  routes.ChapterImagesScreenRoute`) plus L61 (`ChapterImagesRework-
 *  ScreenRoute`). Recursive Grep for `ReadingScreenRoute` matches
 *  ZERO live references file-wide.
 *  (m) L143-170 sibling KDoc on [CoilSourceHeaderInterceptor] (Bug
 *  4 layer 3 strategy) — LIVE-NOT-STALE. 4-strategy-step prose:
 *  (1) extract image URL host — L177 (`Url(urlString).host.
 *  lowercase()`); (2) walk SourcesRepository.repos plus apex/sub-
 *  domain match — L179 (`sourcesRepository.findRepoByHost(host)`);
 *  (3) pull defaultHeaders skipping empty — L184-187; (4) convert
 *  to Coil 3 NetworkHeaders plus `withRequest(...).proceed()` —
 *  L189-194. The `[Headers]` plus `[CoilDbg]` println debug-output
 *  rationale at L168-169 holds (Kermit not on `composeApp/commonMain`
 *  classpath — cumulative auto-memory cite
 *  project_yami_okhttp_fetcher.md per cluster81's PlatformNetwork-
 *  Fetcher classification).
 *  Eight LIVE-NOT-STALE classifications plus four FULFILLED-
 *  PREDICTION classifications plus one MIXED-with-inherited-staleness
 *  classification plus one FORECAST-NOT-YET-FULFILLED classification
 *  STAND on their own merits as a faithful App.kt cross-platform
 *  NavHost-plus-singleton-ImageLoader-plus-Bug-4-layer-3-Coil-
 *  interceptor manifest. Original Phase 10.4-era prose preserved
 *  verbatim per the audit-trail-preservation convention.
 *
 * Bug 4 layer 3: per-source header injection for Coil image fetches. The diagnostic version of
 * this interceptor (which only printed `[CoilDbg] httpHeaders=NetworkHeaders(data={})`) confirmed
 * that the singleton ImageLoader was attaching nothing to outbound image requests, so covers and
 * chapter pages got 403 from Cloudflare-protected hosts even after Layer 2 made the *site* HTML
 * fetch succeed.
 *
 * Strategy:
 *  1. Extract the image URL's host.
 *  2. Resolve the host only through the active signed catalog. Unknown, disabled, retired, or
 *     removed sources never contribute credentials.
 *  3. Merge the active source's static headers under its captured per-api headers.
 *  4. Convert the result to Coil 3 [NetworkHeaders], attach via the
 *     `httpHeaders` extension on the [ImageRequest.Builder], and forward the new request through
 *     `chain.withRequest(...).proceed()`. We deliberately use `withRequest` rather than the
 *     experimental `proceed(request)` so we don't pull in `@ExperimentalCoilApi`.
 *
 * GAP-SHELL-04 (P3 cleanup): the former per-request `[CoilDbg]` `println` diagnostics (no-match /
 * empty-headers / injected-keys) were removed — they fired on every image load in production. The
 * header-injection logic itself is untouched. No logging facade replaces them (Kermit isn't on
 * `composeApp/commonMain`'s classpath); re-add temporary `println`s locally if this path needs
 * debugging again.
 */

/*
 * Resolves and runs non-visual launch work only after Compose has presented its first frame.
 *
 * This is especially important on a new iOS install: resolving [ReconcileDownloadsUseCase] also
 * constructs the Room-backed background download engine. Doing that before the first frame keeps
 * the native launch screen visible and previously exposed a blank transition after it disappeared.
 * Background URLSession relaunches remain safe because the native delegate resolves that engine
 * directly from its system callback.
 */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun PostFirstFrameStartupTasks() {
    var firstFramePresented by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        firstFramePresented = true
    }
    if (!firstFramePresented) return

    SourceCatalogRefreshEffect()

    // Restart-freeze fix (2026-06-02): on every launch, reconcile downloads orphaned in
    // RUNNING / COMPRESSING by a previous (killed) process — reset them to QUEUED and re-trigger the
    // engine so they resume instead of staying stuck "downloading" forever — and back-fill the size
    // of completed rows that pre-date the sizeBytes column. This single common seam covers
    // Android / iOS / Desktop identically (each legacy impl re-triggers via its own mechanism).
    // Best-effort: the use case returns an AppResult/Result and never throws except on cancellation,
    // so a failure can never block launch.
    val reconcileDownloads: ReconcileDownloadsUseCase = koinInject()
    val orphanStorageGc: OrphanStorageGc = koinInject()
    val externalRepoManager: ExternalRepoCatalogManager = koinInject()
    val catalogProjection: RoomSourceCatalogProjection = koinInject()
    // #11: native-parity app_open analytics event. The cross-platform use case fires the event via
    // the :domain AnalyticsPort (Firebase on Android, no-op on iOS/Desktop) — the same one-shot
    // launch seam as reconcileDownloads.
    val logAppOpen: LogAppOpenUseCase = koinInject()
    LaunchedEffect(Unit) {
        // ONCE PER PROCESS, not per composition: on Android an Activity recreation (rotation)
        // rebuilds App() and re-fires LaunchedEffect(Unit); without [StartupTasksOnce] the
        // reconciler below reset ACTIVELY-downloading rows to QUEUED mid-download and app_open
        // fired once per rotation (2026-07 audit). See the guard's KDoc.
        if (!StartupTasksOnce.claim()) return@LaunchedEffect
        // Independent one-shot startup tasks. reconcileDownloads() is pure local Room work to
        // un-freeze interrupted downloads; source synchronization has its own lifecycle-aware
        // effect below and never delays this work.
        if (!UiFixtureRuntime.isActive) {
            launch { restoreExternalReposAndProject(externalRepoManager, catalogProjection) }
            launch { reconcileDownloads() }
            launch { orphanStorageGc.sweep() }
        }
        // #11: fire app_open once per launch (synchronous, fast, best-effort telemetry).
        logAppOpen()
    }
}

private suspend fun restoreExternalReposAndProject(
    externalRepoManager: ExternalRepoCatalogManager,
    catalogProjection: RoomSourceCatalogProjection,
) {
    externalRepoManager.restoreFromStore()
    val activeByRepo =
        externalRepoManager.activeExternalSources.value
            .groupBy({ it.repoId }, { it.config })
    catalogProjection.projectExternalRepos(
        repos = externalRepoManager.repos.value,
        activeConfigsByRepo = { repoId -> activeByRepo[repoId].orEmpty() },
    )
}

/**
 * Restores the verified Room catalog immediately on cold start before the first network render,
 * then runs a background remote refresh with Retry-After and capped exponential backoff.
 * Foreground resumes are throttled (>= 5 min after success, >= 60s after failure) without a
 * fixed 60s polling loop or unconditional `Cache-Control: no-cache`.
 * Lifecycle cancellation stops in-flight retries when the app leaves the foreground.
 * Backoff resets on foreground resume or explicit manual refresh (`force = true`).
 */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun SourceCatalogRefreshEffect() {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scheduler: SourceCatalogRefreshScheduler = koinInject()
    LaunchedEffect(lifecycleOwner, scheduler) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            scheduler.onForegroundSession()
        }
    }
}

// Catalog refresh throttle and backoff constants live in SourceCatalogRefreshScheduler.
private const val IMAGE_DISK_CACHE_MAX_BYTES = 250L * 1024L * 1024L

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
fun App(crashDiagnosticsEnabled: Boolean = false) {
    // Resolve the same eager process owner before any navigation dispatch; never create one per route.
    val complaintHost: ComplaintBackendHostOwner = koinInject()
    PostFirstFrameStartupTasks()

    // Bug 5: register the AVIF decoder factory (on Android only) before the URL fetch interceptor so
    // chapter pages from Cloudflare-protected AVIF CDNs decode at full quality. iOS / Desktop
    // registries return empty lists, so this is a no-op there.
    val koin = getKoin()
    val imageDecoderRegistry: ImageDecoderRegistry = koinInject()
    val languageDataStore: DataStoreHelper = koinInject()
    val pageProgressRepository: PageProgressRepository = koinInject()
    // r5-mem-1: root the Coil disk cache under the app's OWN cache dir on every platform. Coil's
    // default singletonDiskCache() lives in FileSystem.SYSTEM_TEMPORARY_DIRECTORY, which on iOS is
    // the sandbox tmp/ dir and on Desktop the machine-wide $TMPDIR — neither is the dir the Settings
    // cache size/clear feature walks (AppFileSystem.cacheDir), so up to 250MB of cached images were
    // invisible to "cache size" and unclearable by "Clear cache" there (and on Desktop the temp dir
    // was shared across processes). Pinning it to `cacheDir/image_cache` makes Settings cover the
    // image cache and gives Desktop a per-user, per-app directory.
    val appFileSystem: AppFileSystem = koinInject()
    val imageCacheClearer: CoilImageCacheClearer = koinInject()
    val imageCacheDir = remember { appFileSystem.cacheDir / "image_cache" }
    setSingletonImageLoaderFactory { ctx ->
        // Resolve SourceRegistry / ConfigHostTrust / HeaderStore lazily inside the factory so
        // cold-start frame 0 never parses bundled JSON synchronously on the UI thread.
        val coilConfigHostTrust = koin.get<ConfigHostTrust>()
        val coilSourceRegistry = koin.get<SourceRegistry>()
        val coilHeaderStore = koin.get<HeaderStore>()
        val networkFetcherFactory = platformNetworkFetcherFactory(coilConfigHostTrust)
        val decoderFactories = imageDecoderRegistry.registerAll()
        ImageLoader
            .Builder(ctx)
            .components {
                // Native pipeline order: direct STORE CBZ fetcher + NetworkFetcher (OkHttp on
                // Android, Ktor on Desktop/iOS with explicit redirect sanitization) first, then
                // decoders, then interceptors. Only Reader-owned request executions carry a
                // progress token to the network client.
                add(CbzPageFetcher.UriFactory(appFileSystem))
                add(CbzPageFetcher.RefFactory(appFileSystem))
                networkFetcherFactory?.let { add(it) }
                decoderFactories.forEach { add(it) }
                add(PageProgressInterceptor(pageProgressRepository))
                val apiHeaders: suspend (String) -> Map<String, String> = { api ->
                    if (coilSourceRegistry.isConfigBacked(api)) {
                        sourceImageHeaders(coilSourceRegistry.descriptor(api)) {
                            coilHeaderStore.headersFor(api)
                        }
                    } else {
                        emptyMap()
                    }
                }
                add(
                    CoilSourceHeaderInterceptor(
                        hostTrust = coilConfigHostTrust,
                        apiForHost = coilConfigHostTrust::apiForHost,
                        headersForApi = apiHeaders,
                        headersForHost = { h -> coilConfigHostTrust.apiForHost(h)?.let { apiHeaders(it) }.orEmpty() },
                    ),
                )
            }.apply {
                platformCoilMemoryCacheMaxBytes()?.let { maxBytes ->
                    memoryCache {
                        MemoryCache
                            .Builder()
                            .maxSizeBytes(maxBytes)
                            .build()
                    }
                }
            }.diskCache {
                DiskCache
                    .Builder()
                    .directory(imageCacheDir)
                    .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            // Disable the default 4096×4096 maxBitmapSize cap. Coil 3.3+ tightened how this cap
            // applies to tall manga / webtoon pages (PR #3259), causing aggressive downsampling
            // before the request's `.size(Pixels(screenWidthPx), Undefined)` constraint is honored.
            // Native (3.1.0) didn't have this behavior, so chapter pages there decoded at the
            // requested width regardless of height. Setting Size.ORIGINAL here removes the
            // image-loader-level cap entirely and lets the per-request size be the only constraint.
            .maxBitmapSize(Size.ORIGINAL)
            .build()
            .also(imageCacheClearer::attach)
    }

    val settingsViewModel: SettingsViewModel = koinViewModel()
    val followSystem by settingsViewModel.followSystem.collectAsState()
    val darkMode by settingsViewModel.darkMode.collectAsState()
    val pureBlack by settingsViewModel.pureBlack.collectAsState()
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = if (followSystem) systemDark else darkMode
    // GAP-THEME-01: app root binds the rework `:ui` design-system [KiraTheme] directly (was the
    // legacy `composeApp` `KiraMangaTheme` wrapper, which is itself a thin alias over this same
    // composable — so the swap is visually inert: KiraColors/kiraTypography()/KiraShapes + the
    // `pureBlack` Color.Black override are byte-for-byte identical, and `LocalSpacing` is now
    // provided at the root for the whole tree. Leaf `:ui` screens that re-wrap in `KiraTheme` stay
    // idempotent — they re-provide the same scheme/spacing, no double-theming artifact.
    // Native parity (MainActivity.onCreate -> KiraMangaTheme { ... MainScreen() }): the theme wraps
    // the Scaffold directly, with NO enclosing full-screen Surface. The previous KMP code added a
    // `Surface(Modifier.fillMaxSize())` whose default container color is `colorScheme.surface`,
    // which differs from the Scaffold's own `containerColor` default of `colorScheme.background`
    // (and from native's window background). Dropping the Surface lets the Scaffold paint the
    // background exactly as native does — the M3 Scaffold already fills the window and supplies its
    // own background container, so no surface layer is lost.
    //
    // INTENTIONALLY DROPPED — native's `Admin.testingMode` root branch (MainActivity.onCreate:
    // `if (Admin.testingMode) ApiTestScreen(api, context, scope) else MainScreen()`). The KMP root
    // unconditionally renders [MainScreen]. `Admin.testingMode` itself was ported (it lives in
    // `:shared` me.manga.kira.admin.Admin and the Settings hub reads/flips it), but the
    // `ApiTestScreen` admin API-test harness was deliberately NOT ported — it is a developer-only
    // network-probe surface (raw Retrofit calls + share-to-file) with no equivalent in the rework
    // `:ui` graph, and porting it would require a new `:ui`/`:shared` screen out of this slice's
    // scope. If the harness is wanted on KMP later, add an `Admin.testingMode` branch here (or a
    // debug-only nav entry) once a ported ApiTestScreen exists.
    // App-language override (GAP-LANG): selecting a language persisted the code, but compose-resources
    // kept resolving the system locale on iOS/Desktop (the per-platform LocaleSwitcher is a no-op
    // there), so the UI never switched language. Provide the chosen language at the root via
    // [LocalAppLocale]; changing that provider invalidates the compose-resources environment so every
    // `stringResource` re-resolves without disposing [MainScreen]. Keeping MainScreen alive is
    // load-bearing: it preserves the NavController and its back stack across a live language change.
    val observeLanguage: ObserveSelectedLanguageUseCase = koinInject()
    // Seed from the same synchronous ObservableSettings cell that backs the Flow. Waiting with a
    // nullable initial value previously rendered a blank, pure-black frame on a dark-mode first
    // launch. The real persisted value is available synchronously, so this keeps locale correctness
    // without delaying construction of the first visible screen.
    val initialLanguage = remember(languageDataStore) { languageDataStore.currentLanguage() }
    val language by remember { observeLanguage() }.collectAsState(initial = initialLanguage)
    // Android shares the host's resolved Configuration, including a live return to system locales.
    // Other targets retain the existing explicit-language policy and live-switch guard.
    val layoutDirection = LocalAppLocale.layoutDirection(language)
    CompositionLocalProvider(
        LocalAppLocale provides language.ifBlank { null },
        LocalLayoutDirection provides layoutDirection,
        // Per-source brand-icon resolver for the Sources screens + Home tab pills. Config-driven
        // (MangaSource decoupling, 2026-07): the stanza's icon.resourceKey resolves through the
        // packaged-drawable SourceIconRegistry (wins), its icon.remoteUrl loads through Coil, and
        // no icon metadata → None (call sites render their deterministic fallback). The registry +
        // config live in :composeApp (out of :ui's reach), so :ui reads this seam without a
        // :ui→:composeApp dependency.
        LocalSourceIconResolver provides { api ->
            val descriptor = koin.get<SourceRegistry>().descriptor(api)
            val packaged = descriptor?.iconResourceKey?.let(SourceIconRegistry::resolve)
            val remoteUrl = descriptor?.iconRemoteUrl
            when {
                packaged != null -> SourceIconResolution.Packaged(packaged)
                remoteUrl != null -> SourceIconResolution.Remote(remoteUrl)
                else -> SourceIconResolution.None
            }
        },
    ) {
        KiraTheme(darkTheme = effectiveDark, pureBlack = pureBlack) {
            SystemBarsEffect(darkTheme = effectiveDark)
            MainScreen(crashDiagnosticsEnabled = crashDiagnosticsEnabled, complaintHost = complaintHost)
        }
    }
}

// The #8 intent-redirection trust gate (`PushDestination.isHostTrustedFor`) lives in
// `navigation/push/PushDeepLinkTrust.kt` (extracted 2026-07 so the gate is unit-testable; it now
// also validates Reader.coverUrl).

internal val LocalOnHomeSearchActiveChanged =
    androidx.compose.runtime.staticCompositionLocalOf<(Boolean) -> Unit> { {} }

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun MainScreen(crashDiagnosticsEnabled: Boolean, complaintHost: ComplaintBackendHostOwner) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    var isHomeSearching by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(currentDestination?.route) {
        if (currentDestination?.route != Screen.Home.route) {
            isHomeSearching = false
        }
    }
    val showBottomBar =
        shouldShowBottomBar(
            currentDestination?.hierarchy?.map { it.route } ?: emptySequence(),
        ) && !isHomeSearching
    // Reader and Details own their bottom insets: reserve safety around their controls/scroll end,
    // not by shortening the whole viewport above the system navigation area.
    val fullBleed = currentDestination?.route?.contains("ChapterImages") == true ||
        currentDestination?.hasRoute<Screen.MangaDetails>() == true ||
        currentDestination?.hasRoute<Screen.MangaDetailsRework>() == true

    // ---- Push-notification deep linking ----
    // A tapped push notification lands a PushDestination in the NotificationRouter (put there by the
    // Android MainActivity or the iOS AppDelegate bridge). Collect it here, navigate once, then consume
    // so an activity recreation (rotation) never replays it. Suppressed while onboarding — a brand-new
    // user finishes the wizard first (a null parse already means "just open the app normally", so
    // nothing to do). Note: FIAM in-app messages are NOT routed here — the SDK displays them itself.
    val notificationRouter: NotificationRouter = koinInject()
    val onboardingPrefs: SharedPrefsHelper = koinInject()
    val sourceActivationRouter: SourceActivationRequestRouter = koinInject()
    val activateSourceAccess: ActivateSourceAccessUseCase = koinInject()
    val setDefaultCatalogEnabled: SetDefaultCatalogEnabledUseCase = koinInject()
    val koin = getKoin()
    val pendingDeepLink by notificationRouter.pending.collectAsState()
    val pendingExternalLink by sourceActivationRouter.pendingLink.collectAsState()

    UiFixtureRouteEffect(navController = navController)

    LaunchedEffect(pendingExternalLink) {
        processExternalLinkRequest(
            pending = pendingExternalLink,
            prefs = onboardingPrefs,
            router = sourceActivationRouter,
            activate = activateSourceAccess,
            setDefaultCatalogEnabled = setDefaultCatalogEnabled,
            navController = navController,
        )
    }

    LaunchedEffect(pendingDeepLink) {
        val pending = pendingDeepLink ?: return@LaunchedEffect
        val destination = pending.destination
        // Read first_launch at event time — NOT a composition snapshot. Onboarding can complete
        // in-session (flipping the flag) while this composable stays composed, so a remembered value
        // would go stale and silently drop every post-onboarding deep link (#3). The pending value is
        // seq-tagged (NotificationRouter), so re-tapping the same destination always restarts this
        // effect instead of being conflated away (#10).
        val onboarding = onboardingPrefs.getBoolean(StorageKeys.FIRST_LAUNCH, true)
        if (!onboarding) {
            // P1-4: await local catalog hydration (Room-cached remote catalog + external repos)
            // before evaluating host trust so cold-start deep links for non-bundled sources are
            // never dropped on frame 0.
            if (!UiFixtureRuntime.isActive) {
                runCatching { koin.get<SourceSelectionBootstrap>().prepareLocal() }
                runCatching {
                    restoreExternalReposAndProject(
                        koin.get<ExternalRepoCatalogManager>(),
                        koin.get<RoomSourceCatalogProjection>(),
                    )
                }
            }
            val configHostTrust = koin.get<ConfigHostTrust>()
            // #8 (intent-redirection guard): MainActivity is an exported launcher, so a co-installed app
            // can start it with crafted extras. Require a manga/chapter deep link's URL to belong to its
            // own source's active HTTPS domain.
            if (destination.isHostTrustedFor(configHostTrust)) {
                // #9: navigate wrapped in runCatching (crash-safe, like safeNavigate — a stray/invalid
                // route can never crash the host) but deliberately WITHOUT safeNavigate's RESUMED
                // debounce. A cold-start tap runs this effect while the start entry may still be
                // STARTED-not-RESUMED; the debounce would then silently drop the nav while consume() below
                // still clears it, losing the deep link on the primary flow.
                runCatching {
                    when (destination) {
                        PushDestination.Home, PushDestination.Updates ->
                            navController.navigate(destination.toScreen()) {
                                popUpTo(Screen.Library) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        else -> navController.navigate(destination.toScreen())
                    }
                }
            }
        }
        notificationRouter.consume()
    }

    // Firebase In-App Messaging campaigns are console-authored and auto-displayed by the SDK on every
    // screen (including the reader) — the app deliberately does not suppress them anywhere.

    // Visible toast surface for platforms with no native toast (iOS/Desktop). The platform
    // ToastShower posts to ToastRelay; Android uses android.widget.Toast and never posts here, so
    // this host stays inert on Android (no double toast).
    val snackbarHostState = remember { SnackbarHostState() }
    val toastScope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        ToastRelay.events.collect { event ->
            // Dismiss the current toast and show the new one on a separate coroutine so the
            // collector keeps draining the relay (showSnackbar suspends for the whole display
            // duration; calling it inline would block the collector and, with the relay's bounded
            // buffer, silently drop a burst). Dismiss-then-show mirrors native Toast "latest wins".
            snackbarHostState.currentSnackbarData?.dismiss()
            toastScope.launch {
                snackbarHostState.showSnackbar(
                    message = event.message,
                    duration = if (event.long) SnackbarDuration.Long else SnackbarDuration.Short,
                )
            }
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = if (showBottomBar) FloatingNavBarSpace else 0.dp),
            )
        },
        // Only consume the bottom system bar inset (home indicator on iOS, nav bar on Android) so
        // the top status-bar inset stays unconsumed and flows down to each screen's Material 3
        // TopAppBar (whose default windowInsets = WindowInsets.statusBars). Without this, the outer
        // Scaffold consumed the top inset and inner TopAppBars rendered under the status bar /
        // Dynamic Island on iOS.
        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Bottom),
    ) { paddingValues ->
        // Redesign 2026-06 — FLOATING bottom nav. The nav is intentionally NOT in the Scaffold
        // `bottomBar` slot: that slot reserves the capsule's full height as dead space above it (the
        // "content eaten by the nav / too much padding" problem). Instead the content fills the whole
        // window and the capsule is overlaid on top, so the feed scrolls edge-to-edge underneath it.
        // Each tab screen adds `LocalBottomBarPadding` to its scroll content's bottom `contentPadding`
        // so the last item still clears the capsule at rest (and stays reachable).
        val systemBottom = paddingValues.calculateBottomPadding()
        val contentPadding = PaddingValues(bottom = if (showBottomBar || fullBleed) 0.dp else systemBottom)
        Box(modifier = Modifier.fillMaxSize().enableTestTagsAsResourceId()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        // Tabs, Reader and Details draw full-height and own their chrome insets.
                        // Other non-tab screens keep
                        // the system-bottom inset. Consume only that applied padding so their own
                        // Scaffolds/bottom bars do not reserve the same system inset a second time.
                        .padding(contentPadding)
                        .consumeWindowInsets(contentPadding),
            ) {
                CompositionLocalProvider(
                    LocalBottomBarPadding provides
                        if (showBottomBar) systemBottom + FloatingNavBarSpace else 0.dp,
                    LocalOnHomeSearchActiveChanged provides { isHomeSearching = it },
                ) {
                    AppNavHost(
                        complaintHost = complaintHost,
                        navController = navController,
                        crashDiagnosticsEnabled = crashDiagnosticsEnabled,
                    )
                }
            }
            if (showBottomBar) {
                BottomNavigationBar(
                    navController = navController,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

@Suppress("LongParameterList")
private suspend fun processExternalLinkRequest(
    pending: PendingExternalLink?,
    prefs: SharedPrefsHelper,
    router: SourceActivationRequestRouter,
    activate: ActivateSourceAccessUseCase,
    setDefaultCatalogEnabled: SetDefaultCatalogEnabledUseCase,
    navController: NavHostController,
) {
    if (pending == null) return
    try {
        when (val action = pending.action) {
            ExternalLinkAction.ActivateDefaultBackend -> {
                handleDefaultBackendActivationLink(
                    prefs = prefs,
                    activate = activate,
                    setDefaultCatalogEnabled = setDefaultCatalogEnabled,
                    navController = navController,
                )
            }
            is ExternalLinkAction.AddExternalRepo -> {
                // NEVER silently install an external repository from a deep link: route to
                // SourcesScreen with `pendingRepoUrl` so the user confirms explicitly.
                runCatching {
                    navController.navigate(
                        Screen.RepoSettings(isFirstOpen = false, pendingRepoUrl = action.repoUrl),
                    ) {
                        launchSingleTop = true
                    }
                }
            }
        }
    } finally {
        router.consume(pending.seq)
    }
}

private suspend fun handleDefaultBackendActivationLink(
    prefs: SharedPrefsHelper,
    activate: ActivateSourceAccessUseCase,
    setDefaultCatalogEnabled: SetDefaultCatalogEnabledUseCase,
    navController: NavHostController,
) {
    val wasOnboarding = prefs.getBoolean(StorageKeys.FIRST_LAUNCH, true)
    setDefaultCatalogEnabled(true)
    val result = activate("kiramanga")
    if (result == SourceActivationResult.INVALID_LINK) return
    val destination = if (wasOnboarding) Screen.Sources else Screen.RepoSettings()
    runCatching {
        navController.navigate(destination) {
            if (wasOnboarding) {
                popUpTo(navController.graph.startDestinationId) { inclusive = true }
            }
            launchSingleTop = true
        }
    }
}

/**
 * Vertical room the floating bottom-nav capsule occupies *above* the system navigation-bar inset
 * (capsule 66.dp + 10.dp top/bottom margins ≈ 76.dp, plus a ~12.dp breathing gap so the last list
 * item doesn't sit flush against the capsule). Added to the system inset to form [LocalBottomBarPadding].
 */
private val FloatingNavBarSpace = 88.dp

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun AppNavHost(
    navController: NavHostController,
    crashDiagnosticsEnabled: Boolean,
    complaintHost: ComplaintBackendHostOwner,
) {
    val complaintSelection by complaintHost.selection.collectAsState()
    val prefs: SharedPrefsHelper = koinInject()

    // Epic H5b (Phase 9.x): the NavHost-scoped `sharedChaptersVm: SharedChaptersViewModel` val
    // (formerly resolved here via `koinViewModel()`) was retired alongside the legacy Home
    // surface. Reader-convergence slice R5 then retired `SharedChaptersViewModel` entirely along
    // with the legacy reader route + UI (its last reachers). The rework Reader doesn't route
    // chapter lists through any shared chapter-list VM. An earlier sibling val (`downloadViewModel:
    // DownloadViewModelv2`) was retired in Phase 9.x.downloadvmv2.retire (Task #439).

    // first_launch flag — read once to choose the graph's root. The onboarding Start Reading flow
    // is responsible for flipping it after Continue, a successful import, or Sources Finish. Key string is
    // verbatim from upstream `MainActivity` / `PrefsDelegate` so existing installs round-trip
    // without migration.
    val firstLaunch = remember { prefs.getBoolean(StorageKeys.FIRST_LAUNCH, true) }
    val rootStart: Screen = if (firstLaunch) Screen.Welcome else Screen.Library

    NavHost(
        navController = navController,
        startDestination = rootStart,
    ) {
        composable<Screen.Welcome> { backStackEntry ->
            WelcomeScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.Theme> { backStackEntry ->
            ThemeSelectionScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.StartReading> { backStackEntry ->
            val args = backStackEntry.toRoute<Screen.StartReading>()
            StartReadingScreenRoute(
                navController = navController,
                onboarding = args.onboarding,
            )
        }

        composable<Screen.Sources> { backStackEntry ->
            SourcesScreenRoute(
                navController = navController,
                complaintHost = complaintHost,
                backStackEntry = backStackEntry,
            )
        }

        // Epic H5a route-swap: the user-facing Home tab now renders the rework Home + Search
        // surface (`:ui/.../home/HomeScreen` + `:ui/.../search/SearchScreen`) via the Koin-bound
        // rework `HomeViewModel` + `SearchViewModel`, observed through `HomeReworkScreenRoute`
        // (overlay-swap on `HomeState.isSearching`; effects → Details/Reader/WebView/Sources). The
        // legacy `HomeScreenRoute` + its 4 `:shared` VMs (Manga/Home/Chapters/RepoSettings) and the
        // `sharedChaptersVm` chapter-list bridge are retired in H5b (the rework Reader doesn't route
        // through `SharedChaptersViewModel`, so the dropped bridge call is a no-op).
        composable<Screen.Home> { backStackEntry ->
            HomeReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Phase 9.x.library.swap (Task #346): user-facing Library route now renders the
        // rework `:ui/.../library/LibraryScreen` via the Koin-bound rework `LibraryViewModel`.
        // The adapter resolves both VMs internally (rework `LibraryViewModel` + the route-host
        // `WhatsNewViewModel` for the first-launch redirect orchestration). Legacy callbacks
        // (downloadViewModel / onOpenRandomClick / onLibraryMangaClick) are gone — random,
        // refresh, and delete are now internal to the rework VM/screen.
        composable<Screen.Library> { backStackEntry ->
            LibraryScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.History> { backStackEntry ->
            HistoryScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.Updates> { backStackEntry ->
            UpdatesScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.MangaDetails> { backStackEntry ->
            // Phase 9.x.mangadetails.swap Slice 4 (ADR-6 / ADR-7): the legacy
            // `Screen.MangaDetails(mangaUrl, api)` route key is bound to the rework adapter via
            // its URL-only sibling host. The 4 legacy caller nav sites (Home, Library, History,
            // Updates) emit the same two-tuple Screen.MangaDetails(...) call as before — only
            // this composable<...> block flipped. The legacy MangaDetailsScreenRoute +
            // MangaDetailsScreen + DetailsContent + HeaderSection + ChapterItem composables were
            // retired in Slice 5a (Phase 9.x.mangadetails.retire); the legacy MangaDerailsViewModel
            // + its Koin binding + the legacy AdultConfirmationDialog/MConfirmationDialog dialogs
            // were retired in Slice 5b. ADR-8: the Screen.MangaDetails route key itself stays in
            // Screen.kt — deleting it would force every caller nav site to rewrite to the
            // full-tuple shape, exactly the work ADR-6 avoided.
            //
            // Chapter-row click navigates to the rework ChapterImages screen via the adapter's
            // onNavigateToReader callback (Slice 4 deliberately drops the legacy
            // sharedChaptersVm.setChaptersToReaderChaptersList call site — the rework Reader doesn't
            // route through sharedChaptersVm). Downloads click routes to Screen.DownloadsRework
            // (intentional UX change documented in Slice 2 ADR-3 / ADR-4); WebView click routes
            // to Screen.WebView (Slice 3 ADR-5).
            MangaDetailsByUrlReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.ChapterImagesFragment> { backStackEntry ->
            // Reader-convergence slice R4 (ADR-8 route-swap): the user-facing
            // Screen.ChapterImagesFragment route key now hosts the REWORK Reader via the
            // by-legacy-args adapter, instead of the legacy `:shared` ChapterImagesScreenRoute.
            // The route key + all 3 caller sites (Home/History/Updates) are unchanged. Slice R5
            // then retired the legacy ChapterImagesScreenRoute file, the legacy reader UI subtree,
            // and the legacy `:shared` SharedChaptersViewModel / ReaderViewModel / HistoryViewModel
            // bindings (all route-orphaned once this adapter took over).
            ChapterImagesByLegacyArgsReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.Setting> { backStackEntry ->
            SettingsRoute(
                navController = navController,
                complaintHost = complaintHost,
                backStackEntry = backStackEntry,
                crashDiagnosticsEnabled = crashDiagnosticsEnabled,
            )
        }

        composable<Screen.SourceCatalogDiagnostics> {
            SourceCatalogDiagnosticsScreenRoute(navController = navController)
        }

        if (crashDiagnosticsEnabled) {
            composable<Screen.CrashDiagnostics> {
                CrashDiagnosticsScreenRoute(navController = navController)
            }
        }

        composable<Screen.WebView> { backStackEntry ->
            WebViewScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.RepoSettings> { backStackEntry ->
            RepoSettingsScreenRoute(
                navController = navController,
                complaintHost = complaintHost,
                backStackEntry = backStackEntry,
            )
        }

        // Architecture-rework Downloads screen (Phase 7.x.downloads.foundation +
        // Phase 7.x.downloads.actions). Coexists with the legacy Screen.DownloadsScreen above —
        // both consume the same upstream DownloadRepository.observeAllDownloads() flow (the
        // rework :data impl is strangler-fig over it), so the list MUST agree across the two
        // routes for the same user data and add/cancel/state-transition events from either route
        // propagate to the other. User-reachable via the rework Settings hub's Downloads row
        // (Phase 7.x.downloads.actions swap — see
        // [me.manga.kira.navigation.routes.SettingsReworkScreenRoute]); the legacy
        // Screen.DownloadsScreen composable above remains bound for parity testing but is no
        // longer surfaced from any user-reachable entry — Phase 9.x route-swap retires it
        // completely once on-device parity is verified. The rework :ui re-adds the legacy's
        // mutation affordances (retry / cancel / delete / cancelRunning) via per-row buttons +
        // intent dispatch + snackbar effect on failure.
        // Bottom bar visibility false to mirror the legacy Downloads screen experience above.
        composable<Screen.DownloadsRework> { backStackEntry ->
            DownloadsReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.Complaint> {
            when (val candidate = complaintHost.candidate(ComplaintBackendEntrypoint.COMPLAINT, complaintSelection)) {
                is AppResult.Success -> {
                    val launcher: IntentLauncher = koinInject()
                    ComplaintBackendDetailRoute(
                        candidate = candidate.value,
                        onBack = { navController.safePopBackStack() },
                        onOpenUrl = { launcher.openUrl(it) },
                    )
                }
                is AppResult.Failure -> ComplaintUnavailableScreen(onBack = { navController.safePopBackStack() })
            }
        }

        composable<Screen.WhatsNewScreen> { backStackEntry ->
            WhatsNewScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        composable<Screen.ComplaintAdmin> {
            when (val candidate = complaintHost.candidate(ComplaintBackendEntrypoint.COMPLAINT_ADMIN, complaintSelection)) {
                is AppResult.Success -> {
                    val launcher: IntentLauncher = koinInject()
                    ComplaintBackendDetailRoute(
                        candidate = candidate.value,
                        onBack = { navController.safePopBackStack() },
                        onOpenUrl = { launcher.openUrl(it) },
                    )
                }
                is AppResult.Failure -> ComplaintUnavailableScreen(onBack = { navController.safePopBackStack() })
            }
        }

        // Phase 8.x — architecture-rework Manga Details route (debug-reachable).
        // Renders `:ui/.../details/DetailsScreen` backed by the rework `DetailsViewModel`
        // from `:presentation`, wired through `detailsReworkModule` (`:composeApp/commonMain/di/`).
        // Not surfaced in any user-facing entry yet — reachable via `navController.navigate(
        // Screen.MangaDetailsRework(...))` from a future developer trigger. The rework Library
        // route still navigates to the legacy `Screen.MangaDetails` for now; the swap to this
        // route lands in a later phase once Reader rework + image loading + parity actions arrive.
        // Bottom bar visibility false to mirror the legacy Details screen experience.
        composable<Screen.MangaDetailsRework> { backStackEntry ->
            MangaDetailsReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Phase 8.x.reader — architecture-rework Reader route (debug-reachable).
        // Renders `:ui/.../reader/ReaderScreen` backed by the rework `ReaderViewModel` from
        // `:presentation`, wired through `readerReworkModule` (`:composeApp/commonMain/di/`).
        // Reachable from the rework Details adapter's `onNavigateToReader` callback
        // (`MangaDetailsReworkScreenRoute`) — chapter taps from the rework Details screen
        // now route here instead of showing a placeholder toast. The legacy Details →
        // legacy Reader path is unchanged. Bottom bar visibility false to mirror the legacy
        // Reader screen experience (full-screen page list).
        composable<Screen.ChapterImagesRework> { backStackEntry ->
            ChapterImagesReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Phase 7.x.statistics — architecture-rework Statistics route (debug-reachable).
        // Renders `:ui/.../statistics/StatisticsScreen` backed by the rework
        // `StatisticsViewModel` from `:presentation`, wired through `statisticsReworkModule`
        // (`:composeApp/commonMain/di/`). Coexists with `Screen.Statistics` (legacy) — both
        // routable simultaneously and consume the SAME legacy `StatisticsRepository` flows
        // under the hood (the rework `:data` impl is strangler-fig over the eight legacy
        // aggregates), so the numbers MUST agree across the two routes for the same user data.
        // Not surfaced in any user-facing entry yet — reachable via `navController.navigate(
        // Screen.StatisticsRework)` from a future developer trigger. Bottom bar visibility
        // false to mirror the legacy Statistics screen experience.
        composable<Screen.StatisticsRework> { backStackEntry ->
            StatisticsReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Backup & restore (feature/backup): file export/import of the library or of a scoped
        // manga selection. Reached from Settings (full-library mode, scopeJson = "") and from
        // the Details top-bar / Library multi-select export actions (scoped mode). Bottom bar
        // hidden like the other Settings sub-screens.
        composable<Screen.BackupRework> { backStackEntry ->
            BackupReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Phase 7.x.theme — architecture-rework Theme picker route.
        // Renders `:ui/.../themepicker/ThemeScreen` backed by the rework `ThemeViewModel` from
        // `:presentation`, wired through `themeReworkModule` (`:composeApp/commonMain/di/`).
        // Coexists with `Screen.Theme` (legacy onboarding step) — both routable simultaneously
        // and consume the SAME `darkMode` + `followSystem` `SharedPreferences` booleans through
        // the legacy `SettingsRepository` facade (the rework `:data` impl is strangler-fig over
        // it), so toggling the theme in EITHER route flips the same two booleans and the change
        // propagates to the other screen via the upstream `darkModeFlow` / `followSystemFlow`
        // re-emit. The legacy `Screen.Theme` route stays bound to the onboarding flow's
        // `ThemeSelectionScreenRoute` (Welcome → Theme → Sources → RepoSettings → Library) with
        // its animated-background overlay + notification-permission grant chrome + `onContinue`
        // wizard advance; the rework slice is a standalone theme-picker surface, NOT part of an
        // onboarding wizard. Surfaced from the rework Settings hub — the Settings → Theme row
        // navigates here (`SettingsDestination.THEME → Screen.ThemeRework`); the adapter wires
        // an `onBack` pop for the screen's TopAppBar back arrow. Bottom bar visibility false to
        // mirror the legacy Theme onboarding step (which also hides the bottom bar).
        composable<Screen.ThemeRework> { backStackEntry ->
            ThemeReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Phase 7.x.about — architecture-rework About route (debug-reachable).
        // Renders `:ui/.../about/AboutScreen` backed by the rework `AboutViewModel` from
        // `:presentation`, wired through `aboutReworkModule` (`:composeApp/commonMain/di/`).
        // Coexists with `Screen.AboutScreen` (legacy `AboutScreenRoute`) — both routable
        // simultaneously and consume the SAME `versionName` + `packageName` from the legacy
        // `:shared` `AppVersionProvider` facade (the rework `:data` impl is strangler-fig over
        // it). The route adapter resolves a legacy `:shared` `IntentLauncher` via Koin and
        // bridges `AboutEffect.OpenPlayStorePage` / `AboutEffect.OpenUrl` emissions to it. The
        // legacy `Screen.AboutScreen` route stays bound to `AboutScreenRoute` with its
        // Whats-new + Source-code + SocialMediaRow surface; the rework slice is a reduced
        // version-and-actions surface (4 rows). Not surfaced in any user-facing entry yet —
        // reachable via `navController.navigate(Screen.AboutRework)` from a future developer
        // trigger. Bottom bar visibility false to mirror the legacy About route (which also
        // hides the bottom bar).
        composable<Screen.AboutRework> { backStackEntry ->
            AboutReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Architecture-rework What's New screen (Phase 7.x.whatsnew foundation).
        // Renders `:ui/.../whatsnew/WhatsNewScreen` backed by the rework `WhatsNewViewModel`
        // from `:presentation`, wired through `whatsNewReworkModule` (`:composeApp/commonMain/
        // di/`). Coexists with `Screen.WhatsNewScreen` (legacy `WhatsNewScreenRoute`) — both
        // routable simultaneously and consume the SAME upstream `WhatsNewRemoteDataSource` +
        // `whats_new_last_shown_*` prefs keys via `SharedPrefsHelper` (the rework `:data` impl
        // is strangler-fig over four `:shared` collaborators). The legacy `Screen.WhatsNew
        // Screen` route stays bound to `WhatsNewScreenRoute` with its HorizontalPager + image/
        // video + fullscreen-viewer surface; the rework foundation slice is a reduced flat-list
        // surface (title + description + optional NEW chip) — image/video/pager/fullscreen all
        // defer to follow-on sub-slices. Not surfaced in any user-facing entry yet — reachable
        // via `navController.navigate(Screen.WhatsNewRework)` from a future developer trigger.
        // Bottom bar visibility false to mirror the legacy WhatsNew screen experience.
        composable<Screen.WhatsNewRework> { backStackEntry ->
            WhatsNewReworkScreenRoute(
                navController = navController,
                backStackEntry = backStackEntry,
            )
        }

        // Architecture-rework Language picker route (Phase 7.x.language). Hosts the rework
        // `LanguageViewModel` from `:presentation`, wired through `languageReworkModule`
        // (`:composeApp/commonMain/di/`). Coexists with `Screen.LanguageScreen` (legacy
        // `LanguageScreenRoute`) — both routable simultaneously and consume the SAME upstream
        // DataStore-backed pref via `SettingsRepository.languageFlow` + `setLanguage(code)`;
        // selecting a language in EITHER route writes the same IETF tag and triggers the same
        // `core.locale.applyApplicationLocale(tag)` side effect, with the other screen
        // reflecting the change reactively through the upstream flow re-emit. The legacy
        // `Screen.LanguageScreen` route stays bound to `LanguageScreenRoute` with its
        // FeedbackDialog-driven "Request a Language" surface (ComplaintViewModel + Snackbar
        // host); the rework foundation slice is a reduced row-list-only picker — the
        // FeedbackDialog/ComplaintViewModel/Snackbar cross-cutting integration defers to the
        // follow-on `Phase 7.x.language.request` sub-slice. Not surfaced in any user-facing
        // entry yet — reachable via `navController.navigate(Screen.LanguageRework)` from a
        // future developer trigger. Bottom bar visibility false to mirror the legacy Language
        // screen experience (line 506 sibling).
        composable<Screen.LanguageRework> { backStackEntry ->
            LanguageReworkScreenRoute(
                navController = navController,
                complaintHost = complaintHost,
                backStackEntry = backStackEntry,
            )
        }

        // Both user aliases borrow the one selected process graph; refusal never resolves legacy VMs.
        composable<Screen.ComplaintRework> {
            when (val candidate = complaintHost.candidate(ComplaintBackendEntrypoint.COMPLAINT_REWORK, complaintSelection)) {
                is AppResult.Success -> {
                    val launcher: IntentLauncher = koinInject()
                    ComplaintBackendDetailRoute(
                        candidate = candidate.value,
                        onBack = { navController.safePopBackStack() },
                        onOpenUrl = { launcher.openUrl(it) },
                    )
                }
                is AppResult.Failure -> ComplaintUnavailableScreen(onBack = { navController.safePopBackStack() })
            }
        }

        // Mobile moderation is refused by dispatch before Admin checks or global/admin VM resolution.
        composable<Screen.ComplaintAdminRework> {
            when (val candidate = complaintHost.candidate(ComplaintBackendEntrypoint.COMPLAINT_ADMIN_REWORK, complaintSelection)) {
                is AppResult.Success -> {
                    val launcher: IntentLauncher = koinInject()
                    ComplaintBackendDetailRoute(
                        candidate = candidate.value,
                        onBack = { navController.safePopBackStack() },
                        onOpenUrl = { launcher.openUrl(it) },
                    )
                }
                is AppResult.Failure -> ComplaintUnavailableScreen(onBack = { navController.safePopBackStack() })
            }
        }
    }
}
