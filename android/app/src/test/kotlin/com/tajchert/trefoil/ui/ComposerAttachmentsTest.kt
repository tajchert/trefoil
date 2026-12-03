package com.tajchert.trefoil.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposerAttachmentsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pendingAttachmentEnablesSendingWithBlankTextEvenWhileRunning() {
        val idle = ClientState(connection = ConnectionStatus.Connected, canWrite = true)
        assertEquals(ComposerButton(ComposerPrimary.Send, true), resolveComposerButton(idle, isDraft = false, text = "", waiting = false, stopPending = false, hasAttachments = true))

        val runningSteerable = idle.copy(activeRunId = "r1", canStop = true, canSteer = true)
        assertEquals(ComposerButton(ComposerPrimary.Stop, true), resolveComposerButton(runningSteerable, isDraft = false, text = "", waiting = false, stopPending = false, hasAttachments = false))
        assertEquals(ComposerButton(ComposerPrimary.Steer, true), resolveComposerButton(runningSteerable, isDraft = false, text = "", waiting = false, stopPending = false, hasAttachments = true))
    }

    @Test fun composerShowsAttachmentChipsAllowsRemovalAndSubmitsAttachmentOnlyMessage() {
        val env = SavedEnvironment("env1", "Env", "https://e.test", "t")
        val state = ClientState(
            connection = ConnectionStatus.Connected,
            canWrite = true,
            environment = env,
            threads = listOf(ThreadSummary("t1", "p1", "Main")),
            selectedThreadId = "t1",
        )
        val pending = PendingComposerAttachment(
            localId = "loc1",
            uriString = "content://docs/1",
            spec = AttachmentUploadSpec(OutgoingAttachmentKind.File, "spec.pdf", "application/pdf", 2048L),
        )
        var removedId: String? = null
        var submitted: ComposerSubmission? = null
        compose.setContent {
            MaterialTheme {
                Conversation(
                    rawState = state,
                    send = {},
                    interrupt = {},
                    respond = { _, _, _ -> },
                    submitMessage = { sub, _ -> submitted = sub },
                    composerAttachments = ComposerAttachmentUi(
                        pendingForKey = { key -> if (key == "env1:t1") listOf(pending) else emptyList() },
                        onRemove = { _, id -> removedId = id },
                    ),
                )
            }
        }
        compose.onNodeWithTag("composer-attach-button").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("pending-attachment-chip").assertIsDisplayed()
        compose.onNodeWithText("spec.pdf").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove spec.pdf").performClick()
        compose.runOnIdle { assertEquals("loc1", removedId) }
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.runOnIdle {
            assertNotNull(submitted)
            assertEquals("", submitted?.text)
            assertEquals(listOf(pending), submitted?.attachments)
        }
        // While waiting for server confirmation, removing pending attachments is disabled.
        compose.onNodeWithContentDescription("Remove spec.pdf").assertIsNotEnabled()
    }
}
