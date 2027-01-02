/* Work-log presentation adapted from T3 Code's client-runtime work-log (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ProviderRetry
import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.core.model.ToolActivity
import com.tajchert.trefoil.core.model.nonEmptyStructuredContent
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Pure presentation contract for the thread work log. The Compose layer (ConversationParts.kt) only
 * consumes these; grouping and folding live in ConversationTimeline.kt.
 *
 * Trefoil's `ToolActivity.kind` is the T3 turn item `type` (core/session PresentationProjection.toolActivities):
 * `command_execution`, `file_change`, `file_search`, `web_search`, `dynamic_tool`, `reasoning`, `subagent`, `error`, ...
 * Claude's Read/Grep/Glob/LS arrive as `dynamic_tool`; the server titles Read calls `Read <path>` and searches
 * `Searched …`. `title` is the item title, falling back to the raw tool name (e.g. `mcp__t3-code__html_preview`),
 * so T3 MCP tools are recognised from the title. `file_read`/`read` kinds are accepted for older fixtures.
 */

/** Glyph for a work row; mapped to an icon by the UI. Mirrors T3 `toolGroupSummaryIconName`/`workEntryIconName`. */
internal enum class WorkIcon { Read, Edit, Command, CodeSearch, WebSearch, Browser, Device, Agent, Html, Other, Mixed, Reasoning, Error }

/** Header for a multi-entry tool group ("Ran 1 command and read 2 files"). [hasFailure] is for accessibility only. */
internal data class WorkGroupSummary(val label: String, val icon: WorkIcon, val hasFailure: Boolean)

/**
 * T3 `workEntryDisplayIndicatesToolFailure`: error items, failed/declined status, failure text, a failed T3 tool result,
 * then for commands the exit code (which outranks output text), outputIndicatesFailure and the output text heuristic.
 * Cancelled/interrupted/stopped are not failures, nor is a provider retry before it gives up. Reasoning prose is never scanned.
 */
internal val ToolActivity.displayFailure: Boolean get() {
    if (severeFailure || status in failedStatuses) return true
    if (providerRetry != null) return false
    if (kind == "reasoning" || kind in nonToolKinds) return false
    if (!failure.isNullOrBlank()) return true
    if (t3Tool != null && t3ResultIndicatesFailure(output)) return true
    if (kind == "command_execution") {
        exitCode?.let { return it != 0 }
        outputIndicatesFailure?.let { return it }
        return output?.let { toolOutputIndicatesFailure(it.take(maxScannedOutput)) } == true
    }
    return outputIndicatesFailure == true || output?.let { toolOutputIndicatesFailure(it.take(maxScannedOutput)) } == true
}

/** Provider error items (kind `error`) render prominently (destructive colour), a retried one only once it failed; everything else stays subtle. */
internal val ToolActivity.severeFailure: Boolean get() = kind == "error" && (providerRetry == null || status == "failed")

/** T3 `providerErrorPresentation` label of a retried provider error. */
private fun providerRetryLabel(retry: ProviderRetry, status: String): String {
    val progress = if (retry.maxAttempts == null) "${retry.attempt}" else "${retry.attempt}/${retry.maxAttempts}"
    val retries = "$progress ${if (retry.attempt == 1) "retry" else "retries"}"
    return when (status) {
        "running" -> "Retrying provider ($progress)"
        "completed" -> "Provider recovered ($retries)"
        "failed" -> "${if (retry.usageLimit) "Usage limit reached" else "Provider error"} after $retries"
        else -> "Provider retry stopped ($progress)"
    }
}

/** The failure message, and while a provider retry waits, for how long (T3 `providerErrorPresentation` detail). */
internal val ToolActivity.failureText: String? get() {
    val delay = providerRetry?.delayMillis?.takeIf { status == "running" && it > 0 } ?: return failure
    val wait = if (delay < 1_000) "${delay}ms" else BigDecimal(delay).movePointLeft(3).setScale(1, RoundingMode.HALF_UP).toPlainString().removeSuffix(".0") + "s"
    return listOfNotNull(failure?.takeIf { it.isNotBlank() }, "Waiting $wait before retry.").joinToString(" ")
}

/**
 * Activities shown inside a group: reasoning only with non-blank text (or omitted output the user can load). Everything else stays
 * visible, including running entries outside the live run (their outcome is unknown and must remain inspectable).
 */
internal fun ToolActivity.visibleInGroup(): Boolean =
    if (kind == "reasoning") reasoningText.isNotBlank() || outputOmitted || detailsOmitted else true

/** Reasoning body text (output, falling back to detail). */
internal val ToolActivity.reasoningText: String get() = output?.takeIf { it.isNotBlank() } ?: detail

/**
 * Port of T3 `summarizeToolGroup`: reasoning is dropped (reasoning-only groups give "Thought" / "Thought (×N)"), the rest is
 * bucketed by action in first-seen order, up to three buckets are all named, otherwise the top two (commands/edits first, generic tools last) and the
 * remainder becomes "Performed N other actions", and labels join as a sentence. Icon follows T3 `toolGroupSummaryKind`.
 */
