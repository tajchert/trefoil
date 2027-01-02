/* Conversation layout adapted from T3 Code's ThreadFeed (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.ui.shell.RegisterShortcut
import com.tajchert.trefoil.ui.shell.ShortcutId
import com.tajchert.trefoil.ui.shell.alternateFollowUp
import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Constraints
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet
import com.tajchert.trefoil.ui.adaptive.LocalCompactHeight
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.TfTooltip
import com.tajchert.trefoil.ui.adaptive.handPointer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.tajchert.trefoil.ui.htmlrender.HtmlRenderCard
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.R
import com.tajchert.trefoil.core.model.*
import androidx.activity.compose.BackHandler
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import com.tajchert.trefoil.ui.adaptive.focusRing

/**
 * Saved-state key of a new-thread composer. It names the draft's identity, not only its project: a launched draft's
 * composer is left holding its accepted submission (the thread opens instead of settling it), and the project's next
 * draft must start with a fresh composer. A relaunch of an uncertain draft reuses the ids, and so its composer.
 */
internal fun draftComposerKey(draft: ThreadDraft) = "draft:${draft.projectId}:${draft.threadId}"

/**
 * The timeline's [UriHandler]: [openIssue] gets each tapped URL first and returns true when it opened an issue; any other URL goes
 * to [delegate] unchanged. Never logs the URL.
 */
internal class IssueAwareUriHandler(private val delegate: UriHandler, private val openIssue: (String) -> Boolean) : UriHandler {
    override fun openUri(uri: String) {
        if (!openIssue(uri)) delegate.openUri(uri)
    }
}

