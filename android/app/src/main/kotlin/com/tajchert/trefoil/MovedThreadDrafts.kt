/* Follows T3 Code's subscribeMovedThreadDrafts (client-runtime state/peerLinks.ts) (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil

import com.tajchert.trefoil.attachments.ComposerAttachmentsController
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.HandoffState
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Every thread the live shell lists as moved away, as the reply draft here to the reply draft where it continues. */
internal fun departedReplies(state: ClientState): Map<ComposerDraftKey.Reply, ComposerDraftKey.Reply> {
    val environmentId = state.environment?.id ?: return emptyMap()
    if (state.connection != ConnectionStatus.Connected || !state.shellLive) return emptyMap()
    return state.threads.mapNotNull { row ->
        val handoff = ((if (row.id == state.selectedThreadId) state.selectedThreadHandoff else null) ?: row.handoff)?.takeIf { it.state == HandoffState.Departed } ?: return@mapNotNull null
        val target = handoff.threadId ?: return@mapNotNull null
        ComposerDraftKey.Reply(environmentId, row.id) to ComposerDraftKey.Reply(handoff.environmentId, target)
    }.toMap()
}

/**
 * Moves the unsent reply (text and attachments) of a thread that moved to another machine to where the thread continues,
 * because the copy left here takes no messages. Driven by the current state, not by the move happening, so a reply left
 * behind by an app restart moves too. It stays here, untouched, while it cannot move: the continuation already has a draft,
 * its machine is not one of [machines] (saved here), the stored drafts are not (or could not be) read, or a message is being sent.
 */
internal class MovedThreadDrafts(
    private val store: ComposerDraftStore, private val attachments: ComposerAttachmentsController,
    private val client: Flow<ClientState>, private val machines: Flow<Set<String>>, private val sendsInFlight: Flow<Set<String>>,
) {
    /** [scope] runs on the main thread, as [attachments] does. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        // Not awaitLoaded: storage that could not be read may hold a draft at the target.
        store.storedRead.first { it }
        val departed = client.distinctUntilChanged { a, b ->
            a.threads === b.threads && a.selectedThreadHandoff == b.selectedThreadHandoff && a.selectedThreadId == b.selectedThreadId &&
                a.environment?.id == b.environment?.id && a.connection == b.connection && a.shellLive == b.shellLive
        }.map(::departedReplies).distinctUntilChanged()
        // The keys, not the text: typing elsewhere wakes nothing.
        val waiting = combine(store.drafts.map { it.keys }.distinctUntilChanged(), attachments.state) { texts, files -> texts + files.keys }
        combine(departed, waiting, machines, sendsInFlight) { moves, keys, saved, sending ->
            if (sending.isNotEmpty()) emptyMap() else moves.filter { (from, to) -> from in keys && to.environmentId in saved }
        }.collect { moves -> moves.forEach { (from, to) -> move(from, to) } }
    }

    private fun move(from: ComposerDraftKey, to: ComposerDraftKey) {
        if (store.get(to) != null || !attachments.canMove(from, to)) return
        if (store.get(from) != null && !store.move(from, to)) return
        attachments.move(from, to)
    }
}
