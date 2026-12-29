package com.tajchert.trefoil.ui

import androidx.compose.runtime.compositionLocalOf

/**
 * A link to a T3 thread (T3 `shared/threadLinks`): `t3-thread://v1/<thread>`, `t3-thread://v2/<environment>/<thread>` or
 * `https://app.t3.codes/threads/<environment>/<thread>`. A null [environmentId] means the message's own environment.
 */
internal data class ThreadLink(val environmentId: String?, val threadId: String, val hostedUrl: String? = null) {
    /** The ids the link can name: as written, then percent-decoded for custom-scheme links. */
    val threadIds: List<String> get() =
        if (hostedUrl != null) listOf(threadId) else listOfNotNull(threadId, percentDecoded(threadId)?.takeIf(::isId)).distinct()
}

/**
 * Opens a thread link inside the app. Null where threads cannot be opened: a `t3-thread:` link is then plain text. Agent
 * text is untrusted, so such a link never reaches the platform's URI handler.
 */
internal val LocalThreadLinks = compositionLocalOf<((ThreadLink) -> Unit)?> { null }

/**
 * Follows [link] from a conversation on [owner]'s machine. A hosted link to another machine, or to a thread that cannot
 * be opened here, goes to the browser with exactly the URL that was validated; a `t3-thread:` link only says why.
 */
internal suspend fun followThreadLink(
    link: ThreadLink,
    owner: String?,
    isArchived: (ids: List<String>) -> Boolean,
    open: suspend (environmentId: String, threadId: String) -> Boolean,
    say: suspend (String) -> Unit,
    browse: (url: String) -> Unit,
) {
    val ids = link.threadIds
    val problem = when {
        owner == null || (link.environmentId != null && link.environmentId != owner) -> "That thread is on another machine"
        isArchived(ids) -> "That thread is archived"
        // A slim shell leaves older threads out, so the server is asked before giving up.
        ids.any { open(owner, it) } -> return
        else -> "Could not open that thread"
    }
    link.hostedUrl?.let(browse) ?: say(problem)
}

private const val V1_PREFIX = "t3-thread://v1/"
private const val V2_PREFIX = "t3-thread://v2/"
private const val HOSTED_PREFIX = "https://app.t3.codes/threads/"
private const val HOSTED_SEGMENT = "[A-Za-z0-9_%-]+(?:\\.+[A-Za-z0-9_%-]+)*"
private val hostedPath = Regex("($HOSTED_SEGMENT)/($HOSTED_SEGMENT)")

internal fun parseThreadLink(href: String): ThreadLink? = when {
    href.startsWith(HOSTED_PREFIX) -> hostedPath.matchEntire(href.removePrefix(HOSTED_PREFIX))?.let { match ->
        val environment = percentDecoded(match.groupValues[1])?.takeIf(::isId)
        val thread = percentDecoded(match.groupValues[2])?.takeIf(::isId)
        if (environment == null || thread == null) null else ThreadLink(environment, thread, hostedUrl = href)
    }
    href.startsWith(V1_PREFIX) -> href.removePrefix(V1_PREFIX).takeIf(::isId)?.let { ThreadLink(null, it) }
    href.startsWith(V2_PREFIX) -> {
        val path = href.removePrefix(V2_PREFIX)
        val environment = path.substringBefore('/', "")
        val thread = path.substringAfter('/', "")
        if (isId(environment) && isId(thread)) ThreadLink(environment, thread) else null
    }
    else -> null
}

private fun isId(value: String) = value.isNotBlank() && value == value.trim()

/** Null for a malformed escape. A `+` stays a `+`, as in `decodeURIComponent`. */
private fun percentDecoded(value: String): String? =
    try { java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") } catch (_: IllegalArgumentException) { null }
