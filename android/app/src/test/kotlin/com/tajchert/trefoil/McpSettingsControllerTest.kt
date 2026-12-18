package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.McpSettingsAccess
import com.tajchert.trefoil.ui.mcpSettingsAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Test

class McpSettingsControllerTest {
    private val machine = SavedEnvironment("env", "Studio", "https://example.test", "token")

    private class Client(initial: ClientState) : TrefoilClient {
        override val state = MutableStateFlow(initial)
        var reads = 0
        val writes = mutableListOf<String>()
        var write = CompletableDeferred<Unit>()
        var settings = McpSettings(listOf(McpServerEntry("files", true, "npx files")), emptyList())
        override suspend fun readMcpSettings(environmentId: String): McpSettings { reads++; return settings }
        override suspend fun setMcpServerEnabled(environmentId: String, name: String, enabled: Boolean) { writes += "$environmentId $name $enabled"; write.await() }
        override suspend fun setAgentMcpServerOff(environmentId: String, name: String, off: Boolean) { writes += "$environmentId $name off=$off"; write.await() }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean) = error("unused")
        override suspend fun connect(environment: SavedEnvironment) = Unit
        override suspend fun disconnect() = Unit
        override suspend fun selectThread(threadId: String) = Unit
        override suspend fun sendMessage(text: String) = Unit
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) = Unit
        override suspend fun reconnect() = Unit
        override fun close() = Unit
    }

    private fun live() = ClientState(environment = machine, connection = ConnectionStatus.Connected, shellLive = true, canManageProviders = true, canWriteSettings = true)

    @Test fun sendsOneChangeAtATimeAndReadsTheResultWhateverItWas() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val client = Client(live())
        var tracked = 0
        val controller = McpSettingsController(scope, client, track = { tracked++; it() })
        controller.open()
        assertEquals(1, client.reads)
        controller.setServer("files", false)
        controller.setServer("files", true)
        controller.setAgentServer("jira", false)
        assertEquals(listOf("env files false"), client.writes)
        assertEquals(McpSwitchKey("files", agent = false), controller.state.value.changing)
        client.write.completeExceptionally(McpSettingsException("The change was not confirmed."))
        assertNull(controller.state.value.changing)
        assertEquals("The change was not confirmed.", controller.state.value.changeError)
        assertEquals(2, client.reads)
        // The switch shows "on"; turning it off is what the client is told.
        client.write = CompletableDeferred(Unit)
        controller.setAgentServer("jira", false)
        assertEquals(listOf("env files false", "env jira off=true"), client.writes)
        assertNull(controller.state.value.changeError)
        assertEquals(2, tracked)
        scope.cancel()
    }

    @Test fun readsAgainOnceLiveAndClosesWhenTheMachineChanges() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val client = Client(live())
        val controller = McpSettingsController(scope, client)
        client.state.value = client.state.value.copy(shellLive = false)
        assertEquals(0, client.reads)
        controller.open()
        client.state.value = client.state.value.copy(shellLive = true)
        assertEquals(2, client.reads)
        client.state.value = client.state.value.copy(environment = machine.copy(id = "other"))
        assertNull(controller.state.value.environmentId)
        controller.setServer("files", false)
        assertTrue(client.writes.isEmpty())
        scope.cancel()
    }

    @Test fun closingTheScreenCannotStartASecondWriteBesideTheFirst() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val client = Client(live())
        val controller = McpSettingsController(scope, client)
        controller.open()
        controller.setServer("files", false)
        controller.close()
        controller.open()
        assertEquals(McpSwitchKey("files", agent = false), controller.state.value.changing)
        controller.setServer("files", true)
        assertEquals(listOf("env files false"), client.writes)
        val reads = client.reads
        client.write.complete(Unit)
        assertNull(controller.state.value.changing)
        assertEquals("the reopened screen reads what the write left", reads + 1, client.reads)
        client.write = CompletableDeferred(Unit)
        controller.setServer("files", true)
        assertEquals(listOf("env files false", "env files true"), client.writes)
        scope.cancel()
    }

    @Test fun switchesNeedALiveMachineAndTheirScope() {
        assertEquals(McpSettingsAccess(live = true, canSwitchServers = true, canSwitchAgentServers = true), mcpSettingsAccess(live()))
        assertEquals(McpSettingsAccess(live = false, canSwitchServers = false, canSwitchAgentServers = false), mcpSettingsAccess(live().copy(shellLive = false)))
        assertEquals(McpSettingsAccess(live = true, canSwitchServers = false, canSwitchAgentServers = true), mcpSettingsAccess(live().copy(canManageProviders = false)))
    }
}
