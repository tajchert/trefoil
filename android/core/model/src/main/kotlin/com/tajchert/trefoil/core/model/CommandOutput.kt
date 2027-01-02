/* Command output tail adapted from T3 Code's shared terminalOutput.ts and client-runtime commandOutput.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/**
 * The command whose live output a row shows: [itemId] of [threadId] (the item's source thread), shown in the
 * conversation of [viewedThreadId]. The output is read only while that conversation is the open one of [environmentId].
 */
data class CommandOutputTarget(val environmentId: String, val viewedThreadId: String, val threadId: String, val itemId: String)

/** One `orchestration.subscribeCommandOutput` frame. [outputTruncated]: `savedOutputPath` was sent, null included. */
data class CommandOutputFrame(
    val replace: Boolean, val text: String, val truncated: Boolean = false, val running: Boolean = true,
    val outputTruncated: Boolean = false, val savedOutputPath: String? = null,
)

/**
 * The live output of a command as plain text, in memory only and never logged. [tailCut]: earlier output was dropped to
 * bound the tail. [outputTruncated] and [savedOutputPath]: as on [ToolActivity], known once the command ended.
 */
data class CommandOutput(
    val text: String = "", val tailCut: Boolean = false, val running: Boolean = true,
    val outputTruncated: Boolean = false, val savedOutputPath: String? = null,
)

/** Characters of live output a row keeps. T3 keeps 64k; a phone lays the whole tail out again on every frame. */
const val COMMAND_OUTPUT_TAIL_CHARS = 16 * 1024

/**
 * Folds the frames of one subscription: `replace` starts over, `append` extends. Lines that redraw in place (`\r`, `\b`,
 * cursor moves, erases) keep their last state and every other escape is dropped, also when it spans frames. Like T3,
 * this is not a terminal: moves between rows are dropped. Colours are dropped too.
 */
class CommandOutputTail(private val maxChars: Int = COMMAND_OUTPUT_TAIL_CHARS) {
    private var text = ""
    /** The cursor's place in the last line, if not its end, and any unfinished escape. */
    private var pending = ""
    private var tailCut = false

    fun apply(frame: CommandOutputFrame): CommandOutput {
        if (frame.replace) { text = ""; pending = ""; tailCut = false }
        val chunk = if (frame.replace && frame.running) frame.text.replaceFirst(LEGACY_SCROLL_PADDING, "\n") else frame.text
        // Only the last line can still change.
        val settled = text.lastIndexOf('\n') + 1
        val (folded, rest) = fold(text.substring(settled), pending, chunk)
        val full = text.substring(0, settled) + folded
        text = keepTail(full, maxChars)
        pending = rest
        tailCut = tailCut || frame.truncated || text.length < full.length
        return CommandOutput(text, tailCut, frame.running, frame.outputTruncated, frame.savedOutputPath)
    }
}

private const val ESC = "\u001b"
/** Servers through 0.1.17 scrolled history out of a 64-row screen with 63 blank rows and erased them; one newline stays. */
private val LEGACY_SCROLL_PADDING = "\n".repeat(64) + "$ESC[2J"
private const val TAB_WIDTH = 8
/** Pending on a redrawn line whose cursor is at its end. Erasing there changes nothing, but keeps later tabs moving the cursor. */
private const val REDRAWN = "$ESC[K"
private const val STRING_OPENERS = "\\]PX\\^_"

/**
 * A new line or escape ends a control string (OSC, DCS, SOS, PM, APC) that never terminates, and any character outside
 * its grammar ends an escape, so broken output cannot hide what follows. At the end of a frame a control string keeps
 * only its opener, and an overlong escape is dropped.
 */
private val controls = Regex(listOf(
    "${ESC}P[^$ESC]*$ESC\\\\",
    "$ESC[$STRING_OPENERS][^\\u0007$ESC\\n]*(?:\\u0007|$ESC\\\\|(?=\\n|$ESC[^\\\\]))",
    "($ESC[$STRING_OPENERS])[^\\u0007$ESC\\n]*($ESC?)\\z",
    "$ESC\\[[ -?]*(?:[@-~]|(?=[^ -~]))",
    "$ESC(?:[ -/]+[0-~]|[0-OQ-WYZ\\\\`-~]|[ -/]*(?=[^ -~]))",
    "$ESC\\[?[ -?]{65,}\\z",
    "[\\x00-\\x07\\x0b\\x0c\\x0e-\\x1a\\x1c-\\x1f\\x7f]",
).joinToString("|"))
private val keptControl = Regex("$ESC\\[\\d*[CDGK]")
private val lineToken = Regex("$ESC\\[(\\d*)([CDGK])|[\\r\\u0008\\t]|[^\\r\\u0008\\t$ESC]+")
private val unfinishedEscape = Regex("$ESC(?:\\[[ -?]*|[ -/]*|[$STRING_OPENERS]$ESC?)\\z")
/** How far past a line's end a cursor escape can move. */
private const val MAX_COLUMN = 256

