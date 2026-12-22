/* Composer attachment flow modelled on T3 Code apps/mobile composer attachments (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.attachments

import com.tajchert.trefoil.core.model.AttachmentSource
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.UploadedAttachment
import com.tajchert.trefoil.core.session.ComposerDraftKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * One attachment chip: preparing (reading/resizing), uploading with [progress], uploaded, or failed with [error].
 * [sending]: a message referencing it is in flight, so it cannot be removed.
 */
data class ComposerAttachment(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val sizeBytes: Long? = null,
    val progress: Float? = null,
    val uploaded: UploadedAttachment? = null,
    val error: String? = null,
    val sending: Boolean = false,
) {
    val pending: Boolean get() = uploaded == null && error == null
}

/**
 * A picked photo or file; [prepare] reads (and for photos resizes) it into the bytes to upload. Never logged. [discard]
 * deletes local copies it made: before a retry prepares again (`final` false) and once the pick leaves the composer
 * (`final` true, which also deletes a camera capture).
 */
class AttachmentPick(val name: String, val isImage: Boolean, val prepare: suspend () -> AttachmentSource, val discard: (final: Boolean) -> Unit = {})

/** On the chip of an attachment whose thread moved to another machine ([ComposerAttachmentsController.move]). */
internal const val ATTACHMENT_MOVED = "Thread moved. Retry to upload"

/** Why a composer with these attachments cannot send yet, or null when it can. */
fun attachmentSendHold(attachments: List<ComposerAttachment>): String? = when {
    attachments.any { it.pending } -> "Wait for attachments to finish uploading"
    attachments.any { it.error != null } -> "Remove or retry the attachments that failed"
    else -> null
}

/**
 * Attachments per composer draft ([ComposerDraftKey]), held for the ViewModel lifetime like download progress. Each pick
 * is prepared and uploaded once on its draft's environment (two at a time); a failure stays on its chip with Retry,
 * which is an explicit new upload; only an upload broken by a lost connection restarts by itself. Removing an uploaded attachment releases it on the server. The
 * message sends [ready] attachments by reference; [sent] drops exactly those once the send was accepted, so a failed
 * or uncertain send keeps the draft and its attachments.
 */
class ComposerAttachmentsController(private val scope: CoroutineScope, private val client: TrefoilClient) {
    private val _state = MutableStateFlow<Map<ComposerDraftKey, List<ComposerAttachment>>>(emptyMap())
    val state: StateFlow<Map<ComposerDraftKey, List<ComposerAttachment>>> = _state.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private val picks = mutableMapOf<String, AttachmentPick>()
    private val uploads = Semaphore(2)

    fun add(key: ComposerDraftKey, picked: List<AttachmentPick>) = fill(key, reserve(key, picked.size), picked)

    /**
     * [count] placeholder chips, added synchronously while the picks are still being described, so the composer holds
     * its send until they are [fill]ed (or [drop]ped) rather than sending without them.
     */
    fun reserve(key: ComposerDraftKey, count: Int): List<String> {
        if (count <= 0) return emptyList()
        val added = List(count) { ComposerAttachment(UUID.randomUUID().toString(), "Reading…", isImage = false) }
        _state.update { it + (key to (it[key].orEmpty() + added)) }
        return added.map { it.id }
    }

    /** Replaces the [reserve]d placeholders with [picked] and uploads them; a placeholder removed meanwhile drops its pick. */
    fun fill(key: ComposerDraftKey, ids: List<String>, picked: List<AttachmentPick>) {
        val started = mutableListOf<String>()
        ids.zip(picked).forEach { (id, pick) ->
            if (find(key, id) == null) { pick.discard(true); return@forEach }
            picks[id] = pick
            change(key, id) { it.copy(name = pick.name, isImage = pick.isImage) }
            started += id
        }
        picked.drop(ids.size).forEach { it.discard(true) }
        drop(key, ids.drop(picked.size))
        started.forEach { start(key, it) }
    }

    /** Removes [reserve]d placeholders whose picks could not be read. */
    fun drop(key: ComposerDraftKey, ids: List<String>) {
        if (ids.isEmpty()) return
        val gone = ids.toHashSet()
        _state.update { current -> current.dropItems(key) { it.id in gone && picks[it.id] == null } }
    }

