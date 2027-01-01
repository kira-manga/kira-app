package me.manga.kira.sources.runtime

import kotlinx.coroutines.test.runTest
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.local.entity.SourcesEntity
import me.manga.kira.data.repository.SourceUrlMigrator
import me.manga.kira.presentation.features.repo_settings.domain.SourceState
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifest
import me.manga.kira.sources.contracts.model.SourceConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomSourceCatalogProjectionTest {
    @Test
    fun disabledSourcesAreSoftDisabledWhileRetiredAndRemovedAreDeleted() =
        runTest {
            EffectiveSourceSelectionRoomFixture().use { fixture ->
                val sources = fixture.db.sourcesDao()
                sources.insert(
                    SourcesEntity(
                        name = "ActiveOne",
                        isEnabled = true,
                        priority = 0,
                        language = "(AR)",
                        imageBaseUrl = "",
                        imageUrlVersion = 0,
                    ),
                )
                sources.insert(
                    SourcesEntity(
                        name = "DisabledOne",
                        isEnabled = true,
                        priority = 1,
                        language = "(AR)",
                        imageBaseUrl = "",
                        imageUrlVersion = 0,
                    ),
                )
                sources.insert(
                    SourcesEntity(
                        name = "RetiredOne",
                        isEnabled = true,
                        priority = 2,
                        language = "(AR)",
                        imageBaseUrl = "",
                        imageUrlVersion = 0,
                    ),
                )
                val migrator =
                    SourceUrlMigrator(
                        fixture.db.mangaDao(),
                        fixture.db.chapterDao(),
                        fixture.db.historyDao(),
                        fixture.db.notificationDao(),
                    )
                val projection = RoomSourceCatalogProjection(sources, migrator)
                val manifest =
                    SourceCatalogManifest(
                        schemaVersion = 1,
                        sourceSchemaVersion = 1,
                        catalogRevision = 20L,
                        generatedAt = "2026-09-13T00:00:00Z",
                        sources =
                            listOf(
                                manifestEntry("ActiveOne", order = 0, lifecycle = "active"),
                                manifestEntry("DisabledOne", order = 1, lifecycle = "disabled"),
                                manifestEntry("RetiredOne", order = 2, lifecycle = "retired"),
                            ),
                    )

                projection.project(
                    configs = listOf(sourceConfig("ActiveOne")),
                    disabledApis = disabledApisFrom(manifest),
                )

                val allByName = sources.getAllSourcesOnce().associateBy { it.name }
                assertTrue(assertNotNull(allByName["ActiveOne"]).isEnabled)
                val disabledRow = assertNotNull(allByName["DisabledOne"])
                assertFalse(disabledRow.isEnabled)
                assertNull(allByName["RetiredOne"])
            }
        }

    @Test
    fun unknownSiteStateFallsBackSafelyToWorkingWithoutThrowing() =
        runTest {
            EffectiveSourceSelectionRoomFixture().use { fixture ->
                val sources = fixture.db.sourcesDao()
                val migrator =
                    SourceUrlMigrator(
                        fixture.db.mangaDao(),
                        fixture.db.chapterDao(),
                        fixture.db.historyDao(),
                        fixture.db.notificationDao(),
                    )
                val projection = RoomSourceCatalogProjection(sources, migrator)

                projection.project(listOf(sourceConfig("FutureSource", siteState = "UNKNOWN_FUTURE_STATE")))

                val inserted = assertNotNull(sources.getAllSourcesOnce().firstOrNull { it.name == "FutureSource" })
                assertEquals(SourceState.WORKING, inserted.siteState)
                assertEquals(SourceState.UNDER_MAINTENANCE, parseSourceStateSafely("under_maintenance"))
                assertEquals(SourceState.WORKING, parseSourceStateSafely("NOT_A_REAL_STATE"))
            }
        }

    @Test
    fun imageUrlMigrationFailureDoesNotAbortCatalogProjection() =
        runTest {
            EffectiveSourceSelectionRoomFixture().use { fixture ->
                val sources = fixture.db.sourcesDao()
                sources.insert(
                    SourcesEntity(
                        name = "Azora",
                        isEnabled = true,
                        priority = 0,
                        language = "(AR)",
                        baseUrl = "https://api.azorafly.com",
                        imageBaseUrl = "https://old.azorafly.com",
                        imageUrlVersion = 0,
                    ),
                )
                val throwingMangaDao =
                    object : MangaDao by fixture.db.mangaDao() {
                        override suspend fun getMangaByApi(api: String): List<SavedMangaEntity> =
                            throw IllegalStateException("simulated corrupt image row")
                    }
                val migrator =
                    SourceUrlMigrator(
                        throwingMangaDao,
                        fixture.db.chapterDao(),
                        fixture.db.historyDao(),
                        fixture.db.notificationDao(),
                    )
                val projection = RoomSourceCatalogProjection(sources, migrator)

                projection.project(
                    listOf(
                        sourceConfig(
                            api = "Azora",
                            baseUrl = "https://api.azorafly.com",
                            imageBase = "https://cdn.azorafly.com",
                            previousImageHosts = listOf("old.azorafly.com"),
                        ),
                    ),
                )

                val updated = assertNotNull(sources.getAllSourcesOnce().firstOrNull { it.name == "Azora" })
                assertEquals("https://cdn.azorafly.com", updated.imageBaseUrl)
                assertEquals(1, updated.imageUrlVersion)
            }
        }

    private fun manifestEntry(
        api: String,
        order: Int,
        lifecycle: String,
    ) = SourceCatalogEntry(
        api = api,
        sourceRevision = 1L,
        checksum = "a".repeat(CHECKSUM_LEN),
        order = order,
        lifecycle = lifecycle,
        engine = "generic",
        sourceSigningKeyId = "k1",
        sourceSignature = "sig",
    )

    private fun sourceConfig(
        api: String,
        baseUrl: String = "https://example.test",
        imageBase: String = "https://example.test",
        siteState: String = "WORKING",
        previousImageHosts: List<String> = emptyList(),
    ) = SourceConfig(
        api = api,
        language = "(AR)",
        baseUrl = baseUrl,
        imageBase = imageBase,
        enabled = true,
        engine = "generic",
        siteState = siteState,
        previousImageHosts = previousImageHosts,
    )

    private companion object {
        const val CHECKSUM_LEN = 64
    }
}