@Composable
internal fun Conversation(
    rawState: ClientState, send: (String) -> Unit, interrupt: () -> Unit, respond: (String, String, Map<String, List<String>>) -> Unit,
    onLoadActivity: (String) -> Unit = {}, fileDownloadUi: FileDownloadUi = FileDownloadUi(),
    /** Server-side paging of older messages above the loaded rows; the row stays hidden unless the server has more. */
    history: ThreadHistoryState = ThreadHistoryState(), onLoadEarlierHistory: () -> Unit = {},
    /** Opens the selected thread again after the server could not read it ([ClientState.threadError]). */
    onRetryThread: () -> Unit = {},
    draft: ThreadDraft? = null, onSetRuntimeMode: (RuntimeMode) -> Unit = {}, onSetEnvMode: (ThreadEnvMode) -> Unit = {}, onSetModel: (ModelOption) -> Unit = {}, onSetModelOption: (String, Any) -> Unit = { _, _ -> },
    onSetModelFavorite: (ModelKey, Boolean) -> Unit = { _, _ -> }, sendFailed: Flow<Unit> = emptyFlow(),
    /** Back affordance for the conversation header; null on wide layouts where the list stays visible. */
    onBack: (() -> Unit)? = null,
    /** Trailing header actions supplied by the shell (thread actions menu, etc.). */
    actions: @Composable RowScope.() -> Unit = {},
    /** Leading header control supplied by the shell (e.g. "show thread list" while the list pane is collapsed); replaces the back arrow. */
    navigationIcon: (@Composable () -> Unit)? = null,
    /** First prompt from the new-thread sheet: put in the composer and submit once, then call [onSeedConsumed]. */
    seedPrompt: String? = null,
    onSeedConsumed: () -> Unit = {},
    /** Opens the parent of a subagent child; null when the parent is not loaded. */
    onOpenParent: (() -> Unit)? = null,
    /** "Subagent of <parent title>" header subtitle for subagent children. */
    subtitle: String? = null,
    onOpenAgents: (() -> Unit)? = null,
    /** Opens a subagent's local child thread from its inline timeline row. */
    onOpenThread: ((String) -> Unit)? = null,
    /** Other threads waiting for the user; shown as a badge on the back arrow. */
    otherNeedsYou: Int = 0,
    /** Local unsent reply text; the composer starts from it and writes every change back. */
    composerDrafts: ComposerDraftUi = ComposerDraftUi(),
    /**
     * Sends an existing-thread message: [mode] null for an idle thread, otherwise the follow-up delivery. The outcome comes
     * back keyed by the submission's id in [sendOutcomes]; the default is a plain [send] confirmed by the timeline alone.
     */
    submitMessage: (ComposerSubmission, FollowUpMode?) -> Unit = { submission, _ -> send(submission.text) },
    /** Outcomes of [submitMessage] calls, by submission id; the composer settles only its own and then calls [onConsumeSendOutcome]. */
    sendOutcomes: Map<String, SendOutcome> = emptyMap(),
    /** Submissions this process still has in flight; a restored submission id the view model does not know is settled as failed. */
    sendsInFlight: Set<String> = emptySet(),
    onConsumeSendOutcome: (String) -> Unit = {},
    /** Threads (see [stopKey]) with a Stop in flight: the view model holds each until the thread has nothing left to stop, or 10 s. */
    stopPendingKeys: Set<String> = emptySet(),
    /** Threads (see [stopKey]) with a queue command in flight: the queue strip's controls wait for it. */
    queueOperationKeys: Set<String> = emptySet(),
    /** The [queueOperationKeys] that are a Resume: no message is sent beside it. */
    resumeKeys: Set<String> = emptySet(),
    onCancelQueued: (String) -> Unit = {}, onSteerQueued: (String) -> Unit = {}, onReorderQueued: (String, String?) -> Unit = { _, _ -> }, onResumeQueue: (ThreadTarget, String?) -> Unit = { _, _ -> },
    /** Dismissed prompt suggestions and how to dismiss one; the composer decides when the hint shows. */
    promptSuggestions: PromptSuggestionUi = PromptSuggestionUi(),
    /** Provider commands and skills for `/` and `$` completion in the composer. */
    commands: ComposerCommandsUi = ComposerCommandsUi(),
    /**
     * Non-null makes the conversation read-only (the side-panel inspector): the text is the bar that replaces the composer. Nothing in it
     * can write: no composer, no Stop or steer, no quick replies and no approval buttons (a pending request shows as a notice).
     */
    readOnlyNotice: String? = null,
    /** The read-only thread is a subagent: its bar names the model it runs on. */
    readOnlySubagent: Boolean = false,
    /** `/side <question>`: whether a start is in flight, its result, and the calls; see [sideChatQuestion]. */
    sideChat: SideChatUi = SideChatUi(),
    /** `/fork` and "Fork from this response": whether one is in flight, the thread it created, and the calls. */
    fork: ForkUi = ForkUi(),
    /** A thread reference waiting to be put into this conversation's composer ("Add to chat"); [onThreadReferenceInserted] once it was handled. */
    threadReferenceInsert: ThreadReferenceInsert? = null,
    onThreadReferenceInserted: () -> Unit = {},
    /** A file mention waiting to be put into this conversation's composer (Files browser "Add to draft"); [onFileMentionInserted] once it was handled. */
    fileMentionInsert: com.tajchert.trefoil.ui.files.FileMentionInsert? = null,
    onFileMentionInserted: () -> Unit = {},
    /** Opens a tapped timeline link as an issue when it names a known one and returns true; false leaves it to the platform handler. */
    onOpenIssueLink: ((String) -> Boolean)? = null,
    /** Thread moves: the selected thread's move bar, `handoff_request` cards and their actions; see [HandoffUi]. */
    handoff: HandoffUi = HandoffUi(),
    /** The selected thread's missing-folder card, "Change project" sheet and send hold; see [ThreadWorkspaceUi]. */
    workspace: ThreadWorkspaceUi = ThreadWorkspaceUi(),
    /** Answers a `user_input` request: chosen option labels and typed answers per question id (see [PendingAnswerDraft]). */
    answer: (String, Map<String, List<String>>, Map<String, String>) -> Unit = { id, answers, _ -> respond(id, "accept", answers) },
    /** Requests whose answer is in flight, or sent while the request is still listed (from the view model); nothing is sent for them. */
    answersPending: Set<String> = emptySet(),
) {
    val c = Tf.colors
    val readOnly = readOnlyNotice != null
    // Links in the timeline open as the issue screen when they name a known issue, and in the platform handler otherwise.
    val platformUriHandler = LocalUriHandler.current
    val issueLinkOpener by rememberUpdatedState(onOpenIssueLink)
    val timelineUriHandler = remember(platformUriHandler) { IssueAwareUriHandler(platformUriHandler) { url -> issueLinkOpener?.invoke(url) == true } }
    // A draft hides whatever thread was previously selected; its first message creates the real thread.
    val base = if (draft == null) rawState else rawState.copy(messages = emptyList(), activities = emptyList(), requests = emptyList(), unansweredRequestIds = emptySet(), activeRunId = null, runs = emptyList(), attempts = emptyList())
    // A draft launches a new thread, which needs only the shell; an open thread rides out its refresh gaps. Read-only never writes.
    val steadyWrite = rememberSteadyCanWrite(base)
    // A thread moving, or moved, to another machine takes no messages here (T3 `threadHandoffClosesComposer`).
    val selectedHandoff = if (readOnly || draft != null) null else rawState.selectedHandoff
    val threadError = rawState.threadError.takeIf { draft == null }
    val writable = if (readOnly || threadError != null) false else if (draft != null) base.canLaunchThreads else steadyWrite && !selectedHandoff.closesComposer
    val state = if (writable == base.canWrite) base else base.copy(canWrite = writable)
    StopReadingOnLeave(state.environment?.id to state.selectedThreadId.takeIf { draft == null }, state.messages, { it.id })
    StopReadingOnLeave(state.environment?.id to state.selectedThreadId.takeIf { draft == null }, state.activities, { it.id })
    if (state.selectedThreadId == null && draft == null) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TrefoilMark(Modifier.size(48.dp))
                Text("Pick a thread", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 20.dp))
                Text("Choose a thread from the list, or start a new one.", style = TrefoilType.preview, color = c.muted, modifier = Modifier.padding(top = 6.dp))
            }
        }
        return
    }
    // A new-thread conversation edits its project's NewThread draft; a thread edits its Reply draft.
    val composerKey = if (draft != null) draftComposerKey(draft) else state.selectedThreadId
    val editorKey = state.environment?.id?.let { environment ->
        if (draft != null) ComposerDraftKey.NewThread(environment, draft.projectId) else state.selectedThreadId?.let { ComposerDraftKey.Reply(environment, it) }
    }
    var text by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(editorKey?.let { composerDrafts.get(it)?.text }.orEmpty()) }
    // The store loads asynchronously: a stored draft that arrives later fills an untouched, empty composer, never one the user edited.
    var edited by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(false) }
    // The stored draft as this composer last wrote or read it (null until the store loaded). A different stored text was written
    // elsewhere (a transcript appended while the composer was away or read-only) and is newer than the restored editor text, so it wins.
    var syncedDraft by rememberSaveable(state.environment?.id, composerKey) {
        mutableStateOf(if (composerDrafts.loaded) editorKey?.let { composerDrafts.get(it)?.text }.orEmpty() else null)
    }
    val draftAppends = LocalVoiceDictation.current?.router?.draftAppends ?: 0
    LaunchedEffect(editorKey, composerDrafts.loaded, draftAppends) {
        if (!composerDrafts.loaded) return@LaunchedEffect
        val stored = editorKey?.let { composerDrafts.get(it)?.text }.orEmpty()
        val synced = syncedDraft
        syncedDraft = stored
        if (stored.isBlank()) return@LaunchedEffect
        if ((!edited && text.isBlank()) || (synced != null && stored != synced && stored != text)) text = stored
    }
    var editRevision by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(0) }
    // The last `/side` failure (or a reference that did not fit), shown above the composer until the text is edited again.
    var sideNotice by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf<String?>(null) }
    /** Shows [value]; [stored] is the draft to keep for it, which differs only while a message in flight left the composer early. */
    fun editTextStoring(value: String, stored: String) {
        text = value; edited = true; editRevision++; sideNotice = null
        if (composerDrafts.loaded) editorKey?.let { composerDrafts.updateText(it, stored); syncedDraft = composerDrafts.get(it)?.text.orEmpty() }
    }
    fun editText(value: String) = editTextStoring(value, value)
    var submitted by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf<String?>(null) }
    // Every message and queued message present at submission: a confirmation must be something new (an older identical one moving into the timeline is not).
    var idsAtSend by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(arrayListOf<String>()) }
    // Set for sends on the correlated path: only their own outcome settles them. Restored with the composer, so a send that
    // settled while the conversation was closed is reconciled from the view model's outcomes when it is shown again.
    var submissionId by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf<String?>(null) }
    var revisionAtSend by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(0) }
    // The text of the submission in flight: restored into an emptied, unedited composer if the send turns out to have failed.
    var sentText by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf("") }
    val stopPending = stopKey(state.environment?.id, state.selectedThreadId) in stopPendingKeys
    val canSend = state.canWrite && !state.busy
    // The thread's folder is gone: messages (and side chats) wait until it is back or the thread moves; answers to requests do not.
    val workspaceHold = !readOnly && draft == null && workspaceBlocksSending(workspace, state.environment?.id, state.selectedThreadId)
    // Attachments still uploading (or failed) hold the message until they are ready or removed; see ComposerAttachmentsUi.
    val attachmentHold = LocalComposerAttachments.current.sendHold(editorKey)
    val hasAttachments = LocalComposerAttachments.current.of(editorKey).isNotEmpty()
    // Typed answers put after the text of the submission in flight; they stay when the sent part clears.
    var answersSinceSend by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(arrayListOf<String>()) }
    /** The composer shows only what came after the sent text: it was cleared on a message that looked like ours, before the outcome. */
    fun clearedEarly() = submitted == null && submissionId != null && (editRevision == revisionAtSend || answersSinceSend.isNotEmpty()) && text == appendUnsentAnswers("", answersSinceSend)
    /** Clears the sent text on screen only: the stored draft keeps it, and it can come back, until the send's own outcome is known. */
    fun clearSentTextEarly() {
        if (editRevision == revisionAtSend || (answersSinceSend.isNotEmpty() && text == appendUnsentAnswers(sentText, answersSinceSend))) text = appendUnsentAnswers("", answersSinceSend)
        submitted = null
    }
    // Keys just pasted hold the message until the user saves them or keeps them as text; see PastedKeysUi.
    val resumeInFlight = draft == null && stopKey(state.environment?.id, state.selectedThreadId) in resumeKeys
    val appPastedKeys = LocalPastedKeys.current
    val pastedKeys = remember(appPastedKeys, readOnly, draft == null, state.environment?.id, state.selectedThreadId, steadyWrite) {
        if (readOnly || draft != null) PastedKeysUi() else appPastedKeys.forConversation(state.environment?.id, state.selectedThreadId, fresh = steadyWrite)
    }
    val pastedKeyHold = pastedKeys.offer != null
    /** The send settled: the composer clears unless the text was edited since the submission. */
    fun settle(clear: Boolean) {
        if (clear) {
            if (answersSinceSend.isNotEmpty()) { if (clearedEarly() || text == appendUnsentAnswers(sentText, answersSinceSend)) editText(appendUnsentAnswers("", answersSinceSend)) }
            else if (editRevision == revisionAtSend) text = ""
        }
        answersSinceSend = arrayListOf()
        submitted = null
        submissionId?.let(onConsumeSendOutcome)
        submissionId = null
    }
    /** The send failed (or its outcome was lost): the composer frees up, and its text comes back unless it was edited since. */
    fun failSubmission() {
        val restore = if (clearedEarly() && sentText.isNotEmpty()) appendUnsentAnswers(sentText, answersSinceSend) else null
        settle(clear = false)
        if (restore != null) editText(restore)
    }
    /**
     * The one send path: the Send button and the seeded first prompt both go through here. [requested] is the delivery the
     * user chose (the button's label or the menu entry); it is revalidated against the live state, never downgraded to a plain send.
     */
    fun submit(value: String, requested: FollowUpMode? = null): Boolean {
        if (value.isBlank() || submitted != null || !canSend || workspaceHold || attachmentHold != null || pastedKeyHold || resumeInFlight) return false
        // A thread that does not exist yet has nothing to fork; the command is not a prompt either.
        if (draft != null && !hasAttachments && isForkCommand(value)) { sideNotice = FORK_UNAVAILABLE; return false }
        val route = routeSend(state, draft != null, requested)
        if (route == SendRoute.Refused) return false
        if (clearedEarly()) editText(text) // the earlier message is superseded: the stored draft is what is sent now
        edited = true // the accepted send clears the stored draft; a late-loading one must not refill the composer
        idsAtSend = ArrayList(state.messages.map { it.id } + state.queuedMessages.map { it.messageId })
        revisionAtSend = editRevision
        answersSinceSend = arrayListOf()
        submitted = value
        sentText = value
        if (draft != null) send(value)
        else {
            submissionId?.let(onConsumeSendOutcome) // an earlier send the timeline already showed is superseded
            val submission = newSubmission(state, value)
            submissionId = submission.id
            submitMessage(submission, (route as? SendRoute.FollowUp)?.mode)
        }
        return true
    }
    // Pending questions: one draft per request (chosen options, typed answers, active question), shared by the request card, the quick
    // replies and the composer. While the first answerable request is pending the composer edits its active question's typed answer;
    // the message draft above stays untouched and comes back once the request is gone.
    var answerDrafts by rememberSaveable(state.environment?.id, composerKey, stateSaver = PendingAnswerDraftsSaver) { mutableStateOf(emptyMap<String, PendingAnswerDraft>()) }
    fun answerDraft(requestId: String) = answerDrafts[requestId] ?: PendingAnswerDraft()
    // Typed answers an option replaced, on their way into the message draft; they wait here until the stored draft loaded and has room.
    var displacedAnswers by rememberSaveable(state.environment?.id, composerKey) { mutableStateOf(arrayListOf<String>()) }
    // Before the stored drafts loaded they wait in the view model instead, which stores them if this composer is gone by then.
    val waitingAnswers = composerDrafts.waitingAnswers
    fun keepDisplacedAnswers() {
        if (displacedAnswers.isEmpty() || !composerDrafts.loaded) return
        val current = if (!edited && text.isBlank()) editorKey?.let { composerDrafts.get(it)?.text }.orEmpty() else text
        val next = appendUnsentAnswers(current, displacedAnswers)
        val stored = if (clearedEarly()) appendUnsentAnswers(sentText, answersSinceSend + displacedAnswers) else next
        if (stored.length > ComposerDraftStore.MAX_TEXT) { sideNotice = ANSWER_DRAFT_FULL_NOTICE; return }
        val sending = (submitted != null || submissionId != null) && (editRevision == revisionAtSend || answersSinceSend.isNotEmpty())
        val moved = displacedAnswers
        displacedAnswers = arrayListOf()
        editTextStoring(next, stored)
        if (sending) answersSinceSend = ArrayList(answersSinceSend + moved)
    }
    if (waitingAnswers != null && editorKey != null) DisposableEffect(waitingAnswers, editorKey) {
        waitingAnswers.show(editorKey)
        // Text typed before the load is not stored either and wins over the stored draft on return: its answers wait for it.
        onDispose { waitingAnswers.leave(editorKey, store = !edited) }
    }
    LaunchedEffect(waitingAnswers, editorKey, composerDrafts.loaded) {
        if (!composerDrafts.loaded || editorKey == null) return@LaunchedEffect
        val answers = waitingAnswers?.take(editorKey).orEmpty()
        if (answers.isNotEmpty()) { displacedAnswers = ArrayList(displacedAnswers + answers); keepDisplacedAnswers() }
    }
    LaunchedEffect(editorKey, composerDrafts.loaded, displacedAnswers) {
        if (displacedAnswers.isNotEmpty() && composerDrafts.loaded) snapshotFlow { text }.collect { keepDisplacedAnswers() }
    }
    fun returnAnswers(answers: List<String>) {
        if (answers.isEmpty()) return
        if (!composerDrafts.loaded && waitingAnswers != null && editorKey != null) waitingAnswers.add(editorKey, answers)
        else { displacedAnswers = ArrayList(displacedAnswers + answers); keepDisplacedAnswers() }
    }
    fun updateAnswerDraft(requestId: String, change: (PendingAnswerDraft) -> PendingAnswerDraft) {
        val before = answerDraft(requestId)
        val after = change(before)
        answerDrafts = answerDrafts + (requestId to after)
        returnAnswers(displacedCustomAnswers(before, after))
    }
    // Never sent twice: [answersPending] (the view model's in-flight and sent-but-still-listed requests) outlives this composition;
    // [claimedAnswers] covers the moment between a tap and that set arriving, and is checked and set synchronously at call time.
    var claimedAnswers by remember(state.environment?.id, composerKey) { mutableStateOf(emptySet<String>()) }
    var submittedAnswers by remember(state.environment?.id, composerKey) { mutableStateOf(emptySet<String>()) }
    // Once the view model holds a claimed answer it owns the hold (and frees it at once on a failure).
    LaunchedEffect(answersPending) { if (claimedAnswers.any { it in answersPending }) claimedAnswers = claimedAnswers - answersPending }
    // T3 `unsentCustomAnswers`: a question that closed unanswered gives its typed answers back to the message draft. The answer
    // draft goes first, so they move once. Runs before the cleanup below, which would drop an answer sent too late.
    LaunchedEffect(state.unansweredRequestIds) {
        val closed = answerDrafts.filterKeys { it in state.unansweredRequestIds }
        if (closed.isEmpty()) return@LaunchedEffect
        answerDrafts = answerDrafts - closed.keys
        returnAnswers(closed.values.flatMap { displacedCustomAnswers(it, PendingAnswerDraft()) })
    }
    val listedRequestIds = state.requests.mapTo(HashSet()) { it.id }
    LaunchedEffect(listedRequestIds) {
        // A request that left the thread after its answer was sent is done: its draft and claim go.
        val done = submittedAnswers.filterTo(HashSet()) { it !in listedRequestIds }
        if (done.isNotEmpty()) { answerDrafts = answerDrafts - done; submittedAnswers = submittedAnswers - done; claimedAnswers = claimedAnswers - done }
    }
    fun answeringNow(requestId: String) = requestId in answersPending || requestId in claimedAnswers
    fun canAnswer(requestId: String) = canSend && !answeringNow(requestId)
    fun submitAnswer(request: RuntimeRequest) {
        if (!canAnswer(request.id)) return
        val payload = answerDraft(request.id).payload(request) ?: return
        claimedAnswers = claimedAnswers + request.id
        submittedAnswers = submittedAnswers + request.id
        answer(request.id, payload.answers, payload.customAnswers)
    }
    fun advanceAnswer(request: RuntimeRequest) {
        if (!canAnswer(request.id)) return
        when (val step = answerDraft(request.id).step(request)) {
            AnswerStep.Blocked -> Unit
            is AnswerStep.Next -> updateAnswerDraft(request.id) { it.withActive(request, step.index) }
            is AnswerStep.Submit -> submitAnswer(request)
        }
    }
    fun chooseQuickReply(request: RuntimeRequest, question: Question, option: String) {
        if (!canAnswer(request.id)) return
        updateAnswerDraft(request.id) { it.chosen(question, option) }
        submitAnswer(request)
    }
    val answerRequest = if (readOnly || draft != null) null else answerModeRequest(state.requests)
    // Side chats of this thread: the chips above the composer, and how a reference in the draft or in a sent message finds its chat.
    val environmentId = state.environment?.id
    val sideChats = remember(state.threads, state.selectedThreadId, draft) {
        state.selectedThreadId?.takeIf { draft == null }?.let { sideChatsOf(state.threads, it) }.orEmpty()
    }
    val referenceLinks = remember(sideChats, onOpenThread, readOnly) {
        val byContextId = sideChats.associateBy { toComposerContextId("thread", it.id) }
        ThreadReferenceLinks({ reference -> byContextId[reference.contextId] }, onOpenThread.takeIf { !readOnly })
    }
    // `/side`: one start at a time. The view model answers with a result for the thread that asked; it settles here only if this composer is still
    // that thread's, otherwise it waits (a composer restored later finds it). A result that is never consumed is replaced by the next start.
    var sideSubmitted by rememberSaveable(environmentId, composerKey) { mutableStateOf(false) }
    var sideRevision by rememberSaveable(environmentId, composerKey) { mutableStateOf(0) }
    val openSideChat by rememberUpdatedState(onOpenThread)
    // Long-press a chip to delete it; offered only while the shell can write (the same gate as the thread actions).
    val deleteSideChat: ((ThreadSummary) -> Unit)? = state.environment?.id?.takeIf {
        !readOnly && state.canWriteThreads && state.connection == ConnectionStatus.Connected && !state.busy
    }?.let { environmentId -> { chat -> sideChat.delete(ThreadTarget(environmentId, chat.id)) } }
    fun startSideChat(question: String) {
        if (sideChat.inFlight || readOnly || draft != null || workspaceHold || pastedKeyHold) return
        sideNotice = null
        sideSubmitted = true
        sideRevision = editRevision
        sideChat.start(question)
    }
    // A flag restored from saved state that this process knows nothing about (process death) will never be answered. Checked once.
    LaunchedEffect(environmentId, composerKey) { if (sideSubmitted && !sideChat.inFlight && sideChat.result == null) sideSubmitted = false }
    LaunchedEffect(sideChat.result, sideSubmitted) {
        val result = sideChat.result
        if (!sideSubmitted || result == null || result.environmentId != environmentId || result.parentThreadId != state.selectedThreadId) return@LaunchedEffect
        sideSubmitted = false
        when (result) {
            is SideChatResult.Started -> {
                if (editRevision == sideRevision) editText("") // text typed since is kept
                openSideChat?.invoke(result.threadId)
            }
            is SideChatResult.Failed -> sideNotice = result.message // the text stays so it can be sent again
        }
        sideChat.consume()
    }
    // `/fork`: the new thread opens only if this conversation asked for it and was not left since; otherwise it just shows up in the list.
    var forkSubmitted by rememberSaveable(environmentId, composerKey) { mutableStateOf(false) }
    val forkBusy = fork.state.busy || resumeInFlight
    val canFork = !readOnly && forkAvailable(state, draft != null)
    fun startFork(source: ThreadTarget?, point: ThreadForkPoint?): Boolean {
        if (readOnly || draft != null || forkBusy) return false
        if (!canFork || source == null || point == null) { sideNotice = FORK_UNAVAILABLE; return false }
        sideNotice = null
        forkSubmitted = true
        fork.start(source, point)
        return true
    }
    // A fork that failed, or one restored from saved state that this process knows nothing about, will not be answered.
    LaunchedEffect(environmentId, composerKey, fork.state.busy) { if (!fork.state.busy) forkSubmitted = false }
    // Leaving is told to the owner of the fork: the saved flag was already stored when this runs. A rotation is not leaving.
    val leaveFork by rememberUpdatedState(fork.leave)
    val forkActivity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(environmentId, composerKey) {
        onDispose { if (forkSubmitted && forkActivity?.isChangingConfigurations != true) leaveFork() }
    }
    LaunchedEffect(fork.state.created) {
        val created = fork.state.created ?: return@LaunchedEffect
        val opens = forkSubmitted && !fork.state.left && created.environmentId == environmentId && created.sourceThreadId == state.selectedThreadId
        forkSubmitted = false
        fork.consume()
        if (opens) openSideChat?.invoke(created.threadId)
    }
    // "Add to chat": the reference goes into this thread's draft once, after the stored draft has loaded, and only into the composer it was meant for.
    val noRoomForReference = stringResource(R.string.thread_reference_error_no_room)
    LaunchedEffect(threadReferenceInsert, composerDrafts.loaded, draft != null) {
        val insert = threadReferenceInsert ?: return@LaunchedEffect
        if (draft != null || readOnly || !composerDrafts.loaded || insert.environmentId != environmentId || insert.parentThreadId != state.selectedThreadId) return@LaunchedEffect
        val current = if (!edited && text.isBlank()) editorKey?.let { composerDrafts.get(it)?.text }.orEmpty() else text
        val next = addThreadReference(current, insert.reference, ComposerDraftStore.MAX_TEXT)
        if (next == null) sideNotice = noRoomForReference else if (next != current) editText(next)
        onThreadReferenceInserted()
    }
    LaunchedEffect(fileMentionInsert, composerDrafts.loaded, draft != null) {
        val insert = fileMentionInsert ?: return@LaunchedEffect
        if (draft != null || readOnly || !composerDrafts.loaded || insert.environmentId != environmentId || insert.threadId != state.selectedThreadId) return@LaunchedEffect
        val current = if (!edited && text.isBlank()) editorKey?.let { composerDrafts.get(it)?.text }.orEmpty() else text
        val next = com.tajchert.trefoil.ui.files.addFileMention(current, insert.mention, ComposerDraftStore.MAX_TEXT)
        if (next == null) sideNotice = noRoomForReference else if (next != current) editText(next)
        onFileMentionInserted()
    }
    // Survives recomposition and configuration change so the seed is never submitted twice.
    var seedHandled by rememberSaveable(seedPrompt) { mutableStateOf(false) }
    LaunchedEffect(seedPrompt, draft != null, seedHandled) {
        if (seedPrompt != null && draft != null && !seedHandled) {
            seedHandled = true
            text = seedPrompt
            submit(seedPrompt) // if this cannot send (read-only), the text stays in the composer
            onSeedConsumed()
        }
    }
    // A follow-up behind a running turn shows up in the queue (or steers straight into the timeline), not as a new message.
    LaunchedEffect(state.messages, state.queuedMessages) {
        val pending = submitted
        if (pending != null && sendAccepted(pending, state, idsAtSend)) {
            // A matching message may be another client's. A correlated send frees the composer but keeps its submission, so its own
            // outcome still decides: a later failure brings the text back (unless it was edited meanwhile).
            if (submissionId == null) settle(clear = true)
            else clearSentTextEarly()
        }
    }
    // The view model's answer for this submission: accepted (done, whether or not the message shows up yet) or failed (text stays).
    LaunchedEffect(submissionId, sendOutcomes) {
        when (submissionId?.let { sendOutcomes[it] }) {
            SendOutcome.Accepted -> settle(clear = true)
            SendOutcome.Failed -> failSubmission()
            null -> {}
        }
    }
    // A submission id restored from saved state that this process knows nothing about (process death) will never be answered:
    // settle it as failed, keeping the text so it can be sent again. Checked once when the composer is (re)created.
    LaunchedEffect(state.environment?.id, composerKey) {
        val id = submissionId
        if (id != null && id !in sendOutcomes && id !in sendsInFlight) failSubmission()
    }
    // Uncorrelated signals only free a send that has no submission of its own (a new-thread launch).
    LaunchedEffect(state.error) { if (state.error != null && submissionId == null) submitted = null }
    // Identical consecutive errors do not retrigger the effect above, so every failed send also emits here.
    LaunchedEffect(sendFailed) { sendFailed.collect { if (submissionId == null) submitted = null } }
    val foldMemo = LocalTimelineFoldMemo.current
    val hasMoreHistory = history.hasMore && history.threadId == state.selectedThreadId
    val captain = openCaptain(state, isDraft = draft != null)
    val folded = remember(state.selectedThreadId, state.messages, state.activities, state.activeRunId, state.runs, hasMoreHistory, captain?.promotedAt) {
        foldMemo?.fold(state.selectedThreadId, state.messages, state.activities, state.activeRunId, state.runs, hasMoreHistory, captain)
            ?: foldedConversation(state.messages, state.activities, state.activeRunId, state.runs, hasMoreHistory, captain)
    }
    val entries = remember(folded, state.selectedThreadId) { pendingSecretsLast(folded, state.selectedThreadId) }
    val shellThreadIds = remember(state.threads, state.shellLive, state.connection, state.selectedThreadId, state.familiesRead) { completeShellThreadIds(state) }
    val roster = remember(state.runs, state.subagents, shellThreadIds, draft) { if (draft == null) subagentRoster(state.runs, state.subagents, shellThreadIds) else null }
    val streaming = state.messages.any { it.streaming }
    val turnEnded = state.runs.firstOrNull { it.id == state.activeRunId }?.turnEnded == true
    val liveTurn = remember(entries, state.activeRunId, roster, state.subagents, streaming, state.requests.isNotEmpty(), turnEnded, captain, state.threads) {
        captainLiveTurn(state, captain, turnEnded) ?: liveTurnLayout(entries, state.activeRunId, roster, state.subagents, streaming, state.requests.isNotEmpty(), turnEnded)
    }
    val backgroundWork = remember(state.backgroundWork, liveTurn.activeLabel, state.requests.isNotEmpty(), draft) {
        if (draft == null) backgroundWorkStatus(state.backgroundWork, liveTurn.activeLabel, state.requests.isNotEmpty()) else null
    }
    // Client-side window over the fully loaded timeline. Deliberately not saveable (like T3, expanded history is not
    // persisted): the shell's per-thread SaveableStateProvider would otherwise reopen a thread with old pages showing, so
    // entering or re-entering a thread starts from the latest turns.
    var turnWindow by remember(state.environment?.id, composerKey) { mutableStateOf(TurnWindowState()) }
    val turnCount = remember(entries) { entries.count { it.startsUserTurn } }
    val liveIndex = liveTimelineIndex(entries, state.activeRunId, liveTurn.headerIndex)
    val window = remember(entries, turnWindow, turnCount, liveIndex) { windowConversationTimeline(entries, turnWindow.visibleTurns(turnCount), liveIndex) }
    // Record what is on screen: the first load, rewinds, and live work that widened the window (so it stays put after).
    SideEffect { turnWindow.settled(turnCount, window).let { if (it != turnWindow) turnWindow = it } }
    val shown = window.visible
    var following by rememberSaveable { mutableStateOf(true) }
    // At least the index of the list's last item (rows plus the fixed extras below); LazyColumn clamps it to the last one.
    val endIndex = shown.size + liveTurn.orphanSubagents.size + state.requests.size + TIMELINE_EXTRA_ITEMS
    // Opening or switching back to a thread that follows its end lays the list out once, already at the end, instead of at
    // the top and again a frame later. A reader's scrolled-up position (not following) is restored as it was.
    val list = rememberSaveable(saver = followingListSaver { endIndex.takeIf { following } }) { LazyListState(if (following) endIndex else 0) }
    val scope = rememberCoroutineScope()
    val nearBottom by remember { derivedStateOf { !list.canScrollForward || (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= list.layoutInfo.totalItemsCount - 2 } }
    // A thread opened without cached rows: its first rows land at the end in the measure that shows them, not a frame after
    // the top. Applied before that measure (a side effect runs before layout) and only into an empty list, so no reader
    // gesture is cancelled.
    val awaitingRows = remember { booleanArrayOf(entries.isEmpty()) }
    SideEffect {
        if (awaitingRows[0] && entries.isNotEmpty()) {
            awaitingRows[0] = false
            if (following) list.requestScrollToItem(endIndex)
        }
    }
    val findReveal = rememberThreadFindReveal(state, composerKey)
    LaunchedEffect(list, findReveal) {
        snapshotFlow { list.isScrollInProgress to nearBottom }.collect { (scrolling, bottom) -> if (scrolling && !findReveal.scrolling) following = bottom }
    }
    // Find in the conversation (ThreadFindConversation.kt); not for a draft or the read-only inspector.
    val find = rememberThreadFind(state, draft, readOnly, scope)
    // Keyed on the full timeline, not the window: revealing earlier turns must not yank the list to the bottom.
    LaunchedEffect(entries, state.requests, state.activeRunId, liveTurn, backgroundWork) {
        if (following) {
            // Let LazyColumn measure new rows before scrolling to the trailing anchor.
            withFrameNanos { }
            if (list.layoutInfo.totalItemsCount > 0) list.scrollToItem(list.layoutInfo.totalItemsCount - 1)
        }
    }
    // The keyboard opening (or the composer growing) shrinks the viewport, and LazyColumn keeps its top
    // anchored, which would push the latest messages under the keyboard. Stay pinned to the bottom only if
    // the list was at its end before the resize; a position the reader scrolled to is left untouched.
    LaunchedEffect(list) {
        var lastHeight = -1
        var wasAtEnd = true
        snapshotFlow { list.layoutInfo.viewportSize.height to !list.canScrollForward }.collect { (height, atEnd) ->
            if (height != lastHeight && lastHeight > 0 && wasAtEnd) {
                val count = list.layoutInfo.totalItemsCount
                if (!atEnd && count > 0) list.scrollToItem(count - 1)
            } else wasAtEnd = atEnd
            lastHeight = height
        }
    }
    val thread = if (draft != null) null else state.threads.find { it.id == state.selectedThreadId }
    val project = state.projects.find { it.id == (draft?.projectId ?: thread?.projectId) }
    // Detail reads need the fresh projection (canRead), not only a live socket: a stale one would read the wrong revision.
    val canLoadActivity = state.connection == ConnectionStatus.Connected && state.canRead && !state.busy
    val workStartedAt = thread?.let(::threadWorkStartedAt)?.let(::validThreadInstant)
    val clock = rememberThreadWorkClock(state.activeRunId != null && workStartedAt != null, state.environment?.id)
    val workLabel = "Working" + if (workStartedAt != null) " ${formatWorkDuration(clock - workStartedAt)}" else ""
    val activeRun = state.runs.firstOrNull { it.id == state.activeRunId }
    val turnStartedAt = workStartedAt ?: validThreadInstant(activeRun?.workStartedAt ?: activeRun?.startedAt)
    // Once per timeline change instead of a scan of every row for each composed message row.
    val runlessWorkActive = state.activeRunId == null && thread?.activityRunStatus in liveRunStatuses
    val metadataIds = remember(folded, state.messages, state.activeRunId, runlessWorkActive) { messageMetadataIds(folded, state.messages, state.activeRunId, runlessWorkActive) }
    /** Reveals [TURN_WINDOW_PAGE] more turns and keeps the entry the reader was looking at in place (prepend anchoring). */
    fun loadEarlier() {
        val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key != LOAD_EARLIER_KEY }
        val expanded = turnWindow.expanded(turnCount, window)
        val next = windowConversationTimeline(entries, expanded.visibleTurns(turnCount), liveIndex)
        turnWindow = expanded
        if (anchor == null) return
        // Applied on the next measure together with the revealed rows, instead of LazyColumn's key tracking, which would
        // keep the (still first) "Load earlier turns" row in place and push the reader's entry down. `following` is left
        // alone: requestScrollToItem runs no scroll pass of its own (it only cancels one already in progress), so the
        // isScrollInProgress observer above sees nothing and only real user scrolls change it.
        list.requestScrollToItem(prependedAnchorIndex(anchor.index, window, next), -anchor.offset)
    }
    // One stable callback, so the row does not recompose on every streaming delta. A lambda, not `::loadEarlier`: the compiler
    // memoizes a local function reference, which would keep the first composition's entries and window.
    val latestLoadEarlier by rememberUpdatedState<() -> Unit>({ loadEarlier() })
    val onLoadEarlier = remember { { latestLoadEarlier() } }
    // The composer's own narrow state and stable callbacks: a streaming delta changes the transcript, not the composer's view
    // (see composerView), so with these the composer skips it. The callbacks always call the latest closures.
    val composerState = remember(state) { state.composerView() }
    val latestState by rememberUpdatedState(state)
    val latestStateProvider = remember { { latestState } }
    val latestEditText by rememberUpdatedState<(String) -> Unit>({ value -> editText(value) })
    val onComposerText = remember { { value: String -> latestEditText(value) } }
    val latestComposerSend by rememberUpdatedState<(FollowUpMode?) -> Unit>({ mode -> submit(text, mode) })
    val onComposerSend = remember { { mode: FollowUpMode? -> latestComposerSend(mode) } }
    val latestStartSideChat by rememberUpdatedState<(String) -> Unit>({ question -> startSideChat(question) })
    val onComposerSideChat = remember { { question: String -> latestStartSideChat(question) } }
    val forkSource = environmentId?.let { environment -> state.selectedThreadId?.let { ThreadTarget(environment, it) } }
    val forkPoint = state.forkPoint
    val latestStartFork by rememberUpdatedState<(ThreadTarget?, ThreadForkPoint?) -> Boolean>({ source, point -> startFork(source, point) })
    // Bound to the thread and reply they are drawn for, so a change between drawing and tap cannot redirect them.
    val onComposerFork = remember(forkSource, forkPoint) { { latestStartFork(forkSource, forkPoint) } }
    val onForkReply = remember(forkSource, forkPoint) { { latestStartFork(forkSource, forkPoint); Unit } }
    val forkReply = forkPoint?.takeIf { !readOnly && draft == null && thread?.isProviderNativeSubagentThread() != true }
        ?.let { ForkReply(it.messageId, canFork && !forkBusy, onForkReply) }
    val latestInterrupt by rememberUpdatedState(interrupt)
    val onComposerStop = remember { { latestInterrupt() } }
    // Server history row: above the loaded rows once the client window shows all of them. Never in a new-thread draft.
    val historyRow = if (draft == null) historyRowState(window, history, state.selectedThreadId) else null
    val historyRowShown = historyRow != null
    val firstVisibleIndex by remember { derivedStateOf { list.firstVisibleItemIndex.coerceAtMost(HISTORY_TRIGGER_ITEMS + 1) } }
    var autoLoadedKey by remember(history.threadId) { mutableStateOf<Int?>(null) }
    val emptyPages = remember(history.threadId) { EmptyHistoryPages() }
    val latestLoadHistory by rememberUpdatedState(onLoadEarlierHistory)
    LaunchedEffect(historyRow, firstVisibleIndex, history.cursorKey) {
        emptyPages.seen(history.cursorKey, entries.firstOrNull()?.key)
        if (captain != null && emptyPages.limitReached) return@LaunchedEffect
        if (shouldAutoLoadHistory(historyRow, firstVisibleIndex, history.cursorKey, autoLoadedKey)) {
            autoLoadedKey = history.cursorKey
            latestLoadHistory()
        }
    }
    // A page arrived (the cursor advanced): the older rows land above the reader, so put the row they were looking at back
    // where it was. The list layout still describes the frame before this state, which is what identifies that row. The
    // history row is first, so key tracking alone would keep it in place and push the reader's row down.
    // Restores only if that row actually moved (rows landed above it); otherwise last frame's offset would fight a drag.
    val liveHeaderAt = liveTurn.headerIndex?.minus(window.hiddenCount)?.coerceIn(0, shown.size)
    var seenCursorKey by remember(history.threadId) { mutableStateOf(history.cursorKey) }
    SideEffect {
        if (seenCursorKey == history.cursorKey) return@SideEffect
        seenCursorKey = history.cursorKey
        // Find is on its way to a hit: LazyColumn keeps the row on screen by its key, and a restore would cancel that scroll.
        if (findReveal.holdsScroll(list)) return@SideEffect
        val anchor = list.layoutInfo.visibleItemsInfo.firstOrNull { item -> shown.any { it.key == item.key } } ?: return@SideEffect
        historyAnchorRestore(anchor.index, anchor.key, shown.map { it.key }, historyRowShown, liveHeaderAt)?.let { list.requestScrollToItem(it, -anchor.offset) }
    }
    val onRetryHistory = remember(emptyPages) { { emptyPages.reset(); latestLoadHistory() } }
    RevealThreadFindHit(find.state, findReveal, state, captain, entries, window, history, onRequestTurns = { turnWindow = turnWindow.reaching(turnCount, window, it) }, onLoadHistory = { latestLoadHistory() }) { entryId, position ->
        following = false
        list.showForFind(shown, entryId, position, window.hasEarlier || historyRowShown, liveHeaderAt)
    }
    val findHighlight = rememberThreadFindHighlight(find.state, findReveal)
    // Citing: the assistant message whose "Cite" sheet is open, and the one stable object the rows read their citation actions from.
    val citeEnvironment = state.environment?.id
    val citeThread = state.selectedThreadId
    var citingMessageId by rememberSaveable(citeEnvironment, composerKey) { mutableStateOf<String?>(null) }
    val canCite = draft == null && citeEnvironment != null && citeThread != null && thread?.isProviderNativeSubagentThread() != true
    fun citedMessageIndex(citation: AssistantCitation): Int? {
        // A fork keeps the source thread's id in the quotes it inherited: the message lookup decides.
        if (citation.environmentId != citeEnvironment) return null
        val headerAt = liveTurn.headerIndex?.minus(window.hiddenCount)?.coerceIn(0, shown.size)
        return citationScrollIndex(shown, citation.messageId, if (window.hasEarlier) 1 else 0, headerAt)
    }
    val latestCitedIndex by rememberUpdatedState(::citedMessageIndex)
    val assistantCiting = remember(canCite) {
        AssistantCiting(
            onCite = if (canCite) ({ message -> citingMessageId = message.id }) else null,
            canGoTo = { latestCitedIndex(it) != null },
            goTo = { citation -> latestCitedIndex(citation)?.let { index -> following = false; scope.launch { list.animateScrollToItem(index) } } },
        )
    }
    // MCP sign-in scoped to this conversation: the read-only inspector never signs in, and the sheet shows only where it was opened.
    val appMcpSignIn = LocalMcpSignIn.current
    val mcpSignIn = remember(appMcpSignIn, readOnly, draft == null, state.selectedThreadId) {
        appMcpSignIn.forConversation(state.selectedThreadId?.takeIf { draft == null && !readOnly })
    }
    val appRequestCards = LocalRequestCards.current
    val requestCards = remember(appRequestCards, readOnly, state.environment?.id, state.selectedThreadId, steadyWrite) {
        if (readOnly) InspectorRequestCards else appRequestCards.forConversation(state.environment?.id, state.selectedThreadId, fresh = steadyWrite)
    }
    val commandOutputs = if (draft == null) state.commandOutputConversation() else null
    val secretDrafts = rememberSecretDrafts(state.environment?.id, state.selectedThreadId)
    /** A lone pasted key goes into the newest open secret card among the rows, which then scrolls into view; false when there is none. */
    fun fillSecretCard(value: String): Boolean {
        val entry = fillPendingSecretRequest(shown, state.selectedThreadId, requestCards, secretDrafts, value) ?: return false
        val layout = list.layoutInfo
        val row = layout.visibleItemsInfo.find { it.key == entry.key }
        if (row == null || row.offset < layout.viewportStartOffset || row.offset + row.size > layout.viewportEndOffset) {
            val position = shown.indexOf(entry)
            following = false
            scope.launch { list.animateScrollToItem(position + (if (window.hasEarlier || historyRowShown) 1 else 0) + if (liveHeaderAt != null && position >= liveHeaderAt) 1 else 0) }
        }
        return true
    }
    val latestFillSecretCard by rememberUpdatedState<(String) -> Boolean>({ value -> fillSecretCard(value) })
    val onFillSecretCard = remember { { value: String -> latestFillSecretCard(value) } }
    // The layout follows the width of the pane this conversation is given, never the window: a pane under 600dp is the phone UI.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = remember(maxWidth) { conversationLayoutFor(maxWidth.value) }
        val compactHeight = LocalCompactHeight.current
        CompositionLocalProvider(LocalClockEnvironment provides state.environment?.id, LocalFileDownloadUi provides fileDownloadUi, LocalContentColor provides c.text, LocalConversationLayout provides layout, LocalAssistantCiting provides assistantCiting, LocalForkReply provides forkReply?.takeIf { selectedHandoff?.closesComposer != true }, LocalThreadReferenceLinks provides referenceLinks, LocalMessageSenders provides rememberMessageSenders(state.threads, onOpenThread.takeIf { !readOnly }), LocalMcpSignIn provides mcpSignIn, LocalRequestCards provides requestCards, LocalSecretDrafts provides secretDrafts, LocalPastedKeys provides pastedKeys, LocalCommandOutputConversation provides commandOutputs, LocalThreadFindHighlight provides findHighlight) {
            val citedMessage = citingMessageId?.let { id -> state.messages.find { it.id == id && it.role == "assistant" && !it.streaming } }
            if (citedMessage != null && citeEnvironment != null && citeThread != null) {
                CiteSheet(remember(citedMessage.text, fileDownloadUi.imageLoader != null) { renderedAssistantText(blankCodexQuestionFences(citedMessage.text), fileDownloadUi.imageLoader != null) }, { citingMessageId = null }) { selector, comment ->
                    val citation = AssistantCitation(citeEnvironment, citeThread, citedMessage.id, selector.text, selector.start.toLong(), selector.end.toLong(), selector.prefix, selector.suffix, comment)
                    when (val added = addCitation(text, citation, ComposerDraftStore.MAX_TEXT)) {
                        is CitationAdded.Text -> { if (!added.duplicate) editText(added.text); citingMessageId = null; null }
                        is CitationAdded.Refused -> added.reason
                    }
                }
            }
            Column(Modifier.fillMaxSize()) {
                ConversationHeader(
                    title = if (draft != null) "New thread" else thread?.title?.ifBlank { "Untitled conversation" } ?: "Conversation",
                    projectTitle = project?.title, branch = thread?.branch?.takeIf { it.isNotBlank() },
                    workLabel = workLabel.takeIf { state.activeRunId != null }, onBack = onBack, actions = actions, subtitle = subtitle,
                    // Side chats and forks keep a plain subtitle: only a subagent's runs on a model of its own.
                    subtitleDriver = thread?.takeIf { it.relationshipToParent == "subagent" && !it.sideChat }?.let { threadProviderDriver(it, state.providers) }, otherNeedsYou = otherNeedsYou, navigationIcon = navigationIcon, compact = compactHeight)
                HorizontalDivider(color = c.line)
                ConversationFindBar(find, findReveal) { threadFindStart(shown, list.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key }) }
                if (threadError != null && entries.isNotEmpty()) ThreadRetryBanner(threadError, "thread-error", onRetryThread)
                CompositionLocalProvider(LocalUriHandler provides timelineUriHandler) { Box(Modifier.weight(1f)) {
                    // Wide: the list spans the pane (scrolling and the scrollbar work anywhere) and centres the reading column with its side padding.
                    val sidePadding = if (layout.wide) layout.contentPadding.dp else 16.dp
                    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = sidePadding, end = sidePadding, top = if (compactHeight) 8.dp else 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (threadError != null && entries.isEmpty()) item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 56.dp).testTag("thread-error"), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Couldn't load this conversation", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                                Text(threadError, Modifier.padding(top = 6.dp, bottom = 14.dp), style = TrefoilType.preview, color = c.muted, textAlign = TextAlign.Center)
                                OutlinedButton(onClick = onRetryThread) { Text("Retry") }
                            }
                        }
                        else if (state.busy && entries.isEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.s2) }
                        else if (conversationIsNew(state, entries, captain)) item {
                            Column(Modifier.fillMaxWidth().padding(vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                TrefoilMark(Modifier.size(40.dp))
                                Text(if (draft != null) "New thread in ${project?.title ?: "this project"}" else "Nothing here yet", Modifier.padding(top = 18.dp), style = MaterialTheme.typography.titleMedium)
                                Text(if (draft != null) "Your first message starts the thread." else "Send a message to get started.", Modifier.padding(top = 6.dp), style = TrefoilType.preview, color = c.muted)
                            }
                        }
                        val entryRow: @Composable (ConversationEntry) -> Unit = { entry ->
                            when (entry) {
                                is ConversationEntry.Message -> if (entry.message.role == "user" && isThreadMoveMessage(entry.message.id, entry.message.linkedSender)) ProseBlock { ThreadMovedDivider(entry.message.linkedSenderEnvironmentId?.let(handoff.machineNames::get)) }
                                    else MessageRow(entry.message, entry.stacked, showMetadata = entry.message.id in metadataIds || (canFork && entry.message.id == forkReply?.messageId), continuesSteer = entry.continuesSteer)
                                is ConversationEntry.Activities -> if (entry.activities.size == 1 && entry.activities[0].handoffRequest != null) ProseBlock { HandoffRequestCard(entry.activities[0].handoffRequest!!, if (readOnly) HandoffUi(machineNames = handoff.machineNames) else handoff) }
                                else if (entry.activities.size == 1 && entry.activities[0].isRequestCard) ProseBlock { RequestCard(entry.activities[0]) }
                                else ProseBlock {
                                    if (entry.isSubagentGroup) SubagentActivityRows(entry.activities, state.subagents, onOpenThread, onOpenAgents, state.models)
                                    else WorkGroup(entry.activities, live = workGroupIsLive(entry, folded.lastOrNull(), state.activeRunId, thread?.activityRunStatus), canLoadActivity = canLoadActivity, onLoadActivity = onLoadActivity)
                                }
                                is ConversationEntry.HtmlRender -> HtmlRenderRow(entry.activity)
                                is ConversationEntry.SentMessage -> SentMessageRow(entry.activity, showMetadata = entry.activity.id in metadataIds)
                                is ConversationEntry.Work -> ProseBlock { CompletedWork(entry, canLoadActivity, onLoadActivity, subagents = state.subagents, onOpenThread = onOpenThread, onOpenAgents = onOpenAgents, models = state.models) }
                            }
                        }
                        if (window.hasEarlier) item(key = LOAD_EARLIER_KEY) { ProseBlock { LoadEarlierTurnsRow(onLoadEarlier) } }
                        else if (historyRow != null) item(key = LOAD_HISTORY_KEY) { ProseBlock { LoadEarlierHistoryRow(historyRow, history.message, onRetryHistory) } }
                        // The active turn opens with its "Working for" header, right after the prompt that started it.
                        // The window always keeps the header's turn, so its index maps into the visible tail.
                        val headerAt = liveTurn.headerIndex?.minus(window.hiddenCount)?.coerceIn(0, shown.size)
                        items(if (headerAt == null) shown else shown.subList(0, headerAt), key = { it.key }, contentType = ::timelineContentType) { entryRow(it) }
                        if (headerAt != null) {
                            val headerKey = state.activeRunId?.let(::workingHeaderKey)?.takeIf { key -> entries.none { it.key == key } } ?: "working-header"
                            item(key = headerKey) { ProseBlock { WorkingTurnHeader(turnStartedAt) } }
                            items(shown.subList(headerAt, shown.size), key = { it.key }, contentType = ::timelineContentType) { entryRow(it) }
                        }
                        items(liveTurn.orphanSubagents, key = { "subagent:${it.id}" }) { ProseBlock { SubagentTimelineRow(it, onOpenThread, onOpenAgents, state.models) } }
                        liveTurn.thinkingLabel?.let { label -> item(key = "thinking") { ProseBlock { ThinkingRow(label, liveTurn.working) } } }
                        backgroundWork?.let { work -> item(key = "background-work") { ProseBlock { BackgroundWorkRow(work, onOpenThread, onOpenAgents, live = state.canRead && state.connection == ConnectionStatus.Connected) } } }
                        items(state.requests, key = { "request:${it.id}" }) { ProseBlock {
                            if (readOnly) ReadOnlyRequestNotice(it)
                            else RequestCard(it, canAnswer(it.id), answerDraft(it.id), { change -> updateAnswerDraft(it.id, change) }, { submitAnswer(it) }, answering = it.id == answerRequest?.id, respond = respond)
                        } }
                        item(key = "bottom") { Spacer(Modifier.height(1.dp)) }
                    }
                    if (!nearBottom) Surface(onClick = { following = true; scope.launch { list.animateScrollToItem(list.layoutInfo.totalItemsCount - 1) } },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).focusRing(RoundedCornerShape(16.dp)).handPointer(), shape = RoundedCornerShape(16.dp), color = c.s2, contentColor = c.text, border = BorderStroke(1.dp, c.line), shadowElevation = 2.dp) {
                        Row(Modifier.height(32.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(TfIcons.ChevronDown, null, Modifier.size(16.dp)); Text("Latest", style = TrefoilType.meta.copy(color = c.text))
                        }
                    }
                } }
                // The composer owns its bottom insets: it rides above the keyboard, or above the navigation bar when closed.
                Column(Modifier.windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))) {
                    mcpSignIn.sheet?.let { McpSignInSheet(it, mcpSignIn) }
                    if (readOnlyNotice != null) {
                        val agent = if (readOnlySubagent && thread != null) threadShortModelLine(thread, state.models)
                            ?.let { InspectorBarAgent(it, threadProviderDriver(thread, state.providers), threadStatusLabel(thread, clock)) } else null
                        ReadOnlyInspectorBar(readOnlyNotice, agent); return@Column
                    }
                    handoff.sheetThreadId?.takeIf { !readOnly && draft == null && it == state.selectedThreadId }?.let { ContinueElsewhereSheet(it, handoff) }
                    if (selectedHandoff != null && state.selectedThreadId != null) { ThreadHandoffBar(selectedHandoff, state.selectedThreadId!!, handoff); if (selectedHandoff.closesComposer) return@Column }
                    else if (draft == null) handoff.adoption?.takeIf { it.threadId == state.selectedThreadId }?.let { AdoptThreadBar(it, handoff) }
                    if (!readOnly && draft == null) {
                        workspace.sheet?.takeIf { it.environmentId == state.environment?.id && it.threadId == state.selectedThreadId }?.let { ThreadWorkspaceSheet(state, it, workspace) }
                        workspace.missing?.takeIf { it.environmentId == state.environment?.id && it.threadId == state.selectedThreadId }?.let { ReadingDock(phoneHorizontal = 12.dp, top = 4.dp) { MissingWorkspaceCard(it, workspace) } }
                    }
                    QuickReplies(state.requests, { canAnswer(it.id) }, ::chooseQuickReply)
                    val providerSubagent = thread != null && thread.isProviderNativeSubagentThread()
                    if (!providerSubagent && onOpenThread != null && sideChats.isNotEmpty()) ReadingDock(phoneHorizontal = 12.dp, top = 4.dp) { SideChatsRow(sideChats, onOpenThread, onDelete = deleteSideChat) }
                    if (providerSubagent) ReadOnlySubagentBar(thread!!, clock, state.models, state.providers, onOpenParent)
                    else if (answerRequest != null) {
                        val answerDraftNow = answerDraft(answerRequest.id)
                        val question = answerDraftNow.activeQuestion(answerRequest)!!
                        ConversationComposer(composerState, null, answerDraftNow.composerText(answerRequest),
                            { typed -> updateAnswerDraft(answerRequest.id) { it.withCustom(question, typed) } }, answeringNow(answerRequest.id), stopPending,
                            onSetRuntimeMode, onSetModel, onSetModelOption, onSetModelFavorite, onSetEnvMode = onSetEnvMode, stop = onComposerStop, onSend = {}, canWriteNow = rawState.canWrite,
                            onCancelQueued = onCancelQueued, onSteerQueued = onSteerQueued, onReorderQueued = onReorderQueued, onResumeQueue = onResumeQueue,
                            sideNotice = ANSWER_DRAFT_FULL_NOTICE.takeIf { displacedAnswers.isNotEmpty() && composerDrafts.loaded },
                            answerMode = AnswerComposerMode(answerPlaceholder(question), answerButtonLabel(answerRequest, answerDraftNow),
                                fieldEnabled = canAnswer(answerRequest.id) && question.acceptsCustom, canAdvance = canAnswer(answerRequest.id) && answerDraftNow.resolves(question),
                                onAdvance = { advanceAnswer(answerRequest) }), latestState = latestStateProvider)
                    }
                    else ConversationComposer(composerState, draft, text, onComposerText, submitted != null, stopPending, onSetRuntimeMode, onSetModel, onSetModelOption, onSetModelFavorite, onSetEnvMode = onSetEnvMode,
                        stop = onComposerStop, onSend = onComposerSend, canWriteNow = rawState.canWrite, queueBusy = stopKey(state.environment?.id, state.selectedThreadId) in queueOperationKeys, onCancelQueued = onCancelQueued, onSteerQueued = onSteerQueued, onReorderQueued = onReorderQueued, onResumeQueue = onResumeQueue, promptSuggestions = promptSuggestions, commands = commands,
                        sideInFlight = sideChat.inFlight, sideNotice = sideNotice, onStartSideChat = onComposerSideChat, forkAvailable = canFork, forkBusy = forkBusy, resumeInFlight = resumeInFlight, onFork = onComposerFork, sendHeldNotice = WORKSPACE_MISSING_SEND_NOTICE.takeIf { workspaceHold } ?: attachmentHold,
                        latestState = latestStateProvider, fillSecretCard = onFillSecretCard)
                }
            }
        }
    }
}

