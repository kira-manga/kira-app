package me.manga.kira.sources.runtime

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.entity.SourcesEntity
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
            inMemoryDb { db ->
                val sources = db.sourcesDao()
                sources.insert(sourceEntity(name = "ActiveOne", priority = 0))
                sources.insert(sourceEntity(name = "DisabledOne", priority = 1))
                sources.insert(sourceEntity(name = "RetiredOne", priority = 2))
                val projection = RoomSourceCatalogProjection(sources)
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
            inMemoryDb { db ->
                val sources = db.sourcesDao()
                val projection = RoomSourceCatalogProjection(sources)

                projection.project(listOf(sourceConfig("FutureSource", siteState = "UNKNOWN_FUTURE_STATE")))

                val inserted = assertNotNull(sources.getAllSourcesOnce().firstOrNull { it.name == "FutureSource" })
                assertEquals(SourceState.WORKING, inserted.siteState)
                assertEquals(SourceState.UNDER_MAINTENANCE, parseSourceStateSafely("under_maintenance"))
                assertEquals(SourceState.WORKING, parseSourceStateSafely("NOT_A_REAL_STATE"))
            }
        }

    @Test
    fun userEditedBaseUrlIsPreservedWhileDefaultBaseUrlUpdatesInO1() =
        runTest {
            inMemoryDb { db ->
                val sources = db.sourcesDao()
                sources.insert(
                    SourcesEntity(
                        name = "Azora",
                        isEnabled = true,
                        priority = 0,
                        language = "(AR)",
                        baseUrl = "https://old.azorafly.com",
                        imageBaseUrl = "https://old.azorafly.com",
                        imageUrlVersion = 0,
                        userEditedBaseUrl = false,
                    ),
                )
                sources.insert(
                    SourcesEntity(
                        name = "MirrorSource",
                        isEnabled = true,
                        priority = 1,
                        language = "(AR)",
                        baseUrl = "https://my-custom-mirror.example",
                        imageBaseUrl = "https://my-custom-mirror.example",
                        imageUrlVersion = 0,
                        userEditedBaseUrl = true,
                    ),
                )
                val projection = RoomSourceCatalogProjection(sources)

                projection.project(
                    listOf(
                        sourceConfig(
                            api = "Azora",
                            baseUrl = "https://api.azorafly.com",
                            imageBase = "https://cdn.azorafly.com",
                        ),
                        sourceConfig(
                            api = "MirrorSource",
                            baseUrl = "https://upstream-new.example",
                            imageBase = "https://upstream-cdn.example",
                        ),
                    ),
                )

                val azora = assertNotNull(sources.getAllSourcesOnce().firstOrNull { it.name == "Azora" })
                assertEquals("https://api.azorafly.com", azora.baseUrl)
                assertEquals("https://cdn.azorafly.com", azora.imageBaseUrl)
                assertEquals(1, azora.imageUrlVersion)

                val mirror = assertNotNull(sources.getAllSourcesOnce().firstOrNull { it.name == "MirrorSource" })
                assertEquals("https://my-custom-mirror.example", mirror.baseUrl)
                assertEquals("https://my-custom-mirror.example", mirror.imageBaseUrl)
                assertTrue(mirror.userEditedBaseUrl)
            }
        }

    @Test
    fun officialProjectionNeverTouchesExternalRepoRows() =
        runTest {
            inMemoryDb { db ->
                val sources = db.sourcesDao()
                sources.insert(sourceEntity(name = "OfficialOne", priority = 0))
                sources.insert(
                    SourcesEntity(
                        name = "ext:0123456789abcdef:community",
                        isEnabled = true,
                        priority = 10_000,
                        language = "(EN)",
                        baseUrl = "https://community.example",
                        imageBaseUrl = "https://cdn.community.example",
                        imageUrlVersion = 0,
                        origin = SourcesEntity.ORIGIN_EXTERNAL,
                        repoId = "0123456789abcdef",
                    ),
                )
                val projection = RoomSourceCatalogProjection(sources)
                projection.project(configs = listOf(sourceConfig("OfficialTwo")))

                val allByName = sources.getAllSourcesOnce().associateBy { it.name }
                assertNull(allByName["OfficialOne"])
                assertNotNull(allByName["OfficialTwo"])
                val ext = assertNotNull(allByName["ext:0123456789abcdef:community"])
                assertEquals(SourcesEntity.ORIGIN_EXTERNAL, ext.origin)
                assertEquals("0123456789abcdef", ext.repoId)
                assertTrue(ext.isEnabled)
            }
        }

    private suspend fun inMemoryDb(block: suspend (MangaDatabase) -> Unit) {
        val db =
            Room
                .inMemoryDatabaseBuilder<MangaDatabase>()
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun sourceEntity(
        name: String,
        priority: Int,
    ) = SourcesEntity(
        name = name,
        isEnabled = true,
        priority = priority,
        language = "(AR)",
        imageBaseUrl = "",
        imageUrlVersion = 0,
    )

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
