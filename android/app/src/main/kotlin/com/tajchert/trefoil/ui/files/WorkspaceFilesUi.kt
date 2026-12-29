/* Files browser layout adapted from T3 Code mobile `features/files` (`FilesScreen.tsx`, `FileScreen.tsx`) (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.files

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tajchert.trefoil.core.model.WorkspaceEntry
import com.tajchert.trefoil.core.model.WorkspaceFileKind
import com.tajchert.trefoil.core.model.WorkspaceFilesFailure
import com.tajchert.trefoil.core.model.flattenWorkspaceTree
import com.tajchert.trefoil.core.model.workspaceFileKind
import com.tajchert.trefoil.core.model.workspaceFileMention
import com.tajchert.trefoil.ui.MarkdownContent
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.TfIcons
import com.tajchert.trefoil.ui.TrefoilType
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.htmlrender.HtmlRenderNetworkAccess
import com.tajchert.trefoil.ui.htmlrender.HtmlRenderWebView
import com.tajchert.trefoil.ui.htmlrender.htmlRenderTheme

/**
 * The Files browser for one thread: a full-screen dialog with two screens, the tree (with search) and one file's preview.
 * Reads only. [onAddToDraft] receives the `@path` mention of the open file; the caller puts it in the composer.
 */
@Composable
internal fun WorkspaceFilesHost(
    controller: WorkspaceFilesController,
    connected: Boolean,
    workspaceName: String,
    onAddToDraft: (mention: String) -> Unit,
    onClose: () -> Unit,
) {
    androidx.compose.runtime.DisposableEffect(controller) {
        controller.start()
        onDispose { controller.close() }
    }
    val tree by controller.tree.collectAsState()
    val preview by controller.preview.collectAsState()
    val revision by controller.revision.collectAsState()
    Dialog(onDismissRequest = { if (preview != null) controller.closeFile() else onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Tf.colors.bg, contentColor = Tf.colors.text) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                val open = preview
                if (open == null) {
                    FilesTreeScreen(
                        tree = tree, connected = connected, workspaceName = workspaceName,
                        onClose = onClose, onRefresh = controller::refresh, onQuery = controller::search,
                        onToggle = controller::toggle, onRetry = controller::retry, onOpenFile = controller::openFile,
                    )
                } else {
                    DocumentFolder(controller.cwd, open.path, connected, controller::openFile, controller::cachedImage, controller::loadImage, revision) {
                        FilePreviewScreen(
                            preview = open, connected = connected,
                            onBack = controller::closeFile, onRetry = controller::retryPreview,
                            onAddToDraft = { workspaceFileMention(open.path)?.let(onAddToDraft) },
                        )
                    }
                }
            }
        }
    }
}

/* ---------- Screen 1: tree and search ---------- */

@Composable
internal fun ColumnScope.FilesTreeScreen(
    tree: FilesTreeState,
    connected: Boolean,
    workspaceName: String,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onQuery: (String) -> Unit,
    onToggle: (String) -> Unit,
    onRetry: (String) -> Unit,
    onOpenFile: (String) -> Unit,
) {
    val c = Tf.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(c.s1).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TfIconButton(TfIcons.Close, "Close files", onClose, tint = c.text)
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text("Files", style = TrefoilType.rowTitle, color = c.text, maxLines = 1)
            Text(workspaceName, style = TrefoilType.mono, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TfIconButton(TfIcons.Refresh, "Refresh files", onRefresh, enabled = connected, tint = c.text)
    }
    HorizontalDivider(color = c.line)
    if (!connected) Notice("Offline. Reconnect to browse files.")
    FilesSearchField(tree.query, onQuery)
    val trimmed = tree.query.trim()
    when {
        trimmed.isNotEmpty() -> SearchResults(tree, onOpenFile, onNarrow = onQuery)
        else -> TreeList(tree, onToggle, onRetry, onOpenFile)
    }
}

@Composable
private fun FilesSearchField(query: String, onQuery: (String) -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(44.dp).background(c.s2, RoundedCornerShape(22.dp)).padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(TfIcons.Search, null, Modifier.size(18.dp), tint = c.muted)
        Box(Modifier.weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                query, onQuery, Modifier.fillMaxWidth(), singleLine = true,
                textStyle = TrefoilType.preview.copy(color = c.text, fontSize = 15.sp), cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                decorationBox = { inner ->
                    if (query.isEmpty()) Text("Search files", style = TrefoilType.preview.copy(fontSize = 15.sp), color = c.muted)
                    inner()
                },
            )
        }
        if (query.isNotEmpty()) TfIconButton(TfIcons.Close, "Clear search", { onQuery("") }, iconSize = 18.dp, tint = c.muted)
    }
}

