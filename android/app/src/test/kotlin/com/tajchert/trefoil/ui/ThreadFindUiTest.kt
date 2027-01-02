package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.shell.LocalShortcutRegistry
import com.tajchert.trefoil.ui.shell.ShortcutId
import com.tajchert.trefoil.ui.shell.ShortcutRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Find through a real conversation: opening, stepping and getting the hit on screen. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ThreadFindUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val long = (1..60).joinToString("\n\n") { if (it == 45) "Paragraph with the needle here" else "Paragraph $it of a long answer" }
    private val state = mutableStateOf(ClientState(
        environment = SavedEnvironment("env", "Env", "https://e.invalid", "t"),
        connection = ConnectionStatus.Connected, canWrite = true, canRead = true, threadFindSupported = true, projects = listOf(Project("p", "app")),
        threads = listOf(ThreadSummary("t", "p", "Long thread"), ThreadSummary("u", "p", "Other thread")), selectedThreadId = "t", messages = messages(0),
    ))
    private val history = mutableStateOf(ThreadHistoryState("t"))
    private fun messages(from: Int) = (from until 25).flatMap { i ->
        listOf(ConversationMessage("u$i", "user", "Prompt $i", ordinal = i * 2), ConversationMessage("a$i", "assistant", if (i == 3 || i == 20) "$long\n\nEnd $i" else "Answer $i", ordinal = i * 2 + 1))
    }
    private val asked = mutableListOf<Triple<String, ThreadFindStart?, Int>>()
    private var order = listOf("a3", "a20")
    private var total: Int? = null
    private val search: suspend (String, String, String, ThreadFindStart?, Int, Boolean) -> ThreadFindResult = { _, _, query, start, offset, _ ->
        asked += Triple(query, start, offset)
        val at = Math.floorMod(order.indexOf(start?.entryId).coerceAtLeast(0) + offset, order.size)
        ThreadFindResult(total ?: order.size, at, ThreadFindMatch(order[at], null, 0))
    }
    private val registry = ShortcutRegistry()
    private var pagesAsked = 0

    private fun show(ui: ThreadSearchUi = ThreadSearchUi(findInThread = search), readOnly: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalThreadSearch provides ui, LocalShortcutRegistry provides registry) {
                TrefoilTheme { Box(Modifier.size(390.dp, 844.dp)) {
                    Conversation(state.value, send = {}, interrupt = {}, respond = { _, _, _ -> }, history = history.value, onLoadEarlierHistory = { pagesAsked++ },
                        readOnlyNotice = if (readOnly) "Read only" else null)
                } }
            }
        }
        compose.waitForIdle()
    }
    private fun open() { compose.runOnIdle { registry.action(ShortcutId.FindInThread)!!.invoke() }; compose.waitForIdle() }
    private fun field() = compose.onNodeWithContentDescription("Find in thread")
    private fun settle() { repeat(3) { compose.mainClock.advanceTimeBy(500); compose.waitForIdle() } }
    private fun needle() = compose.onNodeWithText("Paragraph with the needle here")

    @Test fun steppingBringsTheWordsThemselvesOnScreenBehindTheWindowToo() {
        show()
        open()
        field().assertIsFocused().performTextInput("needle")
        settle()
        compose.onNodeWithContentDescription("Match 2 of 2").assertExists()
        assertEquals("starts where the reader is", Triple("needle", ThreadFindStart("a20"), 0), asked[0])
        needle().assertIsDisplayed()
        val bar = compose.onNodeWithTag("thread-find").getUnclippedBoundsInRoot().bottom
        assertTrue("clear of the bar", needle().getUnclippedBoundsInRoot().top >= bar)
        field().performKeyInput { pressKey(Key.Enter) }
        settle()
        compose.onNodeWithContentDescription("Match 1 of 2").assertExists()
        // Turn 3 of 25 was behind "Load earlier turns".
        needle().assertIsDisplayed()
        assertEquals(Triple("needle", ThreadFindStart("a20"), 1), asked[1])
        field().performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.Enter); keyUp(Key.ShiftLeft) }
        settle()
        assertEquals(-1, asked[2].third)
        field().performKeyInput { pressKey(Key.Escape) }
        compose.waitForIdle()
        compose.onNodeWithTag("thread-find").assertDoesNotExist()
    }

    @Test fun aHitInUnloadedHistoryLoadsPagesUntilItIsThere() {
        state.value = state.value.copy(messages = messages(5))
        history.value = ThreadHistoryState("t", hasMore = true, cursorKey = 1)
        show(ThreadSearchUi(findInThread = search, pendingThreadId = "t", pendingFind = PendingThreadFind("needle", ThreadFindStart("a3"))))
        settle()
        assertEquals(1, pagesAsked)
        history.value = history.value.copy(load = HistoryLoadState.Loading)
        settle()
        state.value = state.value.copy(messages = messages(0))
        history.value = ThreadHistoryState("t", hasMore = false, cursorKey = 2)
        settle()
        needle().assertIsDisplayed()
        assertEquals(1, pagesAsked)
    }

    @Test fun aHitInARowTheCaptainHidesLoadsNothing() {
        val at = "2026-01-02T10:00:00Z"
        val rows = messages(5).map { it.copy(createdAt = at, createdBy = if (it.id == "u20") "agent" else "user".takeIf { _ -> it.role == "user" }) }
        order = listOf("u20")
        state.value = state.value.copy(messages = rows, threads = listOf(ThreadSummary("t", "p", "Captain", captain = ThreadCaptain("2026-01-01T10:00:00Z"))))
        history.value = ThreadHistoryState("t", hasMore = true, cursorKey = 1)
        show(ThreadSearchUi(findInThread = search, pendingThreadId = "t", pendingFind = PendingThreadFind("Prompt", ThreadFindStart("u20"))))
        settle()
        assertEquals(1, asked.size)
        assertEquals(0, pagesAsked)
        compose.onNodeWithText("Match not shown").assertIsDisplayed()
    }

    @Test fun aPendingFindOpensInAThreadAlreadyOpenAndIsHandedOverOnce() {
        val opened = mutableStateOf(0)
        val ui = mutableStateOf(ThreadSearchUi(findInThread = search))
        compose.setContent { CompositionLocalProvider(LocalThreadSearch provides ui.value) { TrefoilTheme { Conversation(state.value, {}, {}, { _, _, _ -> }) } } }
        compose.waitForIdle()
        ui.value = ui.value.copy(pendingThreadId = "t", pendingFind = PendingThreadFind("needle", ThreadFindStart("a20")), onPendingFindOpened = { opened.value++; ui.value = ThreadSearchUi(findInThread = search) })
        settle()
        assertEquals(1, opened.value)
        compose.onNodeWithContentDescription("Match 2 of 2").assertExists()
        needle().assertIsDisplayed()
        field().assertIsNotFocused()
    }

    @Test fun aResultOpenedAfterClosingFindDoesNotTakeFocus() {
        val ui = mutableStateOf(ThreadSearchUi(findInThread = search))
        compose.setContent { CompositionLocalProvider(LocalThreadSearch provides ui.value, LocalShortcutRegistry provides registry) { TrefoilTheme { Conversation(state.value, {}, {}, { _, _, _ -> }) } } }
        compose.waitForIdle()
        open()
        field().assertIsFocused()
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitForIdle()
        ui.value = ui.value.copy(pendingThreadId = "t", pendingFind = PendingThreadFind("needle", ThreadFindStart("a20")), onPendingFindOpened = { ui.value = ThreadSearchUi(findInThread = search) })
        settle()
        field().assertIsNotFocused()
        open()
        field().assertIsFocused()
    }

    @Test fun findOutlivesARecreatedScreenWithoutMovingOrFocus() {
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restore.setContent {
            CompositionLocalProvider(LocalThreadSearch provides ThreadSearchUi(findInThread = search), LocalShortcutRegistry provides registry) {
                TrefoilTheme { Box(Modifier.size(390.dp, 844.dp)) { Conversation(state.value, {}, {}, { _, _, _ -> }) } }
            }
        }
        compose.waitForIdle()
        open()
        field().performTextInput("needle")
        settle()
        val top = needle().getUnclippedBoundsInRoot().top
        asked.clear()
        restore.emulateSavedInstanceStateRestore()
        settle()
        field().assertIsNotFocused().assertTextContains("needle")
        compose.onNodeWithContentDescription("Match 2 of 2").assertExists()
        assertEquals(listOf(Triple("needle", ThreadFindStart("a20"), 0)), asked)
        assertEquals(top.value, needle().getUnclippedBoundsInRoot().top.value, 1f)
    }

    @Test fun onlyASearchOrAStepIsAnnounced() {
        show()
        open()
        field().performTextInput("needle")
        settle()
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.onNodeWithContentDescription("Match 2 of 2").assert(live)
        total = 3
        state.value = state.value.copy(messages = state.value.messages + ConversationMessage("z", "assistant", "More", ordinal = 99))
        settle()
        compose.onNodeWithContentDescription("Match 2 of 3").assert(live.not())
        field().performKeyInput { pressKey(Key.Enter) }
        settle()
        compose.onNodeWithContentDescription("Match 1 of 3").assert(live)
    }

    @Test fun aHitNothingShowsSaysSoAndAStreamDoesNotHoldTheWaitUp() {
        history.value = ThreadHistoryState("t", hasMore = false, cursorKey = 1)
        order = listOf("gone", "gone2")
        show()
        open()
        field().performTextInput("needle")
        settle()
        compose.onNodeWithText("Match not shown").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertEquals(0, pagesAsked)
        // A page that never starts loading, while a reply streams.
        history.value = ThreadHistoryState("t", hasMore = true, cursorKey = 2)
        compose.waitForIdle()
        repeat(13) { i ->
            state.value = state.value.copy(messages = messages(0) + ConversationMessage("z", "assistant", "More $i", ordinal = 99))
            compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
        }
        compose.onNodeWithText("Couldn't load this match").assertExists()
        assertEquals(1, pagesAsked)
    }

    @Test fun aHitNoBlockHoldsBringsItsRowOnScreen() {
        // Counted in the last block, which then draws without it.
        var counted = false
        val ranges = { text: String, _: String -> if (text == "End 20" && !counted) { counted = true; listOf(0..2) } else emptyList() }
        order = listOf("a20")
        compose.setContent {
            CompositionLocalProvider(LocalThreadSearch provides ThreadSearchUi(findInThread = search), LocalShortcutRegistry provides registry, LocalThreadFindRanges provides ranges) {
                TrefoilTheme { Box(Modifier.size(390.dp, 844.dp)) { Conversation(state.value, {}, {}, { _, _, _ -> }) } }
            }
        }
        compose.waitForIdle()
        open()
        compose.onNodeWithText("End 20").assertExists()
        compose.onNodeWithText("Paragraph 1 of a long answer").assertIsNotDisplayed()
        field().performTextInput("needle")
        settle()
        assertTrue(counted)
        compose.onNodeWithText("Paragraph 1 of a long answer").assertIsDisplayed()
    }

    @Test fun theThreadMenuOpensFindOnlyWhereTheServerHasIt() {
        compose.setContent {
            TrefoilApp(state.value, listOf(state.value.environment!!), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {},
                start = ShellStart(showThread = true), findInThread = search)
        }
        val menu = compose.onNodeWithContentDescription("Thread actions for Long thread")
        menu.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Find in thread").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("thread-find").assertExists()
        compose.onNodeWithContentDescription("Close find").performClick()
        state.value = state.value.copy(threadFindSupported = false)
        compose.waitForIdle()
        menu.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Find in thread").assertDoesNotExist()
        compose.onNodeWithText("Rename", substring = true).assertExists()
    }

    @Test fun theInspectorAndAServerWithoutFindHaveNone() {
        show(readOnly = true)
        assertNull(registry.action(ShortcutId.FindInThread))
    }

    @Test fun aServerWithoutFindHasNone() {
        show(ThreadSearchUi())
        assertNull(registry.action(ShortcutId.FindInThread))
    }

    @Config(sdk = [35], qualifiers = "w1280dp-h800dp")
    @Test fun ctrlFFindsInTheConversation() {
        compose.setContent {
            TrefoilApp(state.value, listOf(state.value.environment!!), { _, _, _ -> }, {}, {}, {}, {}, { _, _, _ -> }, null, {}, {}, {}, {}, {}, {}, {},
                start = ShellStart(showThread = true), findInThread = search)
        }
        compose.onRoot().performKeyInput { keyDown(Key.F12); keyUp(Key.F12) }
        compose.waitForIdle()
        compose.onRoot().performKeyInput { keyDown(Key.CtrlLeft); keyDown(Key.F); keyUp(Key.F); keyUp(Key.CtrlLeft) }
        compose.waitForIdle()
        compose.onNodeWithTag("thread-find").assertExists()
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("thread-find").assertDoesNotExist()
    }
}
