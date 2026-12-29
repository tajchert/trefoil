/* Pull request list layout adapted from T3 Code mobile `features/pull-requests` (MIT) @ 53262fd9d93.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.pr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.PrBrowseFailure
import com.tajchert.trefoil.core.model.PrInvolvement
import com.tajchert.trefoil.core.model.PrLink
import com.tajchert.trefoil.core.model.PrListEntry
import com.tajchert.trefoil.core.model.PrListState
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.ThreadPullRequest
import com.tajchert.trefoil.ui.LocalFixedClock
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.TfChip
import com.tajchert.trefoil.ui.TfIcons
import com.tajchert.trefoil.ui.TrefoilType
import com.tajchert.trefoil.ui.adaptive.TfIconButton

/**
 * The pull request list of the connected machine, as a full-screen dialog with two screens: the searchable list and one
 * pull request's panel (the same panel a thread's link opens). Reads only; opening a pull request or pasting its link
 * never writes anything.
 */
/**
 * The few [ClientState] fields a pull request panel opened from the list reads (machine, connection, write and pull
 * request capabilities), so the list host recomposes when they change, not on every streamed frame of the open thread.
 */
internal fun pullRequestPaneClient(state: ClientState) = ClientState(
    environment = state.environment, connection = state.connection, canWrite = state.canWrite,
    pullRequestsSupported = state.pullRequestsSupported, pullRequestChecksSupported = state.pullRequestChecksSupported,
    canWriteSourceControl = state.canWriteSourceControl,
)

@Composable
internal fun PullRequestListHost(
    controller: PullRequestListController,
    projects: List<Project>,
    connected: Boolean,
    /** What the opened pull request's panel reads, from [pullRequestPaneClient]. */
    paneClient: ClientState,
    ui: PullRequestUi,
    onClose: () -> Unit,
) {
    // Not closed on dispose: a rotation recreates this host, and the coordinator keeps the controller until the user closes it.
    LaunchedEffect(controller) { controller.start() }
    val list by controller.state.collectAsState()
    val opened = list.opened
    Dialog(onDismissRequest = { if (opened != null) controller.closeOpened() else onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Tf.colors.bg, contentColor = Tf.colors.text) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                if (opened == null) {
                    PullRequestListScreen(
                        list = list, projects = projects, connected = connected,
                        onClose = onClose, onRefresh = controller::refresh, onSearch = controller::setSearch, onState = controller::setState,
                        onInvolvement = controller::setInvolvement, onProject = controller::setProject, onOpen = controller::open,
                        onOpenLink = controller::openPastedLink, onLoadMore = controller::loadMore, onRetryMore = controller::retryMore,
                    )
                } else {
                    PullRequestPanel(
                        paneClient, ui, onClose = controller::closeOpened, Modifier.weight(1f),
                        links = listOf(opened), saveKey = opened.key,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.PullRequestListScreen(
    list: PrListUiState,
    projects: List<Project>,
    connected: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onSearch: (String) -> Unit,
    onState: (PrListState) -> Unit,
    onInvolvement: (PrInvolvement) -> Unit,
    onProject: (String?) -> Unit,
    onOpen: (PrListEntry) -> Unit,
    onOpenLink: () -> Unit,
    onLoadMore: () -> Unit,
    onRetryMore: () -> Unit,
) {
    val c = Tf.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(c.s1).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TfIconButton(TfIcons.Close, "Close pull requests", onClose, tint = c.text)
        Text("Pull requests", Modifier.weight(1f).padding(horizontal = 4.dp), style = TrefoilType.rowTitle, color = c.text, maxLines = 1)
        TfIconButton(TfIcons.Refresh, "Refresh pull requests", onRefresh, enabled = connected, tint = c.text)
    }
    HorizontalDivider(color = c.line)
    if (!connected) Notice("Offline. Reconnect to see pull requests.")
    SearchField(list.text, onSearch)
    FilterRows(list, projects, onState, onInvolvement, onProject)
    val link = list.pastedLink
    if (link != null) {
        OpenLinkRow(link, list.openingLink, connected, onOpenLink)
        list.linkError?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = TrefoilType.meta, color = c.red) }
    }
    val failure = list.failure
    when {
        failure != null && list.entries.isEmpty() -> FailureBody(
            list.failureMessage ?: PullRequestListController.failureText(failure), failure, connected, onRefresh,
            // Why no host answered, when the server said.
            notes = list.providers.mapNotNull(::providerNote) + list.errors.map { "${it.projectTitle}: ${it.message.take(160)}" },
        )
        !list.loaded && list.entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = c.muted) }
        list.loaded && list.entries.isEmpty() && list.errors.isEmpty() -> EmptyBody(list)
        else -> RowsList(list, onOpen, onLoadMore, onRetryMore, failure, connected, onRefresh)
    }
}