/** Standalone timeline row for an agent HTML render; the wrapper owns the row's test tag. */
@Composable
internal fun HtmlRenderRow(activity: ToolActivity) {
    val reference = activity.htmlRender ?: return
    Box(Modifier.fillMaxWidth().testTag("html-render:${activity.id}")) { HtmlRenderCard(reference, Modifier.fillMaxWidth()) }
}

@Composable
private fun ConversationHeader(title: String, projectTitle: String?, branch: String?, workLabel: String?, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit, subtitle: String? = null, otherNeedsYou: Int = 0, navigationIcon: (@Composable () -> Unit)? = null, compact: Boolean = false, subtitleDriver: String? = null) {
    val c = Tf.colors
    val leading = onBack != null || navigationIcon != null
    // Wide pane: a 64dp header like the thread list's, and a 48dp Back target (its start inset shrinks so the glyph and the title stay put).
    val wide = LocalConversationLayout.current.wide
    val backSize = if (wide) 48.dp else 44.dp
    HeaderLayout(
        Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else if (wide) 64.dp else 68.dp)
            .padding(start = if (leading) (if (wide && navigationIcon == null) 2.dp else 4.dp) else 16.dp, end = 4.dp, top = if (compact) 0.dp else if (wide) 4.dp else 6.dp, bottom = if (compact) 0.dp else if (wide) 4.dp else 6.dp),
        navigation = {
            if (navigationIcon != null) navigationIcon()
            else if (onBack != null) TfTooltip(backDescription(otherNeedsYou)) {
                IconButton(onClick = onBack, modifier = Modifier.size(backSize).focusRing().handPointer()) {
                    BadgedBox(badge = {
                        if (otherNeedsYou > 0) Badge(Modifier.clearAndSetSemantics {}, containerColor = c.amber, contentColor = c.onAccent) { Text(if (otherNeedsYou > 9) "9+" else otherNeedsYou.toString()) }
                    }) { Icon(TfIcons.Back, backDescription(otherNeedsYou), Modifier.size(22.dp)) }
                }
            }
        },
        title = {
            Column(Modifier.fillMaxWidth().padding(start = if (leading) 2.dp else 0.dp), verticalArrangement = Arrangement.Center) {
                if (compact) {
                    // One line: the title, then the (capped) project name and work status; the title takes whatever they leave.
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(title, Modifier.weight(1f, fill = false), style = TrefoilType.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (projectTitle != null) Text(projectTitle, Modifier.widthIn(max = 120.dp), style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (workLabel != null) {
                            WorkingSpinner(size = 14.dp)
                            Text(workLabel, style = TrefoilType.meta, color = c.blue, maxLines = 1)
                        }
                    }
                } else {
                    Text(title, style = TrefoilType.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (subtitleDriver != null) ProviderMark(subtitleDriver, null, Modifier.size(13.dp))
                        Text(subtitle, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (projectTitle != null || workLabel != null) Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (projectTitle != null) {
                            ProjectTile(projectTitle, size = 20.dp)
                            Text(projectTitle, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (branch != null) BranchLabel(branch, Modifier.weight(1f, fill = false))
                        }
                        if (workLabel != null) {
                            WorkingSpinner(size = 14.dp)
                            Text(workLabel, style = TrefoilType.meta, color = c.blue, maxLines = 1)
                        }
                    }
                }
            }
        },
        actions = { Row(verticalAlignment = Alignment.CenterVertically) { actions() } },
    )
}

/** Narrowest the header title may be squeezed to by trailing actions before the actions give way instead. */
private val HeaderTitleMinWidth = 160.dp

/**
 * Navigation icon, title, trailing actions. The title fills what the others leave, but the actions can never take more than the
 * width that keeps [HeaderTitleMinWidth] for it (the actions clip first), so a crowded header never shrinks the title to nothing.
 */
@Composable
private fun HeaderLayout(modifier: Modifier, navigation: @Composable () -> Unit, title: @Composable () -> Unit, actions: @Composable () -> Unit) {
    Layout(content = { Box { navigation() }; Box { title() }; Box { actions() } }, modifier = modifier) { measurables, constraints ->
        val loose = Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight)
        val nav = measurables[0].measure(loose)
        val titleReserve = minOf(HeaderTitleMinWidth.roundToPx(), (constraints.maxWidth - nav.width).coerceAtLeast(0))
        val trailing = measurables[2].measure(Constraints(maxWidth = (constraints.maxWidth - nav.width - titleReserve).coerceAtLeast(0), maxHeight = constraints.maxHeight))
        val titleWidth = (constraints.maxWidth - nav.width - trailing.width).coerceAtLeast(0)
        val titlePlaceable = measurables[1].measure(Constraints(minWidth = titleWidth, maxWidth = titleWidth, maxHeight = constraints.maxHeight))
        val height = maxOf(nav.height, titlePlaceable.height, trailing.height).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(constraints.maxWidth, height) {
            // Same rounding as Row(verticalAlignment = CenterVertically), so the phone header stays pixel-identical.
            val centre = Alignment.CenterVertically
            nav.placeRelative(0, centre.align(nav.height, height))
            titlePlaceable.placeRelative(nav.width, centre.align(titlePlaceable.height, height))
            trailing.placeRelative(constraints.maxWidth - trailing.width, centre.align(trailing.height, height))
        }
    }
}

@Composable
internal fun ConversationComposer(
    state: ClientState, draft: ThreadDraft?, fullText: String, onFullText: (String) -> Unit, waiting: Boolean, stopPending: Boolean,
    onSetRuntimeMode: (RuntimeMode) -> Unit, onSetModel: (ModelOption) -> Unit, onSetModelOption: (String, Any) -> Unit, onSetModelFavorite: (ModelKey, Boolean) -> Unit = { _, _ -> }, onSetEnvMode: (ThreadEnvMode) -> Unit = {},
    stop: () -> Unit, onSend: (FollowUpMode?) -> Unit, canWriteNow: Boolean = state.canWrite, queueBusy: Boolean = false,
    onCancelQueued: (String) -> Unit, onSteerQueued: (String) -> Unit, onReorderQueued: (String, String?) -> Unit = { _, _ -> }, onResumeQueue: (ThreadTarget, String?) -> Unit,
    promptSuggestions: PromptSuggestionUi = PromptSuggestionUi(),
    /** `/side`: a start is in flight; the last failure to show; and how to start one with the question the composer holds. */
    sideInFlight: Boolean = false, sideNotice: String? = null, onStartSideChat: (String) -> Unit = {},
    /** `/fork`: whether the thread can be forked, whether another fork or a Resume must end first, and how to start one (false when it did not start). */
    forkAvailable: Boolean = false, forkBusy: Boolean = false, onFork: () -> Boolean = { false },
    /** A Resume of this thread is in flight: sends wait for it, the text stays. */
    resumeInFlight: Boolean = false,
    /** Non-null holds every send (the primary button except Stop, steering and "Send now" of queued messages) and says why. */
    sendHeldNotice: String? = null,
    /** Non-null while a pending request's question is answered here: the field edits that answer and the button steps through the questions. */
    answerMode: AnswerComposerMode? = null,
    /** The provider commands and skills offered by `/` and `$` completion; see [ComposerCommandMenu]. */
    commands: ComposerCommandsUi = ComposerCommandsUi(),
    /**
     * The full, latest state, read only when needed (dictation hints read the transcript). [state] may be a narrow view
     * (see [composerView]) that leaves the transcript out, so streaming deltas do not recompose the composer.
     */
    latestState: () -> ClientState = { state },
    /** Puts a lone pasted key into an open secret card of the conversation; false when it shows none. */
    fillSecretCard: (String) -> Boolean = { false },
) {
    LocalRecompositionProbe.current?.invoke("ConversationComposer")
    val c = Tf.colors
    val compactHeight = LocalCompactHeight.current
    val layout = LocalConversationLayout.current
    val noticeStyle = TrefoilType.meta.copy(fontSize = 12.sp, color = c.muted)
    // The draft holds the user's words and the quotes of assistant responses in one string (so it persists and sends as it is);
    // the field edits the words, the chips show the quotes. A quote alone is a message.
    // Thread references (side chats named in the draft) sit between the quotes and the words, see [splitComposerText].
    // An answer is plain text: no quotes or thread references are parsed out of it.
    val split = remember(fullText, answerMode != null) { if (answerMode != null) ComposerParts(fullText, emptyList(), emptyList()) else splitComposerText(fullText) }
    val text = split.words
    val onText: (String) -> Unit = { if (answerMode != null) onFullText(it) else onFullText(joinComposerText(it, split.citations, split.references)) }
    var openCitation by remember { mutableStateOf<AssistantCitation?>(null) }
    // `/side <question>` starts a side chat instead of sending a message: its own Send, never a steer or a queue.
    val sideQuestion = if (answerMode != null) null else sideChatQuestion(fullText, state, draft != null)
    val resolved = if (sideQuestion != null) ComposerButton(ComposerPrimary.Send, state.canWrite && sideQuestion.isNotBlank() && !sideInFlight && !waiting)
        else resolveComposerButton(state, draft != null, fullText, waiting, stopPending)
    // Keys pasted here wait outside the draft until the user chooses; only a thread's message takes them (T3), never a new thread or an answer.
    val pastedKeys = if (draft != null || answerMode != null) PastedKeysUi() else LocalPastedKeys.current
    val keyOffer = pastedKeys.offer
    // `/fork` as the whole message forks the thread instead of sending; with attachments it is an ordinary message.
    val composerAttachments = LocalComposerAttachments.current
    val hasAttachments = composerAttachments.of(state.environment?.id?.let { environment -> state.selectedThreadId?.let { ComposerDraftKey.Reply(environment, it) } }).isNotEmpty()
    val forkTyped = draft == null && answerMode == null && keyOffer == null && !hasAttachments && isForkCommand(fullText)
    val button = when {
        forkTyped -> ComposerButton(ComposerPrimary.Send, state.canWrite && !forkBusy && !waiting)
        sendHeldNotice != null || keyOffer != null -> heldComposerButton(resolved, state, stopPending)
        else -> resumeComposerButton(resolved, state, draft != null, fullText.isBlank() && !hasAttachments, waiting, queueBusy || !canWriteNow)
            ?: if (resumeInFlight) heldComposerButton(resolved, state, stopPending) else resolved
    }
    val resume: () -> Unit = {
        val environmentId = state.environment?.id
        val threadId = state.selectedThreadId
        if (environmentId != null && threadId != null) onResumeQueue(ThreadTarget(environmentId, threadId), state.runResume?.runId)
    }
    val send: (FollowUpMode?) -> Unit = { mode -> if (answerMode != null) answerMode.onAdvance() else if (forkTyped) { if (onFork()) onFullText("") } else if (sideQuestion != null) onStartSideChat(sideQuestion) else onSend(mode) }
    val canSendKey = if (answerMode != null) answerMode.canAdvance else button.enabled && button.action != ComposerPrimary.Stop && button.action != ComposerPrimary.Resume
    // The field edits a TextFieldValue (selection, IME composition) that follows the caller's text: a change made elsewhere
    // (a settled send clears it, a restored draft fills it) replaces the value and puts the cursor at the end.
    // Only the caret is saved, never the text (that is the caller's draft), so a rotation or fold keeps the cursor where it was.
    var caretStart by rememberSaveable { mutableIntStateOf(text.length) }
    var caretEnd by rememberSaveable { mutableIntStateOf(text.length) }
    var edit by remember { mutableStateOf(TextFieldValue(text, TextRange(caretStart.coerceIn(0, text.length), caretEnd.coerceIn(0, text.length)))) }
    val value = if (edit.text == text) edit else TextFieldValue(text, TextRange(text.length))
    fun edited(next: TextFieldValue) { edit = next; caretStart = next.selection.start; caretEnd = next.selection.end; if (next.text != text) onText(next.text) }
    /** The field's own edits. A pasted key never gets past here into the draft: it fills a pending request, or waits in an offer. */
    fun typed(next: TextFieldValue) {
        if (keyOffer != null) return
        val paste = if (state.selectedThreadId == null || draft != null || answerMode != null) null else pastedSecretsInEdit(value.text, next.text)
        if (paste == null) return edited(next)
        if (paste.text.isEmpty() && paste.secrets.size == 1 && fillSecretCard(paste.secrets.single().value)) return
        if (!pastedKeys.canStore) return edited(next)
        val before = next.text.substring(0, paste.start)
        val after = next.text.substring(paste.end)
        pastedKeys.onOffer(PastedKeyOffer(before, paste.text, next.text.substring(paste.start, paste.end), paste.secrets, after = after))
        val words = before + paste.text + after
        val same = words == text
        edited(TextFieldValue(words, TextRange(before.length + paste.text.length)))
        if (same) onText(words) // an edit all the same: a draft loading late, or a send settling, must not replace the words the keys belong to
    }
    fun replaceWith(result: Pair<String, Int>) = edited(TextFieldValue(result.first, TextRange(result.second)))
    LaunchedEffect(keyOffer) {
        if (keyOffer?.status == PastedKeyStatus.Saved && pastedKeys.onTake(keyOffer)) replaceWith(keyOffer.withReferences(value.text))
    }
    // Voice dictation: this composer's draft key is its target; a transcript lands at the selection (replacing it). See VoiceDictationUi.kt.
    val dictationKey = state.environment?.id?.let { environment ->
        if (draft != null) ComposerDraftKey.NewThread(environment, draft.projectId) else state.selectedThreadId?.let { ComposerDraftKey.Reply(environment, it) }
    }
    val dictationTarget = dictationKey?.dictationTarget()
    fun insertDictation(transcript: String): Boolean {
        val (next, cursor) = insertTranscript(value.text, value.selection.min, value.selection.max, transcript)
        edited(TextFieldValue(next, TextRange(cursor)))
        return true
    }
    // Hardware keyboard: Enter sends exactly as the primary button would, Shift/Alt+Enter breaks the line. See composerEnterDecision.
    val enterKeys = Modifier.onPreviewKeyEvent { event ->
        val native = event.nativeKeyEvent
        val key = ComposerEnterKey(
            isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter, isDown = event.type == KeyEventType.KeyDown, repeatCount = native.repeatCount,
            shift = event.isShiftPressed, alt = event.isAltPressed, ctrl = event.isCtrlPressed, meta = event.isMetaPressed,
            hardware = isHardwareKeyboardEvent(native.deviceId, native.flags), composing = value.composition != null,
        )
        when (composerEnterDecision(key, canSend = canSendKey)) {
            ComposerEnterDecision.Ignore -> false
            ComposerEnterDecision.Swallow -> true
            // Ctrl+Shift+Enter while a turn runs sends the way the primary button does not (Steer <-> Queue); with no alternate it is the primary send.
            ComposerEnterDecision.Send -> { send((if (key.ctrl && key.shift && answerMode == null) alternateFollowUp(button, state.canSteer) else null) ?: button.action.followUp); true }
            ComposerEnterDecision.Newline -> {
                if (key.isDown) typed(value.withLineBreak())
                true
            }
        }
    }
    // Prompt suggestion: a ghost in the empty field's placeholder slot. Accepting writes it into the draft (never sends); see PromptSuggestionHint.kt.
    val candidate = if (answerMode != null || keyOffer != null) null else promptSuggestionCandidate(state, draft != null, fullText, waiting, canWriteNow, promptSuggestions.dismissed)
    val hint = rememberSettledPromptSuggestion(candidate, promptSuggestions.appearDelayMs)
    val ghostOn = hint.shown
    val reducedMotion = rememberAnimationsOff()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val haptics = LocalHapticFeedback.current
    // "/" commands and "$" skills complete from a list above the field. The trigger is read from the field's value (caret only, no
    // selection); Escape or Back hides the list for that trigger until it changes, and it goes away with the trigger. An answer takes none.
    val menuTarget = composerCatalogTarget(state, draft)
    val menu = rememberComposerMenu(value, answerMode == null && keyOffer == null, commands, state.environment?.id, menuTarget) { trigger ->
        composerMenuContext(trigger, split, state, draft, menuTarget?.instanceId, forkAvailable = forkAvailable && !forkBusy && !hasAttachments)
    }
    var modelPickerRequests by remember { mutableIntStateOf(0) }
    fun selectMenuItem(item: ComposerMenuItem) {
        val trigger = menu.trigger ?: return
        val selection = applyComposerMenuSelection(value.text, trigger, item)
        // The row is only offered while the picker can open; recheck so a state change since cannot eat the trigger for nothing.
        if (selection.openModelPicker && !composerModelPickerAvailable(state)) return
        if (selection.fork) {
            if (forkAvailable && !forkBusy && !hasAttachments && !waiting && onFork()) edited(composerSelectionValue(selection))
            return
        }
        edited(composerSelectionValue(selection))
        if (selection.openModelPicker) { keyboard?.hide(); modelPickerRequests++ } else focus.requestFocus()
    }
    var dragX by remember { mutableFloatStateOf(0f) }
    // 0 -> 1 while an accepted suggestion turns from ghost colour into the draft's colour.
    val solidify = remember { Animatable(1f) }
    fun acceptSuggestion() {
        val accepted = promptSuggestionToAccept(hint.display?.text.takeIf { ghostOn }, text) ?: return
        dragX = 0f
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        edit = TextFieldValue(accepted, TextRange(accepted.length)); caretStart = accepted.length; caretEnd = accepted.length
        onText(accepted)
        focus.requestFocus(); keyboard?.show()
        scope.launch { solidify.snapTo(0f); solidify.animateTo(1f, tween(if (reducedMotion) 0 else 180)) }
    }
    fun dismissSuggestion() {
        val suggestion = hint.display?.takeIf { ghostOn } ?: return
        dragX = 0f
        promptSuggestions.onDismiss(promptSuggestionKey(state.environment?.id, suggestion.runId))
    }
    // Hardware keyboard, field empty and hint showing: Tab accepts, Escape dismisses. Anything else (and Tab with no hint) is left alone.
    val suggestionKeys = Modifier.onPreviewKeyEvent { event ->
        if (!ghostOn || text.isNotEmpty() || event.type != KeyEventType.KeyDown) false
        else when {
            event.key == Key.Tab && !event.isShiftPressed && !event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed -> { acceptSuggestion(); true }
            event.key == Key.Escape -> { dismissSuggestion(); true }
            else -> false
        }
    }
    // Swipe right on the hint accepts, left dismisses. Taps and vertical moves are not consumed, so the field still focuses as usual.
    val swipeThreshold = with(LocalDensity.current) { PROMPT_SUGGESTION_SWIPE_DP.dp.toPx() }
    val suggestionSwipe = if (!ghostOn) Modifier else Modifier.pointerInput(Unit) {
        var total = 0f
        detectHorizontalDragGestures(
            onDragStart = { total = 0f },
            onDragEnd = {
                when (promptSuggestionSwipe(total, swipeThreshold)) {
                    PromptSuggestionSwipe.Accept -> acceptSuggestion()
                    PromptSuggestionSwipe.Dismiss -> dismissSuggestion()
                    PromptSuggestionSwipe.None -> scope.launch { animate(dragX, 0f) { v, _ -> dragX = v } }
                }
            },
            onDragCancel = { scope.launch { animate(dragX, 0f) { v, _ -> dragX = v } } },
        ) { change, amount ->
            change.consume()
            total += amount
            dragX = total.coerceIn(-swipeThreshold * 1.5f, swipeThreshold * 1.5f)
        }
    }
    val fieldIndent by animateDpAsState(if (ghostOn) PromptSuggestionIndent else 0.dp, tween(if (reducedMotion) 0 else 180), label = "suggestion-indent")
    val fieldColor = lerp(c.muted, c.text, solidify.value)
    val placeholderAlpha by animateFloatAsState(if (ghostOn) 0f else 1f, tween(if (reducedMotion) 0 else if (ghostOn) 220 else 120), label = "placeholder-alpha")
    openCitation?.takeIf { it in split.citations }?.let { citation ->
        CitationEditDialog(citation, { openCitation = null },
            onSave = { updated ->
                // A comment that does not fit leaves the text unchanged; keep the dialog open rather than drop the edit.
                val next = replaceCitation(fullText, citation, updated, ComposerDraftStore.MAX_TEXT)
                if (next != fullText || updated == citation) { openCitation = null; onFullText(next) }
            },
            onRemove = { openCitation = null; onFullText(removeCitation(fullText, citation)) })
    }
    ReadingDock(phoneHorizontal = 12.dp, top = if (compactHeight) 2.dp else 4.dp, bottom = if (compactHeight) 8.dp else 16.dp) {
        // A thread the server could not read says why above the rows; reconnecting is not what it needs.
        if (!state.canWrite && state.threadError == null) Text("Read only · reconnect to continue", Modifier.padding(start = 6.dp, bottom = 6.dp), style = noticeStyle)
        if (waiting) Text("Waiting for server confirmation…", Modifier.padding(start = 6.dp, bottom = 6.dp), style = noticeStyle)
        if (sendHeldNotice != null && state.canWrite) Text(sendHeldNotice, Modifier.padding(start = 6.dp, bottom = 6.dp).testTag("send-held-notice"), style = noticeStyle.copy(color = c.amber))
        if (sideNotice != null) Text(sideNotice, Modifier.padding(start = 6.dp, bottom = 6.dp).testTag("side-chat-notice"), style = noticeStyle.copy(color = c.red))
        else if (sideQuestion != null) Text(stringResource(if (sideInFlight) R.string.side_chat_starting else R.string.side_chat_hint), Modifier.padding(start = 6.dp, bottom = 6.dp).testTag("side-chat-hint"), style = noticeStyle)
        if (draft == null && answerMode == null && (state.queuedMessages.isNotEmpty() || state.queueHeld)) QueuedMessagesStrip(state, canWriteNow && !queueBusy, onCancelQueued, onSteerQueued, resume, onReorder = onReorderQueued, canSendNow = canWriteNow && !queueBusy && sendHeldNotice == null,
            canResume = canWriteNow && !queueBusy && sendHeldNotice == null && keyOffer == null && !waiting)
        val skillRestart = LocalQueuedSkillRestart.current
        skillRestart.restart?.takeIf { draft == null && it.environmentId == state.environment?.id && it.threadId == state.selectedThreadId }?.let { offer ->
            TfAdaptiveSheet(onDismiss = skillRestart.onDismiss, dialogMaxWidth = 420.dp) {
                QueuedSkillRestartContent(canWriteNow && !queueBusy && sendHeldNotice == null && state.queuedMessages.any { it.runId == offer.runId },
                    skillRestart.onConfirm, skillRestart.onDismiss)
            }
        }
        if (keyOffer != null) PastedKeyCard(keyOffer, pastedKeys, onSave = pastedKeys.onSave,
            onKeepText = { if (pastedKeys.onTake(keyOffer)) replaceWith(keyOffer.pastedAsText(value.text)) }, onRemove = { pastedKeys.onTake(keyOffer) }, Modifier.padding(bottom = 8.dp))
        ComposerMenuPopover(menu, ::selectMenuItem, Modifier.padding(bottom = 6.dp))
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = c.s1, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
            Column {
                if (split.citations.isNotEmpty()) CitationChips(split.citations, { openCitation = it }, { onFullText(removeCitation(fullText, it)) })
                if (split.references.isNotEmpty()) ThreadReferenceChips(split.references, { onFullText(removeThreadReference(fullText, it.contextId)) })
                if (answerMode == null) {
                    val attachments = LocalComposerAttachments.current
                    ComposerAttachmentChips(attachments.of(dictationKey), { id -> dictationKey?.let { attachments.onRemove(it, id) } }, { id -> dictationKey?.let { attachments.onRetry(it, id) } })
                }
                // Past 6 lines (2 on a short window) the text scrolls inside the field: a drag scrolls it, and the caret or a dragged
                // selection handle stays in view. The legacy field's own maxLines scrolling ignores drags; see MultilineFieldScroll.
                val fieldTop = if (compactHeight) 10.dp else 14.dp
                val fieldScroll = rememberMultilineFieldScroll(value, if (compactHeight) 2 else 6, MaterialTheme.typography.bodyLarge, verticalPadding = fieldTop + 2.dp)
                BasicTextField(
                    value = value, onValueChange = ::typed, enabled = answerMode?.fieldEnabled ?: true, readOnly = keyOffer != null,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = fieldColor), cursorBrush = SolidColor(c.accent), onTextLayout = fieldScroll.onTextLayout,
                    modifier = menu.keys.then(suggestionKeys).then(enterKeys).then(suggestionSwipe).focusRequester(focus)
                        // The size animation is only for the hint wrapping onto a second line; typed text must grow the field as before.
                        // It clips, so it wraps the field's padding, which has the room the 28dp accept pill overflows a line into.
                        .then(if (text.isEmpty() && !reducedMotion) Modifier.animateContentSize(tween(180)) else Modifier)
                        // The scrolling viewport wraps the padding too, so the suggestion's dismiss button above the text is not clipped;
                        // scrolled text shows through the top padding.
                        .fillMaxWidth().then(fieldScroll.modifier).padding(start = 16.dp, end = 16.dp, top = fieldTop, bottom = 2.dp),
                    decorationBox = { inner ->
                        Box {
                            if (text.isEmpty()) Text(answerMode?.placeholder ?: composerPlaceholder(state, draft != null), Modifier.graphicsLayer { alpha = placeholderAlpha }.then(if (ghostOn) Modifier.clearAndSetSemantics {} else Modifier),
                                style = MaterialTheme.typography.bodyLarge, color = c.muted)
                            PromptSuggestionPresence(ghostOn, reducedMotion) {
                                hint.display?.let { PromptSuggestionGhost(it, promptSuggestionMaxLines(compactHeight), ::acceptSuggestion, ::dismissSuggestion, offset = { dragX }) }
                            }
                            Box(Modifier.padding(start = fieldIndent).then(fieldScroll.textModifier)) { inner() }
                        }
                    },
                )
                // Wide pane: the 48dp button and pill targets are paid for out of this row's own top and bottom padding, so the composer keeps its height.
                val actionRowPadding = Modifier.padding(start = 10.dp, end = 6.dp, top = if (layout.wide) 2.dp else 4.dp, bottom = if (layout.wide) 4.dp else 6.dp)
                // While this composer dictates, the recording, transcribing or failed bar takes the action row's place at the same height.
                // Answer mode never takes a transcript: one started for the message lands in the message draft, not in the answer.
                // The same while pasted keys wait: the transcript is added to the end of the stored draft, which the field then shows.
                DictationActionRow(dictationTarget, ::insertDictation, actionRowPadding, editable = answerMode == null && keyOffer == null) {
                    Row(Modifier.fillMaxWidth().then(actionRowPadding), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ComposerPickers(state, draft, onSetRuntimeMode, onSetModel, onSetModelOption, onSetModelFavorite, onSetEnvMode, Modifier.weight(1f), openModelRequest = modelPickerRequests)
                        // Wide: the two follow-up deliveries are visible next to the button instead of behind its long press.
                        if (answerMode != null) AnswerComposerButton(answerMode)
                        else {
                            if (layout.wide && button.offersAlternate && fullText.isNotBlank()) FollowUpChoice(button.action, state.canSteer, button.enabled, send)
                            if (sideQuestion == null) AttachButton(dictationKey)
                            DictationMicButton(dictationTarget, enabled = keyOffer == null,
                                hints = { dictationHintInput(latestState(), dictationKey!!, value.text.substring(0, value.selection.min.coerceIn(0, value.text.length))) })
                            PrimaryComposerButton(button, state.canSteer, stop, send, resume)
                        }
                    }
                }
            }
        }
    }
}

