package me.manga.kira.presentation.search

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.onFailure
import me.manga.kira.core.result.onSuccess
import me.manga.kira.domain.model.filters.FilterSelections
import me.manga.kira.domain.model.filters.SourceFilter
import me.manga.kira.domain.model.home.HomeFeedItem
import me.manga.kira.domain.model.home.feedKey
import me.manga.kira.domain.usecase.home.LoadSearchFiltersUseCase
import me.manga.kira.domain.usecase.home.SearchAllReposUseCase
import me.manga.kira.domain.usecase.home.SearchSourceUseCase
import me.manga.kira.presentation.cloudflare.CloudflareRecovery
import me.manga.kira.presentation.cloudflare.CloudflareRecoveryBudget
import me.manga.kira.presentation.cloudflare.isCloudflareChallenge
import me.manga.kira.presentation.mvi.MviViewModel
import me.manga.kira.presentation.mvi.UiState

/**
 * Search overlay ViewModel: one ordered [SourceFilter] pipeline for standard and custom filters,
 * generic and legacy sources alike. Loads publish only while their generation remains current.
 *
 * Strict MVI; depends only on H1 `:domain` search use cases (DIP); Compose-free.
 *
 * Concurrency posture:
 *  - [singleSearchJob] is the single-flight single-source search (cancel-and-replace).
 *  - [multiSearchJob] is the multi-repo fan-out *collection* job. A new query (or a mode switch
 *    onto MULTI) cancels the prior collection so a stale fan-out can't keep pushing results for an
 *    abandoned query — the locked decision (4) "multi-repo fan-out cancels previous query".
 *
 * Filter-state invariants (pinned by SearchViewModelFilterTest):
 *  - selections are reconciled against every freshly loaded filter list — unknown ids and unknown
 *    option values are dropped, defaults seed untouched filters — so a source switch (close →
 *    reopen on another source) can never leak incompatible values;
 *  - [SearchIntent.OnResetFilters] deterministically restores the declared defaults;
 *  - selections live in MVI state, so they survive recomposition by construction;
 *  - a source with no filters keeps plain search untouched.
 */
