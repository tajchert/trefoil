package com.tajchert.trefoil.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class SavedEnvironment(val id: String, val name: String, val baseUrl: String, val accessToken: String, val ssh: SshProfile? = null, val allowInsecureHttp: Boolean = false,
    /** Learned routes only (see Routes.kt); the paired address stays in [baseUrl]. Defaults keep old vault JSON decodable. */
    val routes: List<EnvironmentRoute> = emptyList(),
    /** T3 `token_type`. A [AccessTokenType.DPoP] token is bound to this device's proof key; old vault JSON has none and stays Bearer. */
    val tokenType: AccessTokenType = AccessTokenType.Bearer,
    /** Expiry the server reported at pairing (`expires_in`), epoch millis; null when it did not say. Informational: the server decides. */
    val accessTokenExpiresAtMillis: Long? = null,
    /** Kept at the top of the machine list and switcher. Local to this device, like [name]. */
    val pinned: Boolean = false) {
    override fun toString() = "SavedEnvironment(credentials=***)"
}
/** Pinned machines first, each group in its saved order. */
fun List<SavedEnvironment>.pinnedFirst(): List<SavedEnvironment> = sortedByDescending { it.pinned }
/** Authorization scheme of a saved access token: `Authorization: Bearer`, or `Authorization: DPoP` plus a per-request proof (RFC 9449). */
@Serializable enum class AccessTokenType { Bearer, DPoP }
/** [Serializable] for the encrypted on-device shell cache only; the wire format is parsed by the client, not by this. */
@Serializable
data class Project(val id: String, val title: String, val path: String = "",
    /** T3 `isScratchProject`: the server's scratch workspace (or a project the wire marks `isScratch`); it never changes project. */
    val isScratch: Boolean = false,
    /** T3 `repositoryIdentity.canonicalKey` (see [RepositoryKeys]); null for a folder with no remote or an older server. */
    val repositoryKey: String? = null)
/** [Serializable] for the encrypted on-device shell cache only (see [ThreadSummary.movedFrom]). */
@Serializable
data class ThreadTarget(val environmentId: String, val threadId: String)
enum class ThreadAction { Settle, Unsettle, Pin, Unpin, Rename, Snooze, Wake, MarkUnread }
/** The pending undo of the last settle; [count] rows when it was a bulk settle, [target] being the first of them. */
data class SettlementUndo(val token: String, val target: ThreadTarget, val count: Int = 1)
/** T3 `ThreadCaptain`: when the thread became a captain, and the status line it last wrote. */
@Serializable
data class ThreadCaptain(val promotedAt: String, val status: String? = null)
/** [Serializable] for the encrypted on-device shell cache only (see [Project]); new fields need defaults. */
@Serializable
data class ThreadSummary(
    val id: String, val projectId: String, val title: String, val status: String = "idle",
    val createdAt: String? = null, val updatedAt: String? = null,
    val latestUserMessageAt: String? = null, val latestUserAuthoredMessageAt: String? = null,
    val archivedAt: String? = null, val archived: Boolean = false,
    val pinnedAt: String? = null, val settledAt: String? = null, val settledOverride: String? = null,
    val activeOrderKey: String? = null, val pinOrderKey: String? = null,
    val pendingRequestKind: String? = null, val latestMessage: String = "",
    val branch: String? = null, val model: String? = null,
    val blockedOnThreadWait: Boolean? = null, val activityRunStatus: String? = null,
    val snoozedUntil: String? = null, val unsettledAt: String? = null,
    val latestRunRequestedAt: String? = null, val latestRunCompletedAt: String? = null,
    val latestRunStartedAt: String? = null, val activityRunStartedAt: String? = null,
    val activityRunStartedAtPresent: Boolean = false,
    val latestRunId: String? = null, val activeRunId: String? = null,
    val providerInstanceId: String? = null, val modelInstanceId: String? = null,
    val providerInstanceHistory: List<String> = emptyList(),
    val parentThreadId: String? = null, val relationshipToParent: String? = null,
    val sideChat: Boolean = false, val creationSource: String? = null, val deletedAt: String? = null,
    val activeProviderThreadId: String? = null, val activityRunStatusPresent: Boolean = false,
    val snoozedAt: String? = null, val pendingRequestId: String? = null,
    val pendingRequestCreatedAt: String? = null, val pendingRequestBlocking: Boolean? = null,
    val pendingGuestMessageCount: Int = 0,
    val interactionMode: String? = null, val hasActionableProposedPlan: Boolean = false,
    val latestUserAuthoredMessageAtPresent: Boolean = false,
    val completionHeldBackgroundWork: Boolean = false,
    /** T3 `latestRunStopRequested`: the user stopped the latest run, so its completion is not news. */
    val latestRunStopRequested: Boolean = false,
    /** T3 `latestRunBackgroundWake`: the latest run was started by a background task waking the agent. */
    val latestRunBackgroundWake: Boolean = false,
    /** T3 `pendingRuntimeRequest.userOnly`: a card only the user can answer (secret, link), not the coordinator. */
    val pendingRequestUserOnly: Boolean = false,
    /** T3 `lineage.workflowStep`: an agent step of a workflow run, listed only inside the run. */
    val workflowStep: Boolean = false,
    /** T3 `monitorHoldsWakeCompletion`: a background-wake run whose non-pull-request-watch monitor is still pending. */
    val monitorHoldsWakeCompletion: Boolean = false,
    /** T3 shell `issues[]`: the issues this thread links. Defaults keep old shell caches decodable. */
    val issues: List<ThreadIssueLink> = emptyList(),
    /** T3 shell `handoff`: the thread is moving, or moved, to a linked environment. Newer than the pin, optional. */
    val handoff: ThreadHandoff? = null,
    /** T3 shell `worktreePath`: the thread's own worktree; null runs in the project root. */
    val worktreePath: String? = null,
    /** T3 shell `lastError` (the provider runtime's last error). May carry a missing-workspace message; see [missingWorkspacePath]. */
    val lastError: String? = null,
    /** T3 `linkOrigin`: the linked environment whose agent started this work here. Null for ordinary threads. */
    val linkOrigin: ThreadLinkOrigin? = null,
    /** T3 `delegatedFrom`: a linked environment's thread delegated this one, so its outcome reaches the user through that parent. */
    val delegatedFrom: ThreadDelegatedFrom? = null,
    /** T3 `pendingBackgroundTasks[]` has an entry with `needsUserAction: true`. */
    val backgroundWorkNeedsUserAction: Boolean = false,
    /** Newest `needsUserActionAt` among `pendingBackgroundTasks[]` entries with `needsUserAction: true`. */
    val backgroundWorkUserActionAt: String? = null,
    /** T3 `subagentUserWait` id for the winning `needsUserAction` background task (`background:<taskId>[@<at>]`). */
    val backgroundWorkUserWaitId: String? = null,
    /** Whether `pendingBackgroundTasks[]` holds a non-pull-request-watch monitor (needed for sparse `latestRunBackgroundWake` patches). */
    val hasPendingMonitor: Boolean = false,
    /** T3 shell `group`: optional group `{id, name}` this thread belongs to; blanked while [ClientState.threadGroupsEnabled] is off. */
    val group: ThreadGroup? = null,
    /** T3 shell `lastVisitedAt`: the server's last recorded visit; see [hasUnseenCompletion]. */
    val lastVisitedAt: String? = null,
    /** The server sent `lastVisitedAt`, possibly null; see [tracksVisits]. */
    val lastVisitedAtPresent: Boolean = false,
    /** T3 shell `latestRunQuiet`: the latest run was a scheduled check that said nothing. */
    val latestRunQuiet: Boolean = false,
    /** T3 shell `lastResultAt`: when the last result before the latest quiet runs came in; read only while [latestRunQuiet]. */
    val lastResultAt: String? = null,
    /** T3 shell `latestRunPermissionDenied`: the latest run ended on tool calls the provider blocked; see [hasUnseenPermissionDenial]. */
    val latestRunPermissionDenied: Boolean = false,
    /** T3 shell `movedFrom`: the thread on another environment this one continues; see [movedThreadCopyIds]. */
    val movedFrom: ThreadTarget? = null,
    /** T3 shell `captain`: set while this thread runs the user's other threads. Parsed whether or not the Labs setting is on. */
    val captain: ThreadCaptain? = null,
    /** Derived from child shells for presentation; never supplied by a shell row, so never cached. */
    @Transient val pendingChildRequestKind: String? = null,
    /** `modelSelection.options` by option id (reasoning effort and so on). Defaults keep old shell caches decodable. */
    val modelOptions: Map<String, String> = emptyMap(),
)
data class ConversationMessage(
    val id: String, val role: String, val text: String, val streaming: Boolean = false,
    val createdAt: String? = null, val updatedAt: String? = null,
    val runId: String? = null, val ordinal: Int? = null,
    val runAttemptId: String? = null, val nodeId: String? = null, val providerTurnId: String? = null,
    val attachments: List<RemoteFileReference> = emptyList(),
    /** User messages only: T3 `inputIntent` (`steer`, `promoted_queued_to_steer`, `queued_turn`, ...), when sent. */
    val inputIntent: String? = null,
    /** T3 `linkedSender`: a message a linked environment's thread sent here (e.g. the one that opens a moved thread). */
    val linkedSender: Boolean = false,
    /** T3 `linkedSender.environmentId`: the linked environment that sent it. */
    val linkedSenderEnvironmentId: String? = null,
    /** Assistant messages only: T3 `phase` (`commentary`, `partial_answer`, `final_answer`), when the provider reports one. */
    val phase: String? = null,
    /** Assistant messages only: T3 `delivery == "async"`, a note sent outside the response; never its answer. */
    val asyncDelivery: Boolean = false,
    /** User messages only: the status of the message's turn item (`pending`, `failed`, `cancelled`, ...), when sent. */
    val itemStatus: String? = null,
    /** User messages only: who wrote it when the user did not; [text] is then what that sender said. */
    val origin: MessageOrigin? = null,
    /** T3 `createdBy` (`user`, `agent`, `system`), when sent. */
    val createdBy: String? = null,
    /** The turn item's `startedAt ?? updatedAt`; null without an item. */
    val itemStartedAt: String? = null,
)