@Composable
private fun RowsList(
    list: PrListUiState, onOpen: (PrListEntry) -> Unit, onLoadMore: () -> Unit, onRetryMore: () -> Unit,
    failure: PrBrowseFailure?, connected: Boolean, onRefresh: () -> Unit,
) {
    val c = Tf.colors
    val fixedClock = LocalFixedClock.current
    val now = rememberMinuteClock(list.entries) { fixedClock ?: System.currentTimeMillis() }
    LazyColumn(Modifier.fillMaxSize()) {
        if (failure != null) item("failure") {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(list.failureMessage ?: PullRequestListController.failureText(failure), Modifier.weight(1f), style = TrefoilType.meta, color = c.red)
                if (failure != PrBrowseFailure.Offline && failure != PrBrowseFailure.NotSupported) TextButton(onClick = onRefresh, enabled = connected) { Text("Retry", color = c.accent) }
            }
        }
        if (list.loading) item("loading") { LoadingRow() }
        // One project failing never hides the others' rows.
        items(list.errors, key = { "error-" + it.projectId }) { error ->
            Notice("${error.projectTitle}: ${error.message.take(160)}")
        }
        items(list.entries, key = { it.key.toString() }) { entry ->
            EntryRow(entry, now, onClick = { onOpen(entry) })
            HorizontalDivider(color = c.line)
        }
        if (list.truncated) item("truncated") { Notice("Only the most recent pull requests are listed. Search to narrow them.") }
        if (list.loadingMore) item("loading-more") { LoadingRow() }
        list.moreFailure?.let { message ->
            item("more-failure") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(message, Modifier.weight(1f), style = TrefoilType.meta, color = c.red)
                    TextButton(onClick = onRetryMore, enabled = connected) { Text("Retry", color = c.accent) }
                }
            }
        }
        if (list.canLoadMore) item("load-more") {
            TextButton(onClick = onLoadMore, Modifier.fillMaxWidth().padding(vertical = 4.dp), enabled = connected) { Text("Load more", color = c.accent) }
        }
    }
}

