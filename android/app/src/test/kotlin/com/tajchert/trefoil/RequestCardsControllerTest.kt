package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.RequestAnswer
import com.tajchert.trefoil.ui.RequestAnswerState
import com.tajchert.trefoil.ui.requestCardKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class RequestCardsControllerTest {
    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"), connection = ConnectionStatus.Connected,
            canWrite = true, canWriteThreads = true, shellLive = true, selectedThreadId = "t"))
        val secrets = CopyOnWriteArrayList<Triple<String, String, SecretRequestAnswer>>()
        val reports = CopyOnWriteArrayList<List<Any>>()
        @Volatile var gate = CompletableDeferred(Unit)
        @Volatile var failure: Exception? = null
        override suspend fun answerSecretRequest(environmentId: String, threadId: String, itemId: String, answer: SecretRequestAnswer) {
            secrets += Triple(environmentId, itemId, answer); gate.await(); failure?.let { throw it }
        }
        override suspend fun answerFeedbackRequest(environmentId: String, threadId: String, itemId: String, send: Boolean, includeConversation: Boolean) {
            reports += listOf(environmentId, itemId, send, includeConversation); gate.await(); failure?.let { throw it }
        }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private val secret = SecretRequest("s", "t", SecretRequestStatus.Pending, "Key")
    private val report = FeedbackRequest("f", "t", FeedbackRequestStatus.Pending, FeedbackPreview("bug", "A", "B", "C", ""))
    private val value = "fake-secret-value"
    private val tracked = AtomicInteger()

    private fun run(block: suspend CoroutineScope.(Fake, RequestCardsController) -> Unit) = runBlocking {
        val fake = Fake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = RequestCardsController(scope, fake, track = { tracked.incrementAndGet(); it() })
        try { withTimeout(30_000) { block(fake, controller) } } finally { scope.cancel() }
    }
    private fun RequestCardsController.of(itemId: String, env: String = "env") = state.value.answers[env]?.get(requestCardKey("t", itemId))
    private suspend fun RequestCardsController.settled(itemId: String): RequestAnswerState {
        state.first { all -> all.answers["env"]?.get(requestCardKey("t", itemId)).let { it != null && it !is RequestAnswerState.Sending } }
        return of(itemId)!!
    }

    @Test fun anAnswerIsSentOnceAndCountedAsAMutation() = run { fake, controller ->
        fake.gate = CompletableDeferred()
        controller.answerSecret(secret, SecretRequestAnswer.SaveValue(value))
        assertEquals(RequestAnswerState.Sending(RequestAnswer.Accept), controller.of("s"))
        controller.answerSecret(secret, SecretRequestAnswer.SaveValue(value))
        controller.answerSecret(secret, SecretRequestAnswer.Decline)
        fake.gate.complete(Unit)
        assertEquals(RequestAnswerState.Accepted(RequestAnswer.Accept), controller.settled("s"))
        controller.answerSecret(secret, SecretRequestAnswer.Decline)
        assertEquals(RequestAnswerState.Accepted(RequestAnswer.Accept), controller.of("s"))
        assertEquals(1, fake.secrets.size)
        assertEquals(1, tracked.get())
        assertFalse("State never holds the value", controller.state.value.toString().contains(value))
    }

    @Test fun aRefusalKeepsTheServersReasonAndCanBeAnsweredAgain() = run { fake, controller ->
        fake.failure = RequestAnswerRefused("Could not store the secret.")
        controller.answerSecret(secret, SecretRequestAnswer.SaveValue(value))
        assertEquals(RequestAnswerState.Failed("Could not store the secret."), controller.settled("s"))
        fake.failure = null
        controller.answerSecret(secret, SecretRequestAnswer.Decline)
        controller.state.first { it.answers["env"]!!.values.single() == RequestAnswerState.Accepted(RequestAnswer.Decline) }
        assertEquals(2, fake.secrets.size)
    }

    @Test fun anUncertainOutcomeStaysUnknownAndIsNeverReplayed() = run { fake, controller ->
        fake.failure = UncertainOutcomeException("unknown")
        controller.answerSecret(secret, SecretRequestAnswer.SaveValue(value))
        assertEquals(RequestAnswerState.Unknown, controller.settled("s"))
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Disconnected)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Connected)
        assertEquals(RequestAnswerState.Unknown, controller.of("s"))
        assertEquals(1, fake.secrets.size)
    }

    @Test fun otherErrorsShowNoInternalText() = run { fake, controller ->
        fake.failure = IllegalStateException("internal $value")
        controller.answerSecret(secret, SecretRequestAnswer.SaveValue(value))
        assertEquals(RequestAnswerState.Failed("Could not answer the request. Try again."), controller.settled("s"))
    }

    @Test fun reportsCarryTheChoiceAndIncompleteOnesOnlyDecline() = run { fake, controller ->
        controller.answerFeedback(report.copy(complete = false), send = true, includeConversation = false)
        assertNull(controller.of("f"))
        controller.answerFeedback(report, send = true, includeConversation = true)
        assertEquals(RequestAnswerState.Accepted(RequestAnswer.Accept), controller.settled("f"))
        controller.answerFeedback(report.copy(itemId = "g", complete = false), send = false, includeConversation = false)
        assertEquals(RequestAnswerState.Accepted(RequestAnswer.Decline), controller.settled("g"))
        assertEquals(listOf(listOf("env", "f", true, true), listOf("env", "g", false, false)), fake.reports.toList())
    }

    @Test fun outcomesStayWithTheirMachine() = run { fake, controller ->
        controller.answerSecret(secret, SecretRequestAnswer.Decline)
        controller.settled("s")
        val here = fake.state.value
        assertEquals(1, requestCardsUi(controller.state.value, here, controller).answers.size)
        assertTrue(requestCardsUi(controller.state.value, here.copy(environment = here.environment!!.copy(id = "other")), controller).answers.isEmpty())
    }

    @Test fun answeringNeedsAConnectionAndTheRightToRunAgents() = run { fake, controller ->
        val live = fake.state.value
        fun ui(state: ClientState) = requestCardsUi(controller.state.value, state, controller)
        assertTrue(ui(live).canAnswer); assertNull(ui(live).blockedReason)
        ui(live.copy(connection = ConnectionStatus.Reconnecting)).let { assertFalse(it.canAnswer); assertEquals("Reconnect to answer.", it.blockedReason) }
        ui(live.copy(canWriteThreads = false)).let { assertFalse(it.canAnswer); assertTrue(it.blockedReason!!.startsWith("Only someone who can run agents")) }
    }
}
