package com.tajchert.trefoil.core.model

// Adapted from T3 Code (MIT) packages/contracts pullRequest.ts (`PullRequestListInput`, `PullRequestListResult`,
// `PullRequestArtifacts`, `PullRequestMergeQueueEntry`) @ 53262fd9d93. Contract: protocol/PULL_REQUEST_LIST.md.
// Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.

/** Upstream `PullRequestListState`. */
enum class PrListState(val wire: String) { Open("open"), Closed("closed"), Merged("merged"), All("all") }

/** Upstream `PullRequestInvolvement`. */
enum class PrInvolvement(val wire: String) { All("all"), Reviewing("reviewing"), Authored("authored") }

/**
 * One list request. [projectId] narrows to one project (null: every project of the environment); [search] is the
 * free-text `query` (trimmed, at most 200 characters on the wire).
 */
data class PrListQuery(
    val state: PrListState = PrListState.Open,
    val involvement: PrInvolvement = PrInvolvement.All,
    val projectId: String? = null,
    val search: String = "",
)

/** Upstream `PullRequestListEntry`, without stack, visibility, avatars or the unfetched line counts. */
data class PrListEntry(
    val key: PullRequestKey,
    val projectTitle: String,
    val url: String,
    val title: String,
    val author: PrActor?,
    val headRef: String,
    val baseRef: String,
    val state: PrState,
    val isDraft: Boolean,
    val mergeability: PrMergeability,
    /** ISO-8601; sorts lexicographically. */
    val createdAt: String,
    val updatedAt: String,
    val viewerReviewRequested: Boolean,
    val labels: List<String>,
    val reviewDecision: PrReviewDecision?,
    val checksState: PrChecksState?,
) {
    /** What the panel shows before `detail` arrives. */
    fun snapshot(): PrSnapshot = PrSnapshot(
        state = state, title = title, headRef = headRef, baseRef = baseRef, isDraft = isDraft, updatedAt = updatedAt,
        author = author, reviewDecision = reviewDecision, checksState = checksState, mergeability = mergeability,
    )
}

/** Upstream `PullRequestProviderSummary`: a code host the environment's projects use. */
data class PrListProvider(val host: String, val kind: String, val projectIds: List<String>, val configured: Boolean, val detail: String?)

/** Upstream `PullRequestListProjectError`: one project failed, the others still answered. */
data class PrListProjectError(val projectId: String, val projectTitle: String, val message: String)

/** Upstream `PullRequestListResult`. [nextCursors] is empty on the last page; entries must be re-sorted after appending. */
data class PrListPage(
    val entries: List<PrListEntry>,
    val providers: List<PrListProvider>,
    val errors: List<PrListProjectError>,
    val truncated: Boolean,
    val nextCursors: Map<String, String>,
) {
    val hasMore: Boolean get() = nextCursors.isNotEmpty()
}

/** Newest activity first, then host, repository and number so equal timestamps stay stable across pages. */
fun List<PrListEntry>.sortedForList(): List<PrListEntry> =
    sortedWith(compareByDescending<PrListEntry> { it.updatedAt }.thenBy { it.key.host.orEmpty() }.thenBy { it.key.repository }.thenByDescending { it.key.number })

/** Upstream `PullRequestMergeQueueEntry`: queued PRs also count as auto-merge. */
data class PrMergeQueue(val state: PrMergeQueueState, val position: Int)

enum class PrMergeQueueState(val wire: String) {
    Queued("queued"), AwaitingChecks("awaiting-checks"), Mergeable("mergeable"), Unmergeable("unmergeable"), Locked("locked");
    companion object { fun fromWire(value: String?): PrMergeQueueState? = entries.firstOrNull { it.wire == value } }
}

/** One item of `pullRequests.artifacts`. [markdown] is null for artifacts only the host can open (or HTML ones: see [htmlUpdatedAt]). */
data class PrArtifact(
    val number: Int,
    val name: String,
    val author: String?,
    val commitSha: String?,
    val markdown: String?,
    /** Set on HTML artifacts: fetch the source with `{number, updatedAt}`. */
    val htmlUpdatedAt: String? = null,
    /** [markdown] was cut at [PR_ARTIFACT_MARKDOWN_LIMIT]. */
    val markdownTruncated: Boolean = false,
) {
    val isExpandable: Boolean get() = markdown != null || htmlUpdatedAt != null
}

data class PrArtifactsPage(val items: List<PrArtifact>, val hasNextPage: Boolean)

/** HTML artifact source shown past this many characters is dropped (the reader keeps one extra character to mark the cut). */
const val PR_ARTIFACT_SOURCE_LIMIT = 20_000

/** Most characters of one artifact's markdown that are kept and rendered. */
const val PR_ARTIFACT_MARKDOWN_LIMIT = 40_000

/** A pull request address read from a pasted link: the code host authority, repository path and number. */
data class PrLink(val host: String, val repository: String, val number: Int)

enum class PrBrowseFailure { NotSupported, Offline, NoProject, NotFound, Unavailable, Rejected, Unanswered }

/**
 * A PR list, artifacts or link read failed; the message is safe to show (it never carries host text or PR content).
 * [listResult] is the partial `pullRequests.list` result a failure carried (`providers[].detail`, `errors[]`): host text for
 * the screen only, never for logs or the message.
 */
class PullRequestBrowseException(val failure: PrBrowseFailure, message: String, val listResult: PrListPage? = null) : IllegalStateException(message)

/**
 * Reads a pull request link of GitHub (`/o/r/pull/N`), GitLab (`/g/.../r/-/merge_requests/N`), Bitbucket
 * (`/w/r/pull-requests/N`) or Forgejo (`/o/r/pulls/N`) style, with or without a trailing tab (`/files`). Null for anything
 * else (not http(s), a `user@` authority, a `.`/`..` segment, another path, a number that is not positive ASCII digits);
 * Azure DevOps links are not recognised.
 */
fun parsePullRequestUrl(input: String): PrLink? {
    val text = input.trim()
    if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() } || text.length > 2000) return null
    val uri = try { java.net.URI(text) } catch (_: Exception) { return null }
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
    // `https://github.com@evil.example/...` names evil.example, not the host it appears to.
    if (uri.rawUserInfo != null) return null
    val hostName = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val host = if (uri.port > 0 && uri.port != 80 && uri.port != 443) "$hostName:${uri.port}" else hostName
    val segments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
    if (segments.any { it == "." || it == ".." }) return null
    // The marker is the last one in the path: a repository path (GitLab subgroups) may hold anything before it.
    for (i in segments.indices.reversed()) {
        val number = segments.getOrNull(i + 1)?.takeIf { digits -> digits.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it > 0 } ?: continue
        val gitlab = segments[i] == "merge_requests" && segments.getOrNull(i - 1) == "-"
        val plain = segments[i] in setOf("pull", "pull-requests", "pulls")
        if (!gitlab && !plain) continue
        val repoSegments = segments.subList(0, if (gitlab) i - 1 else i)
        if (repoSegments.size < 2) continue
        if (!gitlab && repoSegments.size != 2) continue
        return PrLink(host, repoSegments.joinToString("/").removeSuffix(".git"), number)
    }
    return null
}
