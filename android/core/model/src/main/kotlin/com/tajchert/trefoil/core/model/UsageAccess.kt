package com.tajchert.trefoil.core.model

// Adapted from T3 Code `packages/client-runtime/src/state/usageAccess.ts` at 97d727c236 (MIT, see protocol/T3-LICENSE.txt).

/** The user's answer for one provider instance, written to `settings.providerInstances.<instanceId>.usageAccess`. */
data class UsageAccessAnswer(val instanceId: String, val driver: String, val allowed: Boolean)

/**
 * The agents this session can still answer for. An access request lists who was unanswered when a scan began, and a first
 * scan can run long, so it is checked against the live settings ([answers]: instance to "allowed" | "denied"; null until the
 * settings loaded) and the provider list. Limits that report `needsUsageAccess` ask too, since they need the same grant.
 * Nothing is asked without `providers:manage` ([canAnswer]) or before the settings are known: an answer rewrites the
 * instance from them.
 */
fun unansweredUsageAccessRequests(
    canAnswer: Boolean,
    requests: List<UsageAccessRequest>,
    answers: Map<String, String>?,
    providers: List<ProviderInstance>,
): List<UsageAccessRequest> {
    if (!canAnswer || answers == null) return emptyList()
    val enabled = providers.filter { it.enabled }.associateBy { it.instanceId }
    val fromLimits = enabled.values.filter { it.usageLimits?.asksUsageAccess == true }
        .map { UsageAccessRequest(it.instanceId, it.driver, it.driver) }
    val denied = enabled.values.filter { it.usageLimits?.usageAccessDenied == true }.mapTo(HashSet()) { it.instanceId }
    return (requests + fromLimits)
        .distinctBy { it.instanceId }
        // An agent removed or turned off since the scan must not be saved back into settings.
        .filter { it.instanceId !in answers && it.instanceId in enabled && it.instanceId !in denied }
}

/** True when an enabled instance's limits wait for usage access ([ProviderUsageLimits.asksUsageAccess]). */
fun anyLimitsNeedUsageAccess(providers: List<ProviderInstance>): Boolean =
    providers.any { it.enabled && it.usageLimits?.asksUsageAccess == true }

/** What usage access lets T3 Code read for an agent, as the short note beside its switch. */
fun usageAccessReadsLabel(driver: String): String = when (driver) {
    "claudeAgent" -> "Session history and sign-in"
    "opencode" -> "Usage database and Go key"
    "antigravity" -> "Conversation history"
    "cursor" -> "Account usage from Grok Build"
    else -> "Session history"
}

/** T3 session grant: `providers:manage` (a legacy session without `permissions` gets it from `orchestration:operate`). */
fun grantsProvidersManage(permissions: List<String>?, scopes: List<String>): Boolean =
    if (permissions != null) "providers:manage" in permissions
    else "providers:manage" in scopes || "orchestration:operate" in scopes
