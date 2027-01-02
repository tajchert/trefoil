/* Worktree setup retry adapted from T3 Code mobile-nitro `WorkspacePreparationRetry` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.SetupRetry
import com.tajchert.trefoil.core.model.closesComposer
import com.tajchert.trefoil.core.model.selectedHandoff

/**
 * Retry for the worktree setups of the open thread [threadId]; null ids offer none (disconnected, no write access, or the thread
 * moved). [enabled] is false while the thread refreshes. [sent] holds the [setupRetryKey]s already retried.
 */
@Immutable
internal data class SetupRetryUi(
    val environmentId: String? = null, val threadId: String? = null, val enabled: Boolean = false, val sent: Set<String> = emptySet(),
    val onRetry: (environmentId: String, retry: SetupRetry) -> Unit = { _, _ -> },
)

internal val LocalSetupRetry = staticCompositionLocalOf { SetupRetryUi() }

internal fun setupRetryKey(environmentId: String, retry: SetupRetry): String = listOf(environmentId, retry.threadId, retry.runId, retry.stoppedAt).joinToString("\u0000")

internal fun setupRetryUi(state: ClientState, sent: Set<String>, onRetry: (String, SetupRetry) -> Unit): SetupRetryUi {
    val offered = state.connection == ConnectionStatus.Connected && state.canWriteThreads && !state.selectedHandoff.closesComposer
    return SetupRetryUi(state.environment?.id.takeIf { offered }, state.selectedThreadId.takeIf { offered }, state.canWrite, sent, onRetry)
}

/** Retry under the row that says why the setup stopped; nothing in another thread's rows (the inspector). */
@Composable
internal fun SetupRetryButton(retry: SetupRetry) {
    val ui = LocalSetupRetry.current
    val environmentId = ui.environmentId ?: return
    if (retry.threadId != ui.threadId) return
    val enabled = ui.enabled && setupRetryKey(environmentId, retry) !in ui.sent
    TfPill("Retry", { ui.onRetry(environmentId, retry) }, Modifier.padding(start = 24.dp).alpha(if (enabled) 1f else .45f), icon = TfIcons.Refresh,
        enabled = enabled, contentDescription = "Retry setup")
}
