package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.sources.contracts.SourceConfigParser
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.engine.GenericSourceClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class MadaraRev168ParityTest {
    private fun config(api: String): SourceConfig {
        val doc = (SourceConfigParser.parse(CONFIG_BACKED_SOURCES_JSON) as AppResult.Success).value
        return doc.sources.first { it.api == api }
    }

    private fun <T> AppResult<T>.valueOrFail(): T =
        when (this) {
            is AppResult.Success -> value
            is AppResult.Failure -> fail("expected success, got $error")
        }

    @Test
    fun lekmangaRev7LazyDataSrcTrimsAndCarriesTrustedHostsAndUserAgent() =
        runTest {
            val cfg = config("Lekmanga")
            assertTrue("mangalek.mangaleknet.com" in cfg.trustedHosts)
            assertTrue("io.mangalik.net" in cfg.trustedHosts)
            assertTrue(cfg.headers.containsKey("User-Agent"))
            val client = GenericSourceClient(cfg, MapFakeHttp(REV168_RESPONSES), NoopHeaderStore())
            val manga = Manga("Lekmanga", "(AR)", "x", "$LEK_BASE/manga/x/", "", null, emptyList())
            val chapter = Chapter("Chapter 1", "1", "$LEK_BASE/manga/x/1/", null, false, false)
            val pages = client.pages(manga, chapter).first().valueOrFail()
            assertEquals(
                listOf("https://mangalek.mangaleknet.com/p/1.webp", "https://io.mangalik.net/p/2.webp"),
                pages.map { it.url },
            )
            assertTrue(pages.all { it.headers["User-Agent"] == cfg.headers["User-Agent"] })
        }

    @Test
    fun teamXRev4RewritesOlympustaffItemUrlsToFareeqxAndTrustsCdn() =
        runTest {
            val cfg = config("Team X")
            assertEquals(listOf("cdn.fareeqx.com", "olympustaff.com"), cfg.trustedHosts)
            val client = GenericSourceClient(cfg, MapFakeHttp(REV168_RESPONSES), NoopHeaderStore())
            val items = client.home(1).valueOrFail()
            assertEquals(
                listOf(
                    "https://fareeqx.com/series/https-legacy-slug",
                    "https://fareeqx.com/series/http-legacy-slug",
                ),
                items.map { it.url },
            )
        }
}

private const val LEK_BASE = "https://mangaleknet.com"
private const val TX_BASE = "https://fareeqx.com"

private const val LEK_LAZY_PAGES = """
<html><body><div class="reading-content">
<img class="wp-manga-chapter-img" data-src="  https://mangalek.mangaleknet.com/p/1.webp  "/>
<img class="wp-manga-chapter-img" src="  https://io.mangalik.net/p/2.webp  "/>
</div></body></html>
"""

private const val TEAMX_OLYMPUS_HOME = """
<html><body><div class="post-body">
<div class="box"><div class="uta">
<div class="imgu"><a href="https://olympustaff.com/series/https-legacy-slug">
<img src="https://cdn.fareeqx.com/1.jpg"/></a></div>
<div class="info"><a href="https://olympustaff.com/series/https-legacy-slug"><h3>One</h3></a></div>
</div></div>
<div class="box"><div class="uta">
<div class="imgu"><a href="http://olympustaff.com/series/http-legacy-slug">
<img src="https://cdn.fareeqx.com/2.jpg"/></a></div>
<div class="info"><a href="http://olympustaff.com/series/http-legacy-slug"><h3>Two</h3></a></div>
</div></div>
</div></body></html>
"""

private val REV168_RESPONSES: Map<String, String> =
    mapOf(
        "$LEK_BASE/manga/x/1/" to LEK_LAZY_PAGES,
        "$TX_BASE/?page=1" to TEAMX_OLYMPUS_HOME,
    )