/** The sender of a `user` message the user did not type (T3 `resolveUserMessagePresentation`). */
sealed interface MessageOrigin {
    /** Another agent; [senderThreadId] is its thread here, [senderTitle] the title a linked environment sent along. */
    data class Agent(val senderThreadId: String? = null, val senderTitle: String? = null) : MessageOrigin
    /** A scheduled task. */
    data object Automation : MessageOrigin
    /** T3 Code itself. */
    data object T3Code : MessageOrigin
    /** A guest of a shared thread. */
    data class Guest(val name: String) : MessageOrigin
}
data class ToolActivity(
    val id: String, val title: String, val detail: String = "",
    val kind: String = "", val status: String = "",
    val startedAt: String? = null, val completedAt: String? = null,
    val runId: String? = null, val ordinal: Int? = null,
    val runAttemptId: String? = null, val nodeId: String? = null, val providerTurnId: String? = null,
    val parentItemId: String? = null,
    val input: String? = null, val output: String? = null, val exitCode: Int? = null,
    val outputIndicatesFailure: Boolean? = null, val outputOmitted: Boolean = false,
    val detailsOmitted: Boolean = false,
    val fileName: String? = null, val diffStr: String? = null,
    val oldStr: String? = null, val newStr: String? = null,
    val searchResults: String? = null, val failure: String? = null,
    val sourceThreadId: String? = null, val sourceItemId: String? = null,
    val images: List<RemoteFileReference> = emptyList(),
    /** Set only for a completed, non-error `html_render` dynamic_tool item. */
    val htmlRender: HtmlRenderReference? = null,
    /** What a `send_to_user` or `message_user` call said: drawn as the agent's own message, not as a tool row. */
    val sentMessage: String? = null,
    /** `subagent` items only: the projection's `subagents[].id` this item reports on. */
    val subagentId: String? = null,
    /** The turn item's last update; T3 times a work entry from `startedAt ?? updatedAt`. */
    val updatedAt: String? = null,
    /** `handoff` items only: the conversation moved to another provider or model. */
    val handoffChangesModel: Boolean = false,
    /** `system_notice` items only: T3 `level` (`info`, or absent/other for a warning). */
    val noticeLevel: String? = null,
    /** `handoff_request` items only. */
    val handoffRequest: HandoffRequest? = null,
    /** `secret_request` items only: what was asked and how it ended, never a value. */
    val secretRequest: SecretRequest? = null,
    /** `feedback_request` items only. */
    val feedbackRequest: FeedbackRequest? = null,
    /** `notification` items only: T3 `detailTruncated`, the full text is read with `orchestration.getTurnItem`. */
    val detailTruncated: Boolean = false,
    /** `system_notice` items only: T3 `mcpSignIn`, an MCP server of the agent waiting for an OAuth sign-in. */
    val mcpSignIn: McpSignInTarget? = null,
    /** T3 `outputExpired`, or a detail read that found no item: the omitted body is gone from the server and cannot be loaded. */
    val outputExpired: Boolean = false,
    /** `command_execution` items only: the agent's own short description of the command. */
    val description: String? = null,
    /** `command_execution` items only: T3 sent `savedOutputPath`, null included, so the provider cut the output. */
    val outputTruncated: Boolean = false,
    /** Where the provider saved the whole output on the server's machine; null when it did not. */
    val savedOutputPath: String? = null,
    /** `error` items only: the provider retried the request; the item's status says how that is going. */
    val providerRetry: ProviderRetry? = null,
    /** Why a tool call never ran (`toolNonExecutionKind`), e.g. `user-rejected`; null when it ran or the server does not say. */
    val toolNonExecutionKind: String? = null,
    /** Set on the one row that says why the worktree setup of its run stopped, while T3 can retry it. */
    val setupRetry: SetupRetry? = null,
)
/** T3 `OrchestrationV2ProviderRetryMetadata` of an `error` item, with whether its failure class is `usage_limit`. */
data class ProviderRetry(val attempt: Int, val maxAttempts: Int? = null, val delayMillis: Long? = null, val usageLimit: Boolean = false)
/**
 * The MCP server a `system_notice` asks to sign in to (T3 `mcpSignIn.server`), with the notice's thread and provider
 * thread (T3 `providerThreadId`, required by `provider.mcpSignIn.*`).
 */
data class McpSignInTarget(val threadId: String, val providerThreadId: String, val server: String)
/** `provider.mcpSignIn.start`: the page to approve access in, or null with [signedInAt] when already signed in. */
data class McpSignInStart(val authorizationUrl: String?, val signedInAt: String?)
/** The server refused an MCP sign-in step (`ProviderMcpSignInError` / `EnvironmentAuthorizationError`); [message] is safe to show. */
class McpSignInRefused(message: String) : IllegalStateException(message)
/** How a message sent while the thread works is delivered (T3 `ActiveTurnComposerAction` `queue` / `steer`). */
enum class FollowUpMode { Queue, Steer }
/**
 * A user message waiting in the selected thread's queue: its queued run and message, with the message text.
 * [canSendNow]: T3 queue eligibility for [TrefoilClient.steerQueuedMessage] — with no active run the thread is not
 * archived or deleted; with one, the turn accepts a promoted steer (`canPromoteToSteer`) and the message does not start
 * a fresh session (unless the target is a `/compact` turn, which is skipped instead). Write gating is the caller's job.
 */
data class QueuedMessage(val runId: String, val messageId: String, val text: String, val canSendNow: Boolean = false)
data class ConversationRun(
    val id: String, val status: String,
    val requestedAt: String? = null, val startedAt: String? = null, val completedAt: String? = null,
    val workStartedAt: String? = null, val ordinal: Int? = null,
    val activeAttemptId: String? = null, val userMessageId: String? = null,
    val providerInstanceId: String? = null, val modelInstanceId: String? = null, val model: String? = null,
    /** T3 `ThreadRunSummary.turnEnded`: the active attempt's latest provider turn is no longer pending or running. */
    val turnEnded: Boolean = false,
    /** T3 `queueHeld`: a queued run held back from starting. */
    val queueHeld: Boolean = false,
    /** T3 `usageLimitRunPresentedAsLatest`: this usage-limited run stays the thread's latest run. */
    val presentedAsLatest: Boolean = false,
)
data class RunAttempt(
    val id: String, val runId: String, val status: String,
    val attemptOrdinal: Int? = null, val reason: String? = null,
    val startedAt: String? = null, val completedAt: String? = null,
    val rootNodeId: String? = null, val providerInstanceId: String? = null, val providerTurnId: String? = null,
)
/** Routing identity comes from the server catalog, independently of its model names. */
data class ProviderInstance(
    val instanceId: String, val driver: String,
    val displayName: String? = null, val accentColor: String? = null, val enabled: Boolean = true,
    /** Server `ServerProvider.usageLimits`; null when the provider reports none. Last good value is kept by the server. */
    val usageLimits: ProviderUsageLimits? = null,
    /** Server `ServerProvider.versionAdvisory`; null when absent. */
    val versionAdvisory: ProviderVersionAdvisory? = null,
    /** Server `ServerProvider.updateState`; null when absent. */
    val updateState: ProviderUpdateState? = null,
    /** Server `ServerProvider.compatibilityAdvisory.latestVersionStatus` ("compatible" | "broken" | "unsupported" | ...); null when absent. */
    val latestVersionCompatibility: String? = null,
)
/** The queued message [runId] can only be sent by stopping attempt [attemptId] of the active run [targetRunId]. */
data class QueuedSkillRestart(val environmentId: String, val threadId: String, val runId: String, val targetRunId: String, val attemptId: String)

/** [TrefoilClient.steerQueuedMessage] was refused because the queued skill needs a new turn; nothing changed. */
class QueuedSkillNeedsNewTurn(val restart: QueuedSkillRestart) : IllegalStateException("This provider doesn't allow sending skills in a steer.")

/** The server refused [TrefoilClient.restartForQueuedSkill]; the message is its reason. */
class QueuedSkillRestartRefused(message: String) : IllegalStateException(message)

/** [allowCustom] is T3 `allowCustomAnswer != false` (a typed answer is accepted); [minSelections] the fewest options a required multi-select needs, [maxSelections] the most a multi-select takes. */
data class Question(
    val id: String, val title: String, val options: List<String> = emptyList(), val multiple: Boolean = false, val required: Boolean = true, val allowCustom: Boolean = true, val minSelections: Int? = null, val maxSelections: Int? = null,
    /** A multi-select the wire does not mark `required`: choosing nothing is an answer. */
    val emptyAllowed: Boolean = false)
data class RuntimeRequest(val id: String, val title: String, val detail: String = "", val questions: List<Question> = emptyList(), val canApprove: Boolean = true)
/**
 * [supportedRuntimeModes] empty means the provider reports none: every mode is allowed.
 * [descriptors] are the model's `capabilities.optionDescriptors` (unknown types skipped). Compare models
 * with [sameModelAs], never `==`: descriptors may change between catalog refreshes.
 */
