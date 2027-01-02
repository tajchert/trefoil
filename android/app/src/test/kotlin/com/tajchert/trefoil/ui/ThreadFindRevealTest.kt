package com.tajchert.trefoil.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.Color
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Test

class ThreadFindRevealTest {
    private fun message(id: String, role: String) = ConversationEntry.Message(ConversationMessage(id, role, id))
    private val entries: List<ConversationEntry> = (0 until 20).flatMap { listOf(message("u$it", "user"), message("a$it", "assistant")) }
    private val window = windowConversationTimeline(entries, 10, null)
    private val history = ThreadHistoryState("t", hasMore = true, cursorKey = 1)
    private fun move(id: String, history: ThreadHistoryState = this.history, requested: Int? = null, saw: Boolean = false, entries: List<ConversationEntry> = this.entries) =
        threadFindMove(id, entries, window, history, "t", requested, saw)

    @Test fun aShownRowIsScrolledToAndAHiddenOneWidensTheWindow() {
        assertEquals(20, window.hiddenCount)
        assertEquals(ThreadFindMove.Scroll(1), move("a10"))
        assertEquals(ThreadFindMove.Widen(17), move("a3"))
        val widened = TurnWindowState().reaching(20, window, 17)
        val next = windowConversationTimeline(entries, widened.visibleTurns(20), null)
        assertEquals(ThreadFindMove.Scroll(1), threadFindMove("a3", entries, next, history, "t", null, false))
    }

    @Test fun anUnloadedRowLoadsPagesOneAtATimeUntilHistoryEnds() {
        assertEquals(ThreadFindMove.LoadHistory, move("old"))
        assertEquals("asked, not started yet", ThreadFindMove.Wait, move("old", requested = 1))
        assertEquals(ThreadFindMove.Wait, move("old", history.copy(load = HistoryLoadState.Loading), 1))
        assertEquals("a page came without it", ThreadFindMove.LoadHistory, move("old", history.copy(cursorKey = 2), 1, true))
        assertEquals(ThreadFindMove.GiveUp(false), move("old", history.copy(hasMore = false, cursorKey = 2), 1, true))
        assertEquals("the load ended without a page", ThreadFindMove.GiveUp(false), move("old", requested = 1, saw = true))
    }

    @Test fun aFailedPageStopsUntilRetried() {
        val failed = history.copy(load = HistoryLoadState.Error)
        assertEquals("an older failure", ThreadFindMove.LoadHistory, move("old", failed))
        assertEquals(ThreadFindMove.GiveUp(true), move("old", failed, 1, true))
    }

    @Test fun aThreadStillBeingReadIsWaitedFor() {
        assertEquals(ThreadFindMove.Wait, move("old", entries = emptyList()))
        assertEquals(ThreadFindMove.Wait, move("old", history.copy(threadId = "other")))
    }

    @Test fun aRowTheCaptainHidesIsGivenUpWithoutLoadingHistory() {
        fun hidden(entries: List<ConversationEntry>, history: ThreadHistoryState = this.history) =
            threadFindMove("report", entries, window, history, "t", null, false, hidden = true, reading = false)
        assertEquals(ThreadFindMove.GiveUp(false), hidden(entries))
        assertEquals("every loaded row is hidden", ThreadFindMove.GiveUp(false), hidden(emptyList()))
        assertEquals(ThreadFindMove.GiveUp(false), hidden(entries, history.copy(load = HistoryLoadState.Loading)))
        assertEquals("the hit is further up than the hidden rows", ThreadFindMove.LoadHistory, threadFindMove("old", emptyList(), window, history, "t", null, false, reading = false))
    }

    @Test fun foldedWorkHoldsItsMessagesAndActivities() {
        val work = ConversationEntry.Work("r", listOf(message("inner", "assistant"), ConversationEntry.Activities(listOf(ToolActivity("plan", "Plan", kind = "proposed_plan")))), "Worked")
        assertTrue(work.holdsFindEntry("inner"))
        assertTrue(work.holdsFindEntry("plan"))
        assertFalse(work.holdsFindEntry("other"))
    }

    @Test fun onlyRowsWithATargetForTheHitPlaceIt() {
        val move = ConversationEntry.Message(ConversationMessage("thread:import:0a1b:continue", "user", "x", linkedSender = true))
        val agents = ConversationEntry.Activities(listOf(ToolActivity("agent", "Agent", kind = "subagent")))
        val thought = ConversationEntry.Activities(listOf(ToolActivity("blank", "Reasoning", kind = "reasoning"), ToolActivity("run", "Run", kind = "command_execution")))
        assertTrue(message("m", "assistant").placesFindHit("m"))
        assertFalse(move.placesFindHit("thread:import:0a1b:continue"))
        assertFalse(agents.placesFindHit("agent"))
        assertTrue(thought.placesFindHit("run"))
        assertFalse("not drawn", thought.placesFindHit("blank"))
        val work = ConversationEntry.Work("r", listOf(message("m", "assistant"), agents, thought), "Worked")
        assertTrue(work.placesFindHit("m")); assertTrue(work.placesFindHit("agent")); assertFalse(work.placesFindHit("blank"))
    }

    @Test fun aWaitKeepsItsNumberUntilSomethingLoads() {
        val reveal = ThreadFindReveal()
        reveal.begin(1); reveal.requested(4)
        val wait = reveal.wait
        assertTrue(wait != 0)
        repeat(3) { reveal.begin(1); reveal.waiting(false) }
        assertEquals("a streamed delta does not start it over", wait, reveal.wait)
        reveal.waiting(true)
        assertEquals(0, reveal.wait)
        reveal.waiting(false)
        assertTrue(reveal.wait != 0 && reveal.wait != wait)
        reveal.gaveUp()
        assertTrue(reveal.failed); assertFalse(reveal.loading); assertEquals(0, reveal.wait)
    }

