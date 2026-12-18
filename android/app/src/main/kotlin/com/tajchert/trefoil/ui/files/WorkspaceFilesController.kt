/* Files browser behaviour adapted from T3 Code mobile `features/files` (`FilesScreen.tsx`, `FileScreen.tsx`,
 * `threadWorkspace.ts`) (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.files

import android.graphics.Bitmap
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.core.model.ThreadSummary
import com.tajchert.trefoil.core.model.TrefoilClient
import com.tajchert.trefoil.core.model.WorkspaceEntry
import com.tajchert.trefoil.core.model.WorkspaceFileContent
import com.tajchert.trefoil.core.model.WorkspaceFileKind
import com.tajchert.trefoil.core.model.WorkspaceFilesException
import com.tajchert.trefoil.core.model.WorkspaceFilesFailure
import com.tajchert.trefoil.core.model.workspaceFileKind
import com.tajchert.trefoil.downloads.InlineImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** T3's own mobile search cap (`FilesScreen`): `projects.searchEntries` `limit`. */
internal const val FILES_SEARCH_LIMIT = 200

/** The workspace root a thread works in: its own worktree, else its project's root (upstream `threadWorkspace.ts`). Null when it has neither. */
internal fun threadWorkspaceCwd(state: ClientState, thread: ThreadSummary): String? =
    (thread.worktreePath?.takeIf { it.isNotBlank() } ?: state.projects.firstOrNull { it.id == thread.projectId }?.path?.takeIf { it.isNotBlank() })?.trim()

/** What the browser can say about a failed read, in words for the user; never carries a path. */
internal fun WorkspaceFilesFailure.userMessage(): String = when (this) {
    WorkspaceFilesFailure.OutsideWorkspace -> "That path is outside the workspace."
    WorkspaceFilesFailure.NotAFile -> "That is not a file."
    WorkspaceFilesFailure.Binary -> "This file contains binary data and cannot be shown as text."
    WorkspaceFilesFailure.Missing -> "This folder or file is missing on the machine."
    WorkspaceFilesFailure.Offline -> "Reconnect to browse files."
    WorkspaceFilesFailure.Unanswered -> "The machine did not answer. Try again."
    WorkspaceFilesFailure.Unavailable -> "The machine could not read this."
}

/** The tree: directories are loaded one level at a time, so [directories] holds only what was opened. */
internal data class FilesTreeState(
    val directories: Map<String, List<WorkspaceEntry>> = emptyMap(),
    val expanded: Set<String> = emptySet(),
    /** Directories being read; "" is the root. */
    val loading: Set<String> = emptySet(),
    val errors: Map<String, WorkspaceFilesFailure> = emptyMap(),
    /** Directories whose listing the server cut off. */
    val truncated: Set<String> = emptySet(),
    val query: String = "",
    val results: List<WorkspaceEntry>? = null,
    val resultsTruncated: Boolean = false,
    val searching: Boolean = false,
    val searchError: WorkspaceFilesFailure? = null,
) {
    val rootLoaded: Boolean get() = "" in directories
}

internal sealed interface FilePreviewState {
    val path: String
    data class Loading(override val path: String) : FilePreviewState
    /** Text, Markdown or HTML source read through `projects.readFile`. */
    data class Text(override val path: String, val kind: WorkspaceFileKind, val content: WorkspaceFileContent) : FilePreviewState
    class Image(override val path: String, val bitmap: Bitmap) : FilePreviewState {
        override fun toString() = "Image(content=***)"
    }
    /** A file type this client does not preview (archives, media, SVG); it can still be added to the draft. */
    data class Unsupported(override val path: String) : FilePreviewState
    data class Failed(override val path: String, val failure: WorkspaceFilesFailure) : FilePreviewState
}

/**
 * One open Files browser: a machine, a thread and its workspace root. Everything read lives in memory and is dropped with
 * the controller. Reads only; each result is applied only while the browser's machine and thread are still the selected
 * ones and the connection is up, so a switch or a drop never shows another machine's files. A failure is scoped to the
 * directory, search or file it belongs to.
 */
