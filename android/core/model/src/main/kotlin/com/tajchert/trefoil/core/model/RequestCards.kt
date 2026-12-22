/* Secret and feedback request rules adapted from T3 Code `packages/client-runtime/src/{secretRequest,feedbackRequest}.ts`
 * and `packages/contracts/src/secretRequest.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import java.net.URI
import java.util.Locale

/** T3 `OrchestrationV2SecretRequestStatus`. */
enum class SecretRequestStatus { Pending, Saved, Declined, Cancelled }

/** One value of a multi-field request (T3 `OrchestrationV2SecretRequestField`); [secret] fields are masked. */
data class SecretRequestField(val name: String, val label: String, val placeholder: String? = null, val secret: Boolean = true, val optional: Boolean = false)

/**
 * An agent asked the user for a secret (T3 turn item `secret_request`). It says what was asked and how it ended; the value
 * itself never comes back from the server. [fields] null asks for one value. [toFile]: the agent's commands can read the
 * answer from a private file. [inherited]: reached this thread from a fork, so only the thread that asked can answer.
 */
data class SecretRequest(
    val itemId: String,
    val threadId: String,
    val status: SecretRequestStatus,
    val label: String,
    val reason: String = "",
    val url: String? = null,
    val placeholder: String? = null,
    val toFile: Boolean = false,
    val fields: List<SecretRequestField>? = null,
    val inherited: Boolean = false,
)

/** How an answered or unanswerable card reads on its one line. */
sealed interface RequestCardDisplay {
    data object Pending : RequestCardDisplay
    data class PendingElsewhere(val label: String) : RequestCardDisplay
    data class Answered(val accepted: Boolean, val label: String) : RequestCardDisplay
}

/** T3 `secretRequestDisplay`. */
fun SecretRequest.display(): RequestCardDisplay = when (status) {
    SecretRequestStatus.Pending -> if (inherited) RequestCardDisplay.PendingElsewhere("Waiting for an answer in the original thread") else RequestCardDisplay.Pending
    SecretRequestStatus.Saved -> RequestCardDisplay.Answered(true, "Saved securely and kept private")
    SecretRequestStatus.Declined -> RequestCardDisplay.Answered(false, "Declined")
    SecretRequestStatus.Cancelled -> RequestCardDisplay.Answered(false, "Request ended")
}

/** One text field of a card (T3 `SecretRequestInput`); [key] is the field name, or "" for a request without fields. */
data class SecretRequestInput(val key: String, val label: String, val placeholder: String, val secret: Boolean, val optional: Boolean)

/** T3 `secretRequestInputs`. */
fun SecretRequest.inputs(): List<SecretRequestInput> =
    fields?.map { SecretRequestInput(it.name, if (it.optional) "${it.label} (optional)" else it.label, it.placeholder.orEmpty(), it.secret, it.optional) }
        ?: listOf(SecretRequestInput("", label, placeholder ?: "Paste the secret", secret = true, optional = false))

/** T3 `secretRequestPrivacyLabel`. */
val SecretRequest.privacyLabel: String get() = if (toFile) "Agent access for 24h" else "Hidden from agent"

/** T3 `secretRequestPrivacyNote`: a file request lets the agent's commands read the value, so its card must not promise more. */
val SecretRequest.privacyNote: String get() = when {
    !toFile -> "Stored securely, never shown to the agent"
    fields == null -> "Kept out of chat, in a private file this agent's commands can read for 24 hours"
    else -> "Kept out of chat, in private files this agent's commands can read for 24 hours"
}

/**
 * An answer to a [SecretRequest]. [Save] holds typed secrets: it is no data class and its text never shows them, so a log
 * line, an exception or a state dump that prints it stays clean. Build it at the tap, send it once, and drop it.
 */
sealed interface SecretRequestAnswer {
    data object Decline : SecretRequestAnswer
    sealed class Save : SecretRequestAnswer { final override fun toString() = "Save(redacted)" }
    /** The one value of a request without fields. */
    class SaveValue(val secret: String) : Save()
    /** One value per field name; an optional field left empty is absent. */
    class SaveFields(val values: Map<String, String>) : Save()
}

/** JavaScript `trim()`: the server refuses a value with edge whitespace, which there includes the byte order mark. [isWhitespace] covers no-break spaces. */
private fun String.trimmed() = trim { it.isWhitespace() || it == '\uFEFF' }

