package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.PR_ARTIFACT_MARKDOWN_LIMIT
import com.tajchert.trefoil.core.model.PR_ARTIFACT_SOURCE_LIMIT
import com.tajchert.trefoil.core.model.PrArtifact
import com.tajchert.trefoil.core.model.PrArtifactsPage
import com.tajchert.trefoil.core.model.PrBrowseFailure
import com.tajchert.trefoil.core.model.PrChecksState
import com.tajchert.trefoil.core.model.PrLink
import com.tajchert.trefoil.core.model.PrListEntry
import com.tajchert.trefoil.core.model.PrListPage
import com.tajchert.trefoil.core.model.PrListProjectError
import com.tajchert.trefoil.core.model.PrListProvider
import com.tajchert.trefoil.core.model.PrListQuery
import com.tajchert.trefoil.core.model.PrListState
import com.tajchert.trefoil.core.model.PrMergeQueue
import com.tajchert.trefoil.core.model.PrMergeQueueState
import com.tajchert.trefoil.core.model.PrMergeability
import com.tajchert.trefoil.core.model.PrReviewDecision
import com.tajchert.trefoil.core.model.PrState
import com.tajchert.trefoil.core.model.PrUnavailableReason
import com.tajchert.trefoil.core.model.PullRequestBrowseException
import com.tajchert.trefoil.core.model.PullRequestKey
import com.tajchert.trefoil.core.model.sortedForList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/* Pull request list, artifacts and link RPCs from T3 Code `packages/contracts` (`pullRequest.ts`, `rpc.ts`
 * `pullRequests.list` / `pullRequests.artifacts`) at upstream 53262fd9d93 (MIT). Contract: protocol/PULL_REQUEST_LIST.md.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 *
 * Reads only. Nothing here logs or keeps PR titles, bodies, artifact text or host error text in an exception message.
 */

internal const val PR_LIST_TAG = "pullRequests.list"
internal const val PR_ARTIFACTS_TAG = "pullRequests.artifacts"

/** Upstream `PullRequestListInput.query` cap and `limit` range. */
internal const val PR_LIST_QUERY_MAX = 200
internal const val PR_LIST_LIMIT_MAX = 500

