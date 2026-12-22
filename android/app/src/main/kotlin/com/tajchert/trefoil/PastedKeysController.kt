/* Saving pasted keys adapted from T3 Code mobile `useSecurePastedKeys` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.PastedKeysUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Open offers by environment id and then thread id. In memory only, and never printed: see [PastedKeyOffer]. */
class PastedKeysState(val offers: Map<String, Map<String, PastedKeyOffer>> = emptyMap()) {
    override fun toString() = "PastedKeysState(redacted)"
}

/** Whether a pasted key can be stored now: T3 needs `orchestration:operate` and the server's `pastedSecretFiles`. */
internal fun canStorePastedKeys(state: ClientState): Boolean =
    state.connection == ConnectionStatus.Connected && state.canWriteThreads && state.pastedSecretFilesSupported

/** The composer's view of [state] on the connected machine. */
internal fun pastedKeysUi(state: PastedKeysState, client: ClientState, controller: PastedKeysController): PastedKeysUi {
    val environmentId = client.environment?.id ?: return PastedKeysUi()
    return PastedKeysUi(
        canStore = canStorePastedKeys(client),
        blockedReason = when {
            client.connection != ConnectionStatus.Connected -> "Reconnect to save privately."
            !client.canWriteThreads -> "Only someone who can run agents on this machine can save privately."
            !client.pastedSecretFilesSupported -> "This machine can't save keys privately."
            else -> null
        },
        offers = state.offers[environmentId].orEmpty(),
        onOffer = { threadId, offer -> controller.offer(environmentId, threadId, offer) },
        onSave = { threadId -> controller.save(environmentId, threadId) },
        onTake = { threadId, offer -> controller.take(environmentId, threadId, offer) },
    )
}

/**
 * Holds keys taken out of a paste until the user saves them or keeps them as text. A key is stored only on the user's tap, one
 * after another, each sent once through [track] (counted as a mutation in flight) and never replayed. A failure or an unknown
 * outcome keeps the keys here, so they can be saved again or pasted as text; nothing puts them in a draft by itself.
 */
class PastedKeysController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private val _state = MutableStateFlow(PastedKeysState())
    val state: StateFlow<PastedKeysState> = _state.asStateFlow()

    /** Opens [offer]; an open one stays. */
    fun offer(environmentId: String, threadId: String, offer: PastedKeyOffer) { change(environmentId, threadId) { it ?: offer } }

    /** Stores the keys that have no file yet. */
    fun save(environmentId: String, threadId: String) {
        if (client.state.value.environment?.id != environmentId || !canStorePastedKeys(client.state.value)) return
        val saving = change(environmentId, threadId) { offer ->
            if (offer == null || offer.status == PastedKeyStatus.Saving || offer.status == PastedKeyStatus.Saved) return
            offer.with(status = PastedKeyStatus.Saving)
        } ?: return
        scope.launch {
            var current: PastedKeyOffer = saving
            /** Null once the offer was dropped (its machine was forgotten). */
            fun move(next: PastedKeyOffer): PastedKeyOffer? {
                val expected = current
                current = next
                return change(environmentId, threadId) { if (it === expected) next else it }?.takeIf { it === next }
            }
            for (secret in saving.secrets.drop(saving.files.size)) {
                var file: String? = null
                val failure = try { track { file = client.storePastedSecret(environmentId, threadId, secret.value) }; null }
                catch (e: CancellationException) { throw e }
                catch (_: UncertainOutcomeException) { PastedKeyStatus.Unknown }
                catch (e: PastedSecretRefused) { PastedKeyStatus.Failed(e.message ?: FAILED) }
                // Any other failure happened before sending; its text is not the server's, so it is not shown.
                catch (_: Exception) { PastedKeyStatus.Failed(FAILED) }
                val stored = file
                if (failure != null || stored == null) { move(current.with(status = failure ?: PastedKeyStatus.Unknown)); return@launch }
                move(current.with(files = current.files + stored)) ?: return@launch
            }
            move(current.with(status = PastedKeyStatus.Saved))
        }
    }

    /** Removes [offer] for the composer that puts its text in; false when it is no longer the open one, or is being saved. */
    fun take(environmentId: String, threadId: String, offer: PastedKeyOffer): Boolean {
        if (offer.status == PastedKeyStatus.Saving) return false
        change(environmentId, threadId) { if (it === offer) null else return false }
        return true
    }

    /** Drops every key pasted for [environmentId]. */
    fun clear(environmentId: String) {
        while (true) { val before = _state.value; if (_state.compareAndSet(before, PastedKeysState(before.offers - environmentId))) return }
    }

    /** Swaps one thread's offer atomically and returns the new one. */
    private inline fun change(environmentId: String, threadId: String, block: (PastedKeyOffer?) -> PastedKeyOffer?): PastedKeyOffer? {
        while (true) {
            val before = _state.value
            val threads = before.offers[environmentId].orEmpty()
            val next = block(threads[threadId])
            if (next === threads[threadId]) return next
            val changed = if (next == null) threads - threadId else threads + (threadId to next)
            if (_state.compareAndSet(before, PastedKeysState(before.offers + (environmentId to changed)))) return next
        }
    }

    private companion object { const val FAILED = "Could not save the secret. Try again." }
}
