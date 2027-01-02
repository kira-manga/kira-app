package me.manga.kira.sources.contracts

import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenSourceRepoParserTest {
    private val sampleConfigJson =
        """
        {
          "api": "community-manga",
          "language": "(EN)",
          "displayName": "Community Manga",
          "baseUrl": "https://manga.example.org",
          "imageBase": "https://cdn.example.org",
          "engine": "generic",
          "endpoints": {
            "home": { "url": "{baseUrl}/home?page={page}", "format": "json", "root": "items" },
            "search": { "url": "{baseUrl}/search?q={queryEncoded}", "format": "json", "root": "items" },
            "details": { "url": "{itemUrl}", "format": "json" },
            "pages": { "url": "{chapterUrl}", "format": "json", "root": "pages" }
          },
          "fields": {
            "item.title": { "path": "title" },
            "item.url": { "path": "url" },
            "item.cover": { "path": "cover" },
            "detail.title": { "path": "title" },
            "detail.chapters": { "listPath": "chapters" },
            "chapter.number": { "path": "number" },
            "chapter.name": { "path": "name" },
            "chapter.url": { "path": "url" },
            "page.image": { "path": "url" }
          }
        }
        """.trimIndent()

    @Test
    fun sha256MatchesNistVectorAndNamespaceFunctionsAreDeterministic() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            OpenSourceNamespace.sha256Hex("abc".encodeToByteArray()),
        )
        val normalized = OpenSourceNamespace.normalizeRepoUrl("HTTPS://Example.ORG:443/repo/sources.json")
        assertEquals("https://example.org/repo/sources.json", normalized)
        val repoId = OpenSourceNamespace.repoIdForUrl(normalized!!)
        assertEquals(16, repoId.length)
        val ns = OpenSourceNamespace.namespacedApi(repoId, "community-manga")
        assertTrue(OpenSourceNamespace.isExternalApi(ns))
        assertEquals(repoId, OpenSourceNamespace.repoIdFromApi(ns))
        assertEquals("community-manga", OpenSourceNamespace.rawApiFromExternal(ns))
        assertFalse(OpenSourceNamespace.isOfficialApiAllowed(ns))
        assertFalse(OpenSourceNamespace.isOfficialApiAllowed("foo:bar"))
        assertTrue(OpenSourceNamespace.isOfficialApiAllowed("Team X"))
    }

    @Test
    fun normalizeRepoUrlRejectsInsecurePrivateAndMalformedUrls() {
        assertNull(OpenSourceNamespace.normalizeRepoUrl("http://example.org/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://127.0.0.1/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://192.168.1.5/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://[::1]/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://localhost/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://nas.local/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://svc.internal/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://intranet/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://user:pass@example.org/repo.json"))
        assertNull(OpenSourceNamespace.normalizeRepoUrl("https://example.org/repo.json#frag"))
    }

    @Test
    fun parsesAllFourOpenRepositoryWireFormats() {
        val repoManifest =
            """
            {
              "formatVersion": 1,
              "kind": "kira-source-repo",
              "repo": {
                "id": "community.en",
                "name": "Community English",
                "description": "Open sources",
                "maintainer": { "name": "Alice" },
                "revision": 3
              },
              "sources": [
                { "id": "community-manga", "version": "1.0.0", "config": $sampleConfigJson }
              ]
            }
            """.trimIndent()
        val parsedManifest =
            assertIs<AppResult.Success<ParsedExternalRepo>>(
                OpenSourceRepoParser.parse(repoManifest, "https://example.org/repo.json"),
            ).value
        assertEquals("Community English", parsedManifest.metadata.name)
        assertEquals("Alice", parsedManifest.metadata.authorName)
        assertEquals(1, parsedManifest.sources.size)

        val singlePkg =
            """
            {
              "formatVersion": 1,
              "kind": "kira-source",
              "source": { "id": "community-manga", "config": $sampleConfigJson }
            }
            """.trimIndent()
        val parsedPkg =
            assertIs<AppResult.Success<ParsedExternalRepo>>(
                OpenSourceRepoParser.parse(singlePkg, "https://example.org/source.json"),
            ).value
        assertEquals("Community Manga", parsedPkg.metadata.name)
        assertEquals(1, parsedPkg.sources.size)

        val canonicalDoc = """{"schemaVersion":1,"revision":2,"sources":[$sampleConfigJson]}"""
        val parsedDoc =
            assertIs<AppResult.Success<ParsedExternalRepo>>(
                OpenSourceRepoParser.parse(canonicalDoc, "https://sources.example.org/catalog.json"),
            ).value
        assertEquals("sources.example.org", parsedDoc.metadata.name)
        assertEquals(1, parsedDoc.sources.size)

        val parsedBare =
            assertIs<AppResult.Success<ParsedExternalRepo>>(
                OpenSourceRepoParser.parse(sampleConfigJson, "https://example.org/one.json"),
            ).value
        assertEquals("Community Manga", parsedBare.metadata.name)
        assertEquals(1, parsedBare.sources.size)
    }

    @Test
    fun rejectsOversizedDeeplyNestedAndLenientPayloads() {
        val oversized = " ".repeat(OpenSourceRepoParser.MAX_REPO_BYTES + 1)
        val sizeFailure = assertIs<AppResult.Failure>(OpenSourceRepoParser.parse(oversized))
        assertIs<AppError.SourcePolicy.PayloadTooLarge>(sizeFailure.error)

        val deep = "[".repeat(40) + "]".repeat(40)
        val depthFailure = assertIs<AppResult.Failure>(OpenSourceRepoParser.parse(deep))
        assertIs<AppError.SourcePolicy.UnsupportedSchema>(depthFailure.error)

        val unquotedLenient = "{api: 'bad', baseUrl: 'https://example.org'}"
        val lenientFailure = assertIs<AppResult.Failure>(OpenSourceRepoParser.parse(unquotedLenient))
        assertIs<AppError.Network.Serialization>(lenientFailure.error)
    }
}