/**
 * `Steer | Queue` for wide layouts while a turn runs and the field has text: each segment sends that delivery, built on the same
 * [onSend] the primary button and its long-press menu use. [selected] is what the primary button does; Steer is left out when the
 * agent cannot be steered right now (then only Queue remains). Every segment is a 48dp touch target around a 32dp pill.
 */
@Composable
private fun FollowUpChoice(selected: ComposerPrimary, canSteer: Boolean, enabled: Boolean, onSend: (FollowUpMode?) -> Unit) {
    Row(Modifier.testTag("follow-up-choice")) {
        if (canSteer) FollowUpSegment("Steer", TfIcons.Steer, selected == ComposerPrimary.Steer, enabled,
            RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)) { onSend(FollowUpMode.Steer) }
        FollowUpSegment("Queue", TfIcons.Queue, selected == ComposerPrimary.Queue || !canSteer, enabled,
            if (canSteer) RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp) else RoundedCornerShape(16.dp)) { onSend(FollowUpMode.Queue) }
    }
}

@Composable
private fun FollowUpSegment(label: String, icon: ImageVector, selected: Boolean, enabled: Boolean, shape: Shape, onClick: () -> Unit) {
    val c = Tf.colors
    Box(Modifier.minimumInteractiveComponentSize().alpha(if (enabled) 1f else .4f).focusRing().handPointer(enabled).clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.height(32.dp).clip(shape).background(if (selected) c.text else c.s2).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(icon, null, Modifier.size(14.dp), tint = if (selected) c.bg else c.muted)
            Text(label, style = TrefoilType.meta, color = if (selected) c.bg else c.text, maxLines = 1)
        }
    }
}