data class ModelOption(
    val instanceId: String, val model: String, val label: String = model, val supportedRuntimeModes: List<RuntimeMode> = emptyList(),
    val descriptors: List<ModelOptionDescriptor> = emptyList(),
    /** Catalog metadata (T3 `ServerProviderModel`): optional short name, backend, legacy/default flags and `badge` ("new"). */
    val shortName: String? = null, val subProvider: String? = null, val isLegacy: Boolean = false, val isDefault: Boolean = false, val badge: String? = null,
    /** A model the user added (`isCustom`); never hidden from new-thread defaults. */
    val isCustom: Boolean = false,
    /** What the provider wants users to know before they pick this model (`notice`), plain text. */
    val notice: String? = null,
) {
    /** The model's reasoning control (T3 `isReasoningSelect`): the first reasoning select. */
    val reasoning: ModelOptionDescriptor.Select? get() = descriptors.filterIsInstance<ModelOptionDescriptor.Select>().firstOrNull { it.isReasoning }
    /** The model's Fast mode switch: the boolean descriptor `fastMode`. */
    val fastMode: ModelOptionDescriptor.Toggle? get() = descriptors.filterIsInstance<ModelOptionDescriptor.Toggle>().firstOrNull { it.id == FAST_MODE_OPTION_ID }
    fun descriptor(id: String): ModelOptionDescriptor? = descriptors.firstOrNull { it.id == id }
    /** Same provider instance and model slug. */
    fun sameModelAs(other: ModelOption?): Boolean = other != null && instanceId == other.instanceId && model == other.model
}
data class ModelOptionChoice(
    val id: String, val label: String, val description: String? = null, val isDefault: Boolean = false,
    /** Values of the model's other options that cannot run with this choice. One side names the pair. */
    val conflictsWith: List<ModelOptionConflict> = emptyList(),
)
/** Value [value] (String or Boolean) of option [id]. */
data class ModelOptionConflict(val id: String, val value: Any)
/** T3 `ProviderOptionDescriptor`. */
sealed interface ModelOptionDescriptor {
    val id: String; val label: String; val description: String?
    data class Select(
        override val id: String, override val label: String, override val description: String? = null,
        val choices: List<ModelOptionChoice>, val currentValue: String? = null,
        val promptInjectedValues: List<String> = emptyList(), val isReasoning: Boolean = false,
    ) : ModelOptionDescriptor {
        /** Choices a picker offers: prompt-injected values (e.g. Claude "Ultrathink") are hidden. */
        val selectableChoices: List<ModelOptionChoice> get() = choices.filter { it.id !in promptInjectedValues }
    }
    data class Toggle(override val id: String, override val label: String, override val description: String? = null, val currentValue: Boolean? = null) : ModelOptionDescriptor
}
/** Option value: String or Boolean. */
typealias ModelOptionValues = Map<String, Any>
/** T3 `RuntimeMode` literals; labels mirror T3 web `runtimeModeConfig`. */
enum class RuntimeMode(val wire: String, val label: String, val description: String) {
    ApprovalRequired("approval-required", "Supervised", "Ask before commands and file changes."),
    AutoAcceptEdits("auto-accept-edits", "Auto-accept edits", "Auto-approve edits, ask before other actions."),
    Auto("auto", "Auto", "Supported providers approve routine actions; others still ask."),
    FullAccess("full-access", "Full access", "Allow commands and edits without prompts.");
    companion object { fun fromWire(value: String?): RuntimeMode? = entries.firstOrNull { it.wire == value } }
}
/** T3 `ThreadEnvMode`: a new thread runs in the project's checkout ([Local]) or a new Git worktree ([Worktree]). */
enum class ThreadEnvMode(val wire: String, val label: String, val description: String) {
    Local("local", "Current checkout", "Work directly in the project folder."),
    Worktree("worktree", "New worktree", "Start in a new Git worktree on its own branch.");
    companion object { fun fromWire(value: String?): ThreadEnvMode? = entries.firstOrNull { it.wire == value } }
}
/** A configured T3 `ModelSelection` (settings `defaultModelSelection`): instance, model slug and explicit options. */
data class ModelDefault(val instanceId: String, val model: String, val options: ModelOptionValues = emptyMap())
/** New-thread defaults one scope sets; null means the scope does not set it (the wider scope applies). */
data class NewThreadDefaults(val model: ModelDefault? = null, val runtimeMode: RuntimeMode? = null, val envMode: ThreadEnvMode? = null)

/** Models a new thread may default to: not hidden, or custom; every model when all of them are hidden. */
fun ClientState.defaultableModels(): List<ModelOption> =
    models.filter { it.isCustom || it.model !in modelPreferences.hiddenModels[it.instanceId].orEmpty() }.ifEmpty { models }
/**
 * T3 `resolveProjectSettings` for new threads: a project override wins over the environment setting. A configured
 * model the catalog does not offer (provider disabled, model gone) is skipped, so the next scope applies; with neither,
 * [NewThreadSettings.model] is the catalog's first model. Options keep only values the model still offers. Hidden models
 * are never a default (configured or first) unless custom, or every model is hidden.
 */
fun ClientState.newThreadSettings(projectId: String?): NewThreadSettings {
    val project = projectId?.let { projectDefaults[it] }
    val defaultable = defaultableModels()
    fun offered(selection: ModelDefault?) = selection?.let { s -> defaultable.firstOrNull { it.instanceId == s.instanceId && it.model == s.model }?.let { it to s } }
    val (model, selection) = offered(project?.model) ?: offered(defaultModelSelection) ?: (defaultable.firstOrNull() to null)
    return NewThreadSettings(model, selection?.let { model?.validOptions(it.options) }.orEmpty(), project?.runtimeMode ?: defaultRuntimeMode ?: RuntimeMode.ApprovalRequired,
        if (isScratchProject(projectId) || isUnusedNewProject(projectId)) ThreadEnvMode.Local
        else project?.envMode ?: defaultThreadEnvMode ?: ThreadEnvMode.Local)
}
/**
 * T3 `resolveNewThreadEnvMode`: a folder made by "New project" has nothing to branch from yet, so its first thread runs in it
 * even when the environment default is worktree. A project's own env mode still wins.
 */
private fun ClientState.isUnusedNewProject(projectId: String?): Boolean {
    if (projectId == null || projectDefaults[projectId]?.envMode != null) return false
    if (!projectId.startsWith(NAMED_PROJECT_ID_PREFIX)) {
        val folder = projects.firstOrNull { it.id == projectId }?.path ?: return false
        val root = addProjectConfig?.newProjectsRoot ?: return false
        if (!AddProjectRules.isDirectChild(folder, root)) return false
    }
    return threads.none { it.projectId == projectId } && (olderSettled?.counts?.get(projectId) ?: 0) == 0
}
/** Ids the server gives projects made by name, which may sit outside `newProjectsRoot`. */
private const val NAMED_PROJECT_ID_PREFIX = "named-project-"
/** The scratch project is a plain folder, not a Git checkout: its threads never start in a worktree. */
fun ClientState.isScratchProject(projectId: String?): Boolean = projects.any { it.id == projectId && it.isScratch }
/** Resolved defaults a new thread starts with; see [newThreadSettings]. */
data class NewThreadSettings(
    val model: ModelOption?, val options: ModelOptionValues, val runtimeMode: RuntimeMode,
    val envMode: ThreadEnvMode = ThreadEnvMode.Local,
)

/** A local, unsent conversation. The server thread is created by the first message. */
/**
 * [threadId] and [commandId] are allocated once per draft and sent with `launchThread`, so an
 * uncertain launch can be reconciled by finding [threadId] in the shell, and an explicit user
 * resend is deduplicated by the server instead of creating a second thread.
 */
data class ThreadDraft(
    val projectId: String, val model: ModelOption, val runtimeMode: RuntimeMode = RuntimeMode.ApprovalRequired,
    val threadId: String = java.util.UUID.randomUUID().toString(),
    val commandId: String = java.util.UUID.randomUUID().toString(),
    /** Explicit provider options (id to String or Boolean), sent as `modelSelection.options`. */
    val modelOptions: ModelOptionValues = emptyMap(),
    /** Issue to link once the launched thread exists (start thread from issue); in memory only. */
    val issueLink: ThreadIssueLink? = null,
    /** Where the launched thread runs: `workspaceStrategy` `root` or a new `worktree`. */
    val envMode: ThreadEnvMode = ThreadEnvMode.Local,
)
enum class ConnectionStatus { Disconnected, Connecting, Connected, Reconnecting, Error }
/**
 * The app's whole client state. A new field must also be classified in the app's narrow views (app `ui/StateViews.kt`:
 * `composerView`, `threadListView`); `StateViewsTest` fails until it is.
 */
