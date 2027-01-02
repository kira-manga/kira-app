@file:Suppress("MatchingDeclarationName")

package me.manga.kira.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import me.manga.kira.ui.generated.resources.onboarding_error_invalid_manifest
import me.manga.kira.ui.generated.resources.onboarding_error_invalid_url
import me.manga.kira.ui.generated.resources.onboarding_error_no_valid_sources
import me.manga.kira.ui.generated.resources.onboarding_error_payload_too_large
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
    val invalidRepoUrl: String = sourcePolicyBlocked,
    val unsupportedRepoSchema: String = sourcePolicyBlocked,
    val repoPayloadTooLarge: String = sourcePolicyBlocked,
    val emptyRepository: String = sourcePolicyBlocked,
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
@Suppress("LongMethod")
fun rememberAppErrorMessageResolver(): (AppError) -> String {
    val network = stringResource(Res.string.error_network)
    val noConnectivity = stringResource(Res.string.error_network_no_connectivity)
    val timeout = stringResource(Res.string.error_network_timeout)
    val badRequest = stringResource(Res.string.error_network_bad_request)
    val unauthorized = stringResource(Res.string.error_network_unauthorized)
    val forbidden = stringResource(Res.string.error_network_forbidden)
    val notFound = stringResource(Res.string.error_network_not_found)
    val requestTimeout = stringResource(Res.string.error_network_request_timeout)
    val rateLimited = stringResource(Res.string.error_network_rate_limited)
    val server = stringResource(Res.string.error_network_server)
    val badGateway = stringResource(Res.string.error_network_bad_gateway)
    val serviceUnavailable = stringResource(Res.string.error_network_service_unavailable)
    val gatewayTimeout = stringResource(Res.string.error_network_gateway_timeout)
    val cloudflareOrigin = stringResource(Res.string.error_network_cloudflare_origin)
    val cloudflareChallenge = stringResource(Res.string.error_network_cloudflare_challenge)
    val storage = stringResource(Res.string.error_storage)
    val validation = stringResource(Res.string.error_validation)
    val sourceUnavailable = stringResource(Res.string.error_source_unavailable)
    val noEnabledSources = stringResource(Res.string.error_source_none_enabled)
    val emptyChapter = stringResource(Res.string.error_source_empty_chapter)
    val parseFailed = stringResource(Res.string.error_source_parse_failed)
    val sourcePolicyBlocked = stringResource(Res.string.error_source_policy_blocked)
    val invalidRepoUrl = stringResource(Res.string.onboarding_error_invalid_url)
    val unsupportedRepoSchema = stringResource(Res.string.onboarding_error_invalid_manifest)
    val repoPayloadTooLarge = stringResource(Res.string.onboarding_error_payload_too_large)
    val emptyRepository = stringResource(Res.string.onboarding_error_no_valid_sources)
    val auth = stringResource(Res.string.error_auth)
    val platform = stringResource(Res.string.error_platform)
    val cancelled = stringResource(Res.string.library_cancelled)
    val unexpected = stringResource(Res.string.error_occurred)

    val strings =
        remember(
            network,
            noConnectivity,
            timeout,
            badRequest,
            unauthorized,
            forbidden,
            notFound,
            requestTimeout,
            rateLimited,
            server,
            badGateway,
            serviceUnavailable,
            gatewayTimeout,
            cloudflareOrigin,
            cloudflareChallenge,
            storage,
            validation,
            sourceUnavailable,
            noEnabledSources,
            emptyChapter,
            parseFailed,
            sourcePolicyBlocked,
            invalidRepoUrl,
            unsupportedRepoSchema,
            repoPayloadTooLarge,
            emptyRepository,
            auth,
            platform,
            cancelled,
            unexpected,
        ) {
            AppErrorStrings(
                network = network,
                noConnectivity = noConnectivity,
                timeout = timeout,
                badRequest = badRequest,
                unauthorized = unauthorized,
                forbidden = forbidden,
                notFound = notFound,
                requestTimeout = requestTimeout,
                rateLimited = rateLimited,
                server = server,
                badGateway = badGateway,
                serviceUnavailable = serviceUnavailable,
                gatewayTimeout = gatewayTimeout,
                cloudflareOrigin = cloudflareOrigin,
                cloudflareChallenge = cloudflareChallenge,
                storage = storage,
                validation = validation,
                sourceUnavailable = sourceUnavailable,
                noEnabledSources = noEnabledSources,
                emptyChapter = emptyChapter,
                parseFailed = parseFailed,
                sourcePolicyBlocked = sourcePolicyBlocked,
                invalidRepoUrl = invalidRepoUrl,
                unsupportedRepoSchema = unsupportedRepoSchema,
                repoPayloadTooLarge = repoPayloadTooLarge,
                emptyRepository = emptyRepository,
                auth = auth,
                platform = platform,
                cancelled = cancelled,
                unexpected = unexpected,
            )
        }
    return remember(strings) { { error -> resolveAppErrorMessage(error, strings) } }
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
        is AppError.SourcePolicy -> resolveSourcePolicyErrorMessage(error, strings)
        is AppError.Auth -> strings.auth
        is AppError.Platform -> strings.platform
        is AppError.Cancelled -> strings.cancelled
        is AppError.Unexpected -> strings.unexpected
    }

private fun resolveSourcePolicyErrorMessage(
    error: AppError.SourcePolicy,
    strings: AppErrorStrings,
): String =
    when (error) {
        is AppError.SourcePolicy.InvalidRepoUrl -> strings.invalidRepoUrl
        is AppError.SourcePolicy.UnsupportedSchema -> strings.unsupportedRepoSchema
        is AppError.SourcePolicy.PayloadTooLarge -> strings.repoPayloadTooLarge
        is AppError.SourcePolicy.EmptyRepository -> strings.emptyRepository
        is AppError.SourcePolicy.UndeclaredHost,
        is AppError.SourcePolicy.NonRootBaseUrl,
        is AppError.SourcePolicy.AliasConflict,
        -> strings.sourcePolicyBlocked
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
