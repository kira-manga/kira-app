package me.manga.kira.core.webview

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [COOKIE_ISOLATION_TEST_SDK])
class AndroidWebViewCookieIsolationTest {
    @Test
    fun ancestorCookieDomainsIncludesEveryMultiLabelParentDomain() {
        assertEquals(
            listOf("a.www.example.com", "www.example.com", "example.com"),
            ancestorCookieDomains("A.WWW.Example.com."),
        )
        assertEquals(listOf("example.com"), ancestorCookieDomains("example.com"))
    }

    @Test
    fun siblingOriginUrlsCoversApexAndWwwCounterparts() {
        assertEquals(
            listOf(
                "https://example.com/manga/1",
                "https://example.com/",
                "https://www.example.com/",
            ),
            siblingOriginUrls("https://example.com/manga/1"),
        )
        assertEquals(
            listOf(
                "https://www.example.com/chapter/2",
                "https://www.example.com/",
                "https://example.com/",
            ),
            siblingOriginUrls("https://www.example.com/chapter/2"),
        )
    }

    @Test
    fun filterNewlyEarnedCookiesDropsUnchangedBaselineAndKeepsFreshClearance() {
        val baseline = mapOf("cf_clearance" to "official-token", "session" to "official-sess")
        assertNull(filterNewlyEarnedCookies("cf_clearance=official-token; session=official-sess", baseline))
        assertEquals(
            "cf_clearance=ext-fresh; __cf_bm=ext-bm",
            filterNewlyEarnedCookies(
                "cf_clearance=ext-fresh; session=official-sess; __cf_bm=ext-bm",
                baseline,
            ),
        )
    }
}

private const val COOKIE_ISOLATION_TEST_SDK = 35
