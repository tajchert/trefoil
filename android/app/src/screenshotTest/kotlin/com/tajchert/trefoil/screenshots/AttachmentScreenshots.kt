package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.attachments.ComposerAttachment
import com.tajchert.trefoil.attachments.attachmentSendHold
import com.tajchert.trefoil.core.model.AttachmentKind
import com.tajchert.trefoil.core.model.AttachmentUploadSupport
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.UploadedAttachment
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.ui.ComposerAttachmentsUi
import com.tajchert.trefoil.ui.ConversationComposer
import com.tajchert.trefoil.ui.LocalComposerAttachments

private val fx = ConversationFixtures

private val uploading = ComposerAttachment("1", "IMG_2041.jpg", isImage = true, sizeBytes = 1_840_000, progress = .42f)
private val uploaded = ComposerAttachment("2", "build-log.txt", isImage = false, sizeBytes = 48_213,
    uploaded = UploadedAttachment(AttachmentKind.File, "a2", "build-log.txt", "text/plain", 48_213), progress = 1f)
private val failed = ComposerAttachment("3", "screenshot.png", isImage = true, sizeBytes = 3_100_000, error = "The upload slot expired; try again")

@Composable
private fun AttachmentComposer(items: List<ComposerAttachment>, text: String = "Why does this fail?", dark: Boolean = false) {
    val state: ClientState = fx.chatState()
    val key = ComposerDraftKey.Reply(state.environment!!.id, state.selectedThreadId!!)
    val ui = ComposerAttachmentsUi(AttachmentUploadSupport(maxFileBytes = 50L * 1024 * 1024), canAttach = true, items = mapOf(key to items))
    PinnedTheme(darkTheme = dark) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) {
            CompositionLocalProvider(LocalComposerAttachments provides ui) {
                ConversationComposer(state, null, text, {}, false, false, {}, {}, { _, _ -> }, stop = {}, onSend = {},
                    onCancelQueued = {}, onSteerQueued = {}, onResumeQueue = { _, _ -> }, sendHeldNotice = attachmentSendHold(items))
            }
        }
    }
}

/** A server with uploads: the paperclip sits before the send button; no attachments yet. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Attachments_Composer_Empty_Light() = AttachmentComposer(emptyList(), text = "")

/** One failed with Retry, one uploading (progress, send held), one ready. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Attachments_Composer_Mixed_Light() = AttachmentComposer(listOf(failed, uploading, uploaded))

@PreviewTest
@Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun Attachments_Composer_Mixed_Dark() = AttachmentComposer(listOf(failed, uploading, uploaded), dark = true)

/** Everything uploaded: the message can be sent. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Attachments_Composer_Ready_Light() = AttachmentComposer(listOf(uploaded))

/** A message with this attachment is in flight: Remove is disabled. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400)
@Composable
fun Attachments_Composer_Sending_Light() = AttachmentComposer(listOf(uploaded.copy(sending = true)))
