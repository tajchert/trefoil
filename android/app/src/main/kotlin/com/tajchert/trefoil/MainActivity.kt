package com.tajchert.trefoil

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import com.tajchert.trefoil.core.model.selectedHandoff
import com.tajchert.trefoil.ui.shell.keyboardShortcutGroups
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tajchert.trefoil.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import android.net.Uri
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.activity.enableEdgeToEdge
import com.tajchert.trefoil.ui.adaptive.ProvideWindowFold
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import com.tajchert.trefoil.ui.diff.ChangesUi
import com.tajchert.trefoil.ui.diff.DiffFoldPreference
import com.tajchert.trefoil.ui.diff.LocalDiffFoldPreference
import com.tajchert.trefoil.ui.pr.PullRequestUi
import com.tajchert.trefoil.ui.ComposerDraftUi
import com.tajchert.trefoil.ui.ForkUi
import com.tajchert.trefoil.ui.LocalAppVersion
import com.tajchert.trefoil.ui.appVersionLine
import com.tajchert.trefoil.ui.MachineEdits
import com.tajchert.trefoil.ui.ComposerCommandsUi
import com.tajchert.trefoil.ui.PromptSuggestionUi
import com.tajchert.trefoil.ui.SideChatUi
import com.tajchert.trefoil.ui.ThreadWorkspaceUi
import com.tajchert.trefoil.ui.addproject.ProjectAddUi
import com.tajchert.trefoil.ui.TrefoilApp
import com.tajchert.trefoil.ui.LocalCommandOutputStream
import com.tajchert.trefoil.ui.LocalMcpSettings
import com.tajchert.trefoil.ui.LocalMcpSignIn
import com.tajchert.trefoil.ui.LocalSetupRetry
import com.tajchert.trefoil.ui.setupRetryUi
import com.tajchert.trefoil.ui.LocalPastedKeys
import com.tajchert.trefoil.ui.LocalQueuedSkillRestart
import com.tajchert.trefoil.ui.LocalRequestCards
import com.tajchert.trefoil.ui.QueuedSkillRestartUi
import com.tajchert.trefoil.ui.McpSettingsActions
import com.tajchert.trefoil.ui.McpSettingsSheet
import com.tajchert.trefoil.ui.LocalProviderUpdate
import com.tajchert.trefoil.ui.LocalServerUpdate
import com.tajchert.trefoil.ui.ProviderUpdateActions
import com.tajchert.trefoil.ui.ProviderUpdateUi
import com.tajchert.trefoil.ui.ServerUpdateActions
import com.tajchert.trefoil.ui.ServerUpdateUi
import com.tajchert.trefoil.ui.mcpSettingsAccess
import com.tajchert.trefoil.ui.ComposerAttachmentsUi
import com.tajchert.trefoil.ui.LocalComposerAttachments
import com.tajchert.trefoil.ui.LocalVoiceDictation
import com.tajchert.trefoil.ui.TrefoilTheme
import com.tajchert.trefoil.ui.VoiceDictationUi
import com.tajchert.trefoil.ui.VoiceSettingsSheet
import com.tajchert.trefoil.ui.MicrophoneBlockedDialog
import com.tajchert.trefoil.voice.DictationState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.CompositionLocalProvider
import com.tajchert.trefoil.ui.issues.IssuesUi
import com.tajchert.trefoil.notifications.AgentAlertNotifier
import com.tajchert.trefoil.notifications.OpenThreadRequest
import com.tajchert.trefoil.ui.FileDownloadUi
import com.tajchert.trefoil.downloads.CompletedDownload
import com.tajchert.trefoil.downloads.DownloadFileActions
import android.widget.Toast

