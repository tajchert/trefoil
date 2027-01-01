package com.tajchert.trefoil.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w390dp-h844dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MachinesRenderTest {
    @get:Rule val compose = createComposeRule()

    private val macMini = SavedEnvironment("mini", "Mac mini", "http://192.168.10.199:3773", "t")
    private val laptop = SavedEnvironment("book", "MacBook Pro", "https://macbook.example.com", "t")
    private val server = SavedEnvironment("home", "home-server", "http://127.0.0.1:41000", "t", ssh = SshProfile("home.tailnet.ts.net", 22, "mike", "SHA256:fixture", "ssh-ed25519"))
    private val saved = listOf(macMini, laptop, server)
    private val connected = ClientState(
        environment = macMini, connection = ConnectionStatus.Connected, canWrite = true,
        threads = listOf(
            ThreadSummary("a", "p", "Working one", "running"), ThreadSummary("b", "p", "Working two", "running"),
            ThreadSummary("c", "p", "Needs approval", "running", pendingRequestKind = "approval"),
            ThreadSummary("d", "p", "Needs input", "idle", pendingRequestKind = "user-input"),
            ThreadSummary("e", "p", "Done", "completed"),
        ),
    )

    private fun render(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent { TrefoilTheme(darkTheme = dark) { Box(Modifier.size(390.dp, 844.dp).background(Tf.colors.bg)) { content() } } }
        compose.waitForIdle()
        val output = File("build/reports/ui/design-$name-${if (dark) "dark" else "light"}.png").apply { parentFile?.mkdirs() }
        output.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(output.length() > 0)
    }

    @Composable private fun Machines(state: ClientState, saved: List<SavedEnvironment>, onBack: (() -> Unit)?) =
        MachinesScreen(state, saved, {}, {}, {}, {}, {}, onBack, Modifier.fillMaxSize())

    @Composable private fun Sheet() {
        val state = ClientState(
            canWrite = true, projects = listOf("backend", "kanarek-android", "mac-mini-setup", "sroka", "t3code", "trefoil", "zappka", "alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa", "lambda", "mu")
                .mapIndexed { i, t -> Project("p$i", t) },
            models = listOf(ModelOption("codex", "gpt-6.1-sol", "GPT-6.1-Sol")), defaultRuntimeMode = RuntimeMode.FullAccess,
        )
        Box(Modifier.fillMaxSize().background(Tf.colors.scrim), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.fillMaxWidth().height(660.dp).background(Tf.colors.sheet, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))) {
                Column {
                    Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp, bottom = 8.dp).size(36.dp, 4.dp).background(Tf.colors.s3, RoundedCornerShape(2.dp)))
                    NewThreadSheetContent(state, {}, { _, _ -> })
                }
            }
        }
    }

    @Test fun theBuildIsNamedAtTheEndOfTheList() {
        assertEquals("Trefoil 1.2.3 · 1a2b3c4d5", appVersionLine("1.2.3", "1a2b3c4d5"))
        assertEquals("Trefoil 1.2.3", appVersionLine("1.2.3", ""))
        compose.setContent { TrefoilTheme { CompositionLocalProvider(LocalAppVersion provides "Trefoil 1.2.3 · 1a2b3c4d5") { Machines(connected, saved, {}) } } }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Trefoil 1.2.3 · 1a2b3c4d5"))
        compose.onNodeWithText("Trefoil 1.2.3 · 1a2b3c4d5").assertExists()
    }

    @Test fun machinesDark() = render("machines", true) { Machines(connected, saved, {}) }
    @Test fun machinesLight() = render("machines", false) { Machines(connected, saved, {}) }
    @Test fun onboardingDark() = render("machines-onboarding", true) { Machines(ClientState(), emptyList(), null) }
    @Test fun onboardingLight() = render("machines-onboarding", false) { Machines(ClientState(), saved, null) }
    @Test fun newThreadDark() = render("newthread", true) { Sheet() }
    @Test fun newThreadLight() = render("newthread", false) { Sheet() }

    private val studio = SavedEnvironment("studio", "Studio", "https://studio.example.com", "t")
    private val pi = SavedEnvironment("pi", "Raspberry Pi", "http://192.168.10.40:3773", "t", allowInsecureHttp = true)
    private val oldBox = SavedEnvironment("old", "old-box", "", "t", ssh = SshProfile("old.lan", 22, "mike", "SHA256:fixture", "ssh-ed25519"))
    private val probedSaved = saved + listOf(studio, pi, oldBox)
    private val probes = mapOf(
        "book" to MachineProbe.Online, "home" to MachineProbe.Checking, "studio" to MachineProbe.AuthFailed,
        "pi" to MachineProbe.Unreachable, "old" to MachineProbe.Unknown,
    )

    @Test fun machinesProbedDark() = render("machines-probed", true) {
        MachinesScreen(connected, probedSaved, {}, {}, {}, {}, {}, {}, Modifier.fillMaxSize(), probes = probes)
    }

    @Test fun probedStatusesAreAnnouncedPerMachine() {
        compose.setContent { TrefoilTheme { MachinesScreen(connected, probedSaved, {}, {}, {}, {}, {}, null, probes = probes) } }
        mapOf("Mac mini" to "Connected", "MacBook Pro" to "Online", "home-server" to "Checking", "Studio" to "Sign-in rejected",
            "Raspberry Pi" to "Unreachable", "old-box" to "Not checked").forEach { (name, status) ->
            // Cards carry a routes row, so later machines can sit below the lazy list's visible window.
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(name))
            compose.onNode(hasText(name) and hasStateDescription(status), useUnmergedTree = false).assertExists()
        }
    }

    @Test fun currentMachineFollowsLiveConnectionOthersFollowProbes() {
        val probes = mapOf("mini" to MachineProbe.Unreachable, "book" to MachineProbe.Online)
        assertEquals(MachineStatus.Online, machineStatus(macMini, connected, probes))
        assertEquals(MachineStatus.Connecting, machineStatus(macMini, connected.copy(connection = ConnectionStatus.Connecting), probes))
        assertEquals(MachineStatus.Failed, machineStatus(macMini, connected.copy(connection = ConnectionStatus.Error), probes))
        // After a disconnect the current machine shows its latest probe again.
        assertEquals(MachineStatus.Unreachable, machineStatus(macMini, connected.copy(connection = ConnectionStatus.Disconnected), probes))
        assertEquals(MachineStatus.Reachable, machineStatus(laptop, connected, probes))
        assertEquals(MachineStatus.Unknown, machineStatus(server, connected, probes))
        mapOf(MachineProbe.Unknown to MachineStatus.Unknown, MachineProbe.Checking to MachineStatus.Checking, MachineProbe.Online to MachineStatus.Reachable,
            MachineProbe.Unreachable to MachineStatus.Unreachable, MachineProbe.ServerError to MachineStatus.ServerError, MachineProbe.AuthFailed to MachineStatus.AuthFailed,
            MachineProbe.NeedsAttention to MachineStatus.NeedsAttention).forEach { (probe, status) -> assertEquals(status, probe.status()) }
        val c = TrefoilDark
        assertEquals(c.green, MachineStatus.Reachable.color(c)); assertEquals(c.amber, MachineStatus.Checking.color(c))
        assertEquals(c.red, MachineStatus.Unreachable.color(c)); assertEquals(c.red, MachineStatus.AuthFailed.color(c))
        assertEquals(c.red, MachineStatus.NeedsAttention.color(c)); assertEquals(c.muted, MachineStatus.Unknown.color(c))
        assertTrue(MachineStatus.Checking.inProgress); assertFalse(MachineStatus.Reachable.inProgress)
    }

    @Test fun connectedMachineMenuAndCardNoLongerOfferUsage() {
        val limited = connected.copy(providers = listOf(ProviderInstance("a", "codex", "Codex",
            usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("w", "weekly", "Weekly", 62.0))))))
        compose.setContent { TrefoilTheme { MachinesScreen(limited, saved, {}, {}, {}, {}, {}, null) } }
        compose.onNodeWithText("Codex 38% left", substring = true).assertDoesNotExistOrFail()
        compose.onNodeWithContentDescription("Options for Mac mini").performClick()
        compose.onNodeWithText("Disconnect").assertExistsOrFail()
        compose.onNodeWithText("Usage", substring = true).assertDoesNotExistOrFail()
    }

    @Test fun forgetAsksForConfirmationAndDisconnectIsOfferedForCurrentOnly() {
        var forgotten: SavedEnvironment? = null
        var disconnected = false
        compose.setContent { TrefoilTheme { MachinesScreen(connected, saved, {}, { forgotten = it }, {}, {}, { disconnected = true }, null) } }
        compose.onNodeWithContentDescription("Options for MacBook Pro").performClick()
        compose.onNodeWithText("Disconnect").assertDoesNotExistOrFail()
        compose.onNodeWithText("Forget").performClick()
        assertEquals(null, forgotten)
        compose.onNodeWithText("Forget MacBook Pro?").assertExistsOrFail()
        compose.onNodeWithText("Forget").performClick()
        compose.runOnIdle { assertEquals(laptop, forgotten) }
        compose.onNodeWithContentDescription("Options for Mac mini").performClick()
        compose.onNodeWithText("Disconnect").performClick()
        compose.runOnIdle { assertTrue(disconnected) }
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertDoesNotExistOrFail() = assertDoesNotExist()
private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertExistsOrFail() = assertExists()
private fun hasStateDescription(value: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)
