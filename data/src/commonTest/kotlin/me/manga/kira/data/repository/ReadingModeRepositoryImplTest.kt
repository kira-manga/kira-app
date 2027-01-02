package me.manga.kira.data.repository

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.test.runTest
import me.manga.kira.domain.model.reader.ReadingMode
import kotlin.test.Test
import kotlin.test.assertEquals

class ReadingModeRepositoryImplTest {
    @Test
    fun current_readsPersistedModeSynchronously_andFallsBackToDefaultWhenInvalid() =
        runTest {
            val settings = MapSettings()
            val repo = ReadingModeRepositoryImpl(settings)

            assertEquals(ReadingMode.DEFAULT, repo.current())

            repo.set(ReadingMode.WEBTOON)
            assertEquals(ReadingMode.WEBTOON, repo.current())

            settings.putString("reading_mode", "UNKNOWN_FUTURE_MODE")
            assertEquals(ReadingMode.DEFAULT, repo.current())
        }
}