/** T3 `secretRequestAnswerInput`: null until every required input, and at least one, has a value. */
fun SecretRequest.saveAnswer(typed: (key: String) -> String): SecretRequestAnswer.Save? {
    val values = LinkedHashMap<String, String>()
    for (input in inputs()) {
        val value = typed(input.key).trimmed()
        if (value.isNotEmpty()) values[input.key] = value else if (!input.optional) return null
    }
    if (values.isEmpty()) return null
    return if (fields == null) SecretRequestAnswer.SaveValue(values.getValue("")) else SecretRequestAnswer.SaveFields(values)
}

/** The page a card opens: [host] is what its button names. */
data class SecretRequestLink(val href: String, val host: String)

/** T3 `secretRequestPageUrl`: an http(s) address with a host, else null. Anything ambiguous opens nothing. */
fun secretRequestPage(value: String): SecretRequestLink? {
    val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "https" || it == "http" } ?: return null
    val name = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    val port = uri.port.takeIf { it != -1 && it != (if (scheme == "https") 443 else 80) }
    val host = if (port == null) name else "$name:$port"
    val user = uri.rawUserInfo?.let { "$it@" }.orEmpty()
    val rest = uri.rawPath.orEmpty().ifEmpty { "/" } + uri.rawQuery?.let { "?$it" }.orEmpty() + uri.rawFragment?.let { "#$it" }.orEmpty()
    return SecretRequestLink("$scheme://$user$host$rest", host)
}

/** T3 `secretRequestLink`: the request's page, else the one address its reason names. Several different ones name none. */
fun SecretRequest.link(): SecretRequestLink? {
    if (url != null) return secretRequestPage(url)
    val links = reasonLinks(reason).map { secretRequestPage(it) }
    return links.firstOrNull()?.takeIf { first -> links.all { it == first } }
}

// Backticks, <angle brackets> and markdown link targets (balanced parentheses allowed) keep their exact text; a bare link
// drops trailing sentence punctuation.
private val REASON_LINK = Regex("""`(https?://[^`\s]+)`|<(https?://[^>\s]+)>|\]\((https?://(?:[^()\s]|\([^()\s]*\))+)\)|(https?://(?:[^\s<>"'`\[\]]|\[[^\s<>"'`\[\]]*\])+)""", RegexOption.IGNORE_CASE)

private fun reasonLinks(reason: String): List<String> = REASON_LINK.findAll(reason).map { match ->
    val exact = match.groups[1] ?: match.groups[2] ?: match.groups[3]
    if (exact != null) return@map exact.value
    val before = reason.substring(0, match.range.first)
    var link = trimLinkPunctuation(match.value)
    while (true) { val next = trimLinkEmphasis(link, before); if (next == link) break; link = next }
    link
}.toList()

/** Drops trailing sentence punctuation; a `)` stays when the link opened a matching `(`. */
private fun trimLinkPunctuation(link: String): String {
    var extraClosers = link.count { it == ')' } - link.count { it == '(' }
    var end = link.length
    while (end > 0 && link[end - 1] in ".,;:!?)") {
        if (link[end - 1] == ')') { if (extraClosers <= 0) break; extraClosers-- }
        end--
    }
    return link.substring(0, end)
}

private val EMPHASIS_END = Regex("""(\*{1,3}|_{1,3})$""")

/** Drops a closing `*` or `_` run only when the same run opened emphasis before the link and is still open. */
private fun trimLinkEmphasis(link: String, before: String): String {
    val run = EMPHASIS_END.find(link)?.value ?: return link
    val escaped = Regex.escape(run)
    val opener = Regex("""(?:^|[\s(*_])$escaped(?=\S|$)""").findAll(before).lastOrNull() ?: return link
    val closed = Regex("""\S$escaped(?:[\s.,;:!?)]|$)""").containsMatchIn(before.substring(opener.range.last + 1))
    return if (closed) link else trimLinkPunctuation(link.dropLast(run.length))
}

/** T3 `OrchestrationV2FeedbackRequestStatus`. */
enum class FeedbackRequestStatus { Pending, Sent, Declined, Cancelled }

/** One line of a report's outline: a message ([type] `user`, `assistant`) or a tool call; [text] only where message text goes along. */
data class FeedbackTraceEntry(val turn: Int, val type: String, val tool: String? = null, val outcome: String? = null,
    val durationMs: Long? = null, val length: Int? = null, val text: String? = null)

