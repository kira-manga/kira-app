package me.manga.kira.navigation.routes

import me.manga.kira.core.error.AppError
import me.manga.kira.domain.model.backup.BackupImportResult
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.sources.SourceAccessState
import me.manga.kira.navigation.Screen
import me.manga.kira.navigation.sourceaccess.ExternalLinkAction
import me.manga.kira.navigation.sourceaccess.SourceActivationRequestRouter
import me.manga.kira.presentation.home.HomeState
import me.manga.kira.presentation.settings.SettingsDestination
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceAccessNavigationTest {
    @Test
    fun settings_complaint_destination_never_selects_mobile_admin() {
        SourceAccessState.entries.forEach { access ->
            assertEquals(
                Screen.ComplaintRework,
                settingsDestination(SettingsDestination.COMPLAINT, access, crashDiagnosticsEnabled = false),
            )
        }
    }

    @Test
    fun activation_router_validates_activation_and_add_repo_deep_links_with_seq_protection() {
        val router = SourceActivationRequestRouter()

        assertFalse(router.submit("https://example.com"))
        assertFalse(router.pending.value)
        assertNull(router.pendingLink.value)

        assertTrue(router.submit("  KIRAMANGA://activate  "))
        assertTrue(router.pending.value)
        val first = assertNotNull(router.pendingLink.value)
        assertEquals(ExternalLinkAction.ActivateDefaultBackend, first.action)

        // Newer add-repo deep link supersedes with a higher seq; consuming old seq must not erase it.
        assertTrue(router.submit("kiramanga://add-repo?url=https%3A%2F%2Fexample.org%2Frepo.json"))
        val second = assertNotNull(router.pendingLink.value)
        assertTrue(second.seq > first.seq)
        assertEquals(ExternalLinkAction.AddExternalRepo("https://example.org/repo.json"), second.action)
        router.consume(first.seq)
        assertEquals(second, router.pendingLink.value)
        router.consume(second.seq)
        assertNull(router.pendingLink.value)
        assertFalse(router.pending.value)

        // Universal-link add-repo (EN & AR) and strict HTTPS-only rejection.
        val addRepoLink =
            "https://kiramanga.me/ar/add-repo?url=https%3A%2F%2Fcommunity.example.org%2Findex.json"
        assertTrue(router.submit(addRepoLink))
        assertEquals(
            ExternalLinkAction.AddExternalRepo("https://community.example.org/index.json"),
            router.pendingLink.value?.action,
        )
        router.consume()
        assertFalse(router.submit("kiramanga://add-repo?url=http%3A%2F%2Fexample.org%2Frepo.json"))
        assertFalse(router.submit("kiramanga://add-repo?url=https%3A%2F%2F127.0.0.1%2Frepo.json"))
        assertFalse(router.submit("kiramanga://add-repo?url=https%3A%2F%2Flocalhost%2Frepo.json"))
        assertNull(router.pendingLink.value)
    }

    @Test
    fun settings_always_routes_directly_to_sources_management() {
        assertEquals(
            Screen.RepoSettings(isFirstOpen = false),
            sourceManagementDestination(SourceAccessState.LOCKED),
        )
        assertEquals(
            Screen.RepoSettings(isFirstOpen = false),
            sourceManagementDestination(SourceAccessState.ACTIVATED),
        )
    }

    @Test
    fun settings_crash_diagnostics_route_is_fail_closed() {
        assertNull(
            settingsDestination(
                destination = SettingsDestination.CRASH_DIAGNOSTICS,
                sourceAccessState = SourceAccessState.LOCKED,
                crashDiagnosticsEnabled = false,
            ),
        )
        assertEquals(
            Screen.CrashDiagnostics,
            settingsDestination(
                destination = SettingsDestination.CRASH_DIAGNOSTICS,
                sourceAccessState = SourceAccessState.LOCKED,
                crashDiagnosticsEnabled = true,
            ),
        )
    }

    @Test
    fun settings_source_catalog_diagnostics_is_always_read_only_reachable() {
        assertEquals(
            Screen.SourceCatalogDiagnostics,
            settingsDestination(
                destination = SettingsDestination.SOURCE_CATALOG,
                sourceAccessState = SourceAccessState.LOCKED,
                crashDiagnosticsEnabled = false,
            ),
        )
    }

    @Test
    fun home_fallback_requires_typed_no_source_error_and_empty_feed() {
        val noSources = HomeState(feedError = AppError.Validation.NoEnabledSources())

        assertTrue(shouldShowNoSourceFallback(noSources))
        assertFalse(
            shouldShowNoSourceFallback(
                HomeState(feedError = AppError.Network.NoConnectivity()),
            ),
        )
        assertFalse(
            shouldShowNoSourceFallback(
                noSources.copy(feed = listOf(sampleFeedItem())),
            ),
        )
    }

    @Test
    fun only_successful_imports_launched_from_start_flow_complete_onboarding() {
        val success =
            BackupImportResult(
                mangasAdded = 1,
                mangasMerged = 0,
                chaptersAdded = 2,
                chaptersMerged = 0,
                downloadsRestored = 1,
                historyMerged = 0,
            )

        assertFalse(shouldCompleteStartFlowOnImport(requestedFromStartFlow = true, importResult = null))
        assertFalse(shouldCompleteStartFlowOnImport(requestedFromStartFlow = false, importResult = success))
        assertTrue(shouldCompleteStartFlowOnImport(requestedFromStartFlow = true, importResult = success))
    }

    private fun sampleFeedItem() =
        HomeFeedItem(
            api = "api",
            language = "en",
            title = "Existing",
            url = "https://example.com/manga",
            coverUrl = "",
            rating = null,
            genres = emptyList(),
            recentChapters = emptyList(),
        )
}
