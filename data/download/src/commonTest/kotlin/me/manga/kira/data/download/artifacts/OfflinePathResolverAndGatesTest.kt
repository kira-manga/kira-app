package me.manga.kira.data.download.artifacts

import kotlinx.coroutines.test.runTest
import me.manga.kira.platform.filesystem.AppFileSystem
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflinePathResolverAndGatesTest {
    private val files =
        object : AppFileSystem {
            override val filesDir: Path = "/app/files".toPath()
            override val cacheDir: Path = "/app/cache".toPath()

            override fun fileSystem(): FileSystem = FileSystem.SYSTEM
        }

    @Test
    fun resolvesRelativeV18PathsStrictlyUnderFilesDirAndRejectsTraversal() {
        val resolved = OfflinePathResolver.resolve(files, "manga/7/chapter_11/chapter_11.cbz")
        assertEquals("/app/files/manga/7/chapter_11/chapter_11.cbz".toPath(), resolved)
        assertTrue(OfflinePathResolver.isRelative("manga/7/chapter_11/chapter_11.cbz"))

        assertNull(OfflinePathResolver.resolve(files, ""))
        assertNull(OfflinePathResolver.resolve(files, "   "))
        assertNull(OfflinePathResolver.resolve(files, "../escape.cbz"))
        assertNull(OfflinePathResolver.resolve(files, "manga/7/../8/chapter_1.cbz"))
        assertNull(OfflinePathResolver.resolve(files, "manga/./chapter_1.cbz"))
        assertNull(OfflinePathResolver.resolve(files, "manga\\7\\chapter_1.cbz"))
        assertNull(OfflinePathResolver.resolve(files, "manga/7/ch\u0000.cbz"))
    }

    @Test
    fun resolvesLegacyAbsolutePathsAndRejectsMalformedAbsolutePaths() {
        val abs = OfflinePathResolver.resolve(files, "/old-container/chapter_11.cbz")
        assertEquals("/old-container/chapter_11.cbz".toPath(), abs)
        assertFalse(OfflinePathResolver.isRelative("/old-container/chapter_11.cbz"))

        assertNull(OfflinePathResolver.resolve(files, "/old/../escape.cbz"))
        assertNull(OfflinePathResolver.resolve(files, "/"))
    }

    @Test
    fun chapterArtifactGatesEvictsIdleZeroRefcountEntries() =
        runTest {
            val gates = ChapterArtifactGates()
            gates.withChapter(42L) { gate ->
                assertEquals(1, gates.chapterGateCountForTest())
                gate.acquire("tok-1")
                gate.release("tok-1")
            }
            assertEquals(0, gates.chapterGateCountForTest())

            gates.withParent(7L) { parent ->
                assertEquals(1, gates.parentGateCountForTest())
                parent.admit { Unit }
            }
            assertEquals(0, gates.parentGateCountForTest())
        }
}
