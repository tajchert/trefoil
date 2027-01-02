/* Presentation mapping adapted from T3 Code's orchestration V2 contracts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.serialization.json.*

private fun JsonObject.optionalText(key: String): String? = string(key).takeIf { it.isNotBlank() }
private fun JsonObject.ordinal(): Int? = (get("ordinal") as? JsonPrimitive)?.intOrNull

internal fun providerInstances(config: JsonObject): List<ProviderInstance> = providerInstances(config.objects("providers"))

internal fun providerInstances(providers: List<JsonObject>): List<ProviderInstance> = providers.map { provider ->
    ProviderInstance(
        instanceId = provider.string("instanceId"), driver = provider.string("driver"),
        displayName = provider.optionalText("displayName"), accentColor = provider.optionalText("accentColor"),
        enabled = (provider["enabled"] as? JsonPrimitive)?.booleanOrNull != false,
        usageLimits = (provider["usageLimits"] as? JsonObject)?.let(::providerUsageLimits),
        versionAdvisory = providerVersionAdvisory(provider["versionAdvisory"]),
        updateState = providerUpdateState(provider["updateState"]),
        latestVersionCompatibility = ((provider["compatibilityAdvisory"] as? JsonObject)?.get("latestVersionStatus") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() },
    )
}

private val ACTIVITY_RUN_STATUSES = setOf("preparing", "starting", "running", "waiting")

internal fun conversationRuns(projection: JsonObject): List<ConversationRun> {
    val turns = projection.objects("providerTurns")
    val runs = projection.objects("runs")
    val presentedLatestId = usageLimitRunPresentedAsLatest(runs, projection.objects("turnItems"), providerSessionError(projection))?.string("id")
    return runs.map { run -> conversationRun(run, turns).copy(presentedAsLatest = run.string("id") == presentedLatestId) }
}

/** T3 `summarizeThreadRun.turnEnded` via `latestProviderTurnForAttempt`: an activity run whose latest turn settled. */
private fun runTurnEnded(run: JsonObject, turns: List<JsonObject>): Boolean {
    if (run.string("status") !in ACTIVITY_RUN_STATUSES) return false
    val attemptId = run.optionalText("activeAttemptId") ?: return false
    val latest = turns.filter { it.string("runAttemptId") == attemptId }.maxByOrNull { it.ordinal() ?: 0 } ?: return false
    return latest.string("status") != "pending" && latest.string("status") != "running"
}

private fun conversationRun(run: JsonObject, turns: List<JsonObject>) =
    ConversationRun(
        id = run.string("id"), status = run.string("status"), ordinal = run.ordinal(),
        requestedAt = run.optionalText("requestedAt"), startedAt = run.optionalText("startedAt"),
        completedAt = run.optionalText("completedAt"), workStartedAt = run.optionalText("workStartedAt"),
        activeAttemptId = run.optionalText("activeAttemptId"), userMessageId = run.optionalText("userMessageId"),
        providerInstanceId = run.optionalText("providerInstanceId"),
        modelInstanceId = run.obj("modelSelection").optionalText("instanceId") ?: run.obj("modelSelection").optionalText("provider"),
        model = run.obj("modelSelection").optionalText("model"),
        turnEnded = runTurnEnded(run, turns),
        queueHeld = (run["queueHeld"] as? JsonPrimitive)?.booleanOrNull == true,
    )

internal fun runAttempts(projection: JsonObject): List<RunAttempt> = projection.objects("attempts").map { attempt ->
    RunAttempt(
        id = attempt.string("id"), runId = attempt.string("runId"), status = attempt.string("status"),
        attemptOrdinal = (attempt["attemptOrdinal"] as? JsonPrimitive)?.intOrNull, reason = attempt.optionalText("reason"),
        startedAt = attempt.optionalText("startedAt"), completedAt = attempt.optionalText("completedAt"),
        rootNodeId = attempt.optionalText("rootNodeId"), providerInstanceId = attempt.optionalText("providerInstanceId"),
        providerTurnId = attempt.optionalText("providerTurnId"),
    )
}

/**
 * T3 `OrchestrationV2SubagentJson` records from the parent projection, in wire order. Statuses stay
 * raw; records without an id are dropped. Workflow member timestamps (epoch millis) are not kept.
 * The threads a captain holds on other machines are added, and the tasks of those it gave back left out ([withLinkedThreads]).
 */
internal fun subagents(projection: JsonObject): List<Subagent> = withLinkedThreads(projection, projection.objects("subagents").mapNotNull { value ->
    val id = value.optionalText("id") ?: return@mapNotNull null
    val selection = value.obj("modelSelection")
    val remote = value["remoteChild"] as? JsonObject
    val nativeRef = value["nativeTaskRef"] as? JsonObject
    val workflow = value["workflow"] as? JsonObject
    Subagent(
        id = id, threadId = value.string("threadId"), runId = value.optionalText("runId"),
        origin = value.string("origin"), driver = value.string("driver"),
        providerInstanceId = value.optionalText("providerInstanceId"), childThreadId = value.optionalText("childThreadId"),
        remoteChild = remote?.let { child ->
            val environmentId = child.optionalText("environmentId"); val threadId = child.optionalText("threadId")
            if (environmentId == null || threadId == null) null
            else SubagentRemoteChild(environmentId, threadId, child.string("label"), child.optionalText("title"), child.optionalText("claimId"))
        },
        nativeTaskRef = nativeRef?.let { SubagentNativeTaskRef(it.optionalText("nativeId"), it.optionalText("strength") ?: "none") },
        prompt = value.string("prompt"), title = value.optionalText("title"), model = value.optionalText("model"),
        selectionInstanceId = selection.optionalText("instanceId"), selectionModel = selection.optionalText("model"),
        selectionOptions = selectionOptions(selection),
        status = value.string("status"), progress = value.optionalText("progress"), result = value.optionalText("result"),
        startedAt = value.optionalText("startedAt"), completedAt = value.optionalText("completedAt"), updatedAt = value.optionalText("updatedAt"),
        workflow = workflow?.let { flow ->
            SubagentWorkflow(flow.optionalText("name"), flow.objects("agents").mapIndexed { position, agent ->
                SubagentWorkflowAgent(
                    index = (agent["index"] as? JsonPrimitive)?.intOrNull ?: position, label = agent.string("label"),
                    state = agent.string("state"), childThreadId = agent.optionalText("childThreadId"),
                    model = agent.optionalText("model"), phaseTitle = agent.optionalText("phaseTitle"),
                    stopped = (agent["stopped"] as? JsonPrimitive)?.booleanOrNull == true,
                )
            })
        },
    )
})

/**
 * T3 `withLinkedThreads`: the threads on other machines a captain took over are its own by its record (`linkedThreads`), not by
 * their tasks: one that has done nothing for it yet has none, and one given back leaves its old ones.
 */
