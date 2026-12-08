package com.tajchert.trefoil.ui.pr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.DiffDocument
import com.tajchert.trefoil.core.model.DiffRow
import com.tajchert.trefoil.core.model.PrFilesViewed
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.TfChip
import com.tajchert.trefoil.ui.TrefoilType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/*
 * Viewed files of the PR Files tab. "Viewed" is server state (`pullRequests.filesViewed` / `setFilesViewed`, advertised as
 * `capabilities.viewedFiles`), so marks are never stored on the device (only the UI "Hide viewed" filter preference is saved locally):
 * an older server that does not advertise the capability never shows these controls. Paths are repository content: never log them.
 * A mark is sent once; a failure reverts the checkbox and shows a notice.
 */

internal const val PR_VIEWED_FALLBACK_ERROR = "Could not update the viewed mark."
internal const val PR_VIEWED_READ_ERROR = "Could not load which files you viewed."

/**
 * The viewed marks of one pull request: the host's [viewed] and [dismissed] (changed since viewed) sets plus the marks still being
 * sent ([pending], path to wanted state).
 */
internal data class PrViewedState(
    /** The detail reports `capabilities.viewedFiles`. */
    val supported: Boolean = false,
    val loaded: Boolean = false,
    val viewed: Set<String> = emptySet(),
    /** Files the host marked `"dismissed"` because new changes arrived after they were viewed; never treated as viewed. */
    val dismissed: Set<String> = emptySet(),
    val pending: Map<String, Boolean> = emptyMap(),
    val error: String? = null,
    /** The host listed only part of the viewed files. */
    val truncated: Boolean = false,
) {
    /** The mark the reader sees: a mark in flight counts as already applied. */
    fun isViewed(path: String): Boolean = pending[path] ?: (path in viewed)
    /** True when the host reported the file changed after it was viewed and no toggle is in flight for it. */
    fun isDismissed(path: String): Boolean = path !in pending && path in dismissed
    val shown: Set<String> get() = viewed.filterTo(HashSet()) { it !in pending } + pending.filterValues { it }.keys
    /** Controls are offered once the host answered; a failed first read leaves them off with a notice. */
    val available: Boolean get() = supported && loaded
}

/** Reads and writes the viewed marks of one pull request head. Created with the files loader; the screen cancels it when it leaves. */
internal class PrViewedLoader(
    private val scope: CoroutineScope,
    private val supported: Boolean,
    private val load: suspend () -> PrFilesViewed,
    private val set: suspend (path: String, viewed: Boolean) -> Unit,
) {
    var state by mutableStateOf(PrViewedState(supported = supported))
        private set
    private var readJob: Job? = null
    private val writeJobs = HashSet<Job>()
    private var cancelled = false
    private var eventSeq = 0L
    private val writtenSeqByPath = HashMap<String, Long>()
    private var needsReconcileAfterRead = false

    /** Reads the marks once; a failed read is repeated by [ensure] on the next call. */
    fun ensure() { if (!cancelled && supported && !state.loaded && readJob?.isActive != true) read() }

    /** Reads the marks again after a reconnect, since another client may have changed them; a failure keeps the marks shown. */
    fun refresh() { if (!cancelled && supported && state.loaded && readJob?.isActive != true) read(keepNotice = true) }

    fun cancel() {
        cancelled = true
        needsReconcileAfterRead = false
        readJob?.cancel()
        readJob = null
        writeJobs.toList().forEach { it.cancel() }
        writeJobs.clear()
    }

    private fun read(keepNotice: Boolean = false) {
        if (cancelled) return
        val seqAtStart = ++eventSeq
        lateinit var currentJob: Job
        currentJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val answer = load()
                mergeReadAnswer(answer, seqAtStart, keepNotice)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!keepNotice) state = state.copy(error = PR_VIEWED_READ_ERROR)
            } finally {
                if (readJob === currentJob) readJob = null
                if (!cancelled && needsReconcileAfterRead) {
                    needsReconcileAfterRead = false
                    read(keepNotice = true)
                }
            }
        }
        readJob = currentJob
        currentJob.start()
    }

    private fun mergeReadAnswer(answer: PrFilesViewed, seqAtStart: Long, keepNotice: Boolean) {
        val current = state
        val nextViewed = answer.viewed.toMutableSet()
        val nextDismissed = answer.dismissed.toMutableSet()
        val protectedPaths = current.pending.keys + writtenSeqByPath.filterValues { it > seqAtStart }.keys
        for (path in protectedPaths) {
            if (path in current.viewed) nextViewed += path else nextViewed -= path
            if (path in current.dismissed) nextDismissed += path else nextDismissed -= path
        }
        writtenSeqByPath.entries.removeAll { it.value <= seqAtStart }
        state = current.copy(
            loaded = true,
            viewed = nextViewed,
            dismissed = nextDismissed,
            truncated = answer.truncated,
            error = current.error.takeIf { keepNotice },
        )
    }

    /** Flips [path]. Sent once; a second tap on a path still in flight is dropped, never queued or resent. */
    fun toggle(path: String) {
        val current = state
        if (cancelled || !current.available || path in current.pending) return
        val wanted = !current.isViewed(path)
        state = current.copy(pending = current.pending + (path to wanted), error = null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                set(path, wanted)
                writtenSeqByPath[path] = ++eventSeq
                state = state.copy(
                    viewed = if (wanted) state.viewed + path else state.viewed - path,
                    dismissed = state.dismissed - path,
                    pending = state.pending - path,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(pending = state.pending - path, error = e.message?.takeIf { it.isNotBlank() } ?: PR_VIEWED_FALLBACK_ERROR)
                // The outcome may be unknown: reconcile with a read that starts after this failure, never resending.
                if (!cancelled) {
                    if (readJob?.isActive == true) needsReconcileAfterRead = true
                    else read(keepNotice = true)
                }
            }
        }
        writeJobs += job
        job.invokeOnCompletion { writeJobs -= job }
        job.start()
    }
}