internal fun summarizeWorkGroup(activities: List<ToolActivity>): WorkGroupSummary {
    val tools = activities.filter { it.kind != "reasoning" }
    if (activities.isNotEmpty() && tools.isEmpty())
        return WorkGroupSummary(if (activities.size == 1) "Thought" else "Thought (×${activities.size})", WorkIcon.Reasoning, false)
    val buckets = LinkedHashMap<WorkAction, MutableList<ToolActivity>>()
    tools.forEach { buckets.getOrPut(it.workAction) { mutableListOf() } += it }
    val summaries = buckets.entries.mapIndexed { index, (action, entries) -> Triple(index, action, entries) }
    // Three kinds are all named; with more, the top two are and the rest are counted as other actions.
    val selected = if (summaries.size <= 3) summaries
        else summaries.sortedWith(compareBy({ it.second.priority }, { it.first })).take(2).sortedBy { it.first }
    val labels = selected.map { (_, action, entries) -> groupActionLabel(action, entries) }.toMutableList()
    val remaining = tools.size - selected.sumOf { it.third.size }
    if (remaining > 0) labels += "Performed $remaining other ${if (remaining == 1) "action" else "actions"}"
    val sentence = labels.mapIndexed { index, label -> if (index == 0) label else label.replaceFirstChar { it.lowercaseChar() } }
    val summary = if (sentence.size < 3) sentence.joinToString(" and ") else sentence.dropLast(1).joinToString(", ") + ", and " + sentence.last()
    val actions = buckets.keys
    val icon = when {
        actions.size != 1 -> WorkIcon.Mixed
        actions.first() == WorkAction.Other -> if (tools.all { it.kind == "subagent" }) WorkIcon.Agent else WorkIcon.Other
        else -> actions.first().icon
    }
    return WorkGroupSummary(summary, icon, tools.any { it.displayFailure })
}

/** A command that exits with an error still ran, so only a declined one, or one marked as never executed, did not happen. */
private fun ToolActivity.didNotHappen(action: WorkAction): Boolean = when (lifecycle) {
    Lifecycle.Declined -> true
    // Claude reports a declined call as failed and marks it with why it never ran.
    Lifecycle.Failed -> action == WorkAction.Edit || toolNonExecutionKind != null
    // Stopped while it still waited for approval, so it never ran.
    Lifecycle.Stopped -> toolNonExecutionKind == "awaiting-approval"
    else -> false
}

/** [actionLabel], but edits and commands count only what happened; when nothing did, the group says it was tried. */
private fun groupActionLabel(action: WorkAction, entries: List<ToolActivity>): String {
    if (action != WorkAction.Edit && action != WorkAction.Command) return actionLabel(action, entries)
    val happened = entries.filterNot { it.didNotHappen(action) }
    if (happened.isNotEmpty()) return actionLabel(action, happened)
    val (done, tried) = if (action == WorkAction.Edit) "Changed " to "Tried to change " else "Ran " to "Tried to run "
    return tried + actionLabel(action, entries).removePrefix(done)
}

/** Label for a group holding exactly one visible activity (no header): T3 `singleToolCallLabel`, with edits summarised ("Changed 1 file"). */
internal fun singleWorkLabel(activity: ToolActivity): String {
    if (activity.kind == "system_notice") return activity.noticeMessage
    if (activity.kind == "reasoning") return thoughtPreview(activity.reasoningText).ifBlank { "Thought" }
    if (activity.workAction == WorkAction.Edit) return summarizeWorkGroup(listOf(activity)).label
    t3ToolDisplayName(activity, activity.lifecycle)?.let { return it }
    if (activity.kind == "web_search") return activity.meaningfulTitle?.let(::boundedLabel) ?: "Web search"
    return workEntryLabel(activity)
}

/** Label for one row inside an expanded group (T3 `workEntryDisplayLabel`): command description or derived label, "Read <path>", file path, search, thought preview, tool title. */
internal fun workEntryLabel(activity: ToolActivity): String {
    if (activity.kind == "system_notice") return activity.noticeMessage
    if (activity.kind == "reasoning") return thoughtPreview(activity.reasoningText).ifBlank { "Thought" }
    activity.providerRetry?.let { return providerRetryLabel(it, activity.status) }
    t3ToolDisplayName(activity, activity.lifecycle)?.let { return it }
    val command = activity.input?.takeIf { activity.kind == "command_execution" && it.isNotBlank() }
    if (command != null) return activity.commandDescription ?: when (activity.lifecycle) {
        // It did not run, or not to the end, so it must not read "Ran …".
        Lifecycle.Declined -> commandStatusLabel("Declined", command)
        Lifecycle.Stopped -> commandStatusLabel("Stopped", command)
        else -> activity.derivedCommandLabel?.text ?: commandDisplayText(command)
    }
    val action = activity.workAction
    if (action == WorkAction.CodeSearch || action == WorkAction.WebSearch) searchLabel(activity)?.let { return it }
    if (action == WorkAction.Read) return activity.readPath?.let { "Read $it" } ?: "Read file"
    if (activity.kind == "file_change") activity.fileName?.takeIf { it.isNotBlank() }?.let { return it }
    activity.meaningfulTitle?.let { title -> return normalizeCompactToolLabel(title).replaceFirstChar { it.uppercaseChar() } }
    return when (activity.kind) {
        "command_execution" -> "Command"
        "file_change" -> "File change"
        "file_search" -> "Searched files"
        "web_search" -> "Web search"
        else -> normalizeCompactToolLabel(activity.title).replaceFirstChar { it.uppercaseChar() }
    }
}

