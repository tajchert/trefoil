package com.tajchert.trefoil.core.model

// Server self-update contract, adapted from T3 Code (MIT, see protocol/T3-LICENSE.txt):
// packages/contracts/src/{rpc.ts,server.ts,environment.ts}, apps/web/src/versionSkew.ts.

/** `capabilities.serverSelfUpdate`; absent means the host cannot update itself. */
enum class ServerSelfUpdateKind(val wire: String) {
    BootService("boot-service"), Respawn("respawn"), DesktopManaged("desktop-managed");

    companion object {
        fun fromWire(v: String?): ServerSelfUpdateKind? = entries.firstOrNull { it.wire == v }
    }
}

/** `capabilities.serverInstallation`; paths are local to the server machine, never secrets. */
data class ServerInstallation(val kind: String, val prefix: String? = null, val launcher: String? = null, val baseDir: String? = null)

/** Read from the live config and session; null when not connected. */
data class ServerMaintenance(
    val environmentId: String,
    val serverVersion: String,
    val selfUpdate: ServerSelfUpdateKind?,
    val desktopAppUpdate: Boolean,
    val progress: Boolean,
    val npmReleaseLookup: Boolean,
    val installation: ServerInstallation?,
    /** managedPolicy.organization when managedPolicy.limits.updates.mode == "off". */
    val updatesManagedBy: String?,
    /** environment:maintain, or legacy scopes with orchestration:operate. */
    val canMaintain: Boolean,
    /** `ServerConfig.refusedUpdates`: target version to why the server will not install it until it restarts. */
    val refusedUpdates: Map<String, String> = emptyMap(),
) {
    val canSelfUpdate: Boolean
        get() = (selfUpdate == ServerSelfUpdateKind.BootService || selfUpdate == ServerSelfUpdateKind.Respawn) &&
            canMaintain && updatesManagedBy == null
}

data class ServerReleaseCheck(val fromVersion: String, val targetVersion: String?, val targetDatabaseMigration: Int? = null)

enum class ServerUpdateStage { Downloading, Installing, Resuming }

data class ServerUpdateAccepted(val targetVersion: String, val method: String, val updateId: String?)

data class ServerUpdateOutcome(val id: String, val fromVersion: String, val targetVersion: String, val status: String, val reason: String?)

data class ServerLifecycleReady(val at: String, val serverVersion: String, val outcome: ServerUpdateOutcome?)

sealed interface ServerUpdateState {
    data object Idle : ServerUpdateState
    data class Checking(val environmentId: String) : ServerUpdateState
    data class Checked(val environmentId: String, val check: ServerReleaseCheck) : ServerUpdateState
    data class Running(
        val environmentId: String,
        val stage: ServerUpdateStage,
        val fromVersion: String,
        val targetVersion: String,
        val updateId: String? = null,
    ) : ServerUpdateState
    data class Failed(val environmentId: String, val fromVersion: String, val targetVersion: String?, val message: String) : ServerUpdateState
    data class Succeeded(val environmentId: String, val targetVersion: String) : ServerUpdateState
}

class ServerUpdateException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

private val RELEASE_CHANNEL = Regex("""^[^-+]+-(nightly|preview)\.\d{8}\.\d+$""")

/** "stable" | "nightly" | "preview", as T3 cliReleaseChannelOf. */
fun t3ReleaseChannel(version: String): String = RELEASE_CHANNEL.find(version)?.groupValues?.get(1) ?: "stable"

private class ParsedSemver(val major: Long, val minor: Long, val patch: Long, val prerelease: List<String>)

private val NUMBER_SEGMENT = Regex("""^\d+$""")

/** T3 normalizeSemverVersion: drops build metadata and pads `1.2` to `1.2.0`; "" when a segment is empty. */
private fun normalizeSemver(version: String): String {
    val withoutBuild = version.trim().split("+", limit = 2).first()
    val parts = withoutBuild.split("-")
    val prerelease = parts.drop(1).joinToString("-")
    val segments = mutableListOf<String>()
    for (segment in parts.first().split(".")) {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return ""
        segments += trimmed
    }
    while (segments.isNotEmpty() && segments.size < 3) segments += "0"
    return if (prerelease.isNotEmpty()) "${segments.joinToString(".")}-$prerelease" else segments.joinToString(".")
}

