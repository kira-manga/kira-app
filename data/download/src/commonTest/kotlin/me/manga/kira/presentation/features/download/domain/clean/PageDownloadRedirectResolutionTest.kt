package me.manga.kira.presentation.features.download.domain.clean

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PageDownloadRedirectResolutionTest {
    @Test
    fun resolvesAbsoluteProtocolRelativeAndPathRelativeRedirects() {
        assertEquals(
            "https://cdn.other.example/img/1.png",
            resolveRedirectUrl("https://source.example/ch/1/page.png", "https://cdn.other.example/img/1.png"),
        )
        assertEquals(
            "https://cdn.source.example/img/1.png",
            resolveRedirectUrl("https://source.example/ch/1/page.png", "//cdn.source.example/img/1.png"),
        )
        assertEquals(
            "https://source.example/static/1.png",
            resolveRedirectUrl("https://source.example/ch/1/page.png", "/static/1.png"),
        )
        assertEquals(
            "https://source.example/ch/1/next.png",
            resolveRedirectUrl("https://source.example/ch/1/page.png", "next.png"),
        )
    }

    @Test
    fun rejectsNonNetworkAndBlankRedirectTargets() {
        assertNull(resolveRedirectUrl("https://source.example/page.png", ""))
        assertNull(resolveRedirectUrl("https://source.example/page.png", "file:///etc/passwd"))
        assertNull(resolveRedirectUrl("https://source.example/page.png", "javascript:alert(1)"))
    }
}