internal class WorkspaceFilesController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val images: InlineImageLoader,
    val environmentId: String,
    val threadId: String,
    private val cwd: String,
) {
    private val _tree = MutableStateFlow(FilesTreeState())
    val tree: StateFlow<FilesTreeState> = _tree.asStateFlow()
    private val _preview = MutableStateFlow<FilePreviewState?>(null)
    val preview: StateFlow<FilePreviewState?> = _preview.asStateFlow()

    private val loads = HashMap<String, Job>()
    private var searchJob: Job? = null
    private var previewJob: Job? = null
    private var closed = false

    /** Whether the browser's machine and thread are still the selection and connected. Safe from any thread. */
    fun isLive(state: ClientState = client.state.value): Boolean =
        !closed && state.connection == ConnectionStatus.Connected && state.environment?.id == environmentId && state.selectedThreadId == threadId

    fun start() { if ("" !in _tree.value.directories) loadDirectory("") }

    fun close() {
        closed = true
        loads.values.forEach { it.cancel() }
        loads.clear()
        searchJob?.cancel()
        previewJob?.cancel()
    }

    /** Reloads the root and every open directory (the refresh action). */
    fun refresh() {
        val open = _tree.value.expanded
        _tree.update { it.copy(errors = emptyMap()) }
        loadDirectory("", force = true)
        open.forEach { loadDirectory(it, force = true) }
        _tree.value.query.takeIf { it.isNotBlank() }?.let { search(it) }
    }

    fun toggle(directory: String) {
        val opening = directory !in _tree.value.expanded
        _tree.update { it.copy(expanded = if (opening) it.expanded + directory else it.expanded - directory) }
        if (opening && directory !in _tree.value.directories) loadDirectory(directory)
    }

    fun retry(directory: String) = loadDirectory(directory, force = true)

    private fun loadDirectory(directory: String, force: Boolean = false) {
        if (!force && (directory in _tree.value.directories || loads[directory]?.isActive == true)) return
        loads.remove(directory)?.cancel()
        _tree.update { it.copy(loading = it.loading + directory, errors = it.errors - directory) }
        loads[directory] = scope.launch {
            val result = runCatching { client.listWorkspaceEntries(environmentId, cwd, directory) }
            if (!isLive()) return@launch
            result.onSuccess { listing ->
                _tree.update {
                    it.copy(
                        directories = it.directories + (directory to listing.entries),
                        loading = it.loading - directory,
                        truncated = if (listing.truncated) it.truncated + directory else it.truncated - directory,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                val failure = (error as? WorkspaceFilesException)?.failure ?: WorkspaceFilesFailure.Unavailable
                // A directory that could not open closes again, so it can be tapped to try again.
                _tree.update { it.copy(loading = it.loading - directory, errors = it.errors + (directory to failure), expanded = if (directory.isEmpty()) it.expanded else it.expanded - directory) }
            }
        }
    }

    /** Live workspace search (`projects.searchEntries`, limit [FILES_SEARCH_LIMIT]); a blank [query] returns to the tree. */
    fun search(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        _tree.update { it.copy(query = query, results = if (trimmed.isEmpty()) null else it.results, searching = trimmed.isNotEmpty(), searchError = null, resultsTruncated = if (trimmed.isEmpty()) false else it.resultsTruncated) }
        if (trimmed.isEmpty()) return
        searchJob = scope.launch {
            val result = runCatching { client.searchWorkspaceEntries(environmentId, cwd, trimmed, FILES_SEARCH_LIMIT) }
            if (!isLive() || _tree.value.query.trim() != trimmed) return@launch
            result.onSuccess { listing ->
                _tree.update { it.copy(results = listing.entries, resultsTruncated = listing.truncated, searching = false) }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _tree.update { it.copy(searching = false, searchError = (error as? WorkspaceFilesException)?.failure ?: WorkspaceFilesFailure.Unavailable) }
            }
        }
    }

    fun openFile(path: String) {
        previewJob?.cancel()
        val kind = workspaceFileKind(path)
        if (kind == WorkspaceFileKind.Unsupported || kind == WorkspaceFileKind.Svg) { _preview.value = FilePreviewState.Unsupported(path); return }
        _preview.value = FilePreviewState.Loading(path)
        previewJob = scope.launch {
            val next: FilePreviewState = try {
                if (kind == WorkspaceFileKind.Image) {
                    // Images go through the signed `media-file` download of the existing loader, never the text read.
                    val absolute = absolutePath(path)
                    val bitmap = images.load(RemoteFileReference(path = absolute, fileName = path.substringAfterLast('/')), environmentId, threadId)
                    if (bitmap != null) FilePreviewState.Image(path, bitmap) else FilePreviewState.Failed(path, WorkspaceFilesFailure.Unavailable)
                } else {
                    FilePreviewState.Text(path, kind, client.readWorkspaceFile(environmentId, cwd, path))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                FilePreviewState.Failed(path, (error as? WorkspaceFilesException)?.failure ?: WorkspaceFilesFailure.Unavailable)
            }
            if (isLive() && _preview.value?.path == path) _preview.value = next
        }
    }

    fun retryPreview() { _preview.value?.path?.let { openFile(it) } }

    fun closeFile() {
        previewJob?.cancel()
        _preview.value = null
    }

    /** The absolute host path of a workspace-relative [path]: the asset service resolves host paths only. */
    private fun absolutePath(path: String): String = cwd.trimEnd('/', '\\') + "/" + path
}