    fun retry(key: ComposerDraftKey, id: String) {
        val item = find(key, id) ?: return
        if (item.error == null || picks[id] == null) return
        change(key, id) { it.copy(error = null, progress = null) }
        picks[id]?.discard(false)
        start(key, id)
    }

    fun remove(key: ComposerDraftKey, id: String) {
        val item = find(key, id) ?: return
        if (item.sending) return
        jobs.remove(id)?.cancel(); picks.remove(id)?.discard(true)
        _state.update { current -> current.dropItems(key) { it.id == id } }
        item.uploaded?.let { uploaded -> scope.launch { runCatching { client.releaseAttachment(key.environmentId, uploaded.id) } } }
    }

    /** The machine was removed: stops and drops every attachment of its drafts. */
    fun forget(environmentId: String) {
        val gone = _state.value.filterKeys { it.environmentId == environmentId }
        gone.values.flatten().forEach { jobs.remove(it.id)?.cancel(); picks.remove(it.id)?.discard(true) }
        _state.update { it - gone.keys }
    }

    /** The uploaded attachments to send with [key]'s message; null while any is still uploading or failed. */
    fun ready(key: ComposerDraftKey): List<UploadedAttachment>? {
        val items = _state.value[key].orEmpty()
        if (attachmentSendHold(items) != null) return null
        return items.mapNotNull { it.uploaded }
    }

    /**
     * A message carrying [attachments] is being sent: they cannot be removed until [settle]. False when one of them is
     * already in another send (a double tap), which must not send again.
     */
    fun begin(key: ComposerDraftKey, attachments: List<UploadedAttachment>): Boolean {
        if (attachments.isEmpty()) return true
        val ids = attachments.mapTo(HashSet()) { it.id }
        val items = _state.value[key].orEmpty().filter { it.uploaded?.id in ids }
        if (items.any { it.sending }) return false
        _state.update { current -> current[key]?.let { list -> current + (key to list.map { if (it.uploaded?.id in ids) it.copy(sending = true) else it }) } ?: current }
        return true
    }

    /** The send started by [begin] ended: [accepted] drops the attachments ([sent]); otherwise they stay and can be removed. */
    fun settle(key: ComposerDraftKey, attachments: List<UploadedAttachment>, accepted: Boolean) {
        if (attachments.isEmpty()) return
        if (accepted) return sent(key, attachments)
        val ids = attachments.mapTo(HashSet()) { it.id }
        _state.update { current -> current[key]?.let { list -> current + (key to list.map { if (it.uploaded?.id in ids) it.copy(sending = false) else it }) } ?: current }
    }

    /** The message carrying [attachments] was accepted: they are the server's now and leave the composer (others stay). */
    fun sent(key: ComposerDraftKey, attachments: List<UploadedAttachment>) {
        if (attachments.isEmpty()) return
        val ids = attachments.mapTo(HashSet()) { it.id }
        val gone = _state.value[key].orEmpty().filter { it.uploaded?.id in ids }.map { it.id }
        gone.forEach { picks.remove(it)?.discard(true) }
        _state.update { current -> current.dropItems(key) { it.id in gone } }
    }

    /** Whether [from]'s attachments can [move] to [to] now: [to] has none, and none of [from]'s is in a message being sent or still being picked. */
    fun canMove(from: ComposerDraftKey, to: ComposerDraftKey): Boolean =
        from != to && _state.value[to].isNullOrEmpty() && _state.value[from].orEmpty().none { it.sending || picks[it.id] == null }

    /**
     * Moves [from]'s attachments to [to] on another machine, or returns false and changes nothing when [canMove] says no. An
     * upload belongs to the machine it went to, so each chip waits for Retry to upload its pick again; until then the send holds.
     */
    fun move(from: ComposerDraftKey, to: ComposerDraftKey): Boolean {
        val items = _state.value[from].orEmpty()
        if (items.isEmpty() || !canMove(from, to)) return false
        items.forEach { jobs.remove(it.id)?.cancel() }
        _state.update { it - from + (to to items.map { item -> item.copy(uploaded = null, progress = null, error = ATTACHMENT_MOVED) }) }
        items.mapNotNull { it.uploaded }.forEach { uploaded -> scope.launch { runCatching { client.releaseAttachment(from.environmentId, uploaded.id) } } }
        return true
    }

