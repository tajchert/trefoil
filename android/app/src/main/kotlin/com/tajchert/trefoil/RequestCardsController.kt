/* Secret and feedback request answers adapted from T3 Code mobile `SecretRequestCard` and `FeedbackRequestCard` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.RequestAnswer
import com.tajchert.trefoil.ui.RequestAnswerState
import com.tajchert.trefoil.ui.RequestCardsUi
import com.tajchert.trefoil.ui.requestCardKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * How answers to request cards came out, in memory only, by environment id and then [requestCardKey]. It never holds what was
 * typed. An outcome outlives a reconnect or a machine switch, so an unknown one stays on its card; the card stops showing it
 * once the server reports the request as answered.
 */
data class RequestCardsState(val answers: Map<String, Map<String, RequestAnswerState>> = emptyMap())

/** Whether request cards can be answered now: both answers need `orchestration:operate`, like any thread write. */
internal fun canAnswerRequestCards(state: ClientState): Boolean = state.connection == ConnectionStatus.Connected && state.canWriteThreads

/** The conversation's view of [state] on the connected machine. */
internal fun requestCardsUi(state: RequestCardsState, client: ClientState, controller: RequestCardsController): RequestCardsUi = RequestCardsUi(
    canAnswer = canAnswerRequestCards(client),
    blockedReason = when {
        client.connection != ConnectionStatus.Connected -> "Reconnect to answer."
        !client.canWriteThreads -> "Only someone who can run agents on this machine can answer or decline."
        else -> null
    },
    answers = client.environment?.id?.let(state.answers::get).orEmpty(),
    onAnswerSecret = controller::answerSecret, onAnswerFeedback = controller::answerFeedback,
)

/**
 * Sends answers to `secret_request` and `feedback_request` cards. Each is sent once through [track] (counted as a mutation in
 * flight) and never replayed; an uncertain outcome is shown as unknown, a refusal with the server's reason, both on the card.
 */
class RequestCardsController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val _state = MutableStateFlow(RequestCardsState())
    val state: StateFlow<RequestCardsState> = _state.asStateFlow()

    /** [answer] is held only by the call in flight. */
    fun answerSecret(request: SecretRequest, answer: SecretRequestAnswer) =
        send(request.threadId, request.itemId, if (answer is SecretRequestAnswer.Save) RequestAnswer.Accept else RequestAnswer.Decline, "Could not answer the request. Try again.") { environmentId ->
            client.answerSecretRequest(environmentId, request.threadId, request.itemId, answer)
        }

    fun answerFeedback(request: FeedbackRequest, send: Boolean, includeConversation: Boolean) {
        if (send && !request.complete) return
        send(request.threadId, request.itemId, if (send) RequestAnswer.Accept else RequestAnswer.Decline, "Could not send your answer. Try again.") { environmentId ->
            client.answerFeedbackRequest(environmentId, request.threadId, request.itemId, send, includeConversation)
        }
    }

    private fun send(threadId: String, itemId: String, answer: RequestAnswer, failure: String, block: suspend (environmentId: String) -> Unit) {
        val environmentId = client.state.value.environment?.id ?: return
        val key = requestCardKey(threadId, itemId)
        while (true) {
            val before = _state.value
            // An answer in flight, or one the server accepted, takes no second tap.
            when (before.answers[environmentId]?.get(key)) { is RequestAnswerState.Sending, is RequestAnswerState.Accepted -> return; else -> Unit }
            if (_state.compareAndSet(before, before.with(environmentId, key, RequestAnswerState.Sending(answer)))) break
        }
        scope.launch {
            val outcome = try { track { block(environmentId) }; RequestAnswerState.Accepted(answer) }
            catch (e: CancellationException) { throw e }
            catch (_: UncertainOutcomeException) { RequestAnswerState.Unknown }
            catch (e: RequestAnswerRefused) { RequestAnswerState.Failed(e.message ?: failure) }
            // Any other failure happened before sending; its text is not the server's, so it is not shown.
            catch (_: Exception) { RequestAnswerState.Failed(failure) }
            _state.update { it.with(environmentId, key, outcome) }
        }
    }

    private fun RequestCardsState.with(environmentId: String, key: String, value: RequestAnswerState) =
        copy(answers = answers + (environmentId to answers[environmentId].orEmpty() + (key to value)))
}
