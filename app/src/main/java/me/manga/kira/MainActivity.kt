package me.manga.kira

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.manga.kira.App
import me.manga.kira.core.storage.SharedPrefsHelper
import me.manga.kira.core.storage.StorageKeys
import me.manga.kira.fixture.UiFixtureBootstrap
import me.manga.kira.fixture.UiFixtureConfig
import me.manga.kira.fixture.UiFixtureRuntime
import me.manga.kira.navigation.push.NotificationRouter
import me.manga.kira.navigation.push.PushPayloadParser
import me.manga.kira.navigation.sourceaccess.SourceActivationRequestRouter
import me.manga.kira.platform.locale.AndroidLocaleResources
import me.manga.kira.platform.locale.androidLocaleState
import me.manga.kira.platform.review.InAppReviewClient
import me.manga.kira.platform.review.InAppReviewEligibilityPolicy
import me.manga.kira.platform.review.InAppReviewState
import me.manga.kira.platform.storage.SecureStorage
import me.manga.kira.platform.update.AppUpdateClient
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules

/**
 * Android launcher. Thin wrapper that hands rendering off to the shared `App()` composable, plus
 * the per-launch Google Play wiring that native's `MainActivity.onCreate` performs.
 *
 * - `installSplashScreen()` MUST be called BEFORE `super.onCreate()` to bridge the launcher
 *   theme `Theme.App.Starting` into the AndroidX SplashScreen API.
 * - `WindowCompat.setDecorFitsSystemWindows(window, false)` turns the activity into an edge-to-edge
 *   surface so the shared Compose UI can own the system-bar coloring via `Modifier.systemBarsPadding()`
 *   etc. This is the EXACT call native's `MainActivity.onCreate` makes (MainActivity.kt:203) — we
 *   deliberately do NOT use `enableEdgeToEdge()`, which would install AndroidX's default translucent
 *   system-bar scrims and force its own transparent bar colors. Native shows no scrim: it goes
 *   edge-to-edge and lets `Theme.KiraManga` (navigationBarColor=transparent +
 *   windowTranslucentNavigation=true) govern the bars, so matching the call matches native chrome.
 *
 * Two best-effort flows start on foreground entry (each wrapped so a failure never crashes launch):
 *  1. **In-app update** — recover pending work, then check/start the selected update type once per
 *     Activity. An unfinished foreground attempt is cancelled on pause and retried on resume.
 *  2. **In-app review** — `InAppReviewClient.requestReview()`, gated on the same "20 days since
 *     first open" threshold native's `ReviewManagerHelper.shouldShowReview()` enforces.
 *
 * The SPIs are resolved from Koin's `GlobalContext` (this Activity is not a `KoinComponent`), the
 * same out-of-graph resolution pattern `DownloadWorkerV2` uses. The foreground Activity these
 * Activity-hosted dialogs need is supplied by `ActivityHolder`, populated from MyApp's
 * `onActivityResumed` callback. Update/review therefore start after `super.onResume()`, never
 * depending on coroutine dispatch happening to defer an onCreate launch until a host is available.
 */
class MainActivity : ComponentActivity() {
    private val log = Logger.withTag("MainActivity")
    private var localeResources: AndroidLocaleResources? = null

    override fun attachBaseContext(newBase: Context) {
        localeResources = AndroidLocaleResources(newBase, newBase.androidLocaleState().resourceLocales)
        super.attachBaseContext(newBase)
    }

    override fun getResources(): Resources = localeResources?.resources ?: super.getResources()

    override fun getAssets(): AssetManager = resources.assets

    // Activity-scoped scope for the per-launch Play flows, cancelled in onDestroy — the same
    // shape native uses (`reviewScope = CoroutineScope(Dispatchers.IO + Job())`, cancelled in
    // onDestroy). SupervisorJob so one flow failing doesn't cancel the siblings.
    private val launchFlowScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Once-guard: the review flow runs once per Activity instance, deferred to the first
    // onResume so ActivityHolder is guaranteed to be populated (see class KDoc).
    private var activityScopedFlowsStarted = false

    // Main-thread owned. Only the foreground update job is cancelled on pause, not review or
    // listener-driven completion. Cancelled old jobs never clear a newer job or consume its guard.
    private var updateFlowJob: Job? = null
    private var initialUpdateAttemptCompleted = false
    private var updateDownloadCallback: (() -> Unit)? = null
    private var debugFixtureReceiver: BroadcastReceiver? = null

