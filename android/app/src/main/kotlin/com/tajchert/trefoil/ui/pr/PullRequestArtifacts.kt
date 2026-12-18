/* Artifacts view adapted from T3 Code mobile `PullRequestRouteScreen.tsx` (artifacts section) @ 53262fd9d93 (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.pr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.PR_ARTIFACT_MARKDOWN_LIMIT
import com.tajchert.trefoil.core.model.PR_ARTIFACT_SOURCE_LIMIT
import com.tajchert.trefoil.core.model.PrArtifact
import com.tajchert.trefoil.core.model.PrArtifactsPage
import com.tajchert.trefoil.core.model.PullRequestBrowseException
import com.tajchert.trefoil.ui.MarkdownContent
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.TfIcons
import com.tajchert.trefoil.ui.TrefoilType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/*
 * PR artifacts: read-only. Names, authors, markdown and HTML source are repository content and are never logged. HTML artifacts are
 * shown as source text only (no WebView, no script execution). An artifact that carries neither markdown nor HTML opens on the code host.
 */

internal const val PR_ARTIFACTS_FALLBACK_ERROR = "Could not load the artifacts."

internal sealed interface PrHtmlSource {
    data object Loading : PrHtmlSource
    data class Loaded(val source: String) : PrHtmlSource
    data class Failed(val message: String) : PrHtmlSource
}

/** One page of artifacts of one pull request, the expanded rows and the HTML sources read so far. [page] is the one shown. */
internal data class PrArtifactsState(
    val supported: Boolean = false,
    val page: Int = 1,
    val items: List<PrArtifact> = emptyList(),
    val hasNextPage: Boolean = false,
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val expanded: Set<Int> = emptySet(),
    val html: Map<Int, PrHtmlSource> = emptyMap(),
)

/** `https://host/o/r/pull/N` + `/` + artifact number: where the code host shows an artifact (upstream mobile). */
internal fun artifactUrl(pullRequestUrl: String?, number: Int): String? =
    pullRequestUrl?.trimEnd('/')?.takeIf { isOpenableUrl(it) }?.let { "$it/$number" }

internal fun artifactMeta(item: PrArtifact): String? =
    listOfNotNull(item.author?.let { "by $it" }, item.commitSha?.take(7)).joinToString(" · ").takeIf { it.isNotEmpty() }

/** Reads artifact pages through [load] and HTML sources through [loadHtml]; each read runs once and a failure stays on its row or page. */
internal class PrArtifactsLoader(
    private val scope: CoroutineScope,
    supported: Boolean,
    private val load: suspend (page: Int) -> PrArtifactsPage,
    private val loadHtml: suspend (number: Int, updatedAt: String, page: Int) -> String,
) {
    var state by mutableStateOf(PrArtifactsState(supported = supported))
        private set
    private var job: Job? = null
    /** The page last asked for: what [retry] reads again. */
    private var requested = 1
    private val htmlJobs = HashMap<Int, Job>()

    /** Loads the first page once; later calls are no-ops while a page is loaded or loading. */
    fun ensure() {
        if (!state.supported || state.loaded || state.loading) return
        goTo(1)
    }

    /** Reads [page]; the shown page, its rows and its page number stay as they are until the read succeeds. */
    fun goTo(page: Int) {
        if (!state.supported || page < 1) return
        job?.cancel()
        requested = page
        state = state.copy(loading = true, error = null)
        job = scope.launch {
            try {
                val result = load(page)
                htmlJobs.values.forEach { it.cancel() }
                htmlJobs.clear()
                state = state.copy(page = page, items = result.items, hasNextPage = result.hasNextPage, loaded = true, loading = false, expanded = emptySet(), html = emptyMap())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                state = state.copy(loading = false, error = (failure as? PullRequestBrowseException)?.message ?: PR_ARTIFACTS_FALLBACK_ERROR)
            }
        }
    }

    fun retry() = goTo(requested)

    /** Opens or closes an expandable row; an HTML row reads its source on first open. */
    fun toggle(item: PrArtifact) {
        if (!item.isExpandable) return
        val opening = item.number !in state.expanded
        state = state.copy(expanded = if (opening) state.expanded + item.number else state.expanded - item.number)
        val updatedAt = item.htmlUpdatedAt ?: return
        if (opening && state.html[item.number] !is PrHtmlSource.Loaded && htmlJobs[item.number]?.isActive != true) {
            state = state.copy(html = state.html + (item.number to PrHtmlSource.Loading))
            val page = state.page
            htmlJobs[item.number] = scope.launch {
                val result = try {
                    PrHtmlSource.Loaded(loadHtml(item.number, updatedAt, page))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    PrHtmlSource.Failed((failure as? PullRequestBrowseException)?.message ?: PR_ARTIFACTS_FALLBACK_ERROR)
                }
                state = state.copy(html = state.html + (item.number to result))
            }
        }
    }

    fun cancel() { job?.cancel(); htmlJobs.values.forEach { it.cancel() }; htmlJobs.clear() }
}