@Composable
private fun TreeList(tree: FilesTreeState, onToggle: (String) -> Unit, onRetry: (String) -> Unit, onOpenFile: (String) -> Unit) {
    val c = Tf.colors
    val rows = flattenWorkspaceTree(tree.directories, tree.expanded, tree.loading)
    LazyColumn(Modifier.fillMaxSize()) {
        tree.errors[""]?.let { failure -> item("root-error") { RetryRow(failure, depth = 0) { onRetry("") } } }
        if (tree.errors[""] == null && !tree.rootLoaded) item("root-loading") { LoadingRow(0) }
        if (tree.rootLoaded && rows.isEmpty()) item("empty") { Text("This workspace has no files.", Modifier.padding(16.dp), style = TrefoilType.meta, color = c.muted) }
        items(rows, key = { it.entry.path }) { row ->
            EntryRow(row.entry, row.depth, row.expanded, row.loading, onClick = { if (row.entry.isDirectory) onToggle(row.entry.path) else onOpenFile(row.entry.path) })
            tree.errors[row.entry.path]?.let { failure -> RetryRow(failure, row.depth + 1) { onRetry(row.entry.path) } }
            if (row.entry.isDirectory && row.expanded && row.entry.path in tree.truncated) Notice("Only part of this folder is listed. Search to find a file.")
        }
        if ("" in tree.truncated) item("truncated") { Notice("Only part of this folder is listed. Search to find a file.") }
    }
}

@Composable
private fun SearchResults(tree: FilesTreeState, onOpenFile: (String) -> Unit, onNarrow: (String) -> Unit) {
    val c = Tf.colors
    val results = tree.results
    LazyColumn(Modifier.fillMaxSize()) {
        when {
            tree.searchError != null -> item("error") { Text(tree.searchError.userMessage(), Modifier.padding(16.dp), style = TrefoilType.meta, color = c.red) }
            results == null -> item("searching") { LoadingRow(0) }
            results.isEmpty() -> item("none") { Text("No files match.", Modifier.padding(16.dp), style = TrefoilType.meta, color = c.muted) }
            else -> {
                items(results, key = { it.path }) { entry ->
                    // A folder result narrows the search to that folder; a file opens.
                    EntryRow(entry, 0, expanded = false, loading = false, showParent = true, onClick = { if (entry.isDirectory) onNarrow(entry.path + "/") else onOpenFile(entry.path) })
                }
                if (tree.resultsTruncated) item("more") { Notice("Showing the first ${FILES_SEARCH_LIMIT} matches. Refine the search.") }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: WorkspaceEntry, depth: Int, expanded: Boolean, loading: Boolean, showParent: Boolean = false, onClick: () -> Unit) {
    val c = Tf.colors
    val tint = if (entry.ignored) c.muted else c.text
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onClick).padding(start = 16.dp + 16.dp * depth, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (entry.isDirectory) TfIcons.Folder else TfIcons.File, null, Modifier.size(20.dp), tint = if (entry.isDirectory) c.accent else c.muted)
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
            Text(entry.name, style = TrefoilType.preview.copy(color = tint), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (showParent && entry.parent.isNotEmpty()) Text(entry.parent, style = TrefoilType.mono, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when {
            loading -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.muted)
            entry.isDirectory && !showParent -> Icon(if (expanded) TfIcons.ChevronDown else TfIcons.ChevronRight, null, Modifier.size(18.dp), tint = c.muted)
        }
    }
}

@Composable
private fun LoadingRow(depth: Int) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp + 16.dp * depth, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Tf.colors.muted)
        Text("Loading…", Modifier.padding(start = 12.dp), style = TrefoilType.meta, color = Tf.colors.muted)
    }
}

@Composable
private fun RetryRow(failure: WorkspaceFilesFailure, depth: Int, onRetry: () -> Unit) {
    val c = Tf.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp + 16.dp * depth, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(failure.userMessage(), Modifier.weight(1f), style = TrefoilType.meta, color = c.red)
        if (failure != WorkspaceFilesFailure.Offline && failure != WorkspaceFilesFailure.NotAllowed) TextButton(onClick = onRetry) { Text("Retry", color = c.accent) }
    }
}

@Composable
private fun Notice(text: String) {
    Text(text, Modifier.fillMaxWidth().background(Tf.colors.amberSoft).padding(horizontal = 16.dp, vertical = 10.dp), style = TrefoilType.meta, color = Tf.colors.text)
}

/* ---------- Screen 2: one file ---------- */