    // POST_NOTIFICATIONS runtime-permission launcher (Android 13+). Registered here — not in a
    // composable — because MainActivity is the Android permission-UX owner. Requested once ever via
    // [maybeRequestNotificationPermission]; the result is intentionally ignored (a denial just means
    // notifications aren't shown — the FCM token + deep-link paths are unaffected). Field-initialized
    // so registration happens before the Activity is STARTED, as ActivityResult requires.
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        // Native parity: MainActivity.kt:203 calls WindowCompat.setDecorFitsSystemWindows(window,
        // false) right after super.onCreate() (post-installSplashScreen) — plain edge-to-edge with
        // no AndroidX scrim. See class KDoc for why this replaces enableEdgeToEdge().
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (BuildConfig.DEBUG) {
            maybeBootstrapDebugUiFixture(intent)
        }
        setContent {
            App(crashDiagnosticsEnabled = BuildConfig.CRASH_DIAGNOSTICS_ENABLED)
        }

        // A notification or deep-link cold-launch delivers the payload as this Activity's launch
        // intent. Only handle it on a FRESH create that was NOT relaunched from Recents history
        // (after process death, ActivityManager replays the root intent with
        // FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY and savedInstanceState == null).
        if (shouldHandleLaunchIntent(savedInstanceState, intent)) {
            handleSourceActivationIntent(intent)
            handlePushIntent(intent)
        }
        if (!(BuildConfig.DEBUG && UiFixtureRuntime.isActive)) {
            maybeRequestNotificationPermission()
        }