/**
 * The composer while it answers a pending request's question: [placeholder] for the active question, [label] "Next" or
 * "Answer", [canAdvance] whether the active question resolves, [onAdvance] moves on or sends the whole answer.
 */
internal data class AnswerComposerMode(val placeholder: String, val label: String, val fieldEnabled: Boolean, val canAdvance: Boolean, val onAdvance: () -> Unit)

/** "Next" or "Answer": a labelled pill in the primary button's place, so the step is readable without an icon. */
@Composable
private fun AnswerComposerButton(mode: AnswerComposerMode) {
    val c = Tf.colors
    val shape = RoundedCornerShape(22.dp)
    Surface(onClick = mode.onAdvance, enabled = mode.canAdvance, shape = shape, color = c.accent, contentColor = c.onAccent,
        modifier = Modifier.height(if (LocalConversationLayout.current.wide) 48.dp else 44.dp).alpha(if (mode.canAdvance) 1f else .4f)
            .focusRing(shape).handPointer(mode.canAdvance).semantics { contentDescription = mode.label; role = Role.Button }.testTag("answer-composer-button")) {
        Box(Modifier.fillMaxHeight().padding(horizontal = 18.dp), contentAlignment = Alignment.Center) { Text(mode.label, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
    }
}

/** Stop, Send, Steer, Queue or Resume. While a follow-up can be sent, a long press offers both delivery modes. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PrimaryComposerButton(button: ComposerButton, canSteer: Boolean, stop: () -> Unit, onSend: (FollowUpMode?) -> Unit, resume: () -> Unit) {
    val c = Tf.colors
    var menu by remember { mutableStateOf(false) }
    var sendPressedAt by remember { mutableStateOf<Long?>(null) }
    val (icon, container, content) = when (button.action) {
        ComposerPrimary.Stop -> Triple(TfIcons.Stop, c.text, c.bg)
        ComposerPrimary.Steer -> Triple(TfIcons.Steer, c.accent, c.onAccent)
        ComposerPrimary.Queue -> Triple(TfIcons.Queue, c.accent, c.onAccent)
        ComposerPrimary.Send -> Triple(TfIcons.Send, c.accent, c.onAccent)
        ComposerPrimary.Resume -> Triple(TfIcons.Play, c.accent, c.onAccent)
    }
    // The menu only makes sense while a follow-up can be sent: close it when the run ends or writes stop.
    LaunchedEffect(button.offersAlternate, button.enabled) { if (!button.offersAlternate || !button.enabled) menu = false }
    Box {
        Surface(shape = CircleShape, color = container, contentColor = content,
            modifier = Modifier.size(if (LocalConversationLayout.current.wide) 48.dp else 44.dp).alpha(if (button.enabled) 1f else .4f)
                .semantics { contentDescription = button.action.description; role = Role.Button }
                .focusRing().handPointer().combinedClickable(
                    enabled = button.enabled,
                    onLongClickLabel = if (button.offersAlternate) "Choose steer or queue" else null,
                    onLongClick = if (button.offersAlternate) ({ menu = true }) else null,
                    onClick = {
                        val now = SystemClock.uptimeMillis()
                        if (button.action != ComposerPrimary.Stop) {
                            sendPressedAt = now
                            if (button.action == ComposerPrimary.Resume) resume() else onSend(button.action.followUp)
                        } else if (!stopPressRepeatsSend(sendPressedAt, now)) stop()
                    },
                )) {
            Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(22.dp)) }
        }
        DropdownMenu(menu && button.offersAlternate && button.enabled, { menu = false }) {
            DropdownMenuItem(text = { Column { Text("Steer message"); Text(if (canSteer) "Redirect the running turn now" else "Not supported by this agent right now", style = MaterialTheme.typography.labelSmall, color = c.muted) } },
                leadingIcon = { Icon(TfIcons.Steer, null, Modifier.size(18.dp), tint = c.muted) }, enabled = canSteer,
                onClick = { menu = false; onSend(FollowUpMode.Steer) })
            DropdownMenuItem(text = { Column { Text("Queue message"); Text("Send after the current turn finishes", style = MaterialTheme.typography.labelSmall, color = c.muted) } },
                leadingIcon = { Icon(TfIcons.Queue, null, Modifier.size(18.dp), tint = c.muted) },
                onClick = { menu = false; onSend(FollowUpMode.Queue) })
        }
    }
}

/** Most queued rows the strip shows at once; more scroll inside it, so the editor and its actions stay on screen. */
internal val QUEUE_STRIP_MAX_HEIGHT = 144.dp

/**
 * User messages waiting behind the running turn: send one now, remove it, or resume a held queue. A held queue shows its
 * "Queue paused" header with Resume even when no row is listed (held automatic wakes count as held but are not rows).
 * [canWrite] already folds in a queue command in flight; [canSendNow] also holds "Send now" (a missing workspace),
 * and [canResume] Resume (that, or a message being sent), which also waits until the thread is idle.
 */
@Composable
internal fun QueuedMessagesStrip(state: ClientState, canWrite: Boolean, onCancel: (String) -> Unit, onSteer: (String) -> Unit, onResume: () -> Unit, canSendNow: Boolean = canWrite, canResume: Boolean = canSendNow, onReorder: (String, String?) -> Unit = { _, _ -> }) {
    val c = Tf.colors
    Surface(Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("queued-strip"), shape = RoundedCornerShape(16.dp), color = c.s2, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
        Column(Modifier.padding(vertical = 4.dp)) {
            if (state.queueHeld) Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Queue paused", Modifier.weight(1f), style = TrefoilType.meta, color = c.amber)
                TextButton(onClick = onResume, enabled = canResume && state.canResumeThread) { Text("Resume") }
            }
            Column(Modifier.heightIn(max = QUEUE_STRIP_MAX_HEIGHT).verticalScroll(rememberScrollState())) {
                state.queuedMessages.forEachIndexed { index, queued ->
                    val moves = queuedRunMoves(state.queuedMessages, index)
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(TfIcons.Queue, null, Modifier.size(16.dp), tint = c.muted)
                        Text(pastedSecretReferencesToNames(assistantCitationsToPlainText(queued.text)), Modifier.weight(1f).padding(horizontal = 8.dp), style = TrefoilType.preview, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (moves != QueuedMoves.None) {
                            TfIconButton(TfIcons.ChevronUp, "Move queued message up", { moves.up?.let { onReorder(queued.runId, it.beforeRunId) } }, Modifier.size(32.dp), enabled = canWrite && moves.up != null, iconSize = 16.dp)
                            TfIconButton(TfIcons.ChevronDown, "Move queued message down", { moves.down?.let { onReorder(queued.runId, it.beforeRunId) } }, Modifier.size(32.dp), enabled = canWrite && moves.down != null, iconSize = 16.dp)
                        }
                        TextButton(onClick = { onSteer(queued.runId) }, enabled = canSendNow && queued.canSendNow) { Text("Send now") }
                        TfIconButton(TfIcons.Close, "Remove queued message", { onCancel(queued.runId) }, Modifier.size(40.dp), enabled = canWrite, iconSize = 18.dp)
                    }
                }
            }
        }
    }
}

/** Provider-native children cannot receive messages: model, status and a way back to the parent replace the composer. */
@Composable
internal fun ReadOnlySubagentBar(
    thread: ThreadSummary, now: Long, models: List<ModelOption> = emptyList(), providers: List<ProviderInstance> = emptyList(), onOpenParent: (() -> Unit)?,
) {
    // Stateless, so the phone path may keep exactly the old modifiers (the bar then sits directly under its parent's constraints).
    val modelLine = remember(thread, models) { threadShortModelLine(thread, models) }
    val driver = remember(thread, providers) { threadProviderDriver(thread, providers) }
    val status = threadStatusLabel(thread, now)
    if (LocalConversationLayout.current.wide) ReadingDock(top = 4.dp, bottom = 16.dp) { ReadOnlySubagentBarCard(modelLine, driver, status, onOpenParent, Modifier) }
    else ReadOnlySubagentBarCard(modelLine, driver, status, onOpenParent, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 16.dp, top = 4.dp))
}

