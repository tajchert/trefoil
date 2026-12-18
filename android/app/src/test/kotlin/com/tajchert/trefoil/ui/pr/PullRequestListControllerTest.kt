package com.tajchert.trefoil.ui.pr

import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.PrActor
import com.tajchert.trefoil.core.model.PrArtifact
import com.tajchert.trefoil.core.model.PrArtifactsPage
import com.tajchert.trefoil.core.model.PrBrowseFailure
import com.tajchert.trefoil.core.model.PrLink
import com.tajchert.trefoil.core.model.PrListEntry
import com.tajchert.trefoil.core.model.PrListPage
import com.tajchert.trefoil.core.model.PrListProjectError
import com.tajchert.trefoil.core.model.PrListProvider
import com.tajchert.trefoil.core.model.PrListQuery
import com.tajchert.trefoil.core.model.PrListState
import com.tajchert.trefoil.core.model.PrMergeQueue
import com.tajchert.trefoil.core.model.PrMergeQueueState
import com.tajchert.trefoil.core.model.PrMergeability
import com.tajchert.trefoil.core.model.PrState
import com.tajchert.trefoil.core.model.PullRequestBrowseException
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.core.model.SavedEnvironment
import com.tajchert.trefoil.core.model.TrefoilClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixture data only: fake repositories and titles, never a real pull request. */
class PullRequestListControllerTest {
    private fun entry(number: Int, updatedAt: String, repository: String = "acme/app", title: String = "Change $number") = PrListEntry(
        key = PullRequestKey("p1", "github.com", repository, number), projectTitle = "App", url = "https://github.com/$repository/pull/$number",
        title = title, author = PrActor("ada"), headRef = "feature", baseRef = "main", state = PrState.Open, isDraft = false,
        mergeability = PrMergeability.Mergeable, createdAt = "2026-01-01T00:00:00Z", updatedAt = updatedAt, viewerReviewRequested = false,
        labels = emptyList(), reviewDecision = null, checksState = null,
    )

    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(
            ClientState(
                connection = ConnectionStatus.Connected,
                environment = SavedEnvironment("e1", "Mac", "http://10.0.0.2:3773", "token"),
                pullRequestsSupported = true,
            ),
        )
        val queries = mutableListOf<PrListQuery>()
        val cursorsAsked = mutableListOf<Map<String, String>?>()
        var pages: (PrListQuery, Map<String, String>?) -> PrListPage = { _, _ -> PrListPage(emptyList(), emptyList(), emptyList(), false, emptyMap()) }
        var failure: PrBrowseFailure? = null
        var gate: CompletableDeferred<Unit>? = null
        var resolved: PullRequestKey? = PullRequestKey("p1", "github.com", "acme/app", 7)
        var resolveFailure: PrBrowseFailure? = null
        /** The partial list result a failure carries. */
        var failureResult: PrListPage? = null
        var resolveGate: CompletableDeferred<Unit>? = null
        val links = mutableListOf<PrLink>()
        override suspend fun pullRequestList(query: PrListQuery, cursors: Map<String, String>?, limit: Int): PrListPage {
            queries += query; cursorsAsked += cursors
            gate?.await()
            failure?.let { throw PullRequestBrowseException(it, "x", failureResult) }
            return pages(query, cursors)
        }
        override suspend fun resolvePullRequestLink(link: PrLink): PullRequestKey {
            links += link
            // Answers even after the caller gave up, as a late reply would.
            withContext(NonCancellable) { resolveGate?.await() }
            resolveFailure?.let { throw PullRequestBrowseException(it, "x", failureResult) }
            return resolved!!
        }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private fun controller(fake: Fake, scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined), debounce: Long = 0) =
        PullRequestListController(scope, fake, "e1", debounce)

    private fun page(vararg entries: PrListEntry, next: Map<String, String> = emptyMap(), errors: List<PrListProjectError> = emptyList(), truncated: Boolean = false) =
        PrListPage(entries.toList(), emptyList(), errors, truncated, next)

    @Test fun startLoadsTheFirstPageSortedNewestFirst() {
        val fake = Fake()
        fake.pages = { _, _ -> page(entry(1, "2026-02-01T00:00:00Z"), entry(2, "2026-03-01T00:00:00Z")) }
        val c = controller(fake)
        c.start()
        val s = c.state.value
        assertTrue(s.loaded); assertFalse(s.loading)
        assertEquals(listOf(2, 1), s.entries.map { it.key.number })
    }

    @Test fun changingTheFilterReadsFromPageOneWithTheNewQuery() {
        val fake = Fake()
        fake.pages = { q, _ -> if (q.state == PrListState.Merged) page(entry(9, "2026-02-01T00:00:00Z")) else page(entry(1, "2026-02-01T00:00:00Z"), next = mapOf("github.com" to "c2")) }
        val c = controller(fake)
        c.start()
        assertTrue(c.state.value.hasMore)
        c.setState(PrListState.Merged)
        assertEquals(PrListState.Merged, fake.queries.last().state)
        assertNull(fake.cursorsAsked.last())
        assertEquals(listOf(9), c.state.value.entries.map { it.key.number })
        assertFalse(c.state.value.hasMore)
    }

    @Test fun loadMoreAppendsDedupesAndSortsAgain() {
        val fake = Fake()
        fake.pages = { _, cursors ->
            if (cursors == null) page(entry(1, "2026-02-01T00:00:00Z"), entry(2, "2026-01-05T00:00:00Z"), next = mapOf("github.com" to "c2"))
            else page(entry(2, "2026-01-06T00:00:00Z"), entry(3, "2026-03-01T00:00:00Z"))
        }
        val c = controller(fake)
        c.start()
        c.loadMore()
        assertEquals(mapOf("github.com" to "c2"), fake.cursorsAsked.last())
        assertEquals(listOf(3, 1, 2), c.state.value.entries.map { it.key.number })
        assertEquals("2026-01-06T00:00:00Z", c.state.value.entries.last().updatedAt)
        assertFalse(c.state.value.hasMore)
    }

    @Test fun aFailedLoadMoreKeepsTheRowsAndOffersARetry() {
        val fake = Fake()
        fake.pages = { _, cursors -> if (cursors == null) page(entry(1, "2026-02-01T00:00:00Z"), next = mapOf("github.com" to "c2")) else throw PullRequestBrowseException(PrBrowseFailure.Unavailable, "x") }
        val c = controller(fake)
        c.start()
        c.loadMore()
        assertEquals(1, c.state.value.entries.size)
        assertNotNull(c.state.value.moreFailure)
        assertFalse(c.state.value.canLoadMore)
        fake.pages = { _, _ -> page(entry(2, "2026-03-01T00:00:00Z")) }
        c.retryMore()
        assertEquals(listOf(2, 1), c.state.value.entries.map { it.key.number })
        assertNull(c.state.value.moreFailure)
    }

    @Test fun oneProjectsErrorStaysBesideTheOthersRows() {
        val fake = Fake()
        fake.pages = { _, _ -> page(entry(1, "2026-02-01T00:00:00Z"), errors = listOf(PrListProjectError("p2", "Broken", "gh failed")), truncated = true) }
        val c = controller(fake)
        c.start()
        assertEquals(1, c.state.value.entries.size)
        assertEquals(listOf("Broken"), c.state.value.errors.map { it.projectTitle })
        assertTrue(c.state.value.truncated)
        assertNull(c.state.value.failure)
    }

    @Test fun aProjectReportsOneErrorAndLosesItWhenALaterPageReadsIt() {
        val fake = Fake()
        var more = 0
        fun error(project: String, message: String) = PrListProjectError(project, project, message)
        fake.pages = { _, cursors ->
            when {
                cursors == null -> page(entry(1, "2026-02-01T00:00:00Z"), next = mapOf("github.com" to "c2"), errors = listOf(error("p2", "first repo"), error("p2", "second repo")))
                ++more == 1 -> page(next = mapOf("github.com" to "c2"), errors = listOf(error("p3", "timed out"), error("p2", "again")))
                more == 2 -> page(next = mapOf("github.com" to "c2"), errors = listOf(error("p3", "timed out twice")))
                else -> page(entry(2, "2026-01-01T00:00:00Z"))
            }
        }
        val c = controller(fake)
        c.start()
        assertEquals(listOf("second repo"), c.state.value.errors.map { it.message })
        c.loadMore()
        assertEquals(listOf("p2" to "again", "p3" to "timed out"), c.state.value.errors.map { it.projectId to it.message })
        c.loadMore()
        // Unique per project (they key the rows); the first page's failed slice is never read again, so it stays.
        assertEquals(listOf("p2" to "second repo", "p3" to "timed out twice"), c.state.value.errors.map { it.projectId to it.message })
        c.loadMore()
        assertEquals(listOf("p2"), c.state.value.errors.map { it.projectId })
    }

    @Test fun aNewQueryNeverShowsTheOldRows() {
        val fake = Fake()
        fake.pages = { _, _ -> page(entry(1, "2026-02-01T00:00:00Z"), errors = listOf(PrListProjectError("p2", "Broken", "x")), truncated = true) }
        val c = controller(fake)
        c.start()
        fake.gate = CompletableDeferred()
        c.setState(PrListState.Merged)
        assertTrue(c.state.value.loading)
        assertTrue(c.state.value.entries.isEmpty()); assertTrue(c.state.value.errors.isEmpty()); assertFalse(c.state.value.truncated)
        fake.failure = PrBrowseFailure.Unanswered
        fake.gate!!.complete(Unit)
        assertTrue(c.state.value.entries.isEmpty())
        assertEquals(PrBrowseFailure.Unanswered, c.state.value.failure)
    }

    @Test fun aFailedListKeepsWhatTheHostsSaid() {
        val fake = Fake()
        fake.failure = PrBrowseFailure.Unavailable
        fake.failureResult = PrListPage(
            emptyList(), listOf(PrListProvider("github.com", "github", emptyList(), false, "Run gh auth login")),
            listOf(PrListProjectError("p1", "App", "not signed in")), false, emptyMap(),
        )
        val c = controller(fake)
        c.start()
        assertEquals(listOf("github.com: Run gh auth login"), c.state.value.providers.mapNotNull(::providerNote))
        assertEquals(listOf("App"), c.state.value.errors.map { it.projectTitle })
    }

    @Test fun aFailedLinkSaysWhatItsHostNeeds() {
        val fake = Fake()
        fake.resolveFailure = PrBrowseFailure.Unavailable
        fake.failureResult = PrListPage(
            emptyList(),
            listOf(PrListProvider("gitlab.com", "gitlab", emptyList(), false, "Run glab"), PrListProvider("github.com", "github", emptyList(), false, "Run gh auth login")),
            emptyList(), false, emptyMap(),
        )
        val c = controller(fake)
        c.start()
        c.setSearch("https://github.com/acme/app/pull/7")
        c.openPastedLink()
        assertEquals("${PullRequestListController.failureText(PrBrowseFailure.Unavailable)} github.com: Run gh auth login", c.state.value.linkError)
        fake.resolveFailure = PrBrowseFailure.NoProject
        c.openPastedLink()
        assertEquals("github.com: Run gh auth login", c.state.value.linkError)
    }

    @Test fun aLateAnswerForAReplacedLinkOpensNothing() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        fake.resolveGate = CompletableDeferred()
        c.setSearch("https://github.com/acme/app/pull/7")
        c.openPastedLink()
        c.setSearch("https://github.com/acme/app/pull/8")
        assertFalse(c.state.value.openingLink)
        fake.resolveGate!!.complete(Unit)
        assertNull(c.state.value.opened)
        assertNull(c.state.value.linkError)
    }

    @Test fun theCoordinatorKeepsAListUntilItIsClosed() {
        val fake = Fake()
        val coordinator = PullRequestListCoordinator(CoroutineScope(Dispatchers.Unconfined), fake)
        val first = coordinator.open("e1")
        first.start()
        assertTrue(first === coordinator.open("e1"))
        assertTrue(first.isLive())
        val other = coordinator.open("e2")
        assertFalse(first.isLive())
        coordinator.close()
        assertFalse(other === coordinator.open("e2"))
    }

    @Test fun aPullRequestWithoutArtifactsNeverShowsThatTab() {
        assertEquals(PrSection.Artifacts, shownSection("Artifacts", artifactsSupported = true))
        assertEquals(PrSection.Overview, shownSection("Artifacts", artifactsSupported = false))
        assertEquals(PrSection.Checks, shownSection("Checks", artifactsSupported = false))
        assertEquals(PrSection.Overview, shownSection("Gone", artifactsSupported = true))
    }

    @Test fun aFailedFirstPageShowsAMessageWithoutServerText() {
        val fake = Fake()
        fake.failure = PrBrowseFailure.Unanswered
        val c = controller(fake)
        c.start()
        assertEquals(PrBrowseFailure.Unanswered, c.state.value.failure)
        assertEquals(PullRequestListController.failureText(PrBrowseFailure.Unanswered), c.state.value.failureMessage)
        assertFalse(c.state.value.loading)
    }

    @Test fun goingOfflineCancelsTheReadAndComingBackReloads() {
        val fake = Fake()
        fake.gate = CompletableDeferred()
        fake.pages = { _, _ -> page(entry(1, "2026-02-01T00:00:00Z")) }
        val c = controller(fake)
        c.start()
        assertTrue(c.state.value.loading)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        assertEquals(PrBrowseFailure.Offline, c.state.value.failure)
        assertFalse(c.state.value.loading)
        fake.gate!!.complete(Unit)
        assertTrue(c.state.value.entries.isEmpty())
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected)
        assertEquals(listOf(1), c.state.value.entries.map { it.key.number })
        assertNull(c.state.value.failure)
    }

    @Test fun anotherMachineIsNeverLive() {
        val fake = Fake()
        val c = controller(fake)
        assertTrue(c.isLive())
        fake.state.value = fake.state.value.copy(environment = SavedEnvironment("e2", "Other", "http://10.0.0.3:3773", "token"))
        assertFalse(c.isLive())
        c.close()
        fake.state.value = fake.state.value.copy(environment = SavedEnvironment("e1", "Mac", "http://10.0.0.2:3773", "token"))
        assertFalse(c.isLive())
    }

    @Test fun searchWaitsForTheDebounceAndALinkIsNotSearched() = runTest {
        val fake = Fake()
        val c = controller(fake, CoroutineScope(StandardTestDispatcher(testScheduler)), debounce = 300)
        c.start(); advanceUntilIdle()
        val before = fake.queries.size
        c.setSearch("fix")
        advanceTimeBy(100)
        assertEquals(before, fake.queries.size)
        c.setSearch("fix bug")
        advanceTimeBy(299)
        assertEquals(before, fake.queries.size)
        advanceUntilIdle()
        assertEquals("fix bug", fake.queries.last().search)
        assertEquals(before + 1, fake.queries.size)
        c.setSearch("https://github.com/acme/app/pull/7")
        advanceUntilIdle()
        assertEquals(PrLink("github.com", "acme/app", 7), c.state.value.pastedLink)
        assertEquals("", fake.queries.last().search)
    }

    @Test fun openingAListedPullRequestCarriesTheRowSnapshot() {
        val fake = Fake()
        val c = controller(fake)
        val e = entry(5, "2026-02-01T00:00:00Z", title = "Add things")
        c.open(e)
        val opened = c.state.value.opened!!
        assertEquals(e.key, opened.key)
        assertEquals("Add things", opened.snapshot?.title)
        c.closeOpened()
        assertNull(c.state.value.opened)
    }

    @Test fun aPastedLinkResolvesToAProjectKeyAndOpensThePanel() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        c.setSearch("https://github.com/acme/app/pull/7")
        c.openPastedLink()
        assertEquals(listOf(PrLink("github.com", "acme/app", 7)), fake.links)
        val opened = c.state.value.opened!!
        assertEquals(PullRequestKey("p1", "github.com", "acme/app", 7), opened.key)
        assertEquals("https://github.com/acme/app/pull/7", opened.url)
        assertEquals("link", opened.source)
        assertFalse(c.state.value.openingLink)
    }

    @Test fun aLinkTheMachineCannotPlaceShowsAMessageAndOpensNothing() {
        val fake = Fake()
        fake.resolveFailure = PrBrowseFailure.NoProject
        val c = controller(fake)
        c.start()
        c.setSearch("https://gitlab.com/g/r/-/merge_requests/3")
        c.openPastedLink()
        assertNull(c.state.value.opened)
        assertEquals(PullRequestListController.linkFailureText(PrBrowseFailure.NoProject), c.state.value.linkError)
        assertFalse(c.state.value.openingLink)
    }

    @Test fun aLinkIsNotResolvedWhileOffline() {
        val fake = Fake()
        val c = controller(fake)
        c.start()
        c.setSearch("https://github.com/acme/app/pull/7")
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        c.openPastedLink()
        assertTrue(fake.links.isEmpty())
        assertEquals(PrBrowseFailure.Offline, c.state.value.failure)
    }

    @Test fun mergeQueueLabelNamesPositionAndState() {
        assertEquals("Queued (#2, waiting)", mergeQueueLabel(PrMergeQueue(PrMergeQueueState.Queued, 2)))
        assertEquals("Queued (#0, ready to merge)", mergeQueueLabel(PrMergeQueue(PrMergeQueueState.Mergeable, 0)))
        assertEquals("Queued (#1, locked)", mergeQueueLabel(PrMergeQueue(PrMergeQueueState.Locked, 1)))
        assertEquals("Queued (#3, cannot merge)", mergeQueueLabel(PrMergeQueue(PrMergeQueueState.Unmergeable, 3)))
        assertEquals("Queued (#4, awaiting checks)", mergeQueueLabel(PrMergeQueue(PrMergeQueueState.AwaitingChecks, 4)))
    }

    /* ---------- artifacts loader ---------- */

    private fun TestScope.artifacts(supported: Boolean = true, load: suspend (Int) -> PrArtifactsPage, html: suspend (Int, String, Int) -> String = { _, _, _ -> "<p>x</p>" }) =
        PrArtifactsLoader(CoroutineScope(StandardTestDispatcher(testScheduler)), supported, load, html)

    private val md = PrArtifact(1, "Plan", "ada", "abcdef123456", "# Plan")
    private val htmlItem = PrArtifact(2, "Report", null, null, null, htmlUpdatedAt = "2026-02-01T00:00:00Z")
    private val plain = PrArtifact(3, "Binary", null, null, null)

    @Test fun artifactsLoadOncePageByPage() = runTest {
        val asked = mutableListOf<Int>()
        val l = artifacts(load = { asked += it; PrArtifactsPage(listOf(md), hasNextPage = it == 1) })
        l.ensure(); l.ensure(); advanceUntilIdle()
        assertEquals(listOf(1), asked)
        assertTrue(l.state.loaded); assertTrue(l.state.hasNextPage)
        l.goTo(2); advanceUntilIdle()
        assertEquals(listOf(1, 2), asked)
        assertEquals(2, l.state.page); assertFalse(l.state.hasNextPage)
    }

    @Test fun anUnsupportedPullRequestNeverReadsArtifacts() = runTest {
        var reads = 0
        val l = artifacts(supported = false, load = { reads++; PrArtifactsPage(emptyList(), false) })
        l.ensure(); l.goTo(2); advanceUntilIdle()
        assertEquals(0, reads)
    }

    @Test fun aFailedPageKeepsAMessageAndRetryReadsItAgain() = runTest {
        var fail = true
        val l = artifacts(load = { if (fail) throw PullRequestBrowseException(PrBrowseFailure.Unanswered, "The machine did not answer.") else PrArtifactsPage(listOf(md), false) })
        l.ensure(); advanceUntilIdle()
        assertEquals("The machine did not answer.", l.state.error)
        fail = false
        l.retry(); advanceUntilIdle()
        assertNull(l.state.error); assertEquals(listOf(md), l.state.items)
    }

    @Test fun anHtmlArtifactReadsItsSourceOnFirstOpenOnly() = runTest {
        var reads = 0
        val l = artifacts(load = { PrArtifactsPage(listOf(htmlItem), false) }, html = { _, _, _ -> reads++; "<h1>Hi</h1>" })
        l.ensure(); advanceUntilIdle()
        l.toggle(htmlItem); advanceUntilIdle()
        assertEquals(PrHtmlSource.Loaded("<h1>Hi</h1>"), l.state.html[2])
        l.toggle(htmlItem); l.toggle(htmlItem); advanceUntilIdle()
        assertEquals(1, reads)
        assertTrue(2 in l.state.expanded)
    }

    @Test fun anHtmlArtifactIsReadFromThePageItIsListedOn() = runTest {
        val pages = mutableListOf<Int>()
        val l = artifacts(load = { PrArtifactsPage(listOf(htmlItem), it == 1) }, html = { _, _, page -> pages += page; "<p>x</p>" })
        l.ensure(); advanceUntilIdle()
        l.goTo(2); advanceUntilIdle()
        l.toggle(htmlItem); advanceUntilIdle()
        assertEquals(listOf(2), pages)
    }

    @Test fun aFailedNextPageKeepsTheShownOneAndRetriesTheSameNumber() = runTest {
        val asked = mutableListOf<Int>()
        var fail = false
        val l = artifacts(load = { asked += it; if (fail) throw PullRequestBrowseException(PrBrowseFailure.Unanswered, "No answer.") else PrArtifactsPage(listOf(if (it == 1) md else plain), true) })
        l.ensure(); advanceUntilIdle()
        l.toggle(md)
        fail = true
        l.goTo(2); advanceUntilIdle()
        assertEquals(1, l.state.page); assertEquals(listOf(md), l.state.items); assertEquals("No answer.", l.state.error)
        assertTrue(1 in l.state.expanded)
        fail = false
        l.retry(); advanceUntilIdle()
        assertEquals(listOf(1, 2, 2), asked)
        assertEquals(2, l.state.page); assertEquals(listOf(plain), l.state.items); assertNull(l.state.error)
        assertTrue(l.state.expanded.isEmpty())
    }

    @Test fun aRowWithNothingToShowDoesNotExpand() = runTest {
        val l = artifacts(load = { PrArtifactsPage(listOf(plain), false) })
        l.ensure(); advanceUntilIdle()
        l.toggle(plain)
        assertTrue(l.state.expanded.isEmpty())
    }

    @Test fun artifactLinksComeFromTheCodeHostUrl() {
        assertEquals("https://github.com/acme/app/pull/7/3", artifactUrl("https://github.com/acme/app/pull/7/", 3))
        assertNull(artifactUrl("javascript:alert(1)", 3))
        assertNull(artifactUrl(null, 3))
        assertEquals("by ada · abcdef1", artifactMeta(md))
        assertNull(artifactMeta(plain))
    }
}
