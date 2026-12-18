package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.McpSignInStep
import com.tajchert.trefoil.ui.forConversation
import com.tajchert.trefoil.ui.isSignedIn
import com.tajchert.trefoil.ui.mcpNoticeSignedIn
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class McpSignInControllerTest {
    private val target = McpSignInTarget("t", "pt", "linear")

    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            connection = ConnectionStatus.Connected, canWrite = true, canWriteThreads = true, canManageProviders = true))
        val starts = mutableListOf<McpSignInTarget>()
        val completes = mutableListOf<String>()
        var gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var start: McpSignInStart = McpSignInStart("https://auth.example/a", null)
        var failure: Exception? = null
        override suspend fun startMcpSignIn(environmentId: String, target: McpSignInTarget): McpSignInStart {
            starts += target; gate.await(); failure?.let { throw it }; return start
        }
        override suspend fun completeMcpSignIn(environmentId: String, target: McpSignInTarget, callbackUrl: String): String {
            completes += callbackUrl; gate.await(); failure?.let { throw it }; return "2026-12-01T10:00:00Z"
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

    private fun <T> run(block: suspend CoroutineScope.(Fake, McpSignInController) -> T) = runBlocking {
        val fake = Fake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { block(fake, McpSignInController(scope, fake)) } finally { scope.cancel() }
    }

    @Test fun openingThePageThenFinishingSignsIn() = run { fake, controller ->
        controller.open(target)
        controller.openPage()
        assertEquals("https://auth.example/a", controller.pageToOpen(withTimeout(30_000) { controller.pageOpens.first() }))
        val pasting = controller.state.first { it.sheet?.step == McpSignInStep.Paste && !it.sheet!!.busy }
        assertNull(pasting.sheet!!.error)
        controller.finish("http://127.0.0.1:1/cb?code=c")
        val done = controller.state.first { it.sheet == null }
        assertEquals(listOf("http://127.0.0.1:1/cb?code=c"), fake.completes)
        assertEquals(mapOf("env" to mapOf("t\u0000linear" to "2026-12-01T10:00:00Z")), done.signedIn)
        val ui = mcpSignInUi(done, fake.state.value, controller)
        assertTrue(ui.isSignedIn(target, "2026-12-01T09:59:00Z"))
        assertFalse("A newer notice asks again", ui.isSignedIn(target, "2026-12-01T10:05:00Z"))
    }

    @Test fun anAlreadySignedInServerClosesTheSheetWithoutAPage() = run { fake, controller ->
        fake.start = McpSignInStart(null, "2026-12-01T11:00:00Z")
        controller.open(target)
        controller.openPage()
        val done = controller.state.first { it.sheet == null }
        assertEquals("2026-12-01T11:00:00Z", done.signedIn["env"]?.values?.single())
        assertTrue(fake.completes.isEmpty())
    }

    @Test fun aSecondTapWhileBusySendsNothingAndLateRepliesAreDropped() = run { fake, controller ->
        fake.gate = CompletableDeferred()
        controller.open(target)
        controller.openPage(); controller.openPage()
        controller.state.first { it.sheet?.busy == true }
        controller.close()
        fake.gate.complete(Unit)
        delay(100)
        assertEquals(1, fake.starts.size)
        assertNull("A reply after close is ignored", controller.state.value.sheet)
    }

    @Test fun refusalsStayInTheSheetAndUncertaintyGoesBackToTheStart() = run { fake, controller ->
        controller.open(target)
        controller.openPage()
        controller.state.first { it.sheet?.step == McpSignInStep.Paste && !it.sheet!!.busy }
        fake.failure = McpSignInRefused("The server refused the code")
        controller.finish("http://127.0.0.1/cb")
        val refused = controller.state.first { it.sheet?.error != null }.sheet!!
        assertEquals("The server refused the code", refused.error)
        assertEquals(McpSignInStep.Paste, refused.step)
        fake.failure = UncertainOutcomeException("x")
        controller.finish("http://127.0.0.1/cb")
        val uncertain = controller.state.first { it.sheet?.error?.contains("uncertain") == true }.sheet!!
        assertEquals("Reconcile by starting again", McpSignInStep.Open, uncertain.step)
        assertEquals(2, fake.completes.size)
    }

    @Test fun noPermissionNoSheetAndAnotherMachineClosesIt() = run { fake, controller ->
        fake.state.value = fake.state.value.copy(canManageProviders = false)
        controller.open(target)
        assertNull(controller.state.value.sheet)
        fake.state.value = fake.state.value.copy(canManageProviders = true)
        controller.open(target)
        assertNotNull(controller.state.value.sheet)
        fake.state.value = fake.state.value.copy(connection = ConnectionStatus.Reconnecting)
        delay(50)
        assertNotNull("A reconnect of the same machine keeps the sheet", controller.state.value.sheet)
        fake.state.value = fake.state.value.copy(environment = SavedEnvironment("other", "There", "https://there.example", "unused"))
        controller.state.first { it.sheet == null }
        Unit
    }

    @Test fun pageOpenFailuresReturnToTheFirstStep() = run { _, controller ->
        controller.open(target)
        controller.openPage()
        controller.state.first { it.sheet?.step == McpSignInStep.Paste && !it.sheet!!.busy }
        controller.pageOpenFailed()
        assertEquals(McpSignInStep.Open, controller.state.value.sheet?.step)
        assertNotNull(controller.state.value.sheet?.error)
        Unit
    }

    @Test fun aStartThatLandsAfterCancelOrAMachineSwitchOpensNoPage() = run { fake, controller ->
        fake.gate = CompletableDeferred()
        controller.open(target)
        controller.openPage()
        controller.state.first { it.sheet?.busy == true }
        controller.close()
        fake.gate.complete(Unit)
        assertNull("Not queued for a closed sheet", withTimeoutOrNull(300) { controller.pageOpens.first() })
        // Queued while open, then the sheet moved on before the activity took it: dropped on delivery.
        controller.open(target)
        controller.openPage()
        val page = withTimeout(30_000) { controller.pageOpens.first() }
        fake.state.value = fake.state.value.copy(environment = SavedEnvironment("other", "There", "https://there.example", "unused"))
        controller.state.first { it.sheet == null }
        assertNull(controller.pageToOpen(page))
        assertEquals("Page objects never print their address", false, page.toString().contains("auth.example"))
    }

    @Test fun reopeningReusesTheChallengeAndARestartClearsIt() = run { fake, controller ->
        controller.open(target)
        controller.openPage()
        val first = withTimeout(30_000) { controller.pageOpens.first() }
        val pasting = controller.state.first { it.sheet?.step == McpSignInStep.Paste && !it.sheet!!.busy }.sheet!!
        controller.pageOpenFailed()
        controller.openPage()
        val again = withTimeout(30_000) { controller.pageOpens.first() }
        assertEquals(1, fake.starts.size)
        assertEquals(controller.pageToOpen(first), controller.pageToOpen(again))
        assertEquals("Same challenge: the pasted address stays", pasting.challenge, controller.state.value.sheet!!.challenge)
        assertEquals(McpSignInStep.Paste, controller.state.value.sheet!!.step)
        fake.failure = UncertainOutcomeException("x")
        controller.finish("http://127.0.0.1/cb")
        controller.state.first { it.sheet?.error?.contains("uncertain") == true }
        fake.failure = null
        fake.start = McpSignInStart("https://auth.example/b", null)
        controller.openPage()
        assertEquals("https://auth.example/b", controller.pageToOpen(withTimeout(30_000) { controller.pageOpens.first() }))
        val restarted = controller.state.first { it.sheet?.step == McpSignInStep.Paste && !it.sheet!!.busy }.sheet!!
        assertEquals(2, fake.starts.size)
        assertEquals("A new challenge clears the pasted address", pasting.challenge + 1, restarted.challenge)
    }

    @Test fun theSheetShowsOnlyInTheConversationItCameFrom() = run { fake, controller ->
        controller.open(target, conversationThreadId = "t")
        val ui = mcpSignInUi(controller.state.value, fake.state.value, controller)
        assertNotNull(ui.forConversation("t").sheet)
        assertNull("Another thread's conversation", ui.forConversation("side").sheet)
        val inspector = ui.forConversation(null)
        assertNull(inspector.sheet); assertFalse("The read-only inspector never signs in", inspector.canSignIn)
    }

    @Test fun signedInComparesInstants() {
        assertFalse(mcpNoticeSignedIn(null, "2026-12-01T10:00:00Z"))
        assertTrue(mcpNoticeSignedIn("2026-12-01T10:00:00Z", "2026-12-01T10:00:00Z"))
        assertTrue("Fractional seconds compare as instants", mcpNoticeSignedIn("2026-12-01T10:00:00.500Z", "2026-12-01T10:00:00Z"))
        assertFalse(mcpNoticeSignedIn("2026-12-01T10:00:00Z", "2026-12-01T10:00:00.001Z"))
        assertTrue("A notice without a time is covered", mcpNoticeSignedIn("2026-12-01T10:00:00Z", null))
    }
}
