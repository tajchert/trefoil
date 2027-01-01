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
import com.tajchert.trefoil.core.model.pickWorkspaceBasenameMatch
import com.tajchert.trefoil.core.model.workspaceFileKind
import com.tajchert.trefoil.downloads.InlineImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** T3's own mobile search cap (`FilesScreen`): `projects.searchEntries` `limit`. */
internal const val FILES_SEARCH_LIMIT = 200

/** T3 `WORKSPACE_BASENAME_LOOKUP_LIMIT`. */
private const val BASENAME_LOOKUP_LIMIT = 25

/** Lookup failures that a read of the bare name would only hide: the connection or the access policy. */
private val LOOKUP_FATAL = setOf(WorkspaceFilesFailure.Offline, WorkspaceFilesFailure.Unanswered, WorkspaceFilesFailure.NotAllowed)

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
    WorkspaceFilesFailure.NotAllowed -> "This machine does not allow browsing its files."
}

/** At most this many directory reads run at once, so a refresh of many open folders stays under the rpc pending limit. */
internal const val FILES_MAX_CONCURRENT_LISTS = 4

/** A document can name many images; at most this many are downloaded at once. */
internal const val FILES_MAX_CONCURRENT_IMAGES = 3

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
    val cwd: String,
) {
    private val _tree = MutableStateFlow(FilesTreeState())
    val tree: StateFlow<FilesTreeState> = _tree.asStateFlow()
    private val _preview = MutableStateFlow<FilePreviewState?>(null)
    val preview: StateFlow<FilePreviewState?> = _preview.asStateFlow()

    private val loads = HashMap<String, Job>()
    private var searchJob: Job? = null
    private var previewJob: Job? = null
    /** The bare name of a chat link whose file is not looked up yet; a retry looks it up again. */
    private var linkedName: String? = null
    private var watchJob: Job? = null
    private var closed = false
    /** Folders a chat link opened, with the folders above them. Their parents' listings may leave them out (cut off, or ignored). */
    private val linked = mutableSetOf<String>()
    private val listPermits = Semaphore(FILES_MAX_CONCURRENT_LISTS)
    private val imagePermits = Semaphore(FILES_MAX_CONCURRENT_IMAGES)
    private val _revision = MutableStateFlow(0)
    /** Bumped by [refresh] and [retryPreview]; part of an image's identity, so a reloaded file is downloaded again. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** Whether the browser's machine and thread are still the selection and connected. Safe from any thread. */
    fun isLive(state: ClientState = client.state.value): Boolean =
        !closed && state.connection == ConnectionStatus.Connected && state.environment?.id == environmentId && state.selectedThreadId == threadId

    fun start() {
        if ("" !in _tree.value.directories) loadDirectory("")
        if (watchJob == null) {
            // A drop turns whatever is still loading into an Offline failure; coming back reloads exactly those.
            watchJob = scope.launch {
                client.state.map { isLive(it) }.distinctUntilChanged().collect { live -> if (live) resume() else goOffline() }
            }
        }
    }

    fun close() {
        closed = true
        watchJob?.cancel()
        loads.values.forEach { it.cancel() }
        loads.clear()
        searchJob?.cancel()
        previewJob?.cancel()
    }

    /** Reloads the root and every open directory (the refresh action); other directories' listings are dropped and read again when opened. */
    fun refresh() {
        _revision.value++
        val open = _tree.value.expanded
        _tree.update { it.copy(errors = emptyMap(), directories = it.directories.filterKeys { dir -> dir.isEmpty() || dir in open }) }
        loadDirectory("", force = true)
        open.forEach { loadDirectory(it, force = true) }
        _tree.value.query.takeIf { it.isNotBlank() }?.let { search(it) }
    }

    /** The connection dropped: in-flight reads can no longer be answered, so they stop showing progress and say Offline. */
    private fun goOffline() {
        loads.values.forEach { it.cancel() }
        loads.clear()
        searchJob?.cancel()
        previewJob?.cancel()
        _tree.update { tree ->
            val failed = tree.loading
            tree.copy(
                loading = emptySet(),
                errors = tree.errors + failed.associateWith { WorkspaceFilesFailure.Offline },
                expanded = tree.expanded - failed.filter { it.isNotEmpty() }.toSet(),
                searching = false,
                searchError = if (tree.searching) WorkspaceFilesFailure.Offline else tree.searchError,
            )
        }
        _preview.update { if (it is FilePreviewState.Loading) FilePreviewState.Failed(it.path, WorkspaceFilesFailure.Offline) else it }
    }

    /** The connection is back: reload what failed only because it was offline. */
    private fun resume() {
        val tree = _tree.value
        val offline = tree.errors.filterValues { it == WorkspaceFilesFailure.Offline }.keys
        _tree.update { it.copy(expanded = it.expanded + offline.filter { dir -> dir.isNotEmpty() }) }
        offline.forEach { loadDirectory(it, force = true) }
        if (tree.searchError == WorkspaceFilesFailure.Offline && tree.query.isNotBlank()) search(tree.query)
        (_preview.value as? FilePreviewState.Failed)?.takeIf { it.failure == WorkspaceFilesFailure.Offline }?.let { retryPreview() }
    }

    /** Drops [directory] and everything under it: it was deleted or moved, so it is no longer a place to show. */
    private fun forget(directory: String) {
        val under = { path: String -> path == directory || path.startsWith("$directory/") }
        loads.keys.filter(under).forEach { loads.remove(it)?.cancel() }
        _tree.update { tree ->
            tree.copy(
                directories = tree.directories.filterKeys { !under(it) },
                expanded = tree.expanded.filterNot(under).toSet(),
                loading = tree.loading.filterNot(under).toSet(),
                errors = tree.errors.filterKeys { !under(it) },
                truncated = tree.truncated.filterNot(under).toSet(),
            )
        }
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
            val result = runCatching { listPermits.withPermit { client.listWorkspaceEntries(environmentId, cwd, directory) } }
            if (closed) return@launch
            if (!isLive()) {
                result.exceptionOrNull()?.let { if (it is CancellationException && !isActive) throw it }
                failDirectory(directory, WorkspaceFilesFailure.Offline)
                return@launch
            }
            result.onSuccess { listing ->
                val entries = withLinked(directory, listing.entries)
                val folders = entries.filter { it.isDirectory }.map { it.path }.toSet()
                // A folder that is open under this one but no longer in its listing was deleted.
                _tree.value.expanded.filter { dir -> dir.isNotEmpty() && dir.substringBeforeLast('/', "") == directory && dir !in folders }.forEach { forget(it) }
                _tree.update {
                    it.copy(
                        directories = it.directories + (directory to entries),
                        loading = it.loading - directory,
                        truncated = if (listing.truncated) it.truncated + directory else it.truncated - directory,
                    )
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                val failure = (error as? WorkspaceFilesException)?.failure ?: WorkspaceFilesFailure.Unavailable
                failDirectory(directory, failure)
            }
        }
    }

    /** A directory that could not open closes again, so it can be tapped to try again. */
    private fun failDirectory(directory: String, failure: WorkspaceFilesFailure) {
        // A linked folder that is gone is no longer added back into its parent's listing.
        if (failure == WorkspaceFilesFailure.Missing || failure == WorkspaceFilesFailure.NotAFile) linked -= directory
        _tree.update { it.copy(loading = it.loading - directory, errors = it.errors + (directory to failure), expanded = if (directory.isEmpty()) it.expanded else it.expanded - directory) }
    }

    /** [entries] of [directory], with the [linked] folders directly under it that the listing left out. */
    private fun withLinked(directory: String, entries: List<WorkspaceEntry>): List<WorkspaceEntry> =
        entries + linked.filter { path -> path.substringBeforeLast('/', "") == directory && entries.none { it.path == path } }.map { WorkspaceEntry(it, true) }

    /** Live workspace search (`projects.searchEntries`, limit [FILES_SEARCH_LIMIT]); a blank [query] returns to the tree. */
    fun search(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        _tree.update { it.copy(query = query, results = if (trimmed.isEmpty()) null else it.results, searching = trimmed.isNotEmpty(), searchError = null, resultsTruncated = if (trimmed.isEmpty()) false else it.resultsTruncated) }
        if (trimmed.isEmpty()) return
        searchJob = scope.launch {
            val result = runCatching { client.searchWorkspaceEntries(environmentId, cwd, trimmed, FILES_SEARCH_LIMIT) }
            if (closed || _tree.value.query.trim() != trimmed) return@launch
            if (!isLive()) {
                _tree.update { it.copy(searching = false, searchError = WorkspaceFilesFailure.Offline) }
                return@launch
            }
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
        linkedName = null
        val kind = workspaceFileKind(path)
        if (kind == WorkspaceFileKind.Unsupported || kind == WorkspaceFileKind.Svg) { _preview.value = FilePreviewState.Unsupported(path); return }
        _preview.value = FilePreviewState.Loading(path)
        previewJob = scope.launch {
            val next: FilePreviewState = try {
                if (kind == WorkspaceFileKind.Image) {
                    // Images go through the signed `workspace-file` download of the existing loader (upstream's kind for a workspace file), never the text read.
                    val bitmap = loadImage(path)
                    if (bitmap != null) FilePreviewState.Image(path, bitmap) else FilePreviewState.Failed(path, WorkspaceFilesFailure.Unavailable)
                } else {
                    FilePreviewState.Text(path, kind, client.readWorkspaceFile(environmentId, cwd, path))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val failure = (error as? WorkspaceFilesException)?.failure ?: WorkspaceFilesFailure.Unavailable
                // A link does not say whether it names a folder; the server's refusal to read it does (T3 `path_not_file`).
                if (failure == WorkspaceFilesFailure.NotAFile && showFolder(path)) return@launch
                FilePreviewState.Failed(path, failure)
            }
            if (closed || _preview.value?.path != path) return@launch
            _preview.value = if (isLive()) next else FilePreviewState.Failed(path, WorkspaceFilesFailure.Offline)
        }
    }

    /** Leaves the preview for the tree, opened down to [directory]; false when it cannot be listed either. */
    private suspend fun showFolder(directory: String): Boolean {
        val listing = try {
            listPermits.withPermit { client.listWorkspaceEntries(environmentId, cwd, directory) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (closed || !isLive() || _preview.value?.path != directory) return false
        val above = generateSequence(directory.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.toList()
        search("")
        linked += above + directory
        _tree.update {
            it.copy(
                directories = (it.directories + (directory to listing.entries)).mapValues { (parent, entries) -> withLinked(parent, entries) },
                expanded = it.expanded + above + directory,
                errors = it.errors - directory,
                truncated = if (listing.truncated) it.truncated + directory else it.truncated - directory,
            )
        }
        above.asReversed().forEach { loadDirectory(it) }
        _preview.value = null
        return true
    }

    /** Opens the file a chat link names; a bare name (`user.ts`) may sit anywhere in the tree (T3's basename lookup). */
    fun openLinked(path: String) {
        if ('/' in path) return openFile(path)
        previewJob?.cancel()
        linkedName = path
        if (!isLive()) { _preview.value = FilePreviewState.Failed(path, WorkspaceFilesFailure.Offline); return }
        _preview.value = FilePreviewState.Loading(path)
        previewJob = scope.launch {
            val found = runCatching { client.searchWorkspaceEntries(environmentId, cwd, path, BASENAME_LOOKUP_LIMIT).entries }
            val error = found.exceptionOrNull()
            if (error is CancellationException) throw error
            if (closed || _preview.value?.path != path) return@launch
            val failure = if (!isLive()) WorkspaceFilesFailure.Offline
                else (error as? WorkspaceFilesException)?.failure?.takeIf { it in LOOKUP_FATAL }
            if (failure != null) _preview.value = FilePreviewState.Failed(path, failure)
            // Any other failed search: the name is opened as written, and that read reports what is wrong.
            else openFile(pickWorkspaceBasenameMatch(path, found.getOrDefault(emptyList())) ?: path)
        }
    }

    fun retryPreview() {
        val path = _preview.value?.path ?: return
        _revision.value++
        if (path == linkedName) openLinked(path) else openFile(path)
    }

    fun closeFile() {
        previewJob?.cancel()
        _preview.value = null
    }

    fun cachedImage(path: String): Bitmap? = images.cached(imageReference(path), environmentId, threadId)

    /** A workspace image, through the signed `workspace-file` download of the existing loader; null when it cannot be read. */
    suspend fun loadImage(path: String): Bitmap? =
        cachedImage(path) ?: imagePermits.withPermit { images.load(imageReference(path), environmentId, threadId) }

    private fun imageReference(path: String) =
        RemoteFileReference(path = absolutePath(path), fileName = path.substringAfterLast('/'), revision = _revision.value.toString(), workspaceFile = true)

    /** The absolute host path of a workspace-relative [path]: the asset service resolves host paths only. */
    private fun absolutePath(path: String): String = cwd.trimEnd('/', '\\') + "/" + path
}
