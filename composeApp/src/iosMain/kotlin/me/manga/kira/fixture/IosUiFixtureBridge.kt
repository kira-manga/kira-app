package me.manga.kira.fixture

import io.ktor.http.Url
import org.koin.core.context.loadKoinModules
import org.koin.mp.KoinPlatform
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform

/**
 * Swift-facing bridge for the debug-only offline UI fixture harness.
 *
 * Every entrypoint fails closed unless `Platform.isDebugBinary` is `true` so release/TestFlight
 * builds can never activate fixture data or debug navigation links.
 */
@OptIn(ExperimentalNativeApi::class)
fun bootstrapDebugUiFixtureIfRequested(
    profile: String?,
    theme: String?,
    locale: String?,
    initialRoute: String?,
): Boolean {
    val normalizedProfile = profile?.trim().orEmpty()
    if (!Platform.isDebugBinary || normalizedProfile.isEmpty()) return false
    val config =
        UiFixtureConfig(
            profile = normalizedProfile,
            theme = theme?.trim().takeUnless { it.isNullOrEmpty() } ?: UiFixtureConfig.THEME_DARK,
            locale = locale?.trim().takeUnless { it.isNullOrEmpty() } ?: UiFixtureConfig.LOCALE_EN,
            initialRoute = initialRoute?.trim().orEmpty(),
        )
    UiFixtureBootstrap.installAndSeed(
        config = config,
        koin = KoinPlatform.getKoin(),
        loadModule = { module -> loadKoinModules(module) },
    )
    return true
}

@OptIn(ExperimentalNativeApi::class)
fun onDebugUiFixtureUrl(url: String): Boolean {
    val parsed =
        if (Platform.isDebugBinary && UiFixtureRuntime.isActive) {
            runCatching { Url(url) }.getOrNull()?.takeIf {
                it.protocol.name.equals("kiramanga", ignoreCase = true) &&
                    it.host.equals("debug-qa", ignoreCase = true)
            }
        } else {
            null
        } ?: return false
    val params = parsed.parameters
    UiFixtureRuntime.submitCommand(
        profile = params["profile"],
        theme = params["theme"],
        locale = params["locale"],
        route = params["route"],
        explicitSeq = params["seq"]?.toLongOrNull(),
    )
    return true
}

@OptIn(ExperimentalNativeApi::class)
fun submitDebugUiFixtureCommand(
    profile: String?,
    theme: String?,
    locale: String?,
    route: String?,
    seq: Long,
): Long {
    if (!Platform.isDebugBinary || !UiFixtureRuntime.isActive) return 0L
    return UiFixtureRuntime.submitCommand(
        profile = profile,
        theme = theme,
        locale = locale,
        route = route,
        explicitSeq = seq.takeIf { it > 0L },
    )
}

@OptIn(ExperimentalNativeApi::class)
fun isDebugUiFixtureActive(): Boolean = Platform.isDebugBinary && UiFixtureRuntime.isActive

@OptIn(ExperimentalNativeApi::class)
fun lastDebugUiFixtureAckSeq(): Long =
    if (Platform.isDebugBinary && UiFixtureRuntime.isActive) {
        UiFixtureRuntime.lastAckSeq
    } else {
        0L
    }
