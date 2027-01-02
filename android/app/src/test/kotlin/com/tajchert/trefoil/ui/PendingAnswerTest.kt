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
        val second = typed.withActive(two, 1)
        assertEquals("", second.composerText(two))
        assertEquals("Answer", answerButtonLabel(two, second))
    }

    @Test fun blankActiveQuestionBlocksUntilAnOptionIsChosen() {
        val onSecond = PendingAnswerDraft().withCustom(free, "Name").withActive(two, 1)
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

    @Test fun optionalQuestionsResolveLikeTheSession() {
        val optionalPick = pick.copy(required = false)
        val optionalMulti = multi.copy(id = "q4", required = false, minSelections = 2)
        val optionalFree = free.copy(id = "q5", required = false)
        val request = RuntimeRequest("r", "Q", questions = listOf(optionalPick, optionalMulti, optionalFree))
        val draft = PendingAnswerDraft()
        assertFalse(draft.isAnswered(optionalPick))
        assertTrue(draft.isAnswered(optionalMulti)) // nothing checked answers []
        assertTrue(draft.isAnswered(optionalFree)) // optional free text answers ""
        assertEquals(AnswerStep.Next(1), draft.step(request))
        // One of two required checks: unanswered, but optional, so it is left out by the session and does not block.
        val partial = draft.toggled(optionalMulti, "lint")
        assertFalse(partial.isAnswered(optionalMulti))
        assertTrue(partial.canSubmit(request))
        assertEquals(PendingAnswerPayload(mapOf("q2" to emptyList(), "q4" to listOf("lint"), "q5" to emptyList()), emptyMap()), partial.payload(request))
    }

    @Test fun requiredMultiSelectNeedsAChoice() {
        assertFalse(PendingAnswerDraft().resolves(multi))
        assertTrue(PendingAnswerDraft().toggled(multi, "lint").resolves(multi))
    }

    @Test fun anOptionalMultiSelectCanBeSentEmptyAndIsNotSkipped() {
        // The wire said nothing about `required`.
        val optional = multi.copy(emptyAllowed = true, minSelections = 2)
        val request = RuntimeRequest("r", "Q", questions = listOf(pick, optional, free))
        val answered = PendingAnswerDraft().toggled(pick, "main")
        assertTrue(answered.isAnswered(optional))
        assertEquals(1, answered.activeIndex(request))
        assertTrue(PendingAnswerDraft().canSubmit(RuntimeRequest("r", "Q", questions = listOf(optional))))
        assertEquals(emptyList<String>(), PendingAnswerDraft().payload(RuntimeRequest("r", "Q", questions = listOf(optional)))?.answers?.get("q3"))
        // One choice under the minimum still blocks; taking it back leaves the question answered and passed.
        assertFalse(answered.toggled(optional, "lint").resolves(optional))
        assertEquals(2, answered.toggled(optional, "lint").toggled(optional, "lint").activeIndex(request))
    }

    @Test fun moreThanMaxSelectionsBlocksEvenAnOptionalQuestion() {
        for (question in listOf(multi.copy(maxSelections = 2), multi.copy(maxSelections = 2, required = false))) {
            val request = RuntimeRequest("r", "Q", questions = listOf(question))
            val two = PendingAnswerDraft().toggled(question, "lint").toggled(question, "tests")
            assertTrue(two.canSubmit(request))
            val three = two.toggled(question, "screens")
            assertTrue(three.overLimit(question))
            assertFalse(three.isAnswered(question))
            assertEquals(AnswerStep.Blocked, three.step(request))
            assertNull(three.payload(request))
            assertTrue(three.withCustom(question, "typed").canSubmit(request))
        }
    }

    @Test fun lastQuestionJumpsBackToAMissingAnswer() {
        val draft = PendingAnswerDraft().toggled(pick, "main").withActive(two, 1)
        assertEquals(AnswerStep.Next(0), draft.step(two))
        assertNull(draft.payload(two))
    }

    @Test fun activeQuestionFollowsItsIdAcrossReorders() {
        val draft = PendingAnswerDraft().withCustom(pick, "dev")
        assertEquals(1, draft.activeIndex(two))
        val reordered = two.copy(questions = listOf(pick, free))
        assertEquals(pick, draft.activeQuestion(reordered))
        // Gone: the first unanswered question.
        assertEquals(free, PendingAnswerDraft(custom = mapOf("q2" to "dev"), activeId = "missing").activeQuestion(reordered))
        assertEquals(free, PendingAnswerDraft().activeQuestion(two))
    }

    @Test fun quickReplyChoiceReplacesTypedTextAndIsReadyToSend() {
        val single = RuntimeRequest("r", "Q", questions = listOf(pick))
        val draft = PendingAnswerDraft().withCustom(pick, "other").chosen(pick, "dev")
        assertEquals(PendingAnswerPayload(mapOf("q2" to listOf("dev")), emptyMap()), draft.payload(single))
        assertEquals(draft, draft.chosen(pick, "unknown"))
    }

    @Test fun choosingAnOptionDisplacesOnlyNonBlankTypedText() {
        val typed = PendingAnswerDraft().withCustom(pick, "  a branch of my own ")
        assertEquals(listOf("a branch of my own"), displacedCustomAnswers(typed, typed.toggled(pick, "dev")))
        assertEquals(listOf("a branch of my own"), displacedCustomAnswers(typed, typed.chosen(pick, "dev")))
        val several = PendingAnswerDraft().withCustom(multi, "all of them")
        assertEquals(listOf("all of them"), displacedCustomAnswers(several, several.toggled(multi, "lint")))
        assertTrue(displacedCustomAnswers(several.toggled(multi, "lint"), several.toggled(multi, "lint").toggled(multi, "tests")).isEmpty())
        val blank = PendingAnswerDraft().withCustom(pick, "  ")
        assertTrue(displacedCustomAnswers(blank, blank.toggled(pick, "dev")).isEmpty())
        // An option that is not offered changes nothing; neither does moving between questions, typing or clearing the field.
        assertTrue(displacedCustomAnswers(typed, typed.toggled(pick, "unknown")).isEmpty())
        assertTrue(displacedCustomAnswers(typed, typed.withActive(two, 0)).isEmpty())
        assertTrue(displacedCustomAnswers(typed, typed.withCustom(pick, "")).isEmpty())
        // Another question's typed answer stays where it is.
        val both = typed.withCustom(free, "Name")
        assertEquals(listOf("a branch of my own"), displacedCustomAnswers(both, both.toggled(pick, "dev")))
        assertEquals("Name", both.toggled(pick, "dev").custom["q1"])
    }

    @Test fun unsentAnswersFollowTheDraft() {
        assertEquals("one\n\ntwo", appendUnsentAnswers("", listOf("one", "two")))
        assertEquals("draft\n\none", appendUnsentAnswers("draft \n", listOf("one")))
    }

    @Test fun draftsSurviveSaveAndRestore() {
        val drafts = mapOf("r" to PendingAnswerDraft(mapOf("q2" to listOf("dev")), mapOf("q1" to "Name"), "q2"), "s" to PendingAnswerDraft())
        val saved = with(PendingAnswerDraftsSaver) { SaverScope { true }.save(drafts) }!!
        assertEquals(drafts, PendingAnswerDraftsSaver.restore(saved))
    }
}
