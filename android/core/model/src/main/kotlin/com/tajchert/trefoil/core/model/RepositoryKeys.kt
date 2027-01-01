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
    private val URL_PARTS = Regex("^[a-z][a-z0-9+.-]*://(?:[^/?#]*@)?(\\[[^\\]/?#]*\\]|[^:/?#]*)(?::[0-9]*)?([^?#]*)")
    private val SCP = Regex("^(?:[^-@/\\\\:\\s][^/\\\\:\\s]*@)?(\\[[0-9a-f:.]+\\]|[^@:/\\\\\\s\\[\\]]+):/?((?:[^/\\s]| )+(?:/+(?:[^/\\s]| )+)+)$")
    private val NATIVE_AUTHORITY = Regex("^(?:ssh|git)://[^/]+", RegexOption.IGNORE_CASE)
    private val PATH_SEPARATORS = Regex("(?:%2f|/)+", RegexOption.IGNORE_CASE)
    private val STRAY_PERCENT = Regex("%(?![0-9a-fA-F]{2})")
    private val ANY_URL = Regex("^([a-z][a-z0-9+.-]*)://(?:([^/?#]*)@)?([^?#]*)")
    private val TRAILING_IPV4 = Regex("^(.*:)([0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+)$")
    private val IPV6_PIECE = Regex("[0-9a-f]{1,4}")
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
        val remote = normalizeForParsing(value)
        val match = ANY_URL.find(remote) ?: return stripGitSuffix(remote)
        val scheme = match.groupValues[1]
        val userinfo = match.groupValues[2]
        val rest = match.groupValues[3]
        val user = userinfo.substringBefore(':')
        // `.git` comes off once: a repository may itself be named `repo.git`, or live in an `app/.git` folder.
        return stripGitSuffix(normalizeForParsing("$scheme://${if (scheme == "ssh" && user.isNotEmpty()) "$user@" else ""}$rest")).trimEnd('/')
    }

    /** T3 `parseGitRemoteRepository`: (host, path) lower case without a port, or null for a remote that names no host. */
    fun parse(value: String, keepGitSuffix: Boolean = false): Pair<String, String>? {
        val drop: (String) -> String = if (keepGitSuffix) { p -> p } else ::stripGitSuffix
        val normalized = normalizeForParsing(value)
        if (URL_SCHEME.containsMatchIn(normalized)) {
            val match = URL_PARTS.find(normalized) ?: return null
            val host = canonicalHost(match.groupValues[1]) ?: return null
            val path = canonicalPath(match.groupValues[2].trimEnd('/'))
            val segments = path.split('/').filter { it.isNotEmpty() }
            return if (host.isNotEmpty() && segments.size > 1) host to drop(segments.joinToString("/")).trimEnd('/') else null
        }
        // A userless one-letter prefix is a Windows drive, not an SCP host.
        if (Regex("^[a-z]:", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) return null
        val match = SCP.find(normalized) ?: return null
        val host = canonicalHost(match.groupValues[1]) ?: return null
        val path = drop(canonicalScpPath(match.groupValues[1], match.groupValues[2].replace(Regex("/+"), "/"))).trimEnd('/')
        return host to path
    }

    /**
     * [host] as T3 spells it: a bracketed IPv6 address is written the one way WHATWG `URL.hostname` writes it (hex pieces,
     * the first longest run of zeros as `::`), null when it is not an address. Other hosts stay as they are.
     */
    private fun canonicalHost(host: String): String? {
        if (!host.startsWith('[')) return host
        var address = host.removeSurrounding("[", "]")
        TRAILING_IPV4.find(address)?.let { match ->
            val octets = match.groupValues[2].split('.').map { octet -> octet.toIntOrNull()?.takeIf { it <= 255 && it.toString() == octet } ?: return null }
            address = match.groupValues[1] + "%x:%x".format(octets[0] * 256 + octets[1], octets[2] * 256 + octets[3])
        }
        val sides = address.split("::").map { side -> if (side.isEmpty()) emptyList() else side.split(':') }
        if (sides.size > 2) return null
        val written = sides.flatten().map { piece -> piece.takeIf(IPV6_PIECE::matches)?.toInt(16) ?: return null }
        val compressed = sides.size == 2
        if (if (compressed) written.size > 7 else written.size != 8) return null
        val pieces = if (compressed) sides[0].size.let { written.take(it) + List(8 - written.size) { 0 } + written.drop(it) } else written
        var start = -1
        var length = 1
        for (i in pieces.indices) {
            val run = pieces.drop(i).takeWhile { it == 0 }.size
            if (run > length) { start = i; length = run }
        }
        fun hex(part: List<Int>) = part.joinToString(":") { it.toString(16) }
        return if (start < 0) "[${hex(pieces)}]" else "[${hex(pieces.take(start))}::${hex(pieces.drop(start + length))}]"
    }

    /** T3 `canonicalRepositoryPath`: each segment decoded, lower-cased and re-escaped like `encodeURIComponent`. */
    fun canonicalPath(path: String): String = path.split('/').joinToString("/") { segment ->
        // Git keeps a `%` that starts no escape as typed, so it names the same path as `%25`.
        val decoded = percentDecode(segment.replace(STRAY_PERCENT, "%25")) ?: return@joinToString segment.lowercase()
        encodeUriComponent(decoded.lowercase()).lowercase()
    }

    /** Git sends SCP paths literally, but Azure's v3 clone addresses use URL escapes for names. */
    private fun canonicalScpPath(host: String, path: String): String {
        val azureV3 = (host == "ssh.dev.azure.com" || host == "vs-ssh.visualstudio.com") && path.startsWith("v3/")
        return canonicalPath(if (azureV3) path else path.replace("%", "%25"))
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
        if (host == "dev.azure.com" || host.endsWith(".dev.azure.com") || host.endsWith(".visualstudio.com")) return key
        return null
    }

    private fun stripGitSuffix(path: String) = path.replace(GIT_SUFFIX, "")
    private fun normalizeForParsing(value: String): String {
        var remote = value.trim()
        // Git decodes %2F before it opens an ssh:// or git:// path; SCP-style paths keep it literal.
        NATIVE_AUTHORITY.find(remote)?.let { remote = it.value + remote.substring(it.value.length).replace(PATH_SEPARATORS, "/") }
        remote = remote.trimEnd('/').lowercase()
        // Git sends a literal # in ssh:// and git:// paths; a URL reading would drop the rest of the name.
        return if (remote.startsWith("ssh://") || remote.startsWith("git://")) remote.replace("#", "%23") else remote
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
