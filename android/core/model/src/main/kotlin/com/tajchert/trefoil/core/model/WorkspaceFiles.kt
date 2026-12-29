/* Workspace file shapes and ordering adapted from T3 Code `packages/contracts/src/project.ts` and mobile
 * `features/files/fileTree.logic.ts` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/** One `projects.listEntries` / `projects.searchEntries` row: [path] is relative to the workspace root, `/`-separated. */
data class WorkspaceEntry(val path: String, val isDirectory: Boolean, val ignored: Boolean = false) {
    val name: String get() = path.substringAfterLast('/')
    val parent: String get() = path.substringBeforeLast('/', "")
}

/** A listing or search result; [truncated] means the server capped it (T3's own limit). */
data class WorkspaceListing(val entries: List<WorkspaceEntry>, val truncated: Boolean)

/** `projects.readFile` success. [truncated] means [contents] is only the first part of the file. */
data class WorkspaceFileContent(
    val relativePath: String,
    val contents: String,
    val byteLength: Long,
    val truncated: Boolean,
    val readOnly: Boolean,
) {
    override fun toString() = "WorkspaceFileContent(content=***)"
}

enum class WorkspaceFilesFailure {
    /** The path leaves the workspace root (`workspace_path_outside_root`, `resolved_path_outside_root`). */
    OutsideWorkspace,
    /** The path is a directory or missing as a file (`path_not_file`). */
    NotAFile,
    /** The server refused to show a binary file as text (`binary_file`). */
    Binary,
    /** The workspace root or file is gone. */
    Missing,
    /** The server could not do it (typed `operation_failed` or any other typed failure). */
    Unavailable,
    /** Not connected to that machine (or the connection changed); nothing was sent. */
    Offline,
    /** The request was sent but not answered; a read is safe to repeat. */
    Unanswered,
    /** The server's access policy refuses file browsing for this client (`EnvironmentAuthorizationError`); retrying cannot help. */
    NotAllowed,
}

/** A scoped workspace-file failure: it never fails the session, and carries no path or content. */
class WorkspaceFilesException(val failure: WorkspaceFilesFailure, message: String) : Exception(message)

/** Same rule as T3's `fileTree.logic.ts`: folders before files, then natural order (digits compare as numbers, case-blind). */
val WorkspaceEntryOrder: Comparator<WorkspaceEntry> = Comparator { a, b ->
    when {
        a.isDirectory != b.isDirectory -> if (a.isDirectory) -1 else 1
        else -> {
            val natural = naturalCompare(a.name, b.name)
            if (natural != 0) natural else a.name.compareTo(b.name)
        }
    }
}

private fun naturalCompare(left: String, right: String): Int {
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val a = left[i]
        val b = right[j]
        if (a.isDigit() && b.isDigit()) {
            var ie = i
            while (ie < left.length && left[ie].isDigit()) ie++
            var je = j
            while (je < right.length && right[je].isDigit()) je++
            val x = left.substring(i, ie).trimStart('0')
            val y = right.substring(j, je).trimStart('0')
            if (x.length != y.length) return x.length.compareTo(y.length)
            val cmp = x.compareTo(y)
            if (cmp != 0) return cmp
            i = ie
            j = je
        } else {
            val cmp = a.lowercaseChar().compareTo(b.lowercaseChar())
            if (cmp != 0) return cmp
            i++
            j++
        }
    }
    return (left.length - i).compareTo(right.length - j)
}

/** One visible row of the expandable tree. */
data class WorkspaceTreeRow(val entry: WorkspaceEntry, val depth: Int, val expanded: Boolean, val loading: Boolean)

/**
 * Flattens the lazily loaded directory listings into visible rows: [directories] maps a directory path ("" is the root)
 * to its direct children, [expanded] holds the open directories, [loading] the ones still being read.
 */
fun flattenWorkspaceTree(directories: Map<String, List<WorkspaceEntry>>, expanded: Set<String>, loading: Set<String> = emptySet()): List<WorkspaceTreeRow> {
    val rows = mutableListOf<WorkspaceTreeRow>()
    fun visit(directory: String, depth: Int, ancestors: Set<String>) {
        val children = directories[directory] ?: return
        for (entry in children.sortedWith(WorkspaceEntryOrder)) {
            val open = entry.isDirectory && entry.path in expanded && entry.path !in ancestors
            rows += WorkspaceTreeRow(entry, depth, open, entry.isDirectory && entry.path in loading)
            if (open) visit(entry.path, depth + 1, ancestors + entry.path)
        }
    }
    visit("", 0, setOf(""))
    return rows
}

/** How the preview shows a file, chosen from its name (T3 `FileScreen` view kinds this client can render). */
enum class WorkspaceFileKind { Markdown, Html, Image, Svg, Text, Unsupported }

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "heic")
private val UNSUPPORTED_EXTENSIONS = setOf("zip", "pdf", "m4b", "m4r", "mp4", "mov", "webm", "mp3", "wav", "m4a", "epub", "gz", "tar", "7z", "jar", "apk", "so", "bin", "class", "ico", "woff", "woff2", "ttf", "otf")

fun workspaceFileKind(path: String): WorkspaceFileKind {
    val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    return when {
        extension in setOf("md", "markdown", "mdx") -> WorkspaceFileKind.Markdown
        extension in setOf("html", "htm") -> WorkspaceFileKind.Html
        extension == "svg" -> WorkspaceFileKind.Svg
        extension in IMAGE_EXTENSIONS -> WorkspaceFileKind.Image
        extension in UNSUPPORTED_EXTENSIONS -> WorkspaceFileKind.Unsupported
        else -> WorkspaceFileKind.Text
    }
}

/**
 * The `@"path"` mention the draft gets for [relativePath] (T3 `composerInlineTokens` `MENTION_TOKEN_REGEX`). Always the
 * quoted form with `\` escapes: the unquoted form is not a mention upstream when it looks like a scoped package
 * (`@scope/name`, which `@src/main/foo.kt` resembles) or ends in `.,!?;:)`, which upstream strips. Null for an empty path or one with
 * control characters.
 */
fun workspaceFileMention(relativePath: String): String? {
    val path = relativePath.trim().removePrefix("./")
    if (path.isEmpty() || path.any { it.isISOControl() }) return null
    return "@\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
