package me.manga.kira.data.mapper

import me.manga.kira.core.error.AppError
import me.manga.kira.core.error.TransportErrorMessages
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.domain.model.home.SiteState
import me.manga.kira.domain.model.home.SourceTab
import me.manga.kira.domain.model.sources.SourceOrigin
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.isValidSourceBaseUrl
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.sources.contracts.model.SourceTrustTier

/**
 * Mappers for the Home + Search slice (Epic H2).
 *
 * Legacy scraper DTO mappers (`LegacyMangaItem`, `LegacyChapterItem`, `LegacyPopularManga`,
 * `LegacyState.Error`) were retired alongside `:sources:legacy`. Only the live catalog/tab
 * and throwable classification mappers remain.
 */
internal fun SourcesEntity.toSourceTab(descriptor: RuntimeSourceDescriptor): SourceTab =
    SourceTab(
        api = name,
        language = descriptor.language,
        iconKey = name,
        siteState = descriptor.toSiteState(),
        // A legacy/user-editable Room row may contain a stale non-network value (observed:
        // `about:about`). It must not override the validated active descriptor or reach WKWebView.
        baseUrl = baseUrl.takeIf(::isValidSourceBaseUrl) ?: descriptor.baseUrl,
        displayName = descriptor.displayName,
        origin =
            if (descriptor.trustTier == SourceTrustTier.EXTERNAL_UNSIGNED && !descriptor.repoId.isNullOrBlank()) {
                SourceOrigin.CustomRepo(descriptor.repoId.orEmpty())
            } else {
                SourceOrigin.BuiltInKira
            },
        repoDisplayName = descriptor.repoName,
    )

/** Accepted descriptors are validated; an unknown operational state must still fail closed. */
internal fun RuntimeSourceDescriptor.toSiteState(): SiteState =
    SiteState.entries
        .firstOrNull { it.name == siteState }
        ?: SiteState.STOPPED

/**
 * Map the persisted [SourceState] enum -> the domain [SiteState] enum.
 */
internal fun SourceState.toSiteState(): SiteState =
    when (this) {
        SourceState.WORKING -> SiteState.WORKING
        SourceState.UNDER_MAINTENANCE -> SiteState.UNDER_MAINTENANCE
        SourceState.STOPPED -> SiteState.STOPPED
        SourceState.ADULT_18_PLUS -> SiteState.ADULT_18_PLUS
    }

/**
 * Map a non-cancellation [Throwable] thrown during source resolution/fetch to a classified
 * [AppError], preserving Cloudflare challenge surfacing as HTTP 403 so the UI can open the
 * WebView solver.
 */
internal fun classifyHomeThrowable(t: Throwable): AppError {
    val raw = (t.message ?: "").lowercase()
    return when {
        isChallengeMessage(raw) -> AppError.Network.Http(statusCode = HTTP_FORBIDDEN)
        TransportErrorMessages.isConnectivityMessage(raw) -> AppError.Network.NoConnectivity(cause = t)
        TransportErrorMessages.isTimeoutMessage(raw) -> AppError.Network.Timeout(cause = t)
        else -> AppError.Unexpected(message = t.message ?: t::class.simpleName.orEmpty(), cause = t)
    }
}

private fun isChallengeMessage(raw: String): Boolean =
    raw.containsAny(
        "cloudflare",
        "just a moment",
        "checking your browser",
        "attention required",
        "cf-ray",
        "cf_chl",
        "ddos-guard",
        "ddos guard",
        "403 forbidden",
        "access denied",
    )

private fun String.containsAny(vararg needles: String): Boolean = needles.any { this.contains(it) }

private const val HTTP_FORBIDDEN = 403