private fun withLinkedThreads(projection: JsonObject, subagents: List<Subagent>): List<Subagent> {
    val thread = projection.obj("thread")
    val held = thread.objects("linkedThreads").filter { it.optionalText("claimId") != null }
    if (held.isEmpty() && subagents.none { it.remoteChild?.claimId != null }) return subagents
    val heldIds = held.mapTo(HashSet()) { it.string("claimId") }
    val rolledBack = projection.objects("runs").filter { it.string("status") == "rolled_back" }.mapTo(HashSet()) { it.string("id") }
    val tasked = subagents.filter { it.runId == null || it.runId !in rolledBack }.mapNotNullTo(HashSet()) { it.remoteChild?.claimId }
    return subagents.filter { task -> task.remoteChild?.claimId.let { it == null || it in heldIds } } + held.mapNotNull { claim ->
        val claimId = claim.string("claimId").takeIf { it !in tasked } ?: return@mapNotNull null
        val environmentId = claim.optionalText("environmentId") ?: return@mapNotNull null
        val threadId = claim.optionalText("threadId") ?: return@mapNotNull null
        val selection = claim.obj("modelSelection")
        val title = claim.optionalText("title")
        Subagent(
            id = "linked-thread:$claimId", threadId = thread.string("id"), origin = "app_owned", driver = "remote",
            providerInstanceId = selection.optionalText("instanceId"),
            remoteChild = SubagentRemoteChild(environmentId, threadId, claim.string("label"), title, claimId),
            prompt = title.orEmpty(), title = title, model = selection.optionalText("model"),
            selectionInstanceId = selection.optionalText("instanceId"), selectionModel = selection.optionalText("model"),
            selectionOptions = selectionOptions(selection), status = "completed", updatedAt = thread.optionalText("createdAt"),
        )
    }
}

