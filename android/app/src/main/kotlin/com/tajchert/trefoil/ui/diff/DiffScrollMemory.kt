package com.tajchert.trefoil.ui.diff

import com.tajchert.trefoil.core.model.DiffDocument

/*
 * Where a turn's diff was left, so the Changes screen reopens there. The place is a file path and a row inside that file, so it holds
 * when hiding test files or a reload moves the rows. Paths are conversation content: memory only, never logged.
 */

/** [row] counts from the file's header; [COLLAPSED_ROW] is the "Show N lines" row. [offset] is the pixel scroll into that row. */
internal data class DiffAnchor(val path: String, val row: Int, val offset: Int)

private const val COLLAPSED_ROW = -1

internal class DiffScrollSlot(var anchor: DiffAnchor? = null)

private const val MAX_SCROLL_SLOTS = 32

/**
 * One [DiffScrollSlot] per environment, thread and turn, for the last [MAX_SCROLL_SLOTS] used. Held by the ViewModel; used from the
 * main thread only.
 */
class ChangesScrollMemory {
    private val slots = object : LinkedHashMap<Triple<String?, String?, Int>, DiffScrollSlot>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<String?, String?, Int>, DiffScrollSlot>?) =
            size > MAX_SCROLL_SLOTS
    }

    internal fun slot(environmentId: String?, threadId: String?, turnCount: Int): DiffScrollSlot =
        slots.getOrPut(Triple(environmentId, threadId, turnCount)) { DiffScrollSlot() }

    /** Drops a forgotten machine's places. */
    internal fun forget(environmentId: String) {
        slots.keys.removeAll { it.first == environmentId }
    }
}

/** The anchor of the viewer's list item [itemIndex]; null above the first file and below the last one. */
internal fun DiffDocument.anchorAt(itemIndex: Int, offset: Int, isCollapsed: (Int) -> Boolean): DiffAnchor? {
    val visible = buildVisibleDiffRows(this, isCollapsed)
    val at = itemIndex - diffBannerCount(this)
    if (at !in 0 until visible.size) return null
    val row = visible.row(at)
    val file = fileByIndex(row?.fileIndex ?: visible.collapsedFileIndex(at)) ?: return null
    val inFile = if (row == null) COLLAPSED_ROW else visible.rowIndex(at) - file.firstRowIndex
    return DiffAnchor(file.path, inFile, offset)
}

/** The list item index and pixel offset of [anchor] in this document; null when its file is not listed. */
internal fun DiffDocument.positionOf(anchor: DiffAnchor, isCollapsed: (Int) -> Boolean): Pair<Int, Int>? {
    val file = files.firstOrNull { it.path == anchor.path } ?: return null
    val visible = buildVisibleDiffRows(this, isCollapsed)
    val header = visible.indexOfRow(file.firstRowIndex)
    if (header < 0) return null
    val banner = diffBannerCount(this)
    if (anchor.row == COLLAPSED_ROW && isCollapsed(file.index)) return header + 1 + banner to anchor.offset
    val row = visible.indexOfRow((file.firstRowIndex + anchor.row).coerceAtMost(file.endRowIndex - 1))
    return if (anchor.row < 0 || row < 0) header + banner to 0 else row + banner to anchor.offset
}
