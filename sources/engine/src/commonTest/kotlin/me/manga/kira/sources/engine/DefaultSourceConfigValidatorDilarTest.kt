package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.model.EndpointSpec
import me.manga.kira.sources.contracts.model.FieldSpec
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultSourceConfigValidatorDilarTest {
    private val validator = DefaultSourceConfigValidator(DefaultStrategyRegistry())

    private fun validDilarSource(): SourceConfig =
        SourceConfig(
            api = "Dilar",
            language = "(AR)",
            baseUrl = "https://dilar.tube",
            engine = "generic",
            usesCapturedHeaders = false,
            headers = emptyMap(),
            endpoints =
                mapOf(
                    "home" to EndpointSpec(url = "{baseUrl}/api/mangas?page={page}", root = "data"),
                    "pages" to
                        EndpointSpec(
                            url = "{baseUrl}/api/chapters/{chapterId}",
                            format = "dilar-ecies-v16",
                            root = "pages",
                        ),
                ),
            fields = mapOf("page.url" to FieldSpec(path = "url")),
        )

    @Test
    fun validDilarEciesV16ConfigPassesValidation() {
        val result = validator.validate(SourceConfigDocument(schemaVersion = 1, sources = listOf(validDilarSource())))
        assertTrue(result.isValid)
        assertEquals(emptyList(), result.errors)
    }

    @Test
    fun dilarEciesV16RejectsCapturedHeadersStaticHeadersAndWrongOrigin() {
        val invalidCases =
            listOf(
                validDilarSource().copy(usesCapturedHeaders = true),
                validDilarSource().copy(headers = mapOf("X-Custom" to "value")),
                validDilarSource().copy(baseUrl = "https://other.example"),
                validDilarSource().copy(
                    endpoints =
                        validDilarSource().endpoints +
                            (
                                "pages" to
                                    EndpointSpec(
                                        url = "{baseUrl}/api/chapters/{chapterId}",
                                        method = "post-json",
                                        format = "dilar-ecies-v16",
                                        root = "pages",
                                    )
                            ),
                ),
            )
        invalidCases.forEach { badSource ->
            val result = validator.validate(SourceConfigDocument(schemaVersion = 1, sources = listOf(badSource)))
            assertFalse(result.isValid)
            assertTrue(result.errors.any { "encrypted reader requires" in it })
        }
    }
}
