package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.downloads.InlineImageLoader
import kotlinx.coroutines.CoroutineScope

/**
 * Hands the UI a [WorkspaceFilesController] for one machine, thread and workspace root. Each controller gets its own image
 * loader, so decoded previews live and die with one open browser instead of outliving files that changed.
 */
class WorkspaceFilesCoordinator(private val scope: CoroutineScope, private val client: TrefoilClient) {
    internal fun open(environmentId: String, threadId: String, cwd: String): WorkspaceFilesController =
        WorkspaceFilesController(scope, client, InlineImageLoader(client), environmentId, threadId, cwd)
}