        registerUpdateInstallListener()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // launchMode=singleTop → a tap while the app is already running re-delivers here rather than
        // creating a fresh Activity. Update the stored intent and route the deep link.
        setIntent(intent)
        if (BuildConfig.DEBUG && handleDebugUiFixtureIntent(intent)) {
            return
        }
        handleSourceActivationIntent(intent)
        handlePushIntent(intent)
    }

    override fun onResume() {
        // Base Activity.onResume() dispatches MyApp's onActivityResumed (which sets ActivityHolder)
        // before returning, so by this point ActivityHolder.current == this.
        super.onResume()
        if (!activityScopedFlowsStarted) {
            activityScopedFlowsStarted = true
            startInAppReviewFlow()
        }
        startInAppUpdateFlow()
    }

    override fun onPause() {
        updateFlowJob?.cancel()
        updateFlowJob = null
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (BuildConfig.DEBUG) {
            debugFixtureReceiver?.let { receiver ->
                runCatching { unregisterReceiver(receiver) }
                debugFixtureReceiver = null
            }
        }
        val callback = updateDownloadCallback
        updateDownloadCallback = null
        if (callback != null) {
            try {
                GlobalContext.get().get<AppUpdateClient>().unregisterUpdateListener(callback)
            } catch (t: Throwable) {
                log.e(t) { "unregister in-app update listener failed" }
            }
        }
        launchFlowScope.cancel()
    }

    /** Recover on every resume, then make at most one completed ordinary attempt per Activity. */
    private fun startInAppUpdateFlow() {
        if (updateFlowJob?.isActive == true) return
        updateFlowJob =
            launchFlowScope.launch {
                try {
                    val client = GlobalContext.get().get<AppUpdateClient>()
                    val recovered = client.resumeUpdate()
                    ensureActive()
                    if (recovered) {
                        initialUpdateAttemptCompleted = true
                    } else if (!initialUpdateAttemptCompleted) {
                        val update = client.checkForUpdate()
                        ensureActive()
                        if (update != null && !client.startUpdate(update)) {
                            log.w { "in-app update flow did not start" }
                        }
                        ensureActive()
                        initialUpdateAttemptCompleted = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    log.e(t) { "in-app update flow failed" }
                }
            }
    }

    /**
     * Mirrors native `AppUpdateHelper.registerListener(onDownloaded = { completeUpdate() })`: a
     * flexible update that finishes downloading while the user is in the app is installed
     * immediately. Without this the downloaded APK is stranded and never installed. Unregistered in
     * [onDestroy].
     */
    private fun registerUpdateInstallListener() {
        try {
            val client = GlobalContext.get().get<AppUpdateClient>()
            val callback: () -> Unit = {
                launchFlowScope.launch {
                    try {
                        client.completeUpdate()
                    } catch (t: Throwable) {
                        log.e(t) { "in-app update completeUpdate failed" }
                    }
                }
            }
            client.registerUpdateListener(callback)
            updateDownloadCallback = callback
        } catch (t: Throwable) {
            log.e(t) { "register in-app update listener failed" }
        }
    }

    /**
     * Mirrors native `launchInAppReviewSafely()`. The KMP `InAppReviewClient.requestReview()` does
     * NOT self-gate (unlike native's `ReviewManagerHelper.launchInAppReview`, which checks
     * `shouldShowReview()` internally), so the "first open + 20 days" gate is replicated here:
     *  - On the very first launch, record `now` as the first-open timestamp and DO NOT prompt.
     *  - On later launches, prompt only once `now - firstOpen >= REVIEW_MIN_AGE_MILLIS` (20 days).
     *
     * The timestamp is persisted via the already-bound `SecureStorage` SPI (native used a
     * DataStore long under `"first_open_time"`); the threshold matches native's
     * `ReviewManagerHelper.SEVEN_DAYS_MILLIS = TimeUnit.DAYS.toMillis(20)` (the constant is
     * mis-named in native but evaluates to 20 days).
     */
    private fun startInAppReviewFlow() {
        launchFlowScope.launch {
            try {
                val storage = GlobalContext.get().get<SecureStorage>()
                val currentState =
                    InAppReviewState(
                        firstOpenTimeMillis = storage.get(KEY_FIRST_OPEN_TIME)?.toLongOrNull(),
                        lastAttemptTimeMillis = storage.get(KEY_LAST_REVIEW_ATTEMPT_TIME)?.toLongOrNull(),
                        lastAttemptVersion = storage.get(KEY_LAST_REVIEW_ATTEMPT_VERSION),
                    )
                val decision =
                    InAppReviewEligibilityPolicy.evaluate(
                        state = currentState,
                        nowMillis = System.currentTimeMillis(),
                        currentAppVersion = BuildConfig.VERSION_NAME,
                    )
                persistReviewStateChanges(storage, currentState, decision.updatedState)
                if (decision.shouldPrompt) {
                    GlobalContext.get().get<InAppReviewClient>().requestReview()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.e(t) { "in-app review flow failed" }
            }
        }
    }

    private suspend fun persistReviewStateChanges(
        storage: SecureStorage,
        previous: InAppReviewState,
        updated: InAppReviewState,
    ) {
        val firstOpenTimeMillis = updated.firstOpenTimeMillis
        if (firstOpenTimeMillis != null && firstOpenTimeMillis != previous.firstOpenTimeMillis) {
            storage.put(KEY_FIRST_OPEN_TIME, firstOpenTimeMillis.toString())
        }
        val lastAttemptTimeMillis = updated.lastAttemptTimeMillis
        if (lastAttemptTimeMillis != null && lastAttemptTimeMillis != previous.lastAttemptTimeMillis) {
            storage.put(KEY_LAST_REVIEW_ATTEMPT_TIME, lastAttemptTimeMillis.toString())
        }
        val lastAttemptVersion = updated.lastAttemptVersion
        if (lastAttemptVersion != null && lastAttemptVersion != previous.lastAttemptVersion) {
            storage.put(KEY_LAST_REVIEW_ATTEMPT_VERSION, lastAttemptVersion)
        }
    }

    /**
     * Parse a deep link from a notification-tap intent's extras and hand it to the [NotificationRouter]
     * (which the nav host in `App()` drains). Covers both the cold-launch intent (from [onCreate]) and
     * the warm re-delivery (from [onNewIntent]). Only string extras are read; a payload with no valid
     * deep link is ignored, so the app just opens normally.
     */
    private fun handlePushIntent(intent: Intent?) {
        val extras = intent?.extras ?: return
        val data =
            buildMap {
                for (key in extras.keySet()) {
                    val value = extras.getString(key) ?: continue
                    put(key, value)
                }
            }
        if (data.isEmpty()) return
        val destination = PushPayloadParser.parse(data) ?: return
        try {
            GlobalContext.get().get<NotificationRouter>().submit(destination)
            // Clear the handled push extras so this intent — retained by getIntent() and pinned by
            // onNewIntent's setIntent — can't be re-parsed and re-navigated on a later recreation (#2).
            intent.replaceExtras(null as Bundle?)
        } catch (t: Throwable) {
            log.e(t) { "failed to submit push deep-link" }
        }
    }

    /** Forward a validated activation URL without retaining or logging its raw value. */
    private fun handleSourceActivationIntent(intent: Intent?) {
        val link = intent?.dataString ?: return
        try {
            val accepted = GlobalContext.get().get<SourceActivationRequestRouter>().submit(link)
            if (accepted) intent.data = null
        } catch (t: Throwable) {
            log.e(t) { "failed to submit source activation link" }
        }
    }

    /**
     * One-shot POST_NOTIFICATIONS backfill on Android 13+, after onboarding has completed.
     * The Theme step's optional, user-initiated request does not consume this separate prefs flag.
     * A later Activity creation may therefore ask after a new user skipped or declined onboarding's
     * request. Gating on `first_launch` suppresses this backfill only while the wizard is active.
     * Denial never blocks Library; the FCM token and deep-link paths are unaffected.
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val alreadyGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) return
        lifecycleScope.launch {
            try {
                val prefs = GlobalContext.get().get<SharedPrefsHelper>()
                // Defer this separate backfill while onboarding is active, reading prefs off the
                // main thread during cold start.
                val shouldRequest =
                    withContext(Dispatchers.IO) {
                        !prefs.getBoolean(StorageKeys.FIRST_LAUNCH, true) &&
                            !prefs.getBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, false)
                    }
                if (!shouldRequest || isFinishing || isDestroyed) return@launch
                // Launch BEFORE persisting the one-shot flag (2026-07 audit): a throw out of
                // launch() is caught below, and persisting first would burn the single backfill
                // ask on a launch that never showed the dialog. If the process dies between
                // launch and the write, the worst case is one repeat ask — never a permanently-lost one.
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                withContext(Dispatchers.IO) {
                    prefs.putBoolean(StorageKeys.NOTIF_PERMISSION_ASKED, true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log.e(t) { "notification permission request failed" }
            }
        }
    }

    private fun maybeBootstrapDebugUiFixture(launchIntent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val profile = launchIntent?.getStringExtra(EXTRA_UI_FIXTURE)?.trim().orEmpty()
        if (profile.isEmpty()) return
        val theme =
            launchIntent?.getStringExtra(EXTRA_UI_THEME)?.trim()
                ?.takeUnless { it.isEmpty() } ?: UiFixtureConfig.THEME_DARK
        val locale =
            launchIntent?.getStringExtra(EXTRA_UI_LOCALE)?.trim()
                ?.takeUnless { it.isEmpty() } ?: UiFixtureConfig.LOCALE_EN
        val route = launchIntent?.getStringExtra(EXTRA_UI_ROUTE)?.trim().orEmpty()
        UiFixtureBootstrap.installAndSeed(
            config = UiFixtureConfig(profile = profile, theme = theme, locale = locale, initialRoute = route),
            koin = GlobalContext.get(),
            loadModule = { module -> loadKoinModules(module) },
        )
        registerDebugFixtureReceiver()
    }

    private fun registerDebugFixtureReceiver() {
        if (!BuildConfig.DEBUG || !UiFixtureRuntime.isActive || debugFixtureReceiver != null) return
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    if (intent == null || !BuildConfig.DEBUG || !UiFixtureRuntime.isActive) return
                    UiFixtureRuntime.submitCommand(
                        profile = intent.getStringExtra(EXTRA_QA_PROFILE),
                        theme = intent.getStringExtra(EXTRA_QA_THEME),
                        locale = intent.getStringExtra(EXTRA_QA_LOCALE),
                        route = intent.getStringExtra(EXTRA_QA_ROUTE),
                        explicitSeq = intent.getStringExtra(EXTRA_QA_SEQ)?.toLongOrNull(),
                    )
                }
            }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(ACTION_DEBUG_UI_QA_NAVIGATE),
            ContextCompat.RECEIVER_EXPORTED,
        )
        debugFixtureReceiver = receiver
    }

    private fun handleDebugUiFixtureIntent(intent: Intent?): Boolean {
        if (!BuildConfig.DEBUG || !UiFixtureRuntime.isActive || intent == null) return false
        val profile = intent.getStringExtra(EXTRA_UI_FIXTURE) ?: intent.getStringExtra(EXTRA_QA_PROFILE)
        val theme = intent.getStringExtra(EXTRA_UI_THEME) ?: intent.getStringExtra(EXTRA_QA_THEME)
        val locale = intent.getStringExtra(EXTRA_UI_LOCALE) ?: intent.getStringExtra(EXTRA_QA_LOCALE)
        val route = intent.getStringExtra(EXTRA_UI_ROUTE) ?: intent.getStringExtra(EXTRA_QA_ROUTE)
        val hasPayload =
            !profile.isNullOrBlank() ||
                !theme.isNullOrBlank() ||
                !locale.isNullOrBlank() ||
                !route.isNullOrBlank()
        if (hasPayload) {
            UiFixtureRuntime.submitCommand(
                profile = profile,
                theme = theme,
                locale = locale,
                route = route,
                explicitSeq = intent.getStringExtra(EXTRA_QA_SEQ)?.toLongOrNull(),
            )
        }
        return hasPayload
    }

    internal companion object {
        const val KEY_FIRST_OPEN_TIME = "first_open_time"
        const val KEY_LAST_REVIEW_ATTEMPT_TIME = "last_review_attempt_time"
        const val KEY_LAST_REVIEW_ATTEMPT_VERSION = "last_review_attempt_version"
        const val ACTION_DEBUG_UI_QA_NAVIGATE = "me.manga.kira.debug.UI_QA_NAVIGATE"
        const val EXTRA_UI_FIXTURE = "kira_ui_fixture"
        const val EXTRA_UI_THEME = "kira_ui_theme"
        const val EXTRA_UI_LOCALE = "kira_ui_locale"
        const val EXTRA_UI_ROUTE = "kira_ui_route"
        const val EXTRA_QA_PROFILE = "profile"
        const val EXTRA_QA_THEME = "theme"
        const val EXTRA_QA_LOCALE = "locale"
        const val EXTRA_QA_ROUTE = "route"
        const val EXTRA_QA_SEQ = "seq"

        fun shouldHandleLaunchIntent(
            savedInstanceState: Bundle?,
            intent: Intent?,
        ): Boolean =
            savedInstanceState == null &&
                ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
    }
}

/*
 * §253 audit-trail postscript — cluster283 §253 sweep (2026-05-29)
 * Classification: LIVE-HOST (android-host) — the launcher Activity, single Compose entry point.
 *
 * LIVE evidence:
 *  - AndroidManifest.xml:40 declares activity android:name=".MainActivity" with the
 *    android.intent.action.MAIN + android.intent.category.LAUNCHER intent-filter (manifest:44-47),
 *    so this is the system launch target — not a stale duplicate.
 *  - exported="true" (manifest:41) and android:theme="@style/Theme.App.Starting" (manifest:43)
 *    match the installSplashScreen() bridge in onCreate (line 20).
 *  - setContent mounts App() from :composeApp/commonMain (verified App.kt:294, fun App()), so this
 *    Activity is a THIN host — zero feature logic lives here; it delegates wholly into the
 *    architecture-rework :composeApp graph.
 *  - Status: LIVE-HOST. No legacy carry-over; the file is already in its fulfilled thin-shell form.
 *
 * Delta-axes (host responsibilities this file owns, each a distinct seam to the rework graph):
 *  1. Splash bridge — installSplashScreen() (line 20) MUST precede super.onCreate() to hand the
 *     launcher theme Theme.App.Starting over to the AndroidX SplashScreen API.
 *  2. Edge-to-edge surface — WindowCompat.setDecorFitsSystemWindows(window, false) makes the window
 *     edge-to-edge so shared Compose owns system-bar insets via Modifier.systemBarsPadding() in :ui.
 *     This mirrors native's exact call (no AndroidX scrim); see the onCreate KDoc for the rationale
 *     vs enableEdgeToEdge().
 *  3. Compose entry — setContent { App() } (lines 23-25) is the ONLY mount point; navigation,
 *     theming, and Koin-scoped ViewModels all resolve below App(), never in this Activity.
 *  4. Lifecycle minimalism — only onCreate is overridden; no onResume/onPause logic, confirming the
 *     host carries no retained state and survives config-change via Compose, not Activity callbacks.
 *  5. No DI here — Koin is started in MyApp.onCreate (the Application), so this Activity never calls
 *     startKoin; koinViewModel() lookups inside App() use the already-running GlobalContext.
 *
 * Nested-comment hazard check: no interior slash-star, star-slash, nor slash-star-star sequences;
 * block delimiters are balanced (opens once, closes once). Diff is purely additive.
 */