class MainActivity : ComponentActivity() {
    private var usageRequest by mutableStateOf<Pair<Long, UsageWidgetTab>?>(null)
    private fun handleUsageIntent(intent: Intent?) {
        parseUsageWidgetIntent(intent)?.let { usageRequest = ((usageRequest?.first ?: 0) + 1) to it }
    }
    private var pairLinkRequest by mutableStateOf<Pair<Long, String>?>(null)
    private fun handlePairLinkIntent(intent: Intent?) {
        val link = parsePairLinkIntent(intent) ?: return
        pairLinkRequest = ((pairLinkRequest?.first ?: 0) + 1) to link
        // The link is a single-use credential: drop it from the activity intent so nothing can replay it.
        setIntent(Intent(Intent.ACTION_MAIN))
    }
    private fun handleOpenThreadIntent(intent: Intent?) {
        val request = parseOpenThreadIntent(intent, AgentAlertNotifier.tapToken(this)) ?: return
        // Held by the view model, so a cold start (machines still loading) or a rotation while the machine connects keeps it.
        model.openThreadFromNotification(request)
        // Consumed once: recreation or a later resume must not reopen the thread.
        setIntent(Intent(Intent.ACTION_MAIN))
    }
    /** A text, link or image share from another app (validated in share/IncomingShare.kt); consumed once like the other intents. */
    private fun handleShareIntent(intent: Intent?) {
        if (!model.incomingShares.offerFrom(this, intent)) return
        setIntent(Intent(Intent.ACTION_MAIN))
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsageIntent(intent)
        handlePairLinkIntent(intent)
        handleOpenThreadIntent(intent)
        handleShareIntent(intent)
    }
    /** The system Keyboard Shortcut Helper (Meta+/) lists the same table the app dispatches from. */
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        data += keyboardShortcutGroups()
    }
    private val model: TrefoilViewModel by viewModels()
    private val fileActions by lazy { DownloadFileActions(this) }
    private fun openDownloaded(file: CompletedDownload, install: Boolean = false, share: Boolean = false) {
        try {
            if ((install || file.isApk && !share) && !fileActions.canInstallPackages()) {
                Toast.makeText(this, "Allow installs for Trefoil, then return and tap Install.", Toast.LENGTH_LONG).show()
                startActivity(fileActions.unknownSourcesIntent())
            } else startActivity(when { share -> fileActions.shareIntent(file); install -> fileActions.installIntent(file); else -> fileActions.openIntent(file) })
        } catch (_: Exception) { Toast.makeText(this, "Could not open this download. Check that the file is still available.", Toast.LENGTH_LONG).show() }
    }
    /** Default-network changes in the foreground (and in the background while keep-alive runs): a better-route or link check, or a pending reconnect once online. */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { model.onDefaultNetwork(network.networkHandle) }
        override fun onLost(network: Network) { model.onDefaultNetworkLost(network.networkHandle) }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            model.onDefaultNetworkTransports(network.networkHandle, capabilities.isPlainCellular())
        }
    }
    private var networkCallbackRegistered = false
    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        // Too many callbacks or a missing permission: route checks still run every minute.
        networkCallbackRegistered = try { connectivity.registerDefaultNetworkCallback(networkCallback, Handler(Looper.getMainLooper())); true }
        catch (_: RuntimeException) { false }
    }
    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) } catch (_: RuntimeException) {}
        networkCallbackRegistered = false
    }
    private val notificationPermission: androidx.activity.result.ActivityResultLauncher<String> = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Denied changes nothing else: the keep-alive service still runs, and Android only hides its notifications.
        permissionRequests.finished()
    }
    /** Every permission request (notifications and the microphone) goes through here, so the app never opens two dialogs at once. */
    private val permissionRequests: SinglePermissionRequest = SinglePermissionRequest { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    private fun notificationPermissionGranted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun requestNotificationPermission() {
        if (notificationPermissionGranted()) return
        // A toggle's request counts as the one-time request too, once its dialog actually opened.
        if (permissionRequests.request()) uiPrefs.edit().putBoolean(AGENT_NOTIFICATION_PERMISSION_ASKED, true).apply()
    }
    private val uiPrefs by lazy { getSharedPreferences("trefoil.ui", MODE_PRIVATE) }
    /** What a mic tap does once RECORD_AUDIO is granted; dropped on denial and with the activity (a rotation asks for a new tap). */
    private var pendingMicrophoneAction: (() -> Unit)? = null
    private val microphonePermission: androidx.activity.result.ActivityResultLauncher<String> = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionRequests.finished()
        val action = pendingMicrophoneAction
        pendingMicrophoneAction = null
        when {
            granted -> action?.invoke()
            shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) -> Toast.makeText(this, "Allow microphone access to dictate.", Toast.LENGTH_LONG).show()
            // Denied for good (or Android no longer asks): only the app's system settings can turn it on.
            else -> microphoneBlocked = true
        }
    }
    /** Shows the "Microphone is off" dialog with its Open settings action. */
    private var microphoneBlocked by mutableStateOf(false)
    /** A mic tap while a permission dialog shows is dropped (the shared [permissionRequests]). */
    private fun withMicrophone(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { action(); return }
        if (permissionRequests.request { microphonePermission.launch(Manifest.permission.RECORD_AUDIO) }) pendingMicrophoneAction = action
    }
    private fun openAppSettings() {
        try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        catch (_: android.content.ActivityNotFoundException) { Toast.makeText(this, "Open Settings › Apps › Trefoil › Permissions to allow the microphone.", Toast.LENGTH_LONG).show() }
    }
    /**
     * Agent notifications are on by default, so on Android 13+ the permission is asked once without a toggle: the first time a
     * machine is connected while the setting is on and the permission is missing. Denial changes nothing else.
     */
    private fun askNotificationPermissionOnce() {
        if (!shouldAskAgentNotificationPermission(Build.VERSION.SDK_INT, connected = true, model.agentNotifications.value, notificationPermissionGranted(), uiPrefs.getBoolean(AGENT_NOTIFICATION_PERMISSION_ASKED, false))) return
        // Asked only once the dialog opened: one blocked by another permission dialog asks again on the next connection.
        if (permissionRequests.request()) uiPrefs.edit().putBoolean(AGENT_NOTIFICATION_PERMISSION_ASKED, true).apply()
    }
    /** The "Keep connected in background" toggle; turning it on asks for the notification permission on Android 13+. */
    fun onKeepConnectedChange(enabled: Boolean) {
        model.setKeepConnected(enabled)
        if (enabled) requestNotificationPermission()
    }
    /** The "Notify about agent activity" toggle; turning it on asks for the notification permission on Android 13+. */
    fun onAgentNotificationsChange(enabled: Boolean) {
        model.setAgentNotifications(enabled)
        if (enabled) requestNotificationPermission()
    }
    override fun onStart() {
        super.onStart(); model.resume()
        registerNetworkCallback()
    }
    override fun onStop() {
        model.pause()
        // Android silences the microphone in the background: leaving the app ends a recording and transcribes what was said.
        if (!isChangingConfigurations && model.dictation.state.value is DictationState.Recording) model.dictation.stop()
        // While keep-alive runs, link checks and reconnect-when-online need network changes in the background too.
        if (!model.keepAliveActive.value) unregisterNetworkCallback()
        super.onStop()
    }
    override fun onDestroy() {
        // Accepted edge case: a destroyed activity (keep-alive still running) drops network changes until the next onStart.
        unregisterNetworkCallback()
        super.onDestroy()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only a fresh launch consumes the widget intent; recreation (rotation) must not reopen Usage.
        if (savedInstanceState == null) { handleUsageIntent(intent); handlePairLinkIntent(intent); handleOpenThreadIntent(intent); handleShareIntent(intent) }
        enableEdgeToEdge()
        lifecycleScope.launch {
            // A forwarded dev server opens in the device browser; the loopback listener lives only while the forward does.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.portForwards.externalUrls.collect { request ->
                    val opened = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(request.url)).addCategory(Intent.CATEGORY_BROWSABLE)); true }
                    catch (_: Exception) { model.externalOpenFailed(); false }
                    // Only a URL a browser took holds the forward; this runs before onStop, so the hold starts in the foreground.
                    if (opened) model.portForwards.externalOpened(request)
                }
            }
        }
        lifecycleScope.launch {
            // An MCP server's sign-in page opens in the browser; its address is never logged.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.mcpSignIn.pageOpens.collect { page ->
                    // Checked again on delivery: a Cancel or machine switch since the page was queued drops it.
                    val url = model.mcpSignIn.pageToOpen(page) ?: return@collect
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    catch (_: Exception) { model.mcpSignIn.pageOpenFailed() }
                }
            }
        }
        lifecycleScope.launch {
            // The permission dialog needs a started activity; a connection made in the background asks on the next start.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(model.state.map { it.connection == com.tajchert.trefoil.core.model.ConnectionStatus.Connected }.distinctUntilChanged(), model.agentNotifications) { connected, on -> connected && on }
                    .collect { if (it) askNotificationPermissionOnce() }
            }
        }
        lifecycleScope.launch {
            // Keep-alive ending in the background: stop listening for network changes until the next start.
            model.keepAliveActive.collect { active -> if (!active && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) unregisterNetworkCallback() }
        }
        setContent {
            // The client state with the view model's notice and working overlays (see uiState).
            val state by model.uiState.collectAsStateWithLifecycle()
            val screenViewer by model.screenSessions.state.collectAsStateWithLifecycle()
            val downloads by model.fileDownloads.state.collectAsStateWithLifecycle()
            val environments by model.environments.collectAsStateWithLifecycle()
            val draft by model.draft.collectAsStateWithLifecycle()
            val sendOutcomes by model.sendOutcomes.collectAsStateWithLifecycle()
            val sendsInFlight by model.sendsInFlight.collectAsStateWithLifecycle()
            val stopPending by model.stopPending.collectAsStateWithLifecycle()
            val answersPending by model.answersPending.collectAsStateWithLifecycle()
            val queueOperations by model.queueOperationPending.collectAsStateWithLifecycle()
            val resumes by model.resumePending.collectAsStateWithLifecycle()
            val sshHostKey by model.sshHostKey.collectAsStateWithLifecycle()
            val sshLogin by model.sshLogin.collectAsStateWithLifecycle()
            val connectionAttempt by model.connectionAttempt.collectAsStateWithLifecycle()
            val machineProbes by model.machineProbes.collectAsStateWithLifecycle()
            val authRejected by model.authRejected.collectAsStateWithLifecycle()
            val usage by model.usage.collectAsStateWithLifecycle()
            val issueList by model.issues.collectAsStateWithLifecycle()
            val issueDetail by model.issueDetail.collectAsStateWithLifecycle()
            val issueLinkPending by model.issueLinkPending.collectAsStateWithLifecycle()
            val issueStart by model.issueStart.collectAsStateWithLifecycle()
            val incomingShare by model.incomingShares.pending.collectAsStateWithLifecycle()
            val issueLinkNotice by model.issueLinkNotice.collectAsStateWithLifecycle()
            val issuesUi = remember(issueList, issueDetail, issueLinkPending, issueStart, issueLinkNotice) {
                IssuesUi(issueList, issueDetail, model.issuesController::open, model.issuesController::setQuery, model.issuesController::refresh,
                    model.issuesController::loadMore, model.issuesController::retry, model.issueDetailController::open,
                    model.issueDetailController::refresh, model.issueDetailController::retry, model.issueDetailController::loadOlderComments,
                    model::openIssueThread, model.issuesController::resolveLink, model::linkIssue, model::unlinkIssue, issueLinkPending,
                    issueStart, model::startThreadFromIssue, model::replaceIssueStartDraft, model::keepIssueStartDraft, model::cancelIssueStart,
                    issueLinkNotice, model::retryIssueLink, model::dismissIssueLinkNotice, onRetryTracker = model.issuesController::retryTracker)
            }
            val keepConnected by model.keepConnected.collectAsStateWithLifecycle()
            val hideTestFiles by model.hideTestFiles.collectAsStateWithLifecycle()
            val diffIgnoreWhitespace by model.diffIgnoreWhitespace.collectAsStateWithLifecycle()
            val diffStartCollapsed by model.diffStartCollapsed.collectAsStateWithLifecycle()
            val diffFolds = remember(diffStartCollapsed) { DiffFoldPreference(diffStartCollapsed, model::setDiffStartCollapsed) }
            val changesUi = remember(hideTestFiles, diffIgnoreWhitespace) {
                ChangesUi(model::loadTurnDiff, hideTestFiles, model::setHideTestFiles, model.changesScrollMemory, diffIgnoreWhitespace, model::setDiffIgnoreWhitespace)
            }
            val pullRequestUi = remember {
                PullRequestUi(
                    model::prPanel, model::refreshPullRequest, model::loadPullRequestDiff, model::runPullRequestAction, model::commentOnPullRequest,
                    model.pullRequestBusy, model.pullRequestErrors, model::dismissPullRequestError,
                    loadFilesViewed = model::loadPullRequestFilesViewed, setFileViewed = model::setPullRequestFileViewed,
                    hideViewed = model.hideViewedFiles, onHideViewedChange = model::setHideViewedFiles,
                    loadArtifacts = model::loadPullRequestArtifacts, loadHtmlArtifact = model::loadPullRequestHtmlArtifact,
                    commentDrafts = model.pullRequestCommentDrafts,
                )
            }
            val agentNotifications by model.agentNotifications.collectAsStateWithLifecycle()
            val agentNotificationsOnlyWhenNeeded by model.agentNotificationsOnlyWhenNeeded.collectAsStateWithLifecycle()
            val limitOrder by model.limitOrder.collectAsStateWithLifecycle()
            val swipeActions by model.swipeActions.collectAsStateWithLifecycle()
            val threadWriteReport by model.threadWriteReport.collectAsStateWithLifecycle()
            val threadGoneNotice by model.threadGoneNotice.collectAsStateWithLifecycle()
            val openedThread by model.openedThread.collectAsStateWithLifecycle()
            val portBrowser by model.portForwards.browser.collectAsStateWithLifecycle()
            val stoppedForwards by model.portForwards.stoppedNotices.collectAsStateWithLifecycle()
            val refreshing by model.isRefreshing.collectAsStateWithLifecycle()
            // New-thread records and first-line reply previews change only on visible edits, not on every reply keystroke.
            val newThreadDrafts by model.newThreadComposerDrafts.collectAsStateWithLifecycle()
            val replyPreviews by model.replyDraftPreviews.collectAsStateWithLifecycle()
            val draftsLoaded by model.composerDraftsLoaded.collectAsStateWithLifecycle()
            val composerDraftUi = remember(newThreadDrafts, replyPreviews, draftsLoaded) {
                ComposerDraftUi(newThreadDrafts + replyPreviews, model::composerDraft, model::updateComposerDraft, model::clearComposerDraft,
                    model::discardComposerDraft, model::restoreComposerDraft, model::moveComposerDraft, model::updateComposerDraftText, draftsLoaded, model.waitingAnswers)
            }
            val dismissedSuggestions by model.dismissedPromptSuggestions.collectAsStateWithLifecycle()
            val sideChatState by model.sideChat.collectAsStateWithLifecycle()
            val sideChatUi = remember(sideChatState) { SideChatUi(sideChatState.inFlight, sideChatState.result, model::startSideChat, model::consumeSideChatResult, model::deleteSideChat) }
            val forkState by model.fork.collectAsStateWithLifecycle()
            val forkUi = remember(forkState) { ForkUi(forkState, model::forkThread, model::consumeFork, model::leaveFork) }
            val handoffState by model.handoff.state.collectAsStateWithLifecycle()
            // The take-over card follows the current selection and its shell row on every recomposition.
            val adoption = remember(handoffState, state) { threadAdoption(handoffState, state) }
            val handoffUi = remember(handoffState, environments, state.threadHandoffSupported, state.canWriteThreads, state.connection, state.shellLive, adoption) {
                handoffUi(handoffState, environments, state, model.handoff, model::openHandoffThread)
            }
            val workspaceMissing by model.workspaceRecovery.state.collectAsStateWithLifecycle()
            val workspaceMoves by model.workspaceMoves.state.collectAsStateWithLifecycle()
            val canMoveWorkspace = workspaceMoves.allows(state)
            val skillRestart by model.skillRestart.collectAsStateWithLifecycle()
            val skillRestartUi = remember(skillRestart) { QueuedSkillRestartUi(skillRestart, model::confirmSkillRestart, model::dismissSkillRestart) }
            val addProject by model.addProject.state.collectAsStateWithLifecycle()
            val projectAddUi = remember(addProject) { ProjectAddUi(addProject, model.addProject) }
            val workspaceUi = remember(workspaceMissing, workspaceMoves, canMoveWorkspace) {
                ThreadWorkspaceUi(workspaceMissing, canMoveWorkspace, workspaceMoves.sheet, workspaceMoves.busy, model.workspaceRecovery::checkAgain,
                    model.workspaceMoves::openSheet, model.workspaceMoves::move, model.workspaceMoves::closeSheet)
            }
            val promptSuggestionUi = remember(dismissedSuggestions) { PromptSuggestionUi(dismissedSuggestions, model::dismissPromptSuggestion) }
            val composerCommandsUi = remember(model) { ComposerCommandsUi(model::peekProviderCommandCatalog, model::providerCommandCatalog, model::providerCommandCatalogRevision) }
            val mcpSignInState by model.mcpSignIn.state.collectAsStateWithLifecycle()
            val mcpSignInUi = remember(mcpSignInState, state.environment?.id, state.connection, state.canManageProviders) {
                mcpSignInUi(mcpSignInState, state, model.mcpSignIn)
            }
            val setupRetriesSent by model.setupRetriesSent.collectAsStateWithLifecycle()
            val setupRetryUi = remember(setupRetriesSent, state.environment?.id, state.selectedThreadId, state.connection, state.canWriteThreads, state.canWrite, state.selectedHandoff) {
                setupRetryUi(state, setupRetriesSent, model::retrySetup)
            }
            val requestCardsState by model.requestCards.state.collectAsStateWithLifecycle()
            val requestCards = remember(requestCardsState, state.environment?.id, state.selectedThreadId, state.connection, state.shellLive, state.canWriteThreads) {
                requestCardsUi(requestCardsState, state, model.requestCards)
            }
            val pastedKeysState by model.pastedKeys.state.collectAsStateWithLifecycle()
            val pastedKeys = remember(pastedKeysState, state.environment?.id, state.selectedThreadId, state.connection, state.shellLive, state.canWriteThreads, state.pastedSecretFilesSupported) {
                pastedKeysUi(pastedKeysState, state, model.pastedKeys)
            }
            val mcpSettingsState by model.mcpSettings.state.collectAsStateWithLifecycle()
            val openMcpSettings = remember(model) { model.mcpSettings::open }
            val serverUpdateView by model.serverUpdate.state.collectAsStateWithLifecycle()
            val serverMaintenance by model.serverUpdate.maintenance.collectAsStateWithLifecycle()
            val serverUpdateActions = remember(model) {
                ServerUpdateActions(model.serverUpdate::check, model.serverUpdate::update, model.serverUpdate::dismiss, model::reconnect)
            }
            val serverUpdateUi = remember(serverUpdateView, serverMaintenance, serverUpdateActions) { ServerUpdateUi(serverUpdateView, serverMaintenance, serverUpdateActions) }
            val providerUpdateView by model.providerUpdate.state.collectAsStateWithLifecycle()
            val providerUpdateUi = remember(providerUpdateView, model) {
                ProviderUpdateUi(providerUpdateView, ProviderUpdateActions(model.providerUpdate::update, model.providerUpdate::updateAll, model.providerUpdate::dismiss))
            }
            var voiceSettingsOpen by rememberSaveable { mutableStateOf(false) }
            val voiceUi = remember { VoiceDictationUi(model.dictation, ::withMicrophone, { voiceSettingsOpen = true }, model.dictationRouter) }
            val attachmentItems by model.attachments.state.collectAsStateWithLifecycle()
            val resizeImages by model.resizeImages.collectAsStateWithLifecycle()
            val attachmentsUi = remember(attachmentItems, resizeImages, state.attachmentUploads, state.canWrite) {
                ComposerAttachmentsUi(state.attachmentUploads, state.canWrite, attachmentItems, resizeImages, model::addAttachments,
                    model.attachments::remove, model.attachments::retry, model::newCaptureUri, model::setResizeImages, model::addSharedImages)
            }
            val downloadsEnvironment = state.environment?.id
            val downloadsThread = state.selectedThreadId
            val downloadsLive = state.connection == com.tajchert.trefoil.core.model.ConnectionStatus.Connected && (state.canRead || state.canWrite)
            // Keyed on what it shows, so a streaming delta hands the timeline the same instance.
            val fileDownloadUi = remember(downloadsEnvironment, downloadsThread, downloadsLive, downloads) {
                FileDownloadUi(downloadsEnvironment, downloadsThread, downloadsLive, downloads,
                    { environmentId, threadId, reference -> model.fileDownloads.download(reference, environmentId, threadId) },
                    { environmentId, threadId, reference -> model.fileDownloads.cancel(reference, environmentId, threadId) },
                    { openDownloaded(it) }, { openDownloaded(it, share = true) }, { openDownloaded(it, install = true) },
                    imageLoader = model.fileDownloads.images, htmlLoader = model.fileDownloads.htmlRenders)
            }
            ProvideWindowFold { CompositionLocalProvider(LocalAppVersion provides appVersionLine(BuildConfig.VERSION_NAME, BuildConfig.COMMIT), LocalDiffFoldPreference provides diffFolds, LocalMcpSignIn provides mcpSignInUi, LocalSetupRetry provides setupRetryUi, LocalRequestCards provides requestCards, LocalQueuedSkillRestart provides skillRestartUi, LocalPastedKeys provides pastedKeys, LocalMcpSettings provides openMcpSettings, LocalServerUpdate provides serverUpdateUi, LocalProviderUpdate provides providerUpdateUi, LocalVoiceDictation provides voiceUi, LocalComposerAttachments provides attachmentsUi, LocalCommandOutputStream provides model.commandOutput) { TrefoilApp(
                onThreadShown = model::setThreadShown,
                searchMessages = model.searchMessages, findInThread = model.findInThread,
                onHtmlPreviewTheme = model::setHtmlPreviewTheme,
                usageOpenRequest = usageRequest,
                pairLinkRequest = pairLinkRequest,
                incomingShare = com.tajchert.trefoil.ui.IncomingShareUi(incomingShare, model.incomingShares::consume),
                authRejected = authRejected,
                openedThread = openedThread,
                threadGoneNotice = threadGoneNotice,
                onThreadGoneNoticeShown = model::dismissThreadGoneNotice,
                onOpenedThreadShown = model::consumeOpenedThread,
                usage = usage,
                issues = issuesUi,
                onOpenUsage = model.usageController::open,
                onUsageRange = model.usageController::selectRange,
                onRefreshUsage = model.usageController::refresh,
                onRetryUsage = model.usageController::retry,
                onAnswerUsageAccess = model.usageController::answerAccess,
                state = state,
                savedEnvironments = environments,
                onPair = model::pair,
                onConnect = model::selectMachine,
                onSelectThread = model::selectThread,
                onSend = model::send,
                onSubmitMessage = model::submitMessage,
                onConsumeSendOutcome = model::consumeSendOutcome,
                stopPendingKeys = stopPending,
                queueOperationKeys = queueOperations, resumeKeys = resumes,
                sendOutcomes = sendOutcomes,
                sendsInFlight = sendsInFlight,
                onStop = model::stopThread,
                onCancelQueued = model::cancelQueued,
                onSteerQueued = model::steerQueued,
                onReorderQueued = model::reorderQueued,
                onResumeQueue = model::resumeQueue,
                onStopSubagent = model::stopSubagent,
                onOpenInspector = model::openInspector,
                onCloseInspector = model::closeInspector,
                onThreadAction = model::threadAction,
                onLoadOlderThreads = model::loadOlderSettledThreads,
                isRefreshing = refreshing,
                onRefresh = model::refresh,
                composerDrafts = composerDraftUi,
                promptSuggestions = promptSuggestionUi,
                composerCommands = composerCommandsUi,
                sideChat = sideChatUi,
                fork = forkUi,
                handoff = handoffUi,
                workspace = workspaceUi,
                projectAdd = projectAddUi,
                onUndoSettlement = model::undoSettlement,
                onLoadActivity = model::loadActivity,
                history = state.threadHistory,
                onLoadEarlierHistory = model::loadEarlierHistory,
                screenViewer = screenViewer,
                onRefreshScreens = model.screenSessions::refresh,
                onOpenScreen = model.screenSessions::open,
                onCloseScreen = model.screenSessions::close,
                isScreenAccessCurrent = model.screenSessions::isCurrent,
                fileDownloadUi = fileDownloadUi,
                workspaceFiles = model.workspaceFiles,
                pullRequestList = model.pullRequestList,
                portBrowser = portBrowser,
                onOpenPortInApp = model.portForwards::openInApp,
                onOpenPortExternal = model.portForwards::openExternal,
                onStopPortForward = model.portForwards::stop,
                onForwardPort = model.portForwards::forwardManual,
                onClosePortBrowser = model.portForwards::closeBrowser,
                stoppedForwards = stoppedForwards,
                onDismissStoppedForwards = model::dismissStoppedForwards,
                onRespond = model::respond,
                onAnswer = model::answer,
                answersPending = answersPending,
                draft = draft,
                sendFailed = model.sendFailed,
                onStartDraft = model::startDraft,
                onCancelDraft = model::cancelDraft,
                onSetRuntimeMode = model::setRuntimeMode,
                onSetEnvMode = model::setEnvMode,
                onSetModel = model::setModel,
                onSetModelOption = model::setModelOption,
                onSetModelFavorite = model::setModelFavorite,
                onReconnect = model::reconnect,
                onDisconnect = model::disconnect,
                onForget = model::forget,
                machineEdits = MachineEdits(model::renameEnvironment, model::setEnvironmentPinned),
                onSshConnect = model::connectSsh,
                sshHostKey = sshHostKey,
                onTrustSsh = model::trustSsh,
                onCancelSsh = model::cancelSsh,
                sshLogin = sshLogin,
                connectionAttempt = connectionAttempt,
                onSshKeyPickerActive = { model.sshFilePickerActive = it },
                machineProbes = machineProbes,
                onAllowLocalNetworkHttp = model::allowLocalNetworkHttp,
                keepConnected = keepConnected,
                onKeepConnectedChange = ::onKeepConnectedChange,
                agentNotifications = agentNotifications,
                onAgentNotificationsChange = ::onAgentNotificationsChange,
                agentNotificationsOnlyWhenNeeded = agentNotificationsOnlyWhenNeeded,
                onAgentNotificationsOnlyWhenNeededChange = model::setAgentNotificationsOnlyWhenNeeded,
                limitOrder = limitOrder,
                onLimitOrderChange = model::setLimitOrder,
                swipeActions = swipeActions,
                onSwipeActionsChange = model::setSwipeActions,
                onThreadWrites = model::writeThreads,
                threadWriteReport = threadWriteReport,
                onDismissThreadWriteReport = model::dismissThreadWriteReport,
                changes = changesUi,
                pullRequests = pullRequestUi,
            )
                if (voiceSettingsOpen) TrefoilTheme { VoiceSettingsSheet(model.dictation) { voiceSettingsOpen = false } }
                if (mcpSettingsState.environmentId != null) TrefoilTheme {
                    McpSettingsSheet(mcpSettingsState, state.environment?.name.orEmpty(), mcpSettingsAccess(state),
                        remember(model) { McpSettingsActions(model.mcpSettings::refresh, model.mcpSettings::setServer, model.mcpSettings::setAgentServer, model.mcpSettings::close) })
                }
                if (microphoneBlocked) TrefoilTheme { MicrophoneBlockedDialog(::openAppSettings) { microphoneBlocked = false } }
            } }
        }
    }
}

