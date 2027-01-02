package me.manga.kira.platform.intent

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopIntentLauncherTest {
    @Test
    fun openUrlAllowsHttpAndHttpsSchemesOnly() {
        val opened = mutableListOf<URI>()
        val launcher = DesktopIntentLauncher(browseUrl = { opened += it })

        launcher.openUrl("https://kiramanga.me/guide")
        launcher.openUrl("HTTP://example.org/test")

        assertEquals(
            listOf(URI("https://kiramanga.me/guide"), URI("HTTP://example.org/test")),
            opened,
        )
    }

    @Test
    fun openUrlRejectsNonWebAndMalformedUris() {
        val opened = mutableListOf<URI>()
        val launcher = DesktopIntentLauncher(browseUrl = { opened += it })

        for (blocked in listOf(
            "file:///etc/passwd",
            "smb://fileserver/share",
            "javascript:alert(1)",
            "mailto:test@example.com",
            "kiramanga://activate",
            "",
            "not a valid uri :::",
        )) {
            launcher.openUrl(blocked)
            assertNull(DesktopIntentLauncher.parseAllowedWebUri(blocked), "Expected rejection for: $blocked")
        }

        assertEquals(emptyList(), opened)
    }
}
