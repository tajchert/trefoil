package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSearchStateTest {
    private fun match(id: String) = MessageSearchMatch(id, "trefoil", MessageSearchSource.User, "snippet")
    private val result = MessageSearchResult(listOf(match("a"), match("b")))
    private val answer = MessageSearchAnswer(null, "deploy", result.matches)

    @Test fun ownAnswerShowsAndIsDone() {
        val shown = shownMessageSearch(true, null, " deploy ", answer)
        assertEquals(setOf("a", "b"), shown.matches.keys)
        assertFalse(shown.searching)
    }

    @Test fun previousMatchesStayWhileTheQueryGrowsOrShrinks() {
        for (typed in listOf("deploys", "depl", "DEPLOY now")) {
            val shown = shownMessageSearch(true, null, typed, answer)
            assertEquals(typed, setOf("a", "b"), shown.matches.keys)
            assertEquals("deploy", shown.query)
            assertTrue(shown.searching)
        }
    }

    @Test fun unrelatedQueryOrProjectClearsThemAndKeepsSearching() {
        for (shown in listOf(shownMessageSearch(true, null, "release", answer), shownMessageSearch(true, "other", "deploy", answer), shownMessageSearch(true, null, "deploy", null))) {
            assertTrue(shown.matches.isEmpty())
            assertTrue(shown.searching)
        }
    }

    @Test fun ineligibleShowsNothing() = assertEquals(MessageSearchShown(), shownMessageSearch(false, null, "deploy", answer))

    @Test fun searchWaitsOutTheDebounceAndSendsTheTrimmedQuery() = runTest {
        val asked = mutableListOf<Pair<String, String?>>()
        val controller = MessageSearchController()
        launch { controller.search("trefoil", " deploy ") { query, project -> asked += query to project; result } }
        advanceTimeBy(MESSAGE_SEARCH_DEBOUNCE_MS)
        assertTrue(asked.isEmpty())
        runCurrent()
        assertEquals(listOf<Pair<String, String?>>("deploy" to "trefoil"), asked)
        assertEquals(MessageSearchAnswer("trefoil", "deploy", result.matches), controller.answer)
    }

    @Test fun aCancelledSearchNeverLandsEvenWhenTheCallIgnoresCancellation() = runTest {
        val gate = CompletableDeferred<Unit>()
        val controller = MessageSearchController()
        val job = launch { controller.search(null, "deploy") { _, _ -> withContext(NonCancellable) { gate.await() }; result } }
        advanceUntilIdle()
        job.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(controller.answer)
    }

    @Test fun unsupportedSwitchesMessageSearchOff() = runTest {
        val controller = MessageSearchController()
        controller.search(null, "deploy") { _, _ -> throw ThreadSearchException(ThreadSearchFailure.Unsupported, "no") }
        assertTrue(controller.unsupported)
        assertNull(controller.answer)
    }

    @Test fun failureIsAnAnswerWithAnError() = runTest {
        val controller = MessageSearchController()
        controller.search(null, "deploy") { _, _ -> throw ThreadSearchException(ThreadSearchFailure.Offline, "You're offline") }
        val shown = shownMessageSearch(true, null, "deploy", controller.answer)
        assertEquals("You're offline", shown.error)
        assertFalse(shown.searching)
        assertFalse(controller.unsupported)
    }

    @Test fun aCancellationFromTheCallItselfIsAFailedAnswer() = runTest {
        val controller = MessageSearchController()
        controller.search(null, "deploy") { _, _ -> throw CancellationException("timed out") }
        val shown = shownMessageSearch(true, null, "deploy", controller.answer)
        assertFalse(shown.searching)
        assertEquals("Message search failed", shown.error)
    }

    @Test fun askingAgainDropsAFailureAndWaitsAsAsked() = runTest {
        val controller = MessageSearchController()
        controller.search(null, "deploy") { _, _ -> throw ThreadSearchException(ThreadSearchFailure.Failed, "Search failed") }
        controller.askAgain(MESSAGE_SEARCH_AFTER_WRITE_MS)
        assertNull(controller.answer)
        assertEquals(1, controller.round)
        launch { controller.search(null, "deploy") { _, _ -> result } }
        advanceTimeBy(MESSAGE_SEARCH_AFTER_WRITE_MS)
        assertNull(controller.answer)
        runCurrent()
        assertEquals(result.matches, controller.answer?.matches)
    }

    @Test fun aRowTheShellHeldAndDroppedDoesNotComeBack() {
        val controller = MessageSearchController()
        val rows = listOf(ThreadSummary("old", "trefoil", "Old"))
        assertEquals(rows, controller.stillListed(rows, emptyList()))
        assertEquals(rows, controller.stillListed(rows, rows))
        assertTrue(controller.stillListed(rows, emptyList()).isEmpty())
    }

    private val inputs = ThreadListInputs(
        listOf(
            ThreadSummary("title", "trefoil", "Deploy notes"), ThreadSummary("message", "trefoil", "Something else"),
            ThreadSummary("archived", "trefoil", "Old", archived = true), ThreadSummary("sub", "trefoil", "Child", relationshipToParent = "subagent"),
            ThreadSummary("none", "trefoil", "Unrelated"),
        ),
        environmentId = null, projects = emptyMap(), projectId = null, query = "deploy", filter = ThreadFilter.All, now = 0L, older = null,
        messageMatches = setOf("message", "archived", "sub", "old", "gone"),
        searchRows = listOf(
            ThreadSummary("old", "trefoil", "Unloaded settled"), ThreadSummary("message", "trefoil", "Stale copy"),
            ThreadSummary("gone", "trefoil", "Archived one", archived = true), ThreadSummary("noise", "trefoil", "No match"),
        ),
    )

    @Test fun messageMatchesJoinTheTitleMatchesAndUnheldRowsAreSettled() {
        val sections = threadListModel(inputs).sections.associate { section -> section.title to section.threads.map { it.id } }
        assertEquals(listOf("message", "title"), sections.getValue("Recent").sorted())
        // "noise" is not held and matched no message: the server found it by its title words, so it is listed as returned.
        assertEquals(listOf("noise", "old"), sections.getValue("Settled").sorted())
        assertEquals(setOf("Recent", "Settled"), sections.keys)
        assertEquals(4, threadListModel(inputs).counts[ThreadFilter.All])
    }

    @Test fun rowsAlreadyListedLeaveTheOnServerCount() {
        val older = OlderSettledThreads("2026-11-01T00:00:00Z", olderSettledMillis("2026-11-01T00:00:00Z")!!, counts = mapOf("trefoil" to 5))
        val without = searchedThreadRows(inputs.copy(older = older, searchRows = emptyList()))
        assertEquals(without.olderUnloaded - 2, searchedThreadRows(inputs.copy(older = older)).olderUnloaded)
    }

    @Test fun searchRowsAreIgnoredWithoutAQuery() {
        assertFalse(searchedThreadRows(inputs.copy(query = "")).filtered.any { it.id == "old" })
    }
}