/** T3 labels a `system_notice` row with its message (`session-logic` `label: item.message`), falling back to the title. */
internal val ToolActivity.noticeMessage: String get() = detail.trim().ifBlank { title }

/** T3 shows every `system_notice` except `level: "info"` as a `runtime.warning`: amber alert icon and amber label. */
internal val ToolActivity.isWarningNotice: Boolean get() = kind == "system_notice" && noticeLevel != "info"

internal fun workEntryIcon(activity: ToolActivity): WorkIcon = when (activity.kind) {
    "error" -> WorkIcon.Error
    "reasoning" -> WorkIcon.Reasoning
    "subagent" -> WorkIcon.Agent
    else -> activity.workAction.icon
}

/**
 * Live row label for the latest in-progress activity (T3 `workLiveLabel`): the current thought line (or "Thinking"),
 * a T3 tool's present tense ("Previewing an HTML page"), a command's description or "Running gradlew", else the entry label.
 */
internal fun liveWorkLabel(activity: ToolActivity): String {
    if (activity.kind == "reasoning") return thoughtPreview(activity.reasoningText).ifBlank { "Thinking" }
    val status = activity.lifecycle.let { if (it == Lifecycle.Failed || it == Lifecycle.Declined || it == Lifecycle.Stopped) it else Lifecycle.InProgress }
    t3ToolDisplayName(activity, status)?.let { return it }
    val command = activity.input?.trim()?.takeIf { activity.kind == "command_execution" && it.isNotEmpty() }
    if (command != null) {
        if (status == Lifecycle.InProgress) activity.commandDescription?.let { return it }
        val verb = when (status) { Lifecycle.Failed -> "Failed"; Lifecycle.Declined -> "Declined"; Lifecycle.Stopped -> "Stopped"; else -> "Running" }
        return commandStatusLabel(verb, command)
    }
    return workEntryLabel(activity)
}

/** What the agent said the command does (Claude's Bash `description`). */
private val ToolActivity.commandDescription: String? get() = description?.let(::boundedLabel)?.takeIf { it.isNotEmpty() }

/** Label derived from the command, or null while it has no outcome: a command still marked running may never have finished. */
private val ToolActivity.derivedCommandLabel: CommandLabel? get() = when (lifecycle) {
    Lifecycle.InProgress, Lifecycle.Declined, Lifecycle.Stopped -> null
    else -> input?.let { commandLabel(it, failed = displayFailure, exitCode = exitCode) }
}

private fun commandStatusLabel(verb: String, command: String): String = "$verb ${commandProgramName(command) ?: "command"}"

/** Port of T3 `liveThoughtLine`: a leading **Heading** line wins, else the first sentence; markdown markers are stripped. */
internal fun thoughtPreview(markdown: String): String {
    val source = markdown.take(maxThoughtSource)
    val heading = thoughtHeading.find(source)?.groupValues?.get(1)
    val text = (heading ?: source)
        .replace(markdownLink, "\$1")
        .replace(markdownListMarker, "")
        .replace(markdownCodeBoldStrike, "")
        .replace(markdownEmphasis, "\$1\$2")
        .replace(whitespace, " ")
        .trim()
    if (heading != null) return text
    val end = sentenceEnd.find(text) ?: return text
    return text.substring(0, end.range.last + 1)
}

/** Distinct images produced by a group's activities, in order, for the thumbnail strip under the group. */
internal fun viewedImages(activities: List<ToolActivity>): List<RemoteFileReference> =
    activities.flatMap { it.images }.distinctBy { it.identity }

/**
 * Simplified port of T3 `commandProgramName`: unwraps `bash -lc '…'`, skips `cd`/`export` segments, env assignments and
 * prefixes such as `sudo`/`env`/`time`, and returns the program basename. `cd /x; FOO=1 ./gradlew test` → `gradlew`.
 */
