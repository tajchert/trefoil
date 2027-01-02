package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.HostPressure
import com.tajchert.trefoil.core.model.HostPressureAgent
import com.tajchert.trefoil.core.model.HostPressureKind
import com.tajchert.trefoil.core.model.HostPressureLevel
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ProviderUsageLimits
import com.tajchert.trefoil.core.model.ThreadCaptain
import com.tajchert.trefoil.core.model.ThreadGroup
import com.tajchert.trefoil.core.model.UsageLimitWindow
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.ui.ComposerDraftUi
import com.tajchert.trefoil.ui.HostPressurePill
import com.tajchert.trefoil.ui.ThreadList
import com.tajchert.trefoil.ui.FoldedShelfRow
import com.tajchert.trefoil.ui.LoadOlderThreadsRow
import com.tajchert.trefoil.core.model.OlderSettledStatus
import androidx.compose.foundation.background
import com.tajchert.trefoil.ui.adaptive.LocalCompactHeight
import com.tajchert.trefoil.ui.adaptive.ThreadListChrome

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
fun ThreadList_Populated_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Populated_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
fun ThreadList_Refreshing_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(), select = {}, create = {}, isRefreshing = true) }
}

/** Waiting threads name what they want: amber kind label, then the preview; a long preview gives way, the label never does. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable
fun ThreadList_NeedsYouPreview_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(needsYouThreads()), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_NeedsYouPreview_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(needsYouThreads()), select = {}, create = {}) }
}

private fun needsYouThreads() = listOf(
    ScreenshotFixtures.thread("t-ask", "Add SSH host key check", pendingRequestKind = "approval", updatedMinutesAgo = 3,
        latestMessage = "Run ./gradlew :core:ssh:test :core:session:test --tests '*HostKeyTest' to verify the pinned fingerprint?", branch = "feat/host-keys"),
    ScreenshotFixtures.thread("t-input", "Pick a release name", pendingRequestKind = "user_input", updatedMinutesAgo = 12,
        latestMessage = "Which codename should 0.15 use?"),
    ScreenshotFixtures.thread("t-bare", "Rotate pairing tokens", pendingRequestKind = "approval", updatedMinutesAgo = 20),
)

/** A run that ended on blocked tool calls asks for the user until the thread is opened, also while its background work goes on. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable
fun ThreadList_PermissionDenied_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(deniedThreads()), select = {}, create = {}) }
}

private fun deniedThreads() = listOf(
    ScreenshotFixtures.thread("t-denied", "Clean up old release branches", status = "completed", updatedMinutesAgo = 4, latestMessage = "I could not delete the remote branches.", branch = "chore/branches")
        .copy(latestRunId = "r1", latestRunCompletedAt = ScreenshotFixtures.ago(4), lastVisitedAt = ScreenshotFixtures.ago(30), latestRunPermissionDenied = true, completionHeldBackgroundWork = true),
    ScreenshotFixtures.thread("t-seen", "Tidy the release notes", status = "completed", updatedMinutesAgo = 90, latestMessage = "Notes are updated."),
)

/** A captain leads the list although it is working, with its mark and status line; its thread's open question is its own. */
private fun captainThreads() = listOf(
    ScreenshotFixtures.thread("t-recent", "Tidy the release notes", updatedMinutesAgo = 2, latestMessage = "Notes are updated."),
    ScreenshotFixtures.thread("t-busy", "Migrate the sync endpoint", status = "running", updatedMinutesAgo = 1, latestMessage = "Writing the handler…", branch = "feat/sync"),
    ScreenshotFixtures.thread("t-captain", "Ship the 1.0 release", status = "running", updatedMinutesAgo = 5, latestMessage = "Started two threads.")
        .copy(captain = ThreadCaptain(ScreenshotFixtures.ago(600), "Two threads at work, release notes next")),
)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 520)
@Composable
fun ThreadList_Captain_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(captainThreads()), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 520, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Captain_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(captainThreads()), select = {}, create = {}) }
}

