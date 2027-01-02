package com.tajchert.trefoil

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.addproject.AddProjectController
import com.tajchert.trefoil.ui.ComposerSubmission
import com.tajchert.trefoil.ui.SendOutcome
import com.tajchert.trefoil.ui.ForkCreated
import com.tajchert.trefoil.ui.ForkState
import com.tajchert.trefoil.ui.SideChatResult
import com.tajchert.trefoil.ui.SideChatState
import com.tajchert.trefoil.ui.QueueOperationGuard
import com.tajchert.trefoil.ui.StopGuard
import com.tajchert.trefoil.ui.decodeLimitOrder
import com.tajchert.trefoil.ui.encodeLimitOrder
import com.tajchert.trefoil.ui.diff.ChangesScrollMemory
import com.tajchert.trefoil.ui.pr.PullRequestCommentDrafts
import com.tajchert.trefoil.ui.pr.PullRequestSender
import com.tajchert.trefoil.ui.queueSignature
import com.tajchert.trefoil.core.session.ThreadWrite
import com.tajchert.trefoil.ui.SwipeActions
import com.tajchert.trefoil.ui.loadSwipeActions
import com.tajchert.trefoil.ui.saveSwipeActions
import com.tajchert.trefoil.ui.threadWriteReport
import com.tajchert.trefoil.ui.stopKey
import com.tajchert.trefoil.ui.setupRetryKey
import com.tajchert.trefoil.ui.stillApplies
import com.tajchert.trefoil.ui.ComposerCatalogTarget
import com.tajchert.trefoil.ui.composerCatalogTarget
import com.tajchert.trefoil.core.session.EnvironmentProbe
import com.tajchert.trefoil.core.session.EnvironmentTokenRenewer
import com.tajchert.trefoil.core.session.T3Client
import com.tajchert.trefoil.core.session.CachedShell
import com.tajchert.trefoil.core.session.ShellCacheStore
import com.tajchert.trefoil.core.session.ShellCacheTicket
import com.tajchert.trefoil.core.session.ShellCacheWriter
import com.tajchert.trefoil.core.session.ThreadDiskCache
import com.tajchert.trefoil.core.session.ThreadDiskStore
import com.tajchert.trefoil.core.session.withTokenOf
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftDiscard
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftStore
import com.tajchert.trefoil.core.session.IssueLinkNotice
import com.tajchert.trefoil.core.session.SavedThreadStatus
import com.tajchert.trefoil.core.session.ThreadDraftController
import com.tajchert.trefoil.core.session.UNCERTAIN_MESSAGE
import com.tajchert.trefoil.core.ssh.SshHostKeyException
import com.tajchert.trefoil.core.ssh.SshConnectionException
import com.tajchert.trefoil.core.ssh.SshTunnel
import com.tajchert.trefoil.core.ssh.SshTunnelConnector
import com.tajchert.trefoil.keepalive.ConnectionKeepAlive
import com.tajchert.trefoil.notifications.AgentAlertDriver
import com.tajchert.trefoil.notifications.AgentAlertNotifier
import com.tajchert.trefoil.notifications.OpenThreadRequest
import com.tajchert.trefoil.notifications.shellFresh
import com.tajchert.trefoil.security.DeviceDpopKey
import com.tajchert.trefoil.security.ComposerDraftFileStore
import com.tajchert.trefoil.security.EnvironmentStore
import com.tajchert.trefoil.security.EnvironmentWrites
import com.tajchert.trefoil.security.EnvironmentVault
import com.tajchert.trefoil.security.EncryptedShellCacheStore
import com.tajchert.trefoil.security.RecentSearchStore
import com.tajchert.trefoil.security.EncryptedThreadDiskStore
import com.tajchert.trefoil.widget.awaitSettled
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

private const val QUEUED_SEND_FAILED = "Could not send the queued message now. Check the queue before trying again."

internal const val BACKGROUND_CONNECTION_GRACE_MS = 60_000L
internal const val RETAINED_CONNECTION_FRESHNESS_MS = 20_000L
/** A resume re-reads the thread list only after at least this long in the background (not rotation or a quick switch). */
internal const val RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS = 30_000L
/**
 * This install's `server.reportClientActivity` id, T3 mobile's `mobile-<device id>`: a random id made once and kept in
 * plain preferences (it identifies no account and grants nothing).
 */
internal fun clientActivityId(application: Application): String {
    val prefs = application.getSharedPreferences("trefoil.ui", android.content.Context.MODE_PRIVATE)
    prefs.getString(CLIENT_ACTIVITY_ID_KEY, null)?.let { return it }
    return "mobile-${UUID.randomUUID()}".also { prefs.edit().putString(CLIENT_ACTIVITY_ID_KEY, it).apply() }
}
private const val CLIENT_ACTIVITY_ID_KEY = "client_activity_id"
/** How long the cold-start connect runs without a result before its machine is probed too. */
private const val COLD_PROBE_DELAY_MS = 1_000L
/** The latest the startup cleanup of the disk caches runs when no shell gets live. */
private const val CACHE_CLEANUP_LATEST_MS = 15_000L
/** Waits before each automatic reconnect attempt after an unexpected drop; one episode per drop. */
internal val AUTO_RECONNECT_BACKOFF_MS = listOf(2_000L, 5_000L, 15_000L)
/** A connection up for this long was healthy (T3 `BACKOFF_RESET_AFTER_MS`): losing it is likely a restart or a network hiccup. */
internal const val STABLE_CONNECTION_MS = 30_000L
/** The extra first wait after losing a stable connection (T3 `SESSION_LOSS_RETRY_DELAY_MS`), random so clients of one host spread out. */
internal val STABLE_RECONNECT_WAIT_MS = 125L..250L
/** In the foreground the episode goes on after [AUTO_RECONNECT_BACKOFF_MS]: every wait doubles from the first to the last of these. */
internal val LONG_RECONNECT_WAIT_MS = 30_000L..300_000L
/** After a default-network change, the live connection must answer a ping within this or it is dropped and reconnected. */
internal const val LINK_CHECK_TIMEOUT_MS = 4_000L
/** On resume, a retained socket silent for longer than this is probed ([TrefoilClient.verifyResumedLink]); one that just spoke is alive. */
internal const val RESUME_PROBE_AFTER_MS = 2_000L
/** Most dismissed prompt suggestion keys kept in memory; the oldest go first. */
internal const val MAX_DISMISSED_SUGGESTIONS = 200