    private fun start(key: ComposerDraftKey, id: String) {
        val pick = picks[id] ?: return
        jobs[id]?.cancel()
        jobs[id] = scope.launch {
            try {
                val uploaded = upload(key, id, pick)
                if (find(key, id) == null) { runCatching { client.releaseAttachment(key.environmentId, uploaded.id) }; return@launch }
                change(key, id) { it.copy(uploaded = uploaded, progress = 1f, error = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { change(key, id) { it.copy(error = e.message ?: "Upload failed", progress = null) } }
            finally { if (jobs[id] === coroutineContext[Job]) jobs.remove(id) }
        }
    }

    /**
     * Uploads [pick] once its machine takes uploads, and starts over (a new upload slot, never a message) when that
     * stopped being true under the attempt: up to [MAX_RESTARTS] times. All waiting happens outside the permit.
     */
    private suspend fun upload(key: ComposerDraftKey, id: String, pick: AttachmentPick): UploadedAttachment = coroutineScope {
        val environmentId = key.environmentId
        var source: AttachmentSource? = null
        var restarts = 0
        var uploaded: UploadedAttachment? = null
        while (uploaded == null) {
            client.state.first { it.takesUploads(environmentId) || it.uploadRefusal(environmentId) != null }
                .uploadRefusal(environmentId)?.let { error(it) }
            val lost = AtomicBoolean()
            try {
                uploaded = uploads.withPermit {
                    // Unconfined, so a drop and reconnect in quick succession is not conflated away.
                    val watch = launch(Dispatchers.Unconfined) { client.state.collect { if (!it.takesUploads(environmentId)) lost.set(true) } }
                    try {
                        val bytes = source ?: pick.prepare().also { source = it }
                        // Gone while this one queued or was read: wait again, which costs no restart.
                        if (!client.state.value.takesUploads(environmentId)) return@withPermit null
                        lost.set(false)
                        change(key, id) { it.copy(sizeBytes = bytes.sizeBytes, progress = 0f) }
                        client.uploadAttachment(environmentId, bytes) { sent, total ->
                            val fraction = if (total > 0) (sent.toFloat() / total).coerceIn(0f, 1f) else 0f
                            change(key, id) { if (it.progress == null || fraction - it.progress >= 0.01f || fraction == 1f) it.copy(progress = fraction) else it }
                        }
                    } finally { watch.cancel() }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (source == null || restarts == MAX_RESTARTS || !(lost.get() || !client.state.value.takesUploads(environmentId))) throw e
                restarts++
                change(key, id) { it.copy(progress = null) }
            }
        }
        uploaded
    }

    private fun ClientState.reaches(environmentId: String) = environment?.id == environmentId && connection == ConnectionStatus.Connected

    private fun ClientState.takesUploads(environmentId: String) = reaches(environmentId) && canWriteThreads && attachmentUploads != null

    /** Why [environmentId], connected with its shell in, will not take an upload; null while it may still. */
    private fun ClientState.uploadRefusal(environmentId: String): String? = when {
        !reaches(environmentId) || !shellLive || takesUploads(environmentId) -> null
        attachmentUploads == null -> "This server does not accept attachments"
        else -> "This connection cannot change threads."
    }

    private fun find(key: ComposerDraftKey, id: String) = _state.value[key]?.firstOrNull { it.id == id }
    private fun change(key: ComposerDraftKey, id: String, transform: (ComposerAttachment) -> ComposerAttachment) =
        _state.update { current -> current[key]?.let { list -> current + (key to list.map { if (it.id == id) transform(it) else it }) } ?: current }

    private fun Map<ComposerDraftKey, List<ComposerAttachment>>.dropItems(key: ComposerDraftKey, predicate: (ComposerAttachment) -> Boolean): Map<ComposerDraftKey, List<ComposerAttachment>> {
        val remaining = this[key].orEmpty().filterNot(predicate)
        return if (remaining.isEmpty()) this - key else this + (key to remaining)
    }

    companion object {
        const val MAX_RESTARTS = 3
    }
}
