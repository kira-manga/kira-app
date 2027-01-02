package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.ExternalSourceValidationResult
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.IconSpec
import me.manga.kira.sources.contracts.model.PaginationSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.TransformSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ExternalSourceConfigValidatorTest {
    private val strategies = DefaultStrategyRegistry()
    private val officialValidator = DefaultSourceConfigValidator(strategies)
    private val externalValidator = ExternalSourceConfigValidator(strategies)
    private val repoId = OpenSourceNamespace.repoIdForUrl("https://repo.example.org/sources.json")

    private fun validExternalSource(
        api: String = "community-one",
        baseUrl: String = "https://manga.example.org",
        imageBase: String = "https://img.example.org",
    ): SourceConfig =
        SourceConfig(
            api = api,
            language = "(EN)",
            displayName = "Community One",
            baseUrl = baseUrl,
            imageBase = imageBase,
            enabled = true,
            engine = "generic",
            lifecycle = "active",
            pagination = PaginationSpec(type = "page-number", param = "page", start = 1),
            endpoints =
                mapOf(
                    "home" to EndpointSpec(url = "{baseUrl}/home?page={page}", format = "json", root = "items"),
                    "search" to
                        EndpointSpec(
                            url = "{baseUrl}/search?q={queryEncoded}",
                            format = "json",
                            root = "items",
                        ),
                    "details" to EndpointSpec(url = "{itemUrl}", format = "json"),
                    "pages" to EndpointSpec(url = "{chapterUrl}", format = "json", root = "pages"),
                ),
            fields =
                mapOf(
                    "item.title" to FieldSpec(path = "title"),
                    "item.url" to FieldSpec(path = "url"),
                    "item.cover" to FieldSpec(path = "cover"),
                    "detail.title" to FieldSpec(path = "title"),
                    "detail.chapters" to FieldSpec(listPath = "chapters"),
                    "chapter.number" to FieldSpec(path = "n"),
                    "chapter.name" to FieldSpec(path = "n"),
                    "chapter.url" to FieldSpec(path = "u"),
                    "page.image" to FieldSpec(path = "url"),
                ),
        )

    @Test
    fun acceptsValidExternalSourceRewritesApiAndForcesDisabled() {
        val result = externalValidator.validateAndNamespace(repoId, validExternalSource())
        val valid = assertIs<ExternalSourceValidationResult.Valid>(result)
        assertEquals("ext:$repoId:community-one", valid.config.api)
        assertFalse(valid.config.enabled)
    }

    @Test
    fun rejectsInsecurePrivatePrivilegedAndHostileExternalSources() {
        val badConfigs =
            insecureAndPrivilegedExternalConfigs() +
                hostileRulesExternalConfigs() +
                hostileRegexExternalConfigs()
        for ((index, bad) in badConfigs.withIndex()) {
            val res = externalValidator.validateAndNamespace(repoId, bad)
            assertIs<ExternalSourceValidationResult.Invalid>(res, "Expected case #$index to be rejected")
            assertTrue(res.errors.isNotEmpty())
        }
    }

    private fun insecureAndPrivilegedExternalConfigs(): List<SourceConfig> =
        listOf(
            validExternalSource(baseUrl = "http://manga.example.org"),
            validExternalSource(baseUrl = "https://127.0.0.1"),
            validExternalSource(baseUrl = "https://192.168.0.10"),
            validExternalSource(baseUrl = "https://localhost"),
            validExternalSource(baseUrl = "https://host.local"),
            validExternalSource(baseUrl = "https://svc.internal"),
            validExternalSource().copy(previousHosts = listOf("old.example.org")),
            validExternalSource().copy(previousImageHosts = listOf("old-img.example.org")),
            validExternalSource().copy(icon = IconSpec(resourceKey = "azora")),
            validExternalSource().copy(
                endpoints =
                    validExternalSource().endpoints +
                        ("pages" to EndpointSpec(url = "{chapterUrl}", format = "dilar-ecies-v16")),
            ),
            validExternalSource().copy(
                endpoints =
                    validExternalSource().endpoints +
                        (
                            "home" to
                                EndpointSpec(
                                    url = "https://unrelated-evil.org/api",
                                    format = "json",
                                    root = "items",
                                )
                        ),
            ),
        )

    private fun hostileRulesExternalConfigs(): List<SourceConfig> =
        listOf(
            validExternalSource().copy(trustedDomainSuffixes = listOf("co.uk")),
            validExternalSource().copy(trustedDomainSuffixes = listOf("github.io")),
            validExternalSource().copy(trustedDomainSuffixes = listOf("otherdomain.org")),
            validExternalSource().copy(
                trustedHosts =
                    listOf(
                        "a.example.org",
                        "b.example.org",
                        "c.example.org",
                        "d.example.org",
                        "e.example.org",
                    ),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        (
                            "item.title" to
                                FieldSpec(
                                    path = "title",
                                    transform =
                                        listOf(
                                            TransformSpec(
                                                "regex-replace",
                                                mapOf("pattern" to "(a+)+$", "replacement" to ""),
                                            ),
                                        ),
                                )
                        ),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        ("item.title" to FieldSpec(selector = "div:matches((a+)+)")),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        ("item.title" to FieldSpec(selector = "a[href~=evil]")),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        ("item.title" to FieldSpec(selector = "div.".repeat(80))),
            ),
        )

    private fun hostileRegexExternalConfigs(): List<SourceConfig> =
        listOf(
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        (
                            "item.title" to
                                FieldSpec(
                                    path = "title",
                                    transform =
                                        listOf(
                                            TransformSpec(
                                                "regex-replace",
                                                mapOf("pattern" to "(a|a)+$", "replacement" to ""),
                                            ),
                                        ),
                                )
                        ),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        (
                            "item.title" to
                                FieldSpec(
                                    path = "title",
                                    transform =
                                        listOf(
                                            TransformSpec(
                                                "regex-replace",
                                                mapOf("pattern" to "a{999999}", "replacement" to ""),
                                            ),
                                        ),
                                )
                        ),
            ),
            validExternalSource().copy(
                fields =
                    validExternalSource().fields +
                        (
                            "item.title" to
                                FieldSpec(
                                    path = "title",
                                    transform =
                                        listOf(
                                            TransformSpec(
                                                "regex-replace",
                                                mapOf("pattern" to "\\p{L}+", "replacement" to ""),
                                            ),
                                        ),
                                )
                        ),
            ),
        )

    @Test
    fun officialValidatorHardensPhase1FieldsAndMaxSourcesError() {
        val base = validExternalSource()
        assertFalse(officialValidator.validateSingleSource(base.copy(api = "ext:abc:foo")).isValid)
        assertFalse(
            officialValidator.validateSingleSource(base.copy(trustedDomainSuffixes = listOf("co.uk"))).isValid,
        )
        assertFalse(
            officialValidator.validateSingleSource(base.copy(trustedDomainSuffixes = listOf("pages.dev"))).isValid,
        )
        assertFalse(officialValidator.validateSingleSource(base.copy(defaultHeadersPolicy = "spoof")).isValid)
        assertFalse(
            officialValidator.validateSingleSource(base.copy(identityHosts = listOf("https://bad.host"))).isValid,
        )
        val negativePageStart = base.endpoints.getValue("home").copy(pageStart = -1)
        assertFalse(
            officialValidator
                .validateSingleSource(
                    base.copy(endpoints = base.endpoints + ("home" to negativePageStart)),
                ).isValid,
        )

        val tooMany =
            SourceConfigDocument(
                schemaVersion = 1,
                revision = 1,
                sources = (1..513).map { i -> base.copy(api = "src-$i") },
            )
        val maxResult = officialValidator.validate(tooMany)
        assertFalse(maxResult.isValid)
        assertTrue(maxResult.errors.isNotEmpty(), "MAX_SOURCES failure must include a non-empty error list")
    }
}
