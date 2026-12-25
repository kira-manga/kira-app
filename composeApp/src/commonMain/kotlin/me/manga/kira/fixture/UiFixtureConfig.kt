package me.manga.kira.fixture

import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Debug-only offline UI-test launch configuration.
 *
 * Never constructed or activated in release builds; populated exclusively by debug-only host
 * entrypoints (`MainActivity` gated on `BuildConfig.DEBUG`, `iOSApp` gated on `#if DEBUG` and
 * `Platform.isDebugBinary`) when explicit UI-test launch arguments are supplied.
 */
data class UiFixtureConfig(
    val profile: String,
    val theme: String = THEME_DARK,
    val locale: String = LOCALE_EN,
    val initialRoute: String = "",
) {
    companion object {
        const val PROFILE_FULL_CATALOG = "full_catalog"
        const val PROFILE_ONBOARDING = "onboarding"
        const val PROFILE_LOCKED = "locked"
        const val PROFILE_EMPTY = "empty"

        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"
        const val THEME_PURE_BLACK = "pure_black"

        const val LOCALE_EN = "en"
        const val LOCALE_AR = "ar"

        const val ROUTE_WELCOME = "welcome"
        const val ROUTE_THEME_ONBOARDING = "theme_onboarding"
        const val ROUTE_START_READING = "start_reading"
        const val ROUTE_SOURCES_ONBOARDING = "sources_onboarding"
        const val ROUTE_LIBRARY = "library"
        const val ROUTE_UPDATES = "updates"
        const val ROUTE_HOME = "home"
        const val ROUTE_HISTORY = "history"
        const val ROUTE_SETTINGS = "settings"
        const val ROUTE_DETAILS = "details"
        const val ROUTE_DETAILS_ADULT = "details_adult"
        const val ROUTE_DETAILS_ERROR = "details_error"
        const val ROUTE_READER_WEBTOON = "reader_webtoon"
        const val ROUTE_READER_PAGED = "reader_paged"
        const val ROUTE_DOWNLOADS = "downloads"
        const val ROUTE_STATISTICS = "statistics"
        const val ROUTE_BACKUP = "backup"
        const val ROUTE_THEME = "theme"
        const val ROUTE_LANGUAGE = "language"
        const val ROUTE_ABOUT = "about"
        const val ROUTE_WHATS_NEW = "whats_new"
        const val ROUTE_REPO_SETTINGS = "repo_settings"
        const val ROUTE_SOURCE_DIAGNOSTICS = "source_diagnostics"
        const val ROUTE_COMPLAINT_UNAVAILABLE = "complaint_unavailable"
        const val ROUTE_WEBVIEW = "webview"
    }
}

/** Seq-tagged runtime QA navigation / profile / theme / locale command. */
data class UiFixtureCommand(
    val seq: Long,
    val profile: String? = null,
    val theme: String? = null,
    val locale: String? = null,
    val route: String? = null,
)

/**
 * Process-scoped state for the debug-only UI fixture harness.
 *
 * Remains permanently inactive (`isActive == false`) unless explicitly activated from a debug host
 * launch with fixture arguments.
 */
object UiFixtureRuntime {
    const val FIXTURE_WEBVIEW_URL: String = "https://fixture-en.kira.invalid/offline-webview"

    const val FIXTURE_WEBVIEW_HTML: String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Kira Offline Source Preview</title>" +
            "<style>body{margin:0;padding:24px;font-family:-apple-system,Roboto,sans-serif;" +
            "background:#14161c;color:#f4f5f7}h1{font-size:20px;margin:0 0 8px;color:#ff5b6e}" +
            ".card{background:#1e222b;border:1px solid #2e3442;border-radius:14px;padding:16px;" +
            "margin-top:16px}.badge{display:inline-block;padding:4px 10px;border-radius:999px;" +
            "background:#ff5b6e;color:#fff;font-size:12px;font-weight:700}</style></head><body>" +
            "<span class=\"badge\">OFFLINE FIXTURE</span>" +
            "<h1>Kira Source WebView</h1>" +
            "<p>Deterministic offline HTML fixture for visual QA verification.</p>" +
            "<div class=\"card\"><strong>Source:</strong> Kira Fixture EN<br>" +
            "<strong>Status:</strong> Ready &amp; Sandboxed</div></body></html>"

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var activeConfig: UiFixtureConfig? = null
        private set

    @Volatile
    var activeLocale: String = UiFixtureConfig.LOCALE_EN

    @Volatile
    var lastAckSeq: Long = 0L
        private set

    private var nextSeq: Long = 1L
    private val mutableCommand = MutableStateFlow<UiFixtureCommand?>(null)
    val pendingCommand: StateFlow<UiFixtureCommand?> = mutableCommand.asStateFlow()

    private val mutableAckSeq = MutableStateFlow(0L)
    val ackSeq: StateFlow<Long> = mutableAckSeq.asStateFlow()

    fun activate(config: UiFixtureConfig) {
        isActive = true
        activeConfig = config
        activeLocale = config.locale
    }

    fun submitCommand(
        profile: String? = null,
        theme: String? = null,
        locale: String? = null,
        route: String? = null,
        explicitSeq: Long? = null,
    ): Long {
        if (!isActive) return 0L
        val seq = explicitSeq ?: nextSeq++
        if (seq >= nextSeq) {
            nextSeq = seq + 1L
        }
        mutableCommand.value =
            UiFixtureCommand(
                seq = seq,
                profile = profile?.takeIf { it.isNotBlank() },
                theme = theme?.takeIf { it.isNotBlank() },
                locale = locale?.takeIf { it.isNotBlank() },
                route = route?.takeIf { it.isNotBlank() },
            )
        return seq
    }

    fun consumeCommand(seq: Long) {
        if (mutableCommand.value?.seq == seq) {
            mutableCommand.value = null
        }
        lastAckSeq = seq
        mutableAckSeq.value = seq
    }
}