/**
 * Whether the session may send viewed marks: the same rule as the session's pull request writes (a live connection whose
 * account can write source control), so the checkboxes never offer a write that the session would refuse.
 */
internal fun canMarkViewedFiles(client: ClientState): Boolean =
    client.connection == ConnectionStatus.Connected && client.pullRequestsSupported && client.canWrite && client.canWriteSourceControl

internal data class ViewedFileFilter(val viewedCount: Int, val hiddenPaths: Set<String>)

/**
 * Loaded files marked viewed, and the subset hidden when "Hide viewed" is on. Dismissed files (changed since viewed) and files
 * in [keptPaths] stay visible.
 */
internal fun filterViewedFilePaths(
    document: DiffDocument, viewed: PrViewedState, keptPaths: Set<String> = emptySet(),
): ViewedFileFilter {
    var count = 0
    val hidden = HashSet<String>()
    for (file in document.files) {
        if (viewed.isViewed(file.path)) {
            count++
            if (file.path !in keptPaths) hidden += file.path
        }
    }
    return ViewedFileFilter(viewedCount = count, hiddenPaths = hidden)
}

/** [document] without the files whose path is in [viewed]; file and row indexes are renumbered, row ids stay. */
internal fun hideViewedFiles(document: DiffDocument, viewed: Set<String>): DiffDocument {
    if (viewed.isEmpty() || document.files.none { it.path in viewed }) return document
    val remap = HashMap<Int, Int>()
    val kept = document.files.filter { it.path !in viewed }
    kept.forEachIndexed { position, file -> remap[file.index] = position }
    val rows = ArrayList<DiffRow>(document.rows.size)
    val first = IntArray(kept.size) { -1 }
    val end = IntArray(kept.size)
    for (row in document.rows) {
        if (row.fileIndex < 0) { rows += row; continue }
        val file = remap[row.fileIndex] ?: continue
        if (first[file] < 0) first[file] = rows.size
        rows += when (row) {
            is DiffRow.FileHeader -> row.copy(fileIndex = file)
            is DiffRow.Hunk -> row.copy(fileIndex = file)
            is DiffRow.Line -> row.copy(fileIndex = file)
            is DiffRow.Notice -> row.copy(fileIndex = file)
        }
        end[file] = rows.size
    }
    val files = kept.mapIndexed { position, file ->
        file.copy(index = position, firstRowIndex = first[position].coerceAtLeast(0), endRowIndex = end[position])
    }
    return document.copy(files = files, rows = rows)
}

/**
 * Header of the Files tab when the host keeps viewed marks: "N of M viewed", a "Hide viewed" switch, and a list to mark files
 * one by one (the diff viewer has no per-file control of its own). [moreFiles] is true while more pages of the diff are unread.
 */
@Composable
internal fun ViewedFilesBar(
    document: DiffDocument, viewed: PrViewedState, moreFiles: Boolean, live: Boolean, hideViewed: Boolean,
    onHideViewedChange: (Boolean) -> Unit, onToggle: (String) -> Unit, modifier: Modifier = Modifier,
    hiddenCount: Int = 0, initialListOpen: Boolean = false,
) {
    val c = Tf.colors
    var listOpen by rememberSaveable { mutableStateOf(initialListOpen) }
    val paths = document.files.map { it.path }
    val count = paths.count { viewed.isViewed(it) }
    val countText = "$count${if (viewed.truncated) "+" else ""} of ${paths.size}${if (moreFiles) "+" else ""} viewed"
    val summary = if (hideViewed && hiddenCount > 0) "$countText · $hiddenCount hidden" else countText
    Column(modifier.fillMaxWidth().background(c.s1)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                // A truncated host list may omit viewed files, so the count is a lower bound.
                summary, style = TrefoilType.meta, color = c.muted,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            TfChip("Hide viewed", onClick = { onHideViewedChange(!hideViewed) }, selected = hideViewed, dense = true)
            TfChip("Mark files", onClick = { listOpen = !listOpen }, selected = listOpen, dense = true)
        }
        if (viewed.error != null) Text(viewed.error, style = TrefoilType.meta, color = c.red, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        if (listOpen) Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            for (path in paths) {
                val checked = viewed.isViewed(path)
                val changed = viewed.isDismissed(path)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = checked, enabled = live && path !in viewed.pending, role = Role.Checkbox) { onToggle(path) }
                        .semantics {
                            stateDescription = when {
                                checked -> "Viewed"
                                changed -> "Changed since viewed"
                                else -> "Not viewed"
                            }
                        }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = live && path !in viewed.pending)
                    Text(path, style = TrefoilType.mono, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (changed) Text("Changed", style = TrefoilType.meta, color = c.amber, maxLines = 1)
                }
            }
        }
    }
}
