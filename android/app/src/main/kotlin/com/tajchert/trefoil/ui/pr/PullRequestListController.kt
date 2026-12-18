/* Pull request list, search and paste-a-link behaviour adapted from T3 Code mobile `features/pull-requests`
 * and `pullRequests.list` (MIT) @ 53262fd9d93. Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.pr

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.PrBrowseFailure
import com.tajchert.trefoil.core.model.PrInvolvement
import com.tajchert.trefoil.core.model.PrLink
import com.tajchert.trefoil.core.model.PrListEntry
import com.tajchert.trefoil.core.model.PrListPage
import com.tajchert.trefoil.core.model.PrListProjectError
import com.tajchert.trefoil.core.model.PrListProvider
import com.tajchert.trefoil.core.model.PrListQuery
import com.tajchert.trefoil.core.model.PrListState
import com.tajchert.trefoil.core.model.PullRequestBrowseException
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.core.model.ThreadPullRequest
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.parsePullRequestUrl
import com.tajchert.trefoil.core.model.sortedForList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal const val PR_LIST_PAGE_SIZE = 50
internal const val PR_LIST_DEBOUNCE_MILLIS = 300L
/** Upstream caps `query` at 200 characters. */
internal const val PR_LIST_MAX_SEARCH = 200

/** What the PR list shows. Rows held across a failed refresh stay visible beside [failureMessage]. */
internal data class PrListUiState(
    val query: PrListQuery = PrListQuery(),
    val entries: List<PrListEntry> = emptyList(),
    val providers: List<PrListProvider> = emptyList(),
    val errors: List<PrListProjectError> = emptyList(),
    val nextCursors: Map<String, String> = emptyMap(),
    val truncated: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    /** A first page has been answered for the current query. */
    val loaded: Boolean = false,
    val failure: PrBrowseFailure? = null,
    val failureMessage: String? = null,
    val moreFailure: String? = null,
    /** The text field holds a recognised pull request link; it is opened, not searched. */
    val pastedLink: PrLink? = null,
    val openingLink: Boolean = false,
    val linkError: String? = null,
    /** The pull request the user opened (from a row or a link); the host shows its panel. */
    val opened: ThreadPullRequest? = null,
    /** The text field's current content (not debounced). */
    val text: String = "",
) {
    val hasMore: Boolean get() = nextCursors.isNotEmpty()
    val canLoadMore: Boolean get() = loaded && !loading && !loadingMore && hasMore && moreFailure == null && failure == null
}

/**
 * One open pull request list for one machine. Reads only (`pullRequests.list`, which also maps a pasted link to a project);
 * every result is applied only while the machine is still the connected one, so a switch or a drop never shows another
 * machine's pull requests. Search text is debounced; nothing here logs titles, search text or links.
 */
