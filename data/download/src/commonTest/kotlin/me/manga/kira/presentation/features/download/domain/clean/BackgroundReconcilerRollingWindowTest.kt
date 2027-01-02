package me.manga.kira.presentation.features.download.domain.clean

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for P1-4 rolling page window in [BackgroundReconciler.plan].
 * Ensures long chapters never flood `nsurlsessiond` with hundreds of simultaneous tasks while
 * keeping the rolling window full as pages land.
 */
class BackgroundReconcilerRollingWindowTest {
    private fun manifest(pageCount: Int): DownloadManifest =
        DownloadManifest(
            mangaId = 1L,
            chapterId = 100L,
            api = "test",
            pages =
                List(pageCount) { index ->
                    ManifestPage(
                        index = index,
                        url = "https://cdn.example/page_$index.jpg",
                        headers = emptyMap(),
                    )
                },
        )

    @Test
    fun twoHundredPageManifestWithFourInFlightCapsToTwelveNewTasks() {
        val plan =
            BackgroundReconciler.plan(
                manifest = manifest(200),
                pagesOnDisk = emptySet(),
                inFlightPages = setOf(0, 1, 2, 3),
                maxAttempts = 3,
            )
        assertFalse(plan.isComplete)
        assertNull(plan.failedPageIndex)
        assertEquals(12, plan.toEnqueue.size)
        assertEquals((4..15).toList(), plan.toEnqueue)
    }

    @Test
    fun twoHundredPageManifestWithZeroInFlightCapsAtDefaultWindowSize() {
        val plan =
            BackgroundReconciler.plan(
                manifest = manifest(200),
                pagesOnDisk = emptySet(),
                inFlightPages = emptySet(),
                maxAttempts = 3,
            )
        assertEquals(BackgroundReconciler.DEFAULT_PAGE_WINDOW_SIZE, plan.toEnqueue.size)
        assertEquals((0 until BackgroundReconciler.DEFAULT_PAGE_WINDOW_SIZE).toList(), plan.toEnqueue)
    }

    @Test
    fun fullWindowEnqueuesNothingUntilSlotFrees() {
        val plan =
            BackgroundReconciler.plan(
                manifest = manifest(200),
                pagesOnDisk = emptySet(),
                inFlightPages = (0 until BackgroundReconciler.DEFAULT_PAGE_WINDOW_SIZE).toSet(),
                maxAttempts = 3,
            )
        assertTrue(plan.toEnqueue.isEmpty())
        assertFalse(plan.isComplete)
        assertNull(plan.failedPageIndex)
    }

    @Test
    fun completedPageStillInFlightSetFreesOneRollingWindowSlotImmediately() {
        val plan =
            BackgroundReconciler.plan(
                manifest = manifest(200),
                pagesOnDisk = setOf(0),
                inFlightPages = (0 until BackgroundReconciler.DEFAULT_PAGE_WINDOW_SIZE).toSet(),
                maxAttempts = 3,
            )
        assertEquals(listOf(BackgroundReconciler.DEFAULT_PAGE_WINDOW_SIZE), plan.toEnqueue)
    }
}
