@file:Suppress("MatchingDeclarationName")

package me.manga.kira.ui.common

import androidx.compose.runtime.Composable
import me.manga.kira.core.error.AppError
import me.manga.kira.core.error.TransportErrorMessages
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.error_auth
import me.manga.kira.ui.generated.resources.error_network
import me.manga.kira.ui.generated.resources.error_network_bad_gateway
import me.manga.kira.ui.generated.resources.error_network_bad_request
import me.manga.kira.ui.generated.resources.error_network_cloudflare_challenge
import me.manga.kira.ui.generated.resources.error_network_cloudflare_origin
import me.manga.kira.ui.generated.resources.error_network_forbidden
import me.manga.kira.ui.generated.resources.error_network_gateway_timeout
import me.manga.kira.ui.generated.resources.error_network_no_connectivity
import me.manga.kira.ui.generated.resources.error_network_not_found
import me.manga.kira.ui.generated.resources.error_network_rate_limited
import me.manga.kira.ui.generated.resources.error_network_request_timeout
import me.manga.kira.ui.generated.resources.error_network_server
import me.manga.kira.ui.generated.resources.error_network_service_unavailable
import me.manga.kira.ui.generated.resources.error_network_timeout
import me.manga.kira.ui.generated.resources.error_network_unauthorized
import me.manga.kira.ui.generated.resources.error_occurred
import me.manga.kira.ui.generated.resources.error_platform
import me.manga.kira.ui.generated.resources.error_source_empty_chapter
import me.manga.kira.ui.generated.resources.error_source_none_enabled
import me.manga.kira.ui.generated.resources.error_source_parse_failed
import me.manga.kira.ui.generated.resources.error_source_policy_blocked
import me.manga.kira.ui.generated.resources.error_source_unavailable
import me.manga.kira.ui.generated.resources.error_storage
import me.manga.kira.ui.generated.resources.error_validation
import me.manga.kira.ui.generated.resources.library_cancelled
import org.jetbrains.compose.resources.stringResource

/**
 * Resolved localized strings for mapping every [AppError] variant to user-facing copy.
 * Kept as a pure value holder so unit tests can assert every mapping deterministically without
 * spinning up a Compose composition.
 */
data class AppErrorStrings(
    val network: String,
    val noConnectivity: String,
    val timeout: String,
    val badRequest: String,
    val unauthorized: String,
    val forbidden: String,
    val notFound: String,
    val requestTimeout: String,
    val rateLimited: String,
    val server: String,
    val badGateway: String,
    val serviceUnavailable: String,
    val gatewayTimeout: String,
    val cloudflareOrigin: String,
    val cloudflareChallenge: String,
    val storage: String,
    val validation: String,
    val sourceUnavailable: String,
    val noEnabledSources: String,
    val emptyChapter: String,
    val parseFailed: String,
    val sourcePolicyBlocked: String,
    val auth: String,
    val platform: String,
    val cancelled: String,
    val unexpected: String,
)

/**
 * Single shared composable error message resolver replacing the per-screen duplicated mappers
 * across Reader, Details, Home, Library, and Search (and bridged to iOS NativeReader).
 */
@Composable
fun rememberAppErrorMessageResolver(): (AppError) -> String {
    val strings =
        AppErrorStrings(
            network = stringResource(Res.string.error_network),
            noConnectivity = stringResource(Res.string.error_network_no_connectivity),
            timeout = stringResource(Res.string.error_network_timeout),
            badRequest = stringResource(Res.string.error_network_bad_request),
            unauthorized = stringResource(Res.string.error_network_unauthorized),
            forbidden = stringResource(Res.string.error_network_forbidden),
            notFound = stringResource(Res.string.error_network_not_found),
            requestTimeout = stringResource(Res.string.error_network_request_timeout),
            rateLimited = stringResource(Res.string.error_network_rate_limited),
            server = stringResource(Res.string.error_network_server),
            badGateway = stringResource(Res.string.error_network_bad_gateway),
            serviceUnavailable = stringResource(Res.string.error_network_service_unavailable),
            gatewayTimeout = stringResource(Res.string.error_network_gateway_timeout),
            cloudflareOrigin = stringResource(Res.string.error_network_cloudflare_origin),
            cloudflareChallenge = stringResource(Res.string.error_network_cloudflare_challenge),
            storage = stringResource(Res.string.error_storage),
            validation = stringResource(Res.string.error_validation),
            sourceUnavailable = stringResource(Res.string.error_source_unavailable),
            noEnabledSources = stringResource(Res.string.error_source_none_enabled),
            emptyChapter = stringResource(Res.string.error_source_empty_chapter),
            parseFailed = stringResource(Res.string.error_source_parse_failed),
            sourcePolicyBlocked = stringResource(Res.string.error_source_policy_blocked),
            auth = stringResource(Res.string.error_auth),
            platform = stringResource(Res.string.error_platform),
            cancelled = stringResource(Res.string.library_cancelled),
            unexpected = stringResource(Res.string.error_occurred),
        )
    return { error -> resolveAppErrorMessage(error, strings) }
}