@Composable
internal fun ColumnScope.FilePreviewScreen(preview: FilePreviewState, connected: Boolean, onBack: () -> Unit, onRetry: () -> Unit, onAddToDraft: () -> Unit) {
    val c = Tf.colors
    val clipboard = LocalClipboardManager.current
    var source by remember(preview.path) { mutableStateOf(false) }
    val text = preview as? FilePreviewState.Text
    val tooBigToRender = text != null && forcedSource(text.kind, text.content.contents)
    val canToggleSource = text != null && !tooBigToRender && (text.kind == WorkspaceFileKind.Markdown || text.kind == WorkspaceFileKind.Html)
    // Source is also where an HTML page lands when its renderer fails.
    var renderFailed by remember(preview.path) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(c.s1).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TfIconButton(TfIcons.Back, "Back to files", onBack, tint = c.text)
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(preview.path.substringAfterLast('/'), style = TrefoilType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (preview.path.contains('/')) Text(preview.path.substringBeforeLast('/'), style = TrefoilType.mono, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (canToggleSource) TextButton(onClick = { source = !source }) { Text(if (source) "Preview" else "Source", color = c.accent) }
    }
    HorizontalDivider(color = c.line)
    if (text?.content?.truncated == true) Notice("This file is long, so only the first part is shown.")
    if (tooBigToRender) Notice("This file is too large to render, so it is shown as source.")
    if (renderFailed) Notice("This page could not be rendered, so it is shown as source.")
    Box(Modifier.weight(1f).fillMaxWidth()) {
        when (preview) {
            is FilePreviewState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = c.muted) }
            is FilePreviewState.Text -> TextPreview(preview, source || tooBigToRender || renderFailed, onRenderFailed = { renderFailed = true })
            is FilePreviewState.Image -> Image(
                preview.bitmap.asImageBitmap(), "Image ${preview.path.substringAfterLast('/')}",
                Modifier.fillMaxSize().padding(16.dp), contentScale = ContentScale.Fit,
            )
            is FilePreviewState.Unsupported -> CenteredMessage("This file type cannot be previewed here. You can still add it to the draft.")
            is FilePreviewState.Failed -> CenteredMessage(preview.failure.userMessage()) {
                if (preview.failure !in setOf(WorkspaceFilesFailure.Binary, WorkspaceFilesFailure.NotAFile, WorkspaceFilesFailure.NotAllowed)) TextButton(onClick = onRetry, enabled = connected) { Text("Retry", color = c.accent) }
            }
        }
    }
    HorizontalDivider(color = c.line)
    Row(Modifier.fillMaxWidth().background(c.s1).padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { clipboard.setText(AnnotatedString(preview.path)) }) { Text("Copy path", color = c.accent) }
        if (text != null) {
            val copyable = canCopyContents(text.content.contents)
            TextButton(onClick = { clipboard.setText(AnnotatedString(text.content.contents)) }, enabled = copyable) { Text(if (copyable) "Copy" else "Too large to copy", color = if (copyable) c.accent else c.muted) }
        }
        Box(Modifier.weight(1f))
        Button(
            onClick = onAddToDraft, enabled = connected,
            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.onAccent, disabledContainerColor = c.s3, disabledContentColor = c.muted),
        ) {
            Icon(TfIcons.Insert, null, Modifier.size(18.dp))
            Text("Add to draft", Modifier.padding(start = 6.dp), maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun CenteredMessage(text: String, action: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(text, style = TrefoilType.meta, color = Tf.colors.muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action()
    }
}

@Composable
private fun TextPreview(preview: FilePreviewState.Text, source: Boolean, onRenderFailed: () -> Unit) {
    val contents = preview.content.contents
    when {
        !source && preview.kind == WorkspaceFileKind.Markdown ->
            // Keyed by file: following a link to another document starts it at the top.
            key(preview.path) { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) { MarkdownContent(contents) } }
        !source && preview.kind == WorkspaceFileKind.Html ->
            if (LocalInspectionMode.current) {
                CenteredMessage("HTML preview")
            } else {
                // Offline: the page never reaches the network, as for a rendered agent page.
                HtmlRenderWebView(
                    html = contents, attachmentId = "workspace-file:" + preview.path, theme = htmlRenderTheme(Tf.colors),
                    network = HtmlRenderNetworkAccess.Offline, fullScreen = true, onContentHeight = {}, onFailure = onRenderFailed,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        else -> CodeLines(contents)
    }
}

/** Monospace lines with a number gutter. Long lines scroll sideways together instead of wrapping; a very long one is cut into rows ([codeRows]). */
@Composable
private fun CodeLines(contents: String) {
    val c = Tf.colors
    val rows = remember(contents) { codeRows(contents) }
    val gutter = (rows.lastOrNull { it.number != null }?.number ?: 1).toString().length
    LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        items(rows.size) { index ->
            val row = rows[index]
            Row(Modifier.padding(horizontal = 12.dp)) {
                Text((row.number?.toString() ?: "").padStart(gutter), Modifier.width((gutter * 8 + 12).dp), style = TrefoilType.code, color = c.muted, softWrap = false)
                Text(row.text.ifEmpty { " " }, style = TrefoilType.code, color = c.text, softWrap = false)
            }
        }
    }
}
