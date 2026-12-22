/* `secret_request` and `feedback_request` items and their answers adapted from T3 Code contracts `orchestrationV2.ts`,
 * `secretRequest.ts` and `agentFeedback.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.serialization.json.*

private fun JsonObject.raw(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.text(key: String): String? = raw(key)?.takeIf { it.isNotBlank() }
private fun JsonObject.boolValue(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun JsonObject.cardItemId() = string("sourceItemId").ifBlank { string("id") }
private fun JsonObject.cardThreadId(threadId: String) = text("sourceThreadId") ?: text("threadId") ?: threadId

/** A `secret_request` turn item; [visibility] is its projected row's, when known. An unknown status or delivery, or unreadable fields, stay a plain row. */
internal fun secretRequest(item: JsonObject, threadId: String, visibility: String?): SecretRequest? {
    if (item.string("type") != "secret_request") return null
    val status = when (item.text("secretStatus")) {
        "pending" -> SecretRequestStatus.Pending
        "saved" -> SecretRequestStatus.Saved
        "declined" -> SecretRequestStatus.Declined
        "cancelled" -> SecretRequestStatus.Cancelled
        else -> return null
    }
    // T3 `OrchestrationV2SecretRequestDelivery` has only `file`. Any other one may show the agent the value, which the card would deny.
    val delivery = item["delivery"]?.takeUnless { it is JsonNull }
    if (delivery != null && item.raw("delivery") != "file") return null
    // Skipping a malformed field would save an answer the server refuses, so the whole request is unreadable then.
    val fields = item["fields"]?.takeUnless { it is JsonNull }?.let { value ->
        (value as? JsonArray ?: return null).map { element ->
            val field = element as? JsonObject ?: return null
            val name = field.text("name") ?: return null
            SecretRequestField(name, field.text("label") ?: name, field.text("placeholder"), secret = field.boolValue("secret") != false, optional = field.boolValue("optional") == true)
        }
    }
    return SecretRequest(
        itemId = item.cardItemId(), threadId = item.cardThreadId(threadId), status = status,
        label = item.text("label") ?: "Secret", reason = item.raw("reason").orEmpty().trim(), url = item.text("url"), placeholder = item.text("placeholder"),
        toFile = delivery != null, fields = fields, inherited = visibility != null && visibility != "local",
    )
}

/** `secrets.answerRequest` payload. It holds the typed values: hand it to the socket and nothing else. */
internal fun secretAnswerPayload(threadId: String, itemId: String, answer: SecretRequestAnswer): JsonObject = buildJsonObject {
    put("threadId", threadId); put("turnItemId", itemId)
    putJsonObject("answer") {
        when (answer) {
            SecretRequestAnswer.Decline -> put("type", "decline")
            is SecretRequestAnswer.SaveValue -> { put("type", "save"); put("secret", answer.secret) }
            is SecretRequestAnswer.SaveFields -> { put("type", "save"); putJsonObject("values") { answer.values.forEach { (name, value) -> put(name, value) } } }
        }
    }
}

/** Server config `pastedSecretFiles`: it can keep a pasted key in a private file. Absent on older servers. */
internal fun pastedSecretFilesSupported(config: JsonObject): Boolean = config.boolValue("pastedSecretFiles") == true

/** `secrets.storePasted` payload. It holds the key: hand it to the socket and nothing else. */
internal fun pastedSecretPayload(threadId: String, value: String): JsonObject = buildJsonObject { put("threadId", threadId); put("value", value) }

/** `secrets.storePasted` success: the stored file's path on the server. */
internal fun pastedSecretFile(value: JsonElement): String? = (value as? JsonObject)?.text("file")

/** Definite failures of every `secrets.*` RPC. */
internal val SECRET_ERROR_TAGS = setOf("SecretRequestError", "EnvironmentAuthorizationError")
internal const val SECRET_ANSWER_FAILED = "Could not answer the request. Try again."
internal const val PASTED_SECRET_FAILED = "Could not save the secret. Try again."

/** T3 `SecretRequestError`'s message; only its `reason` is on the wire. Other errors carry their own `message`. */
internal fun secretFailure(error: JsonObject?): String? {
    if (error?.string("_tag") != "SecretRequestError") return error.ownMessage()
    return when (error.text("reason")) {
        "load_failed" -> "Could not load the secret request."
        "not_found" -> "This secret request no longer exists."
        "already_answered" -> "This secret request was already answered."
        "fields_mismatch" -> "This request asks for different values. Update the app and try again."
        "agent_stopped" -> "The agent that asked has stopped, so this secret can't be used."
        "store_failed" -> "Could not store the secret."
        "reference_unreadable" -> error.text("provider")?.let { "Could not read the secret from the secret provider \"$it\". Unlock it and try again, or enter the value." }
            ?: "Could not read the secret from the secret provider."
        "record_failed" -> "Saved the secret, but could not update the request."
        else -> null
    }
}