class SearchViewModel(
    private val searchSource: SearchSourceUseCase,
    private val searchAllRepos: SearchAllReposUseCase,
    private val loadFilters: LoadSearchFiltersUseCase,
) : MviViewModel<SearchState, SearchIntent, SearchEffect>(
        initialState = SearchState(),
    ) {
    private var singleSearchJob: Job? = null
    private var multiSearchJob: Job? = null
    private var filterLoadGeneration = 0L
    private var singleSearchGeneration = 0L
    private val challengeRecovery = CloudflareRecovery<Unit>()
    private val challengeBudget = CloudflareRecoveryBudget<Unit>()
    private var pendingChallengeTarget: Pair<String, String>? = null

    fun cloudflareRecoveryRequestId(
        url: String,
        api: String,
    ): String? {
        val requestId = if (url.isBlank() || api.isBlank()) null else challengeRecovery.requestId
        return if (requestId == null) {
            null
        } else {
            val target = api to url
            val bound = pendingChallengeTarget
            if (bound == null) {
                pendingChallengeTarget = target
                requestId
            } else {
                requestId.takeIf { bound == target }
            }
        }
    }

    /**
     * Snapshot of the last-executed single-source search parameters, so the error pane's Retry can
     * re-run the EXACT failed search (a filter browse runs with a blank query, which the
     * blank-query guard in [runSearch] would otherwise treat as "clear to idle").
     */
    private data class SingleSearchParams(
        val query: String,
        val selections: FilterSelections,
    )

    private var lastSingleSearch: SingleSearchParams? = null

    override suspend fun handle(intent: SearchIntent) {
        when (intent) {
            SearchIntent.OnLoadFilters -> onLoadFilters()
            is SearchIntent.OnQueryChange -> onQueryChange(intent.query)
            SearchIntent.OnSubmit -> onSubmit()
            SearchIntent.OnRetrySingle -> onRetrySingle()
            is SearchIntent.OnModeTabChange -> onModeTabChange(intent.mode)
            is SearchIntent.OnFilterChange -> onFilterChange(intent.filterId, intent.values)
            is SearchIntent.OnApplyFilterDrafts -> onApplyFilterDrafts(intent.drafts)
            SearchIntent.OnResetFilters -> onResetFilters()
            is SearchIntent.OnMangaClick ->
                emit(
                    SearchEffect.NavigateToDetails(
                        api = intent.item.api,
                        language = intent.item.language,
                        title = intent.item.title,
                        mangaUrl = intent.item.url,
                        coverUrl = intent.item.coverUrl,
                        rating = intent.item.rating,
                        genres = intent.item.genres,
                    ),
                )
            SearchIntent.OnClose -> onClose()
            is SearchIntent.OnCloudflareSolverReturned -> onCloudflareSolverReturned(intent.requestId)
        }
    }

    private suspend fun onLoadFilters() {
        val generation = ++filterLoadGeneration
        // Withhold stale descriptors during reload while clearing any prior source's Cloudflare
        // recovery state so stale drafts from the previous source can never be applied.
        challengeRecovery.clear()
        challengeBudget.clear()
        pendingChallengeTarget = null
        updateState { it.copy(filters = emptyList()) }
        loadFilters()
            .onSuccess { filters ->
                if (generation != filterLoadGeneration) return@onSuccess
                updateState {
                    it.copy(
                        filters = filters,
                        selections = SearchFilterSelections.reconcile(filters, it.selections),
                    )
                }
            }.onFailure { error ->
                if (generation == filterLoadGeneration) emit(SearchEffect.ShowError(error))
            }
    }

    /**
     * S-6 (native parity): closing the search overlay also wipes the query (native `SearchAppBar`
     * navigation-icon `onClick = { onToggleSearch(); onQueryChange("") }`). Reset the query, both
     * result surfaces, and filter descriptors/selections so re-opening search starts blank — and
     * cancel any in-flight searches so a stale collector can't push results into the cleared state.
     */
    private suspend fun onClose() {
        filterLoadGeneration++
        singleSearchGeneration++
        singleSearchJob?.cancel()
        multiSearchJob?.cancel()
        lastSingleSearch = null
        challengeRecovery.clear()
        challengeBudget.clear()
        pendingChallengeTarget = null
        updateState {
            it.copy(
                query = "",
                single = UiState.Success(emptyList()),
                multi = emptyMap(),
                isMultiLoading = false,
                filters = emptyList(),
                selections = emptyMap(),
                hasSearched = false,
            )
        }
        emit(SearchEffect.Close)
    }

    private fun onQueryChange(query: String) {
        // #16 SUBMIT-DRIVEN (native parity): typing only updates the query text; the search fires on
        // IME submit ([SearchIntent.OnSubmit]), not on every keystroke. This matches native, where
        // the field commits the query on the keyboard search action rather than live-searching.
        updateState { it.copy(query = query) }
    }

    private fun onSubmit() {
        // #16: run the mode-aware search for the current query on explicit submit. A typed query is a
        // fresh PLAIN single-source search (the filter selections stay filter-sheet display state
        // only — the F2 regression guard); MULTI submits fan out across repos.
        runSearch(state.value.query, state.value.mode, plainSingle = true)
    }

    /**
     * Re-run the single-source search that just failed (the error pane's Retry). Replays the exact
     * recorded parameters of the last single search — including the deliberately-blank query of a
     * filter browse — so Retry actually re-runs that browse instead of routing through the
     * blank-query guard and silently clearing the error to the pristine idle surface (aNum 5).
     */
    private fun onRetrySingle() {
        val params =
            lastSingleSearch ?: run {
                // No single search has run yet — fall back to a plain submit of the current query.
                onSubmit()
                return
            }
        runSingleSearch(params.query, selectionsOverride = params.selections)
    }

    private fun onModeTabChange(mode: SearchModeTab) {
        // #16: switching the single/multi tab is VIEW-ONLY — it does not fire a search. The already-
        // fetched results for each mode stay shown; the next submit fans out per the selected mode.
        updateState { it.copy(mode = mode) }
    }

    /**
     * A filter value changed in the sheet — IMMEDIATE-APPLY (native parity with the legacy
     * genre/sort taps: the search fires the instant the value changes; the sheet stays open).
     *
     * Legacy-parity quirk preserved: a non-empty change to the standard `genres` filter runs a
     * genre BROWSE with a blank text query (native `startSearch(GENRES(genres, query = ""))`).
     * Every other filter keeps the live query. With no active selection left and a blank query the
     * surface resets to idle (the legacy genre-clear behavior).
     */
    private fun onFilterChange(
        filterId: String,
        values: List<String>,
    ) {
        val filter = state.value.filters.firstOrNull { it.id == filterId } ?: return // unknown id — ignore
        val pruned = SearchFilterSelections.prune(filter, values)
        updateState { it.copy(selections = it.selections + (filterId to pruned)) }
        runFilterSearch(if (filterId == "genres" && pruned.isNotEmpty()) "" else state.value.query)
    }

    private fun onApplyFilterDrafts(drafts: Map<String, String>) {
        val held = state.value.selections
        updateState {
            it.copy(selections = SearchFilterSelections.mergeDrafts(it.filters, it.selections, drafts))
        }
        if (state.value.selections != held) runFilterSearch()
    }

    /** Deterministic reset: every filter back to its declared defaults, then re-run like a change. */
    private fun onResetFilters() {
        updateState { it.copy(selections = SearchFilterSelections.reconcile(it.filters, emptyMap())) }
        runFilterSearch()
    }

    private fun runFilterSearch(query: String = state.value.query) {
        val selections = state.value.selections
        if (selections.values.any { it.isNotEmpty() }) {
            runSingleSearch(query)
        } else {
            runSearch(query, SearchModeTab.SINGLE)
        }
    }

    /**
     * Dispatch a search for [query] in [mode]. Always cancels BOTH in-flight jobs first so a mode
     * switch or a new query never leaves a stale collector running (cancel-previous-query, locked
     * decision 4 for the multi fan-out; symmetric guard for the single source). [plainSingle]
     * forces an EMPTY selection set for the single-source path (the F2 submit guard).
     */
    private fun runSearch(
        query: String,
        mode: SearchModeTab,
        plainSingle: Boolean = false,
    ) {
        singleSearchGeneration++
        singleSearchJob?.cancel()
        multiSearchJob?.cancel()
        if (query.isBlank()) {
            // A blank submit/clear is not a search — reset to the pristine idle surface.
            updateState {
                it.copy(
                    single = UiState.Success(emptyList()),
                    multi = emptyMap(),
                    isMultiLoading = false,
                    hasSearched = false,
                )
            }
            return
        }
        when (mode) {
            SearchModeTab.SINGLE ->
                runSingleSearch(query, selectionsOverride = if (plainSingle) FilterSelections.EMPTY else null)
            SearchModeTab.MULTI -> runMultiSearch(query)
        }
    }

    /**
     * Run a single-source search for [query]. [selectionsOverride] forces a specific selection set
     * (the plain-submit F2 guard passes [FilterSelections.EMPTY]; Retry replays the recorded set);
     * `null` sends the current sheet selections, including explicitly cleared entries.
     */
    private fun runSingleSearch(
        query: String,
        selectionsOverride: FilterSelections? = null,
    ) {
        val generation = ++singleSearchGeneration
        singleSearchJob?.cancel()
        challengeRecovery.invalidate(Unit)
        pendingChallengeTarget = null
        updateState { it.copy(single = UiState.Loading, hasSearched = true) }
        val selections =
            selectionsOverride
                ?: FilterSelections(state.value.selections)
        // Record the resolved parameters so the error pane's Retry ([onRetrySingle]) can replay this
        // exact search (incl. the deliberately-blank query of a filter browse).
        lastSingleSearch = SingleSearchParams(query = query, selections = selections)
        singleSearchJob =
            launchSafely {
                searchSource(query = query, selections = selections)
                    .onSuccess { items ->
                        if (generation != singleSearchGeneration) return@onSuccess
                        challengeBudget.recovered(Unit)
                        updateState { it.copy(single = UiState.Success(items.distinctBy(HomeFeedItem::feedKey))) }
                    }.onFailure { error ->
                        if (generation != singleSearchGeneration) return@onFailure
                        updateState { it.copy(single = UiState.Error(error)) }
                        if (
                            error.isCloudflareChallenge() &&
                            challengeRecovery.request(Unit) { challengeBudget.acquire(Unit) }
                        ) {
                            pendingChallengeTarget = null
                            emit(SearchEffect.SolveCloudflareChallenge())
                        } else {
                            emit(SearchEffect.ShowError(error))
                        }
                    }
            }
    }

    private fun onCloudflareSolverReturned(requestId: String) {
        if (challengeRecovery.consume(requestId) == null) return
        pendingChallengeTarget = null
        onRetrySingle()
    }

    private fun runMultiSearch(query: String) {
        updateState { it.copy(multi = emptyMap(), isMultiLoading = true, hasSearched = true) }
        multiSearchJob =
            searchAllRepos(query)
                .onEach { perRepo ->
                    val projected =
                        perRepo.mapValues { (_, result) ->
                            when (result) {
                                // null = that repo is still fetching → per-source spinner (RepoSection's
                                // Loading branch), instead of an empty-success "no results" while loading.
                                null -> UiState.Loading
                                is me.manga.kira.core.result.AppResult.Success ->
                                    UiState.Success(result.value.distinctBy(HomeFeedItem::feedKey))
                                is me.manga.kira.core.result.AppResult.Failure ->
                                    UiState.Error(result.error)
                            }
                        }
                    updateState { it.copy(multi = projected, isMultiLoading = false) }
                }.catch { t ->
                    val error = AppError.Unexpected(message = t.message ?: "search failed", cause = t)
                    // A flow-level throw bypasses the per-repo mapping above, so any tile still projected
                    // UiState.Loading at this point would spin forever. Resolve those stuck spinners to the
                    // error slot (repos that already succeeded/failed keep their resolved state).
                    updateState { s ->
                        s.copy(
                            isMultiLoading = false,
                            multi =
                                s.multi.mapValues { (_, value) ->
                                    if (value is UiState.Loading) UiState.Error(error) else value
                                },
                        )
                    }
                    emit(SearchEffect.ShowError(error))
                }.launchIn(viewModelScope)
    }

    override fun onUnhandledError(
        throwable: Throwable,
        intent: SearchIntent?,
    ) {
        super.onUnhandledError(throwable, intent)
        val error = AppError.Unexpected(message = throwable.message ?: "search failed", cause = throwable)
        updateState { s ->
            s.copy(
                isMultiLoading = false,
                single = if (s.single is UiState.Loading) UiState.Error(error) else s.single,
                multi =
                    s.multi.mapValues { (_, value) ->
                        if (value is UiState.Loading) UiState.Error(error) else value
                    },
            )
        }
    }
}
