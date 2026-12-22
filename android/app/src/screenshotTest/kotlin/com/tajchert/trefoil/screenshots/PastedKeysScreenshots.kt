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
import com.tajchert.trefoil.core.model.ConversationMessage
import com.tajchert.trefoil.core.model.PastedKeyOffer
import com.tajchert.trefoil.core.model.PastedKeyStatus
import com.tajchert.trefoil.core.model.PastedSecret
import com.tajchert.trefoil.core.model.pastedSecretReference
import com.tajchert.trefoil.ui.Conversation
import com.tajchert.trefoil.ui.LocalFixedClock
import com.tajchert.trefoil.ui.LocalPastedKeys
import com.tajchert.trefoil.ui.PastedKeyCard
import com.tajchert.trefoil.ui.PastedKeysUi

private val fx = ConversationFixtures
private val ready = PastedKeysUi(canStore = true)

private fun offer(status: PastedKeyStatus = PastedKeyStatus.Offered, vararg names: String = arrayOf("GITHUB_TOKEN")) =
    PastedKeyOffer("", "", "not-a-real-key", names.map { PastedSecret("not-a-real-key", it, "not-a-real-key") }, status = status)

@Composable
private fun Frame(dark: Boolean, content: @Composable () -> Unit) {
    PinnedTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalFixedClock provides fx.now) {
            Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.background) { content() }
        }
    }
}

/** One key, several, being saved, refused, unknown, and offline. */
@Composable
private fun States(dark: Boolean) = Frame(dark) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PastedKeyCard(offer(), ready, {}, {})
        PastedKeyCard(offer(PastedKeyStatus.Offered, "OPENAI_API_KEY", "STRIPE_SECRET_KEY"), ready, {}, {})
        PastedKeyCard(offer(PastedKeyStatus.Saving), ready, {}, {})
        PastedKeyCard(offer(PastedKeyStatus.Failed("Could not save the secret. Try again.")), ready, {}, {})
        PastedKeyCard(offer(PastedKeyStatus.Unknown), ready, {}, {})
        PastedKeyCard(offer(), PastedKeysUi(blockedReason = "Reconnect to save privately."), {}, {})
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 1360)
@Composable fun PastedKey_States_Light() = States(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 1360, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun PastedKey_States_Dark() = States(true)

/** The offer above the composer, under a sent message whose saved key shows as its name. */
@Composable
private fun Thread(dark: Boolean) = Frame(dark) {
    val base = fx.chatState()
    val file = "/home/demo/.t3/userdata/secrets/files/" + "0123456789abcdef".repeat(2)
    val message = ConversationMessage("pasted", "user", "Use ${pastedSecretReference("OPENAI_API_KEY", file)} for the smoke test.", createdAt = base.messages.last().createdAt)
    CompositionLocalProvider(LocalPastedKeys provides PastedKeysUi(canStore = true, offers = mapOf(base.selectedThreadId!! to offer()))) {
        Conversation(base.copy(messages = base.messages + message), send = {}, interrupt = {}, respond = { _, _, _ -> }, onBack = {}, onOpenAgents = null)
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 860)
@Composable fun PastedKey_Thread_Light() = Thread(false)
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 860, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable fun PastedKey_Thread_Dark() = Thread(true)