/** A finished thread stays in Working while its side chat (which has no row) runs; its row still says what the thread itself does. */
private fun sideChatThreads() = listOf(
    ScreenshotFixtures.thread("t-recent", "Tidy the release notes", updatedMinutesAgo = 2, latestMessage = "Notes are updated."),
    ScreenshotFixtures.thread("t-parent", "Migrate the sync endpoint", status = "completed", updatedMinutesAgo = 5, latestMessage = "The handler is in place.", branch = "feat/sync"),
    ScreenshotFixtures.thread("t-side", "Side chat", status = "running", updatedMinutesAgo = 1).copy(parentThreadId = "t-parent", relationshipToParent = "fork", sideChat = true),
)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable
fun ThreadList_WorkingSideChat_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(sideChatThreads()), select = {}, create = {}) }
}

/** Unsent prompts: a "Drafts" block above the threads, and a thread with an unsent reply shows a pencil "Draft:" preview. */
private fun draftsUi(): ComposerDraftUi {
    val env = ScreenshotFixtures.workstation.id
    val now = PinnedTime.nowMillis
    val drafts = listOf(
        ComposerDraft(ComposerDraftKey.NewThread(env, ScreenshotFixtures.website.id), "Add a dark mode toggle to the settings page\nand remember the choice", updatedAtMillis = now - 12 * 60_000),
        ComposerDraft(ComposerDraftKey.Reply(env, "t-reply"), "Sounds good, but keep the old endpoint working", updatedAtMillis = now - 5 * 60_000),
    )
    return ComposerDraftUi(drafts.associateBy { it.key })
}

private fun draftThreads() = listOf(
    ScreenshotFixtures.thread("t-reply", "Migrate the sync endpoint", updatedMinutesAgo = 25, latestMessage = "Done: the new endpoint is behind a flag.", branch = "feat/sync"),
    ScreenshotFixtures.thread("t-other", "Tidy the release notes", updatedMinutesAgo = 90, latestMessage = "Notes are updated."),
)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 520)
@Composable
fun ThreadList_Drafts_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(draftThreads()), select = {}, create = {}, composerDrafts = draftsUi()) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 520, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Drafts_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(draftThreads()), select = {}, create = {}, composerDrafts = draftsUi()) }
}

/** Rows restored from the on-device cache (or kept from the last connection) while connecting: shown, not live, under the progress bar. */
private fun cachedWhileConnectingState() = ScreenshotFixtures.connectedState().copy(connection = ConnectionStatus.Connecting, shellLive = false,
    canRead = false, canWrite = false, canWriteThreads = false)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
fun ThreadList_CachedWhileConnecting_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(cachedWhileConnectingState(), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_CachedWhileConnecting_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(cachedWhileConnectingState(), select = {}, create = {}) }
}

/** Connected (or connecting) before the first shell snapshot: placeholder rows and the progress bar, never "no threads". */
private fun loadingState() = ScreenshotFixtures.connectedState(emptyList()).copy(projects = emptyList(), shellLoaded = false, canWrite = false, canWriteThreads = false)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable
fun ThreadList_Loading_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(loadingState(), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Loading_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(loadingState(), select = {}, create = {}) }
}

/* ---------- Adaptive chrome (tablets and foldables) ---------- */

/** A busy list for wide panes: a waiting thread, a working one, a pinned one, recents and a folded Settled shelf, plus a usage limit for the header chip. */
private fun wideState() = ScreenshotFixtures.connectedState(
    ScreenshotFixtures.threads + listOf(
        ScreenshotFixtures.thread("t-working", "Wire the pane divider to the keyboard", status = "running", updatedMinutesAgo = 2, latestMessage = "Running the screenshot tests.", branch = "feat/adaptive-shell"),
        ScreenshotFixtures.thread("t-recent-2", "Check the fold posture on the Pixel Fold", project = ScreenshotFixtures.website, updatedMinutesAgo = 80, latestMessage = "Hinge band reported as separating."),
        ScreenshotFixtures.thread("t-settled", "Rename the machines screen", updatedMinutesAgo = 60 * 30, latestMessage = "Merged.").copy(settledOverride = "settled", settledAt = "2026-11-06T08:00:00Z"),
    ),
).copy(providers = listOf(ProviderInstance("claude", "claudeAgent", "Claude", usageLimits = ProviderUsageLimits("", listOf(UsageLimitWindow("weekly", "weekly", "Weekly", 62.0))))))