private fun JsonObject.items(key: String): List<JsonObject> = (get(key) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

/** `pullRequests.list` input. [cursors] are the previous page's `nextCursors`, sent back untouched. */
internal fun prListPayload(query: PrListQuery, cursors: Map<String, String>?, limit: Int): JsonObject = buildJsonObject {
    put("state", query.state.wire)
    put("involvement", query.involvement.wire)
    query.projectId?.takeIf { it.isNotBlank() }?.let { put("projectId", it) }
    put("limit", limit.coerceIn(1, PR_LIST_LIMIT_MAX))
    if (!cursors.isNullOrEmpty()) put("cursors", buildJsonObject { cursors.forEach { (key, value) -> put(key, value) } })
    query.search.trim().take(PR_LIST_QUERY_MAX).takeIf { it.isNotEmpty() }?.let { put("query", it) }
}

/**
 * The input that finds a project for a pasted [link]: the cheapest list on its host. `state: all`, so a repository whose pull
 * requests are all closed still answers with an entry, and `limit` 1 is per repository.
 */
internal fun prLinkPayload(link: PrLink): JsonObject =
    JsonObject(prListPayload(PrListQuery(state = PrListState.All), cursors = null, limit = 1) + ("host" to JsonPrimitive(link.host)))

/** `pullRequests.artifacts` input: the PR ref plus `page`, `headSha`, or the `html {number, updatedAt}` request. */
internal fun prArtifactsPayload(key: PullRequestKey, page: Int, headSha: String?, html: Pair<Int, String>? = null): JsonObject = buildJsonObject {
    putRef(key)
    put("page", page.coerceAtLeast(1))
    headSha?.takeIf { it.isNotBlank() }?.let { put("headSha", it) }
    if (html != null) put("html", buildJsonObject { put("number", html.first); put("updatedAt", html.second) })
}

private fun unreadable(): Nothing = throw PullRequestBrowseException(PrBrowseFailure.Unavailable, "The server sent an unreadable pull request list")

/**
 * `PullRequestListResult`. Lenient: an entry missing identity fields or with an unknown state is skipped (additive
 * upstream values), unknown fields are ignored, absent `truncated`/`nextCursors` read as false/empty. Entries come
 * back sorted for display.
 */
internal fun decodePrListPage(reply: JsonElement): PrListPage {
    val root = reply as? JsonObject ?: unreadable()
    val entries = root.items("entries").mapNotNull(::decodePrListEntry).sortedForList()
    val providers = root.items("providers").mapNotNull { provider ->
        val host = provider.str("host")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        PrListProvider(
            host = host,
            kind = provider.str("kind").orEmpty(),
            projectIds = provider.prTexts("projectIds").orEmpty(),
            configured = provider.prFlag("configured") == true,
            detail = provider.str("detail"),
        )
    }
    val errors = root.items("errors").mapNotNull { error ->
        val projectId = error.str("projectId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        PrListProjectError(projectId, error.str("projectTitle").orEmpty(), error.str("message").orEmpty())
    }
    val cursors = (root["nextCursors"] as? JsonObject)?.mapNotNull { (key, value) ->
        (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.let { key to it.content }
    }?.toMap().orEmpty()
    return PrListPage(entries, providers, errors, truncated = root.prFlag("truncated") == true, nextCursors = cursors)
}

private fun decodePrListEntry(entry: JsonObject): PrListEntry? {
    val projectId = entry.str("projectId")?.takeIf { it.isNotBlank() } ?: return null
    val repository = entry.str("repository")?.takeIf { it.isNotBlank() } ?: return null
    val number = entry.prCount("number")?.takeIf { it > 0 } ?: return null
    val state = PrState.fromWire(entry.str("state")) ?: return null
    val title = entry.str("title")?.takeIf { it.isNotBlank() } ?: return null
    return PrListEntry(
        key = PullRequestKey(projectId, entry.str("host")?.takeIf { it.isNotBlank() }, repository, number),
        projectTitle = entry.str("projectTitle").orEmpty(),
        url = entry.str("url").orEmpty(),
        title = title,
        author = (entry["author"] as? JsonObject)?.let(::decodeActor),
        headRef = entry.str("headBranch").orEmpty(),
        baseRef = entry.str("baseBranch").orEmpty(),
        state = state,
        isDraft = entry.prFlag("isDraft") == true,
        mergeability = PrMergeability.fromWire(entry.str("mergeability")),
        createdAt = entry.str("createdAt").orEmpty(),
        updatedAt = entry.str("updatedAt").orEmpty(),
        viewerReviewRequested = entry.prFlag("viewerReviewRequested") == true,
        labels = entry.items("labels").mapNotNull { it.str("name")?.takeIf { name -> name.isNotBlank() } },
        reviewDecision = PrReviewDecision.fromWire(entry.str("reviewDecision")),
        checksState = PrChecksState.fromWire(entry.str("checksState")),
    )
}

/** `PullRequestMergeQueueEntry` (`mergeQueue` of a summary or detail); null when absent, `null` or of an unknown state. */
internal fun decodeMergeQueue(element: JsonElement?): PrMergeQueue? {
    val obj = element as? JsonObject ?: return null
    val state = PrMergeQueueState.fromWire(obj.str("state")) ?: return null
    return PrMergeQueue(state, obj.prCount("position")?.coerceAtLeast(0) ?: 0)
}

/** `PullRequestArtifacts` (page form). An item without a positive number is skipped. */
internal fun decodePrArtifactsPage(reply: JsonElement): PrArtifactsPage {
    val root = reply as? JsonObject ?: throw PullRequestBrowseException(PrBrowseFailure.Unavailable, "The server sent unreadable artifacts")
    val items = root.items("items").mapNotNull { item ->
        val number = item.prCount("number")?.takeIf { it > 0 } ?: return@mapNotNull null
        val markdown = item.str("markdown")
        PrArtifact(
            number = number,
            name = item.str("name")?.takeIf { it.isNotBlank() } ?: "Artifact $number",
            author = item.str("author")?.takeIf { it.isNotBlank() },
            commitSha = item.str("commitSha")?.takeIf { it.isNotBlank() },
            markdown = markdown?.clip(PR_ARTIFACT_MARKDOWN_LIMIT),
            markdownTruncated = markdown != null && markdown.length > PR_ARTIFACT_MARKDOWN_LIMIT,
            htmlUpdatedAt = item.str("htmlUpdatedAt")?.takeIf { it.isNotBlank() },
        )
    }
    return PrArtifactsPage(items, hasNextPage = root.prFlag("hasNextPage") == true)
}

/** `PullRequestArtifacts.html` of a `html {number, updatedAt}` request; absent means the artifact changed or is gone. */
internal fun decodePrHtmlArtifact(reply: JsonElement): String =
    (reply as? JsonObject)?.str("html")?.clip(PR_ARTIFACT_SOURCE_LIMIT + 1) ?: throw PullRequestBrowseException(PrBrowseFailure.NotFound, "That artifact changed; reload the list")

/**
 * The project to read a pasted [link] through, from the list of its host: the project of an entry of the same repository,
 * else the first of a provider on the host (`providers[].projectIds`, only set for some hosts), else that of any entry on
 * the host, else that of a project that failed to list (the panel then shows why). Hosts match case-insensitively, with or
 * without a port.
 */
internal fun resolvePrLink(page: PrListPage, link: PrLink): PullRequestKey {
    val host = link.host.lowercase()
    val bare = host.substringBefore(':')
    fun same(candidate: String?): Boolean = candidate != null && candidate.lowercase().let { it == host || it.substringBefore(':') == bare }
    val onHost = page.entries.filter { same(it.key.host) }
    // `errors[]` names no host: it only counts when the server honoured the `host` filter.
    val hostOnly = page.providers.isNotEmpty() && page.providers.all { same(it.host) }
    val projectId = onHost.firstOrNull { it.key.repository.equals(link.repository, ignoreCase = true) }?.key?.projectId
        ?: page.providers.firstOrNull { same(it.host) && it.projectIds.isNotEmpty() }?.projectIds?.first()
        ?: onHost.firstOrNull()?.key?.projectId
        ?: page.errors.firstOrNull()?.projectId?.takeIf { hostOnly }
        ?: throw PullRequestBrowseException(PrBrowseFailure.NoProject, "No project on this server uses ${link.host}", page)
    return PullRequestKey(projectId, link.host, link.repository, link.number)
}

/** A typed server `Fail` as a [PullRequestBrowseException]; the server's own text (it names repositories) is dropped. */
internal fun prBrowseRejection(failure: PrRpcFailure): PullRequestBrowseException {
    // A list that no host could answer still says why, per host and project (`PullRequestUnavailableError.listResult`).
    val listResult = (failure.body["listResult"] as? JsonObject)?.let(::decodePrListPage)
    fun failed(kind: PrBrowseFailure, message: String) = PullRequestBrowseException(kind, message, listResult)
    return when {
        failure.errorTag == PullRequestReads.UNAVAILABLE_TAG ->
            failed(PrBrowseFailure.Unavailable, PullRequestReads.unavailableMessage(PrUnavailableReason.fromWire(failure.body.str("reason"))))
        failure.errorTag == "EnvironmentAuthorizationError" -> failed(PrBrowseFailure.Rejected, "This machine does not allow reading pull requests")
        failure.errorTag == PullRequestReads.OPERATION_TAG && failure.body.str("reason") == "not-found" ->
            failed(PrBrowseFailure.NotFound, "Pull request not found")
        failure.errorTag == PullRequestReads.OPERATION_TAG -> failed(PrBrowseFailure.Rejected, "The code host refused this request")
        else -> failed(PrBrowseFailure.Rejected, "The server refused this request")
    }
}

/** Runs one read through [transport]; every failure becomes a [PullRequestBrowseException] and nothing is retried. */
internal suspend fun prBrowseRead(transport: PullRequestTransport, tag: String, payload: JsonObject): JsonElement {
    if (!transport.isLive()) throw PullRequestBrowseException(PrBrowseFailure.Offline, "Reconnect to read pull requests")
    return try {
        transport.request(tag, payload)
    } catch (failure: PrRpcFailure) {
        throw prBrowseRejection(failure)
    } catch (_: PrRequestNotSent) {
        throw PullRequestBrowseException(PrBrowseFailure.Offline, "Reconnect to read pull requests")
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw PullRequestBrowseException(PrBrowseFailure.Unanswered, "The server did not answer; try again")
    }
}

/** At most [limit] characters. */
private fun String.clip(limit: Int): String = if (length <= limit) this else take(limit)

private fun JsonObject.prFlag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.booleanOrNull
private fun JsonObject.prCount(key: String): Int? = (get(key) as? JsonPrimitive)?.takeUnless { it is kotlinx.serialization.json.JsonNull || it.isString }?.intOrNull
private fun JsonObject.prTexts(key: String): List<String>? = (get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