private fun parseSemver(value: String): ParsedSemver? {
    val normalized = normalizeSemver(value).removePrefix("v")
    val parts = normalized.split("-")
    val segments = parts.first().split(".")
    if (segments.size != 3 || segments.any { !NUMBER_SEGMENT.matches(it) }) return null
    val (major, minor, patch) = segments.map { it.toLongOrNull() ?: return null }
    val prerelease = parts.drop(1).joinToString("-")
    return ParsedSemver(major, minor, patch, if (parts.size < 2) emptyList() else prerelease.split(".").map { it.trim() }.filter { it.isNotEmpty() })
}

private fun comparePrerelease(left: String, right: String): Int {
    val leftNumeric = NUMBER_SEGMENT.matches(left)
    val rightNumeric = NUMBER_SEGMENT.matches(right)
    return when {
        leftNumeric && rightNumeric -> left.toBigInteger().compareTo(right.toBigInteger())
        leftNumeric -> -1
        rightNumeric -> 1
        else -> left.compareTo(right).coerceIn(-1, 1)
    }
}

/** Semver order including prerelease, as T3 compareSemverVersions; unparsable versions compare as text. -1, 0 or 1. */
fun compareT3Versions(a: String, b: String): Int {
    val left = parseSemver(a)
    val right = parseSemver(b)
    if (left == null || right == null) return a.compareTo(b).coerceIn(-1, 1)
    compareValues(left.major, right.major).takeIf { it != 0 }?.let { return it.coerceIn(-1, 1) }
    compareValues(left.minor, right.minor).takeIf { it != 0 }?.let { return it.coerceIn(-1, 1) }
    compareValues(left.patch, right.patch).takeIf { it != 0 }?.let { return it.coerceIn(-1, 1) }
    if (left.prerelease.isEmpty() && right.prerelease.isEmpty()) return 0
    if (left.prerelease.isEmpty()) return 1
    if (right.prerelease.isEmpty()) return -1
    for (index in 0 until maxOf(left.prerelease.size, right.prerelease.size)) {
        val l = left.prerelease.getOrNull(index) ?: return -1
        val r = right.prerelease.getOrNull(index) ?: return 1
        comparePrerelease(l, r).takeIf { it != 0 }?.let { return it }
    }
    return 0
}

/** T3 crossesReleaseTrack: Stable and Nightly differ; Preview builds cross nothing. Hosts refuse a crossing outside a track switch. */
fun crossesT3ReleaseTrack(from: String, to: String): Boolean {
    val fromChannel = t3ReleaseChannel(from)
    val toChannel = t3ReleaseChannel(to)
    return fromChannel != toChannel && fromChannel != "preview" && toChannel != "preview"
}

/** T3 versionSkew.ts manualServerUpdateCommand, with single-quote shell escaping. */
fun manualServerUpdateCommand(targetVersion: String, installation: ServerInstallation?): String {
    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    val prefix = installation?.prefix
    if (installation?.kind == "npm-global" && prefix != null) return "npm install --global --prefix ${quote(prefix)} t3@$targetVersion"
    val launcher = installation?.launcher
    val baseDir = installation?.baseDir
    // An inherited T3CODE_HOME would otherwise send the update to a home the launcher is not in.
    if (installation?.kind == "t3-launcher" && launcher != null && baseDir != null) {
        return "${quote(launcher)} update --base-dir ${quote(baseDir)} $targetVersion"
    }
    val runner = when (installation?.kind) {
        "pnpm-dlx" -> "pnpm dlx"
        "bunx" -> "bunx"
        else -> "npx"
    }
    return "$runner t3@$targetVersion"
}
