package me.manga.kira.data.sources

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.manga.kira.data.local.MangaDatabase
import me.manga.kira.data.local.SourcesOriginConstraints
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.OpenSourceNamespace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomExternalRepoStoreTest {
    @Test
    fun upsertGetListUpdateAndDeleteRoundTripThroughRoomV19() =
        runTest {
            val db =
                Room
                    .inMemoryDatabaseBuilder<MangaDatabase>()
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(SourcesOriginConstraints)
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            try {
                val store = RoomExternalRepoStore(db.externalSourceRepoDao())
                val url = "https://repos.example.org/catalog.json"
                val repoId = OpenSourceNamespace.repoIdForUrl(url)
                val initial =
                    ExternalRepoRecord(
                        repoId = repoId,
                        url = url,
                        name = "Example Repo",
                        description = "Unsigned community repo",
                        homepageUrl = "https://repos.example.org",
                        authorName = "Maintainer",
                        isEnabled = true,
                        etag = "\"abc\"",
                        lastGoodPayloadJson = """{"kind":"kira-source-repo"}""",
                        lastGoodChecksum = "deadbeef",
                        sourceCount = 3,
                        lastSyncedAtEpochMillis = 123_456L,
                        lastError = null,
                        addedAtEpochMillis = 100_000L,
                    )

                store.upsert(initial)
                assertEquals(initial, store.getById(repoId))
                assertEquals(initial, store.getByUrl(url))
                assertEquals(listOf(initial), store.listAll())

                val updated =
                    initial.copy(
                        isEnabled = false,
                        etag = "\"def\"",
                        sourceCount = 4,
                        lastError = "HTTP 503",
                    )
                store.upsert(updated)
                val loaded = assertNotNull(store.getById(repoId))
                assertEquals(updated, loaded)

                store.delete(repoId)
                assertNull(store.getById(repoId))
                assertNull(store.getByUrl(url))
                assertTrue(store.listAll().isEmpty())
            } finally {
                db.close()
            }
        }
}
