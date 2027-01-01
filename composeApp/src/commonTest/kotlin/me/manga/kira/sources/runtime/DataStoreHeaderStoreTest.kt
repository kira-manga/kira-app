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
    fun caches_headers_in_memory_and_updates_immediately_on_save() =
        runTest {
            val helper = DataStoreHelper(MapSettings())
            val store = DataStoreHeaderStore(helper)

            assertTrue(store.get("Team X").isEmpty())
            assertTrue(store.cached("Team X").isEmpty())

            val saved = mapOf("Cookie" to "cf_clearance=abc", "User-Agent" to "Kira/1.0")
            store.save("Team X", saved)

            assertEquals(saved, store.cached("Team X"))
            assertEquals(saved, store.get("Team X"))
            assertEquals(saved, helper.cachedHeadersForApi("Team X"))

            val updated = mapOf("Cookie" to "cf_clearance=xyz")
            store.save("Team X", updated)
            assertEquals(updated, store.cached("Team X"))
            assertEquals(updated, store.get("Team X"))
        }
}
