package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The `/` and `$` completion list and its state helpers. Items are fixed lists: nothing here depends on the core's matching. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerCommandMenuTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val environment = SavedEnvironment("env", "Fixture", "https://fixture.invalid", "fixture-token")
    private val model = ModelOption("codex", "gpt-5")
    private val state = ClientState(
        environment = environment, connection = ConnectionStatus.Connected, canWrite = true,
        projects = listOf(Project("p1", "Repo", "/repo")),
        threads = listOf(ThreadSummary("t1", "p1", "Thread", worktreePath = "/repo-wt"), ThreadSummary("t2", "p1", "Root thread")),
        selectedThreadId = "t1", selectedModel = model,
        providers = listOf(ProviderInstance("codex", "codex")),
    )
    private val command = ProviderSlashCommand("review", description = "Review the diff")
    private val skill = ProviderSkill("pdf", "/skills/pdf", displayName = "PDF tools", shortDescription = "Read and fill PDFs", description = "long")
    private val catalog = ProviderCommandCatalog("codex", "/repo", listOf(command), listOf(skill))

    // ---- target and context ----

    @Test fun aThreadUsesItsWorktreeElseTheProjectRoot() {
        assertEquals(ComposerCatalogTarget("codex", "/repo-wt"), composerCatalogTarget(state, null))
        assertEquals(ComposerCatalogTarget("codex", "/repo"), composerCatalogTarget(state.copy(selectedThreadId = "t2"), null))
    }

    @Test fun aDraftUsesItsOwnModelAndProjectRoot() {
        val draft = ThreadDraft("p1", ModelOption("claude", "opus"))
        assertEquals(ComposerCatalogTarget("claude", "/repo"), composerCatalogTarget(state, draft))
    }

    @Test fun noModelOrNoFolderMeansNoTarget() {
        assertNull(composerCatalogTarget(state.copy(selectedModel = null), null))
        assertNull(composerCatalogTarget(state.copy(projects = listOf(Project("p1", "Repo", ""))), ThreadDraft("p1", model)))
        assertNull(composerCatalogTarget(state.copy(projects = emptyList()), ThreadDraft("p1", model)))
    }

    private val trigger = ComposerTrigger(ComposerTriggerKind.Slash, "", 0, 1)
    private val chip = ThreadReference("Other", "thread:t9")

    @Test fun onlyTheStartOfTheWordsWithoutChipsIsAMessageStart() {
        val bare = ComposerParts("/", emptyList(), emptyList())
        assertTrue(composerMenuContext(trigger, bare, state, null, "codex").atMessageStart)
        assertFalse(composerMenuContext(trigger.copy(rangeStart = 4, rangeEnd = 5), bare, state, null, "codex").atMessageStart)
        assertFalse(composerMenuContext(trigger, bare.copy(references = listOf(chip)), state, null, "codex").atMessageStart)
    }

    @Test fun theContextReportsConversationThreadAndDriver() {
        val parts = ComposerParts("/", emptyList(), emptyList())
        val thread = composerMenuContext(trigger, parts, state.copy(messages = listOf(ConversationMessage("m", "user", "hi"))), null, "codex")
        assertEquals(ComposerMenuContext(atMessageStart = true, hasConversation = true, hasThread = true, driver = "codex", offersSideChat = false, offersModel = false), thread)
        val draft = composerMenuContext(trigger, parts, state.copy(messages = listOf(ConversationMessage("m", "user", "hi"))), ThreadDraft("p1", model), "codex")
        assertEquals(ComposerMenuContext(atMessageStart = true, hasConversation = false, hasThread = false, driver = "codex", offersSideChat = false, offersModel = false), draft)
        assertNull(composerMenuContext(trigger, parts, state, null, "unknown").driver)
    }

    @Test fun sideRowsNeedSideChatsAndTheModelRowNeedsAnOpenablePicker() {
        val parts = ComposerParts("/", emptyList(), emptyList())
        val eligible = state.copy(sideChatsSupported = true, messages = listOf(ConversationMessage("m", "user", "hi")), models = listOf(model))
        assertTrue(composerMenuContext(trigger, parts, eligible, null, "codex").offersSideChat)
        assertFalse(composerMenuContext(trigger, parts, state.copy(sideChatsSupported = false), null, "codex").offersSideChat)
        assertFalse(composerMenuContext(trigger, parts, eligible, ThreadDraft("p1", model), "codex").offersSideChat)
        assertTrue(composerMenuContext(trigger, parts, eligible, null, "codex").offersModel)
        // An active turn disables the model pill, so `/model` is not offered.
        assertFalse(composerMenuContext(trigger, parts, eligible.copy(busy = true), null, "codex").offersModel)
    }

    @Test fun aDismissalIsForOneTriggerKindAtOneOffset() {
        val slash = ComposerTrigger(ComposerTriggerKind.Slash, "", 0, 1)
        val skill = ComposerTrigger(ComposerTriggerKind.Skill, "", 0, 1)
        assertEquals(slash.dismissal(), slash.copy(query = "mo", rangeEnd = 3).dismissal())
        assertNotEquals(slash.dismissal(), skill.dismissal())
        assertNotEquals(slash.dismissal(), slash.copy(rangeStart = 4, rangeEnd = 5).dismissal())
    }

    @Test fun theClientsCacheBeatsAnEarlierFetch() {
        val fallback = catalog.copy(slashCommands = listOf(ProviderSlashCommand("compact")), skills = emptyList(), pending = true)
        assertEquals(catalog, composerCatalogShown(catalog, fallback))
        assertEquals(fallback, composerCatalogShown(null, fallback))
        assertNull(composerCatalogShown(null, null))
    }

    // ---- typed text through the real trigger and menu ----

    private val typingState = state.copy(sideChatsSupported = true, messages = listOf(ConversationMessage("m", "user", "hi")), models = listOf(model))
    private val typingCatalog = catalog.copy(slashCommands = listOf(command, ProviderSlashCommand("compact")))

    private fun typed(text: String, s: ClientState = typingState, draft: ThreadDraft? = null, parts: ComposerParts = ComposerParts(text, emptyList(), emptyList())): List<String>? {
        val trigger = composerMenuTrigger(TextFieldValue(text, TextRange(text.length))) ?: return null
        return composerMenuItems(trigger, typingCatalog, composerMenuContext(trigger, parts, s, draft, "codex")).map { it.key }
    }

    @Test fun typingSlashMoOffersOnlyModel() {
        assertEquals(listOf(ComposerMenuItem.Model.key), typed("/mo"))
        assertEquals(emptyList<String>(), typed("/mo", typingState.copy(busy = true)))
    }

    @Test fun forkIsOfferedOnlyWhenTheThreadCanBeForked() {
        val trigger = ComposerTrigger(ComposerTriggerKind.Slash, "", 0, 1)
        val parts = ComposerParts("/", emptyList(), emptyList())
        assertFalse(composerMenuContext(trigger, parts, typingState, null, "codex").offersFork)
        assertTrue(composerMenuContext(trigger, parts, typingState, null, "codex", forkAvailable = true).offersFork)
        assertEquals(ComposerMenuRow("cmd:fork", ComposerMenuIcon.Command, null, "/fork", "Fork it"),
            composerMenuRow(ComposerMenuItem.Fork, ComposerTriggerKind.Slash, "m", "s", forkDescription = "Fork it"))
    }

    @Test fun typingASlashAtTheStartOffersEverything() {
        assertEquals(listOf("cmd:model", "cmd:side", "cmd:btw", "pcmd:review", "pcmd:compact", "skill:pdf"), typed("/"))
        // A draft has no side chats and nothing to compact.
        assertEquals(listOf("cmd:model", "pcmd:review", "skill:pdf"), typed("/", draft = ThreadDraft("p1", model)))
        assertEquals(listOf("cmd:btw"), typed("/bt"))
    }

    @Test fun typingASlashMidMessageOffersOnlyModelAndSkills() {
        assertEquals(listOf("cmd:model", "skill:pdf"), typed("fix this /"))
        // A thread chip makes even the first word a continuation.
        assertEquals(listOf("cmd:model", "skill:pdf"), typed("/", parts = ComposerParts("/", emptyList(), listOf(chip))))
    }

    @Test fun typingASkillSigilMidMessageFindsTheSkill() {
        assertEquals(listOf("skill:pdf"), typed("fix \$pd"))
        assertEquals(listOf("skill:pdf"), typed("fix €pd"))
    }

    @Test fun pathsMoneyAndCodeOpenNoMenu() {
        assertNull(typed("/usr/bin"))
        assertNull(typed("run /usr/b"))
        assertNull(typed("costs \$5"))
        assertNull(typed("`/mo"))
        assertNull(typed("```\n/mo"))
        assertNull(typed("plain words"))
    }

    @Test fun choosingBtwInsertsTextTheSendPathRoutesAsASideChat() {
        val text = "/bt"
        val trigger = composerMenuTrigger(TextFieldValue(text, TextRange(text.length)))!!
        val selection = applyComposerMenuSelection(text, trigger, ComposerMenuItem.SideChat("btw"))
        assertEquals("why?", sideChatQuestion(selection.text + "why?", typingState, false))
    }

    @Test fun aRangeSelectionOpensNoMenu() {
        assertNull(composerMenuTrigger(TextFieldValue("/review", TextRange(0, 3))))
    }

    @Test fun theSelectionPutsTheCaretWhereTheCoreSaidAndStaysInRange() {
        assertEquals(TextFieldValue("/review ", TextRange(8)), composerSelectionValue(ComposerMenuSelection("/review ", 8)))
        assertEquals(TextRange(3), composerSelectionValue(ComposerMenuSelection("abc", 99)).selection)
    }

    // ---- rows ----

    @Test fun builtInRowsKeepTheirOwnDescriptions() {
        assertEquals(ComposerMenuRow(ComposerMenuItem.Model.key, ComposerMenuIcon.Command, null, "/model", "Switch model"),
            composerMenuRow(ComposerMenuItem.Model, ComposerTriggerKind.Slash, "Switch model", "Side"))
        assertEquals("/btw", composerMenuRow(ComposerMenuItem.SideChat("btw"), ComposerTriggerKind.Slash, "m", "Side").label)
        assertEquals("Side", composerMenuRow(ComposerMenuItem.SideChat("side"), ComposerTriggerKind.Slash, "m", "Side").description)
    }

    @Test fun aCommandRowShowsItsDescriptionElseItsInputHintElseNothing() {
        fun description(c: ProviderSlashCommand) = composerMenuRow(ComposerMenuItem.Command(c), ComposerTriggerKind.Slash, "", "").description
        assertEquals("Review the diff", description(command))
        assertEquals("<path>", description(ProviderSlashCommand("open", inputHint = "<path>")))
        assertEquals("", description(ProviderSlashCommand("plain")))
        assertEquals("/review", composerMenuRow(ComposerMenuItem.Command(command), ComposerTriggerKind.Slash, "", "").label)
    }

    @Test fun aSkillRowHasAMutedPrefixOnlyInTheSlashMenu() {
        val slash = composerMenuRow(ComposerMenuItem.Skill(skill), ComposerTriggerKind.Slash, "", "")
        assertEquals("skill:", slash.prefix)
        assertEquals("PDF tools", slash.label)
        assertEquals("Read and fill PDFs", slash.description)
        val dollar = composerMenuRow(ComposerMenuItem.Skill(skill.copy(displayName = null, shortDescription = null)), ComposerTriggerKind.Skill, "", "")
        assertNull(dollar.prefix)
        assertEquals("pdf", dollar.label)
        assertEquals("long", dollar.description)
    }

    // ---- the menu ----

    private fun show(kind: ComposerTriggerKind, items: List<ComposerMenuItem>, loading: Boolean = false, onSelect: (ComposerMenuItem) -> Unit = {}) = compose.setContent {
        TrefoilTheme { ComposerCommandMenu(kind, items, loading, onSelect) }
    }

    @Test fun theSlashMenuListsItsRowsUnderACommandsHeader() {
        show(ComposerTriggerKind.Slash, listOf(ComposerMenuItem.Model, ComposerMenuItem.Command(command), ComposerMenuItem.Skill(skill)))
        compose.onNodeWithText("COMMANDS").assertIsDisplayed()
        compose.onNodeWithText("/model").assertIsDisplayed()
        compose.onNodeWithText("Review the diff").assertIsDisplayed()
        compose.onNodeWithText("skill:PDF tools").assertIsDisplayed()
    }

    @Test fun theSkillMenuHasASkillsHeaderAndNoPrefix() {
        show(ComposerTriggerKind.Skill, listOf(ComposerMenuItem.Skill(skill)))
        compose.onNodeWithText("SKILLS").assertIsDisplayed()
        compose.onNodeWithText("PDF tools").assertIsDisplayed()
    }

    @Test fun tappingARowSelectsThatItem() {
        var picked: ComposerMenuItem? = null
        val item = ComposerMenuItem.Command(command)
        show(ComposerTriggerKind.Slash, listOf(ComposerMenuItem.Model, item)) { picked = it }
        compose.onNodeWithTag("composer-command:${item.key}").assertHasClickAction().performClick()
        assertEquals(item, picked)
    }

    @Test fun anEmptyListSaysSoPerMenu() {
        show(ComposerTriggerKind.Slash, emptyList())
        compose.onNodeWithText("No matching commands.").assertIsDisplayed()
    }

    @Test fun anEmptySkillListSaysNoSkillsFound() {
        show(ComposerTriggerKind.Skill, emptyList())
        compose.onNodeWithText("No skills found.").assertIsDisplayed()
    }

    @Test fun aLoadingCatalogSaysLoadingInsteadOfEmpty() {
        show(ComposerTriggerKind.Slash, emptyList(), loading = true)
        compose.onNodeWithText("Loading…").assertIsDisplayed()
        compose.onNodeWithText("No matching commands.").assertDoesNotExist()
    }

    @Test fun loadingNeverReplacesRowsThatAlreadyMatch() {
        show(ComposerTriggerKind.Slash, listOf(ComposerMenuItem.Model), loading = true)
        compose.onNodeWithText("/model").assertIsDisplayed()
        compose.onNodeWithText("Loading…").assertDoesNotExist()
    }

    // ---- fetching ----

    @Test fun theCatalogIsAskedForOnlyAfterTheDebounce() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val loading = mutableListOf<Boolean>()
        val got = mutableListOf<ProviderCommandCatalog>()
        val job = launchLoad(asked, loading, got, answers = listOf(catalog), debounceMs = 150)
        runCurrent(); advanceTimeBy(149)
        assertTrue(asked.isEmpty())
        assertEquals(listOf(true), loading)
        advanceTimeBy(2); runCurrent()
        assertEquals(listOf("codex" to "/repo"), asked)
        assertEquals(listOf(catalog), got)
        assertEquals(listOf(true, false), loading)
        assertTrue(job.isCompleted)
    }

    @Test fun cancellingBeforeTheDebounceAsksNothingAndClearsLoading() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val loading = mutableListOf<Boolean>()
        val job = launchLoad(asked, loading, mutableListOf(), answers = listOf(catalog), debounceMs = 150)
        runCurrent(); advanceTimeBy(100)
        job.cancel(); runCurrent()
        advanceTimeBy(1000)
        assertTrue(asked.isEmpty())
        assertEquals(listOf(true, false), loading)
    }

    @Test fun aPendingAnswerIsAskedAgainUpToTheAttemptLimit() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val got = mutableListOf<ProviderCommandCatalog>()
        val pending = catalog.copy(slashCommands = emptyList(), pending = true)
        launchLoad(asked, mutableListOf(), got, answers = listOf(pending, pending, catalog, catalog), debounceMs = 0, retryMs = 1000)
        runCurrent(); advanceTimeBy(1001); runCurrent(); advanceTimeBy(1001); runCurrent()
        assertEquals(3, asked.size)
        assertEquals(listOf(pending, pending, catalog), got)
    }

    @Test fun aStillPendingAnswerStopsAtTheLimit() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val loading = mutableListOf<Boolean>()
        val pending = catalog.copy(pending = true)
        launchLoad(asked, loading, mutableListOf(), answers = List(10) { pending }, debounceMs = 0, retryMs = 1000, attempts = 3)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(3, asked.size)
        assertEquals(false, loading.last())
    }

    @Test fun noAnswerStopsWithoutRetryingAndAThrowIsTreatedTheSame() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val loading = mutableListOf<Boolean>()
        launchLoad(asked, loading, mutableListOf(), answers = listOf(null, catalog), debounceMs = 0, retryMs = 1000)
        advanceTimeBy(5000); runCurrent()
        assertEquals(1, asked.size)
        assertEquals(false, loading.last())
        val thrown = mutableListOf<Boolean>()
        loadComposerCatalog("codex", "/repo", { _, _ -> error("boom") }, quiet = false, onLoading = { thrown += it }, onCatalog = { fail() }, debounceMs = 0)
        assertEquals(listOf(true, false), thrown)
    }

    @Test fun aQuietRunStaysQuietWhenTheCachedAnswerIsFinal() = runTest {
        val loading = mutableListOf<Boolean>()
        launchLoad(mutableListOf(), loading, mutableListOf(), answers = listOf(catalog), debounceMs = 0, quiet = true)
        runCurrent()
        assertEquals(listOf(false), loading)
    }

    private fun kotlinx.coroutines.test.TestScope.launchLoad(
        asked: MutableList<Pair<String, String>>, loading: MutableList<Boolean>, got: MutableList<ProviderCommandCatalog>, answers: List<ProviderCommandCatalog?>,
        debounceMs: Long, retryMs: Long = 10_500, attempts: Int = 3, quiet: Boolean = false,
    ) = launch {
        var next = 0
        loadComposerCatalog("codex", "/repo", { instance, cwd -> asked += instance to cwd; answers[next++] }, quiet, { loading += it }, { got += it }, debounceMs, retryMs, attempts)
    }
}
