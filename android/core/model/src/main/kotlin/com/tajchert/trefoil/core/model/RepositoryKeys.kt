package com.tajchert.trefoil.core.model

/* Repository keys adapted from T3 Code `packages/shared/src/git.ts` (`parseGitRemoteRepository`, `normalizeGitRemoteUrl`,
 * `canonicalRepositoryPath`), `packages/source-control-core/src/shared/definition.ts` (`repositoryKeyFromRemote`) and the
 * GitLab, Bitbucket and Azure DevOps definitions' host spellings (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/**
 * The key T3 stores as a project's `repositoryIdentity.canonicalKey`: `host/path`, lower case, no scheme, port, user or
 * `.git`, so `https://github.com/Octo/Demo.git`, `ssh://git@github.com/octo/demo` and `git@github.com:octo/demo` share one.
 */
object RepositoryKeys {
    private val URL_SCHEME = Regex("^(?:ssh|https?|git)://", RegexOption.IGNORE_CASE)
    private val URL_PARTS = Regex("^[a-z][a-z0-9+.-]*://(?:[^/?#@]*@)?(\\[[^\\]/?#]*\\]|[^:/?#]*)(?::[0-9]*)?([^?#]*)")
    private val SCP = Regex("^(?:[^-@/\\\\:\\s][^/\\\\:\\s]*@)?(\\[[0-9a-f:.]+\\]|[^@:/\\\\\\s\\[\\]]+):/?((?:[^/\\s]| )+(?:/+(?:[^/\\s]| )+)+)$")
    private val ANY_URL = Regex("^([a-z][a-z0-9+.-]*)://(?:([^/?#]*)@)?([^?#]*)")
    private val GIT_SUFFIX = Regex("\\.git$", RegexOption.IGNORE_CASE)
    private val GITLAB_ALT_SSH = Regex("^altssh\\.gitlab\\.com/(.+)$")
    private val BITBUCKET_SSH = Regex("^(?:alt)?ssh\\.bitbucket\\.org/([^/]+/[^/]+)$")
    private val AZURE_SSH = Regex("^(ssh\\.dev\\.azure\\.com|vs-ssh\\.visualstudio\\.com)/v3/([^/]+)/([^/]+)/([^/]+)$")

    /** T3 `sourceControlClients.repositoryKeyFromRemote`: [normalize] in the spelling the remote's host uses on the web. */
    fun fromRemote(remoteUrl: String): String {
        val key = normalize(remoteUrl)
        val written = parse(remoteUrl, keepGitSuffix = true) ?: return key
        return hostSpelling("${written.first}/${written.second}") ?: key
    }

    /** Whether a project's stored key names the repository of [remoteUrl]. Blank keys never match. */
    fun sameRepository(canonicalKey: String?, remoteUrl: String): Boolean =
        !canonicalKey.isNullOrBlank() && remoteUrl.isNotBlank() && canonicalKey.trim().lowercase() == fromRemote(remoteUrl)

    /** T3 `normalizeGitRemoteUrl`: `host/path` for a remote that names a host, else the remote itself without credentials. */
    fun normalize(value: String): String {
        parse(value)?.let { (host, path) -> return "$host/$path" }
        val remote = lowerCaseRemote(value)
        val match = ANY_URL.find(remote) ?: return remote
        val scheme = match.groupValues[1]
        val userinfo = match.groupValues[2]
        val rest = match.groupValues[3]
        val user = userinfo.substringBefore(':')
        return lowerCaseRemote("$scheme://${if (scheme == "ssh" && user.isNotEmpty()) "$user@" else ""}$rest")
    }

    /** T3 `parseGitRemoteRepository`: (host, path) lower case without a port, or null for a remote that names no host. */
    fun parse(value: String, keepGitSuffix: Boolean = false): Pair<String, String>? {
        val drop: (String) -> String = if (keepGitSuffix) { p -> p } else ::stripGitSuffix
        val normalized = lowerCaseRemote(value, keepSuffix = true)
        if (URL_SCHEME.containsMatchIn(normalized)) {
            val match = URL_PARTS.find(value.trim().lowercase()) ?: return null
            val host = match.groupValues[1]
            val path = canonicalPath(match.groupValues[2].trimEnd('/'))
            val segments = path.split('/').filter { it.isNotEmpty() }
            return if (host.isNotEmpty() && segments.size > 1) host to drop(segments.joinToString("/")).trimEnd('/') else null
        }
        // A userless one-letter prefix is a Windows drive, not an SCP host.
        if (Regex("^[a-z]:", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) return null
        val match = SCP.find(normalized) ?: return null
        // An IPv6 host keeps its brackets, as the URL branch spells it.
        val host = match.groupValues[1]
        val path = drop(canonicalPath(match.groupValues[2].replace(Regex("/+"), "/"))).trimEnd('/')
        return host to path
    }

    /** T3 `canonicalRepositoryPath`: each segment decoded, lower-cased and re-escaped like `encodeURIComponent`. */
    fun canonicalPath(path: String): String = path.split('/').joinToString("/") { segment ->
        val decoded = percentDecode(segment) ?: return@joinToString segment.lowercase()
        encodeUriComponent(decoded.lowercase()).lowercase()
    }

    /** Hosts that spell a repository differently over SSH (GitLab alt-SSH, Bitbucket Cloud SSH, Azure DevOps). */
    private fun hostSpelling(key: String): String? {
        GITLAB_ALT_SSH.find(key)?.let { return "gitlab.com/${it.groupValues[1]}".replace(GIT_SUFFIX, "") }
        BITBUCKET_SSH.find(key)?.let { return "bitbucket.org/${it.groupValues[1]}".replace(GIT_SUFFIX, "") }
        AZURE_SSH.find(key)?.let { m ->
            val (host, organization, project, repository) = m.destructured
            return if (host == "ssh.dev.azure.com") "dev.azure.com/$organization/$project/_git/$repository"
            else "$organization.visualstudio.com/$project/_git/$repository"
        }
        // Azure takes a name as written, so its keys keep the `.git` other hosts drop.
        val host = key.substringBefore('/')
        if (host == "dev.azure.com" || host.endsWith(".visualstudio.com")) return key
        return null
    }

    private fun stripGitSuffix(path: String) = path.replace(GIT_SUFFIX, "")
    private fun lowerCaseRemote(value: String, keepSuffix: Boolean = false): String {
        val trimmed = value.trim().trimEnd('/')
        return (if (keepSuffix) trimmed else stripGitSuffix(trimmed)).lowercase()
    }

    private fun percentDecode(value: String): String? {
        if ('%' !in value) return value
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%') {
                if (i + 2 >= value.length) return null
                val byte = value.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
                bytes.write(byte); i += 3
            } else { bytes.write(c.toString().toByteArray(Charsets.UTF_8)); i++ }
        }
        val decoder = Charsets.UTF_8.newDecoder()
        return try { decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString() } catch (_: java.nio.charset.CharacterCodingException) { null }
    }

    private const val UNESCAPED = "-_.!~*'()"
    private fun encodeUriComponent(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = (byte.toInt() and 0xff).toChar()
            if ((c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c in UNESCAPED) append(c)
            else append('%').append("%02X".format(byte.toInt() and 0xff))
        }
    }
}