private fun JsonObject?.ownMessage(): String? = this?.text("message")?.trim()?.take(300)

private val FEEDBACK_PREVIEW_KEYS = setOf("kind", "subject", "expected", "actual", "workaround", "trace")
private val FEEDBACK_TRACE_KEYS = setOf("turns", "textTurns", "truncated", "entries")
private val FEEDBACK_ENTRY_KEYS = setOf("turn", "type", "tool", "outcome", "durationMs", "length", "text")

/** Holds a value under a key this client does not show. */
private fun JsonObject.exceeds(known: Set<String>) = any { (key, value) -> key !in known && value !is JsonNull }

/**
 * A `feedback_request` turn item. The card promises to show everything a Send sends, so a report part this client does not
 * know clears [FeedbackRequest.complete], and a conversation it cannot read is not offered.
 */
internal fun feedbackRequest(item: JsonObject, threadId: String, visibility: String?): FeedbackRequest? {
    if (item.string("type") != "feedback_request") return null
    val status = when (item.text("feedbackStatus")) {
        "pending" -> FeedbackRequestStatus.Pending
        "sent" -> FeedbackRequestStatus.Sent
        "declined" -> FeedbackRequestStatus.Declined
        "cancelled" -> FeedbackRequestStatus.Cancelled
        else -> return null
    }
    val preview = item["preview"] as? JsonObject ?: return null
    val outline = preview["trace"]?.takeUnless { it is JsonNull }
    val trace = feedbackTrace(outline)
    return FeedbackRequest(
        itemId = item.cardItemId(), threadId = item.cardThreadId(threadId), status = status,
        preview = FeedbackPreview(preview.raw("kind").orEmpty(), preview.raw("subject").orEmpty(), preview.raw("expected").orEmpty(),
            preview.raw("actual").orEmpty(), preview.raw("workaround").orEmpty(), trace),
        conversationTrace = feedbackTrace(item["conversationTrace"]),
        complete = !preview.exceeds(FEEDBACK_PREVIEW_KEYS) && (outline == null || trace != null) &&
            listOf("kind", "subject", "expected", "actual", "workaround").all { preview.raw(it) != null },
        inherited = visibility != null && visibility != "local",
    )
}

/** Null when absent or when any part of it cannot be shown. */
private fun feedbackTrace(value: JsonElement?): FeedbackTrace? {
    val trace = value as? JsonObject ?: return null
    val entries = (trace["entries"] as? JsonArray ?: return null).map { element ->
        val entry = element as? JsonObject ?: return null
        val type = entry.text("type")?.takeIf { it == "user" || it == "assistant" || it == "tool" } ?: return null
        if (entry.exceeds(FEEDBACK_ENTRY_KEYS)) return null
        FeedbackTraceEntry(entry.number("turn")?.toInt() ?: return null, type, entry.text("tool"), entry.text("outcome"),
            entry.number("durationMs"), entry.number("length")?.toInt(), entry.raw("text"))
    }
    if (trace.exceeds(FEEDBACK_TRACE_KEYS)) return null
    return FeedbackTrace(trace.number("turns")?.toInt() ?: return null, trace.boolValue("truncated") == true, entries)
}

/** `agentFeedback.answerRequest` payload. */
internal fun feedbackAnswerPayload(threadId: String, itemId: String, send: Boolean, includeConversation: Boolean): JsonObject = buildJsonObject {
    put("threadId", threadId); put("turnItemId", itemId); put("answer", if (send) "send" else "decline"); put("includeConversation", includeConversation)
}

internal val FEEDBACK_ERROR_TAGS = setOf("AgentFeedbackRequestError", "EnvironmentAuthorizationError")
internal const val FEEDBACK_ANSWER_FAILED = "Could not send your answer. Try again."

/** T3 `AgentFeedbackRequestError`'s message; only its `reason` is on the wire. */
internal fun feedbackFailure(error: JsonObject?): String? {
    if (error?.string("_tag") != "AgentFeedbackRequestError") return error.ownMessage()
    return when (error.text("reason")) {
        "load_failed" -> "Could not load the feedback report."
        "not_found" -> "This feedback report no longer exists."
        "already_answered" -> "This feedback report was already answered."
        "feedback_off" -> "Agent feedback is off, so this report was not sent."
        "record_failed" -> "Could not record your answer."
        else -> null
    }
}