@Composable
private fun ReadOnlySubagentBarCard(modelLine: String?, driver: String?, status: String, onOpenParent: (() -> Unit)?, modifier: Modifier) {
    val c = Tf.colors
    Surface(modifier.fillMaxWidth().testTag("readonly-subagent-bar"),
        shape = RoundedCornerShape(24.dp), color = c.s1, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
        // At a large font the button would squeeze the text to a few letters, so it takes its own full-width row.
        val stacked = LocalDensity.current.fontScale >= 1.3f
        Column(Modifier.padding(start = 16.dp, end = if (stacked) 16.dp else 8.dp, top = 10.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (modelLine != null) SubagentAvatar(driver.orEmpty(), tone = null, circle = 34.dp, mark = 18.dp)
                Column(Modifier.weight(1f)) {
                    Text(modelLine ?: "Runs on its own", style = MaterialTheme.typography.bodyMedium, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (modelLine != null) "$status \u00B7 Runs on its own" else status, style = TrefoilType.meta, color = c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (!stacked && onOpenParent != null) OutlinedButton(onClick = onOpenParent) { Text("Open parent") }
            }
            if (stacked && onOpenParent != null) OutlinedButton(onClick = onOpenParent, modifier = Modifier.fillMaxWidth()) { Text("Open parent") }
        }
    }
}

@Composable
private fun ComposerPickers(state: ClientState, draft: ThreadDraft?, onSetRuntimeMode: (RuntimeMode) -> Unit, onSetModel: (ModelOption) -> Unit, onSetModelOption: (String, Any) -> Unit, onSetModelFavorite: (ModelKey, Boolean) -> Unit, onSetEnvMode: (ThreadEnvMode) -> Unit, modifier: Modifier = Modifier,
    /** Each increase opens the model picker, as `/model` does, when the model pill itself could be opened. */
    openModelRequest: Int = 0,
) {
    LocalRecompositionProbe.current?.invoke("ComposerPickers")
    val c = Tf.colors
    var envOpen by remember { mutableStateOf(false) }
    val mode = if (draft != null) draft.runtimeMode else state.selectedRuntimeMode
    val model = if (draft != null) draft.model else state.selectedModel
    val enabled = state.canWrite && !state.busy
    var modeOpen by remember { mutableStateOf(false) }
    // An explicit key: the picker's saved state must not depend on where the composer sits in the (wide or narrow) layout tree.
    var modelOpen by rememberSaveable(key = "composer-model-open") { mutableStateOf(false) }
    // Ctrl+Shift+L opens the picker of the conversation on screen, under the model pill's own enabled rule (and not again while it is open).
    val modelPillEnabled = composerModelPickerAvailable(state)
    RegisterShortcut(ShortcutId.ModelPicker, enabled = !modelOpen && modelPillEnabled) { modelOpen = true }
    LaunchedEffect(openModelRequest) { if (openModelRequest > 0 && modelPillEnabled) modelOpen = true }
    // The pills are Material Surfaces with onClick: each already has a 48dp touch area around its 32dp look (see ConversationTargetsTest).
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.weight(1f, fill = false)) {
            val shown = catalogModel(model, state.models)
            val explicit = if (draft != null) draft.modelOptions else state.selectedModelOptions
            val loading = modelPickerLoading(state.models, state.connection)
            val pillLabel = modelPillLabel(shown, explicit, loading)
            val driver = modelDriver(shown, state.providers)
            val account = modelAccount(shown, state.providers)
            TfPill(pillLabel, { modelOpen = true }, enabled = loading || (enabled && state.models.isNotEmpty()),
                contentDescription = withAccountName(modelPillDescription(shown, explicit, loading), account), leading = { ModelPillIcon(driver, 16.dp, account) })
            if (modelOpen) ModelPickerSheet(
                models = pickerModels(state.models, model, state.selectedProviderLocked, draft != null), providers = state.providers,
                current = shown, explicit = explicit, enabled = enabled, dismiss = { modelOpen = false },
                onSetModel = onSetModel, onSetModelOption = onSetModelOption, threadSelection = draft == null,
                preferences = state.modelPreferences, canWriteSettings = state.canWriteSettings, onToggleFavorite = onSetModelFavorite,
                loading = loading,
            )
        }
        val effortShown = catalogModel(model, state.models)
        val effort = reasoningChoice(effortShown, if (draft != null) draft.modelOptions else state.selectedModelOptions, threadSelection = draft == null)
        val reasoning = effortShown?.reasoning
        if (reasoning != null && effort != null) {
            val choices = reasoning.selectableChoices
            TfIconPill(TfIcons.effort(effortBarCount(choices.indexOfFirst { it.id == effort.id }, choices.size)), { modelOpen = true },
                enabled = enabled && state.models.isNotEmpty(), contentDescription = "${reasoning.label.ifBlank { "Reasoning" }}: ${effort.label}")
        }
        Box {
            TfIconPill(mode?.icon ?: TfIcons.Shield, { modeOpen = true }, enabled = enabled, contentDescription = "Runtime mode: ${mode?.label ?: "not set"}")
            DropdownMenu(modeOpen, { modeOpen = false }) {
                allowedRuntimeModes(model).forEach { option ->
                    DropdownMenuItem(text = { Column { Text(option.label); Text(option.description, style = MaterialTheme.typography.labelSmall, color = c.muted) } },
                        leadingIcon = { Icon(option.icon, null, Modifier.size(18.dp), tint = c.muted) },
                        onClick = { modeOpen = false; onSetRuntimeMode(option) },
                        trailingIcon = { if (option == mode) Icon(TfIcons.Check, "Selected", Modifier.size(18.dp)) })
                }
            }
        }
        // Only an unlaunched draft chooses where the thread runs; a launched thread keeps its workspace, and without a project there is no choice.
        if (draft != null && !state.isScratchProject(draft.projectId)) Box {
            TfIconPill(draft.envMode.icon, { envOpen = true }, enabled = enabled, contentDescription = "Workspace: ${draft.envMode.label}")
            DropdownMenu(envOpen, { envOpen = false }) {
                ThreadEnvMode.entries.forEach { option ->
                    DropdownMenuItem(text = { Column { Text(option.label); Text(option.description, style = MaterialTheme.typography.labelSmall, color = c.muted) } },
                        leadingIcon = { Icon(option.icon, null, Modifier.size(18.dp), tint = c.muted) },
                        onClick = { envOpen = false; onSetEnvMode(option) },
                        trailingIcon = { if (option == draft.envMode) Icon(TfIcons.Check, "Selected", Modifier.size(18.dp)) })
                }
            }
        }
    }
}