internal class PullRequestListController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    val environmentId: String,
    private val debounceMillis: Long = PR_LIST_DEBOUNCE_MILLIS,
) {
    private val _state = MutableStateFlow(PrListUiState())
    val state: StateFlow<PrListUiState> = _state.asStateFlow()

    private var generation = 0
    private var loadJob: Job? = null
    private var debounceJob: Job? = null
    private var linkJob: Job? = null
    private var watchJob: Job? = null
    private var closed = false

    /** Whether the list's machine is still the connected one with pull request support. Safe from any thread. */
    fun isLive(state: ClientState = client.state.value): Boolean =
        !closed && state.connection == ConnectionStatus.Connected && state.environment?.id == environmentId && state.pullRequestsSupported

    fun start() {
        if (watchJob == null) {
            // A drop shows the offline note and cancels loads; coming back reads the first page again.
            watchJob = scope.launch {
                client.state.map { isLive(it) }.distinctUntilChanged().collect { live -> if (live) loadFirst() else goOffline() }
            }
        }
    }

    fun close() {
        closed = true
        generation++
        watchJob?.cancel(); loadJob?.cancel(); debounceJob?.cancel(); linkJob?.cancel()
    }

    fun setState(state: PrListState) = changeQuery { it.copy(state = state) }
    fun setInvolvement(involvement: PrInvolvement) = changeQuery { it.copy(involvement = involvement) }
    fun setProject(projectId: String?) = changeQuery { it.copy(projectId = projectId) }

    /** Applies the typed [text]: a recognised pull request link is kept for [openPastedLink]; anything else searches after the debounce. */
    fun setSearch(text: String) {
        val typed = text.take(PR_LIST_MAX_SEARCH * 2)
        val link = parsePullRequestUrl(typed)
        _state.update { it.copy(text = typed, pastedLink = link, linkError = null) }
        val search = if (link != null) "" else typed.trim().take(PR_LIST_MAX_SEARCH)
        debounceJob?.cancel()
        if (search == _state.value.query.search) return
        debounceJob = scope.launch {
            if (debounceMillis > 0) delay(debounceMillis)
            changeQuery { it.copy(search = search) }
        }
    }

    private fun changeQuery(change: (PrListQuery) -> PrListQuery) {
        val next = change(_state.value.query)
        if (next == _state.value.query && _state.value.loaded) return
        cancelLoad()
        // Rows of the old query stay until the new answer; their cursors belong to the old query and must not be followed.
        _state.update { it.copy(query = next, nextCursors = emptyMap(), loaded = false, loading = false, loadingMore = false, failure = null, failureMessage = null, moreFailure = null) }
        if (isLive()) loadFirst() else goOffline()
    }

    fun refresh() { if (isLive()) loadFirst() else goOffline() }

    private fun cancelLoad() { generation++; loadJob?.cancel(); loadJob = null }

    private fun goOffline() {
        cancelLoad()
        _state.update { it.copy(loading = false, loadingMore = false, openingLink = false, failure = PrBrowseFailure.Offline, failureMessage = failureText(PrBrowseFailure.Offline)) }
    }

    private fun loadFirst() {
        cancelLoad()
        val gen = generation
        val query = _state.value.query
        _state.update { it.copy(loading = true, loadingMore = false, failure = null, failureMessage = null, moreFailure = null) }
        loadJob = scope.launch {
            try {
                val page = client.pullRequestList(query, null, PR_LIST_PAGE_SIZE)
                ensureActive()
                if (gen != generation || !isLive()) return@launch
                _state.update { applyFirst(it, page) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (gen != generation) return@launch
                val failure = (e as? PullRequestBrowseException)?.failure ?: PrBrowseFailure.Unavailable
                _state.update { it.copy(loading = false, failure = failure, failureMessage = failureText(failure)) }
            }
        }
    }

    fun loadMore() {
        val held = _state.value
        if (!held.canLoadMore || !isLive()) return
        val gen = generation
        _state.update { it.copy(loadingMore = true, moreFailure = null) }
        loadJob = scope.launch {
            try {
                val page = client.pullRequestList(held.query, held.nextCursors, PR_LIST_PAGE_SIZE)
                ensureActive()
                if (gen != generation || !isLive()) return@launch
                _state.update { applyMore(it, page) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (gen != generation) return@launch
                val failure = (e as? PullRequestBrowseException)?.failure ?: PrBrowseFailure.Unavailable
                _state.update { it.copy(loadingMore = false, moreFailure = failureText(failure)) }
            }
        }
    }

    /** Retries a failed load-more only. */
    fun retryMore() {
        _state.update { it.copy(moreFailure = null) }
        loadMore()
    }

    /** Opens a listed pull request; the row already carries what the panel shows before `detail` arrives. */
    fun open(entry: PrListEntry) {
        _state.update { it.copy(opened = ThreadPullRequest(entry.key, entry.url, "list", entry.snapshot())) }
    }

    /** Maps the pasted link to a project of the machine and opens its panel; the panel's `pullRequests.detail` validates it. */
    fun openPastedLink() {
        val link = _state.value.pastedLink ?: return
        if (_state.value.openingLink) return
        if (!isLive()) { goOffline(); return }
        linkJob?.cancel()
        _state.update { it.copy(openingLink = true, linkError = null) }
        linkJob = scope.launch {
            try {
                val key: PullRequestKey = client.resolvePullRequestLink(link)
                ensureActive()
                if (closed || !isLive()) return@launch
                _state.update { it.copy(openingLink = false, opened = ThreadPullRequest(key, pastedUrl(it, link), "link", null)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val failure = (e as? PullRequestBrowseException)?.failure ?: PrBrowseFailure.Unavailable
                _state.update { it.copy(openingLink = false, linkError = linkFailureText(failure)) }
            }
        }
    }

    fun closeOpened() { _state.update { it.copy(opened = null) } }

    private fun pastedUrl(held: PrListUiState, link: PrLink): String {
        val text = held.text.trim()
        return if (text.isNotEmpty() && parsePullRequestUrl(text) == link) text else "https://${link.host}/${link.repository}/pull/${link.number}"
    }

    internal companion object {
        fun applyFirst(held: PrListUiState, page: PrListPage): PrListUiState = held.copy(
            entries = page.entries.sortedForList(), providers = page.providers, errors = page.errors, nextCursors = page.nextCursors,
            truncated = page.truncated, loading = false, loadingMore = false, loaded = true, failure = null, failureMessage = null, moreFailure = null,
        )

        /** Appends [page] to the held rows (a row already held is replaced), sorts the whole list again, and follows its cursors. */
        fun applyMore(held: PrListUiState, page: PrListPage): PrListUiState {
            val byKey = LinkedHashMap<PullRequestKey, PrListEntry>()
            held.entries.forEach { byKey[it.key] = it }
            page.entries.forEach { byKey[it.key] = it }
            val errors = (held.errors + page.errors).distinctBy { it.projectId to it.message }
            return held.copy(
                entries = byKey.values.toList().sortedForList(), errors = errors, nextCursors = page.nextCursors,
                truncated = held.truncated || page.truncated, loadingMore = false, moreFailure = null,
            )
        }

        fun failureText(failure: PrBrowseFailure): String = when (failure) {
            PrBrowseFailure.NotSupported -> "This machine does not support pull request lists."
            PrBrowseFailure.Offline -> "Reconnect to see pull requests."
            PrBrowseFailure.NoProject -> "None of this machine's projects can list pull requests."
            PrBrowseFailure.NotFound -> "That pull request was not found."
            PrBrowseFailure.Unavailable -> "The machine could not list pull requests."
            PrBrowseFailure.Rejected -> "The machine rejected the request."
            PrBrowseFailure.Unanswered -> "The machine did not answer. Try again."
        }

        fun linkFailureText(failure: PrBrowseFailure): String = when (failure) {
            PrBrowseFailure.NoProject -> "No project on this machine uses that code host."
            else -> failureText(failure)
        }
    }
}

/**
 * Hands the UI a [PullRequestListController] for one machine. Created once with the view model scope and the client, like
 * the Files browser's coordinator.
 */
class PullRequestListCoordinator(private val scope: CoroutineScope, private val client: TrefoilClient) {
    internal fun open(environmentId: String): PullRequestListController = PullRequestListController(scope, client, environmentId)
}
