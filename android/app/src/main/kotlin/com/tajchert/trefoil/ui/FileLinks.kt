package com.tajchert.trefoil.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.tajchert.trefoil.core.model.ThreadCheckpoint
import com.tajchert.trefoil.core.model.TurnFile
import com.tajchert.trefoil.core.model.findLatestTurnChangingFile
import com.tajchert.trefoil.core.model.workspaceFileLinkPath

/**
 * Tappable file links of a conversation. [resolve] gives the workspace path a markdown destination names, or null when
 * it is not a file inside the workspace (the link then stays plain text). [open] only ever shows an in-app view: it
 * never goes to the platform's URI handler.
 */
internal class FileLinks(val resolve: (String) -> String?, val open: (String) -> Unit)

internal val LocalFileLinks = compositionLocalOf<FileLinks?> { null }

/**
 * A file opens in the diff of the latest turn that changed it ([openDiff]), else in the file viewer ([openViewer];
 * null without one, and then only changed files open). Null without a workspace root [cwd].
 */
@Composable
internal fun rememberFileLinks(
    cwd: String?, checkpoints: List<ThreadCheckpoint>, openDiff: (TurnFile) -> Unit, openViewer: ((String) -> Unit)?,
): FileLinks? {
    val turns by rememberUpdatedState(checkpoints)
    val diff by rememberUpdatedState(openDiff)
    val viewer by rememberUpdatedState(openViewer)
    val hasViewer = openViewer != null
    // Without a viewer the checkpoints decide what is a link, so a new or reverted turn redraws them.
    return remember(cwd, hasViewer, if (hasViewer) Unit else checkpoints) {
        if (cwd == null) null else FileLinks(
            resolve = { href -> workspaceFileLinkPath(href, cwd)?.takeIf { hasViewer || findLatestTurnChangingFile(turns, it) != null } },
            open = { path -> findLatestTurnChangingFile(turns, path)?.let { diff(it) } ?: viewer?.invoke(path) ?: Unit },
        )
    }
}