private const val MAX_PAIR_LINK_LENGTH = 4096

/** `SharedPreferences("trefoil.ui")` key: the one-time agent-notification permission request was made. */
internal const val AGENT_NOTIFICATION_PERMISSION_ASKED = "agentNotificationPermissionAsked"

/**
 * At most one permission dialog at a time: a request while one is in flight (the toggle's and the automatic first-connect request
 * of the same action) is dropped. [finished] runs when the dialog's result arrives.
 */
internal class SinglePermissionRequest(private val launch: () -> Unit) {
    private var inFlight = false
    /** Launches the dialog unless one is showing; true when it launched. */
    fun request(): Boolean = request(launch)
    /** Launches [dialog] (another permission's) unless a dialog is showing; true when it launched. */
    fun request(dialog: () -> Unit): Boolean {
        if (inFlight) return false
        inFlight = true
        try { dialog() } catch (e: RuntimeException) { inFlight = false; throw e }
        return true
    }
    fun finished() { inFlight = false }
}

/** Ask for `POST_NOTIFICATIONS` without a toggle: Android 13+, connected, setting on, not granted, and never asked before. */
internal fun shouldAskAgentNotificationPermission(sdk: Int, connected: Boolean, settingOn: Boolean, granted: Boolean, asked: Boolean): Boolean =
    sdk >= Build.VERSION_CODES.TIRAMISU && connected && settingOn && !granted && !asked

