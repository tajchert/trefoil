/* Answer rules adapted from T3 Code's pendingUserInput (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.runtime.saveable.Saver
import com.tajchert.trefoil.core.model.Question
import com.tajchert.trefoil.core.model.RuntimeRequest

/**
 * The user's unsent answer to one `user_input` request: chosen option labels and typed (custom) answers per question id,
 * and the question the composer is answering ([active]). Shared by the request card, the quick replies and the composer.
 */
internal data class PendingAnswerDraft(
    val selections: Map<String, List<String>> = emptyMap(),
    val custom: Map<String, String> = emptyMap(),
    val active: Int = 0,
)

/** Saves every request's draft of a conversation as plain lists, so a rotation or process restore keeps typed answers. */
internal val PendingAnswerDraftsSaver: Saver<Map<String, PendingAnswerDraft>, Any> = Saver(
    save = { drafts ->
        ArrayList(drafts.map { (requestId, draft) ->
            arrayListOf<Any>(requestId, draft.active,
                ArrayList(draft.selections.map { (question, labels) -> arrayListOf(question, ArrayList(labels)) }),
                ArrayList(draft.custom.map { (question, text) -> arrayListOf(question, text) }))
        })
    },
    restore = { saved ->
        @Suppress("UNCHECKED_CAST")
        (saved as List<List<Any>>).associate { entry ->
            val selections = (entry[2] as List<List<Any>>).associate { it[0] as String to (it[1] as List<String>).toList() }
            val custom = (entry[3] as List<List<Any>>).associate { it[0] as String to it[1] as String }
            entry[0] as String to PendingAnswerDraft(selections, custom, entry[1] as Int)
        }
    },
)

/** A request the composer can answer: it asks questions and this client can respond to it. */
internal fun RuntimeRequest.isAnswerable(): Boolean = questions.isNotEmpty() && canApprove

/** The request the composer answers while it is pending (the first answerable one), or null for normal messages. */
internal fun answerModeRequest(requests: List<RuntimeRequest>): RuntimeRequest? = requests.firstOrNull { it.isAnswerable() }

/** T3: a required multi-select with a minimum needs checked options; typed text cannot stand in for them. */
internal val Question.selectionsRequired: Boolean get() = multiple && required && minSelections != null

/** Whether typed text can answer this question at all. */
internal val Question.acceptsCustom: Boolean get() = allowCustom && !selectionsRequired

/** The typed answer that would be sent for this question (trimmed), or null when there is none or it is not allowed. */
internal fun PendingAnswerDraft.usableCustom(question: Question): String? =
    custom[question.id]?.trim()?.takeIf { it.isNotEmpty() && question.acceptsCustom }

/** The chosen labels that name an offered option, deduplicated, in selection order. */
internal fun PendingAnswerDraft.validSelections(question: Question): List<String> =
    selections[question.id].orEmpty().filter { it in question.options }.distinct()

/** Whether the question has an answer to send: a usable typed answer, or enough chosen options (T3 `resolvePendingUserInputAnswer`). */
internal fun PendingAnswerDraft.isAnswered(question: Question): Boolean {
    if (usableCustom(question) != null) return true
    val chosen = validSelections(question)
    if (chosen.isEmpty()) return false
    return !question.multiple || chosen.size >= (question.minSelections ?: 1)
}

/** Whether the question lets the user move on: answered, or optional and left blank (an optional partial multi-select still blocks). */
internal fun PendingAnswerDraft.resolves(question: Question): Boolean {
    if (isAnswered(question)) return true
    if (question.required) return false
    return validSelections(question).isEmpty()
}

/** The index of the question the composer is answering, clamped to the request's questions. */
internal fun PendingAnswerDraft.activeIndex(request: RuntimeRequest): Int = active.coerceIn(0, (request.questions.size - 1).coerceAtLeast(0))

internal fun PendingAnswerDraft.activeQuestion(request: RuntimeRequest): Question? = request.questions.getOrNull(activeIndex(request))

