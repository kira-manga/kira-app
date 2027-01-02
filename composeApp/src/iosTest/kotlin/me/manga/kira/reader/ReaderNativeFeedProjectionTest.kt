package me.manga.kira.reader

import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.presentation.reader.ReaderState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class ReaderNativeFeedProjectionTest {
    private val chapters = (1..3).map { Chapter("$it", "Chapter $it", "chapter/$it", null, false, false) }
    private val state =
        ReaderState(
            chapter = chapters[0],
            chapters = chapters,
            pages = listOf(Page("page/1", emptyMap())),
            pageChapters = listOf(chapters[0].url),
            loadedChapterUrls = listOf(chapters[0].url),
        )

    @Test
    fun emptyAppendInvalidatesNativeBoundaryEvenWhenAllPageListsAreIdentical() {
        val projector = ReaderNativeFeedProjection()
        val first = projector.project(state)
        val skipped = projector.project(state.copy(skippedChapterUrls = setOf(chapters[1].url)))
        assertEquals("Chapter 2", first.rows.last().nextLabel)
        assertEquals("Chapter 3", skipped.rows.last().nextLabel)
        assertEquals(first.revision + 1, skipped.revision)
        assertSame(first.pages, skipped.pages)
        val terminal = projector.project(state.copy(skippedChapterUrls = chapters.drop(1).map { it.url }.toSet()))
        assertNull(terminal.rows.last().nextLabel)
        assertEquals(skipped.revision + 1, terminal.revision)
    }

    @Test
    fun scrollAndChromeChangesReuseTheProjectionButRecoveryRefreshesTheLabel() {
        val projector = ReaderNativeFeedProjection()
        val skippedState = state.copy(skippedChapterUrls = setOf(chapters[1].url))
        val skipped = projector.project(skippedState)
        assertSame(skipped, projector.project(skippedState.copy(isUiVisible = false)))
        val recovered = projector.project(state)
        assertEquals("Chapter 2", recovered.rows.last().nextLabel)
        assertEquals(skipped.revision + 1, recovered.revision)
        assertEquals(listOf(0, -1), recovered.rows.map { it.pageIndex })
    }

    @Test
    fun enforcesTwoTierHeaderSplitAndRefreshesHeadersOnWebViewReturn() {
        val trust =
            object : SourceHostTrust {
                override fun ownsHost(
                    api: String,
                    host: String,
                ): Boolean = api == "Azora" && host in setOf("img.azora.net", "cdn.azora-suffix.org", "old.azora.co")

                override fun allowsSensitiveHeaders(
                    api: String,
                    url: String,
                ): Boolean = api == "Azora" && url.startsWith("https://img.azora.net/")

                override fun allowsPublicTransportHeaders(
                    api: String,
                    url: String,
                ): Boolean =
                    api == "Azora" &&
                        (url.startsWith("https://img.azora.net/") || url.startsWith("https://cdn.azora-suffix.org/"))
            }
        val rawHeaders =
            mapOf(
                "Cookie" to "cf_clearance=old",
                "Authorization" to "Bearer tok",
                "user-agent" to "StaticUA/1.0",
                "Referer" to "https://azoramoon.com/private/ch1?secret=1",
            )
        val manga = Manga("Azora", "(AR)", "Title", "https://azoramoon.com/m/1", "", null, emptyList())
        val multiHostState =
            state.copy(
                manga = manga,
                pages =
                    listOf(
                        Page("https://img.azora.net/p1.webp", rawHeaders),
                        Page("https://cdn.azora-suffix.org/p2.webp", rawHeaders),
                        Page("http://img.azora.net/p3.webp", rawHeaders),
                        Page("https://old.azora.co/p4.webp", rawHeaders),
                    ),
                pageChapters = List(4) { chapters[0].url },
            )
        val projector = ReaderNativeFeedProjection()
        val initial = projector.project(multiHostState, api = "Azora", hostTrust = trust)

        // Tier A exact HTTPS origin retains Cookie/Authorization + origin-only Referer.
        assertEquals("cf_clearance=old", initial.pages[0].headers["Cookie"])
        assertEquals("Bearer tok", initial.pages[0].headers["Authorization"])
        assertEquals("https://azoramoon.com/", initial.pages[0].headers["Referer"])

        // Tier B suffix strips sensitive headers, keeps public transport + origin-only Referer.
        assertFalse("Cookie" in initial.pages[1].headers)
        assertFalse("Authorization" in initial.pages[1].headers)
        assertEquals("https://azoramoon.com/", initial.pages[1].headers["Referer"])
        assertEquals("StaticUA/1.0", initial.pages[1].headers["user-agent"])

        // Plaintext HTTP and retired previousHost receive untrusted sanitization (no Cookie, no Referer).
        assertFalse("Cookie" in initial.pages[2].headers)
        assertFalse("Referer" in initial.pages[2].headers)
        assertFalse("Cookie" in initial.pages[3].headers)
        assertFalse("Referer" in initial.pages[3].headers)

        // Manual WebView return bumps headerRefreshKey with updated cookies & User-Agent (case-insensitive merge).
        val refreshed =
            projector.project(
                state = multiHostState,
                api = "Azora",
                hostTrust = trust,
                extraHeaders = mapOf("Cookie" to "cf_clearance=fresh", "User-Agent" to "FreshUA/2.0"),
                headerRefreshKey = 1,
            )
        assertEquals(initial.revision + 1, refreshed.revision)
        assertEquals("cf_clearance=fresh", refreshed.pages[0].headers["Cookie"])
        assertEquals("FreshUA/2.0", refreshed.pages[0].headers["User-Agent"])
        assertFalse("user-agent" in refreshed.pages[0].headers)
        assertFalse("Cookie" in refreshed.pages[1].headers)
        assertEquals("FreshUA/2.0", refreshed.pages[1].headers["User-Agent"])
    }
}