/** `modelSelection.options` by option id; malformed entries are dropped. */
private fun selectionOptions(selection: JsonObject): Map<String, String> = selection.objects("options").mapNotNull { option ->
    val id = option.optionalText("id") ?: return@mapNotNull null
    val value = (option["value"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    id to value
}.toMap()

internal fun threadSummary(value: JsonObject, archived: Boolean = false): ThreadSummary {
    val backgroundTasks = value.objects("pendingBackgroundTasks")
    val userActionTasks = pendingBackgroundUserActionTasks(backgroundTasks)
    val hasPendingMonitor = backgroundTasks.any(::pendingMonitorHoldsWake)
    val latestRunBackgroundWake = value.jsonLiteralTrue("latestRunBackgroundWake")
    return ThreadSummary(
        id = value.string("id"), projectId = value.string("projectId"), title = value.string("title"),
        status = value.optionalText("status") ?: value.obj("runSummary").optionalText("status") ?: "idle",
        createdAt = value.optionalText("createdAt"), updatedAt = value.optionalText("updatedAt"),
        latestUserMessageAt = value.optionalText("latestUserMessageAt"),
        latestUserAuthoredMessageAt = value.optionalText("latestUserAuthoredMessageAt"),
        archivedAt = value.optionalText("archivedAt"), archived = archived || value.optionalText("archivedAt") != null,
        pinnedAt = value.optionalText("pinnedAt"), settledAt = value.optionalText("settledAt"),
        settledOverride = value.optionalText("settledOverride"), activeOrderKey = value.optionalText("activeOrderKey"),
        pinOrderKey = value.optionalText("pinOrderKey"),
        pendingRequestKind = value.obj("pendingRuntimeRequest").optionalText("kind"),
        latestMessage = value.obj("latestVisibleMessage").string("text"),
        branch = value.optionalText("branch"), model = value.obj("modelSelection").optionalText("model"),
        blockedOnThreadWait = (value["blockedOnThreadWait"] as? JsonPrimitive)?.booleanOrNull,
        activityRunStatus = value.optionalText("activityRunStatus"),
        snoozedUntil = value.optionalText("snoozedUntil"), unsettledAt = value.optionalText("unsettledAt"),
        latestRunRequestedAt = value.optionalText("latestRunRequestedAt"),
        latestRunCompletedAt = if ("latestRunCompletedAt" in value) value.optionalText("latestRunCompletedAt")
            else value.optionalText("updatedAt")?.takeIf {
                value.optionalText("latestRunId") != null &&
                    value.string("status") in setOf("idle", "completed", "interrupted", "failed", "cancelled", "rolled_back")
            },
        latestRunStartedAt = value.optionalText("latestRunStartedAt"),
        activityRunStartedAt = value.optionalText("activityRunStartedAt"),
        activityRunStartedAtPresent = "activityRunStartedAt" in value,
        latestRunId = value.optionalText("latestRunId"), activeRunId = value.optionalText("activeRunId"),
        providerInstanceId = value.optionalText("providerInstanceId"),
        modelInstanceId = value.obj("modelSelection").optionalText("instanceId") ?: value.obj("modelSelection").optionalText("provider"),
        providerInstanceHistory = (value["providerInstanceHistory"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) },
        parentThreadId = value.obj("lineage").optionalText("parentThreadId"),
        relationshipToParent = value.obj("lineage").optionalText("relationshipToParent"),
        sideChat = (value.obj("lineage")["sideChat"] as? JsonPrimitive)?.booleanOrNull == true,
        creationSource = value.optionalText("creationSource"), deletedAt = value.optionalText("deletedAt"),
        activeProviderThreadId = value.optionalText("activeProviderThreadId"),
        activityRunStatusPresent = "activityRunStatus" in value,
        snoozedAt = value.optionalText("snoozedAt"),
        pendingRequestId = value.obj("pendingRuntimeRequest").optionalText("id"),
        pendingRequestCreatedAt = value.obj("pendingRuntimeRequest").optionalText("createdAt"),
        pendingRequestBlocking = (value.obj("pendingRuntimeRequest")["blocking"] as? JsonPrimitive)?.booleanOrNull,
        pendingGuestMessageCount = (value["pendingGuestMessageCount"] as? JsonPrimitive)?.intOrNull ?: 0,
        interactionMode = value.optionalText("interactionMode"),
        hasActionableProposedPlan = (value["hasActionableProposedPlan"] as? JsonPrimitive)?.booleanOrNull == true,
        latestUserAuthoredMessageAtPresent = "latestUserAuthoredMessageAt" in value,
        completionHeldBackgroundWork = pendingBackgroundWorkHoldsCompletion(backgroundTasks),
        latestRunStopRequested = value.jsonLiteralTrue("latestRunStopRequested"),
        handoff = threadHandoff(value["handoff"]),
        latestRunBackgroundWake = latestRunBackgroundWake,
        pendingRequestUserOnly = value.obj("pendingRuntimeRequest").jsonLiteralTrue("userOnly"),
        workflowStep = value.obj("lineage").jsonLiteralTrue("workflowStep"),
        monitorHoldsWakeCompletion = latestRunBackgroundWake && hasPendingMonitor,
        issues = threadIssueLinks(value["issues"]),
        worktreePath = value.optionalText("worktreePath")?.takeIf(String::isNotBlank),
        lastError = (value["lastError"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (value.obj("runtime")["lastError"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        linkOrigin = threadLinkOrigin(value["linkOrigin"]),
        delegatedFrom = threadDelegatedFrom(value["delegatedFrom"]),
        backgroundWorkNeedsUserAction = userActionTasks.isNotEmpty(),
        backgroundWorkUserActionAt = backgroundWorkUserActionAt(userActionTasks),
        backgroundWorkUserWaitId = backgroundWorkUserWaitId(userActionTasks),
        hasPendingMonitor = hasPendingMonitor,
        group = threadGroup(value["group"]),
        modelOptions = selectionOptions(value.obj("modelSelection")),
        lastVisitedAt = value.optionalText("lastVisitedAt"),
        lastVisitedAtPresent = "lastVisitedAt" in value,
        latestRunQuiet = value.jsonLiteralTrue("latestRunQuiet"),
        lastResultAt = value.optionalText("lastResultAt"),
        latestRunPermissionDenied = value.jsonLiteralTrue("latestRunPermissionDenied"),
        movedFrom = threadMovedFrom(value["movedFrom"]),
        captain = threadCaptain(value["captain"]),
    )
}

/**
 * Applies a sparse `thread.patched` payload (`OrchestrationV2ThreadShellPatch`) onto [existing],
 * leaving omitted keys unchanged and returning [existing] by identity when no modeled field changes.
 */
internal fun applyThreadSummaryPatch(existing: ThreadSummary, patch: JsonObject): ThreadSummary {
    if (patch.isEmpty()) return existing
    val hasPendingRequest = "pendingRuntimeRequest" in patch
    val pendingRequest = if (hasPendingRequest) patch.obj("pendingRuntimeRequest") else null
    val hasModelSelection = "modelSelection" in patch
    val modelSelection = if (hasModelSelection) patch.obj("modelSelection") else null
    val hasLineage = "lineage" in patch
    val lineage = if (hasLineage) patch.obj("lineage") else null
    val hasBackgroundTasks = "pendingBackgroundTasks" in patch
    val backgroundTasks = if (hasBackgroundTasks) patch.objects("pendingBackgroundTasks") else null
    val userActionTasks = backgroundTasks?.let(::pendingBackgroundUserActionTasks)

    val archivedAt = if ("archivedAt" in patch) patch.optionalText("archivedAt") else existing.archivedAt
    val latestRunBackgroundWake = if ("latestRunBackgroundWake" in patch) patch.jsonLiteralTrue("latestRunBackgroundWake") else existing.latestRunBackgroundWake
    val hasPendingMonitor = backgroundTasks?.any(::pendingMonitorHoldsWake) ?: existing.hasPendingMonitor

    val next = existing.copy(
        projectId = if ("projectId" in patch) patch.string("projectId") else existing.projectId,
        title = if ("title" in patch) patch.string("title") else existing.title,
        status = if ("status" in patch) patch.optionalText("status") ?: "idle" else existing.status,
        createdAt = if ("createdAt" in patch) patch.optionalText("createdAt") else existing.createdAt,
        updatedAt = if ("updatedAt" in patch) patch.optionalText("updatedAt") else existing.updatedAt,
        latestUserMessageAt = if ("latestUserMessageAt" in patch) patch.optionalText("latestUserMessageAt") else existing.latestUserMessageAt,
        latestUserAuthoredMessageAt = if ("latestUserAuthoredMessageAt" in patch) patch.optionalText("latestUserAuthoredMessageAt") else existing.latestUserAuthoredMessageAt,
        latestUserAuthoredMessageAtPresent = if ("latestUserAuthoredMessageAt" in patch) true else existing.latestUserAuthoredMessageAtPresent,
        archivedAt = archivedAt,
        archived = if ("archivedAt" in patch) archivedAt != null else existing.archived,
        pinnedAt = if ("pinnedAt" in patch) patch.optionalText("pinnedAt") else existing.pinnedAt,
        settledAt = if ("settledAt" in patch) patch.optionalText("settledAt") else existing.settledAt,
        settledOverride = if ("settledOverride" in patch) patch.optionalText("settledOverride") else existing.settledOverride,
        activeOrderKey = if ("activeOrderKey" in patch) patch.optionalText("activeOrderKey") else existing.activeOrderKey,
        pinOrderKey = if ("pinOrderKey" in patch) patch.optionalText("pinOrderKey") else existing.pinOrderKey,
        pendingRequestKind = if (hasPendingRequest) pendingRequest!!.optionalText("kind") else existing.pendingRequestKind,
        pendingRequestId = if (hasPendingRequest) pendingRequest!!.optionalText("id") else existing.pendingRequestId,
        pendingRequestCreatedAt = if (hasPendingRequest) pendingRequest!!.optionalText("createdAt") else existing.pendingRequestCreatedAt,
        pendingRequestBlocking = if (hasPendingRequest) (pendingRequest!!["blocking"] as? JsonPrimitive)?.booleanOrNull else existing.pendingRequestBlocking,
        pendingRequestUserOnly = if (hasPendingRequest) pendingRequest!!.jsonLiteralTrue("userOnly") else existing.pendingRequestUserOnly,
        latestMessage = if ("latestVisibleMessage" in patch) patch.obj("latestVisibleMessage").string("text") else existing.latestMessage,
        branch = if ("branch" in patch) patch.optionalText("branch") else existing.branch,
        model = if (hasModelSelection) modelSelection!!.optionalText("model") else existing.model,
        modelOptions = if (hasModelSelection) selectionOptions(modelSelection!!) else existing.modelOptions,
        modelInstanceId = if (hasModelSelection) (modelSelection!!.optionalText("instanceId") ?: modelSelection.optionalText("provider")) else existing.modelInstanceId,
        blockedOnThreadWait = if ("blockedOnThreadWait" in patch) (patch["blockedOnThreadWait"] as? JsonPrimitive)?.booleanOrNull else existing.blockedOnThreadWait,
        activityRunStatus = if ("activityRunStatus" in patch) patch.optionalText("activityRunStatus") else existing.activityRunStatus,
        activityRunStatusPresent = if ("activityRunStatus" in patch) true else existing.activityRunStatusPresent,
        snoozedUntil = if ("snoozedUntil" in patch) patch.optionalText("snoozedUntil") else existing.snoozedUntil,
        unsettledAt = if ("unsettledAt" in patch) patch.optionalText("unsettledAt") else existing.unsettledAt,
        latestRunRequestedAt = if ("latestRunRequestedAt" in patch) patch.optionalText("latestRunRequestedAt") else existing.latestRunRequestedAt,
        latestRunCompletedAt = if ("latestRunCompletedAt" in patch) patch.optionalText("latestRunCompletedAt") else existing.latestRunCompletedAt,
        latestRunStartedAt = if ("latestRunStartedAt" in patch) patch.optionalText("latestRunStartedAt") else existing.latestRunStartedAt,
        activityRunStartedAt = if ("activityRunStartedAt" in patch) patch.optionalText("activityRunStartedAt") else existing.activityRunStartedAt,
        activityRunStartedAtPresent = if ("activityRunStartedAt" in patch) true else existing.activityRunStartedAtPresent,
        latestRunId = if ("latestRunId" in patch) patch.optionalText("latestRunId") else existing.latestRunId,
        activeRunId = if ("activeRunId" in patch) patch.optionalText("activeRunId") else existing.activeRunId,
        providerInstanceId = if ("providerInstanceId" in patch) patch.optionalText("providerInstanceId") else existing.providerInstanceId,
        providerInstanceHistory = if ("providerInstanceHistory" in patch) {
            (patch["providerInstanceHistory"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        } else existing.providerInstanceHistory,
        parentThreadId = if (hasLineage) lineage!!.optionalText("parentThreadId") else existing.parentThreadId,
        relationshipToParent = if (hasLineage) lineage!!.optionalText("relationshipToParent") else existing.relationshipToParent,
        sideChat = if (hasLineage) (lineage!!["sideChat"] as? JsonPrimitive)?.booleanOrNull == true else existing.sideChat,
        workflowStep = if (hasLineage) lineage!!.jsonLiteralTrue("workflowStep") else existing.workflowStep,
        creationSource = if ("creationSource" in patch) patch.optionalText("creationSource") else existing.creationSource,
        deletedAt = if ("deletedAt" in patch) patch.optionalText("deletedAt") else existing.deletedAt,
        activeProviderThreadId = if ("activeProviderThreadId" in patch) patch.optionalText("activeProviderThreadId") else existing.activeProviderThreadId,
        snoozedAt = if ("snoozedAt" in patch) patch.optionalText("snoozedAt") else existing.snoozedAt,
        pendingGuestMessageCount = if ("pendingGuestMessageCount" in patch) (patch["pendingGuestMessageCount"] as? JsonPrimitive)?.intOrNull ?: 0 else existing.pendingGuestMessageCount,
        interactionMode = if ("interactionMode" in patch) patch.optionalText("interactionMode") else existing.interactionMode,
        hasActionableProposedPlan = if ("hasActionableProposedPlan" in patch) (patch["hasActionableProposedPlan"] as? JsonPrimitive)?.booleanOrNull == true else existing.hasActionableProposedPlan,
        completionHeldBackgroundWork = if (hasBackgroundTasks) pendingBackgroundWorkHoldsCompletion(backgroundTasks!!) else existing.completionHeldBackgroundWork,
        latestRunStopRequested = if ("latestRunStopRequested" in patch) patch.jsonLiteralTrue("latestRunStopRequested") else existing.latestRunStopRequested,
        handoff = if ("handoff" in patch) threadHandoff(patch["handoff"]) else existing.handoff,
        latestRunBackgroundWake = latestRunBackgroundWake,
        monitorHoldsWakeCompletion = latestRunBackgroundWake && hasPendingMonitor,
        issues = if ("issues" in patch) threadIssueLinks(patch["issues"]) else existing.issues,
        worktreePath = if ("worktreePath" in patch) patch.optionalText("worktreePath")?.takeIf(String::isNotBlank) else existing.worktreePath,
        lastVisitedAt = if ("lastVisitedAt" in patch) patch.optionalText("lastVisitedAt") else existing.lastVisitedAt,
        lastVisitedAtPresent = if ("lastVisitedAt" in patch) true else existing.lastVisitedAtPresent,
        latestRunQuiet = if ("latestRunQuiet" in patch) patch.jsonLiteralTrue("latestRunQuiet") else existing.latestRunQuiet,
        lastResultAt = if ("lastResultAt" in patch) patch.optionalText("lastResultAt") else existing.lastResultAt,
        latestRunPermissionDenied = if ("latestRunPermissionDenied" in patch) patch.jsonLiteralTrue("latestRunPermissionDenied") else existing.latestRunPermissionDenied,
        movedFrom = if ("movedFrom" in patch) threadMovedFrom(patch["movedFrom"]) else existing.movedFrom,
        captain = if ("captain" in patch) threadCaptain(patch["captain"]) else existing.captain,
        lastError = if ("lastError" in patch) (patch["lastError"] as? JsonPrimitive)?.takeIf { it.isString }?.content else existing.lastError,
        linkOrigin = if ("linkOrigin" in patch) threadLinkOrigin(patch["linkOrigin"]) else existing.linkOrigin,
        delegatedFrom = if ("delegatedFrom" in patch) threadDelegatedFrom(patch["delegatedFrom"]) else existing.delegatedFrom,
        backgroundWorkNeedsUserAction = if (userActionTasks != null) userActionTasks.isNotEmpty() else existing.backgroundWorkNeedsUserAction,
        backgroundWorkUserActionAt = if (userActionTasks != null) backgroundWorkUserActionAt(userActionTasks) else existing.backgroundWorkUserActionAt,
        backgroundWorkUserWaitId = if (userActionTasks != null) backgroundWorkUserWaitId(userActionTasks) else existing.backgroundWorkUserWaitId,
        hasPendingMonitor = hasPendingMonitor,
        group = if ("group" in patch) threadGroup(patch["group"]) else existing.group,
    )
    return if (next == existing) existing else next
}

private val THREAD_GROUP_ID = Regex("^[a-zA-Z0-9_-]+$")

/** T3 `ThreadGroup` (`{id, name, icon?}`); null when absent, null, or outside the contract's bounds. */
internal fun threadGroup(value: JsonElement?): ThreadGroup? {
    val group = value as? JsonObject ?: return null
    val id = group.trimmedString("id")?.takeIf { it.length <= 64 && THREAD_GROUP_ID.matches(it) } ?: return null
    val name = group.trimmedString("name")?.takeIf { it.length <= 80 && it.none(Char::isISOControl) } ?: return null
    return ThreadGroup(id, name, group["icon"] as? JsonObject)
}

/** Only a JSON `true` literal; a quoted "true" or any other type reads as absent. */
internal fun JsonObject.jsonLiteralTrue(key: String): Boolean = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

internal fun JsonObject.trimmedString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun pendingBackgroundUserActionTasks(tasks: List<JsonObject>): List<PendingBackgroundTask> = tasks.mapNotNull { task ->
    if (!task.jsonLiteralTrue("needsUserAction")) return@mapNotNull null
    val taskId = task.trimmedString("taskId") ?: return@mapNotNull null
    PendingBackgroundTask(
        taskId = taskId,
        needsUserAction = true,
        needsUserActionAt = task.trimmedString("needsUserActionAt"),
    )
}

/**
 * T3 `monitorHoldsWakeCompletion` task test: a monitor that is not a pull request watch (those wake only on news).
 * T3 requires a non-empty `taskId`; a task without one is malformed and holds nothing.
 */
private fun pendingMonitorHoldsWake(task: JsonObject): Boolean {
    val taskId = (task["taskId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return false
    return task.optionalText("kind") == "monitor" && !taskId.startsWith("pull-request-watch:")
}

/** T3's contract decodes absent and unknown kinds as background_task before checking completion. */
private fun pendingBackgroundWorkHoldsCompletion(tasks: List<JsonObject>): Boolean = tasks.any { task ->
    (task["awaited"] as? JsonPrimitive)?.booleanOrNull == true ||
        task.optionalText("kind") !in setOf("command", "monitor")
}

/** Projected position spans inherited and local items; native ordinals do not. */
internal fun presentationItems(projection: JsonObject): List<JsonObject> {
    if (projection["visibleTurnItems"] !is JsonArray) return projection.objects("turnItems")
    return projection.objects("visibleTurnItems")
        .sortedBy(::rowPosition)
        .mapNotNull(::presentationItem)
}

internal fun rowPosition(row: JsonObject): Int = (row["position"] as? JsonPrimitive)?.intOrNull ?: Int.MAX_VALUE

/** One `visibleTurnItems` row as [presentationItems] shows it; null for a row without an item. */
internal fun presentationItem(row: JsonObject): JsonObject? {
    val item = row["item"] as? JsonObject ?: return null
    return JsonObject(item + listOfNotNull(
        row["position"]?.let { "ordinal" to it },
        row["sourceThreadId"]?.let { "sourceThreadId" to it },
        row["sourceItemId"]?.let { "sourceItemId" to it },
        row["visibility"]?.let { "_trefoilVisibility" to it },
        item["id"]?.let { "id" to it } ?: row["sourceItemId"]?.let { "id" to it },
    ).toMap())
}

private fun JsonObject.detailsLoaded() = (this["_trefoilDetailsLoaded"] as? JsonPrimitive)?.booleanOrNull == true

/**
 * T3 `turnItemNeedsDetailFetch` for `notification` items (client-runtime `work-log/itemDetail.ts`): the snapshot cut a
 * command notification's detail (`detailTruncated: true`, JSON true only), or left it blank on a run's single-command
 * summary whose command is shortened (`Command "…" finished`). A body already read with `orchestration.getTurnItem` is final.
 */
internal fun notificationDetailTruncated(item: JsonObject): Boolean = item.string("type") == "notification" && !item.detailsLoaded() &&
    (item.jsonLiteralTrue("detailTruncated") ||
        (item.optionalText("detail") == null && item.optionalText("runId") != null && truncatedCommandNotificationPrefix(item) != null))

/** T3 shared `truncatedCommandNotificationPrefix`: the shortened command of a single-command background notification. */
internal fun truncatedCommandNotificationPrefix(item: JsonObject): String? {
    if ((item["source"] as? JsonObject)?.string("kind") != "command") return null
    return truncatedCommandSummary.matchEntire(item.string("summary"))?.groupValues?.get(1)
}
private val truncatedCommandSummary = Regex("""^Command "(.+)…" (?:finished|failed|was stopped|updated)(?: \(exit -?\d+\))?$""")

/** A detail read is needed: omitted command/tool output, stripped file bodies, or a truncated notification. */
internal fun activityDetailsOmitted(item: JsonObject): Boolean = !item.jsonLiteralTrue("outputExpired") && detailsWithheld(item)

private fun detailsWithheld(item: JsonObject): Boolean =
    (item["outputOmitted"] as? JsonPrimitive)?.booleanOrNull == true || fileDetailsOmitted(item) || notificationDetailTruncated(item)

/** Replace only the fetched body; position, execution identity and current lifecycle remain authoritative. */
internal fun hydrateActivityProjection(projection: JsonObject, itemId: String, fullItem: JsonObject): JsonObject {
    val metadata = setOf("id", "threadId", "runId", "nodeId", "providerThreadId", "providerTurnId", "nativeItemRef",
        "parentItemId", "ordinal", "status", "title", "startedAt", "completedAt", "updatedAt", "sourceThreadId", "sourceItemId")
    fun hydrate(item: JsonObject): JsonObject {
        // Detail reads expand summarized input; retain its wire identity, including absent vs null.
        val compactInput = item["_trefoilCompactInput"] as? JsonObject ?: JsonObject(item.filterKeys { it == "input" })
        // The full read is untruncated; drop the snapshot's flag unless the reply repeats it.
        // The item as the stream sent it, so a persisted window drops the fetched body ([withoutFetchedDetails]).
        val base = item["_trefoilBase"] as? JsonObject ?: item
        return JsonObject(item.filterKeys { it != "detailTruncated" && it != "outputExpired" } + fullItem.filterKeys { it !in metadata } + mapOf(
            "outputOmitted" to JsonPrimitive(false), "_trefoilDetailsLoaded" to JsonPrimitive(true),
            "_trefoilCompactInput" to compactInput, "_trefoilBase" to base,
        ))
    }
    return JsonObject(projection + buildMap {
        (projection["visibleTurnItems"] as? JsonArray)?.let { rows ->
            put("visibleTurnItems", JsonArray(rows.map { element ->
                val row = element as? JsonObject ?: return@map element
                val item = row["item"] as? JsonObject ?: return@map row
                if (item.string("id") == itemId) JsonObject(row + ("item" to hydrate(item))) else row
            }))
        }
        (projection["turnItems"] as? JsonArray)?.let { items ->
            put("turnItems", JsonArray(items.map { element ->
                val item = element as? JsonObject ?: return@map element
                if (item.string("id") == itemId) hydrate(item) else item
            }))
        }
    })
}

/** [itemId] once `orchestration.getTurnItem` answered with no item: its body is no longer available (T3 `unavailable`). */
internal fun expireActivityProjection(projection: JsonObject, itemId: String): JsonObject =
    hydrateActivityProjection(projection, itemId, JsonObject(mapOf("outputExpired" to JsonPrimitive(true))))

/**
 * [projection] with every body read by `orchestration.getTurnItem` ([hydrateActivityProjection]) put back to the item the
 * stream sent: what the thread's window holds, for the disk cache. The same instance when nothing was fetched.
 */
internal fun withoutFetchedDetails(projection: JsonObject): JsonObject {
    fun base(item: JsonObject) = item["_trefoilBase"] as? JsonObject
    val rows = projection["visibleTurnItems"] as? JsonArray
    val items = projection["turnItems"] as? JsonArray
    val fetched = rows.orEmpty().any { ((it as? JsonObject)?.get("item") as? JsonObject)?.let(::base) != null } ||
        items.orEmpty().any { (it as? JsonObject)?.let(::base) != null }
    if (!fetched) return projection
    return JsonObject(projection + buildMap {
        rows?.let { put("visibleTurnItems", JsonArray(it.map { element ->
            val row = element as? JsonObject ?: return@map element
            val item = row["item"] as? JsonObject ?: return@map row
            base(item)?.let { original -> JsonObject(row + ("item" to original)) } ?: row
        })) }
        items?.let { put("turnItems", JsonArray(it.map { element -> (element as? JsonObject)?.let(::base) ?: element })) }
    })
}

/** File bodies are stripped without a wire omission flag; a local marker remembers explicit reads. */
internal fun fileDetailsOmitted(item: JsonObject): Boolean = item.string("type") == "file_change" &&
    (item["_trefoilDetailsLoaded"] as? JsonPrimitive)?.booleanOrNull != true &&
    listOf("diffStr", "oldStr", "newStr").none { item[it] is JsonPrimitive && item[it] != JsonNull } &&
    item.objects("changes").none { change -> listOf("diffStr", "oldStr", "newStr").any { change[it] is JsonPrimitive && change[it] != JsonNull } }

/** Keep fetched bodies while the server repeats the same stripped revision, never after an update. */
internal fun retainHydratedActivities(incoming: JsonObject, previous: JsonObject): JsonObject {
    var next = incoming
    // Most refreshes have no fetched bodies to keep: a raw scan skips rebuilding either projection's rows then.
    val rawRows = (previous["visibleTurnItems"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.get("item") as? JsonObject } ?: previous.objects("turnItems")
    if (rawRows.none { it.detailsLoaded() }) return incoming
    val loaded = presentationItems(previous).filter { it.detailsLoaded() }
    val incomingItems = presentationItems(incoming).associateBy { it.string("id") }
    val identity = listOf("type", "sourceThreadId", "sourceItemId", "runId", "nodeId", "providerTurnId", "status", "startedAt", "completedAt", "updatedAt", "input", "fileName", "outputRevision", "revision", "viewedImagePath", "toolName")
    loaded.forEach { old ->
        val current = incomingItems[old.string("id")]
        val compactInput = old["_trefoilCompactInput"] as? JsonObject ?: old
        if (current != null && identity.all { (if (it == "input") compactInput else old)[it] == current[it] } &&
            // A body read before the server deleted it stays readable.
            (activityDetailsOmitted(current) || current.jsonLiteralTrue("outputExpired"))) {
            next = hydrateActivityProjection(next, current.string("id"), old)
        }
    }
    return next
}

/** Match mobile's node ancestry resolution; native provider turns also carry an explicit attempt link. */
private fun attemptResolver(projection: JsonObject): (JsonObject) -> String? {
    val attempts = projection.objects("attempts")
    val byRootNode = attempts.filter { it.optionalText("rootNodeId") != null }.associateBy { it.string("rootNodeId") }
    val byId = attempts.associateBy { it.string("id") }
    val nodes = projection.objects("nodes").associateBy { it.string("id") }
    val turns = projection.objects("providerTurns").associateBy { it.string("id") }
    return resolve@{ item ->
        val runId = item.optionalText("runId") ?: return@resolve null
        var nodeId = item.optionalText("nodeId")
        val visited = mutableSetOf<String>()
        while (nodeId != null && visited.add(nodeId)) {
            byRootNode[nodeId]?.takeIf { it.string("runId") == runId }?.let { return@resolve it.optionalText("id") }
            val node = nodes[nodeId] ?: break
            byRootNode[node.string("rootNodeId")]?.takeIf { it.string("runId") == runId }
                ?.let { return@resolve it.optionalText("id") }
            nodeId = node.optionalText("parentNodeId")
        }
        val attemptId = turns[item.string("providerTurnId")]?.optionalText("runAttemptId")
        attemptId?.takeIf { byId[it]?.string("runId") == runId }
    }
}

/** [items] is [presentationItems] of [projection], passed in when the caller already built it. */
internal fun conversationMessages(projection: JsonObject, items: List<JsonObject> = presentationItems(projection)): List<ConversationMessage> {
    val resolveAttempt = attemptResolver(projection)
    val messageItems = items.filter { it.optionalText("messageId") != null }.associateBy { it.string("messageId") }
    val messages = projection.objects("messages")
    val orderedMessages = if (projection["visibleTurnItems"] is JsonArray) {
        val byId = messages.associateBy { it.string("id") }
        items.filter { it.string("type") in setOf("user_message", "assistant_message") }.map { item ->
            byId[item.string("messageId")] ?: buildJsonObject {
                put("id", item.string("messageId").ifBlank { item.string("id") })
                put("role", if (item.string("type") == "user_message") "user" else "assistant")
                put("text", item.string("text"))
                item["streaming"]?.let { put("streaming", it) }
                item["startedAt"]?.let { put("createdAt", it) }
                item["updatedAt"]?.let { put("updatedAt", it) }
                item["runId"]?.let { put("runId", it) }
                item["attachments"]?.let { put("attachments", it) }
                item["linkedSender"]?.let { put("linkedSender", it) }
                for (key in originKeys) item[key]?.let { put(key, it) }
            }
        }
    } else messages
    return orderedMessages.map { message ->
        val item = messageItems[message.string("id")]
        val linkedSender = (message["linkedSender"] ?: item?.get("linkedSender")) as? JsonObject
        val (text, origin) = presentedMessage(message, linkedSender)
        ConversationMessage(
            id = message.string("id"), role = message.string("role"), text = text, origin = origin,
            streaming = (message["streaming"] as? JsonPrimitive)?.booleanOrNull == true,
            createdAt = message.optionalText("createdAt"), updatedAt = message.optionalText("updatedAt"),
            runId = message.optionalText("runId") ?: item?.optionalText("runId"), ordinal = item?.ordinal(),
            nodeId = item?.optionalText("nodeId"), providerTurnId = item?.optionalText("providerTurnId"),
            runAttemptId = item?.let(resolveAttempt),
            inputIntent = message.optionalText("inputIntent") ?: item?.optionalText("inputIntent"),
            phase = item?.takeIf { it.string("type") == "assistant_message" }?.optionalText("phase"),
            itemStatus = item?.takeIf { it.string("type") == "user_message" }?.optionalText("status"),
            asyncDelivery = item?.takeIf { it.string("type") == "assistant_message" }?.optionalText("delivery") == "async",
            createdBy = item?.optionalText("createdBy") ?: message.optionalText("createdBy"),
            itemStartedAt = item?.optionalText("startedAt") ?: item?.optionalText("updatedAt"),
            linkedSender = linkedSender != null,
            linkedSenderEnvironmentId = linkedSender?.optionalText("environmentId"),
            attachments = ((message["attachments"] as? JsonArray) ?: (item?.get("attachments") as? JsonArray)).orEmpty().mapNotNull { element ->
                val attachment = element as? JsonObject ?: return@mapNotNull null
                val id = attachment.optionalText("id") ?: return@mapNotNull null
                val name = attachment.optionalText("name") ?: return@mapNotNull null
                RemoteFileReference(attachmentId = id, fileName = name, mimeType = attachment.optionalText("mimeType"), sizeBytes = (attachment["sizeBytes"] as? JsonPrimitive)?.longOrNull)
            },
        )
    }
}

private val originKeys = listOf("createdBy", "creationSource", "scheduledTaskId", "senderThreadId", "context")
private val legacyAutomationPrefix = Regex("^\\[Triggered by schedule task: [^\\r\\n]+]\\r?\\n\\r?\\n")
private const val ATTACHMENT_ONLY_PROMPT = "[User attached one or more files without additional text. Respond using the conversation context and the attached files.]"
private val ultrathinkPrefix = Regex("^Ultrathink:\\s*", RegexOption.IGNORE_CASE)
private val legacyAutomationId = Regex("^scheduled-task-message:(.+):\\d+:(?:scheduled|manual)$")

/** What a message says and who sent it (T3 `resolveUserMessagePresentation`); only `user` messages can have another sender. */
private fun presentedMessage(message: JsonObject, linkedSender: JsonObject?): Pair<String, MessageOrigin?> {
    val text = message.string("text")
    if (message.string("role") != "user") return text to null
    // The stored text names the guest for the agent; people see the guest's own words.
    (message.obj("context")["guest"] as? JsonObject)?.let { guest ->
        return (guest.optionalText("text") ?: text) to MessageOrigin.Guest(guest.optionalText("name") ?: "Guest")
    }
    if (message.optionalText("scheduledTaskId") != null) return text to MessageOrigin.Automation
    val createdBy = message.optionalText("createdBy")
    val legacy = legacyAutomationPrefix.find(text)
    if (legacy != null && (createdBy == "agent" || legacyAutomationId.matches(message.string("id"))))
        return text.substring(legacy.range.last + 1) to MessageOrigin.Automation
    // The agent needs words to start a turn; people sent only the attachments.
    return (if (text.replaceFirst(ultrathinkPrefix, "") == ATTACHMENT_ONLY_PROMPT) "" else text) to when {
        createdBy != "agent" -> null
        message.optionalText("creationSource") == "server" -> MessageOrigin.T3Code
        else -> MessageOrigin.Agent(message.optionalText("senderThreadId"), linkedSender?.optionalText("title"))
    }
}

/** Dynamic tools permit arbitrary JSON values instead of strings. */
private fun JsonObject.detailText(key: String): String? = when (val value = get(key)?.let(::withoutImageData)) {
    null, JsonNull -> null
    is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }
    else -> value.toString()
}

/** Image bytes are fetched only through assets, including when a provider sends full raw output. */
private fun withoutImageData(value: JsonElement): JsonElement = when (value) {
    is JsonArray -> JsonArray(value.map(::withoutImageData))
    is JsonObject -> if (value.string("type") == "image") buildJsonObject {
        put("type", "image")
        imageBlockMime(value)?.let { put("mimeType", it) }
    } else JsonObject(value.mapValues { withoutImageData(it.value) })
    else -> value
}

private val toolImageMimes = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
private const val maxToolImages = 8

private fun imageBlockMime(block: JsonObject): String? {
    if (block.string("type") != "image") return null
    // JS Predicate.isObject includes arrays: an array source cannot be a base64 source.
    if (block["source"] is JsonArray) return null
    val source = block["source"] as? JsonObject
    if (source != null && source.string("type") != "base64") return null
    val mime = (if (source == null) block["mimeType"] else source["media_type"]) as? JsonPrimitive
    return mime?.takeIf { it.isString }?.content?.lowercase()?.takeIf { it in toolImageMimes }
}

/** Matches shared toolOutput.ts: image blocks, base64 source or direct MIME; raster only, first 8. */
private fun toolImageMimes(value: JsonElement?): List<String> {
    val blocks = when (value) {
        is JsonArray -> value
        is JsonObject -> value["content"] as? JsonArray ?: JsonArray(listOf(value))
        null -> JsonArray(emptyList())
        else -> JsonArray(listOf(value))
    }
    return blocks.asSequence().mapNotNull { (it as? JsonObject)?.let(::imageBlockMime) }.take(maxToolImages).toList()
}

/** Timestamps are the normal wire revision; hashing the body also handles unversioned updates. */
private fun toolImageRevision(item: JsonObject): String {
    val fields = listOf("status", "startedAt", "completedAt", "updatedAt", "input", "viewedImagePath", "output", "outputRevision", "revision")
    val body = JsonObject(fields.mapNotNull { key -> item[key]?.let { key to it } }.toMap()).toString()
    return java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** [items] is [presentationItems] of [projection], passed in when the caller already built it. */
internal fun toolActivities(projection: JsonObject, items: List<JsonObject> = presentationItems(projection)): List<ToolActivity> {
    val resolveAttempt = attemptResolver(projection)
    val retries = setupRetries(projection, items)
    return items
    .filter { it.string("type") !in setOf("message", "user_message", "assistant_message", "user_input_request", "approval_request") }
    .map { item ->
        val kind = item.string("type")
        // A rendered page is shown by its own card; its input (the HTML) and output envelope never become text.
        val htmlRender = htmlRenderFromToolItem(kind, item.string("status"), item.optionalText("toolName"), item["output"])
        val sentMessage = sentMessageFromToolItem(kind, item.string("status"), item.optionalText("toolName"), item["output"])
        val ownRow = htmlRender != null || sentMessage != null
        // T3 notifications carry their body as `detail` (the label is `summary`).
        val primary = if (ownRow) "" else (listOf("input", "text", "markdown", "fileName", "pattern", "patterns", "message", "reason") +
            if (kind == "notification") listOf("detail") else emptyList())
            .firstNotNullOfOrNull { item.detailText(it) }.orEmpty()
        val output = if (ownRow) null else (structuredFileReadText(item) ?: item.detailText("output"))?.takeIf { it.isNotEmpty() }
        val sourceThreadId = item.optionalText("sourceThreadId") ?: projection.obj("thread").optionalText("id")
        val sourceItemId = item.optionalText("sourceItemId") ?: item.optionalText("id")
        val imageMimes = if (kind == "dynamic_tool") toolImageMimes(item["output"]) else emptyList()
        val viewedPath = if (kind == "dynamic_tool") (item["viewedImagePath"] as? JsonPrimitive)?.contentOrNull?.let(::normalizeViewedImagePath) else null
        val imageRevision = if (viewedPath != null || imageMimes.isNotEmpty()) toolImageRevision(item) else null
        val images = buildList {
            if (viewedPath != null) add(RemoteFileReference(path = viewedPath, fileName = viewedPath.substringAfterLast('/'), mimeType = imageMime(viewedPath), sourceThreadId = sourceThreadId, revision = imageRevision))
            imageMimes.forEachIndexed { index, mime -> add(RemoteFileReference(
                fileName = "tool-output-${index + 1}.${mime.substringAfter('/')}", mimeType = mime,
                toolOutputItemId = sourceItemId, toolOutputIndex = index, revision = imageRevision, sourceThreadId = sourceThreadId,
            )) }
        }
        val failure = (item["failure"] as? JsonObject)?.optionalText("message") ?: item.detailText("failure")
        val diff = item.detailText("diffStr") ?: listOfNotNull(item.detailText("oldStr"), item.detailText("newStr"))
            .joinToString("\n\n").takeIf { it.isNotBlank() }
        ToolActivity(
            id = item.string("id"), title = item.optionalText("title") ?: item.optionalText("toolName")
                ?: (if (kind == "notification") item.optionalText("summary") else null) ?: kind.replace('_', ' '),
            detail = listOfNotNull(primary.takeIf { it.isNotBlank() }, output, diff, item.detailText("changes"),
                item.detailText("results"), failure).distinct().joinToString("\n\n"),
            kind = kind, status = item.string("status"), startedAt = item.optionalText("startedAt"),
            completedAt = item.optionalText("completedAt"), runId = item.optionalText("runId"), ordinal = item.ordinal(),
            runAttemptId = resolveAttempt(item), nodeId = item.optionalText("nodeId"), providerTurnId = item.optionalText("providerTurnId"),
            parentItemId = item.optionalText("parentItemId"),
            input = if (ownRow) null else item.detailText("input") ?: item.detailText("pattern") ?: item.detailText("patterns"),
            output = output, exitCode = (item["exitCode"] as? JsonPrimitive)?.intOrNull,
            outputIndicatesFailure = (item["outputIndicatesFailure"] as? JsonPrimitive)?.booleanOrNull,
            outputOmitted = (item["outputOmitted"] as? JsonPrimitive)?.booleanOrNull == true || item.jsonLiteralTrue("outputExpired"),
            outputExpired = item.jsonLiteralTrue("outputExpired"),
            description = if (kind == "command_execution") item.optionalText("description")?.trim()?.takeIf(String::isNotEmpty) else null,
            outputTruncated = kind == "command_execution" && "savedOutputPath" in item,
            savedOutputPath = if (kind == "command_execution") item.optionalText("savedOutputPath") else null,
            providerRetry = if (kind == "error") providerRetry(item) else null,
            toolNonExecutionKind = item.optionalText("toolNonExecutionKind"),
            setupRetry = retries[item.string("id")],
            detailsOmitted = fileDetailsOmitted(item),
            fileName = item.optionalText("fileName"), diffStr = item.detailText("diffStr") ?: item.objects("changes").mapNotNull { it.detailText("diffStr") }.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            oldStr = item.detailText("oldStr"), newStr = item.detailText("newStr"),
            searchResults = item.detailText("results"), failure = failure,
            sourceThreadId = item.optionalText("sourceThreadId"), sourceItemId = item.optionalText("sourceItemId"),
            images = images, htmlRender = htmlRender, sentMessage = sentMessage,
            subagentId = if (kind == "subagent") item.optionalText("subagentId") else null,
            updatedAt = item.optionalText("updatedAt"),
            handoffChangesModel = kind == "handoff" && handoffChangesModel(item),
            noticeLevel = if (kind == "system_notice") item.optionalText("level") else null,
            detailTruncated = notificationDetailTruncated(item),
            mcpSignIn = mcpSignInTarget(kind, item, projection.obj("thread").optionalText("id")),
            handoffRequest = if (kind == "handoff_request") handoffRequest(item, projection.obj("thread").string("id"), item.optionalText("_trefoilVisibility")) else null,
            secretRequest = if (kind == "secret_request") secretRequest(item, projection.obj("thread").string("id"), item.optionalText("_trefoilVisibility")) else null,
            feedbackRequest = if (kind == "feedback_request") feedbackRequest(item, projection.obj("thread").string("id"), item.optionalText("_trefoilVisibility")) else null,
        )
    }
}

/** T3 `isShownByCaptain` for a `handoff` item: false when a lost session was handed to the same provider and model again. */
private fun handoffChangesModel(item: JsonObject): Boolean {
    val toProvider = item.optionalText("toProviderInstanceId")
    val toModel = item.optionalText("toModel")
    return (item["fromProviderInstanceIds"] as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull != toProvider } ||
        item.objects("fromModelSelections").any { it.optionalText("model") != toModel }
}

/** Null without a readable `retry.attempt`: the row then stays a plain provider error. */
private fun providerRetry(item: JsonObject): ProviderRetry? {
    val retry = item["retry"] as? JsonObject ?: return null
    return ProviderRetry(
        attempt = (retry["attempt"] as? JsonPrimitive)?.intOrNull ?: return null,
        maxAttempts = (retry["maxAttempts"] as? JsonPrimitive)?.intOrNull,
        delayMillis = (retry["retryDelayMs"] as? JsonPrimitive)?.longOrNull,
        usageLimit = (item["failure"] as? JsonObject)?.optionalText("class") == "usage_limit",
    )
}

private fun normalizeViewedImagePath(raw: String): String? {
    val value = raw.trim()
    val path = try {
        if (value.startsWith("file:", ignoreCase = true)) java.net.URI(value).takeIf { it.scheme.equals("file", ignoreCase = true) && it.rawAuthority == null && it.rawQuery == null && it.rawFragment == null }?.path
        else value
    } catch (_: Exception) { null } ?: return null
    if (!path.startsWith('/') || path.startsWith("//") || path.length > 1024 || path.any { it.isISOControl() || it == '\\' } || path.split('/').any { it == "." || it == ".." } || imageMime(path) == null) return null
    return path
}

private fun imageMime(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> null
}
