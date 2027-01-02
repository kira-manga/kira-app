package me.manga.kira.core.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceRequestHeaderSanitizerTest {
    private val hostTrust =
        SourceHostTrust { api, host ->
            api == "source-a" &&
                SourceRequestHeaderSanitizer.isHostOwned(
                    host,
                    listOf("source-a.example", "cdn.source-a.net"),
                )
        }

    @Test
    fun extractsHostFromHttpAndHttpsUrlsAndRejectsNonNetworkInputs() {
        assertEquals(
            "cdn.source-a.net",
            SourceRequestHeaderSanitizer.extractHost("https://CDN.Source-A.Net/page/1.jpg"),
        )
        assertEquals(
            "source-a.example",
            SourceRequestHeaderSanitizer.extractHost("http://user:pass@source-a.example:8080/x?a=1#b"),
        )
        assertEquals("[::1]", SourceRequestHeaderSanitizer.extractHost("https://[::1]:8443/page.png"))
        assertNull(SourceRequestHeaderSanitizer.extractHost("file:///data/user/0/image_0.png"))
        assertNull(SourceRequestHeaderSanitizer.extractHost("/local/path/image_0.png"))
        assertNull(SourceRequestHeaderSanitizer.extractHost("javascript:alert(1)"))
        assertNull(SourceRequestHeaderSanitizer.extractHost(""))
    }

    @Test
    fun preservesSensitiveHeadersForTrustedHostsAndSubdomains() {
        val headers =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "Authorization" to "Bearer tok",
                "Proxy-Authorization" to "Basic abc",
                "Referer" to "https://source-a.example/",
                "User-Agent" to "KiraTest/1.0",
            )
        val result =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-a",
                url = "https://img.cdn.source-a.net/ch1/01.webp",
                headers = headers,
                hostTrust = hostTrust,
            )
        assertEquals(headers, result)
    }

    @Test
    fun stripsSensitiveHeadersCaseInsensitivelyForForeignHostsAndUnknownApis() {
        val headers =
            mapOf(
                "cookie" to "cf_clearance=secret",
                "AUTHORIZATION" to "Bearer tok",
                "Proxy-Authorization" to "Basic abc",
                "Referer" to "https://source-a.example/",
                "User-Agent" to "KiraTest/1.0",
            )
        val expectedSafe =
            mapOf(
                "User-Agent" to "KiraTest/1.0",
            )

        assertEquals(
            expectedSafe,
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-a",
                url = "https://evil.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            ),
        )
        assertEquals(
            expectedSafe,
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-a",
                url = "https://notsource-a.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            ),
        )
        assertEquals(
            expectedSafe,
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = null,
                url = "https://source-a.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            ),
        )
        assertEquals(
            expectedSafe,
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "",
                url = "https://source-a.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            ),
        )
        assertEquals(
            expectedSafe,
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-b",
                url = "https://source-a.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            ),
        )
    }

    @Test
    fun identifiesSensitiveHeadersCaseInsensitively() {
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("Cookie"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("cookie"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("Authorization"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("PROXY-AUTHORIZATION"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Api-Key"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("api-key"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Auth-Token"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Custom-Token"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Client-Secret"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-User-Password"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("ApiKey"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Auth"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Session-Id"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("Cookie2"))
        assertTrue(SourceRequestHeaderSanitizer.isSensitiveHeader("X-Credential-Id"))
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("Referer"))
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("User-Agent"))
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("Accept"))
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("Accept-Language"))
    }

    @Test
    fun tierBHostStripsSensitiveAndCustomHeadersAndKeepsOriginOnlyReferer() {
        val twoTierTrust =
            object : SourceHostTrust {
                override fun ownsHost(
                    api: String,
                    host: String,
                ): Boolean = api == "source-a" && host.endsWith("cdn-a.example")

                override fun allowsSensitiveHeaders(
                    api: String,
                    url: String,
                ): Boolean = api == "source-a" && url.startsWith("https://source-a.example/")

                override fun allowsPublicTransportHeaders(
                    api: String,
                    url: String,
                ): Boolean = api == "source-a" && url.startsWith("https://img.cdn-a.example/")
            }
        val headers =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "X-Api-Key" to "secret-key",
                "X-Session-Token" to "tok",
                "X-Custom-Debug" to "drop-on-tier-b",
                "Referer" to "https://source-a.example/private/manga/42?x=1",
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
                "Accept-Language" to "en-US",
            )
        val result =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-a",
                url = "https://img.cdn-a.example/ch1/01.webp",
                headers = headers,
                hostTrust = twoTierTrust,
            )
        assertEquals(
            mapOf(
                "Referer" to "https://source-a.example/",
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
                "Accept-Language" to "en-US",
            ),
            result,
        )
    }

    @Test
    fun untrustedHostReceivesStrictSubsetOfTierBWithNoRefererOrCustomHeaders() {
        val headers =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "X-Session-Id" to "sess-1",
                "X-Client-Id" to "client-1",
                "X-Custom-Header" to "custom",
                "ApiKey" to "key-1",
                "X-Auth" to "auth-1",
                "Cookie2" to "c2",
                "Referer" to "https://source-a.example/private/manga/42?x=1",
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
                "Accept-Language" to "en-US",
            )
        val result =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = "source-a",
                url = "https://evil.example/page.jpg",
                headers = headers,
                hostTrust = hostTrust,
            )
        assertEquals(
            mapOf(
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
                "Accept-Language" to "en-US",
            ),
            result,
        )
    }

    @Test
    fun legacySanitizeRoutesUntrustedHostsThroughOriginOnlyRefererAndStripsCustomHeaders() {
        val headers =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "X-Custom-Id" to "leak-me",
                "Referer" to "https://source-a.example/private/ch1?secret=1",
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
            )
        val untrusted =
            SourceRequestHeaderSanitizer.sanitize(
                url = "https://cdn.other.example/img.webp",
                headers = headers,
                isTrustedHost = { false },
            )
        assertEquals(
            mapOf(
                "Referer" to "https://source-a.example/",
                "User-Agent" to "KiraTest/1.0",
                "Accept" to "image/webp",
            ),
            untrusted,
        )
    }
}
