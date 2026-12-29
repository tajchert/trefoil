package com.tajchert.trefoil.core.model

// Agent (provider) update contract, adapted from T3 Code (MIT, see protocol/T3-LICENSE.txt):
// packages/contracts/src/server.ts ServerProviderVersionAdvisory, ServerProviderUpdateState, ServerProviderUpdateInput.

/** T3 `ServerProviderVersionAdvisory`; [status] is "unknown" | "current" | "behind_latest". [updateCommand] is never a secret. */
data class ProviderVersionAdvisory(
    val status: String,
    val currentVersion: String?,
    val latestVersion: String?,
    val updateCommand: String?,
    val canUpdate: Boolean,
    val canInstallVersion: Boolean = false,
    val checkedAt: String? = null,
    val message: String? = null,
    /** The last lookup failed, so [latestVersion] is missing or left from an earlier one. */
    val checkFailed: Boolean = false,
) {
    val isBehind: Boolean get() = status == "behind_latest"
}

/** T3 `ServerProviderUpdateState`; [status] is "idle" | "queued" | "running" | "succeeded" | "failed" | "unchanged". [output] is capped by the server at 10 000 chars. */
data class ProviderUpdateState(
    val status: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val message: String? = null,
    val output: String? = null,
) {
    val isActive: Boolean get() = status == "queued" || status == "running"
}
