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
import com.tajchert.trefoil.core.model.FeedbackPreview
import com.tajchert.trefoil.core.model.FeedbackRequest
import com.tajchert.trefoil.core.model.FeedbackRequestStatus
import com.tajchert.trefoil.core.model.FeedbackTrace
import com.tajchert.trefoil.core.model.FeedbackTraceEntry
import com.tajchert.trefoil.core.model.SecretRequest
import com.tajchert.trefoil.core.model.SecretRequestField
import com.tajchert.trefoil.core.model.SecretRequestStatus
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.ui.Conversation
import com.tajchert.trefoil.ui.FeedbackRequestCard
import com.tajchert.trefoil.ui.LocalFixedClock
import com.tajchert.trefoil.ui.LocalRequestCards
import com.tajchert.trefoil.ui.RequestAnswer
import com.tajchert.trefoil.ui.RequestAnswerState
import com.tajchert.trefoil.ui.RequestCardsUi
import com.tajchert.trefoil.ui.SecretDrafts
import com.tajchert.trefoil.ui.SecretRequestCard
import com.tajchert.trefoil.ui.requestCardKey

private val fx = ConversationFixtures

@Composable
private fun Frame(dark: Boolean, content: @Composable () -> Unit) {
    PinnedTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalFixedClock provides fx.now) {
            Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) { content() }
        }
    }
}

@Composable
private fun Cards(dark: Boolean, content: @Composable () -> Unit) = Frame(dark) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}

private fun single(id: String = "s1", status: SecretRequestStatus = SecretRequestStatus.Pending) = SecretRequest(id, "t", status, "Example API key",
    "The deploy script needs a key with read access.", url = "https://example.com/settings/keys", placeholder = "example_…")

private fun login(id: String = "s2") = SecretRequest(id, "t", SecretRequestStatus.Pending, "Example registry login", "To push the test image.", toFile = true, fields = listOf(
    SecretRequestField("user", "Email", "you@example.com", secret = false),
    SecretRequestField("password", "Password"),
    SecretRequestField("otp", "Backup code", "Only if sign-in asks for one", optional = true)))

private fun report(id: String = "f1", status: FeedbackRequestStatus = FeedbackRequestStatus.Pending) = FeedbackRequest(id, "t", status,
    FeedbackPreview("missing_capability", "Terminal tool", "Reading the last lines of a long build log.", "The whole log came back and was cut in the middle.", "Wrote the log to a file and read its end.",
        FeedbackTrace(3, false, listOf(FeedbackTraceEntry(2, "user", length = 64), FeedbackTraceEntry(3, "tool", "shell", "completed", 12_400)))),
    FeedbackTrace(3, false, listOf(FeedbackTraceEntry(2, "user", length = 64, text = "Run the build and tell me what fails."))))

private val ready = RequestCardsUi(canAnswer = true)
private fun outcome(id: String, state: RequestAnswerState) = RequestCardsUi(canAnswer = true, answers = mapOf(requestCardKey("t", id) to state))
private val offline = RequestCardsUi(blockedReason = "Reconnect to answer.")

@Composable
private fun SecretSingle(dark: Boolean) = Cards(dark) { SecretRequestCard(single(), ready, SecretDrafts()) }

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Secret_Single_Light() = SecretSingle(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Secret_Single_Dark() = SecretSingle(true)

/** Filled in: the plain field reads, the password stays masked. */
@Composable
private fun SecretFields(dark: Boolean) = Cards(dark) {
    SecretRequestCard(login(), ready, SecretDrafts().apply { this["s2", "user"] = "demo@example.com"; this["s2", "password"] = "not-a-real-password" })
}

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Secret_Fields_Light() = SecretFields(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Secret_Fields_Dark() = SecretFields(true)

@Composable
private fun SecretSaving(dark: Boolean) = Cards(dark) { SecretRequestCard(single(), outcome("s1", RequestAnswerState.Sending(RequestAnswer.Accept)), SecretDrafts()) }

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Secret_Saving_Light() = SecretSaving(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Secret_Saving_Dark() = SecretSaving(true)

/** Refused with the server's reason, then an outcome nobody knows. */
@Composable
private fun SecretFailed(dark: Boolean) = Cards(dark) {
    SecretRequestCard(single(), outcome("s1", RequestAnswerState.Failed("Could not store the secret.")), SecretDrafts())
    SecretRequestCard(single(), outcome("s1", RequestAnswerState.Unknown), SecretDrafts())
}

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Secret_Failed_Light() = SecretFailed(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Secret_Failed_Dark() = SecretFailed(true)

/** Disconnected: both kinds stay readable and take no answer. */
@Composable
private fun Offline(dark: Boolean) = Cards(dark) {
    SecretRequestCard(login(), offline, SecretDrafts())
    FeedbackRequestCard(report(), offline)
}

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Offline_Light() = Offline(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Offline_Dark() = Offline(true)

/** Every settled line: saved, declined, ended, asked in another thread, and a report sent or not. */
@Composable
private fun Answered(dark: Boolean) = Cards(dark) {
    SecretRequestCard(single(status = SecretRequestStatus.Saved), ready, SecretDrafts())
    SecretRequestCard(single(status = SecretRequestStatus.Declined), ready, SecretDrafts())
    SecretRequestCard(single(status = SecretRequestStatus.Cancelled), ready, SecretDrafts())
    SecretRequestCard(single().copy(inherited = true), ready, SecretDrafts())
    FeedbackRequestCard(report(status = FeedbackRequestStatus.Sent), ready)
    FeedbackRequestCard(report(status = FeedbackRequestStatus.Declined), ready)
}

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Answered_Light() = Answered(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Answered_Dark() = Answered(true)

@Composable
private fun Feedback(dark: Boolean) = Cards(dark) { FeedbackRequestCard(report(), ready) }

@PreviewTest @Preview(showBackground = true, widthDp = 400)
@Composable fun Request_Feedback_Light() = Feedback(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Feedback_Dark() = Feedback(true)

/** The card at the end of a real thread. */
@Composable
private fun Thread(dark: Boolean) = Frame(dark) {
    val base = fx.chatState()
    CompositionLocalProvider(LocalRequestCards provides ready) {
        Conversation(base.copy(activities = base.activities + ToolActivity("s2", "Example registry login", status = "running", kind = "secret_request", ordinal = 9_999, secretRequest = login())),
            send = {}, interrupt = {}, respond = { _, _, _ -> }, onBack = {}, onOpenAgents = null)
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 860)
@Composable fun Request_Thread_Light() = Thread(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 860, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Thread_Dark() = Thread(true)
@PreviewTest @Preview(showBackground = true, widthDp = 1000, heightDp = 860)
@Composable fun Request_Thread_Wide_Light() = Thread(false)
@PreviewTest @Preview(showBackground = true, widthDp = 1000, heightDp = 860, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun Request_Thread_Wide_Dark() = Thread(true)
