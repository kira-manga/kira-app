package me.manga.kira.core.webview

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebViewUrlSandboxTest {
    private val sandbox = WebViewUrlSandbox("https://reader.example.com/chapter/1")

    @Test
    fun mainFrameAllowsOnlyPinnedNetworkHostAndBrowserBlankPage() {
        assertTrue(sandbox.isAllowed("https://reader.example.com/chapter/2", isMainFrame = true))
        assertTrue(sandbox.isAllowed("https://cdn.reader.example.com/chapter/2", isMainFrame = true))
        assertTrue(sandbox.isAllowed("about:blank", isMainFrame = true))

        assertFalse(sandbox.isAllowed("about:about", isMainFrame = true))
        assertFalse(sandbox.isAllowed("data:text/html,blank", isMainFrame = true))
        assertFalse(sandbox.isAllowed("https://example.com.evil.test", isMainFrame = true))
        assertFalse(sandbox.isAllowed("not a url", isMainFrame = true))
    }

    @Test
    fun subFrameKeepsInlineContentButBlocksExecutableLocalSchemes() {
        assertTrue(sandbox.isAllowed("about:about", isMainFrame = false))
        assertTrue(sandbox.isAllowed("data:text/html,inline", isMainFrame = false))

        assertFalse(sandbox.isAllowed("javascript:alert(1)", isMainFrame = false))
        assertFalse(sandbox.isAllowed("file:///private/example", isMainFrame = false))
    }

    @Test
    fun trustedHostPredicateRejectsForeignInitialUrlAndRedirectsWhileAllowingOwnedHosts() {
        val ownsSourceA: (String) -> Boolean = { host ->
            host == "source-a.example" || host.endsWith(".source-a.example") || host == "mirror-a.example"
        }

        val foreignInitial = WebViewUrlSandbox("https://source-b.example/challenge", ownsSourceA)
        assertFalse(foreignInitial.isInitialUrlAllowed)
        assertFalse(foreignInitial.isAllowed("https://source-b.example/chapter/1", isMainFrame = true))
        assertTrue(foreignInitial.isAllowed("about:blank", isMainFrame = true))

        val ownedInitial = WebViewUrlSandbox("https://source-a.example/challenge", ownsSourceA)
        assertTrue(ownedInitial.isInitialUrlAllowed)
        assertTrue(ownedInitial.isAllowed("https://cdn.source-a.example/page/1", isMainFrame = true))
        assertTrue(ownedInitial.isAllowed("https://mirror-a.example/challenge", isMainFrame = true))
        assertFalse(ownedInitial.isAllowed("https://source-b.example/redirect", isMainFrame = true))
        assertFalse(ownedInitial.isAllowed("https://evil-source-a.example/redirect", isMainFrame = true))
    }
}