internal fun commandProgramName(command: String): String? {
    for (segment in shellSegments(withoutShellWrapper(command)) ?: return null) {
        val tokens = shellTokens(segment) ?: return null
        var index = 0
        var prefix: String? = null
        while (index < tokens.size) {
            val word = tokens[index]
            index += when {
                envAssignment.matches(word) -> 1
                word in commandPrefixes -> { prefix = word; 1 }
                prefix != null && word.startsWith("-") -> if (prefixValueOptions[prefix]?.matches(word) == true) 2 else 1
                else -> break
            }
        }
        val token = tokens.getOrNull(index) ?: continue
        if (token in navigationCommands) continue
        val program = token.split('/', '\\').last().removeSuffix(".exe").removeSuffix(".EXE")
        return program.takeIf { it.isNotBlank() }
    }
    return null
}

/** T3 `commandDisplayText`: drops a single-script shell wrapper and shows control characters as Unicode control pictures. */
internal fun commandDisplayText(command: String): String =
    boundedLabel(withoutShellWrapper(command).replace(controlCharacters) { match ->
        val char = match.value[0]
        if (char == '\u007f') "␡" else (0x2400 + char.code).toChar().toString()
    })

/** Row labels are single-line: whitespace (newlines included) collapses to one space and the text is capped at [maxLabelLength] characters. */
internal const val maxLabelLength = 200

internal fun boundedLabel(text: String): String {
    val collapsed = text.replace(whitespace, " ").trim()
    if (collapsed.length <= maxLabelLength) return collapsed
    // Never cut between the two halves of a surrogate pair (an emoji at the boundary).
    val cut = if (collapsed[maxLabelLength - 2].isHighSurrogate()) maxLabelLength - 2 else maxLabelLength - 1
    return collapsed.take(cut).trimEnd() + "…"
}

// region T3 tool classification

private enum class WorkAction(val priority: Int, val icon: WorkIcon) {
    Command(0, WorkIcon.Command), Edit(0, WorkIcon.Edit), Read(1, WorkIcon.Read), CodeSearch(1, WorkIcon.CodeSearch),
    WebSearch(1, WorkIcon.WebSearch), HtmlPreview(1, WorkIcon.Html), HtmlRender(1, WorkIcon.Html),
    Browser(1, WorkIcon.Browser), Device(1, WorkIcon.Device), Other(2, WorkIcon.Other),
}

/** T3 tool lifecycle (`inProgress | completed | failed | declined | stopped`) mapped from Trefoil's raw status strings. */
private enum class Lifecycle { InProgress, Completed, Failed, Declined, Stopped, Unknown }

private val failedStatuses = setOf("error", "failed", "failure", "declined")
private val completedStatuses = setOf("completed", "succeeded", "success", "done")
private val stoppedStatuses = setOf("stopped", "interrupted", "cancelled", "canceled")
/** Kinds T3 does not treat as tool calls, so their text is never scanned for failure phrases. */
private val nonToolKinds = setOf("notification", "system_notice", "proposed_plan", "todo_list", "compaction", "checkpoint",
    "handoff", "fork", "thread_created", "run_interrupt_request", "run_interrupt_result")

private val ToolActivity.lifecycle: Lifecycle get() = when {
    status == "declined" -> Lifecycle.Declined
    status in failedStatuses || (t3Tool != null && t3ResultIndicatesFailure(output)) -> Lifecycle.Failed
    isRunning -> Lifecycle.InProgress
    status in completedStatuses -> Lifecycle.Completed
    status in stoppedStatuses -> Lifecycle.Stopped
    else -> Lifecycle.Unknown
}

/** T3 MCP tools (subset of shared/t3McpToolPresentation): labels are action, running, completed, object. */
private class T3Tool(val action: WorkAction, val verb: String, val running: String, val completed: String, val detail: String)