/** The Artifacts tab: rows with an expand chevron (markdown, HTML source) or an open-in-browser action, and Previous/Next paging. */
@Composable
internal fun PullRequestArtifacts(
    state: PrArtifactsState, live: Boolean, pullRequestUrl: String?,
    onPage: (Int) -> Unit, onToggle: (PrArtifact) -> Unit, onRetry: () -> Unit, onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tf.colors
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        when {
            state.error != null && !state.loaded -> Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.error, style = TrefoilType.preview, color = c.red)
                if (live) TextButton(onClick = onRetry) { Text("Retry", color = c.accent) }
            }
            !state.loaded -> Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (live) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.muted)
                    Text("Loading artifacts…", Modifier.padding(start = 12.dp), style = TrefoilType.meta, color = c.muted)
                } else Text("Offline. Reconnect to load artifacts.", style = TrefoilType.meta, color = c.muted)
            }
            state.items.isEmpty() -> Text("No artifacts on this page.", Modifier.padding(16.dp), style = TrefoilType.meta, color = c.muted)
            else -> state.items.forEach { item ->
                ArtifactRow(item, expanded = item.number in state.expanded, source = state.html[item.number], pullRequestUrl = pullRequestUrl, onToggle = { onToggle(item) }, onOpenUrl = onOpenUrl)
                HorizontalDivider(color = c.line)
            }
        }
        if (state.loaded && (state.page > 1 || state.hasNextPage)) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onPage(state.page - 1) }, enabled = live && state.page > 1 && !state.loading) { Text("Previous", color = if (live && state.page > 1) c.accent else c.muted) }
            Text("Page ${state.page}", Modifier.weight(1f), style = TrefoilType.meta, color = c.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            TextButton(onClick = { onPage(state.page + 1) }, enabled = live && state.hasNextPage && !state.loading) { Text("Next", color = if (live && state.hasNextPage) c.accent else c.muted) }
        }
        if (state.loaded && state.error != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(state.error, Modifier.weight(1f), style = TrefoilType.meta, color = c.red)
            if (live) TextButton(onClick = onRetry) { Text("Retry", color = c.accent) }
        }
    }
}

@Composable
private fun ArtifactRow(item: PrArtifact, expanded: Boolean, source: PrHtmlSource?, pullRequestUrl: String?, onToggle: () -> Unit, onOpenUrl: (String) -> Unit) {
    val c = Tf.colors
    val external = if (item.isExpandable) null else artifactUrl(pullRequestUrl, item.number)
    val action: (() -> Unit)? = when {
        item.isExpandable -> onToggle
        external != null -> ({ onOpenUrl(external) })
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .then(if (action != null) Modifier.clickable(role = Role.Button, onClickLabel = if (item.isExpandable) (if (expanded) "Collapse" else "Expand") else "Open on the code host", onClick = action) else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.name, style = TrefoilType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            artifactMeta(item)?.let { Text(it, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        when {
            item.isExpandable -> Icon(if (expanded) TfIcons.ChevronDown else TfIcons.ChevronRight, null, Modifier.size(20.dp), tint = c.muted)
            external != null -> Icon(TfIcons.Link, null, Modifier.size(20.dp), tint = c.muted)
        }
    }
    if (expanded) Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        when {
            item.markdown != null -> {
                MarkdownContent(item.markdown!!)
                if (item.markdownTruncated) Text("Showing the first ${PR_ARTIFACT_MARKDOWN_LIMIT / 1000}k characters.", style = TrefoilType.meta, color = c.muted)
            }
            source == null || source is PrHtmlSource.Loading -> Text("Loading…", style = TrefoilType.meta, color = c.muted)
            source is PrHtmlSource.Failed -> Text(source.message, style = TrefoilType.meta, color = c.red)
            source is PrHtmlSource.Loaded -> {
                Text("HTML source (not rendered)", style = TrefoilType.meta, color = c.muted, modifier = Modifier.padding(bottom = 4.dp))
                Text(
                    source.source.take(PR_ARTIFACT_SOURCE_LIMIT),
                    Modifier.fillMaxWidth().background(c.s2, RoundedCornerShape(8.dp)).horizontalScroll(rememberScrollState()).padding(10.dp),
                    style = TrefoilType.mono, color = c.text,
                )
                if (source.source.length > PR_ARTIFACT_SOURCE_LIMIT) Text("Showing the first ${PR_ARTIFACT_SOURCE_LIMIT / 1000}k characters.", style = TrefoilType.meta, color = c.muted)
            }
        }
    }
}
