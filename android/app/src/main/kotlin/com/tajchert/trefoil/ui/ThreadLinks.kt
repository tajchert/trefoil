package com.tajchert.trefoil.ui

import androidx.compose.runtime.compositionLocalOf

/**
 * A link to a T3 thread (T3 `shared/threadLinks`): `t3-thread://v1/<thread>`, `t3-thread://v2/<environment>/<thread>` or
 * `https://app.t3.codes/threads/<environment>/<thread>`. A null [environmentId] means the message's own environment.
 */
internal data class ThreadLink(val environmentId: String?, val threadId: String, val hosted: Boolean = false) {
    /** The ids the link can name: as written, then percent-decoded for custom-scheme links. */
    val threadIds: List<String> get() =
        if (hosted) listOf(threadId) else listOfNotNull(threadId, percentDecoded(threadId)?.takeIf(::isId)).distinct()
}

/**
 * Opens a thread link inside the app. Null where threads cannot be opened: a `t3-thread:` link is then plain text. Agent
 * text is untrusted, so such a link never reaches the platform's URI handler.
 */
internal val LocalThreadLinks = compositionLocalOf<((ThreadLink) -> Unit)?> { null }

private const val V1_PREFIX = "t3-thread://v1/"
private const val V2_PREFIX = "t3-thread://v2/"
private const val HOSTED_PREFIX = "https://app.t3.codes/threads/"
private const val HOSTED_SEGMENT = "[A-Za-z0-9_%-]+(?:\\.+[A-Za-z0-9_%-]+)*"
private val hostedPath = Regex("($HOSTED_SEGMENT)/($HOSTED_SEGMENT)")

internal fun parseThreadLink(href: String): ThreadLink? = when {
    href.startsWith(HOSTED_PREFIX) -> hostedPath.matchEntire(href.removePrefix(HOSTED_PREFIX))?.let { match ->
        val environment = percentDecoded(match.groupValues[1])?.takeIf(::isId)
        val thread = percentDecoded(match.groupValues[2])?.takeIf(::isId)
        if (environment == null || thread == null) null else ThreadLink(environment, thread, hosted = true)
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