/** Whether every question of the request resolves, so the whole answer can be sent. */
internal fun PendingAnswerDraft.canSubmit(request: RuntimeRequest): Boolean = request.questions.isNotEmpty() && request.questions.all { resolves(it) }

/** The composer text of the active question; it is that question's typed answer. */
internal fun PendingAnswerDraft.composerText(request: RuntimeRequest): String = activeQuestion(request)?.let { custom[it.id] }.orEmpty()

/** Typing a custom answer: a non-blank one clears the question's chosen options (T3 `setPendingUserInputCustomAnswer`). */
internal fun PendingAnswerDraft.withCustom(question: Question, text: String): PendingAnswerDraft {
    if (!question.allowCustom) return this
    val nextSelections = if (text.isBlank()) selections else selections - question.id
    return copy(custom = custom + (question.id to text), selections = nextSelections)
}

/** Toggling an option clears the question's typed answer (T3 `togglePendingUserInputOptionSelection`). Single choice replaces. */
internal fun PendingAnswerDraft.toggled(question: Question, option: String): PendingAnswerDraft {
    if (option !in question.options) return this
    val current = validSelections(question)
    val next = if (question.multiple) { if (option in current) current - option else current + option }
        else if (option in current) emptyList() else listOf(option)
    return copy(selections = selections + (question.id to next), custom = custom - question.id)
}

/** Shows an option as chosen only while no typed answer overrides it. */
internal fun PendingAnswerDraft.isChosen(question: Question, option: String): Boolean =
    usableCustom(question) == null && option in validSelections(question)

internal fun PendingAnswerDraft.withActive(index: Int): PendingAnswerDraft = copy(active = index)

/** The two maps `answer` takes: chosen labels per question (typed-over questions left out) and trimmed typed answers. */
internal data class PendingAnswerPayload(val answers: Map<String, List<String>>, val customAnswers: Map<String, String>)

/** The answer to send, or null while a question still needs one. Optional questions left blank get no typed answer and their (empty) selection. */
internal fun PendingAnswerDraft.payload(request: RuntimeRequest): PendingAnswerPayload? {
    if (!canSubmit(request)) return null
    val answers = LinkedHashMap<String, List<String>>()
    val customAnswers = LinkedHashMap<String, String>()
    request.questions.forEach { question ->
        val typed = usableCustom(question)
        if (typed != null) customAnswers[question.id] = typed
        else answers[question.id] = validSelections(question)
    }
    return PendingAnswerPayload(answers, customAnswers)
}

/** What Send does in answer mode: move to the next question, or send the whole answer from the last one. */
internal sealed interface AnswerStep {
    data object Blocked : AnswerStep
    data class Next(val index: Int) : AnswerStep
    data class Submit(val payload: PendingAnswerPayload) : AnswerStep
}

/**
 * Send in answer mode. The active question must resolve. Before the last question it moves on; on the last one it sends
 * when every question resolves, and otherwise moves to the first question that still needs an answer.
 */
internal fun PendingAnswerDraft.step(request: RuntimeRequest): AnswerStep {
    val question = activeQuestion(request) ?: return AnswerStep.Blocked
    if (!resolves(question)) return AnswerStep.Blocked
    val index = activeIndex(request)
    if (index < request.questions.lastIndex) return AnswerStep.Next(index + 1)
    payload(request)?.let { return AnswerStep.Submit(it) }
    val missing = request.questions.indexOfFirst { !resolves(it) }
    return if (missing >= 0 && missing != index) AnswerStep.Next(missing) else AnswerStep.Blocked
}

/** The composer's primary button label in answer mode: Next until the last question, then Answer. */
internal fun answerButtonLabel(request: RuntimeRequest, draft: PendingAnswerDraft): String =
    if (draft.activeIndex(request) < request.questions.lastIndex) "Next" else "Answer"

/** The composer placeholder in answer mode, after T3's pending-input composer. */
internal fun answerPlaceholder(question: Question): String = when {
    !question.acceptsCustom -> "Choose an option above"
    question.options.isEmpty() -> "Type your answer"
    else -> "Type your own answer, or leave this blank to use the selected option"
}
