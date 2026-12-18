package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.McpSettings
import com.tajchert.trefoil.core.model.TrefoilClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One switch of the MCP screen: a server of T3's own, or (with [agent]) one an agent configures. */
data class McpSwitchKey(val name: String, val agent: Boolean)

/** The MCP servers screen; closed while [environmentId] is null. [settings] stay shown while a newer read runs. */
data class McpSettingsViewState(
    val environmentId: String? = null,
    val settings: McpSettings? = null,
    val loading: Boolean = false,
    val loadError: String? = null,
    val changing: McpSwitchKey? = null,
    val changeError: String? = null,
)

/**
 * Reads and switches a machine's MCP servers. Each change is sent once through [track] (a counted mutation), never
 * replayed, and followed by a read that shows what the server holds. Switching machines closes the screen.
 */
class McpSettingsController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val _state = MutableStateFlow(McpSettingsViewState())
    val state: StateFlow<McpSettingsViewState> = _state.asStateFlow()
    private var reading: Job? = null
    /** The write in flight per machine. Kept outside [state], so closing the screen cannot let a second one start. */
    private val writing = mutableMapOf<String, McpSwitchKey>()

    init {
        scope.launch {
            client.state.map { it.environment?.id to it.shellLive }.distinctUntilChanged().collect { (environmentId, live) ->
                val open = _state.value.environmentId ?: return@collect
                if (environmentId != open) close() else if (live) refresh()
            }
        }
    }

    fun open() {
        val environmentId = client.state.value.environment?.id ?: return
        _state.value = McpSettingsViewState(environmentId, changing = writing[environmentId])
        refresh()
    }

    fun close() { reading?.cancel(); _state.value = McpSettingsViewState() }

    fun refresh() {
        val environmentId = _state.value.environmentId ?: return
        reading?.cancel()
        _state.update { it.copy(loading = true, loadError = null) }
        reading = scope.launch {
            try {
                val settings = client.readMcpSettings(environmentId)
                _state.update { if (it.environmentId == environmentId) it.copy(settings = settings, loading = false) else it }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _state.update { if (it.environmentId == environmentId) it.copy(loading = false, loadError = error.message ?: "The MCP servers could not be read.") else it }
            }
        }
    }

    fun setServer(name: String, enabled: Boolean) = change(McpSwitchKey(name, agent = false)) { client.setMcpServerEnabled(it, name, enabled) }

    /** [on] is what the switch shows: agents in T3 Code load the server they configure themselves. */
    fun setAgentServer(name: String, on: Boolean) = change(McpSwitchKey(name, agent = true)) { client.setAgentMcpServerOff(it, name, off = !on) }

    /** One change at a time; a tap while another is in flight is dropped, not queued. */
    private fun change(key: McpSwitchKey, block: suspend (String) -> Unit) {
        val environmentId = _state.value.environmentId ?: return
        if (environmentId in writing) return
        writing[environmentId] = key
        _state.update { it.copy(changing = key, changeError = null) }
        scope.launch {
            val failure = try { track { block(environmentId) }; null }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { error.message ?: "The change failed." }
            finally { writing -= environmentId }
            if (_state.value.environmentId != environmentId) return@launch
            _state.update { it.copy(changing = null, changeError = failure) }
            refresh()
        }
    }
}
