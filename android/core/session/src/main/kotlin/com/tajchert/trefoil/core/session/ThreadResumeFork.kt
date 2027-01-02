/* Resume and fork eligibility adapted from T3 Code (MIT): packages/client-runtime/src/state/threadExecution.ts
 * (`deriveResumableRunId`, `canResumeThread`), packages/shared/src/orchestrationV2ManualContinuation.ts
 * (`unsentManualContinuationSource`), packages/client-runtime/src/state/threadWorkflows.ts (`canForkProjectedAssistantItem`)
 * and packages/client-runtime/src/state/threadDetail.ts (`latestForkTargetAtomFamily`). Setup retries adapted from
 * packages/client-runtime/src/state/turnItemPresentation.ts (`workspacePreparationRetryRunIds`).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.RunResume
import com.tajchert.trefoil.core.model.SetupRetry
import com.tajchert.trefoil.core.model.ThreadForkPoint
import com.tajchert.trefoil.core.protocol.obj
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** What T3 clients send with a continuation; a server that knows `manualContinuationOfRunId` words the prompt itself. */
internal const val RESUME_RUN_TEXT = "Continue where you left off."
private const val WORKSPACE_MISSING_CODE = "t3_workspace_missing"
private const val WORKSPACE_PREPARATION_FAILED_CODE = "workspace_preparation_failed"
private const val WORKSPACE_PREPARATION_INPUT = "Preparing workspace"
private val FORKABLE_RUN_STATUSES = setOf("waiting", "completed", "interrupted", "failed", "cancelled")

private fun JsonObject.inactive(): Boolean = trimmedString("archivedAt") != null || trimmedString("deletedAt") != null
private fun hasPendingRequest(projection: JsonObject) = projection.objects("runtimeRequests").any { it.string("status") == "pending" }

/** The stopped, usage-limited or folder-missing run T3 offers to resume, or null when there is none. */
internal fun runResume(projection: JsonObject): RunResume? {
    if (projection.obj("thread").inactive()) return null
    val runs = projection.objects("runs")
    val run = latestExecutedRun(runs) ?: return null
    val resumable = when (run.string("status")) {
        "interrupted" -> true
        "failed" -> {
            val turnItems = projection.objects("turnItems")
            val failure = latestRootProviderFailure(run, turnItems)
            failure?.string("code") == WORKSPACE_MISSING_CODE ||
                (failure?.string("class") == "usage_limit" && shownErrorClass(projection, runs, turnItems) == "usage_limit")
        }
        else -> false
    }
    val id = run.trimmedString("id")
    if (!resumable || id == null) return null
    // A provider that cannot pick its session up again can only be sent a prompt it never received.
    val capabilities = runProviderSession(projection, run)?.obj("capabilities")
    if (capabilities?.obj("turns")?.flag("supportsNativeResume") == false && unsentContinuationSource(projection, id) == null) return null
    return RunResume(id, blocked = hasPendingRequest(projection))
}

/** T3 `runtime.lastErrorClass`: the presented run's failure class, unless a different live session error supersedes it. */
private fun shownErrorClass(projection: JsonObject, runs: List<JsonObject>, turnItems: List<JsonObject>): String? {
    val sessionError = providerSessionError(projection)
    val presented = usageLimitRunPresentedAsLatest(runs, turnItems, sessionError) ?: latestUnheldRun(runs) ?: return null
    val failure = latestRootProviderFailure(presented, turnItems) ?: return null
    return failure.string("class").takeIf { sessionError == null || sessionError == failure.trimmedString("message") }
}

private fun runProviderSession(projection: JsonObject, run: JsonObject): JsonObject? {
    val sessions = projection.objects("providerSessions")
    val sessionId = run.trimmedString("providerThreadId")
        ?.let { id -> projection.objects("providerThreads").firstOrNull { it.string("id") == id } }?.trimmedString("providerSessionId")
        ?: return sessions.lastOrNull { it.string("providerInstanceId") == run.string("providerInstanceId") }
    return sessions.firstOrNull { it.string("id") == sessionId }
}

/** The run whose prompt never reached the provider, following continuations back from [runId]; null once one was accepted. */
private fun unsentContinuationSource(projection: JsonObject, runId: String): String? {
    val runs = projection.objects("runs").associateBy { it.string("id") }
    val accepted = projection.objects("providerTurns").filter { it.flag("promptDropped") != true }.mapNotNullTo(HashSet()) { it.trimmedString("runAttemptId") }
    val visited = HashSet<String>()
    var source = runId
    while (visited.add(source)) {
        val run = runs[source] ?: return null
        val attempts = projection.objects("attempts").filter { it.string("runId") == source }
        fun lastOrdinal(matching: (JsonObject) -> Boolean) = attempts.filter(matching).maxOfOrNull { (it["attemptOrdinal"] as? JsonPrimitive)?.intOrNull ?: 0 } ?: 0
        val acceptedOrdinal = lastOrdinal { it.string("id") in accepted }
        if (lastOrdinal { it.string("reason") == "steering_restart" } > acceptedOrdinal) return source
        if (acceptedOrdinal > 0) return null
        source = run.trimmedString("manualContinuationOfRunId") ?: return source
    }
    return null
}

/**
 * The last completed assistant reply when T3 can fork from it. Null while its run is still going, a request is pending, or the
 * provider supports neither a native fork from a turn nor a full handoff. Unknown capabilities allow it, as upstream.
 */
