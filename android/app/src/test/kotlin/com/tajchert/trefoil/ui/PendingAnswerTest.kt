package com.tajchert.trefoil.ui

import androidx.compose.runtime.saveable.SaverScope
import com.tajchert.trefoil.core.model.Question
import com.tajchert.trefoil.core.model.RuntimeRequest
import org.junit.Assert.*
import org.junit.Test

class PendingAnswerTest {
    private val free = Question("q1", "What should the release be called?")
    private val pick = Question("q2", "Which branch?", options = listOf("main", "dev"))
    private val multi = Question("q3", "Which checks?", options = listOf("lint", "tests", "screens"), multiple = true)
    private val two = RuntimeRequest("r", "Agent question", questions = listOf(free, pick))

    @Test fun answerModeUsesTheFirstAnswerableRequest() {
        val approval = RuntimeRequest("a", "Run command")
        val unsupported = RuntimeRequest("u", "Elsewhere", questions = listOf(free), canApprove = false)
        assertNull(answerModeRequest(listOf(approval, unsupported)))
        assertEquals("r", answerModeRequest(listOf(approval, unsupported, two))?.id)
    }

    @Test fun typedTextAnswersTheActiveQuestionAndNextMovesOn() {
        val typed = PendingAnswerDraft().withCustom(free, "  Trefoil 1.0 ")
        assertEquals("  Trefoil 1.0 ", typed.composerText(two))
        assertEquals(AnswerStep.Next(1), typed.step(two))
        assertEquals("Next", answerButtonLabel(two, typed))
        val second = typed.withActive(1)
        assertEquals("", second.composerText(two))
        assertEquals("Answer", answerButtonLabel(two, second))
    }

    @Test fun blankActiveQuestionBlocksUntilAnOptionIsChosen() {
        val onSecond = PendingAnswerDraft().withCustom(free, "Name").withActive(1)
        assertEquals(AnswerStep.Blocked, onSecond.step(two))
        val chosen = onSecond.toggled(pick, "dev")
        assertEquals(AnswerStep.Submit(PendingAnswerPayload(mapOf("q2" to listOf("dev")), mapOf("q1" to "Name"))), chosen.step(two))
    }

    @Test fun customTextIsSentTrimmedAndRawNeverMappedToAnOption() {
        val single = RuntimeRequest("r", "Q", questions = listOf(pick))
        val payload = PendingAnswerDraft().withCustom(pick, " main ").payload(single)
        assertEquals(PendingAnswerPayload(emptyMap(), mapOf("q2" to "main")), payload)
    }

    @Test fun choosingAnOptionClearsTypedTextAndTypingClearsOptions() {
        val typed = PendingAnswerDraft().toggled(multi, "lint").withCustom(multi, "all of them")
        assertTrue(typed.validSelections(multi).isEmpty())
        assertFalse(typed.isChosen(multi, "lint"))
        val chosen = typed.toggled(multi, "tests")
        assertNull(chosen.usableCustom(multi))
        assertEquals(listOf("tests"), chosen.validSelections(multi))
        // Blank text leaves the selection alone.
        assertEquals(listOf("tests"), chosen.withCustom(multi, " ").validSelections(multi))
    }

    @Test fun singleChoiceReplacesAndUntoggles() {
        val draft = PendingAnswerDraft().toggled(pick, "main").toggled(pick, "dev")
        assertEquals(listOf("dev"), draft.validSelections(pick))
        assertTrue(draft.toggled(pick, "dev").validSelections(pick).isEmpty())
        assertEquals(draft, draft.toggled(pick, "unknown"))
    }

    @Test fun customIgnoredWhenNotAllowedOrSelectionsRequired() {
        val noCustom = pick.copy(allowCustom = false)
        val draft = PendingAnswerDraft().withCustom(noCustom, "other")
        assertNull(draft.usableCustom(noCustom))
        assertEquals("Choose an option above", answerPlaceholder(noCustom))
        val needsTwo = multi.copy(minSelections = 2)
        val typed = PendingAnswerDraft(custom = mapOf("q3" to "anything"))
        assertFalse(typed.isAnswered(needsTwo))
        assertEquals("Choose an option above", answerPlaceholder(needsTwo))
        assertFalse(PendingAnswerDraft().toggled(needsTwo, "lint").isAnswered(needsTwo))
        assertTrue(PendingAnswerDraft().toggled(needsTwo, "lint").toggled(needsTwo, "tests").isAnswered(needsTwo))
    }

    @Test fun placeholders() {
        assertEquals("Type your answer", answerPlaceholder(free))
        assertEquals("Type your own answer, or leave this blank to use the selected option", answerPlaceholder(pick))
    }

    @Test fun optionalQuestionsCanBeSkippedAndSendTheirEmptySelection() {
        val optionalPick = pick.copy(required = false)
        val optionalMulti = multi.copy(id = "q4", required = false)
        val request = RuntimeRequest("r", "Q", questions = listOf(optionalPick, optionalMulti))
        val draft = PendingAnswerDraft()
        assertEquals(AnswerStep.Next(1), draft.step(request))
        assertEquals(PendingAnswerPayload(mapOf("q2" to emptyList(), "q4" to emptyList()), emptyMap()), draft.withActive(1).payload(request))
        // An optional multi-select below its minimum does not resolve.
        val partial = draft.toggled(optionalMulti.copy(minSelections = 2), "lint")
        assertFalse(partial.resolves(optionalMulti.copy(minSelections = 2)))
    }

    @Test fun lastQuestionJumpsBackToAMissingAnswer() {
        val draft = PendingAnswerDraft().toggled(pick, "main").withActive(1)
        assertEquals(AnswerStep.Next(0), draft.step(two))
        assertNull(draft.payload(two))
    }

    @Test fun activeIndexIsClamped() {
        assertEquals(1, PendingAnswerDraft(active = 7).activeIndex(two))
        assertEquals(pick, PendingAnswerDraft(active = -2).withActive(1).activeQuestion(two))
    }

    @Test fun draftsSurviveSaveAndRestore() {
        val drafts = mapOf("r" to PendingAnswerDraft(mapOf("q2" to listOf("dev")), mapOf("q1" to "Name"), 1), "s" to PendingAnswerDraft())
        val saved = with(PendingAnswerDraftsSaver) { SaverScope { true }.save(drafts) }!!
        assertEquals(drafts, PendingAnswerDraftsSaver.restore(saved))
    }
}