/**
 * The `t3code://pair…` link of a browser/app VIEW intent, or null. Untrusted: only the data string is read, and it is
 * returned unparsed so the dialog applies the same validation as a pasted link. A link re-delivered from recents is ignored.
 */
internal fun parsePairLinkIntent(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_VIEW || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    val data = intent.data ?: return null
    if (!data.scheme.equals("t3code", ignoreCase = true) || data.host != "pair") return null
    return data.toString().takeIf { it.length <= MAX_PAIR_LINK_LENGTH }
}

private const val MAX_OPEN_THREAD_ID_LENGTH = 512

/**
 * The thread a tap on an agent notification asks to open, or null. MainActivity is exported, so any app can send this action: only
 * an intent carrying [tapToken] (the installation's secret, see [AgentAlertNotifier.tapToken], which only this app's own
 * notification PendingIntents hold) is accepted. Even then the ids are only used to look up a saved machine and one of its listed
 * threads, never to reach a thread by id alone.
 */
internal fun parseOpenThreadIntent(intent: Intent?, tapToken: String): OpenThreadRequest? {
    if (intent?.action != AgentAlertNotifier.ACTION_OPEN_THREAD || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    val presented = intent.getStringExtra(AgentAlertNotifier.EXTRA_TAP_TOKEN) ?: return null
    if (tapToken.isEmpty() || !java.security.MessageDigest.isEqual(presented.toByteArray(), tapToken.toByteArray())) return null
    val environmentId = intent.getStringExtra(AgentAlertNotifier.EXTRA_ENVIRONMENT_ID)?.takeIf { it.isNotBlank() && it.length <= MAX_OPEN_THREAD_ID_LENGTH } ?: return null
    val threadId = intent.getStringExtra(AgentAlertNotifier.EXTRA_THREAD_ID)?.takeIf { it.isNotBlank() && it.length <= MAX_OPEN_THREAD_ID_LENGTH } ?: return null
    return OpenThreadRequest(environmentId, threadId)
}

internal fun parseUsageWidgetIntent(intent: Intent?): UsageWidgetTab? {
    if (intent?.action != ACTION_OPEN_USAGE) return null
    return UsageWidgetTab.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_OPEN_USAGE_TAB) } ?: UsageWidgetTab.Limits
}

/** Cellular with no transport that could reach a private network (Wi-Fi, Ethernet, Bluetooth, USB or a VPN). */
internal fun NetworkCapabilities.isPlainCellular(): Boolean =
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_BLUETOOTH,
            NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI_AWARE, NetworkCapabilities.TRANSPORT_LOWPAN).none(::hasTransport) &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !hasTransport(NetworkCapabilities.TRANSPORT_USB))
