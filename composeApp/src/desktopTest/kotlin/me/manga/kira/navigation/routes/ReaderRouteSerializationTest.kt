package me.manga.kira.navigation.routes

import androidx.navigation.serialization.decodeArguments
import androidx.navigation.serialization.generateNavArguments
import androidx.navigation.serialization.generateRouteWithArgs
import androidx.savedstate.savedState
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encoding.CompositeDecoder
import me.manga.kira.navigation.Screen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Uses Navigation 2.9.2's Kotlin-public, library-restricted APIs only as a pinned test seam. */
class ReaderRouteSerializationTest {
    private val serializer = Screen.ChapterImagesFragment.serializer()
    private val types = serializer.generateNavArguments().associate { it.name to it.argument.type }

    @Test
    fun largePersistedListsDoNotIncreaseRealNavigationPayload() {
        val paths = loosePagePathsForReaderRoute()
        val history = historyEntryForReaderRoute(paths)
        val update = updateEntryForReaderRoute(paths)
        val routePairs =
            listOf(
                history.toReaderRoute() to history.copy(localImagePaths = emptyList()).toReaderRoute(),
                update.toReaderRoute() to update.copy(localImagePaths = emptyList()).toReaderRoute(),
            )

        assertFalse("paths" in types)
        routePairs.forEach { (largeManifestRoute, emptyManifestRoute) ->
            val emptyPayload = generateRouteWithArgs(emptyManifestRoute, types)
            val largePayload = generateRouteWithArgs(largeManifestRoute, types)

            assertEquals(emptyPayload, largePayload)
            assertFalse(largePayload.contains("paths="))
        }
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun savedArgumentsPreserveChapterImagesFragmentIdentityWithoutLegacyPaths() {
        val route = historyEntryForReaderRoute().toReaderRoute().copy(isHome = true)
        val values =
            mapOf(
                "route" to route.route,
                "isHome" to route.isHome,
                "api" to route.api,
                "language" to route.language,
                "mangaId" to route.mangaId,
                "chapterId" to route.chapterId,
                "mangatitle" to route.mangatitle,
                "mangaUrl" to route.mangaUrl,
                "mangaImgUrl" to route.mangaImgUrl,
                "chapterNumber" to route.chapterNumber,
                "chapterUrl" to route.chapterUrl,
                "isDownload" to route.isDownload,
            )
        assertEquals(types.keys, values.keys, "Populate every serialized field, including inherited route")
        val state = savedState(emptyMap())
        values.forEach { (name, value) -> types.getValue(name).put(state, name, value) }

        val restored = serializer.decodeArguments(state, types)

        assertEquals(route, restored)
        assertEquals(route.route, restored.route, "Data-class equality does not compare inherited route")
        assertEquals(CompositeDecoder.UNKNOWN_NAME, serializer.descriptor.getElementIndex("paths"))
    }

    @Test
    fun listStringRouteArgumentsRoundTripThroughSavedState() {
        val detailsSerializer = Screen.MangaDetailsRework.serializer()
        val detailsTypes = detailsSerializer.generateNavArguments().associate { it.name to it.argument.type }
        val cases =
            listOf(
                emptyList(),
                listOf("Action"),
                listOf("Action & Adventure", "Slice of Life", "Sci-Fi / Mecha"),
            )

        cases.forEach { genres ->
            val route =
                Screen.MangaDetailsRework(
                    api = "azora",
                    language = "ar",
                    title = "Crimson Blade",
                    url = "https://azora.example/manga/crimson-blade",
                    coverUrl = "https://azora.example/covers/crimson.webp",
                    rating = 9,
                    genres = genres,
                )
            val values =
                mapOf(
                    "route" to route.route,
                    "api" to route.api,
                    "language" to route.language,
                    "title" to route.title,
                    "url" to route.url,
                    "coverUrl" to route.coverUrl,
                    "rating" to route.rating,
                    "genres" to route.genres,
                )
            assertEquals(detailsTypes.keys, values.keys)
            val state = savedState(emptyMap())
            values.forEach { (name, value) -> detailsTypes.getValue(name).put(state, name, value) }

            val restored = detailsSerializer.decodeArguments(state, detailsTypes)
            assertEquals(route, restored)
            assertEquals(genres, restored.genres)
            assertEquals(route.route, restored.route)
        }
    }
}
