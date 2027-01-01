package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies [ConfigHostTrust] revision-keyed memoization and the Phase 1 Two-Tier Header Split:
 * - Tier A (sensitive headers: Cookie, Authorization, Proxy-Authorization, X-Api-Key, Api-Key,
 *   X-Auth-Token, *token*, *secret*, *password*) -> exact-origin ONLY (`baseUrl`, HTTPS `imageBase`,
 *   explicit exact `trustedHosts`). NEVER `previousHosts`, `previousImageHosts`,
 *   `trustedDomainSuffixes`, subdomains, or HTTP downgrades.
 * - Tier B (public transport: User-Agent, origin-only Referer, Accept, Accept-Language) ->
 *   Tier A origins + dot-bounded HTTPS `trustedDomainSuffixes` + `www.`/apex.
 */
class ConfigHostTrustTest {
    private class MutableUpdateManager(
        initial: SourceConfigDocument,
    ) : SourceUpdateManager {
        private val docs = MutableStateFlow(initial)
        private val _state =
            MutableStateFlow<UpdateState>(UpdateState.Active(initial.revision, UpdateState.Origin.BUNDLED))
        override val state: StateFlow<UpdateState> = _state.asStateFlow()
        override val acceptedDocument: StateFlow<SourceConfigDocument> = docs.asStateFlow()
        var activeReads = 0
            private set

        override fun activeDocument(): SourceConfigDocument {
            activeReads++
            return docs.value
        }

        override suspend fun refresh(): AppResult<SourceConfigDocument> = AppResult.Success(docs.value)

        fun update(document: SourceConfigDocument) {
            docs.value = document
            _state.value = UpdateState.Active(document.revision, UpdateState.Origin.REMOTE)
        }
    }

    private val initialDoc =
        SourceConfigDocument(
            schemaVersion = 1,
            revision = 1L,
            sources =
                listOf(
                    SourceConfig(
                        api = "Azora",
                        language = "(AR)",
                        baseUrl = "https://azoramoon.com",
                        imageBase = "https://img.azora.net",
                        engine = "generic",
                        previousHosts = listOf("azoramoon.co"),
                        previousImageHosts = listOf("oldimg.azora.net"),
                        trustedHosts = listOf("cdn.azora-images.net"),
                        trustedDomainSuffixes = listOf("azora-cdn.org"),
                    ),
                    SourceConfig(
                        api = "Other",
                        language = "en",
                        baseUrl = "https://other.test",
                        engine = "legacy",
                    ),
                ),
        )

    private val manager = MutableUpdateManager(initialDoc)
    private val trust = ConfigHostTrust(manager)

    @Test
    fun every_declared_host_family_is_owned() {
        assertTrue(trust.ownsHost("Azora", "azoramoon.com"))
        assertTrue(trust.ownsHost("Azora", "img.azora.net"))
        assertTrue(trust.ownsHost("Azora", "azoramoon.co"))
        assertTrue(trust.ownsHost("Azora", "oldimg.azora.net"))
        assertTrue(trust.ownsHost("Azora", "cdn.azora-images.net"))
        assertFalse(trust.ownsHost("Other", "other.test"))
    }

    @Test
    fun tier_a_sensitive_headers_allowed_only_on_exact_origins_never_previous_suffixes_or_subdomains() {
        assertTrue(trust.allowsSensitiveHeaders("Azora", "https://azoramoon.com/manga/1"))
        assertTrue(trust.allowsSensitiveHeaders("Azora", "https://img.azora.net/cover.jpg"))
        assertTrue(trust.allowsSensitiveHeaders("Azora", "https://cdn.azora-images.net/p1.webp"))

        assertFalse(trust.allowsSensitiveHeaders("Azora", "http://azoramoon.com/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://azoramoon.com:8443/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://cdn.azora-images.net:8443/p1.webp"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://sub.azoramoon.com/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://www.azoramoon.com/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://azoramoon.co/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://oldimg.azora.net/cover.jpg"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://edge.azora-cdn.org/page.jpg"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://evil.example/page.jpg"))
    }

    @Test
    fun tier_b_public_transport_headers_allowed_on_suffixes_and_www_apex_with_origin_only_referer() {
        assertTrue(trust.allowsPublicTransportHeaders("Azora", "https://edge.azora-cdn.org/page.jpg"))
        assertTrue(trust.allowsPublicTransportHeaders("Azora", "https://azora-cdn.org/page.jpg"))
        assertTrue(trust.allowsPublicTransportHeaders("Azora", "https://www.azoramoon.com/page.jpg"))
        assertFalse(trust.allowsPublicTransportHeaders("Azora", "http://edge.azora-cdn.org/page.jpg"))
        assertFalse(trust.allowsPublicTransportHeaders("Azora", "https://notazora-cdn.org/page.jpg"))

        val rawHeaders =
            mapOf(
                "Cookie" to "cf_clearance=secret",
                "Authorization" to "Bearer tok",
                "Proxy-Authorization" to "Basic p",
                "X-Api-Key" to "key123",
                "Api-Key" to "key456",
                "X-Auth-Token" to "auth789",
                "X-Custom-Secret" to "shh",
                "User-Agent" to "Kira/1.0",
                "Referer" to "https://azoramoon.com/private/path?token=123",
                "Accept" to "image/webp,*/*",
                "Accept-Language" to "en-US",
            )

        val onSuffix =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                "Azora",
                "https://edge.azora-cdn.org/p.jpg",
                rawHeaders,
                trust,
            )
        assertEquals(
            mapOf(
                "User-Agent" to "Kira/1.0",
                "Referer" to "https://azoramoon.com/",
                "Accept" to "image/webp,*/*",
                "Accept-Language" to "en-US",
            ),
            onSuffix,
        )

        val onPreviousHost =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                "Azora",
                "https://azoramoon.co/p.jpg",
                rawHeaders,
                trust,
            )
        assertFalse("Cookie" in onPreviousHost)
        assertFalse("Authorization" in onPreviousHost)
        assertFalse("X-Api-Key" in onPreviousHost)

        val onExactOrigin =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                "Azora",
                "https://azoramoon.com/p.jpg",
                rawHeaders,
                trust,
            )
        assertEquals("cf_clearance=secret", onExactOrigin["Cookie"])
        assertEquals("Bearer tok", onExactOrigin["Authorization"])
        assertEquals("key123", onExactOrigin["X-Api-Key"])
        assertEquals("https://azoramoon.com/", onExactOrigin["Referer"])
    }

    @Test
    fun revision_bump_invalidates_memoized_host_index() {
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://azoramoon-v2.com/manga/1"))
        manager.update(
            initialDoc.copy(
                revision = 2L,
                sources =
                    listOf(
                        initialDoc.sources.first().copy(baseUrl = "https://azoramoon-v2.com"),
                    ),
            ),
        )
        assertTrue(trust.allowsSensitiveHeaders("Azora", "https://azoramoon-v2.com/manga/1"))
        assertFalse(trust.allowsSensitiveHeaders("Azora", "https://azoramoon.com/manga/1"))
    }

    @Test
    fun foreign_hosts_other_apis_hosts_superstrings_and_unknown_apis_are_rejected() {
        assertFalse(trust.ownsHost("Azora", "evil.example"))
        assertFalse(trust.ownsHost("Azora", "other.test"))
        assertFalse(trust.ownsHost("Nope", "azoramoon.com"))
        assertFalse(trust.ownsHost("Azora", ""))
        assertFalse(trust.ownsHost("Azora", "notazoramoon.com"))
    }
}
