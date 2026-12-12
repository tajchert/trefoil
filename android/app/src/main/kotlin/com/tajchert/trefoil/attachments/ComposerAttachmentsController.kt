/* Composer attachment flow modelled on T3 Code apps/mobile composer attachments (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.attachments

import com.tajchert.trefoil.core.model.AttachmentSource
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.UploadedAttachment
import com.tajchert.trefoil.core.session.ComposerDraftKey
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** One attachment chip: preparing (reading/resizing), uploading with [progress], uploaded, or failed with [error]. */
data class ComposerAttachment(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val sizeBytes: Long? = null,
    val progress: Float? = null,
    val uploaded: UploadedAttachment? = null,
    val error: String? = null,
) {
    val pending: Boolean get() = uploaded == null && error == null
}

/** A picked photo or file; [prepare] reads (and for photos resizes) it into the bytes to upload. Never logged. */
class AttachmentPick(val name: String, val isImage: Boolean, val prepare: suspend () -> AttachmentSource)

/** Why a composer with these attachments cannot send yet, or null when it can. */
fun attachmentSendHold(attachments: List<ComposerAttachment>): String? = when {
    attachments.any { it.pending } -> "Wait for attachments to finish uploading"
    attachments.any { it.error != null } -> "Remove or retry the attachments that failed"
    else -> null
}

/**
 * Attachments per composer draft ([ComposerDraftKey]), held for the ViewModel lifetime like download progress. Each pick
 * is prepared and uploaded once on its draft's environment (two at a time); a failure stays on its chip with Retry,
 * which is an explicit new upload (never automatic). Removing an uploaded attachment releases it on the server. The
 * message sends [ready] attachments by reference; [sent] drops exactly those once the send was accepted, so a failed
 * or uncertain send keeps the draft and its attachments.
 */
class ComposerAttachmentsController(private val scope: CoroutineScope, private val client: TrefoilClient) {
    private val _state = MutableStateFlow<Map<ComposerDraftKey, List<ComposerAttachment>>>(emptyMap())
    val state: StateFlow<Map<ComposerDraftKey, List<ComposerAttachment>>> = _state.asStateFlow()
    private val jobs = mutableMapOf<String, Job>()
    private val picks = mutableMapOf<String, AttachmentPick>()
    private val uploads = Semaphore(2)

    fun add(key: ComposerDraftKey, picked: List<AttachmentPick>) {
        if (picked.isEmpty()) return
        val added = picked.map { pick -> ComposerAttachment(UUID.randomUUID().toString(), pick.name, pick.isImage).also { picks[it.id] = pick } }
        _state.update { it + (key to (it[key].orEmpty() + added)) }
        added.forEach { start(key, it.id) }
    }

    fun retry(key: ComposerDraftKey, id: String) {
        val item = find(key, id) ?: return
        if (item.error == null || picks[id] == null) return
        change(key, id) { it.copy(error = null, progress = null) }
        start(key, id)
    }

    fun remove(key: ComposerDraftKey, id: String) {
        val item = find(key, id) ?: return
        jobs.remove(id)?.cancel(); picks.remove(id)
        _state.update { current -> current.dropItems(key) { it.id == id } }
        item.uploaded?.let { uploaded -> scope.launch { runCatching { client.releaseAttachment(key.environmentId, uploaded.id) } } }
    }

    /** The uploaded attachments to send with [key]'s message; null while any is still uploading or failed. */
    fun ready(key: ComposerDraftKey): List<UploadedAttachment>? {
        val items = _state.value[key].orEmpty()
        if (attachmentSendHold(items) != null) return null
        return items.mapNotNull { it.uploaded }
    }

    /** The message carrying [attachments] was accepted: they are the server's now and leave the composer (others stay). */
    fun sent(key: ComposerDraftKey, attachments: List<UploadedAttachment>) {
        if (attachments.isEmpty()) return
        val ids = attachments.mapTo(HashSet()) { it.id }
        val gone = _state.value[key].orEmpty().filter { it.uploaded?.id in ids }.map { it.id }
        gone.forEach { picks.remove(it) }
        _state.update { current -> current.dropItems(key) { it.id in gone } }
    }

    private fun start(key: ComposerDraftKey, id: String) {
        val pick = picks[id] ?: return
        jobs[id]?.cancel()
        jobs[id] = scope.launch {
            try {
                val uploaded = uploads.withPermit {
                    val source = pick.prepare()
                    change(key, id) { it.copy(sizeBytes = source.sizeBytes, progress = 0f) }
                    client.uploadAttachment(key.environmentId, source) { sent, total ->
                        val fraction = if (total > 0) (sent.toFloat() / total).coerceIn(0f, 1f) else 0f
                        change(key, id) { if (it.progress == null || fraction - it.progress >= 0.01f || fraction == 1f) it.copy(progress = fraction) else it }
                    }
                }
                if (find(key, id) == null) { runCatching { client.releaseAttachment(key.environmentId, uploaded.id) }; return@launch }
                change(key, id) { it.copy(uploaded = uploaded, progress = 1f, error = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { change(key, id) { it.copy(error = e.message ?: "Upload failed", progress = null) } }
            finally { if (jobs[id] === coroutineContext[Job]) jobs.remove(id) }
        }
    }

    private fun find(key: ComposerDraftKey, id: String) = _state.value[key]?.firstOrNull { it.id == id }
    private fun change(key: ComposerDraftKey, id: String, transform: (ComposerAttachment) -> ComposerAttachment) =
        _state.update { current -> current[key]?.let { list -> current + (key to list.map { if (it.id == id) transform(it) else it }) } ?: current }

    private fun Map<ComposerDraftKey, List<ComposerAttachment>>.dropItems(key: ComposerDraftKey, predicate: (ComposerAttachment) -> Boolean): Map<ComposerDraftKey, List<ComposerAttachment>> {
        val remaining = this[key].orEmpty().filterNot(predicate)
        return if (remaining.isEmpty()) this - key else this + (key to remaining)
    }
}