private val t3Tools: Map<String, T3Tool> = buildMap {
    fun tool(name: String, action: WorkAction, labels: String) {
        val (verb, running, completed, detail) = labels.split('|')
        put(name, T3Tool(action, verb, running, completed, detail))
    }
    tool("html_preview", WorkAction.HtmlPreview, "Preview|Previewing|Previewed|an HTML page")
    tool("html_render", WorkAction.HtmlRender, "Render|Rendering|Rendered|an HTML page")
    tool("preview_status", WorkAction.Browser, "Get|Getting|Got|preview browser status")
    tool("preview_open", WorkAction.Browser, "Open|Opening|Opened|a page in the preview browser")
    tool("preview_navigate", WorkAction.Browser, "Navigate|Navigating|Navigated|the preview browser")
    tool("preview_dialog", WorkAction.Browser, "Respond|Responding|Responded|to a preview browser dialog")
    tool("preview_snapshot", WorkAction.Browser, "Take a snapshot of|Taking a snapshot of|Took a snapshot of|the preview page")
    tool("preview_act", WorkAction.Browser, "Use|Using|Used|the preview browser")
    tool("preview_click", WorkAction.Browser, "Click|Clicking|Clicked|in the preview browser")
    tool("preview_press", WorkAction.Browser, "Press|Pressing|Pressed|a key in the preview browser")
    tool("preview_type", WorkAction.Browser, "Type|Typing|Typed|in the preview browser")
    tool("preview_hover", WorkAction.Browser, "Hover|Hovering|Hovered|in the preview browser")
    tool("preview_select", WorkAction.Browser, "Choose|Choosing|Chose|an option in the preview browser")
    tool("preview_drag", WorkAction.Browser, "Drag|Dragging|Dragged|in the preview browser")
    tool("preview_upload", WorkAction.Browser, "Upload|Uploading|Uploaded|files to the preview browser")
    tool("preview_scroll", WorkAction.Browser, "Scroll|Scrolling|Scrolled|the preview browser")
    tool("preview_resize", WorkAction.Browser, "Resize|Resizing|Resized|the preview browser")
    tool("preview_evaluate", WorkAction.Browser, "Evaluate|Evaluating|Evaluated|script in the preview browser")
    tool("preview_wait_for", WorkAction.Browser, "Wait|Waiting|Waited|for the preview page")
    tool("preview_set_appearance", WorkAction.Browser, "Set|Setting|Set|preview browser appearance")
    tool("preview_recording_start", WorkAction.Browser, "Start|Starting|Started|recording the preview browser")
    tool("preview_recording_stop", WorkAction.Browser, "Stop|Stopping|Stopped|recording the preview browser")
    tool("t3_preview_list", WorkAction.Browser, "List|Listing|Listed|preview tabs")
    tool("t3_preview_close", WorkAction.Browser, "Close|Closing|Closed|a preview tab")
    tool("device_list", WorkAction.Device, "List|Listing|Listed|simulators and emulators")
    tool("device_open", WorkAction.Device, "Open|Opening|Opened|a device in the Device panel")
    tool("device_screenshot", WorkAction.Device, "Take a screenshot of|Taking a screenshot of|Took a screenshot of|the device")
    tool("device_close", WorkAction.Device, "Close|Closing|Closed|a device")
    tool("schedule_task", WorkAction.Other, "Schedule|Scheduling|Scheduled|a task")
    tool("list_scheduled_tasks", WorkAction.Other, "List|Listing|Listed|scheduled tasks")
    tool("update_scheduled_task", WorkAction.Other, "Update|Updating|Updated|a scheduled task")
    tool("delete_scheduled_task", WorkAction.Other, "Delete|Deleting|Requested deletion of|a scheduled task")
    tool("run_scheduled_task_now", WorkAction.Other, "Run|Running|Requested a run of|a scheduled task")
    tool("message_user", WorkAction.Other, "Send|Sending|Sent|a message")
    tool("user_status_update", WorkAction.Other, "Update|Updating|Updated|its status")
    tool("t3_thread_captain_claim", WorkAction.Other, "Update|Updating|Updated|T3 thread metadata")
    tool("t3_captain_thread", WorkAction.Other, "Take over|Taking over|Took over|a thread")
    tool("t3_captain_thread_give_back", WorkAction.Other, "Give back|Giving back|Gave back|a thread")
}

private val t3ServerAliases = setOf("t3-code", "t3_code", "t3code", "t3-code-direct", "t3_code_direct")
private val mcpToolName = Regex("""^mcp__(.+?)__(.+)$""", RegexOption.IGNORE_CASE)
private val toolNameSeparators = Regex("""[\s-]+""")
private val compactToolLabelSuffix = Regex("""\s+(?:complete|completed)\s*$""", RegexOption.IGNORE_CASE)
private val namespacedToolName = Regex("""^(?:t3[-_]code[-_]direct|t3-code|t3_code|t3code)(?:[.:/]|\s*·\s*)(.+)$""", RegexOption.IGNORE_CASE)

/** T3 `parseT3McpToolName` on the title (Trefoil keeps the raw tool name there when the item has no title). */
private val ToolActivity.t3Tool: T3Tool? get() {
    if (kind != "dynamic_tool" && kind != "mcp_tool_call" && kind != "tool") return null
    val label = normalizeCompactToolLabel(title)
    val name = mcpToolName.find(label)?.let { match -> match.groupValues[2].takeIf { match.groupValues[1].lowercase() in t3ServerAliases } }
        ?: namespacedToolName.find(label)?.groupValues?.get(1)
        ?: label.lowercase().replace(toolNameSeparators, "_")
    return t3Tools[when {
        // T3: a `schedule_task` call that names a task updates it.
        name == "schedule_task" && namesInput(input, "scheduledTaskId") -> "update_scheduled_task"
        // T3 action tools: one name, labelled by its `action`.
        name == "t3_captain_thread" && inputField(input, "action") == JsonPrimitive("give_back") -> "t3_captain_thread_give_back"
        else -> name
    }]
}

/** [name] of a tool call's input, also when the arguments are wrapped in `args`. */
private fun inputField(input: String?, name: String): JsonElement? {
    val fields = input?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject ?: return null
    return fields[name] ?: (fields["args"] as? JsonObject)?.get(name)
}

private fun namesInput(input: String?, name: String) = inputField(input, name).let { it != null && it !is JsonNull }

