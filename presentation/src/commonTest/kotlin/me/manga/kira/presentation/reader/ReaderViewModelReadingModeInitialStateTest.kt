package me.manga.kira.presentation.reader

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.domain.model.reader.ReadingMode
import me.manga.kira.domain.repository.ReadingModeRepository
import me.manga.kira.presentation.testing.readerTestEnv
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies [ReaderViewModel] seeds [ReaderState.readingMode] synchronously from
 * [me.manga.kira.domain.usecase.reader.ObserveReadingModeUseCase.current] before the async
 * observation flow emits, preventing a first-frame flash of [ReadingMode.DEFAULT] when opening
 * a chapter in [ReadingMode.WEBTOON] (or any non-default mode).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelReadingModeInitialStateTest {
    private val dispatcher: CoroutineDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun initialState_usesPersistedReadingModeBeforeFlowEmits() =
        runTest(dispatcher) {
            val updates = MutableSharedFlow<ReadingMode>(extraBufferCapacity = 1)
            val repo =
                object : ReadingModeRepository {
                    private var stored: ReadingMode = ReadingMode.WEBTOON

                    override fun current(): ReadingMode = stored

                    override fun observe(): Flow<ReadingMode> = updates

                    override suspend fun set(mode: ReadingMode) {
                        stored = mode
                        updates.emit(mode)
                    }
                }
            val env = readerTestEnv(readingModeRepository = repo)

            // Synchronously on construction — before any coroutine runs or observe() emits:
            assertEquals(ReadingMode.WEBTOON, env.vm.state.value.readingMode)

            // Subsequent live updates still flow into state:
            advanceUntilIdle()
            updates.emit(ReadingMode.LEFT_TO_RIGHT)
            advanceUntilIdle()
            assertEquals(ReadingMode.LEFT_TO_RIGHT, env.vm.state.value.readingMode)
        }
}
