package me.manga.kira.data.remote.ktor.cache

import io.ktor.client.plugins.cache.storage.CachedResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.util.date.GMTDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HttpCachePolicySetCookieTest {
    private val policy = HttpCachePolicy()
    private val nowMillis = 1_000_000L

    @Test
    fun rejectsResponsesContainingSetCookieHeader() {
        val withCookie =
            sampleResponse(
                Headers.build {
                    append(HttpHeaders.ContentType, "application/json")
                    append(HttpHeaders.CacheControl, "max-age=600")
                    append(HttpHeaders.SetCookie, "session=secret; HttpOnly; Secure")
                },
            )
        assertFalse(policy.accepts(withCookie, nowMillis))

        val withoutCookie =
            sampleResponse(
                Headers.build {
                    append(HttpHeaders.ContentType, "application/json")
                    append(HttpHeaders.CacheControl, "max-age=600")
                },
            )
        assertTrue(policy.accepts(withoutCookie, nowMillis))
    }

    private fun sampleResponse(headers: Headers): CachedResponseData =
        CachedResponseData(
            url = Url("https://example.org/api/catalog.json"),
            statusCode = HttpStatusCode.OK,
            requestTime = GMTDate(nowMillis - 1_000L),
            responseTime = GMTDate(nowMillis),
            version = HttpProtocolVersion.HTTP_1_1,
            expires = GMTDate(nowMillis + 600_000L),
            headers = headers,
            varyKeys = emptyMap(),
            body = "{}".encodeToByteArray(),
        )
}