/** Pure exhaustive mapper from [AppError] to distinct, actionable user-facing copy. */
fun resolveAppErrorMessage(
    error: AppError,
    strings: AppErrorStrings,
): String =
    when (error) {
        is AppError.Network -> resolveNetworkErrorMessage(error, strings)
        is AppError.Storage -> strings.storage
        is AppError.Validation -> resolveValidationErrorMessage(error, strings)
        is AppError.Source -> resolveSourceErrorMessage(error, strings)
        is AppError.SourcePolicy -> strings.sourcePolicyBlocked
        is AppError.Auth -> strings.auth
        is AppError.Platform -> strings.platform
        is AppError.Cancelled -> strings.cancelled
        is AppError.Unexpected -> strings.unexpected
    }

private fun resolveNetworkErrorMessage(
    error: AppError.Network,
    strings: AppErrorStrings,
): String =
    when (error) {
        is AppError.Network.NoConnectivity -> strings.noConnectivity
        is AppError.Network.Timeout -> strings.timeout
        is AppError.Network.CloudflareChallenge -> strings.cloudflareChallenge
        is AppError.Network.RateLimited -> strings.rateLimited
        is AppError.Network.Serialization -> strings.network
        is AppError.Network.Http -> resolveHttpStatusMessage(error.statusCode, strings)
    }

@Suppress("MagicNumber", "CyclomaticComplexMethod")
private fun resolveHttpStatusMessage(
    statusCode: Int,
    strings: AppErrorStrings,
): String =
    when (statusCode) {
        400 -> strings.badRequest
        401 -> strings.unauthorized
        403 -> strings.forbidden
        404 -> strings.notFound
        408 -> strings.requestTimeout
        429 -> strings.rateLimited
        500 -> strings.server
        502 -> strings.badGateway
        503 -> strings.serviceUnavailable
        504 -> strings.gatewayTimeout
        in 520..524 -> strings.cloudflareOrigin
        else -> strings.network
    }

private fun resolveValidationErrorMessage(
    error: AppError.Validation,
    strings: AppErrorStrings,
): String =
    when (error) {
        is AppError.Validation.SourceUnavailable -> strings.sourceUnavailable
        is AppError.Validation.NoEnabledSources -> strings.noEnabledSources
        is AppError.Validation.Required,
        is AppError.Validation.OutOfRange,
        is AppError.Validation.Format,
        -> strings.validation
    }

private fun resolveSourceErrorMessage(
    error: AppError.Source,
    strings: AppErrorStrings,
): String =
    when (error) {
        is AppError.Source.EmptyChapter -> strings.emptyChapter
        is AppError.Source.ParseFailed -> strings.parseFailed
    }

/**
 * Classifies a Coil image-load [Throwable] (e.g. `HttpException` or network failure) into a typed
 * [AppError] so per-page reader errors surface actionable failure copy instead of a generic label.
 */
@Suppress("MagicNumber")
internal fun classifyPageLoadThrowable(throwable: Throwable?): AppError? {
    if (throwable == null) return null
    val raw = generateSequence(throwable) { it.cause }.mapNotNull { it.message }.joinToString(" ").lowercase()
    val statusCode = extractHttpStatusCode(raw)
    return when {
        statusCode == 403 -> AppError.Network.CloudflareChallenge(403, throwable)
        statusCode == 429 -> AppError.Network.RateLimited(cause = throwable)
        statusCode != null -> AppError.Network.Http(statusCode, throwable)
        TransportErrorMessages.isConnectivityMessage(raw) -> AppError.Network.NoConnectivity(throwable)
        TransportErrorMessages.isTimeoutMessage(raw) -> AppError.Network.Timeout(throwable)
        else -> null
    }
}

private const val HTTP_ERROR_MIN = 400
private const val HTTP_ERROR_MAX = 599
private val HTTP_STATUS_REGEX = Regex("""\bhttp\s+(\d{3})\b""")

private fun extractHttpStatusCode(raw: String): Int? =
    HTTP_STATUS_REGEX
        .find(raw)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
        ?.takeIf { it in HTTP_ERROR_MIN..HTTP_ERROR_MAX }