/**
 * While an agent works, every server event briefly marks the thread stale until its refetch lands, so the raw
 * `canWrite` blinks. Keep thread controls enabled through gaps shorter than [STALE_GRACE_MS] while the
 * connection itself is healthy; the client waits for freshness if one is tapped mid-gap. Any real outage
 * (disconnected, shell not ready) disables them immediately.
 */
@Composable
internal fun rememberSteadyCanWrite(state: ClientState): Boolean {
    val live = state.canWrite
    val healthy = state.canLaunchThreads
    var held by remember(state.environment?.id, state.selectedThreadId) { mutableStateOf(live) }
    LaunchedEffect(live, healthy) {
        if (live) held = true
        else if (!healthy) held = false
        else { delay(STALE_GRACE_MS); held = false }
    }
    return live || (held && healthy)
}

private const val STALE_GRACE_MS = 1_500L


private const val LOAD_EARLIER_KEY = "load-earlier"
internal const val LOAD_HISTORY_KEY = "load-earlier-history"
/** Items besides entries, subagents and requests: progress/empty, load earlier, working header, thinking, background work, bottom. */
private const val TIMELINE_EXTRA_ITEMS = 6

/** T3's history control: a full-width secondary button at the top of the list, explicit tap only. */
@Composable
internal fun LoadEarlierTurnsRow(onClick: () -> Unit) {
    val c = Tf.colors
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(LOAD_EARLIER_KEY),
        border = BorderStroke(1.dp, c.line), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.muted)) {
        Icon(Icons.Default.KeyboardArrowUp, null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.load_earlier_turns), style = TrefoilType.meta.copy(color = c.muted))
    }
}