    @Test fun aCursorThatBroughtNothingIsNotAskedAgainForTheNextHit() {
        val reveal = ThreadFindReveal()
        reveal.begin(1); reveal.requested(1); reveal.waiting(true); reveal.notThere(1)
        assertTrue(reveal.missing); assertFalse(reveal.failed)
        reveal.begin(2)
        assertFalse(reveal.missing)
        assertEquals(ThreadFindMove.GiveUp(false), move("old", requested = reveal.requestedCursor, saw = reveal.sawLoading))
        assertEquals("an older page came", ThreadFindMove.LoadHistory, move("old", history.copy(cursorKey = 2), reveal.requestedCursor, reveal.sawLoading))
    }

    @Test fun findStartsFromTheFirstMessageOnScreen() {
        val shown = listOf(message("a", "user"), ConversationEntry.Activities(listOf(ToolActivity("x", "X"))), message("b", "assistant"))
        assertEquals(ThreadFindStart("b"), threadFindStart(shown, setOf("activity:x", "message:b")))
        assertEquals("only tool rows on screen", ThreadFindStart("a"), threadFindStart(shown, setOf("activity:x")))
        assertNull(threadFindStart(shown, emptySet()))
    }

    @Test fun listIndexCountsTheRowsAbove() {
        assertEquals(4, threadFindListIndex(4, earlierRow = false, liveHeaderAt = null))
        assertEquals(6, threadFindListIndex(4, earlierRow = true, liveHeaderAt = 4))
        assertEquals(4, threadFindListIndex(3, earlierRow = true, liveHeaderAt = 4))
    }

    @Test fun aHitIsClaimedOnce() {
        val reveal = ThreadFindReveal()
        assertTrue(reveal.claim(1)); assertFalse(reveal.claim(1)); assertTrue(reveal.claim(2))
    }

    // ---- Occurrences across the blocks a message draws ----

    private val reply = "# Cat\n\nA **c**at and a `cat`.\n\n- cat one\n- two\n\n```\ncat x\n```\n\n| cat | b |\n|---|---|\n| 1 | cat |\n\n> quoted cat"
    private fun entry(occurrence: Int?) = ThreadFindEntry("cat", ::threadFindRanges, threadFindStarts(markdownFindBlocks(reply), "cat", ::threadFindRanges), occurrence, 1, ThreadFindReveal())

    @Test fun markdownBlocksAreCountedInDrawingOrder() {
        val blocks = markdownFindBlocks(reply)
        assertEquals(listOf("Cat", "A cat and a cat.", "cat one", "two", "cat x", "cat", "b", "1", "cat", "quoted cat"), blocks)
        assertArrayEquals(intArrayOf(0, 1, 3, 4, 4, 5, 6, 6, 6, 7, 8), threadFindStarts(blocks, "cat", ::threadFindRanges))
    }

    @Test fun aGrowingReplyCountsOnlyItsNewText() {
        val counts = MarkdownFindCounts()
        val counted = mutableListOf<String>()
        val ranges = { text: String, query: String -> counted += text; threadFindRanges(text, query) }
        val nodes = parseMarkdownUncached("a cat\n\nmore")
        val first = counts.starts(nodes, "cat", ranges)
        assertArrayEquals(intArrayOf(0, 1, 1), first)
        counted.clear()
        val grown = counts.starts(listOf(nodes[0], MdNode.Paragraph("more words")), "cat", ranges)
        assertEquals(listOf("more words"), counted)
        assertSame("nothing new found", first, grown)
        counted.clear()
        assertArrayEquals(intArrayOf(0, 0, 1), counts.starts(listOf(nodes[0], MdNode.Paragraph("more words")), "more", ranges))
        assertEquals(2, counted.size)
        val whole = MarkdownFindCounts().starts(parseMarkdownUncached(reply), "cat", ::threadFindRanges)
        assertArrayEquals(threadFindStarts(markdownFindBlocks(reply), "cat", ::threadFindRanges), whole)
    }

    @Test fun anOccurrenceMapsToItsBlockAndHit() {
        val second = entry(2)
        assertEquals(1, second.activeIn(1))
        assertTrue((0..9).filter { it != 1 }.all { second.activeIn(it) == null })
        assertEquals(0, entry(7).activeIn(9))
        assertNull(entry(7).activeIn(42))
    }

    @Test fun anOccurrenceTheTextDoesNotHoldLeavesTheRowAsTheTarget() {
        assertFalse(entry(8).placesHit)
        assertFalse(entry(null).placesHit)
        assertNull(entry(8).activeIn(9))
    }

    @Test fun marksKeepTheTextAndTolerateBadRanges() {
        val text = AnnotatedString("a cat")
        val marked = text.withFindMarks(listOf(2..4, 9..12), 0, Color.Gray, Color.Yellow)
        assertEquals("a cat", marked.text)
        assertEquals(listOf(Color.Yellow), marked.spanStyles.map { it.item.background })
        assertSame(text, text.withFindMarks(emptyList(), null, Color.Gray, Color.Yellow))
    }

    @Test fun aUserMessageCountsOnlyItsWords() {
        assertEquals(listOf("find the cat"), userFindBlocks("find the cat"))
    }
}