class TrefoilViewModel internal constructor(
    application: Application,
    private val vault: EnvironmentStore,
    /** Process-wide ([AppHttp]): the client, the renewer and the probe share its connection pool. */
    http: OkHttpClient = AppHttp.client,
    /** Encrypted on-device shell rows per machine; replaced only by tests. */
    private val shellCache: ShellCacheStore = EncryptedShellCacheStore.get(application),
    /** Encrypted on-device copies of opened threads; replaced only by tests. */
    threadDiskStore: ThreadDiskStore = EncryptedThreadDiskStore.get(application),
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, EnvironmentVault(application))
    /** One renewer for the client and the probe, so DPoP renewals of a machine are serialized and land in the vault. */
    private val tokens = EnvironmentTokenRenewer(DeviceDpopKey::loadOrCreate, http = http, storeRenewed = { renewed, replaces -> saveRenewedToken(renewed, replaces) })
    /**
     * Opened threads written to [threadDiskStore] off the main thread, debounced per thread, for saved machines only. Its
     * scope outlives this model, so the flush in [onCleared] completes; the store's ticket order keeps a late flush from
     * undoing a forget.
     */
    private val threadDiskCache = ThreadDiskCache(threadDiskStore, CoroutineScope(SupervisorJob() + Dispatchers.IO),
        persistable = { id -> _environments.value.any { it.id == id } })
    private val client = T3Client(viewModelScope, tokens = tokens, http = http, clientActivityId = clientActivityId(application),
        threadDiskCache = threadDiskCache, elapsedMillis = android.os.SystemClock::elapsedRealtime)
    /** Shell re-reads (pull-to-refresh, resume catch-up) go through this; replaced only by tests. */
    internal var shellReads: TrefoilClient = client
    /** Checks the link after a network change; replaced only by tests. */
    internal var linkChecks: TrefoilClient = client
    /** "Send now" and the skill restart go through this; replaced only by tests. */
    internal var queueSends: TrefoilClient = client
    val usageController = UsageController(viewModelScope, { client }, onReport = {
        try { widgetSync.report(it) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Widget storage must not fail app reads. */ }
    })
    val usage = usageController.state
    private val _skillRestart = MutableStateFlow<QueuedSkillRestart?>(null)
    /** "Stop turn and send" as offered after a refused Send now; dropped once it no longer [stillApplies]. */
    internal val skillRestart: StateFlow<QueuedSkillRestart?> = _skillRestart.asStateFlow()

    init {
        viewModelScope.launch {
            client.state.map { it.environment?.id }.distinctUntilChanged().collect { usageController.reset() }
        }
    }
    /** Issue list and detail (memory only). Both reset with the environment; `syncLive` follows the connection and the capabilities. */
    val issuesController = IssuesController(viewModelScope, { client }, { client.state.value })
    val issueDetailController = IssueDetailController(viewModelScope, { client }, { client.state.value })
    val issues = issuesController.state
    val issueDetail = issueDetailController.state
    /** Link and unlink of the selected thread, sent once each (never replayed); the notice carries a rejection or an uncertain outcome. */
    private val issueLinkController = IssueLinkController(viewModelScope, { client }, { _notice.value = it },
        { issueDetailController.refreshLinkedThreads() }, track = { block -> mutationsInFlight.tracked { block() } })
    val issueLinkPending = issueLinkController.pending
    /** Start thread from an issue: prefills the project's new-thread draft and carries the link into the draft (see [IssueStartController]). */
    private val issueStartController = IssueStartController(viewModelScope, { client.state.value },
        { key -> composerDraftStore.get(key)?.text }, { key, text -> composerDraftStore.updateText(key, text) }, { composerDraftStore.awaitLoaded() })
    val issueStart = issueStartController.request
    /** The validated Android share (text, links, images) waiting for a machine and project; memory only (see [com.tajchert.trefoil.share.IncomingShareController]). */
    val incomingShares = com.tajchert.trefoil.share.IncomingShareController()
    fun startThreadFromIssue(environmentId: String?, summary: IssueSummary?) = issueStartController.start(environmentId, summary)
    fun replaceIssueStartDraft() = issueStartController.replace()
    fun keepIssueStartDraft() = issueStartController.keep()
    fun cancelIssueStart() = issueStartController.cancel()
    fun linkIssue(link: ThreadIssueLink) = issueLinkController.link(link)
    fun unlinkIssue(key: IssueKey) = issueLinkController.unlink(key)
    init {
        viewModelScope.launch {
            client.state.map { it.environment?.id }.distinctUntilChanged().collect { issuesController.reset(); issueDetailController.reset(); issueStartController.cancel() }
        }
        viewModelScope.launch {
            client.state.map { Triple(it.connection, it.issuesSupported, it.issueLinkedThreadsSupported) }.distinctUntilChanged().collect { (connection, issues, _) ->
                // The same machine coming back without issue support: nothing held for it may be shown or reused.
                if (connection == ConnectionStatus.Connected && !issues) { issuesController.reset(); issueDetailController.reset() }
                issuesController.syncLive(); issueDetailController.syncLive()
            }
        }
    }
    /** Selects a thread linked from an issue, only inside its own environment; false when it is gone or cannot be opened. */
    suspend fun openIssueThread(environmentId: String, threadId: String): Boolean {
        dropPendingOpen()
        clearDraft()
        return try { client.selectThreadIn(environmentId, threadId) } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }
    val screenSessions = com.tajchert.trefoil.ui.screens.ScreenSessionCoordinator(viewModelScope, client)
    val fileDownloads = com.tajchert.trefoil.downloads.FileDownloadCoordinator(viewModelScope, client,
        com.tajchert.trefoil.downloads.MediaStoreDownloadStore(application))
    val workspaceFiles = com.tajchert.trefoil.ui.files.WorkspaceFilesCoordinator(viewModelScope, client)
    val pullRequestList = com.tajchert.trefoil.ui.pr.PullRequestListCoordinator(viewModelScope, client)
    private val connector = SshTunnelConnector()
    private val vaultMutex = Mutex()
    private val connectionMutex = Mutex()
    val state = client.state
    private val _environments = MutableStateFlow<List<SavedEnvironment>>(emptyList())
    val environments = _environments.asStateFlow()
    private val widgetSync = com.tajchert.trefoil.widget.UsageWidgetSync(application, viewModelScope, client, environments)
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    /** Dev-server forwards and the in-app tunnel browser; failures surface as [notice] like other actions. */
    /** Elapsed real time including deep sleep, for the cap on forwards held for an external browser; replaced in tests. */
    internal var forwardClock: () -> Long = android.os.SystemClock::elapsedRealtime
    val portForwards = com.tajchert.trefoil.ui.ports.PortForwardCoordinator(viewModelScope, client,
        onExternalForwardsChanged = { checkKeepAlive() }, clock = { forwardClock() }) { _notice.value = it }
    /**
     * The device has no app that could open a forwarded dev server. Nothing new is held; a hold from an earlier open of
     * the same forward stays as it was, since that listener and its tab still work.
     */
    fun externalOpenFailed() { _notice.value = "No browser found to open the dev server." }
    private val _working = MutableStateFlow(false)
    val working = _working.asStateFlow()
    /**
     * What the UI shows: [state] with this view model's overlays (a [notice] as the error, local [working] as busy). The same
     * instance as [state] while neither applies, so the root composes one state object per client update and nothing else.
     */
    val uiState: StateFlow<ClientState> = combine(state, notice, working, ::withUiOverlays)
        .stateIn(viewModelScope, SharingStarted.Eagerly, withUiOverlays(state.value, notice.value, working.value))
    private val _isRefreshing = MutableStateFlow(false)
    /** True while a [refresh] the user asked for runs (pull-to-refresh indicator); silent resume refreshes never set it. */
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()
    private val _connectionAttempt = MutableStateFlow(ConnectionAttempt())
    val connectionAttempt = _connectionAttempt.asStateFlow()
    /** Mutations started here or by [drafts] that have not settled; a route switch waits for zero. */
    private val mutationsInFlight = AtomicInteger()
    /** Process-wide: its load and final write outlive this view model, and every screen shares one map and write queue. */
    private val composerDraftStore = ComposerDraftFileStore.get(application)
    /** Local unsent composer text with content, per thread reply and per (environment, project) new thread; never synced. */
    val composerDrafts: StateFlow<Map<ComposerDraftKey, ComposerDraft>> = composerDraftStore.drafts
    /** False until the stored drafts are loaded; editors must not write before. */
    val composerDraftsLoaded: StateFlow<Boolean> = composerDraftStore.loaded
    internal val waitingAnswers = com.tajchert.trefoil.ui.WaitingAnswers(composerDraftStore, viewModelScope)
    /** NewThread drafts, including settings-only ones; unchanged while only replies are typed. */
    val newThreadComposerDrafts: StateFlow<Map<ComposerDraftKey, ComposerDraft>> = composerDraftStore.records
        .map { all -> all.filterKeys { it is ComposerDraftKey.NewThread } }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** Reply drafts with content reduced to their first line (the thread-row preview); unchanged while typing past it. */
    val replyDraftPreviews: StateFlow<Map<ComposerDraftKey, ComposerDraft>> = composerDraftStore.drafts
        .map { all -> all.filterKeys { it is ComposerDraftKey.Reply }.mapValues { (_, d) -> d.copy(text = pastedSecretReferencesToNames(assistantCitationsToPlainText(d.text)).lineSequence().map { it.trim() }.first { it.isNotEmpty() }, updatedAtMillis = 0) } }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** Voice dictation for every composer; process-independent of the T3 connection. */
    private val cloudflareDictation = com.tajchert.trefoil.voice.CloudflareDictationController(
        viewModelScope, com.tajchert.trefoil.voice.EncryptedVoiceSettingsStore(application),
        com.tajchert.trefoil.voice.CloudflareWhisperClient(AppHttp.client),
        { com.tajchert.trefoil.voice.MediaVoiceRecorder(application) },
        java.io.File(application.cacheDir, "dictation"), android.os.SystemClock::elapsedRealtime)
    val dictation: com.tajchert.trefoil.voice.DictationController = cloudflareDictation
    /**
     * The single consumer of dictation results, for the whole app: a transcript goes to its composer when that one is on screen
     * and editable (composers register with [dictationRouter]), else it is appended to its stored draft. Runs on the main thread
     * once the stored drafts have loaded, so nothing a stopped activity would miss is held in memory.
     */
    internal val dictationRouter = com.tajchert.trefoil.ui.DictationRouter({ key -> composerDraftStore.get(key)?.text }, { key, text -> composerDraftStore.updateText(key, text) }) { _notice.value = it }
    init {
        viewModelScope.launch {
            composerDraftStore.awaitLoaded()
            dictation.transcripts.collect { dictationRouter.route(it) }
        }
    }
    /** The client every composer send goes through: it counts the mutation and clears the accepted reply's draft. */
    private val composerClient = ComposerDraftSettlingClient(MutationTrackingClient(client, mutationsInFlight), composerDraftStore)
    private val drafts = ThreadDraftController(viewModelScope, composerClient) { _notice.value = it }
    /** Photos and files attached to composer drafts (memory only), uploaded once each and sent by reference; see protocol/FILES.md. */
    val attachments = com.tajchert.trefoil.attachments.ComposerAttachmentsController(viewModelScope, client)
    /** Reads, resizes and stages picked photos and files for [attachments]; never logs their names or bytes. */
    private val attachmentReader by lazy { com.tajchert.trefoil.attachments.AndroidAttachmentReader(getApplication()) }
    private val _resizeImages by lazy { MutableStateFlow(attachmentReader.resizeImages) }
    /** "Resize photos" (default on, like T3 mobile): photos are scaled to a 2000 px longest edge before upload. */
    val resizeImages: StateFlow<Boolean> get() = _resizeImages
    fun setResizeImages(on: Boolean) { attachmentReader.resizeImages = on; _resizeImages.value = on }
    /** Picked photos ([photos]) or files for [key]'s draft: described off the main thread, then uploaded by [attachments]. */
    fun addAttachments(key: ComposerDraftKey, uris: List<android.net.Uri>, photos: Boolean) = addAttachments(key, uris, photos, imagesOnly = false)
    /** Images another app shared: like photos, but a URI that no longer reads as an image is dropped, never sent as a file. */
    fun addSharedImages(key: ComposerDraftKey, uris: List<android.net.Uri>) = addAttachments(key, uris, photos = true, imagesOnly = true)
    private fun addAttachments(key: ComposerDraftKey, uris: List<android.net.Uri>, photos: Boolean, imagesOnly: Boolean) {
        // Placeholder chips right away, so a send in the gap holds instead of going out without them.
        val reserved = attachments.reserve(key, uris.size)
        viewModelScope.launch {
            val picks = try { attachmentReader.picks(uris, photos, imagesOnly) }
            catch (e: CancellationException) { attachments.drop(key, reserved); throw e }
            catch (_: Exception) { attachments.drop(key, reserved); _notice.value = "Could not read the selected files"; return@launch }
            attachments.fill(key, reserved, picks)
        }
    }
    /** A cache file the camera app writes a new photo into, or null when it cannot be created. */
    fun newCaptureUri(): android.net.Uri? = try { attachmentReader.newCaptureUri() } catch (_: Exception) { null }
    private val _sendOutcomes = MutableStateFlow<Map<String, SendOutcome>>(emptyMap())
    /**
     * Outcome of every composer submission on an existing thread, by submission id. Kept until the composer that made it
     * consumes it, so a composer that was closed meanwhile (and restored later) still settles its own send, and only that one.
     */
    internal val sendOutcomes: StateFlow<Map<String, SendOutcome>> = _sendOutcomes.asStateFlow()
    internal fun consumeSendOutcome(id: String) = _sendOutcomes.update { it - id }
    private val _sendsInFlight = MutableStateFlow<Set<String>>(emptySet())
    /**
     * Submissions of this process still waiting for their outcome. A composer restored after process death holds an id
     * that is in neither this set nor [sendOutcomes]: that send is lost, and the composer settles it as failed.
     */
    internal val sendsInFlight: StateFlow<Set<String>> = _sendsInFlight.asStateFlow()
    private val _dismissedPromptSuggestions = MutableStateFlow<Set<String>>(emptySet())
    /**
     * Prompt suggestions dismissed in this process, as [promptSuggestionKey] (environment and run). Kept here so a dismissal survives
     * leaving and reopening the thread; in memory only, since a suggestion is not persisted by the server either.
     */
    internal val dismissedPromptSuggestions: StateFlow<Set<String>> = _dismissedPromptSuggestions.asStateFlow()
    internal fun dismissPromptSuggestion(key: String) = _dismissedPromptSuggestions.update { (it + key).toList().takeLast(MAX_DISMISSED_SUGGESTIONS).toSet() }
    /** The provider commands and skills cached for [instanceId] in [cwd] (never waits on the network), and the fetch that fills them; see [com.tajchert.trefoil.ui.ComposerCommandsUi]. */
    internal fun peekProviderCommandCatalog(instanceId: String, cwd: String) = client.peekProviderCommandCatalog(instanceId, cwd)
    internal suspend fun providerCommandCatalog(instanceId: String, cwd: String) = client.providerCommandCatalog(instanceId, cwd)
    internal fun providerCommandCatalogRevision(instanceId: String, cwd: String) = client.providerCommandCatalogRevision(instanceId, cwd)
    private val stopGuard = StopGuard(android.os.SystemClock::elapsedRealtime)
    /** Threads (see [stopKey]) whose Stop is in flight; each is held until the thread has nothing left to stop, or 10 s. */
    internal val stopPending: StateFlow<Set<String>> = stopGuard.pending
    private val answerSubmissions = AnswerSubmissions().also { guard ->
        viewModelScope.launch { client.state.collect { state -> guard.reconcile(state.selectedThreadId, state.requests.mapTo(HashSet()) { it.id }) } }
    }
    /** Requests whose answer is in flight, or sent while the request is still listed; the composer and card stay disabled for them. */
    internal val answersPending: StateFlow<Set<String>> = answerSubmissions.pending
    private val queueGuard = QueueOperationGuard(StopGuard(android.os.SystemClock::elapsedRealtime))
    /** Threads (see [stopKey]) with a queue operation in flight; the queue strip disables its controls for them. */
    internal val queueOperationPending: StateFlow<Set<String>> = queueGuard.pending
    /** The keys whose latest queue operation is a Resume; it may be over, see [resuming]. */
    private val resumeKeys = MutableStateFlow(emptySet<String>())
    private fun resuming(key: String) = key in resumeKeys.value && key in queueGuard.pending.value
    /** The part of [queueOperationPending] that is a Resume: the composer holds its sends for it, so two messages never race. */
    internal val resumePending: StateFlow<Set<String>> =
        combine(queueGuard.pending, resumeKeys) { pending, resumes -> pending intersect resumes }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    /** Unsent new conversation; while non-null the UI shows the draft instead of the selected thread. */
    val draft: StateFlow<ThreadDraft?> = drafts.draft
    /** "Thread started; the issue was not linked": its action sends one new explicit link, never an automatic resend. */
    val issueLinkNotice: StateFlow<IssueLinkNotice?> = drafts.issueLinkNotice
    fun retryIssueLink() = drafts.retryIssueLink()
    fun dismissIssueLinkNotice() = drafts.dismissIssueLinkNotice()
    /** Emits once for every send (draft or thread) that did not deliver; the composer must leave its pending state. */
    val sendFailed: SharedFlow<Unit> = drafts.sendFailed
    init {
        // Stop is done holding once the selected thread has nothing left to stop.
        viewModelScope.launch {
            client.state.collect {
                val key = stopKey(it.environment?.id, it.selectedThreadId)
                if (!it.canStop) stopGuard.release(key)
                queueGuard.onState(key) { it.queueSignature() }
                _skillRestart.update { offer -> offer?.takeIf { o -> o.stillApplies(it) } }
            }
        }
        // A launch whose thread a connected snapshot lists is settled, also one restored from an earlier session. Only the
        // live shell counts (see launchEvidence): cached or retained rows may still list a thread the server has since deleted.
        viewModelScope.launch {
            client.state.map(::launchEvidence)
                .distinctUntilChanged()
                .combine(composerDraftStore.drafts) { snapshot, _ -> snapshot }
                .collect { snapshot -> snapshot?.let { (environmentId, threadIds) -> composerDraftStore.reconcileLaunches(environmentId, threadIds) } }
        }
    }
    private val _sshHostKey = MutableStateFlow<SshHostKey?>(null)
    val sshHostKey = _sshHostKey.asStateFlow()
    private val _sshLogin = MutableStateFlow<SshConnectionInput?>(null)
    val sshLogin = _sshLogin.asStateFlow()
    private var hostKeys = emptyList<SshHostKey>()
    private var pendingInput: SshConnectionInput? = null
    private var tunnel: SshTunnel? = null
    private var tunnelMonitor: Job? = null
    private var connectionJob: Job? = null
    private var backgroundDisconnectJob: Job? = null
    private var selectedEnvironment: SavedEnvironment? = null
    private var resumeEnvironment: SavedEnvironment? = null
    /** A reconnect episode was bringing [resumeEnvironment] back: if the connect on resume fails, it goes on. */
    private var resumeEpisode = false
    private val foregroundState = MutableStateFlow(true)
    /** Between [resume] and [pause]; a flow too, so a held notification tap can wait for it. */
    private var foreground: Boolean
        get() = foregroundState.value
        set(value) { foregroundState.value = value; client.setAppForeground(value) }
    init { client.setAppForeground(foreground) }
    /** The machine and message of the app-wide banner last posted for lost forwards, so clearing the notice clears it. */
    private var forwardBanner: Pair<String, String>? = null
    /** A connection failure took the banner from [forwardBanner] before the user acted on it; the next attempt restores it. */
    private var forwardBannerDisplaced = false
    /** [forwardBanner] was restored once already; a later failure replacing it consumes it, so it never repeats. */
    private var forwardBannerRestored = false
    /** `SystemClock.elapsedRealtime()` of the last [pause]; null until the first one. */
    private var backgroundedAt: Long? = null
    private var silentShellRefresh: Job? = null
    private var connectionEpoch = 0L
    var sshFilePickerActive = false
    private val prefs = application.getSharedPreferences("trefoil.ui", android.content.Context.MODE_PRIVATE)
    private val _keepConnected = MutableStateFlow(prefs.getBoolean(KEEP_CONNECTED, false))
    /** Opt-in: a foreground service keeps a live connection open (and auto-reconnect working) while in the background. */
    val keepConnected: StateFlow<Boolean> = _keepConnected.asStateFlow()
    private val _hideTestFiles = MutableStateFlow(prefs.getBoolean(HIDE_TEST_FILES, false))
    /** Device-local: the Changes screen leaves test files out of the file list and the diff. */
    val hideTestFiles: StateFlow<Boolean> = _hideTestFiles.asStateFlow()
    private val _diffIgnoreWhitespace = MutableStateFlow(prefs.getBoolean(DIFF_IGNORE_WHITESPACE, false))
    /** Device-local: turn diffs leave out whitespace-only changes. */
    val diffIgnoreWhitespace: StateFlow<Boolean> = _diffIgnoreWhitespace.asStateFlow()
    private val _diffStartCollapsed = MutableStateFlow(prefs.getBoolean(DIFF_START_COLLAPSED, false))
    /** Device-local: every file of a diff starts folded. */
    val diffStartCollapsed: StateFlow<Boolean> = _diffStartCollapsed.asStateFlow()
    private val _hideViewedFiles = MutableStateFlow(prefs.getBoolean(HIDE_VIEWED_FILES, false))
    /** Device-local: when the host keeps PR viewed marks, the PR Files tab hides viewed files. */
    val hideViewedFiles: StateFlow<Boolean> = _hideViewedFiles.asStateFlow()
    private val _agentNotifications = MutableStateFlow(prefs.getBoolean(AGENT_NOTIFICATIONS, true))
    /** Local notifications about agent activity while the app is in the background and connected; on by default. */
    val agentNotifications: StateFlow<Boolean> = _agentNotifications.asStateFlow()
    private val _agentNotificationsOnlyWhenNeeded = MutableStateFlow(prefs.getBoolean(AGENT_NOTIFICATIONS_ONLY_WHEN_NEEDED, false))
    /** T3 #53147: skip finished-turn alerts and keep approval, input and failure ones; off by default. */
    val agentNotificationsOnlyWhenNeeded: StateFlow<Boolean> = _agentNotificationsOnlyWhenNeeded.asStateFlow()
    private val _limitOrder = MutableStateFlow(decodeLimitOrder(prefs.getString(LIMIT_ARC_ORDER, null)))
    /** Device-local: provider instance ids in the order of the limit rings, outermost first; shared by all machines. */
    val limitOrder: StateFlow<List<String>> = _limitOrder.asStateFlow()
    private val _swipeActions = MutableStateFlow(loadSwipeActions(prefs))
    val swipeActions: StateFlow<SwipeActions> = _swipeActions.asStateFlow()
    private val _threadWriteReport = MutableStateFlow<String?>(null)
    /** Which threads of the last bulk or group change did not go through; null when nothing to report. */
    val threadWriteReport: StateFlow<String?> = _threadWriteReport.asStateFlow()
    /** Posts those notifications; takes the foreground and shown-thread facts from the lifecycle hooks below. */
    private val agentAlerts = AgentAlertDriver(viewModelScope, client.state, AgentAlertNotifier(application), _agentNotifications, _agentNotificationsOnlyWhenNeeded, client.savedThreadOpen)
    /** The notification tap still waiting for its machine and thread; lives here so cold start and rotation keep it. */
    private var pendingOpen: OpenThreadRequest? = null
    private var pendingOpenJob: Job? = null
    private val _openedThread = MutableStateFlow<OpenThreadRequest?>(null)
    /** A thread a notification tap selected; the UI brings it on screen once and then calls [consumeOpenedThread]. */
    val openedThread: StateFlow<OpenThreadRequest?> = _openedThread.asStateFlow()
    private val _threadGoneNotice = MutableStateFlow<String?>(null)
    /** Set when the live shell closed the saved copy a tap had opened; the UI shows it once and then calls [dismissThreadGoneNotice]. */
    val threadGoneNotice: StateFlow<String?> = _threadGoneNotice.asStateFlow()
    fun dismissThreadGoneNotice() { _threadGoneNotice.value = null }
    init {
        viewModelScope.launch { client.savedThreadOpen.collect { if (it?.status == SavedThreadStatus.Gone) _threadGoneNotice.value = THREAD_GONE } }
    }
    /** Drives the keep-alive service; replaced only by tests. */
    internal var keepAliveControl: KeepAliveControl = ServiceKeepAliveControl
        set(value) { field = value; watchKeepAliveService() }
    private var keepAliveWatch: Job? = null
    private val _keepAliveActive = MutableStateFlow(false)
    /** The keep-alive service runs (its start was accepted); the background then keeps the connection like the foreground. */
    val keepAliveActive: StateFlow<Boolean> = _keepAliveActive.asStateFlow()
    private val keepAlive get() = _keepAliveActive.value
    /** What the notification shows; it is only updated when one of them changes. */
    private var keepAliveMachine: String? = null
    private var keepAliveReconnecting = false
    /** A refused start (or a service that ended on its own) counts as the setting being off until the connection ends or the setting changes. */
    private var keepAliveRefused = false
    private var keepAliveCheckPosted = false
    /** Set by an explicit disconnect or forgetting the live machine; until the next connection action nothing starts the service. */
    private var keepAliveLatched = false
    private val environmentProbe = EnvironmentProbe(http = http, tokens = tokens)
    private val prober = MachineProber(
        // Adapter over the single-route probe; EnvironmentProbe's multi-route probe has the same contract.
        direct = { environment, routes -> probeRoutes(routes) { environmentProbe.probe(environment, it.baseUrl) } },
        openSsh = { input, pinned -> connector.open(input, pinned).let { opened -> object : ProbeTunnel {
            override val baseUrl = opened.baseUrl
            override fun close() = opened.close()
        } } },
        // Filtered as a whole, like the connect's plan, so no group gets back a route the connect leaves out.
        plan = { usableRoutes(it.candidateRoutes(), cellularOnly) },
    )
    private val _machineProbes = MutableStateFlow<Map<String, MachineProbe>>(emptyMap())
    /** Reachability of saved machines other than the active connection; never mutates a server. */
    val machineProbes = _machineProbes.asStateFlow()
    private var probeJob: Job? = null
    /** Auto-connect is considered once per app launch, until a decision is made or the user acts. */
    private var autoConnectPending = true
    /**
     * The [connectionEpoch] of the cold-start connect while it is still quiet (see [startConnect]); a tap on its machine
     * makes it the user's attempt (null) before it ends.
     */
    private var quietAttemptEpoch: Long? = null
    /** The quiet attempt of this epoch failed as unreachable. */
    private var quietFailedEpoch: Long? = null
    /**
     * The [connectionEpoch] of a silent attempt (a server update's resume nudge, see [reconnectForUpdate]): it leaves the
     * notice, the busy state and [connectionAttempt] alone until it connects, and fails without a notice or a prompt.
     */
    private var silentAttemptEpoch: Long? = null
    /** Probes one saved machine; replaced only by tests. */
    internal var machineProbe: suspend (SavedEnvironment, List<SshHostKey>) -> MachineProbe = { environment, keys -> prober.probe(environment, keys) }
    /**
     * The machine of the last successful connection attempt. Armed only by a successful connection and disarmed by any
     * disconnect this view model makes, so a later drop to Error/Disconnected is unexpected and reconnects once.
     */
    private var liveEnvironment: SavedEnvironment? = null
    /** When [liveEnvironment] connected, in time since boot. */
    private var liveSince: Long? = null
    /** The saved machine the latest [connect] attempt targets; null for pairing, plain SSH and other attempts. */
    private var attemptEnvironmentId: String? = null
    private var autoReconnectJob: Job? = null
        // invokeOnCompletion runs on the completing thread; this job lives on viewModelScope (Main), so the posted check
        // and its non-atomic flag stay main-thread confined.
        set(value) { field = value; value?.invokeOnCompletion { postKeepAliveCheck() }; postKeepAliveCheck() }
    /** The machine of the current auto-reconnect episode; read only while [autoReconnectJob] is active. */
    private var autoReconnectEnvironment: SavedEnvironment? = null
    /** The active episode only waits out its backoff: no attempt of it is running. */
    private var autoReconnectWaiting = false
    /** The active episode used up [AUTO_RECONNECT_BACKOFF_MS] and only goes on while the app is in the foreground. */
    private var autoReconnectLong = false
    /** The [connectionEpoch] the active episode expects; once a user action moves the epoch on, the episode is obsolete. */
    private var autoReconnectEpoch = 0L

    /** The connection action that met a changed SSH host key: its episode ends, the host is not contacted again on its own. */
    private var changedHostKeyEpoch: Long? = null
    private val _authRejected = MutableStateFlow<Map<String, String>>(emptyMap())
    /**
     * Saved machines whose T3 host itself rejected the saved sign-in ([ConnectFailure.AuthRejected]: expired, revoked,
     * not authenticated), with the host's reason as shown to the user. Nothing reconnects them automatically (backoff,
     * network change, resume, cold start); a connect the user starts still runs. A successful connect, a probe that
     * passes the session check or a new pairing of the machine clears it; other machines are unaffected.
     */
    val authRejected: StateFlow<Map<String, String>> = _authRejected.asStateFlow()
    private fun signInRejected(environmentId: String) = environmentId in _authRejected.value
    private fun clearSignInRejected(environmentId: String) = _authRejected.update { it - environmentId }
    /** A drop while offline reconnects when a default network appears. */
    private var reconnectWhenOnline: SavedEnvironment? = null
        set(value) { field = value; postKeepAliveCheck() }
    private var defaultNetwork: Long? = null
    private var networkKnown = false
    private var networkAvailable = true
    /** The default network is plain cellular (see [usableRoutes]); null until its capabilities are known. */
    private var cellularOnly: Boolean? = null
    private var linkCheckJob: Job? = null
    /** The [connectionEpoch] of a network change: a drop in that epoch reconnects without the first backoff. */
    private var networkChangeEpoch: Long? = null
    /** Route hints for a machine that is not saved yet (SSH pairing saves after connecting); applied when it is saved. */
    private val unsavedHints = mutableMapOf<String, List<RouteHints>>()
    /** The better-route watch's credential-free check; replaced only by tests. */
    internal var routePreflight: suspend (String, EnvironmentRoute, Boolean, Long) -> Boolean =
        { id, route, insecure, timeout -> client.preflight(id, route, insecure, timeout) }
    private val routeMonitor = RouteMonitor(viewModelScope,
        preflight = { id, route, insecure, timeout -> routePreflight(id, route, insecure, timeout) },
        canSwitch = ::idleForRouteSwitch,
        onBetterRoute = ::switchRoute,
    )

    /** Every machine write goes through this; see [EnvironmentWrites] for what a failed read may do. */
    private val environmentWrites = EnvironmentWrites(vault)
    /** The vault was read in this process; only then may cache entries of machines it does not list be removed. */
    private var vaultRead = false
    private val initialized = viewModelScope.async {
        try {
            vaultMutex.withLock {
                _environments.value = withContext(Dispatchers.IO) { environmentWrites.load() }
                vaultRead = true
                // The first proof otherwise opens the keystore inside the first connect; warm it alongside.
                if (_environments.value.any { it.tokenType == AccessTokenType.DPoP }) viewModelScope.launch(Dispatchers.IO) { try { DeviceDpopKey.loadOrCreate() } catch (e: CancellationException) { throw e } catch (_: Exception) { } }
                hostKeys = withContext(Dispatchers.IO) { vault.readHostKeys() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { _notice.value = "Saved credentials could not be unlocked. Pair this device again." }
    }

    /**
     * Writes a machine's last synchronized shell checkpoint ([T3Client.shellCheckpointed]) to [shellCache], debounced and
     * off the main thread; only saved machines are written. Its scope outlives this model, so the flush in [onCleared]
     * completes; the store's process-wide ticket order keeps that late flush from undoing a successor's forget.
     */
    private val shellCacheWriter = ShellCacheWriter(shellCache, CoroutineScope(SupervisorJob() + Dispatchers.IO), snapshot = { id ->
        if (_environments.value.any { it.id == id }) client.shellCacheEntry(id) else null
    })
    /** Machines whose cache entry was read (or forgotten) in this process: read at most once, never after a forget. Main thread. */
    private val shellCacheRead = mutableSetOf<String>()
    /** Machines whose cache read is running. Main thread. */
    private val shellCacheReading = mutableSetOf<String>()

    init {
        // The cold start shows the last-used machine's cached rows as soon as they and the vault are loaded; nothing waits
        // for the file (see [readShellCacheInBackground]).
        prefs.getString(LAST_ENVIRONMENT, null)?.let(::readShellCacheInBackground)
    }

    init {
        viewModelScope.launch {
            initialized.await()
            // A safety net behind the wipe on forget, so it can wait for the first rows; without any, it runs later.
            withTimeoutOrNull(CACHE_CLEANUP_LATEST_MS) { client.state.awaitSettled { it.shellLive } }
            // Under the lock: a machine paired meanwhile is in the set or waits until both are clean.
            if (vaultRead) vaultMutex.withLock {
                _environments.value.mapTo(HashSet()) { it.id }.let { saved -> shellCacheWriter.retainOnly(saved); threadDiskCache.retainOnly(saved) }
            }
        }
        // Only synchronized shell state is cached: a checkpoint schedules a write, and a dropped connection writes the
        // last checkpoint at once (rows a catch-up applied before its marker never reach the disk).
        viewModelScope.launch { client.shellCheckpointed.collect(shellCacheWriter::changed) }
        viewModelScope.launch {
            client.state.map { it.environment?.id to it.connection }.distinctUntilChanged().collect { (id, connection) ->
                if (id != null && (connection == ConnectionStatus.Disconnected || connection == ConnectionStatus.Error)) { shellCacheWriter.flush(id); threadDiskCache.flushAll() }
            }
        }
        viewModelScope.launch { client.routeHints.collect { hints -> learnRoutes(hints) } }
        viewModelScope.launch {
            combine(client.state.map { Triple(it.connection, it.environment?.id, it.activeRoute) }.distinctUntilChanged(), _environments) { _, _ -> }
                .collect { refreshRouteMonitor() }
        }
        viewModelScope.launch {
            client.state.map { it.connection to it.environment?.id }.distinctUntilChanged().collect { (connection, id) ->
                if (connection == ConnectionStatus.Error || connection == ConnectionStatus.Disconnected) connectionDropped(id)
            }
        }
        viewModelScope.launch {
            combine(client.state.map { it.connection to it.environment?.name }.distinctUntilChanged(), _keepConnected, _working) { _, _, _ -> }
                .collect { postKeepAliveCheck() }
        }
        viewModelScope.launch { ConnectionKeepAlive.disconnectRequests.collect { disconnect() } }
        viewModelScope.launch { portForwards.stoppedNotices.collect(::syncForwardBanner) }
        viewModelScope.launch { fileDownloads.state.map { downloadRunning() }.distinctUntilChanged().collect { postKeepAliveCheck() } }
        watchKeepAliveService()
    }

    /** The service ending on its own (startForeground refused, timeout) counts as a refused start for this connection. */
    private fun watchKeepAliveService() {
        keepAliveWatch?.cancel()
        val control = keepAliveControl
        keepAliveWatch = viewModelScope.launch {
            combine(control.running, control.starting) { _, _ -> }.collect {
                if (keepAlive && !control.running.value && !control.starting.value) { keepAliveRefused = true; stopKeepAlive(releaseBackground = true) }
            }
        }
    }

    private fun action(failure: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _notice.value = null
            try { block() }
            catch (e: CancellationException) {
                // A stray cancellation (e.g. an inner timeout) while this job is alive is a failure, never silence.
                coroutineContext.ensureActive(); _notice.value = failure
            }
            catch (e: ShownFailure) { _notice.value = e.message }
            catch (_: Exception) { _notice.value = failure }
        }
    }
    /** A failure whose [message] the user should read as it is. */
    private class ShownFailure(message: String, cause: Throwable) : Exception(message, cause)

    /** A mutation the user started; counted so a route switch never abandons it. */
    private fun mutation(failure: String, block: suspend () -> Unit) = action(failure) { mutationsInFlight.tracked { block() } }

    private fun connectionAction(failure: String, kind: ConnectionKind = ConnectionKind.Saved, block: suspend () -> Unit): Job =
        connectionAction(failure, kind, silent = false, block)

    private fun connectionAction(failure: String, kind: ConnectionKind, silent: Boolean, block: suspend () -> Unit): Job {
        backgroundDisconnectJob?.cancel(); backgroundDisconnectJob = null
        reconnectWhenOnline = null
        // This attempt makes an episode that only waits obsolete; its own attempts are not waiting.
        if (autoReconnectWaiting && autoReconnectJob?.isActive == true) { autoReconnectJob?.cancel(); autoReconnectJob = null }
        keepAliveLatched = false
        val epoch = ++connectionEpoch
        silentAttemptEpoch = if (silent) epoch else null
        attemptEnvironmentId = null
        autoConnectPending = false
        connectionJob?.cancel()
        _sshHostKey.value = null
        if (kind != ConnectionKind.Ssh) _sshLogin.value = null
        pendingInput = null
        if (silent) {
            // Nothing on screen changes until it connects: the server update card says it is reconnecting.
            _working.value = false
        } else {
            // A lost-forward banner a failure replaced unseen comes back; one on screen now is consumed by this attempt.
            _notice.value = connectionNotice(); _working.value = true
            _connectionAttempt.value = ConnectionAttempt(epoch, kind, ConnectionPhase.Testing, "Testing connection…")
        }
        connectionJob = viewModelScope.launch {
            try {
                initialized.await()
                connectionMutex.withLock {
                    if (!(foreground || keepAlive) || epoch != connectionEpoch) return@withLock
                    try {
                        block()
                        if (epoch == connectionEpoch) {
                            // What a normal attempt clears when it starts, a silent one clears once it connects.
                            if (silent) _notice.value = connectionNotice()
                            _connectionAttempt.value = ConnectionAttempt(epoch, kind, ConnectionPhase.Succeeded, "Connected")
                            _sshLogin.value = null
                            if (state.value.connection == ConnectionStatus.Connected) {
                                liveEnvironment = selectedEnvironment ?: state.value.environment?.forStorage()
                                liveSince = android.os.SystemClock.elapsedRealtime()
                            }
                            (selectedEnvironment ?: state.value.environment)?.id?.let { id ->
                                if (state.value.connection == ConnectionStatus.Connected) clearSignInRejected(id)
                                prefs.edit().putString(LAST_ENVIRONMENT, id).apply()
                                _machineProbes.update { it + (id to MachineProbe.Online) }
                            }
                        }
                    } catch (e: CancellationException) {
                        coroutineContext.ensureActive()
                        if (epoch == connectionEpoch) { pendingInput = null; connectionFailed(epoch, kind, failure) }
                    } catch (e: SshHostKeyException) {
                        if (epoch == connectionEpoch) {
                            if (e.changed) {
                                changedHostKeyEpoch = epoch
                                pendingInput = null
                                showAttemptFailure(epoch, kind, "SSH host key changed for ${e.presented.host}:${e.presented.port}. Connection blocked. Verify the server key independently before changing your saved trust.")
                            } else if (!foreground || silent) {
                                // A background (keep-alive) or silent attempt never raises the trust prompt; it fails like any other attempt.
                                pendingInput = null
                                connectionFailed(epoch, kind, "Confirm the SSH host fingerprint in Trefoil to reconnect.")
                            } else {
                                _sshHostKey.value = e.presented
                                _connectionAttempt.value = ConnectionAttempt(epoch, kind, ConnectionPhase.AwaitingTrust, "Confirm the SSH host fingerprint to continue.")
                            }
                        }
                    } catch (e: SshLoginRequired) {
                        // Every route before it failed and SSH is the last option: ask for the login, like a plain SSH connect.
                        if (epoch == connectionEpoch) {
                            pendingInput = null
                            // A silent attempt never prompts (it runs non-interactive); should one get here, it fails quietly.
                            if (silent) connectionFailed(epoch, kind, failure) else { _connectionAttempt.value = ConnectionAttempt(); _sshLogin.value = e.input }
                        }
                    } catch (e: QuietStartupFailure) {
                        if (epoch == connectionEpoch) { pendingInput = null; if (silent) connectionFailed(epoch, kind, failure) else quietStartupFailed(epoch, e.environmentId) }
                    } catch (e: SshConnectionException) {
                        if (epoch == connectionEpoch) { pendingInput = null; connectionFailed(epoch, kind, e.message ?: failure) }
                    } catch (e: PairingException) {
                        if (epoch == connectionEpoch) { pendingInput = null; connectionFailed(epoch, kind, e.message ?: failure) }
                    } catch (_: Exception) {
                        if (epoch == connectionEpoch) { pendingInput = null; connectionFailed(epoch, kind, failure) }
                    }
                }
            } finally { if (epoch == connectionEpoch) _working.value = false }
        }
        return connectionJob!!
    }

    /** A silent attempt's failure changes nothing on screen (a changed SSH host key still shows, see [showAttemptFailure]). */
    private fun connectionFailed(epoch: Long, kind: ConnectionKind, message: String) {
        if (silentAttemptEpoch != epoch) showAttemptFailure(epoch, kind, message)
    }

    private fun showAttemptFailure(epoch: Long, kind: ConnectionKind, message: String) {
        showConnectionFailure(message)
        _connectionAttempt.value = ConnectionAttempt(epoch, kind, ConnectionPhase.Failed, message)
    }

    /**
     * The cold-start connect found its machine unreachable: no notice, and the failed selection is cleared so the machine
     * list (with that machine's probe) is shown instead of its empty thread screen.
     */
    private fun quietStartupFailed(epoch: Long, environmentId: String) {
        quietFailedEpoch = epoch
        _machineProbes.update { it + (environmentId to MachineProbe.Unreachable) }
        // Deselected, not forgotten: the machine's retained rows, resume cursor and cache entry stay for the next attempt.
        if (state.value.environment?.id == environmentId && state.value.connection != ConnectionStatus.Connected) client.deselectEnvironment(environmentId)
        if (selectedEnvironment?.id == environmentId) selectedEnvironment = null
        if (attemptEnvironmentId == environmentId) attemptEnvironmentId = null
        _connectionAttempt.value = ConnectionAttempt()
    }

    private fun connectionStage(message: String) {
        if (silentAttemptEpoch == connectionEpoch) return
        _connectionAttempt.update { it.copy(phase = ConnectionPhase.Testing, message = message) }
    }

    /**
     * Applies [change] to what the vault holds now (see [EnvironmentWrites]), so a write never brings back an older copy
     * such as a token the widget renewed since this model read the vault. [_environments] then shows what was stored.
     * Call under [vaultMutex] after [initialized]; [change] must not block. [newPairing] marks a write that may replace a
     * vault never readable in this process.
     */
    private suspend fun save(newPairing: Boolean = false, change: (List<SavedEnvironment>) -> List<SavedEnvironment>) {
        val hints = unsavedHints.toMap()
        val stored = withContext(Dispatchers.IO) {
            environmentWrites.write(newPairing) { current ->
                change(current).map { environment -> hints[environment.id]?.fold(environment) { e, h -> e.withRouteHints(h) } ?: environment }
                    .map { it.forStorage() }
            }
        }
        stored.forEach { unsavedHints.remove(it.id) }
        val removed = _environments.value.any { previous -> stored.none { it.id == previous.id } }
        _environments.value = stored
        // A forgotten machine, or a new pairing over a vault never readable here: its rows must not stay on the device.
        if (removed || newPairing) stored.mapTo(HashSet()) { it.id }.let { saved -> shellCacheWriter.retainOnly(saved); threadDiskCache.retainOnly(saved) }
    }

    private suspend fun readShellCache(environmentId: String): CachedShell? =
        try { shellCache.read(environmentId) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * Restores [cached] rows of [environmentId] into the client (never live: no reads or writes until the connection's
     * `synchronized` marker), once per machine per process, only while it is saved, never after it was forgotten (here,
     * or in the store since [ticket]) and only while its connection has not subscribed the shell ([T3Client.restoreShell]).
     */
    private fun restoreShellCache(environmentId: String, cached: CachedShell?, ticket: ShellCacheTicket) {
        if (!shellCacheRead.add(environmentId) || cached == null || _environments.value.none { it.id == environmentId }) return
        if (!shellCache.valid(environmentId, ticket)) return
        // Marked first: these rows are what the store holds, whether or not the client still takes them.
        shellCacheWriter.markWritten(cached)
        client.restoreShell(cached)
    }

    /**
     * Reads [environmentId]'s cached rows unless this process already did (or holds newer rows). Never awaited: a stalled
     * file or Keystore call must not hold up a connection, so the rows show only if they arrive before it subscribes the shell.
     */
    private fun readShellCacheInBackground(environmentId: String) {
        if (environmentId in shellCacheRead || !shellCacheReading.add(environmentId)) return
        // Taken before the read: a forget while it runs invalidates what it returns.
        val ticket = shellCache.ticket(environmentId)
        viewModelScope.launch {
            try {
                val cached = readShellCache(environmentId)
                initialized.await()
                restoreShellCache(environmentId, cached, ticket)
            } finally { shellCacheReading.remove(environmentId) }
        }
    }

    /**
     * Stores a renewed DPoP token over the same session's older token only; a newer pairing's token is never replaced.
     * Returns whether the vault holds [renewed]'s token afterwards, read back from it rather than taken from what was
     * written (a write can return without committing); false keeps the renewer's chain for the next store.
     */
    internal suspend fun saveRenewedToken(renewed: SavedEnvironment, replaces: Set<String>): Boolean {
        initialized.await()
        return vaultMutex.withLock {
            save { saved -> saved.map { if (it.id == renewed.id && it.accessToken in replaces) it.withTokenOf(renewed) else it } }
            withContext(Dispatchers.IO) { vault.locked { vault.read() } }.any { it.id == renewed.id && it.accessToken == renewed.accessToken }
        }
    }

    /**
     * The live connection is being given up on purpose for [targetId] (null: for no saved machine, or forgetting it): when
     * that leaves the current machine, its forwards end without a lost-forward notice and its banner goes too. Called
     * only where the old connection is actually dropped, never before a prompt that could still be cancelled.
     */
    private fun leaveMachine(targetId: String? = null) {
        val current = state.value.environment?.id ?: return
        if (targetId == current) return
        portForwards.releaseAll()
        forwardBanner?.let { (_, message) -> if (_notice.value == message) _notice.value = null }
        forwardBanner = null; forwardBannerDisplaced = false; forwardBannerRestored = false
    }

    private suspend fun disconnectCurrent() {
        liveEnvironment = null
        tunnelMonitor?.cancel(); tunnelMonitor = null
        client.disconnect()
        val closing = tunnel; tunnel = null
        withContext(NonCancellable + Dispatchers.IO) { closing?.close() }
    }

    fun pair(url: String, name: String, allowInsecureHttp: Boolean) { connectionAction("Pairing failed. Check the link, server address and certificate, then try again.", ConnectionKind.Pairing) {
        clearDraft()
        leaveMachine()
        disconnectCurrent()
        connectionStage("Testing pairing link and exchanging credentials…")
        initialized.await()
        val paired = client.pair(url, name, allowInsecureHttp)
        // Re-pairing keeps the learned routes; the hints of this connection then refresh them.
        val environment = vaultMutex.withLock {
            // A new pairing: its token replaces the stored one on purpose.
            save(newPairing = true) { saved -> saved.filterNot { it.id == paired.id } + paired.withLearnedRoutesOf(saved) }
            _environments.value.first { it.id == paired.id }
        }
        // A new token: the rejected sign-in it replaces no longer holds back reconnects.
        clearSignInRejected(paired.id)
        selectedEnvironment = environment
        connectionStage("Opening T3 session…")
        client.connect(environment)
    } }

    /**
     * The user picked [environment] from the machine list or rail. Returning to the machine that is already live (fresh
     * pong) or still connecting reuses that session as is; only a different machine, or a dead or stale session,
     * connects (and [connectThroughPlan] closes the previous one first).
     */
    fun selectMachine(environment: SavedEnvironment) {
        // Picking another machine abandons a notification tap still waiting for its own.
        if (pendingOpen?.environmentId != environment.id) dropPendingOpen()
        chooseMachine(environment)
    }

    private fun chooseMachine(environment: SavedEnvironment) {
        // A tap on the machine the cold-start connect is reaching makes that attempt the user's: it then asks for an SSH
        // login and reports a failure like any connect.
        if (quietAttemptEpoch == connectionEpoch && _working.value && attemptEnvironmentId == environment.id) { quietAttemptEpoch = null; return }
        if (reusableSession(environment.id)) return
        connect(environment)
    }

    private fun reusableSession(environmentId: String): Boolean {
        val current = state.value
        if (_sshLogin.value != null || _sshHostKey.value != null) return false
        if (_working.value) return attemptEnvironmentId == environmentId
        return current.environment?.id == environmentId && current.connection == ConnectionStatus.Connected &&
            client.millisSinceLastPong()?.let { it <= RETAINED_CONNECTION_FRESHNESS_MS } == true
    }

    fun connect(environment: SavedEnvironment) { startConnect(environment, quiet = false) }

    /**
     * A [quiet] attempt (the cold-start connect) does not start when only SSH without a saved login is left (that would
     * prompt), and while it stays quiet ([quietAttemptEpoch]) an unreachable machine fails without a notice (see
     * [connectThroughPlan]). Null when no attempt started.
     */
    private fun startConnect(environment: SavedEnvironment, quiet: Boolean): Job? {
        val input = environment.ssh?.let { environment.sshInput() }
        val needsLogin = input != null && !input.hasSavedLogin() && environment.candidateRoutes().all { it.kind == RouteKind.Ssh }
        if (quiet && needsLogin) return null
        if (draft.value != null && environment.id != drafts.environmentId) clearDraft()
        // Only SSH is left and its login is not saved: ask right away, without a connection attempt.
        if (needsLogin) { cancelSsh(); _sshLogin.value = input; return null }
        val attempt: suspend () -> Unit = {
            // The block runs only while its epoch is current.
            val epoch = connectionEpoch
            leaveMachine(environment.id)
            connectThroughPlan(environment, quiet = if (quiet) ({ quietAttemptEpoch == epoch }) else null)
        }
        val job = if (input != null) connectionAction(SSH_FAILURE, ConnectionKind.Ssh, attempt)
        else connectionAction("Could not connect. Check the server or pair again if access has expired.", block = attempt)
        if (quiet) quietAttemptEpoch = connectionEpoch
        attemptEnvironmentId = environment.id
        return job
    }

    fun connectSsh(input: SshConnectionInput) { connectionAction(SSH_FAILURE, ConnectionKind.Ssh) { openSsh(input) } }

    /**
     * Walks [requested]'s connection plan (its latest saved copy), from [startAt] when given: direct routes in one
     * [TrefoilClient.connect] call per run, SSH in its slot when its login is saved. Without a saved login SSH is skipped
     * when a later route (the tunnel) exists; as the last option it asks for the login when [interactive], else fails.
     *
     * Routes that cannot work on plain cellular are left out ([usableRoutes]); when the network stops being plain cellular
     * during the attempt, they are tried before it fails (through the client, so the URL policy still applies).
     *
     * While [quiet] holds (the cold-start connect, see [startConnect]), a machine without SSH is probed once the attempt
     * failed, or beside it when it has no result after [COLD_PROBE_DELAY_MS]; a connect that answers sooner asks the host
     * nothing twice. A failure ends quietly ([QuietStartupFailure]) only when that probe finds the machine unreachable. Anything
     * a probe reports otherwise (sign-in rejected, blocked address, another machine, a server that answers while the
     * session fails) and every SSH failure or login prompt is a normal failure.
     */
    private suspend fun connectThroughPlan(
        requested: SavedEnvironment,
        startAt: EnvironmentRoute? = null,
        interactive: Boolean = true,
        quiet: (() -> Boolean)? = null,
    ) {
        disconnectCurrent()
        // A request made before its machine was forgotten never connects it (nor pairs it anew).
        val environment = _environments.value.firstOrNull { it.id == requested.id } ?: throw MachineRemovedException()
        selectedEnvironment = environment.forStorage()
        readShellCacheInBackground(environment.id)
        val fullPlan = environment.candidateRoutes().let { plan -> startAt?.let { start -> plan.dropWhile { !sameRoute(it, start) } }?.ifEmpty { null } ?: plan }
        val plan = usableRoutes(fullPlan, cellularOnly)
        val skipped = fullPlan.filter { route -> plan.none { it === route } }
        val input = environment.ssh?.let { environment.sshInput() }
        // No leg connects for a machine forgotten while the plan runs; one that connected anyway is closed again.
        fun ensureSaved() { if (_environments.value.none { it.id == environment.id }) throw MachineRemovedException() }
        val direct: suspend (List<EnvironmentRoute>) -> Unit = { routes ->
            ensureSaved()
            client.connect(environment, routes)
            try { ensureSaved() } catch (e: MachineRemovedException) { client.disconnect(); throw e }
        }
        val keys = hostKeys
        val connectFailed = CompletableDeferred<Unit>()
        val reachability = if (quiet != null && environment.ssh == null) viewModelScope.async {
            withTimeoutOrNull(COLD_PROBE_DELAY_MS) { connectFailed.await() }
            try { machineProbe(environment, keys) } catch (e: CancellationException) { throw e } catch (_: Exception) { MachineProbe.Unknown }
        } else null
        try {
            var failure: Exception? = null
            var outcome = try { walkConnectionPlan(plan, input?.hasSavedLogin() == true, ::connectionStage, direct, ssh = { ensureSaved(); openSsh(checkNotNull(input)) }) }
            catch (e: CancellationException) { throw e } catch (e: MachineRemovedException) { throw e } catch (e: SshHostKeyException) { throw e }
            catch (e: Exception) { failure = e; null }
            if (outcome != PlanOutcome.Connected && skipped.isNotEmpty() && cellularOnly != true) {
                // Left out on plain cellular (only LAN and Tailnet routes are), and the network changed since. Its rejection
                // of the saved sign-in is reported like the main walk's; any other failure keeps the main walk's.
                outcome = try { walkConnectionPlan(skipped, false, ::connectionStage, direct, ssh = {}) }
                catch (e: CancellationException) { throw e } catch (e: MachineRemovedException) { throw e }
                catch (e: Exception) { failure = failure.orRejection(e); outcome }
            }
            when (outcome) {
                PlanOutcome.Connected -> return
                PlanOutcome.NeedsSshLogin -> {
                    if (interactive && quiet?.invoke() != true && input != null) throw SshLoginRequired(input)
                    throw PairingException("Could not reach this machine without your SSH login. Connect to sign in again.")
                }
                null -> {
                    val error = checkNotNull(failure)
                    if (error.isAuthRejectedFailure()) _authRejected.update { it + (environment.id to (error.message ?: "Session expired; pair again.")) }
                    // Quiet only when the connect itself failed to reach the machine: a sign-in rejected, an address refused by
                    // the URL policy or anything after a successful session check is shown, whatever the probe found.
                    if (reachability != null && error.isUnreachableFailure() && quiet?.invoke() == true) {
                        connectFailed.complete(Unit)
                        // Asked again: the user may have taken the attempt over while the probe ran.
                        if (reachability.await() == MachineProbe.Unreachable && quiet.invoke()) throw QuietStartupFailure(environment.id)
                    }
                    throw error
                }
            }
        } finally { reachability?.cancel() }
    }

    private suspend fun openSsh(input: SshConnectionInput) {
        sshInputValidationError(input)?.let { throw SshConnectionException(it) }
        leaveMachine(input.savedEnvironmentId)
        disconnectCurrent()
        val normalized = input.copy(host = input.host.trim(), username = input.username.trim())
        initialized.await()
        val saved = normalized.savedEnvironmentId?.let { id -> _environments.value.firstOrNull { it.id == id && it.ssh != null } }
        // A reconnect of a machine forgotten meanwhile must not turn into a new pairing.
        if (normalized.savedEnvironmentId?.let { id -> _environments.value.none { it.id == id } } == true) throw MachineRemovedException()
        saved?.let { readShellCacheInBackground(it.id) }
        val expected = hostKeys.firstOrNull { it.host.equals(normalized.host, ignoreCase = true) && it.port == normalized.port }?.fingerprint
            ?: saved?.ssh?.takeIf { it.host.equals(normalized.host, ignoreCase = true) && it.port == normalized.port }?.fingerprint
        pendingInput = normalized
        connectionStage("Testing SSH login and locating the T3 server…")
        val opened = connector.open(normalized, expected)
        pendingInput = null
        var adopted = false
        try {
            coroutineContext.ensureActive()
            // A saved identity is verified by T3Client before its bearer token is sent.
            val environment = if (saved == null) {
                connectionStage("Obtaining a T3 pairing credential…")
                val credential = opened.issuePairingCredential()
                val link = opened.baseUrl.trimEnd('/') + "/pair#token=" + java.net.URLEncoder.encode(credential, "UTF-8")
                client.pair(link, normalized.name)
            } else saved.copy(baseUrl = opened.baseUrl)
            val configured = environment.copy(name = saved?.let { normalized.reconnectName(it.name) } ?: normalized.name,
                ssh = normalized.savedProfile(opened.hostKey))
            connectionStage("Testing T3 session through the SSH tunnel…")
            client.connect(configured)
            coroutineContext.ensureActive()
            check(opened.active.value) { "SSH tunnel closed" }
            // The vault's learned routes are newer than the copy this attempt started from (and survive re-pairing). A
            // saved machine keeps the vault's token: it may have been renewed (here or by the widget) since it was read.
            vaultMutex.withLock {
                save(newPairing = saved == null) { stored ->
                    if (saved == null) stored.filterNot { it.id == configured.id } + configured.withLearnedRoutesOf(stored)
                    else stored.withReconnected(configured, saved.name)
                }
            }
            if (saved == null) clearSignInRejected(configured.id)
            // Forgotten while this reconnect was in flight: do not adopt a session for a machine that is no longer saved
            // (the finally block closes the tunnel and the client), and do not let the plan try another route.
            if (_environments.value.none { it.id == configured.id }) throw MachineRemovedException()
            selectedEnvironment = _environments.value.firstOrNull { it.id == configured.id } ?: configured.forStorage()
            // Renamed while this attempt ran: the session it just opened still carries the earlier label.
            selectedEnvironment?.name?.takeIf { it != configured.name }?.let { client.renameEnvironment(configured.id, it) }
            tunnel = opened; adopted = true
            tunnelMonitor = viewModelScope.launch {
                opened.active.filter { !it }.first()
                connectionMutex.withLock {
                    if (tunnel === opened) {
                        client.disconnect(); tunnel = null
                        withContext(NonCancellable + Dispatchers.IO) { opened.close() }
                        showConnectionFailure("SSH tunnel closed. Reconnect to refresh; pending command outcomes may be uncertain.")
                    }
                }
            }
        } finally {
            if (!adopted) { client.disconnect(); withContext(NonCancellable + Dispatchers.IO) { opened.close() } }
        }
    }

    fun trustSsh() {
        val input = pendingInput ?: return
        val key = _sshHostKey.value ?: return
        if (!input.host.equals(key.host, ignoreCase = true) || input.port != key.port) return
        _sshHostKey.value = null; pendingInput = null
        val trustEpoch = connectionEpoch
        action("Could not save SSH host trust.") {
            vaultMutex.withLock {
                val keys = hostKeys.filterNot { it.host.equals(key.host, ignoreCase = true) && it.port == key.port } + key
                withContext(Dispatchers.IO) { vault.writeHostKeys(keys) }
                hostKeys = keys
            }
            if (foreground && connectionEpoch == trustEpoch) connectSsh(input)
        }
    }

    fun cancelSsh() {
        connectionEpoch++
        connectionJob?.cancel()
        pendingInput = null; _sshHostKey.value = null; _sshLogin.value = null
        _working.value = false
        _connectionAttempt.value = ConnectionAttempt()
    }

    fun selectThread(id: String) {
        dropPendingOpen()
        clearDraft()
        action("Could not open the thread. Reconnect and try again.") { client.selectThread(id) }
    }
    /**
     * With a draft, the first message creates the thread (`launchThread`); otherwise it goes to the
     * selected thread. Every failed or uncertain send emits [sendFailed]. An uncertain launch keeps
     * the draft and its ids so it can be reconciled or explicitly resent without a duplicate.
     */
    fun send(text: String) {
        val key = client.state.value.environment?.id?.let { environment -> drafts.draft.value?.let { ComposerDraftKey.NewThread(environment, it.projectId) } }
        val files = if (key == null) emptyList() else attachments.ready(key) ?: run { _notice.value = "Wait for attachments to finish uploading"; return }
        if (key != null && !attachments.begin(key, files)) return
        val catalog = composerCatalogTarget(client.state.value, drafts.draft.value)
        drafts.send(text, files) { accepted ->
            if (key != null) attachments.settle(key, files, accepted)
            if (accepted) refreshCommandsAfter(text, catalog)
        }
    }
    /**
     * A composer message for an existing thread: [mode] null on an idle thread, else the follow-up delivery. Sent once through
     * the draft-clearing client (a failed or uncertain outcome keeps the draft and shows a notice; nothing is ever replayed)
     * and answered in [sendOutcomes] under the submission's id. A submission made for another thread than the selected one
     * (the user moved on before the tap landed) is refused rather than sent to the wrong conversation.
     */
    internal fun submitMessage(submission: ComposerSubmission, mode: FollowUpMode?) {
        _sendsInFlight.update { it + submission.id }
        viewModelScope.launch {
            _notice.value = null
            val current = client.state.value
            val catalog = composerCatalogTarget(current, null)
            val key = submission.environmentId?.let { environment -> submission.threadId?.let { ComposerDraftKey.Reply(environment, it) } }
            val files = key?.let { attachments.ready(it) }
            val failure = if (current.environment?.id != submission.environmentId || current.selectedThreadId != submission.threadId) {
                "The conversation changed before the message was sent. Send it again."
            } else if (resuming(stopKey(submission.environmentId, submission.threadId))) "The thread is being resumed. Send the message again in a moment."
            else if (key != null && files == null) "Wait for attachments to finish uploading"
            else if (key != null && !attachments.begin(key, files!!)) "This message is already being sent"
            else try {
                if (!files.isNullOrEmpty()) composerClient.sendMessage(submission.text, mode, files)
                else if (mode == null) composerClient.sendMessage(submission.text) else composerClient.sendMessage(submission.text, mode)
                if (key != null && files != null) attachments.settle(key, files, accepted = true)
                null
            }
            catch (e: CancellationException) { if (key != null && files != null) attachments.settle(key, files, accepted = false); coroutineContext.ensureActive(); UNCERTAIN_MESSAGE }
            catch (_: UncertainOutcomeException) { if (key != null && files != null) attachments.settle(key, files, accepted = false); UNCERTAIN_MESSAGE }
            catch (e: Exception) { if (key != null && files != null) attachments.settle(key, files, accepted = false); e.message ?: "Could not send the message." }
            if (failure != null) _notice.value = failure else refreshCommandsAfter(submission.text, catalog)
            // Outcome first, so there is never a moment when the id is in neither set.
            _sendOutcomes.update { it + (submission.id to if (failure == null) SendOutcome.Accepted else SendOutcome.Failed) }
            _sendsInFlight.update { it - submission.id }
        }
    }
    /** Rereads the command menu once after an accepted `/reload-skills` or `/reload-plugins` (a read; [target] is from before the send). */
    private fun refreshCommandsAfter(prompt: String, target: ComposerCatalogTarget?) {
        if (target == null || !isSkillReloadCommand(prompt)) return
        viewModelScope.launch { client.providerCommandCatalog(target.instanceId, target.cwd, fresh = true) }
    }
    /** Thread moves to linked machines (`threadHandoff.*`); each start or answer is a counted mutation, sent once. */
    val handoff = HandoffController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } }, notify = { _notice.value = it })
    init { MovedThreadDrafts(composerDraftStore, attachments, client.state, _environments.map { saved -> saved.mapTo(HashSet()) { it.id } }, _sendsInFlight).start(viewModelScope) }
    /** Answers to agents' secret and feedback requests; each is a counted mutation, sent once. */
    val requestCards = RequestCardsController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } })
    /** Keys pasted into a composer, until the user saves them privately or keeps them as text; each save is a counted mutation, sent once. */
    val pastedKeys = PastedKeysController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } })
    /** "Open on <machine>": a moved thread's continuation, opened like a notification tap (saved machines only). */
    fun openHandoffThread(environmentId: String, threadId: String) = openThreadFromNotification(OpenThreadRequest(environmentId, threadId))
    private val _sideChat = MutableStateFlow(SideChatState())
    /** `/side`: whether a side chat is being started (one at a time) and how the last start came out, until its composer consumes it. */
    internal val sideChat: StateFlow<SideChatState> = _sideChat.asStateFlow()
    private val _fork = MutableStateFlow(ForkState())
    /** `/fork`: whether one is being sent (one at a time) and the thread the last one created, until a conversation consumes it. */
    internal val fork: StateFlow<ForkState> = _fork.asStateFlow()
    /** The selected thread's missing workspace folder (`state`) and its "Check again" read (`checkAgain`); never a mutation. */
    val workspaceRecovery = WorkspaceRecoveryController(viewModelScope, client)
    /** "Change project" (`threads.moveWorkspace`, project and scratch targets); each move is a counted mutation, sent once. */
    val workspaceMoves = WorkspaceMoveController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } }, notify = { _notice.value = it })
    /** Agent MCP server sign-in (`provider.mcpSignIn.*`) from `system_notice` rows; each step is a counted mutation, sent once. */
    val addProject = AddProjectController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } }, notify = { _notice.value = it })
    val mcpSignIn = McpSignInController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } })
    /** The MCP servers screen; each switch is a counted mutation, sent once. */
    val mcpSettings = McpSettingsController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } })
    /** "Update T3 Code" on the connected machine; the install is a counted mutation, sent once, and the machine is nudged back while it restarts. */
    val serverUpdate = ServerUpdateController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } }, nudgeReconnect = ::nudgeReconnectForUpdate,
        autoCheckStore = object : ServerUpdateAutoCheckStore {
            override fun lastCheck(environmentId: String) = prefs.getLong("server_update_auto_check_$environmentId", -1L).takeIf { it >= 0 }
            override fun recordCheck(environmentId: String, at: Long) { prefs.edit().putLong("server_update_auto_check_$environmentId", at).apply() }
            override fun foundRelease(environmentId: String): ServerReleaseCheck? {
                val target = prefs.getString("server_update_found_target_$environmentId", null) ?: return null
                val migration = prefs.getInt("server_update_found_migration_$environmentId", -1).takeIf { it >= 0 }
                return ServerReleaseCheck("", target, migration)
            }
            override fun recordFoundRelease(environmentId: String, check: ServerReleaseCheck?) {
                prefs.edit().apply {
                    if (check?.targetVersion == null) { remove("server_update_found_target_$environmentId"); remove("server_update_found_migration_$environmentId") }
                    else { putString("server_update_found_target_$environmentId", check.targetVersion); putInt("server_update_found_migration_$environmentId", check.targetDatabaseMigration ?: -1) }
                }.apply()
            }
        })
    /** "Update" for the agents (Codex, Claude, ...) on the connected machine; each request is a counted mutation, sent once. */
    val providerUpdate = ProviderUpdateController(viewModelScope, client, track = { block -> mutationsInFlight.tracked { block() } })

    /** One reconnect attempt for the machine a server update restarts; never while the user has an SSH login or rejected sign-in to deal with. */
    private fun nudgeReconnectForUpdate(environmentId: String): ReconnectNudge {
        val environment = selectedEnvironment ?: state.value.environment?.forStorage()
        if (environment?.id != environmentId) return ReconnectNudge.OtherMachine
        if (_sshLogin.value != null || _sshHostKey.value != null || signInRejected(environmentId)) return ReconnectNudge.NeedsUser
        // Only SSH is left and its login is not saved: connecting would prompt, so the user decides.
        val input = environment.ssh?.let { environment.sshInput() }
        if (input != null && !input.hasSavedLogin() && environment.candidateRoutes().all { it.kind == RouteKind.Ssh }) return ReconnectNudge.NeedsUser
        // An episode minutes away from its next attempt does not count: the nudge replaces it.
        val episodeInFlight = autoReconnectJob?.isActive == true && !(autoReconnectLong && autoReconnectWaiting)
        if (_working.value || episodeInFlight || (silentAttemptEpoch == connectionEpoch && connectionJob?.isActive == true)) return ReconnectNudge.InFlight
        val replacesEpisode = reconnectWhenOnline?.id == environmentId || episodeRunsFor(environmentId)
        reconnectForUpdate(environment)
        // Straight to the long waits: the next nudge may replace those again.
        if (replacesEpisode) scheduleAutoReconnect(environment, ReconnectStart.Long, connectionJob)
        return ReconnectNudge.Started
    }

    /**
     * [reconnect] for a server update's resume nudge, one a second while the server restarts: a silent attempt (no
     * "Testing connection…", no failure notice, no busy flag) that never prompts (SSH login or host-key trust) and never
     * deselects the machine. Connected, it ends like any connect. Read-only: no mutation is replayed.
     */
    private fun reconnectForUpdate(environment: SavedEnvironment) {
        val kind = if (environment.ssh != null) ConnectionKind.Ssh else ConnectionKind.Saved
        connectionAction(if (environment.ssh != null) SSH_FAILURE else "Could not reconnect. Check the server or pair again.", kind, silent = true) {
            leaveMachine(environment.id)
            connectThroughPlan(environment, interactive = false)
        }
        attemptEnvironmentId = environment.id
    }
    internal fun consumeSideChatResult() = _sideChat.update { it.copy(result = null) }
    /**
     * Starts a side chat of the selected thread with [question] and reports the outcome in [sideChat]. Never replayed: a second call while one
     * is in flight is ignored, and an uncertain outcome is shown as such rather than retried.
     */
    internal fun startSideChat(question: String) {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        val parentId = current.selectedThreadId ?: return
        val idle = _sideChat.value
        if (idle.inFlight || !_sideChat.compareAndSet(idle, SideChatState(inFlight = true))) return
        viewModelScope.launch {
            val result = try {
                SideChatResult.Started(environmentId, parentId, mutationsInFlight.tracked { client.startSideChat(question) })
            }
            catch (e: CancellationException) { coroutineContext.ensureActive(); SideChatResult.Failed(environmentId, parentId, UNCERTAIN_MESSAGE) }
            catch (_: UncertainOutcomeException) { SideChatResult.Failed(environmentId, parentId, UNCERTAIN_MESSAGE) }
            catch (e: Exception) { SideChatResult.Failed(environmentId, parentId, e.message ?: "Could not start the side chat.") }
            _sideChat.value = SideChatState(inFlight = false, result = result)
        }
    }
    internal fun consumeFork() = _fork.update { it.copy(created = null) }
    /** The conversation that asked for the running fork was left: its thread only shows up in the list. */
    internal fun leaveFork() = _fork.update { if (it.busy) it.copy(left = true) else it }
    /**
     * Forks [source] from its last completed reply [point], both as the user saw them. Never replayed; a second call is ignored
     * until the first has ended and a conversation has consumed its thread.
     */
    internal fun forkThread(source: ThreadTarget, point: ThreadForkPoint) {
        val idle = _fork.value
        if (idle.busy || !_fork.compareAndSet(idle, ForkState(inFlight = true))) return
        viewModelScope.launch {
            var created: ForkCreated? = null
            try { created = ForkCreated(source.environmentId, source.threadId, mutationsInFlight.tracked { client.forkThread(source, point) }) }
            catch (e: CancellationException) { coroutineContext.ensureActive(); _notice.value = FORK_UNCERTAIN }
            catch (_: UncertainOutcomeException) { _notice.value = FORK_UNCERTAIN }
            catch (e: Exception) { _notice.value = e.message ?: "Could not fork thread." }
            finally { _fork.update { ForkState(created = created, left = it.left) } }
        }
    }
    /**
     * Stops the selected thread (run, background work, subagents) and holds its queue. One Stop per thread is in flight at a
     * time, checked here at dispatch: a second tap, or a re-entered conversation, cannot send another.
     */
    fun stopThread() {
        val current = client.state.value
        val key = stopKey(current.environment?.id, current.selectedThreadId)
        if (!stopGuard.tryBegin(key)) return
        viewModelScope.launch { delay(stopGuard.holdMs); stopGuard.expire(key) }
        mutation("Stop outcome is uncertain. Check the thread status before trying again.") {
            try { client.stopThread() } catch (e: Throwable) { stopGuard.release(key); throw e }
        }
    }
    /**
     * A queue command (Resume, Send now, Remove) for the selected thread. The per-thread guard is taken here, synchronously at
     * the tap: a second tap before the projection catches up is a no-op, never a second command.
     */
    private fun queueOperation(failure: String, resume: Boolean = false, handled: (Throwable) -> Boolean = { false }, block: suspend () -> Unit) {
        val current = client.state.value
        val key = stopKey(current.environment?.id, current.selectedThreadId)
        val token = queueGuard.tryBegin(key, current.queueSignature()) ?: return
        resumeKeys.update { if (resume) it + key else it - key }
        viewModelScope.launch { delay(queueGuard.holdMs); queueGuard.expire(key, token) }
        mutation(failure) {
            try {
                block()
                val now = client.state.value
                queueGuard.completed(key, token, now.queueSignature().takeIf { stopKey(now.environment?.id, now.selectedThreadId) == key })
            } catch (e: Throwable) { queueGuard.failed(key, token); if (!handled(e)) throw e }
        }
    }
    fun cancelQueued(runId: String) = queueOperation("Could not remove the queued message. Check the queue before trying again.") { client.cancelQueuedMessage(runId) }
    fun steerQueued(runId: String) = queueOperation(QUEUED_SEND_FAILED, handled = { error ->
        (error as? QueuedSkillNeedsNewTurn)?.also { _skillRestart.value = it.restart.takeIf { offer -> offer.stillApplies(client.state.value) } } != null
    }) { queueSends.steerQueuedMessage(runId) }
    fun dismissSkillRestart() { _skillRestart.value = null }
    /** The user's consent to stop the turn: one new command, gone from the screen as soon as it is taken. */
    fun confirmSkillRestart() {
        val restart = _skillRestart.value ?: return
        queueOperation(QUEUED_SEND_FAILED, handled = { error ->
            (error as? QueuedSkillRestartRefused)?.also { _notice.value = it.message } != null
        }) {
            _skillRestart.value = null
            queueSends.restartForQueuedSkill(restart)
        }
    }
    fun reorderQueued(runId: String, beforeRunId: String?) = queueOperation("Could not move the queued message. Check the queue before trying again.") { client.reorderQueuedMessage(runId, beforeRunId) }
    /** Resume, from the composer or the paused queue of [target] as shown: continues its stopped run [runId] (which also releases a held queue), else only releases the queue. */
    fun resumeQueue(target: ThreadTarget, runId: String?) {
        val current = client.state.value
        if (current.environment?.id != target.environmentId || current.selectedThreadId != target.threadId) { _notice.value = "The conversation changed before it was resumed. Try again."; return }
        if (runId != null) queueOperation("Could not resume the thread. Check the thread status before trying again.", resume = true) { withReason("Could not resume the thread.") { client.resumeThread(target, runId) } }
        else queueOperation("Could not resume the queue. Check the thread status before trying again.", resume = true) { client.resumeQueue(target) }
    }
    /** Runs [block]; a refusal the server explained is shown as "[failure] reason" instead of the caller's general message. */
    private suspend fun withReason(failure: String, block: suspend () -> Unit) =
        try { block() } catch (e: RunCommandRefused) { throw ShownFailure("$failure ${e.message}", e) }
    private val _setupRetriesSent = MutableStateFlow(emptySet<String>())
    /** The setup attempts (see [setupRetryKey]) whose Retry was sent; a next attempt has another key, a failed send leaves. */
    internal val setupRetriesSent: StateFlow<Set<String>> = _setupRetriesSent.asStateFlow()
    /** Retries a failed or stopped worktree setup once; the lock is taken here at the tap and stays until its outcome shows. */
    fun retrySetup(environmentId: String, retry: SetupRetry) {
        val key = setupRetryKey(environmentId, retry)
        if (key in _setupRetriesSent.value) return
        _setupRetriesSent.update { it + key }
        mutation("Could not retry the setup. Check the thread status before trying again.") {
            try { withReason("Could not retry the setup.") { client.retryWorkspacePreparation(environmentId, retry) } }
            catch (e: Throwable) { _setupRetriesSent.update { it - key }; throw e }
        }
    }
    val searchMessages: suspend (String, String, String?) -> MessageSearchResult = { environmentId, query, projectId -> client.searchMessages(environmentId, query, projectId) }
    val findInThread: suspend (String, String, String, ThreadFindStart?, Int, Boolean) -> ThreadFindResult =
        { environmentId, threadId, query, start, offset, dark -> client.findInThread(environmentId, threadId, query, start, offset, dark) }
    val commandOutput: (CommandOutputTarget) -> Flow<CommandOutput> = { client.commandOutput(it) }
    fun loadActivity(id: String) = action("Could not load activity output. Reconnect and try again.") { client.loadActivity(id) }
    // A read, never queued or replayed; failures show in the history row from `ClientState.threadHistory`.
    // Leaves the notice alone (a scroll-triggered load must not wipe an unread one) and ignores the Result.
    fun loadEarlierHistory() {
        viewModelScope.launch {
            try { client.loadEarlierHistory() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    /** Streams a side thread of the selected thread into the inspector pane (read-only; never a mutation, so a failure only shows a notice). */
    fun openInspector(id: String) = action("Could not open the thread. Check the connection and try again.") { client.openInspector(id) }
    fun closeInspector() = client.closeInspector()
    fun stopSubagent(id: String) = mutation("Agent stop failed or its outcome is uncertain. Check the agent before trying again.") { client.stopSubagent(id) }
    fun threadAction(target: ThreadTarget, operation: ThreadAction, value: String?) = mutation("Could not update thread. Check its status before trying again.") { client.threadAction(target, operation, value) }

    fun writeThreads(writes: List<ThreadWrite>) = mutation("Could not update the threads. Check their status before trying again.") {
        val titles = client.state.value.threads.associate { it.id to it.title }
        _threadWriteReport.value = threadWriteReport(client.writeThreads(writes), titles::get)
    }

    fun dismissThreadWriteReport() { _threadWriteReport.value = null }

    fun setSwipeActions(actions: SwipeActions) {
        saveSwipeActions(prefs, actions)
        _swipeActions.value = actions
    }
    fun deleteSideChat(target: ThreadTarget) = mutation("Could not delete the side chat. Check the thread list before trying again.") { client.deleteSideChat(target) }
    fun undoSettlement(undo: SettlementUndo) = mutation("Could not undo settlement. Check the thread status.") {
        val titles = client.state.value.threads.associate { it.id to it.title }
        val failures = client.undoSettlement(undo)
        // One thread reads best as a notice; a bulk undo names the threads that stayed settled.
        if (undo.count == 1) check(failures.isEmpty()) else _threadWriteReport.value = threadWriteReport(failures, titles::get)
    }
    fun respond(id: String, decision: String, answers: Map<String,List<String>>) = mutation("Response outcome is uncertain. Check the request status before responding again.") { client.respond(id, decision, answers) }
    /** Sends once per request: a second call while the first is in flight, or after it succeeded while the request is still listed, does nothing. */
    fun answer(id: String, answers: Map<String, List<String>>, customAnswers: Map<String, String>) {
        if (!answerSubmissions.tryStart(id, state.value.selectedThreadId)) return
        mutation("Response outcome is uncertain. Check the request status before responding again.") {
            var success = false
            try { client.answer(id, answers, customAnswers); success = true } finally { answerSubmissions.settled(id, success) }
        }
    }
    /** Opens a local draft; no server mutation until the first send. */
    fun startDraft(draft: ThreadDraft) {
        dropPendingOpen()
        // A draft whose earlier launch is still uncertain relaunches with the same ids, so the server resumes instead of duplicating.
        val launch = state.value.environment?.id?.let { composerDraftStore.get(ComposerDraftKey.NewThread(it, draft.projectId))?.pendingLaunch }
        val ids = if (launch == null) draft else draft.copy(threadId = launch.threadId, commandId = launch.commandId)
        // A thread started from an issue links it once after the launch; a request of another machine is dropped.
        drafts.start(issueStartController.take(state.value.environment?.id)?.let { ids.copy(issueLink = it) } ?: ids)
    }
    /** The composer draft for [key], including a NewThread draft that holds only sheet settings. */
    fun composerDraft(key: ComposerDraftKey): ComposerDraft? = composerDraftStore.get(key)
    /** Writes through the composer state (debounced); blank text without settings removes it. Allowed while disconnected. */
    fun updateComposerDraft(key: ComposerDraftKey, text: String, modelInstanceId: String? = null, model: String? = null, runtimeMode: String? = null, effort: String? = null, fastMode: Boolean? = null, envMode: String? = null) =
        composerDraftStore.update(key, text, modelInstanceId, model, runtimeMode, effort, fastMode, envMode)
    /** Writes text only, keeping a NewThread draft's settings (the conversation composer). */
    fun updateComposerDraftText(key: ComposerDraftKey, text: String) = composerDraftStore.updateText(key, text)
    fun clearComposerDraft(key: ComposerDraftKey) = composerDraftStore.clear(key)
    /** Moves the sheet's draft to another project; false (nothing changed) when the target holds a draft. See [ComposerDraftStore.move]. */
    fun moveComposerDraft(from: ComposerDraftKey, to: ComposerDraftKey, keepSource: Boolean): Boolean = composerDraftStore.move(from, to, keepSource)
    /** Discards a draft; the token undoes it while nothing replaced it. */
    fun discardComposerDraft(key: ComposerDraftKey): ComposerDraftDiscard? = composerDraftStore.discard(key)
    fun restoreComposerDraft(discard: ComposerDraftDiscard) { composerDraftStore.restore(discard) }
    fun flushComposerDrafts() { composerDraftStore.flushInBackground() }
    fun cancelDraft() = clearDraft()
    private fun clearDraft() = drafts.clear()
    /** Draft: updates locally. Selected thread: dispatches `thread.runtime-mode.set`. */
    fun setRuntimeMode(mode: RuntimeMode) = drafts.setRuntimeMode(mode)
    /** Draft only: where the thread will run. */
    fun setEnvMode(mode: ThreadEnvMode) = drafts.setEnvMode(mode)
    /** Draft: updates locally. Selected thread: dispatches `thread.model-selection.set`. */
    fun setModel(model: ModelOption) = drafts.setModel(model)
    /** Provider option ([value] String or Boolean). Draft: updates locally. Selected thread: dispatches `thread.model-selection.set`. */
    fun setModelOption(id: String, value: Any) = drafts.setModelOption(id, value)
    /** Stars or unstars [key] in the server's favourites (shared with T3 desktop); a failure shows as a notice. */
    fun setModelFavorite(key: ModelKey, favorite: Boolean) {
        viewModelScope.launch {
            try { composerClient.setModelFavorite(key, favorite) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _notice.value = e.message ?: "Could not change favourites." }
        }
    }

    /** Keeps the draft: reconnecting is the same environment, and an uncertain launch is reconciled after it. */
    fun reconnect() {
        val environment = selectedEnvironment ?: state.value.environment?.forStorage() ?: return
        if (environment.ssh != null) connect(environment)
        else connectionAction("Could not reconnect. Check the server or pair again.") { connectThroughPlan(environment) }
    }

    /**
     * Pull-to-refresh for the thread list. A live connection re-reads the shell ([TrefoilClient.refreshThreads]), so
     * every row's run status, background work and requests come from a fresh server snapshot. Without one it reconnects
     * the current machine (or waits for the attempt already running). Read-only: never replays a mutation. A second
     * call while [isRefreshing] is ignored.
     */
    fun refresh() {
        if (_isRefreshing.value) return
        val current = state.value
        val live = current.connection == ConnectionStatus.Connected && current.environment != null && !_working.value
        if (!live && !_working.value) {
            if (selectedEnvironment == null && current.environment == null) return
            reconnect()
        }
        _isRefreshing.value = true
        viewModelScope.launch {
            try {
                // A reconnect that stops at a host-key or login prompt is the user's turn, not a refresh in progress.
                if (live) shellReads.refreshThreads()
                else combine(_working, _sshHostKey, _sshLogin) { working, hostKey, login -> !working || hostKey != null || login != null }.first { it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _notice.value = "Could not refresh threads. Check the connection and try again." }
            finally { _isRefreshing.value = false }
        }
    }

    /**
     * "Load older threads" on a slim shell ([TrefoilClient.loadOlderSettledThreads]): read-only; a failure shows as Retry
     * on the row itself, never as a notice.
     */
    fun loadOlderSettledThreads(projectId: String?) {
        viewModelScope.launch {
            try { shellReads.loadOlderSettledThreads(projectId) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }
    }

    /**
     * Resuming on a retained live session catches the shell up ([TrefoilClient.resyncThreads]: only the changes missed
     * while in the background, or a full snapshot without a valid cursor), so rows never show statuses from before the
     * background. Pull-to-refresh stays a full snapshot ([refresh]).
     */
    private fun refreshRetainedShell() {
        val away = backgroundedAt?.let { android.os.SystemClock.elapsedRealtime() - it } ?: return
        if (away < RESUME_SHELL_REFRESH_MIN_BACKGROUND_MS || silentShellRefresh?.isActive == true || _isRefreshing.value) return
        if (state.value.connection != ConnectionStatus.Connected || _working.value) return
        silentShellRefresh = viewModelScope.launch {
            try { shellReads.resyncThreads() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* A failed refresh fails the connection; drop handling reconnects. */ }
        }
    }

    /**
     * A tap on an agent notification (authenticated by `parseOpenThreadIntent`, ids still checked here). Waits for the saved
     * machines to load and for the foreground (a connect started in the background would stop at its foreground guard), drops a
     * request for an unknown machine, switches to (or reconnects) the named machine when needed and selects the thread once that
     * machine's live shell is synchronized: retained or cached rows may list a thread deleted meanwhile, and a selection tried
     * against them while disconnected would never be retried. The first synchronized shell that does not list the thread drops
     * the request; a selection that fails is retried at the next synchronized state. The client checks the machine, freshness and
     * listing together with the selection ([TrefoilClient.selectThreadIn]), so another machine's thread is never opened by id.
     * While held it takes precedence over resuming the previous machine ([resume]). Consumed once; dropped when the user picks
     * another machine or thread, starts a new thread, disconnects, forgets the machine, or the connection moves to another machine.
     *
     * Until that shell is live, a saved copy of the thread opens read-only ([T3Client.showSavedThread]). It is brought on screen
     * once, so going back meanwhile is final, and the client then settles it: subscribed if the shell confirms the thread, else
     * closed with [threadGoneNotice]. A rejected sign-in closes it and ends the request; without a copy shown the request waits.
     */
    fun openThreadFromNotification(request: OpenThreadRequest) {
        dropPendingOpen()
        pendingOpen = request
        pendingOpenJob = viewModelScope.launch {
            initialized.await()
            val machine = _environments.value.firstOrNull { it.id == request.environmentId }
            if (machine == null) { if (pendingOpen === request) pendingOpen = null; return@launch }
            foregroundState.first { it }
            val current = state.value
            if (current.environment?.id != machine.id || current.connection == ConnectionStatus.Disconnected || current.connection == ConnectionStatus.Error) chooseMachine(machine)
            var seen = state.value.environment?.id
            var savedTried = false
            var savedShown = false
            // The thread was open before the tap: a rejected sign-in leaves it as it was.
            var alreadyOpen = false
            combine(client.state.map { Triple(it.environment?.id, shellFresh(it), it.threads.any { thread -> thread.id == request.threadId }) },
                _authRejected.map { request.environmentId in it }) { shell, rejected -> shell to rejected }
                .distinctUntilChanged()
                .first { (shell, rejected) ->
                    val (environmentId, fresh, listed) = shell
                    // The connection moved to a third machine (or the switch was replaced): the request no longer applies.
                    if (environmentId != null && environmentId != seen && environmentId != request.environmentId) return@first true
                    seen = environmentId
                    if (environmentId != request.environmentId) return@first false
                    if (!fresh) {
                        if (rejected) {
                            if (savedShown) {
                                if (!alreadyOpen) {
                                    client.closeSavedThread(request.environmentId, request.threadId)
                                    if (_openedThread.value === request) _openedThread.value = null
                                }
                                // Shown once: a later sign-in never brings it up again.
                                return@first true
                            }
                        } else if (!savedTried) {
                            savedTried = true
                            alreadyOpen = state.value.selectedThreadId == request.threadId
                            savedShown = try { client.showSavedThread(request.environmentId, request.threadId) }
                                catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                            if (savedShown) { clearDraft(); _openedThread.value = request }
                        }
                        return@first false
                    }
                    // The client settles the saved copy on this shell; opening it again would pull back a user who left it.
                    if (savedShown) return@first true
                    // Not in the list: a slim shell may have left it out (older settled thread, idle subagent), so the client
                    // asks the server for its family; deleted or archived away, nothing opens.
                    if (!listed) {
                        val opened = try { client.selectThreadIn(request.environmentId, request.threadId) }
                            catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                        if (opened) { clearDraft(); _openedThread.value = request }
                        return@first true
                    }
                    clearDraft()
                    val opened = try { client.selectThreadIn(request.environmentId, request.threadId) }
                        catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                    if (opened) _openedThread.value = request
                    opened
                }
            if (pendingOpen === request) pendingOpen = null
        }
    }

    /** The UI has shown the thread from [openedThread]. */
    fun consumeOpenedThread() { _openedThread.value = null }

    private fun dropPendingOpen() {
        pendingOpenJob?.cancel(); pendingOpenJob = null; pendingOpen = null
    }

    fun disconnect() {
        dropPendingOpen()
        liveEnvironment = null; reconnectWhenOnline = null
        autoReconnectJob?.cancel(); autoReconnectJob = null
        agentAlerts.cancelAll()
        clearDraft()
        screenSessions.close()
        resumeEnvironment = null; cancelSsh()
        // The disconnect below waits for connectionMutex; a check posted before then must not restart the service.
        keepAliveLatched = true
        stopKeepAlive(releaseBackground = false)
        // Asked for (also from the keep-alive notification), so ending the forwards it held is not a loss to report.
        portForwards.releaseAll()
        action("Could not disconnect.") { connectionMutex.withLock { disconnectCurrent() } }
    }

    /** Persists the opt-in; the keep-alive service follows it (turning it off in the background restores the grace timeout). */
    fun setKeepConnected(enabled: Boolean) {
        prefs.edit().putBoolean(KEEP_CONNECTED, enabled).apply()
        keepAliveRefused = false
        _keepConnected.value = enabled
        postKeepAliveCheck()
    }
    fun setHideTestFiles(hidden: Boolean) {
        prefs.edit().putBoolean(HIDE_TEST_FILES, hidden).apply()
        _hideTestFiles.value = hidden
    }
    fun setHideViewedFiles(hidden: Boolean) {
        prefs.edit().putBoolean(HIDE_VIEWED_FILES, hidden).apply()
        _hideViewedFiles.value = hidden
    }
    /** Reads and parses one turn's diff of the selected thread (the Changes screen); the session applies its own selection guard. */
    suspend fun loadTurnDiff(turnCount: Int, ignoreWhitespace: Boolean): DiffDocument = client.loadTurnDiff(turnCount, ignoreWhitespace)
    fun setDiffIgnoreWhitespace(ignore: Boolean) {
        prefs.edit().putBoolean(DIFF_IGNORE_WHITESPACE, ignore).apply()
        _diffIgnoreWhitespace.value = ignore
    }
    fun setDiffStartCollapsed(collapsed: Boolean) {
        prefs.edit().putBoolean(DIFF_START_COLLAPSED, collapsed).apply()
        _diffStartCollapsed.value = collapsed
    }
    /** Pull request panel state, reads and actions of the selected thread (the PR panel); the session owns the rules and the refresh stream. */
    fun prPanel(key: PullRequestKey): StateFlow<PrPanelState> = client.prPanel(key)
    suspend fun refreshPullRequest(key: PullRequestKey) = client.refreshPullRequest(key)
    suspend fun loadPullRequestDiff(key: PullRequestKey, cursor: String?): PrDiffPage = client.loadPullRequestDiff(key, cursor)
    suspend fun loadPullRequestFilesViewed(key: PullRequestKey): PrFilesViewed = client.pullRequestFilesViewed(key)
    suspend fun loadPullRequestArtifacts(key: PullRequestKey, page: Int, headSha: String?): PrArtifactsPage = client.pullRequestArtifacts(key, page, headSha)
    suspend fun loadPullRequestHtmlArtifact(key: PullRequestKey, number: Int, updatedAt: String, page: Int, headSha: String?): String =
        client.pullRequestHtmlArtifact(key, number, updatedAt, page, headSha)
    /** Sent once on [viewModelScope]: closing the panel while a mark is in flight must not cancel it into an unknown outcome. */
    suspend fun setPullRequestFileViewed(key: PullRequestKey, path: String, viewed: Boolean) =
        viewModelScope.async { client.setPullRequestFileViewed(key, path, viewed) }.await()
    /**
     * Pull request mutations run on [viewModelScope] through [PullRequestSender], so closing the panel, switching threads or rotating never
     * cancels a send (a cancelled send would be recorded as an unknown outcome) and a second tap for the same pull request is dropped.
     */
    private val pullRequestSender = PullRequestSender(
        viewModelScope,
        sendAction = { key, action, method -> client.runPullRequestAction(key, action, method) },
        sendComment = { key, body -> client.commentOnPullRequest(key, body) },
    )
    /** Where each turn's diff was left, in memory: it outlives the Changes screen. */
    val changesScrollMemory = ChangesScrollMemory()
    /** Unsent PR comments, in memory: they outlive the panel. */
    val pullRequestCommentDrafts = PullRequestCommentDrafts()
    val pullRequestBusy: StateFlow<Set<PullRequestKey>> get() = pullRequestSender.busy
    val pullRequestErrors: StateFlow<Map<PullRequestKey, String>> get() = pullRequestSender.errors
    fun runPullRequestAction(key: PullRequestKey, action: PrAction, method: PrMergeMethod?) { pullRequestSender.run(key, action, method) }
    fun commentOnPullRequest(key: PullRequestKey, body: String) { pullRequestSender.comment(key, body) }
    fun dismissPullRequestError(key: PullRequestKey) = pullRequestSender.dismissError(key)
    /** Persists the opt-in for agent notifications; turning it off removes the ones in the shade (the driver sees the flow change). */
    fun setAgentNotifications(enabled: Boolean) {
        prefs.edit().putBoolean(AGENT_NOTIFICATIONS, enabled).apply()
        _agentNotifications.value = enabled
    }
    fun setAgentNotificationsOnlyWhenNeeded(enabled: Boolean) {
        prefs.edit().putBoolean(AGENT_NOTIFICATIONS_ONLY_WHEN_NEEDED, enabled).apply()
        _agentNotificationsOnlyWhenNeeded.value = enabled
    }
    fun setLimitOrder(ids: List<String>) {
        prefs.edit().putString(LIMIT_ARC_ORDER, encodeLimitOrder(ids)).apply()
        _limitOrder.value = ids
    }
    /** Saves per-machine consent for plain HTTP to literal private LAN addresses; applies from the next connect. */
    fun allowLocalNetworkHttp(environmentId: String, allowed: Boolean) = action("Could not save the local network setting.") {
        initialized.await()
        vaultMutex.withLock {
            val current = _environments.value.firstOrNull { it.id == environmentId } ?: return@withLock
            if (current.allowInsecureHttp == allowed) return@withLock
            save { saved -> saved.map { if (it.id == environmentId) it.copy(allowInsecureHttp = allowed) else it } }
            selectedEnvironment?.takeIf { it.id == environmentId }?.let { selectedEnvironment = it.copy(allowInsecureHttp = allowed) }
        }
    }
    /** A local label for a saved machine: only its [SavedEnvironment.name] changes, never an address or credential. */
    fun renameEnvironment(environment: SavedEnvironment, name: String) = action("Could not rename this machine.") {
        val label = name.trim()
        if (label.isEmpty()) return@action
        initialized.await()
        vaultMutex.withLock {
            save { saved -> saved.map { if (it.id == environment.id) it.copy(name = label) else it } }
            // Reconnects and the SSH login prompt are built from these copies, so they carry the new label too.
            fun SavedEnvironment?.relabelled() = if (this?.id == environment.id) this?.copy(name = label) else this
            selectedEnvironment = selectedEnvironment.relabelled()
            resumeEnvironment = resumeEnvironment.relabelled()
            autoReconnectEnvironment = autoReconnectEnvironment.relabelled()
            reconnectWhenOnline = reconnectWhenOnline.relabelled()
            liveEnvironment = liveEnvironment.relabelled()
        }
        client.renameEnvironment(environment.id, label)
    }
    fun setEnvironmentPinned(environment: SavedEnvironment, pinned: Boolean) = action("Could not save the pin.") {
        initialized.await()
        vaultMutex.withLock { save { saved -> saved.map { if (it.id == environment.id) it.copy(pinned = pinned) else it } } }
    }
    fun forget(environment: SavedEnvironment) = action("Could not remove saved credentials.") {
        // Before anything suspends: a cache read still running for this machine is never restored.
        shellCacheRead += environment.id
        if (pendingOpen?.environmentId == environment.id) dropPendingOpen()
        attachments.forget(environment.id)
        composerDraftStore.clearEnvironment(environment.id)
        pastedKeys.clear(environment.id)
        pullRequestCommentDrafts.forget(environment.id)
        changesScrollMemory.forget(environment.id)
        RecentSearchStore.get(getApplication()).clear(environment.id)
        if (drafts.environmentId == environment.id || state.value.environment?.id == environment.id) clearDraft()
        if (selectedEnvironment?.id == environment.id || state.value.environment?.id == environment.id) { cancelSsh(); keepAliveLatched = true; agentAlerts.cancelAll() }
        if (resumeEnvironment?.id == environment.id) resumeEnvironment = null
        _machineProbes.update { it - environment.id }
        clearSignInRejected(environment.id)
        if (prefs.getString(LAST_ENVIRONMENT, null) == environment.id) prefs.edit().remove(LAST_ENVIRONMENT).apply()
        connectionMutex.withLock {
            if (selectedEnvironment?.id == environment.id || state.value.environment?.id == environment.id) {
                autoReconnectJob?.cancel(); autoReconnectJob = null; reconnectWhenOnline = null
                leaveMachine()
                disconnectCurrent(); selectedEnvironment = null
                stopKeepAlive(releaseBackground = false)
            }
            if (reconnectWhenOnline?.id == environment.id) reconnectWhenOnline = null
            client.forgetEnvironment(environment.id)
            shellCacheWriter.wipe(environment.id)
            threadDiskCache.wipe(environment.id)
            fileDownloads.htmlRenders.evictEnvironment(environment.id)
            // Deleted before connection attempts run again: one queued behind this lock then finds no row and stops.
            initialized.await()
            vaultMutex.withLock { save { saved -> saved.filterNot { it.id == environment.id } } }
        }
        widgetSync.forget(environment.id)
    }
    private var threadShown = false
    /** The conversation is on screen (reported by the UI); a visit is recorded only while it is shown in the foreground. */
    fun setThreadShown(shown: Boolean) { threadShown = shown; updateThreadViewing(); agentAlerts.setThreadShown(shown) }
    private fun updateThreadViewing() = client.setThreadViewing(foreground && threadShown)
    /** The device's `html_render` palette (null when the UI leaves); the client sends it only for servers that advertise `htmlPreviewTheme`. */
    fun setHtmlPreviewTheme(theme: HtmlPreviewTheme?) = client.setHtmlPreviewTheme(theme)
    fun pause() {
        flushComposerDrafts()
        state.value.environment?.id?.let(shellCacheWriter::flush)
        threadDiskCache.flushAll()
        if (!foreground) return
        screenSessions.pause()
        foreground = false
        updateThreadViewing()
        agentAlerts.setForeground(false)
        backgroundedAt = android.os.SystemClock.elapsedRealtime()
        // Route switches and machine probes wait for the foreground.
        refreshRouteMonitor()
        probeJob?.cancel(); probeJob = null
        _machineProbes.update { probes -> probes.mapValues { (_, probe) -> if (probe == MachineProbe.Checking) MachineProbe.Unknown else probe } }
        resumeEnvironment = if (state.value.connection in setOf(ConnectionStatus.Connected, ConnectionStatus.Connecting, ConnectionStatus.Reconnecting))
            selectedEnvironment ?: state.value.environment?.forStorage()
            // A machine still being reconnected is the one to bring back.
            else autoReconnectEnvironment?.takeIf { episodeRunsFor(it.id) }
        resumeEpisode = resumeEnvironment?.let { episodeRunsFor(it.id) } == true
        if (keepAlive) {
            if (autoReconnectLong && autoReconnectWaiting) { autoReconnectJob?.cancel(); autoReconnectJob = null }
            // The service keeps the connection, auto-reconnect and a running attempt going; interactive SSH prompts still
            // wait for the foreground, as without it.
            if (_sshHostKey.value != null || (_sshLogin.value != null && !sshFilePickerActive)) cancelSsh()
        } else {
            // The cold-start connect is cancelled below before it published Connecting (e.g. during SSH discovery), so
            // nothing above records it: re-arm it, and the next foreground runs it again (through connectLastUsedNow, which
            // skips a machine forgotten meanwhile) instead of only probing. A connection the user started moved the epoch on
            // or took the attempt over (quietAttemptEpoch null) and is not re-armed; each re-arm needs another pause.
            val startupCancelled = resumeEnvironment == null && _working.value && quietAttemptEpoch == connectionEpoch
            releaseInBackground()
            if (startupCancelled) { quietAttemptEpoch = null; autoConnectPending = true }
        }
    }

    /**
     * Background without keep-alive: lifecycle code owns reconnecting, pending handshakes and trust are cancelled, and an
     * established socket and SSH tunnel get [BACKGROUND_CONNECTION_GRACE_MS] to stay live.
     */
    private fun releaseInBackground() {
        autoReconnectJob?.cancel(); autoReconnectJob = null; reconnectWhenOnline = null
        if (sshFilePickerActive) { connectionEpoch++; connectionJob?.cancel(); _working.value = false } else cancelSsh()
        val epoch = connectionEpoch
        backgroundDisconnectJob?.cancel()
        backgroundDisconnectJob = viewModelScope.launch {
            delay(BACKGROUND_CONNECTION_GRACE_MS)
            connectionMutex.withLock {
                // A resume, explicit disconnect or newer connection attempt supersedes this timeout.
                if (!foreground && epoch == connectionEpoch) { portForwards.graceDisconnecting(); disconnectCurrent() }
            }
        }
    }
    /**
     * Dismisses the lost-forward notice of [environmentId]; the app-wide banner that announced it goes with it, through
     * the [stoppedNotices][com.tajchert.trefoil.ui.ports.PortForwardCoordinator.stoppedNotices] collector.
     */
    fun dismissStoppedForwards(environmentId: String) = portForwards.dismissStoppedNotice(environmentId)

    /** Posts the losses of the shown machine not announced yet; only in the foreground, where the user sees it. */
    private fun announceStoppedForwards() {
        if (!foreground) return
        val environmentId = state.value.environment?.id ?: return
        val message = portForwards.announceStopped(environmentId) ?: return
        forwardBanner = environmentId to message; forwardBannerDisplaced = false; forwardBannerRestored = false
        _notice.value = message
    }

    private fun syncForwardBanner(notices: Map<String, com.tajchert.trefoil.ui.ports.StoppedForwardNotice>) {
        forwardBanner?.let { (environmentId, message) ->
            if (environmentId !in notices) {
                forwardBanner = null; forwardBannerDisplaced = false; forwardBannerRestored = false
                if (_notice.value == message) _notice.value = null
            }
        }
        announceStoppedForwards()
    }

    /** A connection failure takes the notice; a lost-forward banner it replaces unseen comes back once (see [connectionNotice]). */
    private fun showConnectionFailure(message: String) {
        if (forwardBanner?.second == _notice.value && !forwardBannerRestored) forwardBannerDisplaced = true
        _notice.value = message
    }

    /**
     * What a connection attempt leaves in the notice. A lost-forward banner on screen when the attempt starts (a Reconnect
     * tap) was seen and is consumed; one a connection failure replaced before the user acted on it comes back, once.
     */
    private fun connectionNotice(): String? {
        val (environmentId, message) = forwardBanner ?: return null
        if (!forwardBannerDisplaced) return null
        forwardBannerDisplaced = false
        if (environmentId != state.value.environment?.id || environmentId !in portForwards.stoppedNotices.value) return null
        forwardBannerRestored = true
        return message
    }
    fun resume() {
        foreground = true
        portForwards.checkDeadlines()
        updateThreadViewing()
        agentAlerts.setForeground(true)
        backgroundDisconnectJob?.cancel(); backgroundDisconnectJob = null
        postKeepAliveCheck()
        screenSessions.resume()
        refreshRouteMonitor()
        // A held notification tap names the machine to bring back instead of the one used before the background.
        val openTarget = pendingOpen?.let { open -> _environments.value.firstOrNull { it.id == open.environmentId } }
        val resumed = resumeEnvironment
        val environment = openTarget ?: resumed
        resumeEnvironment = null
        // A running attempt (of a background reconnect episode or not) goes on; connecting would cancel it. An episode that
        // only waits out its backoff is replaced by one connect now (offline it keeps waiting for the network). An episode
        // made obsolete by a later connection action (epoch moved on) is never taken over: its machine is no longer wanted.
        val episodeActive = autoReconnectJob?.isActive == true
        val takeOverEpisode = episodeActive && autoReconnectWaiting && autoReconnectEpoch == connectionEpoch &&
            !_working.value && networkAvailable && _sshLogin.value == null
        val target = environment ?: autoReconnectEnvironment?.takeIf { episode -> takeOverEpisode && _environments.value.any { it.id == episode.id } }
        if (takeOverEpisode && target != null) { autoReconnectJob?.cancel(); autoReconnectJob = null }
        val reconnectInFlight = _working.value || autoReconnectJob?.isActive == true
        val continueEpisode = takeOverEpisode && target?.id == autoReconnectEnvironment?.id || resumeEpisode && target?.id == resumed?.id
        if (target != null && _sshLogin.value == null && !reconnectInFlight && !signInRejected(target.id) &&
            (state.value.connection != ConnectionStatus.Connected || state.value.environment?.id != target.id ||
                (client.millisSinceLastPong()?.let { it > RETAINED_CONNECTION_FRESHNESS_MS } != false)))
            startConnect(target, quiet = false)?.let { if (continueEpisode) scheduleAutoReconnect(target, ReconnectStart.Backoff, it) }
        else if (environment != null && !reconnectInFlight && state.value.environment?.id == environment.id) {
            refreshRetainedShell()
            // A socket the device slept through answers nothing: find out within a second, not at the next heartbeat.
            if (state.value.connection == ConnectionStatus.Connected && (client.millisSinceLastPong() ?: 0L) > RESUME_PROBE_AFTER_MS) verifyLink(resumed = true)
        }
        // Set after any connect above (which clears notices), so the user learns why a page in their browser stopped
        // loading; once, and only while the machine it is about is the one shown. A loss published after this point is
        // announced by the stoppedNotices collector.
        announceStoppedForwards()
        // A machine with a rejected sign-in did not connect above: its probe may find it signed in again.
        probeMachines(skipId = target?.id?.takeUnless(::signInRejected), connectLastUsedFirst = target == null && !reconnectInFlight)
    }

    /**
     * Probes every saved machine except the active or resuming one, in parallel. On the first launch
     * ([connectLastUsedFirst]) the last-used machine connects at once, without waiting for its probe, and the
     * others are probed once that attempt settles. When it fails (quietly), the probes run as before, without it
     * among the auto-connect candidates: the only reachable other machine may connect through the normal [connect]
     * path, unless the user started a connection in the meantime.
     */
    private fun probeMachines(skipId: String?, connectLastUsedFirst: Boolean = false) {
        probeJob?.cancel()
        probeJob = viewModelScope.launch {
            initialized.await()
            if (!foreground) return@launch
            var failedLastUsed: String? = null
            if (connectLastUsedFirst) connectLastUsedNow()?.let { (id, attempt, attemptEpoch) ->
                attempt.join()
                if (!foreground) return@launch
                // Only a quiet failure with nothing started since leaves auto-connect to the probes. The failed machine
                // was probed with its attempt (its card shows Unreachable), so it is neither probed nor connected again.
                if (attemptEpoch == connectionEpoch && quietFailedEpoch == attemptEpoch) { autoConnectPending = true; failedLastUsed = id }
            }
            val epoch = connectionEpoch
            val keys = hostKeys
            val live = state.value.environment?.id?.takeIf {
                state.value.connection in setOf(ConnectionStatus.Connected, ConnectionStatus.Connecting, ConnectionStatus.Reconnecting)
            }
            val targets = _environments.value.filter { it.id != skipId && it.id != live && it.id != failedLastUsed }
            _machineProbes.update { probes ->
                probes.filterKeys { id -> _environments.value.any { it.id == id } } + targets.associate { it.id to MachineProbe.Checking }
            }
            fun considerAutoConnect() {
                if (!autoConnectPending) return
                if (epoch != connectionEpoch || !foreground || _sshLogin.value != null ||
                    state.value.connection in setOf(ConnectionStatus.Connected, ConnectionStatus.Connecting, ConnectionStatus.Reconnecting)) {
                    autoConnectPending = false; return
                }
                val lastUsed = prefs.getString(LAST_ENVIRONMENT, null)?.takeIf { it != failedLastUsed && !signInRejected(it) }
                val candidates = _environments.value.filter { it.id != failedLastUsed && !signInRejected(it.id) }
                when (val decision = autoConnectDecision(lastUsed, candidates, _machineProbes.value)) {
                    AutoConnectDecision.Wait -> {}
                    AutoConnectDecision.None -> autoConnectPending = false
                    is AutoConnectDecision.Connect -> {
                        autoConnectPending = false
                        _environments.value.firstOrNull { it.id == decision.environmentId }?.let(::connect)
                    }
                }
            }
            supervisorScope {
                targets.forEach { environment ->
                    launch {
                        val result = machineProbe(environment, keys)
                        _machineProbes.update { probes -> if (environment.id in probes) probes + (environment.id to result) else probes }
                        // Its session check passed: the sign-in works again (paired on the host meanwhile).
                        if (result == MachineProbe.Online) clearSignInRejected(environment.id)
                        considerAutoConnect()
                    }
                }
            }
            considerAutoConnect()
        }
    }
    /**
     * The cold-start connect: the last-used machine (still saved) connects through the normal plan before any probe,
     * while nothing else connects or prompts and a network is up. Returns its id, attempt and epoch; null otherwise.
     */
    private fun connectLastUsedNow(): Triple<String, Job, Long>? {
        if (!autoConnectPending || !foreground || !networkAvailable || _working.value) return null
        if (_sshLogin.value != null || _sshHostKey.value != null) return null
        if (state.value.connection in setOf(ConnectionStatus.Connected, ConnectionStatus.Connecting, ConnectionStatus.Reconnecting)) return null
        val lastUsedId = prefs.getString(LAST_ENVIRONMENT, null) ?: return null
        val environment = _environments.value.firstOrNull { it.id == lastUsedId }?.takeIf { !signInRejected(it.id) } ?: return null
        val attempt = startConnect(environment, quiet = true) ?: return null
        return Triple(environment.id, attempt, connectionEpoch)
    }

    private suspend fun learnRoutes(hints: RouteHints) {
        try {
            initialized.await()
            vaultMutex.withLock {
                val id = hints.environmentId
                val updated = applyRouteHints(_environments.value, hints)
                if (updated == null) {
                    // SSH pairing saves the machine after its connect: keep the hints until then.
                    if (_environments.value.none { it.id == id }) {
                        if (id !in unsavedHints && unsavedHints.size >= 4) unsavedHints.clear()
                        unsavedHints[id] = (unsavedHints[id].orEmpty() + hints).takeLast(4)
                    }
                    return@withLock
                }
                save { saved -> applyRouteHints(saved, hints) ?: saved }
                val routes = _environments.value.first { it.id == id }.routes
                selectedEnvironment?.takeIf { it.id == id }?.let { selectedEnvironment = it.copy(routes = routes) }
                resumeEnvironment?.takeIf { it.id == id }?.let { resumeEnvironment = it.copy(routes = routes) }
                liveEnvironment?.takeIf { it.id == id }?.let { liveEnvironment = it.copy(routes = routes) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Learning is best effort; the plan keeps the routes it knows. */ }
    }

    /** Leaving an SSH session whose login was typed, not saved, could not fall back to it if the other routes failed. */
    private fun canLeaveRoute(saved: SavedEnvironment): Boolean =
        state.value.activeRoute?.kind != RouteKind.Ssh || (saved.ssh != null && saved.sshInput().hasSavedLogin())

    /** Watches for a better route while the foreground connection is on a route its plan ranks lower. */
    private fun refreshRouteMonitor() {
        val current = state.value
        val active = current.activeRoute
        val saved = current.environment?.id?.let { id -> _environments.value.firstOrNull { it.id == id } }
        routeMonitor.watch(if (foreground && current.connection == ConnectionStatus.Connected && active != null && saved != null && canLeaveRoute(saved))
            RouteWatch(saved.id, active, usableRoutes(saved.candidateRoutes(), cellularOnly), saved.allowInsecureHttp) else null)
    }

    /** A switch is a disconnect plus connect: only when nothing in flight could be abandoned or cut off. */
    private fun idleForRouteSwitch(): Boolean = foreground && !_working.value && _sshLogin.value == null && _sshHostKey.value == null &&
        mutationsInFlight.get() == 0 && client.isIdleForRouteSwitch() &&
        fileDownloads.state.value.values.none { it.status == com.tajchert.trefoil.downloads.DownloadStatus.Downloading } &&
        screenSessions.state.value.target == null

    /** Reconnects through the plan from [route]; a route that does not end up active goes on cooldown. */
    private fun switchRoute(watch: RouteWatch, route: EnvironmentRoute) {
        val current = state.value
        val saved = _environments.value.firstOrNull { it.id == watch.environmentId } ?: return
        if (current.connection != ConnectionStatus.Connected || current.environment?.id != saved.id || !idleForRouteSwitch()) return
        val attempt = connectionAction("Could not switch to a faster connection. Reconnect to refresh.") {
            connectThroughPlan(saved, startAt = route, interactive = false)
        }
        val epoch = connectionEpoch
        viewModelScope.launch {
            attempt.join()
            if (epoch != connectionEpoch) return@launch
            val active = state.value.activeRoute
            if (state.value.connection != ConnectionStatus.Connected || active == null || !sameRoute(active, route)) routeMonitor.switchFailed(saved.id, route)
        }
    }

    /** An established connection ended without this view model asking for it. */
    private fun connectionDropped(environmentId: String?) {
        val live = liveEnvironment ?: return
        liveEnvironment = null
        val stable = liveSince?.let { android.os.SystemClock.elapsedRealtime() - it >= STABLE_CONNECTION_MS } == true
        liveSince = null
        val afterNetworkChange = networkChangeEpoch == connectionEpoch
        networkChangeEpoch = null
        if (live.id != environmentId || !(foreground || keepAlive) || _working.value || _sshLogin.value != null) return
        scheduleAutoReconnect(live, when { afterNetworkChange -> ReconnectStart.Now; stable -> ReconnectStart.Soon; else -> ReconnectStart.Backoff })
    }

    /** The first attempt of a reconnect episode: at once (a network change or return), soon (a stable connection was lost), after the backoff, or after the first long wait. */
    private enum class ReconnectStart { Now, Soon, Backoff, Long }

    /** A reconnect episode for this machine is active and no later connection action made it obsolete. */
    private fun episodeRunsFor(environmentId: String) =
        autoReconnectJob?.isActive == true && autoReconnectEpoch == connectionEpoch && autoReconnectEnvironment?.id == environmentId

    /**
     * One reconnect episode through the plan, attempts after [AUTO_RECONNECT_BACKOFF_MS] (see [ReconnectStart] for the
     * first), then in the foreground only, and without a failure notice each time, after [LONG_RECONNECT_WAIT_MS]. It only
     * re-reads (connect never replays a mutation) and stops at success, a user action or pause (epoch change), a forgotten
     * machine, a rejected sign-in ([authRejected]), an SSH prompt, a changed SSH host key, or offline. [replacement] is the running automatic attempt
     * that took an episode's place (an update's nudge, the return to the app): the episode goes on if that fails.
     */
    private fun scheduleAutoReconnect(environment: SavedEnvironment, start: ReconnectStart, replacement: Job? = null) {
        autoReconnectJob?.cancel(); autoReconnectJob = null
        // A rejected sign-in only gets worse with retries: the user pairs again or connects on purpose.
        if (signInRejected(environment.id)) { if (reconnectWhenOnline?.id == environment.id) reconnectWhenOnline = null; return }
        if (!networkAvailable && replacement == null) { reconnectWhenOnline = environment; return }
        reconnectWhenOnline = null
        var epoch = connectionEpoch
        // Only the active episode writes these: a cancelled one stops at its next suspension, before any write.
        autoReconnectEnvironment = environment; autoReconnectWaiting = replacement == null; autoReconnectLong = false; autoReconnectEpoch = epoch
        val short = when (start) {
            ReconnectStart.Now -> listOf(0L) + AUTO_RECONNECT_BACKOFF_MS.drop(1)
            ReconnectStart.Soon -> listOf(STABLE_RECONNECT_WAIT_MS.random()) + AUTO_RECONNECT_BACKOFF_MS
            ReconnectStart.Backoff -> AUTO_RECONNECT_BACKOFF_MS
            ReconnectStart.Long -> emptyList()
        }
        fun ended() = epoch != connectionEpoch || changedHostKeyEpoch == epoch || _sshHostKey.value != null || _sshLogin.value != null || signInRejected(environment.id) ||
            (state.value.connection == ConnectionStatus.Connected && state.value.environment?.id == environment.id)
        val long = generateSequence(LONG_RECONNECT_WAIT_MS.first) { (it * 2).coerceAtMost(LONG_RECONNECT_WAIT_MS.last) }
        autoReconnectJob = viewModelScope.launch {
            if (replacement != null) {
                replacement.join()
                if (ended()) return@launch
                if (!networkAvailable) { reconnectWhenOnline = environment; return@launch }
            }
            for ((index, wait) in (short.asSequence() + long).withIndex()) {
                val silent = index >= short.size
                if (silent && !foreground) return@launch
                autoReconnectWaiting = true; autoReconnectLong = silent
                delay(wait)
                autoReconnectWaiting = false
                if (!(foreground || keepAlive) || epoch != connectionEpoch || _sshLogin.value != null || _environments.value.none { it.id == environment.id } ||
                    signInRejected(environment.id)) return@launch
                if (!networkAvailable) { reconnectWhenOnline = environment; return@launch }
                val attempt = connectionAction("Connection lost. Check the network and server, then reconnect.", ConnectionKind.Saved, silent) {
                    connectThroughPlan(environment, interactive = false)
                }
                epoch = connectionEpoch; autoReconnectEpoch = epoch
                attempt.join()
                if (ended()) return@launch
            }
        }
    }

    /**
     * The default network is [handle] (`Network.getNetworkHandle`). Regaining one resumes a pending reconnect at once. A
     * change pings the live connection, whose socket may still be bound to the old network: silence while the machine answers
     * on any of its routes (or for [LINK_CHECK_TIMEOUT_MS]) drops it and the plan reconnects without the first backoff. It
     * also checks for a better route.
     */
    fun onDefaultNetwork(handle: Long) {
        // Network callbacks can be the first thing the app runs after deep sleep.
        portForwards.checkDeadlines()
        val changed = networkKnown && defaultNetwork != handle
        val wasCellular = cellularOnly
        if (defaultNetwork != handle) cellularOnly = null
        networkKnown = true; defaultNetwork = handle; networkAvailable = true
        if (changed) client.networkChanged()
        if (!(foreground || keepAlive)) return
        reconnectWhenOnline?.let { scheduleAutoReconnect(it, ReconnectStart.Now); return }
        // The episode was waiting for a network like this one.
        if (changed && autoReconnectJob?.isActive == true && autoReconnectWaiting && autoReconnectEpoch == connectionEpoch)
            autoReconnectEnvironment?.let { scheduleAutoReconnect(it, ReconnectStart.Now); return }
        if (changed && state.value.connection == ConnectionStatus.Connected) {
            verifyLink()
            if (foreground) {
                // Plain cellular stopped the watch; rebuild it before asking, or the check waits for the next interval.
                if (wasCellular == true) refreshRouteMonitor()
                routeMonitor.requestCheck(networkChanged = true)
            }
        }
    }

    /** A failed check fails the connection inside the client; [connectionDropped] then reconnects through the plan. */
    private fun verifyLink(resumed: Boolean = false) {
        val epoch = connectionEpoch
        networkChangeEpoch = epoch
        val saved = state.value.environment?.id?.let { id -> _environments.value.firstOrNull { it.id == id } }
        val routes = if (saved != null && canLeaveRoute(saved)) usableRoutes(saved.candidateRoutes(), cellularOnly) else emptyList()
        linkCheckJob?.cancel()
        linkCheckJob = viewModelScope.launch {
            // A pong keeps this connection and its route; a later drop waits the normal backoff.
            val answered = if (resumed) client.verifyResumedLink(LINK_CHECK_TIMEOUT_MS) else linkChecks.verifyLinkAfterNetworkChange(LINK_CHECK_TIMEOUT_MS, routes)
            if (answered && networkChangeEpoch == epoch) networkChangeEpoch = null
        }
    }

    /** Network [handle] stopped being the default; only the current default going away means offline. */
    fun onDefaultNetworkLost(handle: Long) {
        portForwards.checkDeadlines()
        if (defaultNetwork == handle) { defaultNetwork = null; networkAvailable = false; cellularOnly = null }
    }

    /** The transports of the default network [handle]: plain cellular leaves out routes that cannot work there. */
    fun onDefaultNetworkTransports(handle: Long, plainCellular: Boolean) {
        if (defaultNetwork != handle || cellularOnly == plainCellular) return
        val wasCellular = cellularOnly
        cellularOnly = plainCellular
        if (wasCellular == true) client.networkChanged()
        refreshRouteMonitor()
        // The same network gained a local transport (or VPN): its private routes may answer now.
        if (wasCellular == true && foreground && state.value.connection == ConnectionStatus.Connected) routeMonitor.requestCheck(networkChanged = true)
    }

    /** Coalesces keep-alive checks to after the current main-thread work, so transient states never stop the service. */
    private fun postKeepAliveCheck() {
        if (keepAliveCheckPosted) return
        keepAliveCheckPosted = true
        viewModelScope.launch(Dispatchers.Main) { keepAliveCheckPosted = false; checkKeepAlive() }
    }

    private fun downloadRunning() =
        fileDownloads.state.value.values.any { it.status == com.tajchert.trefoil.downloads.DownloadStatus.Downloading }

    /** The one place that starts, updates or stops the keep-alive service, from the current state. */
    private fun checkKeepAlive() {
        // After deep sleep a hold may be past its deadline; ending it runs this check again from the change.
        if (portForwards.checkDeadlines()) return
        val current = state.value
        val reconnectPending = autoReconnectJob?.isActive == true || reconnectWhenOnline != null ||
            // A drop that [connectionDropped] has not handled yet may still start a reconnect.
            liveEnvironment != null ||
            // An attempt that replaces a kept connection (reconnect, route or machine switch); a first connect does not start it.
            (keepAlive && _working.value)
        // A forward opened in an external browser holds the connection while it lives (setting off or not); it never
        // holds a reconnect, since nothing restarts a forward after a drop.
        val forwardHold = portForwards.externalForwards.value.isNotEmpty() && current.connection == ConnectionStatus.Connected
        // A running download holds the connection too, for as long as it runs; a drop cancels it, so it never holds a reconnect.
        val downloadHold = downloadRunning() && current.connection == ConnectionStatus.Connected
        val wanted = !keepAliveLatched &&
            (keepAliveWanted(_keepConnected.value, current.connection, reconnectPending) || forwardHold || downloadHold)
        if (!wanted) keepAliveRefused = false
        // Keeps the shown name while the client has no environment, so fallbacks never flap the notification.
        val machine = current.environment?.name ?: keepAliveMachine ?: liveEnvironment?.name ?: reconnectWhenOnline?.name ?: selectedEnvironment?.name ?: "your machine"
        val reconnecting = current.connection != ConnectionStatus.Connected
        val changed = machine != keepAliveMachine || reconnecting != keepAliveReconnecting
        when (keepAliveStep(wanted, keepAlive, foreground, keepAliveRefused, changed)) {
            KeepAliveStep.Start -> {
                val started = try { keepAliveControl.start(getApplication(), machine, reconnecting) } catch (_: Exception) { false }
                if (started) { keepAliveMachine = machine; keepAliveReconnecting = reconnecting; _keepAliveActive.value = true }
                else { keepAliveRefused = true; stopKeepAlive(releaseBackground = true) }
            }
            KeepAliveStep.Update -> {
                // A running service only replaces its notification; a failure there leaves it running as it was.
                val updated = try { keepAliveControl.start(getApplication(), machine, reconnecting) } catch (_: Exception) { false }
                if (updated) { keepAliveMachine = machine; keepAliveReconnecting = reconnecting }
            }
            KeepAliveStep.Stop -> stopKeepAlive(releaseBackground = true)
            KeepAliveStep.None -> {}
        }
    }

    /** Stops the service; in the background [releaseBackground] then applies the rules of a pause without keep-alive. */
    private fun stopKeepAlive(releaseBackground: Boolean) {
        val wasActive = keepAlive
        _keepAliveActive.value = false; keepAliveMachine = null; keepAliveReconnecting = false
        if (wasActive) try { keepAliveControl.stop(getApplication()) } catch (_: Exception) {}
        if (wasActive && releaseBackground && !foreground) releaseInBackground()
    }

    override fun onCleared() {
        flushComposerDrafts() // on the store's own scope; viewModelScope is already cancelled
        cloudflareDictation.close() // releases the microphone and drops unsent audio
        // Nothing observes the connection after this, so no alert could be cleared any more.
        agentAlerts.cancelAll()
        if (keepAlive) { _keepAliveActive.value = false; try { keepAliveControl.stop(getApplication()) } catch (_: Exception) {} }
        widgetSync.close()
        probeJob?.cancel()
        screenSessions.close()
        tunnelMonitor?.cancel()
        val closing = tunnel; tunnel = null
        if (closing != null) Thread({ closing.close() }, "trefoil-ssh-cleanup").apply { isDaemon = true; start() }
        // Taken now, written on the cache's own scope; nothing is captured after it.
        shellCacheWriter.close(state.value.environment?.id)
        threadDiskCache.close()
        client.close()
    }

    private companion object {
        const val LAST_ENVIRONMENT = "lastEnvironmentId"
        const val KEEP_CONNECTED = "keepConnectedInBackground"
        const val AGENT_NOTIFICATIONS = "agentNotifications"
        const val AGENT_NOTIFICATIONS_ONLY_WHEN_NEEDED = "agentNotificationsOnlyWhenNeeded"
        const val HIDE_TEST_FILES = "changesHideTestFiles"
        const val DIFF_IGNORE_WHITESPACE = "diffIgnoreWhitespace"
        const val DIFF_START_COLLAPSED = "diffStartCollapsed"
        const val HIDE_VIEWED_FILES = "prHideViewedFiles"
        const val LIMIT_ARC_ORDER = "limitArcOrder"
        const val SSH_FAILURE = "SSH connection failed. Check the address, login and running T3 server."
    }
}


/** Starts and stops the keep-alive service; [ServiceKeepAliveControl] in production. */
internal interface KeepAliveControl {
    /** The service is in the foreground. */
    val running: StateFlow<Boolean>
    /** An accepted start has not reached the service yet. */
    val starting: StateFlow<Boolean>
    /** Starts the service or updates its notification; false when the OS refuses the start. */
    fun start(context: Context, machineName: String, reconnecting: Boolean): Boolean
    fun stop(context: Context)
}

internal object ServiceKeepAliveControl : KeepAliveControl {
    override val running get() = ConnectionKeepAlive.running
    override val starting get() = ConnectionKeepAlive.starting
    override fun start(context: Context, machineName: String, reconnecting: Boolean) = ConnectionKeepAlive.start(context, machineName, reconnecting)
    override fun stop(context: Context) = ConnectionKeepAlive.stop(context)
}

/**
 * The keep-alive service should run: opted in, and a connection is live or being re-established. A plain first
 * Connecting is not enough; [reconnectPending] covers attempts that continue a kept connection.
 */
internal fun keepAliveWanted(enabled: Boolean, connection: ConnectionStatus, reconnectPending: Boolean): Boolean =
    enabled && (reconnectPending || connection == ConnectionStatus.Connected || connection == ConnectionStatus.Reconnecting)

internal enum class KeepAliveStep { Start, Update, Stop, None }

/**
 * What to do with the service. It starts only in the foreground (Android forbids background starts), never again after
 * a refused start; a running service updates its notification when [changed] (also in the background, no new start);
 * it stops as soon as it is no longer [wanted].
 */
internal fun keepAliveStep(wanted: Boolean, active: Boolean, foreground: Boolean, refused: Boolean, changed: Boolean): KeepAliveStep = when {
    !wanted -> if (active) KeepAliveStep.Stop else KeepAliveStep.None
    active -> if (changed) KeepAliveStep.Update else KeepAliveStep.None
    foreground && !refused -> KeepAliveStep.Start
    else -> KeepAliveStep.None
}

internal enum class PlanOutcome { Connected, NeedsSshLogin }

/** The machine was forgotten while connecting: the whole connection plan stops, no route may connect for it. */
internal class MachineRemovedException : Exception("This machine was removed while connecting")
/** The cold-start connect found its machine unreachable; it ends without a notice. */
private class QuietStartupFailure(val environmentId: String) : Exception("Machine unreachable")
/**
 * The threads that settle pending launches of the shown machine: only rows the current connection's shell confirmed
 * ([ClientState.shellLive]); null while connecting or showing cached or retained rows, which may list a deleted thread.
 */
internal fun launchEvidence(state: ClientState): Pair<String, Set<String>>? =
    state.environment?.id?.takeIf { state.connection == ConnectionStatus.Connected && state.shellLive }?.let { it to state.threads.mapTo(HashSet()) { t -> t.id } }
/** A direct connect that never got as far as a successful session check, for reachability reasons only ([ConnectFailure]). */
internal fun Exception.isUnreachableFailure(): Boolean = this is PairingException && failure == ConnectFailure.Unreachable
/** The host rejected the saved sign-in: the same token fails on every route, so only pairing again can help. */
internal fun Exception.isAuthRejectedFailure(): Boolean = this is PairingException && failure == ConnectFailure.AuthRejected
/** [this] failure, unless only [other] is the host's rejection of the saved sign-in: that needs the user, so it is reported. */
internal fun Exception?.orRejection(other: Exception?): Exception? = if (this?.isAuthRejectedFailure() != true && other?.isAuthRejectedFailure() == true) other else this

/** Every route before SSH failed, SSH is the last option and its login is not saved. */
internal class SshLoginRequired(val input: SshConnectionInput) : Exception("SSH login required")

internal fun SshConnectionInput.hasSavedLogin(): Boolean = when (authMethod) {
    SshAuthMethod.Password -> password.isNotEmpty()
    SshAuthMethod.PrivateKey -> privateKey.isNotEmpty()
}

private fun routeLabel(kind: RouteKind) = when (kind) {
    RouteKind.Lan -> "local network"
    RouteKind.Tailnet -> "Tailscale"
    RouteKind.Public -> "HTTPS address"
    RouteKind.Ssh -> "SSH"
    RouteKind.Tunnel -> "T3 Connect tunnel"
}

/** "Trying local network…", or "Trying local network, then T3 Connect tunnel…" for a run of several kinds. */
internal fun routeStage(routes: List<EnvironmentRoute>): String =
    "Trying " + routes.map { routeLabel(it.kind) }.distinct().joinToString(", then ") + "…"

/**
 * Walks [plan] in order: each run of direct routes goes to [direct] in one call; an Ssh step runs [ssh] when
 * [sshLoginSaved]. Without a saved login SSH is skipped when a later route exists, and as the last option the walk
 * returns [PlanOutcome.NeedsSshLogin]. A failed step continues with the next; SSH host key problems (the user's decision)
 * and a machine removed meanwhile stop the walk. When every step fails, the host's rejection of the saved sign-in is
 * thrown if any step got one (the user must pair again, whatever a later route said), else the last failure.
 */
internal suspend fun walkConnectionPlan(
    plan: List<EnvironmentRoute>,
    sshLoginSaved: Boolean,
    stage: (String) -> Unit,
    direct: suspend (List<EnvironmentRoute>) -> Unit,
    ssh: suspend () -> Unit,
): PlanOutcome {
    if (plan.isEmpty()) throw PairingException("This machine has no saved address. Pair it again.")
    var failure: Exception? = null
    var index = 0
    while (index < plan.size) {
        currentCoroutineContext().ensureActive()
        if (plan[index].kind == RouteKind.Ssh) {
            index++
            if (!sshLoginSaved) { if (index < plan.size) continue else return PlanOutcome.NeedsSshLogin }
            try { ssh(); return PlanOutcome.Connected }
            catch (e: CancellationException) { throw e }
            catch (e: SshHostKeyException) { throw e }
            catch (e: MachineRemovedException) { throw e }
            catch (e: Exception) { failure = e.orRejection(failure) }
        } else {
            val run = plan.drop(index).takeWhile { it.kind != RouteKind.Ssh }
            index += run.size
            stage(routeStage(run))
            try { direct(run); return PlanOutcome.Connected }
            catch (e: CancellationException) { throw e }
            catch (e: MachineRemovedException) { throw e }
            catch (e: Exception) { failure = e.orRejection(failure) }
        }
    }
    throw failure ?: PairingException("Could not connect")
}

/** Hints applied to the matching saved machine, or null when they change nothing (and nothing needs writing). */
internal fun applyRouteHints(environments: List<SavedEnvironment>, hints: RouteHints): List<SavedEnvironment>? {
    val current = environments.firstOrNull { it.id == hints.environmentId } ?: return null
    val updated = current.withRouteHints(hints)
    return if (updated == current) null else environments.map { if (it.id == current.id) updated else it }
}

/** The vault's learned routes and pin for the same machine win over this copy's (re-pairing, or a copy older than the vault). */
internal fun SavedEnvironment.withLearnedRoutesOf(environments: List<SavedEnvironment>): SavedEnvironment =
    environments.firstOrNull { it.id == id }?.let { copy(routes = it.routes, pinned = it.pinned) } ?: this

/**
 * A saved machine reconnected as [configured], a copy taken before the network attempt: its SSH profile applies, and its
 * name when the attempt changed it from [nameAtStart] (else a rename made meanwhile stands), while routes, pin, LAN HTTP
 * consent and token stay the vault's current ones (a revoked consent is never granted again), and a machine forgotten
 * meanwhile is not re-created.
 */
internal fun List<SavedEnvironment>.withReconnected(configured: SavedEnvironment, nameAtStart: String? = null): List<SavedEnvironment> = map { stored ->
    if (stored.id != configured.id) stored
    else configured.copy(name = if (configured.name == nameAtStart) stored.name else configured.name,
        routes = stored.routes, pinned = stored.pinned, allowInsecureHttp = stored.allowInsecureHttp).withTokenOf(stored)
}

/**
 * Settles composer drafts around [ThreadDraftController]'s sends. An accepted reply clears the thread's Reply draft
 * unless it was edited while the send was in flight. A launch first records its ids on the NewThread draft (so a
 * relaunch after an uncertain outcome, even after a restart, reuses them) and, once accepted, clears the draft
 * unless it was edited since. Failed or uncertain sends keep the drafts.
 */
internal class ComposerDraftSettlingClient(private val inner: TrefoilClient, private val store: ComposerDraftStore) : TrefoilClient by inner {
    override suspend fun sendMessage(text: String) = settling(text) { inner.sendMessage(text) }
    override suspend fun sendMessage(text: String, mode: FollowUpMode) = settling(text) { inner.sendMessage(text, mode) }
    override suspend fun sendMessage(text: String, mode: FollowUpMode?, attachments: List<UploadedAttachment>) = settling(text) { inner.sendMessage(text, mode, attachments) }

    private suspend fun settling(text: String, send: suspend () -> Unit) {
        val state = inner.state.value
        val key = state.environment?.id?.let { environment -> state.selectedThreadId?.let { ComposerDraftKey.Reply(environment, it) } }
        // Only a draft that holds exactly the sent text may be cleared by its ack.
        val revision = key?.let { store.revisionIfText(it, text) }
        send()
        if (key != null && revision != null) store.clearIfUnchanged(key, revision)
    }

    /**
     * Picks the launch identity after the stored drafts are loaded: a pending launch of the same text is resent
     * with its ids (the server replays it). A pending launch of different text is not reused, since the server would
     * replay the original and drop the new prompt: once its thread is listed it settles and the new text launches
     * with fresh ids, otherwise this fails without dispatching. The identity is persisted before dispatch; if that
     * write fails the launch still goes out (fail open: only a retry after a restart loses its identity).
     */
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String): String = launchThread(draft, firstMessage, emptyList())
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String, attachments: List<UploadedAttachment>): String {
        suspend fun launch(next: ThreadDraft) = if (attachments.isEmpty()) inner.launchThread(next, firstMessage) else inner.launchThread(next, firstMessage, attachments)
        val environment = inner.state.value.environment?.id ?: return launch(draft)
        val key = ComposerDraftKey.NewThread(environment, draft.projectId)
        store.awaitLoaded()
        var launch = draft
        var resend = false
        val pending = store.get(key)?.pendingLaunch
        if (pending != null && ComposerDraftStore.sameSubmission(pending.text, firstMessage)) {
            launch = draft.copy(threadId = pending.threadId, commandId = pending.commandId); resend = true
        } else if (pending != null) {
            val state = inner.state.value
            if (state.connection != ConnectionStatus.Connected || !state.shellLive || state.environment?.id != environment || state.threads.none { it.id == pending.threadId })
                throw IllegalStateException(UNCONFIRMED_LAUNCH)
            store.settleLaunched(environment, pending.threadId)
            if (draft.threadId == pending.threadId || draft.commandId == pending.commandId)
                launch = draft.copy(threadId = UUID.randomUUID().toString(), commandId = UUID.randomUUID().toString())
        }
        store.recordLaunch(key, launch.threadId, launch.commandId, firstMessage)
        val id = try { launch(launch) }
        catch (e: CancellationException) { throw e }
        catch (e: UncertainOutcomeException) { throw e }
        catch (e: Exception) { if (!resend) store.dropLaunch(key, launch.commandId); throw e }
        store.settleLaunched(environment, launch.threadId)
        return id
    }

    private companion object {
        const val UNCONFIRMED_LAUNCH = "An earlier start of this draft is not confirmed yet. Reconnect so it can be checked, send the original prompt again, or discard the draft."
    }
}

private const val FORK_UNCERTAIN = "Could not confirm fork. Reconnect and check the thread list before trying again."

/** Counts the mutations [ThreadDraftController] sends, so a route switch can wait for them to settle. */
internal class MutationTrackingClient(private val inner: TrefoilClient, private val inFlight: AtomicInteger) : TrefoilClient by inner {
    override suspend fun sendMessage(text: String) = inFlight.tracked { inner.sendMessage(text) }
    override suspend fun sendMessage(text: String, mode: FollowUpMode) = inFlight.tracked { inner.sendMessage(text, mode) }
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String) = inFlight.tracked { inner.launchThread(draft, firstMessage) }
    override suspend fun sendMessage(text: String, mode: FollowUpMode?, attachments: List<UploadedAttachment>) = inFlight.tracked { inner.sendMessage(text, mode, attachments) }
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String, attachments: List<UploadedAttachment>) = inFlight.tracked { inner.launchThread(draft, firstMessage, attachments) }
    override suspend fun setRuntimeMode(mode: RuntimeMode) = inFlight.tracked { inner.setRuntimeMode(mode) }
    override suspend fun setModel(model: ModelOption) = inFlight.tracked { inner.setModel(model) }
    override suspend fun setModelOption(id: String, value: Any) = inFlight.tracked { inner.setModelOption(id, value) }
    override suspend fun setModelFavorite(key: ModelKey, favorite: Boolean) = inFlight.tracked { inner.setModelFavorite(key, favorite) }
}

internal inline fun <T> AtomicInteger.tracked(block: () -> T): T {
    incrementAndGet()
    try { return block() } finally { decrementAndGet() }
}

/** [state] with a view-model [notice] shown as its error and local [working] as busy; [state] itself when neither applies. */
/** True for a deleted thread and for one the server no longer hands out (it does not say which). */
internal const val THREAD_GONE = "This thread is no longer available"

internal fun withUiOverlays(state: ClientState, notice: String?, working: Boolean): ClientState =
    if (notice == null && !working) state else state.copy(error = notice ?: state.error, busy = working || state.busy)
