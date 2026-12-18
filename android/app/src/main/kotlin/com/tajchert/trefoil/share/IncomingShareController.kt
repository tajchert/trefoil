package com.tajchert.trefoil.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A validated share waiting for the user to pick where it goes; [token] changes with every share so a stale sheet never reuses state. */
data class PendingShare(val token: Long, val share: IncomingShare)

/**
 * Holds the one share the user has not placed yet. Memory only on purpose: the URIs carry a temporary read grant that dies with
 * the process, and the text may be private, so nothing is persisted or restored. A newer share replaces the pending one.
 */
class IncomingShareController {
    private val state = MutableStateFlow<PendingShare?>(null)
    private var next = 0L
    val pending: StateFlow<PendingShare?> get() = state

    @Synchronized
    fun offer(share: IncomingShare) { state.value = PendingShare(++next, share) }

    /** Clears the share [token] named; a newer one that replaced it stays. */
    @Synchronized
    fun consume(token: Long) { if (state.value?.token == token) state.value = null }

    /** Reads an incoming [intent] with the real resolver and offers it; returns true when the intent was a share (even an empty one is dropped quietly). */
    fun offerFrom(context: Context, intent: Intent?): Boolean {
        val resolver = context.contentResolver
        val share = parseIncomingShare(intent, context.packageName,
            typeOf = { uri -> resolver.getType(uri) },
            sizeOf = { uri -> providerSize(context, uri) }) ?: return false
        offer(share)
        return true
    }

    private fun providerSize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it >= 0 } else null
        }
    }.getOrNull()
}
