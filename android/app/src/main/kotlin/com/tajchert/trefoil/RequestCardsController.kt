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

/** Why request cards take no answer now, or null when they do: both answers need `orchestration:operate`, like any thread write. */
private fun requestCardsBlockedReason(client: ClientState): String? = when {
    client.connection != ConnectionStatus.Connected -> "Reconnect to answer."
    // Before the permission: that one is only known once the shell is live.
    !client.shellLive -> "Catching up with this machine…"
    !client.canWriteThreads -> "Only someone who can run agents on this machine can answer or decline."
    else -> null
}

/**
 * The view of [state] for the thread [client] shows. Its callbacks carry that machine and thread, never the ones current at the
 * tap, so a card still on screen after a switch cannot answer on another machine.
 */
internal fun requestCardsUi(state: RequestCardsState, client: ClientState, controller: RequestCardsController): RequestCardsUi {
    val target = client.environment?.id?.let { environmentId -> client.selectedThreadId?.let { ThreadTarget(environmentId, it) } }
    val blocked = requestCardsBlockedReason(client)
    return RequestCardsUi(
        canAnswer = blocked == null && target != null, blockedReason = blocked,
        answers = client.environment?.id?.let(state.answers::get).orEmpty(),
        onAnswerSecret = { request, answer -> if (target != null) controller.answerSecret(target, request, answer) },
        onAnswerFeedback = { request, send, includeConversation -> if (target != null) controller.answerFeedback(target, request, send, includeConversation) },
        target = target,
    )
}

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

    /** Answers [request] as shown in [target]; [answer] is held only by the call in flight. */
    fun answerSecret(target: ThreadTarget, request: SecretRequest, answer: SecretRequestAnswer) =
        send(target, request.threadId, request.itemId, if (answer is SecretRequestAnswer.Save) RequestAnswer.Accept else RequestAnswer.Decline, "Could not answer the request. Try again.") {
            client.answerSecretRequest(target.environmentId, request.threadId, request.itemId, answer)
        }

    fun answerFeedback(target: ThreadTarget, request: FeedbackRequest, send: Boolean, includeConversation: Boolean) {
        if (send && !request.complete) return
        send(target, request.threadId, request.itemId, if (send) RequestAnswer.Accept else RequestAnswer.Decline, "Could not send your answer. Try again.") {
            client.answerFeedbackRequest(target.environmentId, request.threadId, request.itemId, send, includeConversation)
        }
    }

    private fun send(target: ThreadTarget, threadId: String, itemId: String, answer: RequestAnswer, failure: String, block: suspend () -> Unit) {
        // The card is leaving the screen: another machine or thread is open now. [T3Client] checks again before sending.
        val current = client.state.value
        if (threadId != target.threadId || current.environment?.id != target.environmentId || current.selectedThreadId != target.threadId) return
        val environmentId = target.environmentId
        val key = requestCardKey(threadId, itemId)
        while (true) {
            val before = _state.value
            // An answer in flight, or one the server accepted, takes no second tap.
            when (before.answers[environmentId]?.get(key)) { is RequestAnswerState.Sending, is RequestAnswerState.Accepted -> return; else -> Unit }
            if (_state.compareAndSet(before, before.with(environmentId, key, RequestAnswerState.Sending(answer)))) break
        }
        scope.launch {
            val outcome = try { track { block() }; RequestAnswerState.Accepted(answer) }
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
