package me.manga.kira.presentation.details

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DetailsRedirectedHostTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val store = ViewModelStore()
    private val dispatchers =
        object : DispatcherProvider {
            override val main = dispatcher
            override val mainImmediate = dispatcher
            override val default = dispatcher
            override val io = dispatcher
            override val unconfined = dispatcher
        }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun unownedRedirectedHostRejection_allowsReadOnlyFetchWhileBlockingLibraryMutation() =
        runTest {
            val targetUrl = "https://fareeqx.com/series/hero"
            val locator = WorkLocator("Team X", targetUrl)
            val fetched =
                details(listOf(chapter("$targetUrl/1")))
                    .copy(api = "Team X", url = targetUrl, title = "Hero")
            val target = manga().copy(api = "Team X", url = targetUrl, title = "Hero")
            val fixture =
                DetailsIdentityFixture(
                    dispatchers = dispatchers,
                    owner = SavedWorkIdentity(41L, locator),
                    cached = null,
                    fetchResult = AppResult.Success(fetched),
                    options = VmFixtureOptions(),
                ).also { store.put("details", it.vm) }
            val error = AppError.Storage.Constraint("UNDECLARED_PAGE_HOST")
            fixture.saved.failure.value = error
            fixture.library.emitMembershipFailure(locator, error)

            fixture.vm.submit(DetailsIntent.OnEnter(target))

            assertEquals(1, fixture.fetch.fetchCount)
            assertEquals(fetched, fixture.vm.state.value.details)
            assertEquals(null, fixture.vm.state.value.error)
            assertEquals(error, fixture.vm.state.value.libraryError)
            assertFalse(fixture.vm.state.value.isInLibrary)

            fixture.vm.submit(DetailsIntent.OnToggleInLibrary)
            assertTrue(
                fixture.library.calls.none {
                    it.startsWith("addToLibrary") || it.startsWith("removeFromLibrary")
                },
            )
        }
}
