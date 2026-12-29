package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.objects
import kotlinx.serialization.json.*

/* Message search and Find in Thread wire, adapted from T3 Code `threadSearch.ts`, `orchestrationV2.ts` and web `threadFind.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 * Queries, snippets and replies are conversation content: they are never logged and never part of an exception.
 */

internal const val THREADS_SEARCH_TAG = "orchestration.searchThreads"
internal const val THREAD_FIND_TAG = "orchestration.searchThread"
/** Most matches one search may ask for. */
internal const val MESSAGE_SEARCH_LIMIT = 50
/** Shorter queries are refused by the server. */
internal const val MESSAGE_SEARCH_MIN = 2
private const val FIND_NEAR_MAX = 256

/** `threadFind` of the server config: only a JSON `true` means the server has `orchestration.searchThread`. */
internal fun threadFindCapability(config: JsonObject): Boolean = config.jsonLiteralTrue("threadFind")
/** The server names skills itself when `skills` is left out. */
internal fun threadFindServerSkillsCapability(config: JsonObject): Boolean = config.jsonLiteralTrue("threadFindServerSkills")

/** [query] as both searches send it: trimmed and cut to the server's limit, never through a surrogate pair. */
internal fun wireSearchQuery(query: String): String = query.trim().head(THREAD_SEARCH_QUERY_MAX).trim()

private fun String.head(max: Int): String = take(max).let { if (it.length < length && it.last().isHighSurrogate()) it.dropLast(1) else it }
private fun String.tail(max: Int): String = takeLast(max).let { if (it.length < length && it.first().isLowSurrogate()) it.drop(1) else it }

/** With [olderSettledBefore] (slim shells only) the reply also has rows of matching threads settled before it. */
internal fun messageSearchPayload(query: String, projectId: String?, olderSettledBefore: String?): JsonObject = buildJsonObject {
    put("query", query)
    put("limit", MESSAGE_SEARCH_LIMIT)
    if (projectId != null) putJsonArray("projectIds") { add(projectId) }
    if (olderSettledBefore != null) {
        put("olderSettledBefore", olderSettledBefore)
        // Words too short for message search can still name an older thread.
        if (!isMessageSearchable(query)) put("titlesOnly", true)
    }
}

/** The matches of a search reply, null when it has none to read; a match this client cannot read is skipped. */
internal fun messageSearchMatches(reply: JsonObject): List<MessageSearchMatch>? {
    if (reply["matches"] !is JsonArray) return null
    return reply.objects("matches").mapNotNull { match ->
        fun text(key: String) = (match[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        MessageSearchMatch(
            threadId = text("threadId") ?: return@mapNotNull null,
            projectId = text("projectId") ?: return@mapNotNull null,
            source = when (text("source")) { "user" -> MessageSearchSource.User; "assistant" -> MessageSearchSource.Assistant; else -> return@mapNotNull null },
            snippet = text("snippet") ?: return@mapNotNull null,
            messageCreatedAt = text("messageCreatedAt"),
            quality = (match["quality"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull,
            messageId = text("messageId"),
        )
    }
}

internal fun threadFindPayload(threadId: String, query: String, start: ThreadFindStart?, offset: Int, dark: Boolean, serverSkills: Boolean): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("query", query)
    put("theme", if (dark) "dark" else "light")
    if (!serverSkills) putJsonArray("skills") {}
    if (start != null) putJsonObject("start") {
        put("entryId", start.entryId)
        put("occurrence", start.occurrence)
        start.near?.let { near -> putJsonObject("near") { put("before", near.before.tail(FIND_NEAR_MAX)); put("after", near.after.head(FIND_NEAR_MAX)) } }
    }
    if (offset != 0) put("offset", offset)
}

/** Null for a reply this client cannot read. */
internal fun threadFindResult(value: JsonElement): ThreadFindResult? {
    val reply = value as? JsonObject ?: return null
    fun JsonObject.count(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
    val match = when (val hit = reply["match"]) {
        null, JsonNull -> null
        is JsonObject -> ThreadFindMatch(
            entryId = (hit["entryId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null,
            runId = (hit["runId"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
            occurrence = hit.count("occurrence") ?: return null,
        )
        else -> return null
    }
    return ThreadFindResult(reply.count("totalMatches") ?: return null, reply.count("activeIndex") ?: return null, match)
}

/** Effect answers a request for a method the server does not have with a `Die` whose defect (or its `message`) is `Unknown request tag: <tag>`. */
internal fun exitUnknownMethod(exit: JsonObject): Boolean {
    val reasons = when (val cause = exit["cause"]) {
        is JsonArray -> cause.mapNotNull { it as? JsonObject }
        is JsonObject -> listOf(cause)
        else -> emptyList()
    }
    return reasons.any { reason ->
        (reason["_tag"] as? JsonPrimitive)?.content == "Die" &&
            (reason["defect"].let { if (it is JsonObject) it["message"] else it } as? JsonPrimitive)?.takeIf { it.isString }?.content?.startsWith("Unknown request tag") == true
    }
}
