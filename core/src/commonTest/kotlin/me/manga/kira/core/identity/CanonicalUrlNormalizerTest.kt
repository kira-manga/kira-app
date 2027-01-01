package me.manga.kira.core.identity

import kotlin.test.Test
import kotlin.test.assertEquals

class CanonicalUrlNormalizerTest {
    @Test
    fun canonicalizes_base_previous_and_identity_hosts_with_base_path() {
        assertEquals(
            "/series/foo",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://olympustaff.com/series/foo/",
                baseUrl = "https://fareeqx.com",
                previousHosts = listOf("olympustaff.com"),
            ),
        )
        assertEquals(
            "/series/foo",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://fareeqx.com/series/foo",
                baseUrl = "https://fareeqx.com",
                previousHosts = listOf("olympustaff.com"),
            ),
        )
        assertEquals(
            "/series/42",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://appswat.com/v2/api/v1/series/42/",
                baseUrl = "https://appswat.com/v2/api/v1",
                basePath = "/v2/api/v1",
            ),
        )
        assertEquals(
            "/titles/99",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://api.mangak.io/titles/99",
                baseUrl = "https://mangak.io",
                identityHosts = listOf("api.mangak.io"),
            ),
        )
    }

    @Test
    fun sorts_query_params_uppercases_percent_encoding_and_preserves_external_urls() {
        assertEquals(
            "/search?a=1&b=%2Ftest&b=2",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://example.test:443/search/?b=2&a=1&b=%2ftest#frag",
                baseUrl = "https://example.test",
            ),
        )
        assertEquals(
            "abs:https://third-party.example/manga/123",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "https://third-party.example/manga/123",
                baseUrl = "https://example.test",
            ),
        )
        assertEquals(
            "abs:not a url",
            CanonicalUrlNormalizer.canonicalizeUrl(
                rawUrl = "not a url",
                baseUrl = "https://example.test",
            ),
        )
    }

    @Test
    fun materializes_and_resolves_live_urls_across_domain_moves() {
        assertEquals(
            "https://fareeqx2.com/series/foo",
            CanonicalUrlNormalizer.materializeUrl("/series/foo", "https://fareeqx2.com/"),
        )
        assertEquals(
            "https://third-party.example/x",
            CanonicalUrlNormalizer.materializeUrl("abs:https://third-party.example/x", "https://fareeqx2.com"),
        )
        assertEquals(
            "https://fareeqx2.com/series/foo/",
            CanonicalUrlNormalizer.resolveLiveUrl(
                storedUrl = "https://fareeqx.com/series/foo/",
                canonicalKey = "/series/foo",
                effectiveBaseUrl = "https://fareeqx2.com",
                previousHosts = listOf("fareeqx.com", "olympustaff.com"),
            ),
        )
        assertEquals(
            "https://api.mangak.io/titles/99",
            CanonicalUrlNormalizer.resolveLiveUrl(
                storedUrl = "https://api.mangak.io/titles/99",
                canonicalKey = "/titles/99",
                effectiveBaseUrl = "https://mangak.io",
                identityHosts = listOf("api.mangak.io"),
            ),
        )
    }
}
