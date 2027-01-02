package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.SetupRetry
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.ui.LocalFixedClock
import com.tajchert.trefoil.ui.LocalSetupRetry
import com.tajchert.trefoil.ui.SetupRetryUi
import com.tajchert.trefoil.ui.WorkGroup
import com.tajchert.trefoil.ui.setupRetryKey

private val failed = SetupRetry("thread-1", "run-1", "2026-01-01T10:00:00Z")
private val stopped = failed.copy(runId = "run-2")
private val sent = failed.copy(runId = "run-3")

/** A failed setup, a stopped one, and one whose Retry was sent. */
@Composable
private fun Rows(dark: Boolean) = PinnedTheme(darkTheme = dark) {
    val ui = SetupRetryUi("env", "thread-1", enabled = true, sent = setOf(setupRetryKey("env", sent)))
    fun error(id: String, retry: SetupRetry) = ToolActivity(id, "Error", kind = "error", status = "failed", failure = "Could not create the worktree: the branch is already checked out.", setupRetry = retry)
    CompositionLocalProvider(LocalFixedClock provides ConversationFixtures.now, LocalSetupRetry provides ui) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WorkGroup(listOf(error("e-failed", failed)), initiallyExpanded = true)
                WorkGroup(listOf(ToolActivity("s-stopped", "Interrupted", kind = "run_interrupt_result", status = "completed", setupRetry = stopped)))
                WorkGroup(listOf(error("e-sent", sent)))
            }
        }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun SetupRetry_Rows_Light() = Rows(false)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun SetupRetry_Rows_Dark() = Rows(true)