data class ClientState(
    val environment: SavedEnvironment? = null,
    val connection: ConnectionStatus = ConnectionStatus.Disconnected,
    val projects: List<Project> = emptyList(),
    val threads: List<ThreadSummary> = emptyList(),
    val selectedThreadId: String? = null,
    val messages: List<ConversationMessage> = emptyList(),
    val activities: List<ToolActivity> = emptyList(),
    val requests: List<RuntimeRequest> = emptyList(),
    /** Requests of the selected thread that closed with no answer (T3 `unansweredRequestIds`), never ones merely missing from [requests]. */
    val unansweredRequestIds: Set<String> = emptySet(),
    val models: List<ModelOption> = emptyList(),
    val activeRunId: String? = null,
    val error: String? = null,
    /** Why the server could not read the selected thread; its rows no longer update and it takes no writes until it is selected again. */
    val threadError: String? = null,
    val busy: Boolean = false,
    val canWrite: Boolean = false,
    val canWriteThreads: Boolean = false,
    val canRead: Boolean = false,
    val threadActionsConfigured: Boolean = false,
    val settlementUndo: SettlementUndo? = null,
    val providers: List<ProviderInstance> = emptyList(),
    val runs: List<ConversationRun> = emptyList(),
    /** Raw `orchestration.subscribePromptSuggestion` value for the selected thread; read it through [offeredPromptSuggestion]. Cleared on thread switch and disconnect. */
    val promptSuggestion: PromptSuggestion? = null,
    val attempts: List<RunAttempt> = emptyList(),
    val screens: ScreenCatalog = ScreenCatalog(),
    /** Selected thread's current runtime mode, from its projection; null when unknown. */
    val selectedRuntimeMode: RuntimeMode? = null,
    /** Selected thread's current model selection, from its projection; null when unknown. */
    val selectedModel: ModelOption? = null,
    /** Selected thread's explicit `modelSelection.options` (id to String or Boolean); empty when none. */
    val selectedModelOptions: ModelOptionValues = emptyMap(),
    /** True when the selected thread has started and the server cannot hand it to another provider instance. */
    val selectedProviderLocked: Boolean = false,
    /** Server `settings.defaultRuntimeMode`; null when not reported. */
    val defaultRuntimeMode: RuntimeMode? = null,
    /** Server `settings.defaultThreadEnvMode`; null when not reported (T3 built-in default is local). */
    val defaultThreadEnvMode: ThreadEnvMode? = null,
    /** Server `settings.defaultModelSelection`; null when unset or not reported. */
    val defaultModelSelection: ModelDefault? = null,
    /** Server `settings.projectSettingsOverrides`, by project id: only the new-thread defaults a project overrides. */
    val projectDefaults: Map<String, NewThreadDefaults> = emptyMap(),
    /** Server `settings.favorites` and `settings.providerModelPreferences`; [ModelPreferences.synced] false when not reported. */
    val modelPreferences: ModelPreferences = ModelPreferences(),
    /** True when the session holds `settings:write`, so favourites can be changed on the server. */
    val canWriteSettings: Boolean = false,
    /** Selected thread's projection `subagents[]`, in wire order. */
    val subagents: List<Subagent> = emptyList(),
    /** Selected thread's pending background work (T3 `derivePendingBackgroundWork`); empty while a run is live. */
    val backgroundWork: List<PendingBackgroundTask> = emptyList(),
    /** Server `environment.capabilities.threadStop`; false when not reported. */
    val threadStopSupported: Boolean = false,
    /** Server `environment.capabilities.issues`; false when not reported. */
    val issuesSupported: Boolean = false,
    /** Server `environment.capabilities.issueLinkedThreads`; false when not reported. */
    val issueLinkedThreadsSupported: Boolean = false,
    /** Selected thread's user messages queued behind the active run (T3 `getUserQueuedThreadRuns`), in queue order. */
    val queuedMessages: List<QueuedMessage> = emptyList(),
    /** A stop (or restart) held the selected thread's queue; it starts again only on [Client.resumeQueue]. */
    val queueHeld: Boolean = false,
    /** The selected thread's stopped or failed run that can be continued ([TrefoilClient.resumeThread]); null when there is none. */
    val runResume: RunResume? = null,
    /** Where a fork of the selected thread would start ([TrefoilClient.forkThread]); null when it cannot be forked. */
    val forkPoint: ThreadForkPoint? = null,
    /** The selected thread's active turn accepts steering (T3 `canPromoteToSteer`); otherwise follow-ups queue. */
    val canSteer: Boolean = false,
    /** Something on the selected thread can be stopped: a live run, pending background work or an active subagent. */
    val canStop: Boolean = false,
    /** Session grants `diagnostics:read`, which `server.getUsageSummary` requires. Limits only need read access. */
    val canReadUsage: Boolean = false,
    /** Session grants `providers:manage`, which saving the usage access answer needs. */
    val canManageProviders: Boolean = false,
    /**
     * Usage access answers saved in the server settings: instance to "allowed" | "denied". Null until the settings loaded
     * (and after a disconnect); an instance without an entry was never asked.
     */
    val usageAccessAnswers: Map<String, String>? = null,
    /** Route of the live connection. For SSH: `EnvironmentRoute(Ssh, <ephemeral loopback>, Paired)`, display only, never persisted. */
    val activeRoute: EnvironmentRoute? = null,
    /**
     * [projects] and [threads] hold a shell snapshot of [environment]: applied live, retained from earlier in this
     * process, or restored from the local cache. False until a first snapshot exists, so an empty list is "loading",
     * not "no threads". It says nothing about freshness; see [canRead] and [canWrite].
     */
    val shellLoaded: Boolean = false,
    /**
     * The live connection's shell stream is synchronized, so [projects] and [threads] follow the server. False while
     * rows retained or restored from the local cache wait for their catch-up, and whenever not connected.
     */
    val shellLive: Boolean = false,
    /** Older settled threads a slim shell left out ([OlderSettledThreads]); null when [threads] holds every settled thread. */
    val olderSettled: OlderSettledThreads? = null,
    /**
     * Null when [threads] came from a complete shell. On a slim one (whether or not it said where it cut, [olderSettled]), the
     * threads whose family was read for its snapshot: idle subagents are left out too, so a child missing from [threads] is only
     * known to be gone when its parent is in here.
     */
    val familiesRead: Set<String>? = null,
    /** Dev servers T3 discovered on the environment host; see PortModels.kt. */
    val localServers: LocalServerCatalog = LocalServerCatalog(),
    /**
     * Server `environment.capabilities.previewTunnelSetting`: true/false when reported, null when the server did not say.
     * It only says the server honours the `enablePreviewTunnel` setting (true on current servers, absent on older ones,
     * where the tunnel is always on). It never says whether the tunnel is on; see [previewTunnelDisabled].
     */
    val previewTunnelSetting: Boolean? = null,
    /**
     * The server config says the tunnel is off: [previewTunnelSetting] is true and `settings.enablePreviewTunnel` is
     * false or `managedPolicy.limits.previewTunnel` is false (T3 `allowsPreviewTunnel`). Absent or wrong-typed fields
     * leave it false, so only a `TunnelDisabled` handshake can still say the tunnel is off. Kept current from
     * `subscribeServerConfig`; false again when that stream is not live, and cleared on disconnect.
     */
    val previewTunnelDisabled: Boolean = false,
    /** Port forwards of the live connection, ordered by start. Cleared on disconnect and environment switch. */
    val portForwards: List<PortForward> = emptyList(),
    /** Read-only child of the selected thread streamed beside it; null when no inspector is open. See SideThreads.kt. */
    val inspector: InspectorThread? = null,
    /** Server `environment.capabilities.sideChats`; false when not reported. Gates starting side chats, not opening them. */
    val sideChatsSupported: Boolean = false,
    /** Server `environment.capabilities.attachmentUploads` and `fileAttachments`; null when the composer offers no attachments. */
    val attachmentUploads: AttachmentUploadSupport? = null,
    /** Server `environment.capabilities.threadWorkspaceMoves` (JSON `true` only); gates [TrefoilClient.moveThreadWorkspace]. */
    val threadWorkspaceMovesSupported: Boolean = false,
    /** Server config `pastedSecretFiles` (JSON `true` only) as of the last connection; gates [TrefoilClient.storePastedSecret]. */
    val pastedSecretFilesSupported: Boolean = false,
    /** Selected thread's projection `checkpoints` with a non-null `appRunOrdinal`, in turn order; see [TrefoilClient.loadTurnDiff]. */
    val checkpoints: List<ThreadCheckpoint> = emptyList(),
    /** Selected thread's projection `pullRequests` links (without `stack-dismissed` ones), in wire order. */
    val threadPullRequests: List<ThreadPullRequest> = emptyList(),
    /** Server `environment.capabilities.pullRequests`; false when not reported. Gates every `pullRequests.*` call. */
    val pullRequestsSupported: Boolean = false,
    /** Server `environment.capabilities.pullRequestChecks`; false when not reported. Gates `pullRequests.checks`. */
    val pullRequestChecksSupported: Boolean = false,
    /** Session grants `source-control:write`, which PR mutations (`runAction`, `comment`) require. */
    val canWriteSourceControl: Boolean = false,
    /**
     * Server advertises `capabilities.peerLinks` and `threadImport` and has `settings.linkedEnvironmentsEnabled`, so its
     * threads can move to linked environments (`threadHandoff.*`). False when not reported.
     */
    val threadHandoffSupported: Boolean = false,
    /** Server `environment.capabilities.commandOutputStreaming` (JSON `true` only); gates [TrefoilClient.commandOutput]. */
    val commandOutputStreamingSupported: Boolean = false,
    /** Selected thread's projection `thread.handoff`; null when none or not read. Read it through [selectedHandoff]. */
    val selectedThreadHandoff: ThreadHandoff? = null,
    /**
     * Live host pressure from the config stream's `hostPressureUpdated` (opt-in `hostPressure`); null when the server
     * sends none. Never cached: cleared on disconnect and whenever the config stream is not live.
     */
    val hostPressure: HostPressure? = null,
    /** Server-paged older history of the selected thread; see [ThreadHistoryState] and [TrefoilClient.loadEarlierHistory]. */
    val threadHistory: ThreadHistoryState = ThreadHistoryState(),
    /** Server `environment.capabilities.threadGroups` (JSON `true` only). */
    val threadGroupsSupported: Boolean = false,
    /** Server `settings.threadGroupsEnabled` (JSON `true` only); off until config loads and on disconnect. */
    val threadGroupsEnabled: Boolean = false,
    /** What the live connection offers for adding a project; null until the config loads and when not connected. */
    val addProjectConfig: AddProjectConfig? = null,
    /** `subscribeProjectClones` of the live connection, by project id. Cleared on disconnect and environment switch. */
    val projectClones: Map<String, ProjectCloneProgress> = emptyMap(),
    /** The live connection's clone stream answered (or ended, or is not offered): until then [projectClones] may be missing a running clone. */
    val projectClonesLoaded: Boolean = false,
    /** Session grants `filesystem:read` (folder browsing for add project). */
    val canReadFiles: Boolean = false,
    /** The server answers Find in Thread (`threadFind` in its config). */
    val threadFindSupported: Boolean = false,
) {
    /** Projects can be added: connected, fresh, `orchestration:operate` (same as [canWriteThreads]). */
    val canCreateProjects: Boolean get() = canWriteThreads
    /** The server can find or create its scratch project, so a thread can start without choosing one. */
    val canOpenScratchProject: Boolean get() = canCreateProjects && addProjectConfig?.scratchSupported == true
    /** Repositories can be cloned into new projects: [canCreateProjects], `source-control:write` and `projectCloneTracking`. */
    val canCloneProjects: Boolean get() = canCreateProjects && canWriteSourceControl && addProjectConfig?.cloneSupported == true
}