/** T3 `resolveT3McpToolPresentation` display name for a status; unknown statuses read as settled. */
private fun t3ToolDisplayName(activity: ToolActivity, status: Lifecycle): String? {
    val tool = activity.t3Tool ?: return null
    val verb = when (status) {
        Lifecycle.InProgress -> tool.running
        Lifecycle.Completed, Lifecycle.Unknown -> tool.completed
        Lifecycle.Failed -> "Failed to ${tool.verb.lowercase()}"
        Lifecycle.Declined -> "Declined to ${tool.verb.lowercase()}"
        Lifecycle.Stopped -> "Stopped ${tool.running.lowercase()}"
    }
    return "$verb ${tool.detail}"
}

private val readTitle = Regex("""^(?:read|read_file|read file)$""", RegexOption.IGNORE_CASE)
private val searchToolTitle = Regex("""^(?:grep|glob|ls|search|search_files|find)$""", RegexOption.IGNORE_CASE)
private val grepWord = Regex("""\bgrep\b""", RegexOption.IGNORE_CASE)

/** Port of T3 `toolGroupAction` for the item types Trefoil receives (no T3 `requestKind`/`toolData` on the client model). */
private val ToolActivity.workAction: WorkAction get() {
    t3Tool?.let { return it.action }
    return when (kind) {
        "command_execution" -> when (derivedCommandLabel?.action) {
            CommandAction.Read -> WorkAction.Read
            CommandAction.Search -> WorkAction.CodeSearch
            else -> WorkAction.Command
        }
        "file_change" -> WorkAction.Edit
        "file_read", "read" -> WorkAction.Read
        "file_search" -> WorkAction.CodeSearch
        "web_search" -> if (grepWord.containsMatchIn(title)) WorkAction.CodeSearch else WorkAction.WebSearch
        else -> when {
            readTitle.matches(title.trim()) || title.startsWith("Read ") || images.any { it.path != null } -> WorkAction.Read
            searchToolTitle.matches(title.trim()) || title.startsWith("Searched ") -> WorkAction.CodeSearch
            else -> WorkAction.Other
        }
    }
}

