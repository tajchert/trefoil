package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ThreadFindControllerTest {
    private data class Call(val query: String, val start: ThreadFindStart?, val offset: Int)
    private val calls = mutableListOf<Call>()
    private val top = ThreadFindStart("m1")
    private fun hit(index: Int, total: Int = 3) = ThreadFindResult(total, index, ThreadFindMatch("m$index", null, 0))
    private fun TestScope.controller(answer: suspend (Call) -> ThreadFindResult = { hit(0) }) =
        ThreadFindController(this) { query, start, offset -> Call(query, start, offset).let { calls += it; answer(it) } }

    @Test fun typingWaitsAndSendsTheLastTrimmedWordsFromTheStart() = runTest {
        val find = controller()
        find.open()
        find.setQuery("ca") { top }
        advanceTimeBy(60)
        find.setQuery(" cat ") { top }
        advanceTimeBy(99); runCurrent()
        assertTrue(calls.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(Call("cat", top, 0)), calls)
        assertEquals("1/3", threadFindCount(find.state))
        assertEquals(1, find.state.navigation)
        assertTrue(find.state.landed)
        // One more space is the same search.
        find.setQuery(" cat  ") { top }
        advanceUntilIdle()
        assertEquals(1, calls.size)
        assertEquals("1/3", threadFindCount(find.state))
    }

    @Test fun wordsAreCutToTheServersLimitWithoutHalfACharacter() {
        assertEquals("a".repeat(200), threadFindWords(" " + "a".repeat(250)))
        assertEquals("a".repeat(199), threadFindWords("a".repeat(199) + "\uD83D\uDE00"))
        assertEquals("", threadFindWords("  "))
    }

    @Test fun aNewerQueryDropsTheOlderAnswer() = runTest {
        val first = CompletableDeferred<ThreadFindResult>()
        val find = controller { if (it.query == "old") first.await() else hit(1) }
        find.open()
        find.setQuery("old") { null }
        advanceTimeBy(150)
        find.setQuery("new") { null }
        first.complete(hit(0, 9))
        advanceUntilIdle()
        assertEquals("2/3", threadFindCount(find.state))
    }

    @Test fun stepsStartFromTheCurrentHitAndAddUpWhileWaiting() = runTest {
        val gate = CompletableDeferred<Unit>()
        val find = controller { if (it.offset == 1) gate.await(); hit(if (it.offset == 0) 0 else 2) }
        find.open(); find.setQuery("cat") { null }; advanceUntilIdle()
        find.step(1); runCurrent()
        find.step(1); advanceUntilIdle()
        assertEquals(listOf(Call("cat", ThreadFindStart("m0"), 1), Call("cat", ThreadFindStart("m0"), 2)), calls.drop(1))
        assertEquals("3/3", threadFindCount(find.state))
        find.step(-1); advanceUntilIdle()
        assertEquals(Call("cat", ThreadFindStart("m2"), -1), calls.last())
    }

    @Test fun nothingFoundReadsZeroAndDoesNotStep() = runTest {
        val find = controller { ThreadFindResult(0, 0, null) }
        find.open(); find.setQuery("cat") { null }; advanceUntilIdle()
        assertEquals("0/0", threadFindCount(find.state))
        assertFalse(find.state.landed)
        find.step(1); advanceUntilIdle()
        assertEquals(1, calls.size)
    }

    @Test fun refreshesAreCoalescedKeepTheHitAndDoNotNavigate() = runTest {
        val find = controller { hit(if (calls.size == 1) 0 else 0, calls.size + 2) }
        find.open(); find.setQuery("cat") { null }; advanceUntilIdle()
        repeat(5) { find.contentChanged(); advanceTimeBy(20) }
        advanceUntilIdle()
        assertEquals(listOf(Call("cat", ThreadFindStart("m0"), 0)), calls.drop(1))
        assertEquals("1/4", threadFindCount(find.state))
        assertEquals(1, find.state.navigation)
    }

    @Test fun aFailedRefreshKeepsTheAnswer() = runTest {
        val find = controller { if (calls.size > 1) error("down") else hit(0) }
        find.open(); find.setQuery("cat") { null }; advanceUntilIdle()
        find.contentChanged(); advanceUntilIdle()
        assertEquals(ThreadFindStatus.Ready, find.state.status)
        assertEquals("1/3", threadFindCount(find.state))
    }

    @Test fun aFailureCanBeRetried() = runTest {
        val find = controller { if (calls.size == 1) throw ThreadSearchException(ThreadSearchFailure.Failed, "x") else hit(0) }
        find.open(); find.setQuery("cat") { top }; advanceUntilIdle()
        assertEquals(ThreadFindStatus.Failed, find.state.status)
        find.retry(); advanceUntilIdle()
        assertEquals(calls[0], calls[1])
        assertEquals(ThreadFindStatus.Ready, find.state.status)
    }

    @Test fun losingTheConnectionDropsTheRequestAndAsksAgainAfter() = runTest {
        val gate = CompletableDeferred<Unit>()
        val find = controller { if (calls.size == 1) gate.await(); hit(0) }
        find.open(); find.setQuery("cat") { null }; advanceTimeBy(150)
        find.setAvailable(false); gate.complete(Unit); advanceUntilIdle()
        assertEquals(ThreadSearchFailure.Offline, find.state.failure)
        assertNull(find.state.result)
        find.setAvailable(true); advanceUntilIdle()
        assertEquals("1/3", threadFindCount(find.state))
        // With an answer on screen a reconnect only refreshes: the reader is not scrolled.
        find.setAvailable(false); find.setAvailable(true); advanceUntilIdle()
        assertEquals(3, calls.size)
        assertEquals(1, find.state.navigation)
    }

    @Test fun closingForgetsTheSearchAndItsAnswer() = runTest {
        val gate = CompletableDeferred<Unit>()
        val find = controller { gate.await(); hit(0) }
        find.open(); find.setQuery("cat") { null }; advanceTimeBy(150)
        find.close(); gate.complete(Unit); advanceUntilIdle()
        assertFalse(find.state.open)
        assertNull(find.state.result)
        assertEquals("", find.state.query)
    }

    @Test fun aResultOpensOnItsOwnPlaceWithoutTakingFocus() = runTest {
        val find = controller()
        val start = ThreadFindStart("m7", near = ThreadFindNear("a ", " b"))
        find.openAt(PendingThreadFind("cat", start)); advanceUntilIdle()
        assertEquals(listOf(Call("cat", start, 0)), calls)
        assertEquals(0, find.state.focusRequests)
        assertTrue(find.state.open)
    }

    @Test fun onlyOpeningByHandAsksForFocus() = runTest {
        val find = controller()
        find.open(); find.setQuery("cat") { null }; advanceUntilIdle()
        assertTrue(find.state.focusRequests > 0)
        find.close()
        assertEquals(0, find.state.focusRequests)
        find.openAt(PendingThreadFind("dog")); advanceUntilIdle()
        assertEquals("closed and opened on a result", 0, find.state.focusRequests)
        find.open()
        find.openAt(PendingThreadFind("cow")); advanceUntilIdle()
        assertEquals("already open", 0, find.state.focusRequests)
    }

    @Test fun aRestoredFindIsCountedAgainFromItsHitWithoutMovingOrFocus() = runTest {
        val before = controller { hit(2) }
        assertNull(before.saved())
        before.open(); before.setQuery("cat") { null }; advanceUntilIdle()
        val saved = before.saved()!!
        before.dispose()
        assertEquals("the state is still there to save", saved, before.saved())
        calls.clear()
        val find = controller { hit(2) }
        find.restore(saved); advanceUntilIdle()
        assertTrue(find.state.open)
        assertTrue("waits until it can ask", calls.isEmpty())
        find.setAvailable(true); advanceUntilIdle()
        assertEquals(listOf(Call("cat", ThreadFindStart("m2"), 0)), calls)
        assertEquals("3/3", threadFindCount(find.state))
        assertEquals(0, find.state.navigation)
        assertFalse(find.state.landed)
        assertEquals(0, find.state.focusRequests)
    }

    @Test fun aRestoredFindThatFailsCanBeRetried() = runTest {
        val find = controller { if (calls.size == 1) error("down") else hit(0) }
        find.restore(listOf("cat")); find.setAvailable(true); advanceUntilIdle()
        assertEquals(ThreadFindStatus.Failed, find.state.status)
        find.retry(); advanceUntilIdle()
        assertEquals("1/3", threadFindCount(find.state))
    }

    @Test fun aWaitingFindIsSavedWithItsPlace() {
        val scope = androidx.compose.runtime.saveable.SaverScope { true }
        fun saved(holder: PendingFindHolder) = with(PendingFindHolder.Saver) { scope.save(holder) }
        assertNull(saved(PendingFindHolder()))
        for (start in listOf(null, ThreadFindStart("m1", 2), ThreadFindStart("m1", 0, ThreadFindNear("a", "b")))) {
            val holder = PendingFindHolder().apply { openAt("t", PendingThreadFind("cat", start)) }
            assertEquals(holder.current, PendingFindHolder.Saver.restore(saved(holder)!!)!!.current)
        }
    }

    @Test fun aWaitingFindGoesWithALaterPlainSelection() {
        val pending = PendingFindHolder()
        pending.openAt("b", PendingThreadFind("cat")); pending.selecting("b"); pending.follow("b", false)
        assertNotNull(pending.current)
        // Offline, back to the list, the same thread again.
        pending.selecting("b")
        assertNull(pending.current)
    }

    @Test fun aWaitingFindSurvivesItsOwnSelectionOnly() {
        val find = PendingThreadFind("cat")
        val pending = PendingFindHolder()
        pending.follow("a", drafting = false)
        pending.openAt("b", find); pending.follow("a", false); pending.selecting("b"); pending.follow("a", false); pending.follow("b", false)
        assertEquals("b" to find, pending.current)
        pending.follow("c", false)
        assertNull("another thread opened instead", pending.current)
        pending.openAt("b", find); pending.selecting("a")
        assertNull(pending.current)
        pending.openAt("c", find); pending.selecting("c"); pending.follow("c", false)
        assertNotNull("already open", pending.current)
        pending.follow("c", drafting = true)
        assertNull("a draft opened instead", pending.current)
    }
}