internal fun threadForkPoint(projection: JsonObject, items: List<JsonObject> = presentationItems(projection)): ThreadForkPoint? {
    val thread = projection.obj("thread")
    if (thread.inactive() || hasPendingRequest(projection)) return null
    val threadId = thread.trimmedString("id") ?: return null
    val item = items.lastOrNull { it.string("type") == "assistant_message" && it.string("status") == "completed" } ?: return null
    val runId = item.trimmedString("runId") ?: return null
    val source = item.trimmedString("sourceThreadId") ?: threadId
    if (source == threadId && !sourceAllowsFork(projection, runId, item.string("providerThreadId"))) return null
    return ThreadForkPoint(source, runId, item.trimmedString("messageId") ?: item.string("id"))
}

/**
 * For a reply [point] inherited from another thread: whether that thread's run and agent allow the fork, as upstream reads
 * them from its cached projection ([cached]). A source that is not in memory allows it, and the server decides.
 */
internal fun inheritedForkAllowed(projection: JsonObject, threadId: String?, point: ThreadForkPoint, cached: (String) -> JsonObject?): Boolean {
    if (point.sourceThreadId == threadId) return true
    val source = cached(point.sourceThreadId) ?: return true
    val item = presentationItems(projection).lastOrNull { it.string("type") == "assistant_message" && it.string("runId") == point.runId }
    return sourceAllowsFork(source, point.runId, item?.string("providerThreadId").orEmpty())
}

/** [source] is the projection of the thread that ran [runId]; what it does not know allows the fork. */
private fun sourceAllowsFork(source: JsonObject, runId: String, providerThreadId: String): Boolean {
    val run = source.objects("runs").firstOrNull { it.string("id") == runId }
    if (run != null && run.string("status") !in FORKABLE_RUN_STATUSES) return false
    val sessionId = source.objects("providerThreads").firstOrNull { it.string("id") == providerThreadId }?.trimmedString("providerSessionId")
    val session = sessionId?.let { id -> source.objects("providerSessions").firstOrNull { it.string("id") == id } }
    return canForkFrom(session?.get("capabilities") as? JsonObject)
}

private fun canForkFrom(capabilities: JsonObject?): Boolean {
    if (capabilities == null) return true
    val threads = capabilities.obj("threads")
    return (threads.flag("canForkThread") == true && threads.flag("canForkFromTurn") == true && capabilities.obj("identity").string("nativeThreadIds") == "strong") ||
        capabilities.obj("context").flag("supportsFullThreadHandoff") == true
}

/**
 * The setups T3 can retry, by the id of the row in [items] that says why each stopped: the `error` of a failed one, the
 * `run_interrupt_result` of one stopped before its turn started. Servers that never send `workspacePreparation` offer none.
 */
internal fun setupRetries(projection: JsonObject, items: List<JsonObject>): Map<String, SetupRetry> {
    val stopped = projection.objects("runs").filter { run ->
        val preparation = run["workspacePreparation"] as? JsonObject ?: return@filter false
        when (run.string("status")) {
            "failed" -> true
            "interrupted" -> run.trimmedString("startedAt") == null && preparation.string("type") == "worktree"
            else -> false
        }
    }
    val thread = projection.obj("thread")
    val threadId = thread.trimmedString("id")
    if (stopped.isEmpty() || threadId == null || thread.inactive()) return emptyMap()
    val turnItems = projection.objects("turnItems")
    return buildMap {
        for (run in stopped) {
            val runId = run.trimmedString("id") ?: continue
            val stoppedAt = run.trimmedString("completedAt") ?: continue
            val failed = run.string("status") == "failed"
            fun failure(item: JsonObject) = item.string("type") == "error" && item.string("status") == "failed" &&
                item.obj("failure").string("code") == WORKSPACE_PREPARATION_FAILED_CODE
            val retryable = turnItems.any { item ->
                item.string("runId") == runId && if (failed) failure(item) else item.string("type") == "command_execution" &&
                    item.string("input") == WORKSPACE_PREPARATION_INPUT && item.string("status") == "interrupted"
            }
            if (!retryable) continue
            val row = items.lastOrNull { it.string("runId") == runId && if (failed) failure(it) else it.string("type") == "run_interrupt_result" && it.string("status") != "cancelled" }
            row?.trimmedString("id")?.let { put(it, SetupRetry(threadId, runId, stoppedAt)) }
        }
    }
}

/** The body of the `message.dispatch` that continues [runId]; [provenance] adds who sends it. */
internal fun resumeRunMessage(runId: String, messageId: String, provenance: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
    provenance()
    put("messageId", messageId); put("manualContinuationOfRunId", runId)
    put("text", RESUME_RUN_TEXT); put("attachments", JsonArray(emptyList()))
    put("dispatchMode", buildJsonObject { put("type", "start_immediately") })
}

/** `thread.fork` of [sourceThreadId] into the client-chosen [targetThreadId]: at [runId], else at the latest stable point. */
internal fun forkCommand(commandId: String, sourceThreadId: String, targetThreadId: String, runId: String?, title: String?, sideChat: Boolean, provenance: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
    put("type", "thread.fork"); put("commandId", commandId)
    provenance()
    put("sourceThreadId", sourceThreadId); put("targetThreadId", targetThreadId)
    put("sourcePoint", buildJsonObject { if (runId != null) { put("type", "run"); put("runId", runId) } else put("type", "latest_stable") })
    if (title != null) put("title", title)
    if (sideChat) put("sideChat", true)
}