/** State of the selected thread's server history paging (`GET /api/orchestration/threads/{id}/history`). */
enum class HistoryLoadState { Idle, Loading, Error }

/**
 * Older-history paging for [threadId]. [hasMore] says the server holds rows older than the loaded ones. [message] is
 * user-facing text for [HistoryLoadState.Error], never server detail. [supported] is false on servers without the
 * history routes, where the control stays hidden. [cursorKey] changes each time the cursor advances, so a UI can
 * trigger at most one automatic load per cursor.
 */
data class ThreadHistoryState(
    val threadId: String? = null,
    val hasMore: Boolean = false,
    val load: HistoryLoadState = HistoryLoadState.Idle,
    val message: String? = null,
    val supported: Boolean = true,
    val cursorKey: Int = 0,
)

private val ACTIVE_RUN_STATUSES = setOf("preparing", "starting", "running", "waiting")
private val SETUP_RUN_STATUSES = setOf("preparing", "starting")

/**
 * The selected thread has work a message must queue behind: an active run, any run in an active status, or a shell row
 * whose run is still preparing/starting (a projection can lag behind it).
 */
val ClientState.threadBusy: Boolean get() {
    val shell = threads.firstOrNull { it.id == selectedThreadId }
    return activeRunId != null || runs.any { it.status in ACTIVE_RUN_STATUSES } ||
        shell?.activityRunStatus in SETUP_RUN_STATUSES || shell?.status in SETUP_RUN_STATUSES
}

/** A mutation may or may not have been applied; reconcile from server state, never resend it. */
open class UncertainOutcomeException(message: String) : IllegalStateException(message)

