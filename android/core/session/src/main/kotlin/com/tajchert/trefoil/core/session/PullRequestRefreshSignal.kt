/*
 * Scope matching adapted from T3 Code's `pullRequestRefreshMatchesRef` and `appendPullRequestRefreshLog`
 * (packages/client-runtime/src/state/pullRequests.ts, pullRequestRefreshes.ts at 53262fd9d93, MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.PullRequestKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** `pullRequests.subscribeRefreshes` input: `scoped: true` asks for [PullRequestRefreshSignal] objects (eb1265b8e58). */
internal val PULL_REQUEST_REFRESHES_INPUT: JsonObject = buildJsonObject { put("scoped", true) }

/** Upstream `PullRequestRefreshRepository`. */
data class PullRequestRefreshRepository(val host: String, val repository: String)

/** Upstream `PullRequestRefreshReference` (a `PullRequestRef`): only the fields scope matching reads. */
data class PullRequestRefreshReference(val projectId: String?, val host: String?, val repository: String, val number: Int)

/** Upstream `PullRequestRefreshScope`. Every field is optional; an absent scope matches every PR. */
data class PullRequestRefreshScope(
    val projectId: String? = null,
    val projectIds: List<String>? = null,
    val repositories: List<PullRequestRefreshRepository>? = null,
    val reference: PullRequestRefreshReference? = null,
)

/**
 * One `pullRequests.subscribeRefreshes` value. Older servers (or a server ignoring `scoped`) send a bare revision
 * integer, decoded as a signal without [scope], which matches every watched PR, as before.
 */
data class PullRequestRefreshSignal(
    val revision: Long,
    val streamId: String? = null,
    val scope: PullRequestRefreshScope? = null,
    val reason: String? = null,
) {
    /** Upstream `pullRequestRefreshMatchesRef` with no resolved serving project. */
    fun matches(key: PullRequestKey): Boolean {
        val scope = scope ?: return true
        scope.reference?.let { reference ->
            if (reference.number != key.number) return false
            if (sameRepository(reference.host, reference.repository, key.host, key.repository)) return true
            return scope.repositories?.any { sameRepository(it.host, it.repository, key.host, key.repository) } == true
        }
        if (scope.repositories?.any { sameRepository(it.host, it.repository, key.host, key.repository) } == true) return true
        if (scope.projectIds != null || scope.projectId != null) {
            val projectMatches = scope.projectIds?.contains(key.projectId) ?: (scope.projectId == key.projectId)
            if (projectMatches) return true
            // Trefoil never knows the serving project, so cross-project reads match any same-host refresh.
            val host = key.host?.let(::canonicalHost) ?: return false
            val repositories = scope.repositories
            return repositories.isNullOrEmpty() || repositories.any { canonicalHost(it.host) == host }
        }
        return true
    }

    /** True when the signal repeats [previous] exactly (a quiet reconnect replay): nothing to refetch. */
    fun replays(previous: PullRequestRefreshSignal?): Boolean =
        previous != null && previous == this

    /**
     * True when signals between [previous] and this one may have been missed (first signal past revision 1, a new
     * server stream, a reset or a gap), so every watched PR refetches regardless of [scope].
     */
    fun missedSince(previous: PullRequestRefreshSignal?): Boolean =
        if (previous == null) revision > 1
        else streamId != previous.streamId || revision <= previous.revision || revision > previous.revision + 1

    companion object {
        private fun sameRepository(leftHost: String?, leftRepository: String, rightHost: String?, rightRepository: String): Boolean {
            if (!leftRepository.equals(rightRepository, ignoreCase = true)) return false
            return leftHost == null || rightHost == null || canonicalHost(leftHost) == canonicalHost(rightHost)
        }

        /**
         * Upstream `canonicalRepositoryKey` of the GitLab and Bitbucket source controls: an SSH alias host names the same
         * repositories as the web host (`altssh.gitlab.com` → `gitlab.com`; `ssh.` / `altssh.bitbucket.org` →
         * `bitbucket.org`), so a refresh scoped to one matches a PR known by the other.
         */
        internal fun canonicalHost(host: String): String = when (val lower = host.lowercase()) {
            "altssh.gitlab.com" -> "gitlab.com"
            "ssh.bitbucket.org", "altssh.bitbucket.org" -> "bitbucket.org"
            else -> lower
        }

        /** Decodes `Union(NonNegativeInt, PullRequestRefreshEvent)`; null for anything else (ignored, never logged). */
        fun decode(value: JsonElement): PullRequestRefreshSignal? {
            if (value is JsonPrimitive) {
                if (value.isString || value is JsonNull) return null
                return value.longOrNull?.takeIf { it >= 0 }?.let { PullRequestRefreshSignal(it) }
            }
            val obj = value as? JsonObject ?: return null
            val revision = obj.long("revision")?.takeIf { it >= 0 } ?: return null
            return PullRequestRefreshSignal(
                revision = revision,
                streamId = obj.text("streamId"),
                scope = (obj["scope"] as? JsonObject)?.let(::decodeScope),
                reason = obj.text("reason"),
            )
        }

        private fun decodeScope(obj: JsonObject) = PullRequestRefreshScope(
            projectId = obj.text("projectId"),
            projectIds = (obj["projectIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
            repositories = (obj["repositories"] as? JsonArray)?.mapNotNull { entry ->
                val repo = entry as? JsonObject ?: return@mapNotNull null
                PullRequestRefreshRepository(repo.text("host") ?: return@mapNotNull null, repo.text("repository") ?: return@mapNotNull null)
            },
            reference = (obj["reference"] as? JsonObject)?.let { ref ->
                val repository = ref.text("repository") ?: return@let null
                val number = (ref["number"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return@let null
                PullRequestRefreshReference(ref.text("projectId"), ref.text("host"), repository, number)
            },
        )

        private fun JsonObject.text(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull
        private fun JsonObject.long(key: String): Long? =
            (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.longOrNull
    }
}