/**
 * The server-history row above the first loaded row. Idle is a button (it also loads by itself near the top), Loading is
 * a non-interactive spinner, Error shows the reason with Retry; an error is never retried automatically.
 */
@Composable
internal fun LoadEarlierHistoryRow(state: HistoryRowState, message: String?, onClick: () -> Unit) {
    val c = Tf.colors
    val loadingLabel = stringResource(R.string.load_earlier_history_loading)
    when (state) {
        HistoryRowState.Idle -> {
            val label = stringResource(R.string.load_earlier_history)
            OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(LOAD_HISTORY_KEY).semantics { contentDescription = label },
                border = BorderStroke(1.dp, c.line), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.muted)) {
                Icon(Icons.Default.KeyboardArrowUp, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, style = TrefoilType.meta.copy(color = c.muted))
            }
        }
        HistoryRowState.Loading -> Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(LOAD_HISTORY_KEY).semantics(mergeDescendants = true) { contentDescription = loadingLabel },
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            WorkingSpinner(size = 18.dp, color = c.muted)
            Spacer(Modifier.width(10.dp))
            Text(loadingLabel, style = TrefoilType.meta.copy(color = c.muted))
        }
        HistoryRowState.Error -> {
            val retry = stringResource(R.string.load_earlier_history_retry)
            val failed = message ?: stringResource(R.string.load_earlier_history_failed)
            Column(Modifier.fillMaxWidth().testTag(LOAD_HISTORY_KEY), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(failed, style = TrefoilType.meta.copy(color = c.muted), modifier = Modifier.padding(vertical = 4.dp))
                OutlinedButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = "$retry: $failed" },
                    border = BorderStroke(1.dp, c.line), colors = ButtonDefaults.outlinedButtonColors(contentColor = c.muted)) {
                    Text(retry, style = TrefoilType.meta.copy(color = c.muted))
                }
            }
        }
    }
}

/** Launching a thread needs the shell (projects, models), not a fresh projection of whichever thread is open. `canWrite` implies it. */
internal val ClientState.canLaunchThreads: Boolean get() = canWrite || (canWriteThreads && connection == ConnectionStatus.Connected)
/** A new thread has a model and somewhere to run: a listed project, or the scratch project the server can create. */
internal val ClientState.canStartNewThread: Boolean get() = canLaunchThreads && models.isNotEmpty() && (projects.isNotEmpty() || canOpenScratchProject)
