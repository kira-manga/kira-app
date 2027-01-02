@file:Suppress("MagicNumber")

package me.manga.kira.ui.common

import me.manga.kira.core.error.AppError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class AppErrorMessageResolverTest {
    private val strings =
        AppErrorStrings(
            network = "Network error",
            noConnectivity = "No internet connection",
            timeout = "Request timed out",
            badRequest = "Bad request",
            unauthorized = "Unauthorized",
            forbidden = "Forbidden",
            notFound = "Not found",
            requestTimeout = "Request timeout",
            rateLimited = "Too many requests",
            server = "Internal server error",
            badGateway = "Bad gateway",
            serviceUnavailable = "Service unavailable",
            gatewayTimeout = "Gateway timeout",
            cloudflareOrigin = "Cloudflare origin error",
            cloudflareChallenge = "Security verification required",
            storage = "Storage error",
            validation = "Invalid input",
            sourceUnavailable = "This source is currently unavailable",
            noEnabledSources = "No sources enabled",
            emptyChapter = "This chapter has no pages",
            parseFailed = "Couldn't read content from source",
            sourcePolicyBlocked = "Blocked by source security policy",
            invalidRepoUrl = "Enter a valid HTTPS JSON repository URL.",
            unsupportedRepoSchema = "This URL does not contain a valid kira-source-engine JSON repository.",
            repoPayloadTooLarge = "Repository file exceeds the maximum allowed size.",
            emptyRepository = "No valid compatible sources were found in this repository.",
            auth = "Authentication error",
            platform = "Unsupported on this device",
            cancelled = "Cancelled",
            unexpected = "Something went wrong",
        )

    @Test
    fun sourceUnavailableNeverMapsToInvalidInput() {
        val message = resolveAppErrorMessage(AppError.Validation.SourceUnavailable("Team X"), strings)
        assertEquals(strings.sourceUnavailable, message)
        assertNotEquals(strings.validation, message)
    }

    @Test
    fun sourcePolicyErrorsNeverMapToStorageError() {
        val policyErrors =
            listOf(
                AppError.SourcePolicy.UndeclaredHost("evil.example"),
                AppError.SourcePolicy.NonRootBaseUrl("https://site.test/sub"),
                AppError.SourcePolicy.AliasConflict("teamx"),
            )
        policyErrors.forEach { error ->
            val message = resolveAppErrorMessage(error, strings)
            assertEquals(strings.sourcePolicyBlocked, message)
            assertNotEquals(strings.storage, message)
        }
        assertEquals(
            strings.invalidRepoUrl,
            resolveAppErrorMessage(AppError.SourcePolicy.InvalidRepoUrl("http://bad"), strings),
        )
        assertEquals(
            strings.unsupportedRepoSchema,
            resolveAppErrorMessage(AppError.SourcePolicy.UnsupportedSchema("v99"), strings),
        )
        assertEquals(
            strings.repoPayloadTooLarge,
            resolveAppErrorMessage(AppError.SourcePolicy.PayloadTooLarge(1_048_576L), strings),
        )
        assertEquals(
            strings.emptyRepository,
            resolveAppErrorMessage(AppError.SourcePolicy.EmptyRepository("https://example.org/empty.json"), strings),
        )
    }

    @Test
    fun distinctMessagesFor429Cloudflare52xChallengeEmptyChapterAndParseFailed() {
        assertEquals(strings.rateLimited, resolveAppErrorMessage(AppError.Network.RateLimited(60L), strings))
        assertEquals(strings.rateLimited, resolveAppErrorMessage(AppError.Network.Http(429), strings))
        assertEquals(
            strings.cloudflareChallenge,
            resolveAppErrorMessage(AppError.Network.CloudflareChallenge(403), strings),
        )
        for (code in 520..524) {
            assertEquals(strings.cloudflareOrigin, resolveAppErrorMessage(AppError.Network.Http(code), strings))
        }
        assertEquals(strings.emptyChapter, resolveAppErrorMessage(AppError.Source.EmptyChapter(), strings))
        assertEquals(
            strings.parseFailed,
            resolveAppErrorMessage(AppError.Source.ParseFailed("missing selector"), strings),
        )
        assertEquals(strings.noEnabledSources, resolveAppErrorMessage(AppError.Validation.NoEnabledSources(), strings))
    }

    @Test
    fun allStandardNetworkAndCategoryVariantsMapCleanly() {
        assertEquals(strings.noConnectivity, resolveAppErrorMessage(AppError.Network.NoConnectivity(), strings))
        assertEquals(strings.timeout, resolveAppErrorMessage(AppError.Network.Timeout(), strings))
        assertEquals(strings.network, resolveAppErrorMessage(AppError.Network.Serialization(), strings))
        assertEquals(strings.badRequest, resolveAppErrorMessage(AppError.Network.Http(400), strings))
        assertEquals(strings.unauthorized, resolveAppErrorMessage(AppError.Network.Http(401), strings))
        assertEquals(strings.forbidden, resolveAppErrorMessage(AppError.Network.Http(403), strings))
        assertEquals(strings.notFound, resolveAppErrorMessage(AppError.Network.Http(404), strings))
        assertEquals(strings.requestTimeout, resolveAppErrorMessage(AppError.Network.Http(408), strings))
        assertEquals(strings.server, resolveAppErrorMessage(AppError.Network.Http(500), strings))
        assertEquals(strings.badGateway, resolveAppErrorMessage(AppError.Network.Http(502), strings))
        assertEquals(strings.serviceUnavailable, resolveAppErrorMessage(AppError.Network.Http(503), strings))
        assertEquals(strings.gatewayTimeout, resolveAppErrorMessage(AppError.Network.Http(504), strings))
        assertEquals(strings.storage, resolveAppErrorMessage(AppError.Storage.Io(), strings))
        assertEquals(strings.validation, resolveAppErrorMessage(AppError.Validation.Required("url"), strings))
        assertEquals(strings.auth, resolveAppErrorMessage(AppError.Auth.Forbidden(), strings))
        assertEquals(strings.platform, resolveAppErrorMessage(AppError.Platform.FeatureUnavailable("wv"), strings))
        assertEquals(strings.cancelled, resolveAppErrorMessage(AppError.Cancelled(), strings))
        assertEquals(strings.unexpected, resolveAppErrorMessage(AppError.Unexpected("boom"), strings))
    }

    @Test
    fun pageLoadThrowableClassifierDetectsHttp403And429And52xAndTransportErrors() {
        assertIs<AppError.Network.CloudflareChallenge>(
            classifyPageLoadThrowable(RuntimeException("HTTP 403 Forbidden")),
        )
        assertIs<AppError.Network.RateLimited>(
            classifyPageLoadThrowable(RuntimeException("HTTP 429 Too Many Requests")),
        )
        val cfOrigin = assertIs<AppError.Network.Http>(classifyPageLoadThrowable(RuntimeException("HTTP 522")))
        assertEquals(522, cfOrigin.statusCode)
        assertIs<AppError.Network.Timeout>(classifyPageLoadThrowable(RuntimeException("Socket timed out")))
        assertIs<AppError.Network.NoConnectivity>(
            classifyPageLoadThrowable(RuntimeException("Unable to resolve host")),
        )
    }
}