private fun actionLabel(action: WorkAction, entries: List<ToolActivity>): String {
    fun count(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"
    return when (action) {
        WorkAction.Read -> "Read ${count(entries.size, "file", "files")}"
        WorkAction.Edit -> {
            // T3 counts distinct changed files; edits without a file name count once each.
            val named = entries.mapNotNull { it.fileName?.takeIf(String::isNotBlank) }
            "Changed ${count(named.toSet().size + entries.size - named.size, "file", "files")}"
        }
        WorkAction.Command -> "Ran ${count(entries.size, "command", "commands")}"
        WorkAction.CodeSearch -> "Searched code ${count(entries.size, "time", "times")}"
        WorkAction.WebSearch -> "Searched the web ${count(entries.size, "time", "times")}"
        WorkAction.Other -> "Used ${count(entries.size, "tool", "tools")}"
        WorkAction.HtmlPreview, WorkAction.HtmlRender, WorkAction.Browser, WorkAction.Device -> {
            // T3 summarizeT3ToolCalls: count completed calls, or "Tried to …" every call when none completed.
            val completed = entries.filter { it.lifecycle == Lifecycle.Completed }
            val selected = completed.ifEmpty { entries }
            val (past, infinitive, objectText) = when (action) {
                WorkAction.HtmlPreview -> Triple("Previewed", "preview", count(selected.size, "HTML page", "HTML pages"))
                WorkAction.HtmlRender -> Triple("Rendered", "render", count(selected.size, "HTML page", "HTML pages"))
                WorkAction.Browser -> Triple("Used", "use", "browser ${count(selected.size, "time", "times")}")
                else -> Triple("Used", "use", "device controls ${count(selected.size, "time", "times")}")
            }
            "${if (completed.isNotEmpty()) past else "Tried to $infinitive"} $objectText"
        }
    }
}

/** A title the server or provider supplied, not Trefoil's `kind.replace('_', ' ')` fallback. */
private val ToolActivity.meaningfulTitle: String? get() =
    title.trim().takeIf { it.isNotEmpty() && it.replace(' ', '_') != kind }

private fun searchLabel(activity: ToolActivity): String? {
    activity.meaningfulTitle?.takeIf { !searchToolTitle.matches(it) }?.let { return boundedLabel(it) }
    val query = activity.input?.let { input -> jsonStrings(input, listOf("pattern", "query", "glob")) ?: input.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") } }
    return query?.let { boundedLabel("Searched $it") }
}

/** Read target: the server's `Read <path>` title, a `file_path`/`path` input field, or the viewed image path. */
private val ToolActivity.readPath: String? get() =
    title.takeIf { it.startsWith("Read ") }?.removePrefix("Read ")?.trim()?.takeIf { it.isNotEmpty() }
        ?: input?.let { jsonStrings(it, listOf("file_path", "path", "filePath")) }
        ?: images.firstNotNullOfOrNull { it.path }

/** First string under one of [keys] in a JSON object, or the first string of a JSON array (web search patterns). */
private fun jsonStrings(text: String, keys: List<String>): String? {
    val element = text.trim().takeIf { it.startsWith("{") || it.startsWith("[") }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: return null
    return when (element) {
        is JsonObject -> keys.firstNotNullOfOrNull { key -> (element[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty) }
        is JsonArray -> element.firstNotNullOfOrNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf(String::isNotEmpty) }
        else -> null
    }
}

private fun normalizeCompactToolLabel(value: String): String = value.replace(compactToolLabelSuffix, "").trim()

// endregion

// region Failure heuristics

private const val maxScannedOutput = 32_768

private val failureHint = Regex("""enoent|no such|no files found|not found|commandnotfound|not recognized|cannot (?:find path|be found)|exit""", RegexOption.IGNORE_CASE)
private val failurePhrase = Regex("""file not found|no files found|enoent|no such file|commandnotfoundexception|command not found|is not recognized as the name of a cmdlet|a parameter cannot be found that matches parameter name""", RegexOption.IGNORE_CASE)
private val cannotFindPath = Regex("""cannot find path""", RegexOption.IGNORE_CASE)
private val doesNotExist = Regex("""because it does not exist""", RegexOption.IGNORE_CASE)
private val isNotRecognized = Regex("""is not recognized""", RegexOption.IGNORE_CASE)
private val theTerm = Regex("""the term '""", RegexOption.IGNORE_CASE)
private val exitedWithCode = Regex("""exit(?:ed)? with exit code\s+[1-9]\d*""", RegexOption.IGNORE_CASE)
private val exitCodeText = Regex("""exit code\s*[:\s]\s*[1-9]\d*\b""", RegexOption.IGNORE_CASE)

/** Port of T3 shared/toolOutput `toolOutputIndicatesFailure`: providers sometimes report completion for failed output. */
internal fun toolOutputIndicatesFailure(text: String): Boolean =
    failureHint.containsMatchIn(text) && (failurePhrase.containsMatchIn(text) ||
        (cannotFindPath.containsMatchIn(text) && doesNotExist.containsMatchIn(text)) ||
        (isNotRecognized.containsMatchIn(text) && theTerm.containsMatchIn(text)) ||
        exitedWithCode.containsMatchIn(text) || exitCodeText.containsMatchIn(text))

private val errorTag = Regex("""(?:Error|Failure)$""")

/** Port of T3 `t3ToolResultIndicatesFailure`: MCP errors can be returned as data even when the call completed. */
private fun t3ResultIndicatesFailure(output: String?): Boolean {
    if (output == null) return false
    // An oversized result is not parsed. Only its two edges are checked, for a failure flag that provably belongs to the
    // result envelope: the first key of the opening object, or a key closed by the final brace. Flags nested in payload data
    // (a successful result carrying somebody's `_tag: "SyntaxError"`) are ignored, as the structured parser ignores them.
    if (output.length > maxScannedOutput) return t3FailureHead.containsMatchIn(output.take(t3EnvelopeEdge)) || t3FailureTail.containsMatchIn(output.takeLast(t3EnvelopeEdge))
    return output.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }?.let { t3ResultFailed(it, 1) } == true
}

private const val t3EnvelopeEdge = 512
/** A failure flag in raw (possibly string-escaped) JSON text: `"isError":true`, `\"is_error\":true` or an `…Error`/`…Failure` `_tag`. */
private const val t3FailureFlag = """(?:\\*"(?:isError|is_error)\\*"\s*:\s*true\b|\\*"_tag\\*"\s*:\s*\\*"[A-Za-z]*(?:Error|Failure)\\*")"""
/** The flag as the first key of the envelope, which may be JSON embedded in a text content block (`[{"type":"text","text":"{…`). */
private val t3FailureHead = Regex("""^\s*(?:\[\s*\{\s*"type"\s*:\s*"text"\s*,\s*"text"\s*:\s*")?\s*\{\s*""" + t3FailureFlag)
/** The flag as the last key of the envelope: closed by the final brace, or by the embedded envelope's brace before `"}]`. */
private val t3FailureTail = Regex(t3FailureFlag + """\s*\}\s*(?:"\s*\}\s*\])?\s*$""")

private fun t3ResultFailed(value: JsonElement?, depth: Int): Boolean {
    if (value == null || depth > 4) return false
    return when (value) {
        is JsonPrimitive -> value.isString && runCatching { Json.parseToJsonElement(value.content) }.getOrNull()?.let { t3ResultFailed(it, depth + 1) } == true
        is JsonArray -> value.any { block ->
            val record = block as? JsonObject
            val text = record?.get("text") ?: (record?.get("content") as? JsonObject)?.get("text")
            t3ResultFailed((text as? JsonObject)?.get("text") ?: text, depth + 1)
        }
        is JsonObject -> (value["isError"] as? JsonPrimitive)?.booleanOrNull == true ||
            (value["is_error"] as? JsonPrimitive)?.booleanOrNull == true ||
            (value["_tag"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { errorTag.containsMatchIn(it) } == true ||
            (value["error"] != null && value["error"] !is JsonNull) ||
            t3ResultFailed(nonEmptyStructuredContent(value["structuredContent"]) ?: value["content"], depth + 1)
    }
}

// endregion

// region Thought preview

private const val maxThoughtSource = 4_000
private val thoughtHeading = Regex("""^\s*\*\*([^*\r\n]+)\*\*[ \t]*\r?(?:\n|\z)""")
private val markdownLink = Regex("""!?\[([^\]]*)\]\([^)]*\)""")
private val markdownListMarker = Regex("""^[ \t]*(?:#{1,6}|[-*+]|\d+\.)[ \t]+""", RegexOption.MULTILINE)
private val markdownCodeBoldStrike = Regex("""`+|\*\*|~~""")
private val markdownEmphasis = Regex("""(^|[^\w*])[*_]([^*_\n]+)[*_](?![\w*])""")
private val whitespace = Regex("""\s+""")
private val sentenceEnd = Regex("""[.?!]["'”’)]?(?=\s)""")

// endregion

// region Shell parsing

private val shellPrograms = setOf("bash", "sh", "zsh", "dash", "ksh", "fish")
private val commandPrefixes = setOf("sudo", "env", "time", "exec", "command", "nohup", "nice", "builtin", "xargs",
    "stdbuf", "setsid", "caffeinate", "ionice")
/** T3 `OPTION_WRAPPERS`: the options of a prefix that take the next word as their value. */
private val prefixValueOptions = mapOf(
    "nice" to Regex("""-n|--adjustment"""), "stdbuf" to Regex("""-[ioe]|--(?:input|output|error)"""),
    "caffeinate" to Regex("""-[dimsu]*[tw]"""), "ionice" to Regex("""-t?[cn]|--class(?:data)?"""),
)
private val navigationCommands = setOf("cd", "pushd", "popd", "export", "set", "unset", "source", ".", "true", ":", "wait")
private val envAssignment = Regex("""^[A-Za-z_][A-Za-z0-9_]*=.*""")
private val controlCharacters = Regex("""[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]""")

/** T3 `withoutShellWrapper`: `/bin/zsh -lc "script"` → `script` when the script is the only remaining argument. */
internal fun withoutShellWrapper(command: String): String {
    val trimmed = command.trim()
    if (shellSegments(trimmed)?.size != 1) return trimmed
    val tokens = shellTokens(trimmed) ?: return trimmed
    val program = tokens.firstOrNull()?.split('/', '\\')?.last()?.removeSuffix(".exe") ?: return trimmed
    if (program !in shellPrograms) return trimmed
    var index = 1
    while (index < tokens.size && tokens[index].startsWith("-") && tokens[index] != "--") {
        if (!tokens[index].startsWith("--") && 'c' in tokens[index]) return if (index + 1 == tokens.lastIndex) tokens[index + 1].trim().ifEmpty { trimmed } else trimmed
        index++
    }
    return trimmed
}

/** Splits on unquoted `&&`, `||`, `;`, `|`, `&` and newlines; null when quotes do not balance. */
private fun shellSegments(command: String): List<String>? {
    val segments = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var index = 0
    while (index < command.length) {
        val char = command[index]
        when {
            quote != null -> { current.append(char); if (char == '\\' && quote == '"' && index + 1 < command.length) current.append(command[++index]) else if (char == quote) quote = null }
            char == '\\' && index + 1 < command.length -> { current.append(char).append(command[++index]) }
            char == '\'' || char == '"' -> { quote = char; current.append(char) }
            char == ';' || char == '\n' || char == '|' || char == '&' -> {
                if (index + 1 < command.length && command[index + 1] == char && char != ';' && char != '\n') index++
                current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
                current.clear()
            }
            else -> current.append(char)
        }
        index++
    }
    if (quote != null) return null
    current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
    return segments
}

/** Whitespace tokens with quotes removed; null when quotes do not balance. */
private fun shellTokens(segment: String): List<String>? {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var started = false
    var index = 0
    while (index < segment.length) {
        val char = segment[index]
        when {
            quote == '\'' -> if (char == '\'') quote = null else current.append(char)
            quote == '"' -> when {
                char == '"' -> quote = null
                char == '\\' && index + 1 < segment.length && segment[index + 1] in "\"\\$`" -> current.append(segment[++index])
                else -> current.append(char)
            }
            char == '\'' || char == '"' -> { quote = char; started = true }
            char == '\\' && index + 1 < segment.length -> { current.append(segment[++index]); started = true }
            char.isWhitespace() -> { if (started) { tokens += current.toString(); current.clear(); started = false } }
            else -> { current.append(char); started = true }
        }
        index++
    }
    if (quote != null) return null
    if (started) tokens += current.toString()
    return tokens
}

// endregion