private val railChrome = ThreadListChrome(onCollapse = {}, railPresent = true)
private val navChrome = ThreadListChrome(onCollapse = {}, onOpenNavigation = {})

@Composable
private fun WideList(dark: Boolean = false, chrome: ThreadListChrome = railChrome, selectedId: String? = null, compact: Boolean = false, fontScale: Float = 1f) = PinnedTheme(darkTheme = dark) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalCompactHeight provides compact, LocalDensity provides Density(density.density, fontScale)) {
        Box(Modifier.fillMaxSize()) { ThreadList(wideState(), select = {}, create = {}, shell = ShellFixtures.noActions, selectedId = selectedId, chrome = chrome) }
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 300, heightDp = 1280)
@Composable
fun ThreadList_RailChrome_300x1280() = WideList()

@PreviewTest
@Preview(showBackground = true, widthDp = 340, heightDp = 800)
@Composable
fun ThreadList_RailChrome_340x800_Light() = WideList()

@PreviewTest
@Preview(showBackground = true, widthDp = 340, heightDp = 800, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_RailChrome_340x800_Dark() = WideList(dark = true)

@PreviewTest
@Preview(showBackground = true, widthDp = 380, heightDp = 1080)
@Composable
fun ThreadList_RailChrome_380x1080() = WideList()

/** No rail: Menu, machine pill, limit chip and search; the list is too narrow (336dp) for the collapse button. */
@PreviewTest
@Preview(showBackground = true, widthDp = 336, heightDp = 841)
@Composable
fun ThreadList_NavChrome_336x841() = WideList(chrome = navChrome)

/** The widest list (480dp, the drag maximum) with every header control. */
@PreviewTest
@Preview(showBackground = true, widthDp = 480, heightDp = 800)
@Composable
fun ThreadList_NavChrome_480x800() = WideList(chrome = navChrome)

/** Window shorter than 480dp: 48dp header and two-line rows. */
@PreviewTest
@Preview(showBackground = true, widthDp = 300, heightDp = 400)
@Composable
fun ThreadList_CompactHeight_300x400() = WideList(compact = true)

/** The open thread: 12dp container, 8dp side margin and a 3x24dp accent bar at the start edge. */
@PreviewTest
@Preview(showBackground = true, widthDp = 340, heightDp = 800)
@Composable
fun ThreadList_SelectedRow_340x800() = WideList(selectedId = "t-recent")

@PreviewTest
@Preview(showBackground = true, widthDp = 340, heightDp = 800, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_SelectedRow_340x800_Dark() = WideList(dark = true, selectedId = "t-recent")

@PreviewTest
@Preview(showBackground = true, widthDp = 340, heightDp = 800)
@Composable
fun ThreadList_FontScale13_340x800() = WideList(chrome = navChrome, selectedId = "t-recent", fontScale = 1.3f)

/** The environment is not live: active threads say Reconnecting / Offline instead of Working, settled ones are unchanged. */
private fun activeThreads() = listOf(
    ScreenshotFixtures.thread("t-run", "Add SSH host key check", status = "running", updatedMinutesAgo = 2, latestMessage = "Reading the pinned fingerprints", branch = "feat/host-keys"),
    ScreenshotFixtures.thread("t-ask", "Pick a release name", pendingRequestKind = "user_input", updatedMinutesAgo = 12, latestMessage = "Which codename should 0.15 use?"),
    ScreenshotFixtures.thread("t-done", "Rotate pairing tokens", updatedMinutesAgo = 90, latestMessage = "Tokens rotate on every pairing now."),
)

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420)
@Composable
fun ThreadList_Reconnecting_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(activeThreads()).copy(connection = ConnectionStatus.Reconnecting), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 420, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Offline_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(activeThreads()).copy(connection = ConnectionStatus.Disconnected), select = {}, create = {}) }
}

