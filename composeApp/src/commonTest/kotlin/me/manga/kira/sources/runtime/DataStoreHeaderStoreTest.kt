package me.manga.kira.sources.runtime

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.storage.DataStoreHelper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies [DataStoreHeaderStore] in-memory caching avoids repeated DataStore reads and updates on save. */
class DataStoreHeaderStoreTest {
    @Test
    fun cachesHeadersInMemoryAndUpdatesImmediatelyOnSave() =
        runTest {
            val helper = DataStoreHelper(MapSettings())
            val store = DataStoreHeaderStore(helper)

            assertTrue(store.headersFor("Team X").isEmpty())
            assertTrue(store.cachedHeadersFor("Team X").orEmpty().isEmpty())

            val saved = mapOf("Cookie" to "cf_clearance=abc", "User-Agent" to "Kira/1.0")
            store.save("Team X", saved)

            assertEquals(saved, store.cachedHeadersFor("Team X"))
            assertEquals(saved, store.headersFor("Team X"))
            assertEquals(saved, helper.cachedHeadersForApi("Team X"))

            val updated = mapOf("Cookie" to "cf_clearance=xyz")
            store.save("Team X", updated)
            assertEquals(updated, store.cachedHeadersFor("Team X"))
            assertEquals(updated, store.headersFor("Team X"))
        }
}