/** All commands fail explicitly; implementations must never replay uncertain mutations. */
interface TrefoilClient {
    val state: StateFlow<ClientState>
    /** Self-update capabilities of the connected server; null when not connected. */
    val serverMaintenance: StateFlow<ServerMaintenance?> get() = MutableStateFlow(null)
    /** Read-only. server.getNpmRelease when npmReleaseLookup, else GitHub releases. Throws ServerUpdateException. */
    suspend fun checkServerRelease(environmentId: String): ServerReleaseCheck = throw ServerUpdateException("Server updates are unavailable")
    /** One lifecycle `ready` from subscribeServerLifecycle {} (replayed on subscribe), then unsubscribes. Read-only. */
    suspend fun serverLifecycleReady(environmentId: String, timeoutMillis: Long = 10_000): ServerLifecycleReady =
        throw ServerUpdateException("Server updates are unavailable")
    /**
     * Sends server.updateServerWithProgress (or server.updateServer) ONCE; returns when the server accepted (complete event,
     * or transport loss after progress / unary on boot-service|respawn). Throws ServerUpdateException (refused or not sent)
     * or UncertainOutcomeException. Never replayed.
     */
    suspend fun updateServer(
        environmentId: String,
        targetVersion: String,
        targetDatabaseMigration: Int? = null,
        onStage: (ServerUpdateStage) -> Unit = {},
    ): ServerUpdateAccepted = throw ServerUpdateException("Server updates are unavailable")
    /**
     * Sends server.updateProvider {provider: driver, instanceId, targetVersion?} ONCE (agent CLI update, e.g. Codex, Claude).
     * Requires `providers:manage` ([ClientState.canManageProviders]; T3 authorizes this RPC with it, not `environment:maintain`),
     * a current Connected machine and a live, fresh shell. Returns when the server replied with the instance's update
     * `succeeded` (the install can take minutes); progress and the refreshed providers arrive through the normal provider
     * catalog. Throws ServerUpdateException (not sent, refused, or failed, with the server's reason) or
     * UncertainOutcomeException (sent, no reply). Never replayed.
     */
    suspend fun updateProvider(environmentId: String, driver: String, instanceId: String, targetVersion: String? = null): Unit =
        throw ServerUpdateException("Agent updates are unavailable")
    suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean = false): SavedEnvironment
    /** Connects to `environment.baseUrl` as a single route; sets [ClientState.activeRoute] to the classified paired route. */
    suspend fun connect(environment: SavedEnvironment)
    /**
     * Connect through the first route in [routes] (all non-Ssh, already in preference order) whose descriptor
     * answers as environment.id; the bearer is sent only to that route. Sets ClientState.activeRoute.
     * Throws PairingException if none answers (message names the last failure).
     */
    suspend fun connect(environment: SavedEnvironment, routes: List<EnvironmentRoute>) { connect(environment.copy(baseUrl = routes.first().baseUrl)) }
    /** Route hints from the connected host: once after each successful connect (the first config's directEndpoints + link-state; additive while the first config snapshot's list may be incomplete), then on each subscribeServerConfig snapshot whose directEndpoints change, or once the first list settles. */
    val routeHints: Flow<RouteHints> get() = emptyFlow()
    /** Credential-free preflight: true when route answers /.well-known/t3/environment as environmentId (protocol 2) within timeoutMillis. Applies URL policy with allowInsecureHttp. */
    suspend fun preflight(environmentId: String, route: EnvironmentRoute, allowInsecureHttp: Boolean, timeoutMillis: Long): Boolean = false
    /** The device moved to another network: which addresses were silent before says nothing about it. */
    fun networkChanged() {}
    /** True when a route switch now cannot abandon an in-flight mutation (no pending dispatch, launch, respond, stop, thread action). */
    fun isIdleForRouteSwitch(): Boolean = false
    /** Pings the live connection: true when a pong arrives within [timeoutMillis]; otherwise the connection fails (its drop handling runs) and false. */
    suspend fun verifyLink(timeoutMillis: Long): Boolean = true
    /**
     * Fast check of a connection retained across a background pause: true once the socket answers. A socket silent for
     * a short grace while its host answers over HTTP is dead (the device slept through its drop): the connection fails at
     * once, so the reconnect starts without waiting for [timeoutMillis]. Same drop handling as [verifyLink].
     */
    suspend fun verifyResumedLink(timeoutMillis: Long): Boolean = verifyLink(timeoutMillis)
    /**
     * [verifyResumedLink] for a change of the default network, where the connection's own address may be out of reach: the host
     * answering on any of [routes] (without a credential) while the socket stays silent proves the socket dead too.
     */
    suspend fun verifyLinkAfterNetworkChange(timeoutMillis: Long, routes: List<EnvironmentRoute> = emptyList()): Boolean = verifyLink(timeoutMillis)
    suspend fun disconnect()
    suspend fun selectThread(threadId: String)
    /**
     * Selects [threadId] only while [environmentId] is the current, connected environment and its live (synchronized, see
     * [ClientState.shellLive]) shell lists the thread; otherwise nothing changes and the result is false. For requests that name
     * a machine (a notification tap): the check and the selection happen together, so a machine switch in between never opens
     * another machine's thread.
     */
    suspend fun selectThreadIn(environmentId: String, threadId: String): Boolean {
        val current = state.value
        if (current.environment?.id != environmentId || current.connection != ConnectionStatus.Connected || !current.shellLive ||
            current.threads.none { it.id == threadId }) return false
        selectThread(threadId)
        return true
    }
    /** False while the app is in the background: the open thread is then not being looked at, so no visit is recorded. */
    fun setThreadViewing(viewing: Boolean) {}
    /** Whether the app is in the foreground; a foreground app keeps its `server.reportClientActivity` lease alive (T3 mobile). */
    fun setAppForeground(foreground: Boolean) {}
    /** The device's `html_render` theme (null: none). Sent to servers advertising `htmlPreviewTheme`, only while a conversation is on screen; see [htmlPreviewTheme]. */
    fun setHtmlPreviewTheme(theme: HtmlPreviewTheme?) {}
    /**
     * Re-reads the live environment's shell (projects and thread rows, including run status and background work):
     * the shell stream is resubscribed for a full snapshot (never a cursor resume) that replaces the list. Returns
     * once that snapshot is synchronized. Read-only: never sends or replays a mutation. Throws when there is no live
     * connection or the snapshot is late; a late refresh drops the connection only when its heartbeat is stale too.
     */
    suspend fun refreshThreads() { error("Thread refresh is unavailable") }
    /**
     * Silent catch-up of the live environment's shell: resubscribes with the resume cursor so only the missed changes
     * arrive, or a full snapshot when there is no valid cursor. Same completion and failure rules as [refreshThreads].
     */
    suspend fun resyncThreads() { refreshThreads() }
    /**
     * Reads the next page of older settled threads a slim shell left out ([ClientState.olderSettled]) for [projectId]'s
     * scope (null: every project) and lists them; retries a failed page. Read-only; a no-op without a slim shell.
     */
    suspend fun loadOlderSettledThreads(projectId: String?) {}
    suspend fun refreshScreens() { error("Remote screens are unavailable") }
    suspend fun screenAccess(target: ScreenTarget): ScreenAccess { error("Remote screens are unavailable") }
    fun isScreenAccessCurrent(access: ScreenAccess): Boolean = false
    /**
     * Opens (or returns the existing) loopback forward to [remotePort] on the connected environment's host.
     * Returns once the local listener is bound; tunnel failures surface per connection in [ClientState.portForwards].
     */
    suspend fun startPortForward(remotePort: Int): PortForward { error("Port forwarding is unavailable") }
    /** Closes the forward's listener and every open tunnel connection. No-op when none exists. */
    suspend fun stopPortForward(remotePort: Int) {}
    /** Read a body withheld from the synchronized projection, without dispatching a mutation. */
    suspend fun loadActivity(itemId: String) { error("Activity details are unavailable") }
    /**
     * Live output of a running command (`orchestration.subscribeCommandOutput`), read-only and only when
     * [ClientState.commandOutputStreamingSupported]. Collecting subscribes while [target]'s conversation is open and
     * connected, again after a reconnect; cancelling unsubscribes. Completes after the command's last frame. A failure
     * of the stream never surfaces: it just stops emitting.
     */
    fun commandOutput(target: CommandOutputTarget): Flow<CommandOutput> = emptyFlow()
    /**
     * Loads the next older page(s) of the selected thread's history from the server and merges them into the
     * conversation, until a turn start arrives. A read: allowed while connected (even stale), refused while
     * disconnected, never queued or replayed. Progress and errors also show in [ClientState.threadHistory].
     */
    suspend fun loadEarlierHistory(): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Streams a signed asset into caller-owned storage; failures may leave partial bytes. */
    suspend fun downloadFile(reference: RemoteFileReference, output: java.io.OutputStream, environmentId: String, threadId: String, onProgress: (FileDownloadProgress) -> Unit = {}): DownloadedFile { error("File downloads are unavailable") }
    /**
     * Uploads one composer attachment to [environmentId] (`attachments.createUploadUrl`, then a signed POST of the bytes) and
     * returns its pending attachment id. Needs [ClientState.attachmentUploads] and a writable connection; never retried, and a
     * failed transfer releases the minted slot. [onProgress] gets bytes sent and the total.
     */
    suspend fun uploadAttachment(environmentId: String, source: AttachmentSource, onProgress: (Long, Long) -> Unit = { _, _ -> }): UploadedAttachment { error("Attachments are unavailable") }
    /** Best-effort `attachments.delete` of a pending upload the user removed before sending; never retried. */
    suspend fun releaseAttachment(environmentId: String, attachmentId: String) {}
    suspend fun sendMessage(text: String)
    /**
     * Sends [text] to the selected thread. While it works, [FollowUpMode.Queue] sends `queue_after_active` and
     * [FollowUpMode.Steer] `start_immediately` with `deliveryIntent: "steer"` (refused locally unless
     * [ClientState.canSteer]); an idle thread starts immediately either way. Never replayed.
     */
    suspend fun sendMessage(text: String, mode: FollowUpMode) { error("Follow-up delivery is unavailable") }
    /**
     * Like [sendMessage] ([mode] null for an idle thread) with uploaded [attachments] referenced in `message.dispatch`.
     * Never replayed; a failure keeps the uploads for the caller to send again.
     */
    suspend fun sendMessage(text: String, mode: FollowUpMode?, attachments: List<UploadedAttachment>) {
        check(attachments.isEmpty()) { "Attachments are unavailable" }
        if (mode == null) sendMessage(text) else sendMessage(text, mode)
    }
    /**
     * Stops everything on the selected thread, like T3's thread Stop: `thread.stop` when [ClientState.threadStopSupported],
     * otherwise `run.interrupt {runId, holdQueue: true}` on the live run, or on the latest run while background work is
     * pending. Both hold the queue ([ClientState.queueHeld]). Never replayed.
     */
    suspend fun stopThread() { error("Stopping the thread is unavailable") }
    /** `queued-run.cancel {runId}` for one of [ClientState.queuedMessages]. */
    suspend fun cancelQueuedMessage(runId: String) { error("Queue changes are unavailable") }
    /** Sends a queued message now: `queued-message.promote-to-steer` into the active run, or `queued-run.start` when idle. */
    suspend fun steerQueuedMessage(runId: String) { error("Queue changes are unavailable") }
    /**
     * The user's answer to [QueuedSkillNeedsNewTurn]: a new `queued-message.promote-to-steer` that may stop the offered run
     * attempt so the queued skill starts its own turn. Never sent on its own; [QueuedSkillRestartRefused] carries the server's no.
     */
    suspend fun restartForQueuedSkill(restart: QueuedSkillRestart) { error("Queue changes are unavailable") }
    /**
     * `queued-run.reorder {runId, beforeRunId}`: moves one of [ClientState.queuedMessages] before [beforeRunId] (another
     * queued run), or last when null. Refused while disconnected or not writable; never replayed.
     */
    suspend fun reorderQueuedMessage(runId: String, beforeRunId: String?) { error("Queue changes are unavailable") }
    /** `queue.resume`: restarts the held queue of [target], the thread it was offered on. Refused if another thread is open or a run became resumable. */
    suspend fun resumeQueue(target: ThreadTarget) { error("Queue changes are unavailable") }
    /**
     * Stops one subagent of the selected (parent) thread, following T3 mobile's
     * `resolveSubagentStopTarget` rules. Never replayed; outcomes reconcile from the projection.
     */
    suspend fun stopSubagent(subagentId: String) { error("Stopping subagents is unavailable") }
    suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>> = emptyMap())
    /**
     * Answers a `user_input` request (`runtime-request.respond`): [answers] are chosen option labels per question id,
     * [customAnswers] free text per question id typed in the composer. A non-blank custom answer is sent as that
     * question's literal string answer and wins over its options (T3 `resolvePendingUserInputAnswer`). Sent once, never replayed.
     */
    suspend fun answer(requestId: String, answers: Map<String, List<String>>, customAnswers: Map<String, String> = emptyMap()) {
        check(customAnswers.values.all(String::isBlank)) { "Typed answers are unavailable" }
        respond(requestId, "accept", answers)
    }
    /**
     * Creates a thread together with its first message (`orchestration.launchThread` with
     * `initialMessage`, `generateTitle`), like T3 web. Returns the new thread ID. Never replayed:
     * a request that may have reached the server fails with [UncertainOutcomeException].
     */
    suspend fun launchThread(draft: ThreadDraft, firstMessage: String): String { error("Thread launch is unavailable") }
    /** Like [launchThread] with uploaded [attachments] on the `initialMessage`. */
    suspend fun launchThread(draft: ThreadDraft, firstMessage: String, attachments: List<UploadedAttachment>): String {
        check(attachments.isEmpty()) { "Attachments are unavailable" }
        return launchThread(draft, firstMessage)
    }
    /** Dispatches `thread.runtime-mode.set` for the selected thread. */
    suspend fun setRuntimeMode(mode: RuntimeMode) { error("Runtime mode changes are unavailable") }
    /** Dispatches `thread.model-selection.set` for the selected thread. */
    suspend fun setModel(model: ModelOption) { error("Model changes are unavailable") }
    /**
     * Sets one provider option ([value] String or Boolean) of the selected thread's model with
     * `thread.model-selection.set`, keeping its other options. Refuses an id or value the model does not offer.
     */
    suspend fun setModelOption(id: String, value: Any) { error("Model option changes are unavailable") }
    /** Stars or unstars one model with `server.updateSettings` `setModelFavorites`; never replayed after a disconnect. */
    suspend fun setModelFavorite(key: ModelKey, favorite: Boolean) { error("Favourites are unavailable") }
    /**
     * Reads historical cost/token usage of the connected environment (`server.getUsageSummary`).
     * [awaitRefresh] false asks for a provisional answer (`provisional: true`, served from a 60 s cache); true always
     * asks the server and waits for a fresh scan.
     * Read-only: failures throw [UsageException] and never change the connection state.
     */
    suspend fun usageReport(range: UsageRange, timeZone: String, awaitRefresh: Boolean = false): UsageReport =
        throw UsageException(UsageFailure.Unsupported, "Usage is unavailable")
    /**
     * Asks the server to re-probe providers (`server.refreshProviders {}`), updating
     * [ClientState.providers] usage limits. [automatic] refreshes are throttled to one per 5 minutes per
     * environment and return false when skipped. Read-only: failures throw [UsageException].
     */
    suspend fun refreshUsageLimits(automatic: Boolean = false): Boolean =
        throw UsageException(UsageFailure.Unsupported, "Usage limits are unavailable")
    /** Cached; null when unknown. Never suspends on network. */
    fun peekProviderCommandCatalog(instanceId: String, cwd: String): ProviderCommandCatalog? = null
    /**
     * Returns the cached catalog when fresh, else fetches (30 s timeout) per the cache rules; falls back to provider-level
     * lists; null if not connected. Never throws for network errors. [fresh] asks the server to rescan.
     */
    suspend fun providerCommandCatalog(instanceId: String, cwd: String, fresh: Boolean = false): ProviderCommandCatalog? = null
    /**
     * Identifies what [peekProviderCommandCatalog] and [providerCommandCatalog] answer for: the connection and the
     * provider's catalog basis (`enabled`, `catalogDigest`, `workspaceRescannedAt`). A change means a catalog read before
     * no longer applies. Null when not connected or the provider is unknown. Never suspends.
     */
    fun providerCommandCatalogRevision(instanceId: String, cwd: String): String? = null
    /**
     * Saves the usage access answers (`server.updateSettings` with a `providerInstanceMutation` upsert of each instance),
     * one request per instance, each sent once and never replayed. Needs `providers:manage`. Throws [UsageException] when
     * nothing was sent or an answer was not confirmed; answers confirmed before that stay applied.
     */
    suspend fun answerUsageAccess(answers: List<UsageAccessAnswer>): Unit =
        throw UsageException(UsageFailure.Unsupported, "Usage access is unavailable")
    /** Streams [threadId], a side thread of the selected thread, into [ClientState.inspector] without touching the selection. */
    suspend fun openInspector(threadId: String) { error("The thread inspector is unavailable") }
    /** Stops the inspector stream and clears [ClientState.inspector]. */
    fun closeInspector() {}
    /** Forks the selected thread into a side chat, sends [question] there, and returns the new thread id. */
    suspend fun startSideChat(question: String): String { error("Side chats are unavailable") }
    /**
     * Forks [source] after its last completed reply [point] and returns the new thread id. Sent once, and only while [source]
     * is the open thread and [point] is still its [ClientState.forkPoint].
     */
    suspend fun forkThread(source: ThreadTarget, point: ThreadForkPoint): String { error(FORK_UNAVAILABLE) }
    /**
     * Continues the stopped run [runId] of [target], then releases a held queue. Each command is sent once, and the first only
     * while [target] is the open thread and [runId] its [ClientState.runResume]. Returns normally once the run was continued.
     */
    suspend fun resumeThread(target: ThreadTarget, runId: String) { error("Resuming is unavailable") }
    /** `prepared-run.retry`: prepares the workspace of [retry]'s run again. Sent once, and only while its thread is open and still offers [retry]. */
    suspend fun retryWorkspacePreparation(environmentId: String, retry: SetupRetry) { error("Retrying the setup is unavailable") }
    /** Linked machines [threadId] can move to (`threadHandoff.options`); read-only. Only when [ClientState.threadHandoffSupported]. */
    suspend fun handoffOptions(threadId: String): List<ThreadHandoffOption> { error("Moving threads is unavailable") }
    /** Moves [threadId] to [environmentId] (`threadHandoff.start`), answering the request [turnItemId] when set. Sent once. */
    suspend fun startHandoff(threadId: String, environmentId: String, projectId: String?, turnItemId: String?) { error("Moving threads is unavailable") }
    /**
     * Keeps a pending move of [threadId] here, or declines its request [turnItemId] (`threadHandoff.cancel`). Sent once.
     * [handoffId], when known, limits it to that move, so a stale dismiss cannot end a newer one.
     */
    suspend fun cancelHandoff(threadId: String, turnItemId: String?, handoffId: String? = null) { error("Moving threads is unavailable") }
    /**
     * Makes [threadId], moved here over a limited link, an ordinary thread of this environment (`threadHandoff.adopt`).
     * Only on the connected [environmentId]. Sent once, never replayed; a rejection throws [ThreadHandoffRefused] with the
     * server's reason, an unknown outcome reconciles from the shell's [ThreadSummary.linkOrigin].
     */
    suspend fun adoptHandoff(environmentId: String, threadId: String) { error("Taking over threads is unavailable") }
    /**
     * Answers a pending [SecretRequest] (`secrets.answerRequest`) while [threadId] is open and fresh on the connected
     * [environmentId]; otherwise it throws before sending. Sent once, never replayed: a
     * rejection throws [RequestAnswerRefused] with the server's reason, an unknown outcome [UncertainOutcomeException]. No
     * exception carries the typed value.
     */
    suspend fun answerSecretRequest(environmentId: String, threadId: String, itemId: String, answer: SecretRequestAnswer) { throw RequestAnswerRefused("Answering secret requests is unavailable") }
    /**
     * Stores a key pasted for [threadId] in a private file on the connected [environmentId] (`secrets.storePasted`) and returns the
     * file's path there. Sent once, never replayed: a rejection throws [PastedSecretRefused] with the server's reason, an unknown
     * outcome [UncertainOutcomeException]. No exception carries [value].
     */
    suspend fun storePastedSecret(environmentId: String, threadId: String, value: String): String { throw PastedSecretRefused("Saving pasted keys is unavailable") }
    /**
     * Sends or declines a pending [FeedbackRequest] (`agentFeedback.answerRequest`), with [answerSecretRequest]'s rules.
     * [includeConversation] sends [FeedbackRequest.conversationTrace] in place of the outline.
     */
    suspend fun answerFeedbackRequest(environmentId: String, threadId: String, itemId: String, send: Boolean, includeConversation: Boolean) { throw RequestAnswerRefused("Answering feedback requests is unavailable") }
    /**
     * Moves [threadId] to another workspace (`threads.moveWorkspace`), only on the connected [environmentId] and when
     * [ClientState.threadWorkspaceMovesSupported]. Sent once, never replayed: a rejection throws [ThreadWorkspaceRefused]
     * with the server's reason (unfinished work, pending handoff, archived, subagent); a move that happened but failed a
     * follow-up step throws [ThreadWorkspacePartiallyMoved] (reconcile from the shell); a defect or unknown outcome throws
     * [UncertainOutcomeException] and reconciles from the next shell snapshot. Null when the server accepted the move but
     * its reply lacked `projectId`/`cwd`; the shell still shows the result.
     */
    suspend fun moveThreadWorkspace(environmentId: String, threadId: String, target: ThreadWorkspaceTarget): ThreadWorkspaceMove? {
        throw ThreadWorkspaceRefused("Changing the project is unavailable")
    }
    /**
     * Whether [path] is an existing directory on the connected [environmentId]'s host (`filesystem.getMetadata`). Read-only;
     * throws when the check cannot run, which callers must never treat as "missing" (a failing check never blocks sending).
     */
    suspend fun checkWorkspacePath(environmentId: String, path: String): Boolean { error("Checking the folder is unavailable") }
    /* Add project (T3 `projects.mutate`, `projects.createNew`, `projectClone.*`, `filesystem.browse`, source control).
     * Writes are sent once on the connected [environmentId] and never replayed: a definite refusal throws
     * [ProjectCreationRefused]; a write that was not sent (offline, stale, wrong machine) throws [IllegalStateException];
     * an unknown outcome throws [UncertainOutcomeException] and reconciles by project id ([awaitProject]). */
    /** `server.discoverSourceControl` providers with readiness. Read-only; empty or a throw when the server lacks it. */
    suspend fun discoverSourceControl(environmentId: String): List<SourceControlProvider> = emptyList()
    /** `sourceControl.lookupRepository`. Read-only; a provider failure throws [ProjectCreationRefused] with its detail. */
    suspend fun lookupRepository(environmentId: String, provider: String, repository: String): RepositoryInfo =
        throw ProjectCreationRefused("Repository lookup is unavailable")
    /** `filesystem.browse` directories for [partialPath] (`~` expands on the host). Read-only. */
    suspend fun browseDirectories(environmentId: String, partialPath: String): BrowseResult = error("Browsing folders is unavailable")
    /** `projects.mutate` `project.create` for an existing (or to-be-created) folder at [path]. */
    suspend fun addLocalProject(environmentId: String, path: String): CreatedProject = throw ProjectCreationRefused("Adding projects is unavailable")
    /** `projects.createNew`: a new Git repository named [name] under `newProjectsRoot`. */
    suspend fun createNewProject(environmentId: String, name: String): CreatedProject = throw ProjectCreationRefused("Creating projects is unavailable")
    /** `projects.ensureScratch`: finds or creates the scratch project that threads without a project run in; returns its id. */
    suspend fun ensureScratchProject(environmentId: String): String = throw ProjectCreationRefused("Starting without a project is unavailable")
    /** `projectClone.start`: creates the project and clones [remoteUrl] into [destinationPath] in the background. */
    suspend fun startProjectClone(environmentId: String, remoteUrl: String, destinationPath: String, title: String, repository: RepositoryInfo?): CreatedProject =
        throw ProjectCreationRefused("Cloning repositories is unavailable")
    /** `projectClone.cancel`; true when the server applied it. */
    suspend fun cancelProjectClone(environmentId: String, projectId: String): Boolean = throw ProjectCreationRefused("Cloning repositories is unavailable")
    /** `projectClone.retry`; true when the server applied it. */
    suspend fun retryProjectClone(environmentId: String, projectId: String): Boolean = throw ProjectCreationRefused("Cloning repositories is unavailable")
    /** `projects.mutate` `project.delete` (removes the project row, used after a failed clone). */
    suspend fun removeProject(environmentId: String, projectId: String) { throw ProjectCreationRefused("Removing projects is unavailable") }
    /** Waits until [projectId] is in the live shell of [environmentId]; false after [timeoutMillis]. Never sends anything. */
    suspend fun awaitProject(environmentId: String, projectId: String, timeoutMillis: Long = 15_000): Boolean = false
    /**
     * Workspace files browser reads on the connected [environmentId] (`projects.listEntries`, `projects.searchEntries`,
     * `projects.readFile`), never shell or SSH. [cwd] is the thread's worktree or project root; [directoryPath] is
     * workspace-relative ("" is the root). Read-only and safe to repeat; a failure throws [WorkspaceFilesException] and
     * never fails the session.
     */
    suspend fun listWorkspaceEntries(environmentId: String, cwd: String, directoryPath: String): WorkspaceListing {
        throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "Browsing files is unavailable")
    }
    suspend fun searchWorkspaceEntries(environmentId: String, cwd: String, query: String, limit: Int = 200): WorkspaceListing {
        throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "Browsing files is unavailable")
    }
    suspend fun readWorkspaceFile(environmentId: String, cwd: String, relativePath: String): WorkspaceFileContent {
        throw WorkspaceFilesException(WorkspaceFilesFailure.Unavailable, "Browsing files is unavailable")
    }
    /**
     * Threads of the connected [environmentId] whose messages match [query] (`orchestration.searchThreads`), in one project
     * when [projectId] is set. Read-only and safe to repeat; a failure throws [ThreadSearchException] and never fails the session.
     */
    suspend fun searchMessages(environmentId: String, query: String, projectId: String? = null): MessageSearchResult {
        throw ThreadSearchException(ThreadSearchFailure.Unsupported, "Message search is unavailable")
    }
    /**
     * Hits of [query] in one thread (`orchestration.searchThread`): the one [offset] steps from [start], or from the first.
     * Read-only and safe to repeat; a failure throws [ThreadSearchException].
     */
    suspend fun findInThread(environmentId: String, threadId: String, query: String, start: ThreadFindStart? = null, offset: Int = 0, dark: Boolean = true): ThreadFindResult {
        throw ThreadSearchException(ThreadSearchFailure.Unsupported, "Find is unavailable")
    }
    /**
     * Starts signing the agent's MCP server [target] in (`provider.mcpSignIn.start`), only on the connected [environmentId]
     * with [ClientState.canManageProviders]. Sent once, never replayed: a rejection throws [McpSignInRefused], an unknown
     * outcome throws [UncertainOutcomeException] (starting again reports a sign-in that landed). Never log the result's URL.
     */
    suspend fun startMcpSignIn(environmentId: String, target: McpSignInTarget): McpSignInStart {
        throw McpSignInRefused("Signing in is unavailable")
    }
    /**
     * Finishes [target]'s sign-in with the address the browser landed on (`provider.mcpSignIn.complete`); returns
     * `signedInAt`. Same rules as [startMcpSignIn]; [callbackUrl] carries an authorization code and is never logged.
     */
    suspend fun completeMcpSignIn(environmentId: String, target: McpSignInTarget, callbackUrl: String): String {
        throw McpSignInRefused("Signing in is unavailable")
    }
    /** Reads the MCP servers of the connected [environmentId] (`protocol/MCP_SERVERS.md`). Throws [McpSettingsException]. */
    suspend fun readMcpSettings(environmentId: String): McpSettings {
        throw McpSettingsException("MCP servers are unavailable")
    }
    /**
     * Turns T3's own MCP server [name] on or off, with [ClientState.canManageProviders]. Sent once while the machine is
     * fresh and never replayed; a failure or unknown outcome throws [McpSettingsException], and reading again shows it.
     */
    suspend fun setMcpServerEnabled(environmentId: String, name: String, enabled: Boolean) {
        throw McpSettingsException("MCP servers are unavailable")
    }
    /** Turns a server an agent configures itself off or back on for agents in T3 Code, with [ClientState.canWriteSettings]. */
    suspend fun setAgentMcpServerOff(environmentId: String, name: String, off: Boolean) {
        throw McpSettingsException("MCP servers are unavailable")
    }
    /**
     * Reads and parses (off the main thread) the selected thread's diff for one turn of [ClientState.checkpoints]:
     * `getFullThreadDiff` for turn 1, `getTurnDiff {n-1, n}` otherwise. Read-only; cached in memory per environment.
     */
    suspend fun loadTurnDiff(turnCount: Int, ignoreWhitespace: Boolean = false): DiffDocument { error("Turn diffs are unavailable") }
    /**
     * The panel of one pull request. While collected, the session keeps `pullRequests.subscribeRefreshes` open and
     * revalidates `detail`/`checks`; the default is an empty, never-answered panel.
     */
    fun prPanel(key: PullRequestKey): StateFlow<PrPanelState> = MutableStateFlow(PrPanelState())
    /** Re-reads `detail` (and `checks` when supported) for [key]. Read-only; a no-op when not live. */
    suspend fun refreshPullRequest(key: PullRequestKey) {}
    /** Reads one page of the PR diff (`POST /api/pull-requests/diff`); [cursor] null reads the first page. */
    suspend fun loadPullRequestDiff(key: PullRequestKey, cursor: String?): PrDiffPage { error("Pull request diffs are unavailable") }
    /** Reads `pullRequests.filesViewed`; only for a pull request whose detail reports `capabilities.viewedFiles`. */
    suspend fun pullRequestFilesViewed(key: PullRequestKey): PrFilesViewed { error("Viewed files are unavailable") }
    /** Sends `pullRequests.setFilesViewed` once for one file; never retried or replayed. */
    suspend fun setPullRequestFileViewed(key: PullRequestKey, path: String, viewed: Boolean) { error("Viewed files are unavailable") }
    /**
     * Sends `pullRequests.runAction` once; merge sends `expectedHeadSha` and [mergeMethod]. Update-branch uses the
     * server's default update method. Never retried or replayed: an uncertain outcome shows in [prPanel] as
     * [PrActionOutcome.Unknown] and reconciles from `detail {allowStale: false}`.
     */
    suspend fun runPullRequestAction(key: PullRequestKey, action: PrAction, mergeMethod: PrMergeMethod? = null) { error("Pull request actions are unavailable") }
    /** Sends `pullRequests.comment` once; never retried or replayed. */
    suspend fun commentOnPullRequest(key: PullRequestKey, body: String) { error("Pull request comments are unavailable") }
    /**
     * One `pullRequests.list` page across the environment's projects; [cursors] continues the hosts they name. Read-only,
     * safe to repeat; failures throw [PullRequestBrowseException] and never change the connection state.
     */
    suspend fun pullRequestList(query: PrListQuery, cursors: Map<String, String>? = null, limit: Int = 50): PrListPage =
        throw PullRequestBrowseException(PrBrowseFailure.NotSupported, "Pull requests are unavailable")
    /** Maps a pasted [link] to the key of a project on its host (`pullRequests.list` providers). Read-only. */
    suspend fun resolvePullRequestLink(link: PrLink): PullRequestKey =
        throw PullRequestBrowseException(PrBrowseFailure.NotSupported, "Pull requests are unavailable")
    /** One page (from 1) of `pullRequests.artifacts`; only for a PR whose detail reports [PrDetail.artifactsSupported]. Read-only. */
    suspend fun pullRequestArtifacts(key: PullRequestKey, page: Int, headSha: String?): PrArtifactsPage =
        throw PullRequestBrowseException(PrBrowseFailure.NotSupported, "Pull request artifacts are unavailable")
    /**
     * The HTML source of one artifact (`pullRequests.artifacts {html}`), cut after [PR_ARTIFACT_SOURCE_LIMIT]. [updatedAt] is
     * the item's `htmlUpdatedAt`; the server only searches the artifact [page] (and [headSha]) the item was listed on. Read-only.
     */
    suspend fun pullRequestHtmlArtifact(key: PullRequestKey, number: Int, updatedAt: String, page: Int, headSha: String?): String =
        throw PullRequestBrowseException(PrBrowseFailure.NotSupported, "Pull request artifacts are unavailable")
    /**
     * One `issues.list` page across the environment's projects; [cursors] continues the scopes they name.
     * Read-only: failures throw [IssueException] and never change the connection state.
     */
    suspend fun issuesList(query: IssueQuery, cursors: Map<String, String>? = null, limit: Int = 50, refresh: Boolean = false): IssueListPage =
        throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    /** `issues.detail` for one issue. Read-only; failures throw [IssueException]. */
    suspend fun issueDetail(ref: IssueRef): IssueDetail = throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    /**
     * `issues.detail` for a manual refresh: asks the server to read the tracker instead of its recently shared copy (`refresh`).
     * Servers that do not know the flag answer as [issueDetail] does. Read-only; failures throw [IssueException].
     */
    suspend fun issueDetailRefreshed(ref: IssueRef): IssueDetail = issueDetail(ref)
    /** Older comments from [cursor]: the page and the next cursor (null when none). Read-only; failures throw [IssueException]. */
    suspend fun issueComments(ref: IssueRef, cursor: String): IssueCommentsPage =
        throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    /** Threads linking [key] (`issues.linkedThreads`, when [ClientState.issueLinkedThreadsSupported]). Read-only. */
    suspend fun issueLinkedThreads(key: IssueKey): List<IssueLinkedThread> =
        throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    /** Dispatches `thread.issue.link` once; never replayed. The shell row's [ThreadSummary.issues] reflects the outcome. */
    suspend fun linkIssue(target: ThreadTarget, link: ThreadIssueLink) {
        throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    }
    /** Dispatches `thread.issue.unlink` once; never replayed. */
    suspend fun unlinkIssue(target: ThreadTarget, key: IssueKey) {
        throw IssueException(IssueFailure.NotSupported, "Issues are unavailable")
    }
    suspend fun reconnect()
    fun close()
}

/**
 * Background reachability of a saved environment that is not the active connection.
 * Probes are read-only: they never pair, mutate, or accept an SSH host key.
 */
enum class MachineProbe {
    /** Not checked yet, or it cannot be checked without user input (SSH without saved credentials). */
    Unknown,
    Checking,
    /** The saved credentials were accepted. */
    Online,
    /** No answer in time, network failure, or an unexpected status, such as a proxy's 502 for a server that is not running. */
    Unreachable,
    /** The server is running and answered with an internal error (HTTP 500; T3 `server_error`). */
    ServerError,
    /** The server answered and rejected the saved credentials. */
    AuthFailed,
    /** Blocked locally or needs a user decision: URL policy, untrusted or changed SSH host key, identity change. */
    NeedsAttention,
}
