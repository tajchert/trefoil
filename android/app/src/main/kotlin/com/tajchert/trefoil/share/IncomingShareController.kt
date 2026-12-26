package com.tajchert.trefoil.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A validated share waiting for the user to pick where it goes; [token] changes with every share so a stale sheet never reuses state. */
data class PendingShare(val token: Long, val share: IncomingShare)

/**
 * Holds the one share the user has not placed yet. Memory only on purpose: the URIs carry a temporary read grant that dies with
 * the process, and the text may be private, so nothing is persisted or restored. A newer share replaces the pending one.
 */
class IncomingShareController(private val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
    private val state = MutableStateFlow<PendingShare?>(null)
    private var next = 0L
    private var request = 0L
    val pending: StateFlow<PendingShare?> get() = state

    @Synchronized
    fun offer(share: IncomingShare) { state.value = PendingShare(++next, share) }

    /** Clears the share [token] named; a newer one that replaced it stays. */
    @Synchronized
    fun consume(token: Long) { if (state.value?.token == token) state.value = null }

    /**
     * Takes an incoming [intent]: returns true when it is a share (the caller then drops it from the activity), and resolves
     * its URIs on an IO thread before offering, so a sender listing many items cannot stall the main thread. A share that
     * finishes after a newer one arrived is discarded.
     */
    fun offerFrom(context: Context, intent: Intent?): Boolean {
        if (!isShareIntent(intent)) return false
        val app = context.applicationContext
        val mine = synchronized(this) { ++request }
        ioScope.launch {
            val share = runCatching {
                parseIncomingShare(intent, app.packageName,
                    typeOf = { uri -> providerType(app, uri) },
                    sizeOf = { uri -> providerSize(app, uri) })
            }.getOrNull() ?: return@launch
            synchronized(this@IncomingShareController) { if (mine == request) offer(share) }
        }
        return true
    }

    internal fun providerType(context: Context, uri: Uri): String? = heicAwareMime(context.contentResolver.getType(uri)) {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun providerSize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it >= 0 } else null
        }
    }.getOrNull()
}