private fun pressureState(pressure: HostPressure) = ScreenshotFixtures.connectedState(activeThreads()).copy(hostPressure = pressure)
private val memoryPressure = HostPressure(
    memory = HostPressureLevel.Severe, severeSince = mapOf(HostPressureKind.Memory to 1_000L),
    heaviestAgents = listOf(HostPressureAgent("t-run", "claude", 3_221_225_472, 1.5), HostPressureAgent(null, "codex", 805_306_368, null)),
)

/** Severe memory pressure: a collapsed pill above the FAB, and a warning icon on the thread whose agent is the heaviest. */
@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
fun ThreadList_HostPressure_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(pressureState(memoryPressure), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_HostPressure_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(pressureState(memoryPressure), select = {}, create = {}) }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 400, heightDp = 560)
@Composable
fun HostPressurePill_Expanded_Light() {
    val pressure = memoryPressure.copy(disk = HostPressureLevel.Severe, diskFreeBytes = 536_870_912)
    PinnedTheme(darkTheme = false) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomStart) {
            HostPressurePill(pressure, pressure.severeKinds, activeThreads(), onHide = {}, onOpenThread = {}, startExpanded = true)
        }
    }
}

private fun groupedThreads(): List<com.tajchert.trefoil.core.model.ThreadSummary> {
    val launch = ThreadGroup("launch", "Launch week")
    val cleanup = ThreadGroup("cleanup", "Release polish")
    return listOf(
        ScreenshotFixtures.thread("g-1", "Prepare release notes", updatedMinutesAgo = 4, latestMessage = "Drafting highlights for v0.32.", branch = "docs/release").copy(group = launch),
        ScreenshotFixtures.thread("g-2", "Check Android thread grouping", project = ScreenshotFixtures.website, updatedMinutesAgo = 18, latestMessage = "Connector outline looks crisp.", branch = "feat/groups").copy(group = launch),
        ScreenshotFixtures.thread("solo", "Investigate background sync", updatedMinutesAgo = 11, latestMessage = "No regressions in resume tests."),
        ScreenshotFixtures.thread("c-1", "Trim unused fixtures", updatedMinutesAgo = 45, latestMessage = "Removed two stale snapshots.").copy(group = cleanup),
    )
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 640)
@Composable
fun ThreadList_Grouped_Light() {
    PinnedTheme(darkTheme = false) { ThreadList(ScreenshotFixtures.connectedState(groupedThreads()), select = {}, create = {}, selectedId = "g-2") }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 640, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_Grouped_Dark() {
    PinnedTheme(darkTheme = true) { ThreadList(ScreenshotFixtures.connectedState(groupedThreads()), select = {}, create = {}, selectedId = "g-2") }
}

/** A slim shell's Settled shelf, open: a held row, then "Load older threads" ready, loading, and after a failed page. */
@Composable
private fun OlderSettledShelf() {
    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().background(com.tajchert.trefoil.ui.Tf.colors.bg)) {
        FoldedShelfRow("Settled", 31, open = true) {}
        LoadOlderThreadsRow(30, OlderSettledStatus.Ready, enabled = true) {}
        LoadOlderThreadsRow(30, OlderSettledStatus.Loading, enabled = true) {}
        LoadOlderThreadsRow(30, OlderSettledStatus.Failed, enabled = true) {}
        LoadOlderThreadsRow(30, OlderSettledStatus.Ready, enabled = false) {}
    }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 320)
@Composable
fun ThreadList_OlderSettled_Light() {
    PinnedTheme(darkTheme = false) { OlderSettledShelf() }
}

@PreviewTest
@Preview(showBackground = true, widthDp = 360, heightDp = 320, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun ThreadList_OlderSettled_Dark() {
    PinnedTheme(darkTheme = true) { OlderSettledShelf() }
}
