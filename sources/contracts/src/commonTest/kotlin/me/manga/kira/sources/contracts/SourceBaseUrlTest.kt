package me.manga.kira.sources.contracts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceBaseUrlTest {
    @Test
    fun acceptsHttpOriginsWithPathsAndPorts() {
        assertEquals("example.com", sourceBaseUrlHost("https://Example.COM:8443/api/v1"))
        assertEquals("2001:db8::1", sourceBaseUrlHost("https://[2001:DB8::1]:8443/api"))
        assertTrue(isValidSourceBaseUrl("http://127.0.0.1:8080/source"))
    }

    @Test
    fun rejectsNonNetworkAndCredentialBearingValues() {
        assertNull(sourceBaseUrlHost("about:about"))
        assertNull(sourceBaseUrlHost("javascript:alert(1)"))
        assertNull(sourceBaseUrlHost("https://user:password@example.com"))
        assertNull(sourceBaseUrlHost(" https://example.com"))
        assertNull(sourceBaseUrlHost("https://example.com\\path"))
        assertNull(sourceBaseUrlHost("https://example%2ecom"))
        assertNull(sourceBaseUrlHost("https://[not-an-ipv6]/api"))
        assertNull(sourceBaseUrlHost("https://../api"))
        assertNull(sourceBaseUrlHost("https://foo<bar>/api"))
        assertNull(sourceBaseUrlHost("https://999.999.999.999/api"))
        assertFalse(isValidSourceBaseUrl(""))
    }
}