/** T3 `AgentFeedbackTrace`: an outline of recent turns. */
data class FeedbackTrace(val turns: Int, val truncated: Boolean, val entries: List<FeedbackTraceEntry>)

/** T3 `AgentFeedbackPreview`: the report as it would be sent. */
data class FeedbackPreview(val kind: String, val subject: String, val expected: String, val actual: String, val workaround: String, val trace: FeedbackTrace? = null)

/**
 * An agent drafted a report for the T3 team (T3 turn item `feedback_request`) and only the user can send it.
 * [conversationTrace] replaces the outline when the user includes the conversation. [complete] is false when the report holds
 * something this client cannot show; it can then be declined, but not sent.
 */
data class FeedbackRequest(
    val itemId: String,
    val threadId: String,
    val status: FeedbackRequestStatus,
    val preview: FeedbackPreview,
    val conversationTrace: FeedbackTrace? = null,
    val complete: Boolean = true,
    val inherited: Boolean = false,
)

/** T3 `feedbackRequestDisplay`. */
fun FeedbackRequest.display(): RequestCardDisplay = when (status) {
    FeedbackRequestStatus.Pending -> if (inherited) RequestCardDisplay.PendingElsewhere("Waiting in the original thread") else RequestCardDisplay.Pending
    FeedbackRequestStatus.Sent -> RequestCardDisplay.Answered(true, "Sent")
    FeedbackRequestStatus.Declined -> RequestCardDisplay.Answered(false, "Not sent")
    FeedbackRequestStatus.Cancelled -> RequestCardDisplay.Answered(false, "Closed without sending")
}

/** T3 `feedbackCardPreview`: exactly what Send sends, the outline or, with the conversation included, its text too. */
fun FeedbackRequest.preview(includeConversation: Boolean): FeedbackPreview =
    if (includeConversation && conversationTrace != null) preview.copy(trace = conversationTrace) else preview

/** T3 `feedbackPreviewFields`: label and value in reading order, empty ones left out. */
fun FeedbackPreview.fields(): List<Pair<String, String>> = listOf(
    "Kind" to when (kind) {
        "bug" -> "Bug"
        "confusing" -> "Confusing"
        "missing_capability" -> "Missing capability"
        "wrong_docs" -> "Wrong docs"
        "other" -> "Other"
        else -> kind
    },
    "About" to subject, "Expected" to expected, "Happened" to actual, "Did instead" to workaround,
).filter { it.second.isNotEmpty() }

/** T3 `feedbackTraceLines`: one line per entry, with the message text that goes with it. */
fun FeedbackTrace.lines(): List<Pair<String, String?>> = entries.map { entry ->
    val what = if (entry.type == "tool") listOfNotNull(entry.tool ?: "tool", entry.outcome, entry.durationMs?.let(::traceSeconds)).joinToString(" · ")
    else (entry.length ?: 0).let { "${if (entry.type == "user") "You" else "Agent"} · $it ${if (it == 1) "character" else "characters"}" }
    "Turn ${entry.turn} · $what" to entry.text
}

private fun traceSeconds(ms: Long) = String.format(Locale.ROOT, if (ms < 10_000) "%.1f s" else "%.0f s", ms / 1_000.0)

/** Counted back to the oldest turn with text, so a newer turn without any is still inside it. */
private fun FeedbackTrace.textTurns(): Int = entries.filter { it.text != null }.minOfOrNull { it.turn }?.let { turns - it + 1 } ?: 0

/** T3 `feedbackTraceSummary`. */
fun FeedbackTrace.summary(): String {
    val text = when (val span = textTurns()) { 0 -> "no message text"; 1 -> "message text of the last turn"; else -> "message text of the last $span turns" }
    return "Outline of $turns recent ${if (turns == 1) "turn" else "turns"}, $text${if (truncated) ", shortened to fit" else ""}"
}

/** T3 `feedbackConversationHint`. */
fun FeedbackTrace.conversationHint(): String =
    "Adds the text of your messages and the agent's replies in the last ${textTurns().let { if (it == 1) "turn" else "$it turns" }}."

/** The server refused an answer to a request card; [message] is its reason. */
class RequestAnswerRefused(message: String) : IllegalStateException(message)