/** The open [line] and [chunk] as plain lines, and what the next frame continues from. */
private fun fold(line: String, pending: String, chunk: String): Pair<String, String> {
    // Only a tab needs to know the line was redrawn, so other chunks do not fold the line again.
    val redrawn = pending.startsWith(REDRAWN) && '\t' !in chunk
    val raw = line + (if (redrawn) pending.removePrefix(REDRAWN) else pending) + chunk
    val controlled = controls.replace(raw) { match ->
        val opener = match.groups[1]?.value
        when {
            opener != null -> opener + match.groups[2]?.value.orEmpty()
            keptControl.matches(match.value) -> match.value
            match.value == "$ESC[J" || match.value == "$ESC[0J" -> "$ESC[K"
            else -> ""
        }
    }
    val end = unfinishedEscape.find(controlled)?.range?.first ?: controlled.length
    val lines = controlled.substring(0, end).split('\n')
    val settled = lines.dropLast(1).joinToString("") { foldLine(it).first + "\n" }
    val (last, cursor) = foldLine(lines.last())
    val carried = when {
        lines.last().endsWith('\r') -> "\r"
        redrawn && lines.size == 1 && cursor.isEmpty() -> REDRAWN
        else -> cursor
    }
    return settled + last to carried + controlled.substring(end)
}

/** Runs one line's cursor moves and erases, so later characters overwrite earlier ones; with the cursor if it did. */
private fun foldLine(raw: String): Pair<String, String> {
    // Trailing returns may be part of a split CRLF. Only a later write makes them a redraw.
    val line = raw.trimEnd('\r')
    if (line.none { it == '\r' || it == '\b' || it == '\u001b' }) return line to ""
    val cells = ArrayList<String>()
    var column = 0
    fun erase(from: Int) { while (cells.size > from) cells.removeAt(cells.lastIndex) }
    fun padTo(width: Int) { while (cells.size < width) cells += " " }
    for (match in lineToken.findAll(line)) {
        val param = match.groups[1]?.value.orEmpty()
        val count = if (param.isEmpty()) 1 else (param.toIntOrNull() ?: Int.MAX_VALUE / 2).coerceIn(1, Int.MAX_VALUE / 2)
        when (match.groups[2]?.value) {
            // As a number: "01" and "00" are 1 and 0.
            "K" -> when (if (param.isEmpty()) 0 else param.toIntOrNull()) {
                1 -> for (index in 0..minOf(column, cells.lastIndex)) cells[index] = " "
                0 -> erase(column)
                else -> erase(0)
            }
            "G" -> column = minOf(count - 1, maxOf(cells.size, MAX_COLUMN))
            "C" -> column = minOf(column + count, maxOf(cells.size, MAX_COLUMN))
            "D" -> column = maxOf(0, column - count)
            else -> when (match.value) {
                "\r" -> column = 0
                "\b" -> column = maxOf(0, column - 1)
                "\t" -> {
                    column += TAB_WIDTH - column % TAB_WIDTH
                    // Blanks written past the line's end keep the cursor on text, so the next chunk can find it.
                    padTo(column)
                }
                else -> {
                    padTo(column)
                    var index = 0
                    while (index < match.value.length) {
                        val next = match.value.offsetByCodePoints(index, 1)
                        val character = match.value.substring(index, next)
                        if (column < cells.size) cells[column] = character else cells += character
                        column++
                        index = next
                    }
                }
            }
        }
    }
    val offset = column - cells.size
    val cursor = when {
        offset == 0 -> REDRAWN
        column == 0 -> "\r"
        offset < 0 -> "$ESC[${-offset}D"
        else -> "$ESC[${offset}C"
    }
    return cells.joinToString("") to cursor
}

/** The end of [text], starting on a fresh line when one is near the cut. */
private fun keepTail(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    val start = text.length - maxChars
    val newline = text.indexOf('\n', start - 1)
    if (newline != -1 && newline - start < maxChars / 4) return text.substring(newline + 1)
    return text.substring(if (text[start].isLowSurrogate()) start + 1 else start)
}
