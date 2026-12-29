package com.tajchert.trefoil.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.tajchert.trefoil.core.model.MessageSearchResult
import com.tajchert.trefoil.core.model.PendingThreadFind
import com.tajchert.trefoil.core.model.ThreadFindResult
import com.tajchert.trefoil.core.model.ThreadFindStart

/**
 * The thread list's message search and the conversation's Find, supplied by the app shell. The defaults (previews, the
 * read-only inspector) hide both. The calls throw `ThreadSearchException`.
 */
internal data class ThreadSearchUi(
    /** (environmentId, query, projectId). Null hides message search. */
    val searchMessages: (suspend (String, String, String?) -> MessageSearchResult)? = null,
    /** Opens a thread with Find on the matched message. */
    val openAt: (threadId: String, find: PendingThreadFind) -> Unit = { _, _ -> },
    /** (environmentId, threadId, query, start, offset, dark). Null hides Find. */
    val findInThread: (suspend (String, String, String, ThreadFindStart?, Int, Boolean) -> ThreadFindResult)? = null,
    /** A Find waiting for thread [pendingThreadId]'s conversation, which opens it and then calls [onPendingFindOpened]. */
    val pendingThreadId: String? = null, val pendingFind: PendingThreadFind? = null, val onPendingFindOpened: () -> Unit = {},
)

internal val LocalThreadSearch = staticCompositionLocalOf { ThreadSearchUi() }
