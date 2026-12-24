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
                "Referer" to "https://source-a.example/",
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
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("Referer"))
        assertFalse(SourceRequestHeaderSanitizer.isSensitiveHeader("User-Agent"))
    }
}
