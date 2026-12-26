package me.manga.kira.navigation.routes

import android.os.Bundle
import android.os.Parcel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.toRoute
import me.manga.kira.navigation.Screen
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android controller/Bundle restoration, without rendering UI or claiming OS process recreation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ReaderRouteRestorationTest {
    @Test
    fun readerBackStackRestoresFromAndroidParcelWithoutPersistedPageLists() {
        val paths = loosePagePathsForReaderRoute()
        val routes =
            listOf(
                historyEntryForReaderRoute(paths).toReaderRoute(),
                updateEntryForReaderRoute(paths).toReaderRoute(),
            )
        val original = readerController()
        val before =
            routes.map { route ->
                original.navigate(route)
                val entry = assertNotNull(original.currentBackStackEntry)
                val decoded = entry.toRoute<Screen.ChapterImagesFragment>()
                assertEquals(route, decoded)
                assertEquals(route.route, decoded.route)
                entry to decoded
            }

        val restored = readerController(parcelRoundTrip(assertNotNull(original.saveState())))
        assertNotSame(original, restored)
        before.asReversed().forEach { (oldEntry, expected) ->
            val entry = assertNotNull(restored.currentBackStackEntry)
            assertTrue(entry.destination.hasRoute<Screen.ChapterImagesFragment>())
            assertNotSame(oldEntry, entry)
            assertEquals(oldEntry.id, entry.id, "Restore the saved entry, not a newly navigated replacement")
            val decoded = entry.toRoute<Screen.ChapterImagesFragment>()
            assertEquals(expected, decoded)
            assertEquals(expected.route, decoded.route, "Data-class equality omits the inherited route")
            assertFalse(assertNotNull(entry.arguments).containsKey("paths"))
            assertTrue(restored.popBackStack())
        }
        assertTrue(assertNotNull(restored.currentDestination).hasRoute<Screen.Library>())
        assertNull(restored.previousBackStackEntry)
    }

    @Test
    fun savedStateHandleRoundTripsListStringRouteArgsAcrossAndroidParcel() {
        val routes =
            listOf(
                Screen.MangaDetailsRework(
                    api = "azora",
                    language = "ar",
                    title = "Empty Genres",
                    url = "https://azora.example/manga/empty",
                    coverUrl = "https://azora.example/covers/empty.webp",
                    rating = null,
                    genres = emptyList(),
                ),
                Screen.MangaDetailsRework(
                    api = "azora",
                    language = "ar",
                    title = "Multi Genre",
                    url = "https://azora.example/manga/multi",
                    coverUrl = "https://azora.example/covers/multi.webp",
                    rating = 8,
                    genres = listOf("Action & Adventure", "Fantasy", "Slice of Life"),
                ),
            )
        val original = readerController()
        routes.forEach { route ->
            original.navigate(route)
            val entry = assertNotNull(original.currentBackStackEntry)
            assertEquals(route, entry.savedStateHandle.toRoute<Screen.MangaDetailsRework>())
        }

        val restored = readerController(parcelRoundTrip(assertNotNull(original.saveState())))
        routes.asReversed().forEach { expected ->
            val entry = assertNotNull(restored.currentBackStackEntry)
            assertTrue(entry.destination.hasRoute<Screen.MangaDetailsRework>())
            assertEquals(expected, entry.toRoute<Screen.MangaDetailsRework>())
            val fromHandle = entry.savedStateHandle.toRoute<Screen.MangaDetailsRework>()
            assertEquals(expected, fromHandle)
            assertEquals(expected.genres, fromHandle.genres)
            assertTrue(restored.popBackStack())
        }
    }

    private fun readerController(savedState: Bundle? = null): NavHostController {
        val owner =
            object : LifecycleOwner {
                override val lifecycle: Lifecycle =
                    LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
        return NavHostController(RuntimeEnvironment.getApplication()).apply {
            setLifecycleOwner(owner)
            setViewModelStore(ViewModelStore())
            navigatorProvider.addNavigator(ComposeNavigator())
            restoreState(savedState)
            graph =
                createGraph(startDestination = Screen.Library) {
                    composable<Screen.Library> {}
                    composable<Screen.ChapterImagesFragment> {}
                    composable<Screen.MangaDetailsRework> {}
                }
        }
    }

    private fun parcelRoundTrip(state: Bundle): Bundle {
        val writer = Parcel.obtain()
        val bytes =
            try {
                writer.writeBundle(state)
                writer.marshall()
            } finally {
                writer.recycle()
            }
        val reader = Parcel.obtain()
        return try {
            reader.unmarshall(bytes, 0, bytes.size)
            reader.setDataPosition(0)
            assertNotNull(reader.readBundle(javaClass.classLoader))
        } finally {
            reader.recycle()
        }
    }
}
