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

/** "stable" | "nightly" | "preview", as T3 cliReleaseChannelOf. */
fun t3ReleaseChannel(version: String): String = TODO("stream A")

/** Semver order including prerelease, as T3 compareSemverVersions. */
fun compareT3Versions(a: String, b: String): Int = TODO("stream A")

fun crossesT3ReleaseTrack(from: String, to: String): Boolean = TODO("stream A")

/** T3 versionSkew.ts manualServerUpdateCommand, with single-quote shell escaping. */
fun manualServerUpdateCommand(targetVersion: String, installation: ServerInstallation?): String = TODO("stream A")
