package com.tajchert.trefoil.ui.files

import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.downloads.InlineImageLoader
import kotlinx.coroutines.CoroutineScope

/**
 * Hands the UI a [WorkspaceFilesController] for one machine, thread and workspace root. It owns the image loader the previews
 * share, so a bitmap decoded once is not downloaded again while the browser stays open.
 */
class WorkspaceFilesCoordinator(private val scope: CoroutineScope, private val client: TrefoilClient) {
    private val images = InlineImageLoader(client)

    internal fun open(environmentId: String, threadId: String, cwd: String): WorkspaceFilesController =
        WorkspaceFilesController(scope, client, images, environmentId, threadId, cwd)
}