@Composable
private fun EntryRow(entry: PrListEntry, nowMillis: Long, onClick: () -> Unit) {
    val c = Tf.colors
    val display = prDisplayState(entry.state, entry.isDraft)
    Column(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(entry.title, style = TrefoilType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            StatePill(display)
            Text("#${entry.key.number}", style = TrefoilType.mono, color = c.muted, maxLines = 1)
            Text(entry.key.repository, Modifier.weight(1f, fill = false), style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val tone = checksTone(entry.checksState, null)
            if (tone != PrChecksTone.None) ChecksDot(tone)
            val meta = listOfNotNull(
                entry.author?.login,
                listAgeLabel(entry.updatedAt, nowMillis),
                entry.reviewDecision?.let { reviewDecisionLabel(it) },
                "Review requested".takeIf { entry.viewerReviewRequested },
            ).joinToString(" · ")
            Text(meta, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** "5 min ago" for an ISO timestamp; null when it cannot be read. */
internal fun listAgeLabel(updatedAt: String, nowMillis: Long): String? =
    runCatching { java.time.Instant.parse(updatedAt).toEpochMilli() }.getOrNull()?.let { agoLabel(it, nowMillis) }

@Composable
private fun OpenLinkRow(link: PrLink, opening: Boolean, connected: Boolean, onOpen: () -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).background(c.s2).clickable(enabled = connected && !opening, onClick = onOpen).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(TfIcons.Link, null, Modifier.size(20.dp), tint = c.accent)
        Column(Modifier.weight(1f)) {
            Text("Open pull request #${link.number} in ${link.repository}", style = TrefoilType.preview, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            // The host on its own line, so a look-alike link shows where it really points.
            Text(link.host, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (opening) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.muted)
    }
}

@Composable
private fun FilterRows(list: PrListUiState, projects: List<Project>, onState: (PrListState) -> Unit, onInvolvement: (PrInvolvement) -> Unit, onProject: (String?) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PrListState.entries.forEach { s -> TfChip(s.label(), onClick = { onState(s) }, selected = list.query.state == s, dense = true) }
        Box(Modifier.size(1.dp, 20.dp).background(Tf.colors.line).align(Alignment.CenterVertically))
        PrInvolvement.entries.forEach { i -> TfChip(i.label(), onClick = { onInvolvement(i) }, selected = list.query.involvement == i, dense = true) }
    }
    val titled = projects.filter { !it.isScratch }
    if (titled.size > 1) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TfChip("All projects", onClick = { onProject(null) }, selected = list.query.projectId == null, dense = true)
            titled.forEach { p -> TfChip(p.title, onClick = { onProject(p.id) }, selected = list.query.projectId == p.id, dense = true) }
        }
    }
}

internal fun PrListState.label(): String = when (this) {
    PrListState.Open -> "Open"
    PrListState.Closed -> "Closed"
    PrListState.Merged -> "Merged"
    PrListState.All -> "All"
}

internal fun PrInvolvement.label(): String = when (this) {
    PrInvolvement.All -> "Everyone"
    PrInvolvement.Reviewing -> "Reviewing"
    PrInvolvement.Authored -> "Mine"
}

@Composable
private fun SearchField(text: String, onText: (String) -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(44.dp).background(c.s2, RoundedCornerShape(22.dp)).padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(TfIcons.Search, null, Modifier.size(18.dp), tint = c.muted)
        Box(Modifier.weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                text, onText, Modifier.fillMaxWidth(), singleLine = true,
                textStyle = TrefoilType.preview.copy(color = c.text, fontSize = 15.sp), cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                decorationBox = { inner ->
                    if (text.isEmpty()) Text("Search or paste a pull request link", style = TrefoilType.preview.copy(fontSize = 15.sp), color = c.muted)
                    inner()
                },
            )
        }
        if (text.isNotEmpty()) TfIconButton(TfIcons.Close, "Clear search", { onText("") }, iconSize = 18.dp, tint = c.muted)
    }
}

@Composable
private fun FailureBody(message: String, failure: PrBrowseFailure, connected: Boolean, onRetry: () -> Unit, notes: List<String>) {
    val c = Tf.colors
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(message, style = TrefoilType.preview, color = c.muted)
        notes.take(8).forEach { Text(it, Modifier.padding(top = 8.dp), style = TrefoilType.meta, color = c.muted) }
        if (failure != PrBrowseFailure.Offline && failure != PrBrowseFailure.NotSupported && failure != PrBrowseFailure.NoProject) {
            TextButton(onClick = onRetry, enabled = connected) { Text("Retry", color = c.accent) }
        }
    }
}

@Composable
private fun EmptyBody(list: PrListUiState) {
    val searching = list.query.search.isNotBlank()
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(if (searching) "No pull requests match." else "No pull requests here.", style = TrefoilType.preview, color = Tf.colors.muted)
    }
}

@Composable
private fun LoadingRow() {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Tf.colors.muted)
        Text("Loading…", Modifier.padding(start = 12.dp), style = TrefoilType.meta, color = Tf.colors.muted)
    }
}

@Composable
private fun Notice(text: String) {
    Text(text, Modifier.fillMaxWidth().background(Tf.colors.amberSoft).padding(horizontal = 16.dp, vertical = 10.dp), style = TrefoilType.meta, color = Tf.colors.text)
}
