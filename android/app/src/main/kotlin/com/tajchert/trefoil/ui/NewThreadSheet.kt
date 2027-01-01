package com.tajchert.trefoil.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.tajchert.trefoil.ui.shell.isStartThreadChord
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.addproject.*
import com.tajchert.trefoil.core.session.ComposerDraft
import com.tajchert.trefoil.core.session.ComposerDraftDiscard
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.hasContent
import com.tajchert.trefoil.ui.adaptive.AdaptiveSpec
import com.tajchert.trefoil.ui.adaptive.TfAdaptiveSheet
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.TfTooltip
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.ui.adaptive.windowSizeDp
import com.tajchert.trefoil.ui.adaptive.focusRing

/** Modes the model supports; an empty or missing list means every mode is allowed. */
internal fun allowedRuntimeModes(model: ModelOption?): List<RuntimeMode> =
    model?.supportedRuntimeModes?.takeIf { it.isNotEmpty() }?.let { supported -> RuntimeMode.entries.filter { it in supported } }?.takeIf { it.isNotEmpty() } ?: RuntimeMode.entries.toList()

/** Glyph for where a new thread runs. */
internal val ThreadEnvMode.icon: ImageVector get() = when (this) {
    ThreadEnvMode.Local -> TfIcons.Folder
    ThreadEnvMode.Worktree -> TfIcons.Branch
}

/** Filled bars (1..4) for choice [index] of [count] selectable choices. */
/** Desktop-matching glyph for a runtime mode. */
internal val RuntimeMode.icon: ImageVector get() = when (this) {
    RuntimeMode.ApprovalRequired -> TfIcons.Lock
    RuntimeMode.AutoAcceptEdits -> TfIcons.PenLine
    RuntimeMode.Auto -> TfIcons.ShieldCheck
    RuntimeMode.FullAccess -> TfIcons.ShieldOff
}

internal fun effortBarCount(index: Int, count: Int): Int = if (count <= 1 || index < 0) 4 else 1 + Math.round(index * 3f / (count - 1))

/** Keeps [preferred] when allowed, otherwise falls back to the first allowed mode. */
internal fun resolveRuntimeMode(preferred: RuntimeMode?, allowed: List<RuntimeMode>): RuntimeMode =
    preferred?.takeIf { it in allowed } ?: allowed.first()

/**
 * The local, unsent composer drafts as the UI sees them: [drafts] holds the new-thread drafts (settings-only ones
 * too) and reply drafts reduced to their first line, empty until [loaded]; [get] returns a full stored draft.
 * Editors write nothing before [loaded]. The callbacks write through to the view model's store.
 */
class ComposerDraftUi(
    val drafts: Map<ComposerDraftKey, ComposerDraft> = emptyMap(),
    val get: (ComposerDraftKey) -> ComposerDraft? = { drafts[it] },
    val update: (key: ComposerDraftKey, text: String, modelInstanceId: String?, model: String?, runtimeMode: String?, effort: String?, fastMode: Boolean?, envMode: String?) -> Unit = { _, _, _, _, _, _, _, _ -> },
    val clear: (ComposerDraftKey) -> Unit = {},
    val discard: (ComposerDraftKey) -> ComposerDraftDiscard? = { null },
    val restore: (ComposerDraftDiscard) -> Unit = {},
    /** False (nothing changed) when the target already holds a draft; see `ComposerDraftStore.move`. */
    val move: (from: ComposerDraftKey, to: ComposerDraftKey, keepSource: Boolean) -> Boolean = { _, _, _ -> false },
    val updateText: (ComposerDraftKey, String) -> Unit = { _, _ -> },
    val loaded: Boolean = true,
    /** Typed answers on their way into a draft that has not loaded yet; null keeps them in the composer. */
    val waitingAnswers: WaitingAnswers? = null,
)

/** The most recently edited new-thread draft with text for [environmentId] whose project still exists. */
internal fun recentNewThreadDraft(drafts: Map<ComposerDraftKey, ComposerDraft>, environmentId: String?, projects: List<Project>): ComposerDraft? =
    drafts.values.filter { it.key is ComposerDraftKey.NewThread && it.key.environmentId == environmentId && it.hasContent() && projects.any { p -> p.id == (it.key as ComposerDraftKey.NewThread).projectId } }
        .maxByOrNull { it.updatedAtMillis }

private fun activityMillis(value: String?): Long? = value?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }

/** A thread's activity time, as T3's `updated_at` sidebar order reads it: latest user message, else updated or created. */
private fun ThreadSummary.activityMillis(): Long? = activityMillis(latestUserMessageAt) ?: activityMillis(updatedAt) ?: activityMillis(createdAt)

/** Each project's newest thread activity (epoch millis); projects without dated threads are absent. */
internal fun projectActivity(threads: List<ThreadSummary>): Map<String, Long> =
    threads.asSequence().filter { it.deletedAt == null }.mapNotNull { t -> t.activityMillis()?.let { t.projectId to it } }
        .groupingBy { it.first }.fold(Long.MIN_VALUE) { latest, (_, time) -> maxOf(latest, time) }

/** Most recently active first (T3 sidebar `updated_at`); projects without activity follow alphabetically. */
internal fun projectsByRecentActivity(projects: List<Project>, activity: Map<String, Long>): List<Project> =
    projects.sortedWith(compareByDescending<Project> { activity[it.id] ?: Long.MIN_VALUE }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.title })

/**
 * Projects matching every whitespace-separated term of [query] in their title or path, keeping [projects]' order within
 * three ranks: title starts with the query, title contains every term, then the rest (path matches).
 */
internal fun searchProjects(projects: List<Project>, query: String): List<Project> {
    val q = query.trim().straightApostrophes()
    if (q.isEmpty()) return projects
    val terms = q.split(Regex("\\s+"))
    fun has(text: String, term: String) = text.straightApostrophes().contains(term, ignoreCase = true)
    return projects.filter { p -> terms.all { has(p.title, it) || has(p.path, it) } }
        .sortedBy { p -> when { p.title.straightApostrophes().startsWith(q, ignoreCase = true) -> 0; terms.all { has(p.title, it) } -> 1; else -> 2 } }
}

/** Index in [ClientState.models] of the model a stored draft may bring back; -1 when it is gone or may not be a default. */
internal fun ClientState.rememberedModelIndex(instanceId: String?, model: String?): Int =
    models.indexOfFirst { it.instanceId == instanceId && it.model == model && it in defaultableModels() }

/** True for a model the catalog offers that a new thread may not default to. */
private fun ClientState.isHiddenModel(instanceId: String?, model: String?): Boolean =
    rememberedModelIndex(instanceId, model) < 0 && models.any { it.instanceId == instanceId && it.model == model }

/** The last two segments of a workspace path (`priv/trefoil`), enough to tell same-named projects apart. */
internal fun shortProjectPath(path: String): String = path.trimEnd('/', '\\').split('/', '\\').filter { it.isNotEmpty() }.takeLast(2).joinToString("/")

/** Projects listed before "Show all"; search always lists every match. */
internal const val RECENT_PROJECT_LIMIT = 5

/**
 * New thread: pick project, model and mode, optionally type the first prompt.
 * [start] receives the draft and the prompt (blank when none); the shell starts the draft and
 * hands the prompt to the conversation, which sends it through its normal composer path.
 */
@Composable
internal fun NewThreadSheet(state: ClientState, dismiss: () -> Unit, start: (ThreadDraft, String) -> Unit, composerDrafts: ComposerDraftUi = ComposerDraftUi(), openProjectId: String? = null, onSetModelFavorite: (ModelKey, Boolean) -> Unit = { _, _ -> }, commands: ComposerCommandsUi = ComposerCommandsUi(), projectAdd: ProjectAddUi = ProjectAddUi()) {
    // Today's bottom sheet below 600dp; a centred dialog above: 520dp in one column up to 839dp, 640x468dp in two panes from 840dp.
    val twoPane = windowSizeDp().width >= AdaptiveSpec.ExpandedMinWidth.dp
    TfAdaptiveSheet(
        onDismiss = dismiss, dialogMaxWidth = if (twoPane) AdaptiveSpec.DialogNewThreadWidth.dp else NEW_THREAD_MEDIUM_DIALOG_WIDTH,
        dialogMaxHeight = if (twoPane) NEW_THREAD_TWO_PANE_HEIGHT else Dp.Unspecified,
    ) { NewThreadSheetContent(state, dismiss, start, composerDrafts = composerDrafts, openProjectId = openProjectId, onSetModelFavorite = onSetModelFavorite, commands = commands, projectAdd = projectAdd) }
}

/** Dialog width from 600dp to 839dp windows (one column). From 840dp it is [AdaptiveSpec.DialogNewThreadWidth] in two panes. */
private val NEW_THREAD_MEDIUM_DIALOG_WIDTH = 520.dp
private val NEW_THREAD_TWO_PANE_HEIGHT = 468.dp
private val NEW_THREAD_PROJECT_COLUMN_WIDTH = 216.dp

/** Sheet body, separate from the [ModalBottomSheet] chrome so it renders and tests standalone. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NewThreadSheetContent(
    state: ClientState, dismiss: () -> Unit, start: (ThreadDraft, String) -> Unit, modifier: Modifier = Modifier, initiallyCollapsed: Boolean? = null,
    composerDrafts: ComposerDraftUi = ComposerDraftUi(), openProjectId: String? = null, onSetModelFavorite: (ModelKey, Boolean) -> Unit = { _, _ -> },
    /** The provider commands and skills offered by `/` and `$` completion in the prompt; see [ComposerCommandMenu]. */
    commands: ComposerCommandsUi = ComposerCommandsUi(),
    /** The "Add project" entry, its result and the clone banner; hidden without actions. */
    projectAdd: ProjectAddUi = ProjectAddUi(),
) {
    val c = Tf.colors
    val environmentId = state.environment?.id
    // A project from a draft row wins; from "+" the most recent draft's project is reopened. Drafts load asynchronously, so
    // the effect below can still adopt one that arrives later while nothing was touched.
    var projectId by rememberSaveable {
        mutableStateOf(openProjectId?.takeIf { id -> state.projects.any { it.id == id } }
            ?: recentNewThreadDraft(composerDrafts.drafts, environmentId, state.projects)?.let { (it.key as ComposerDraftKey.NewThread).projectId }
            ?: projectsByRecentActivity(state.projects, projectActivity(state.threads)).firstOrNull()?.id.orEmpty())
    }
    // Model and access stay unset (-1 / null) until the user or a stored draft picks one: the project's T3 defaults apply.
    var modelIndex by rememberSaveable { mutableIntStateOf(-1) }
    var chosenMode by rememberSaveable { mutableStateOf<String?>(null) }
    var prompt by rememberSaveable { mutableStateOf(composerDrafts.get(ComposerDraftKey.NewThread(environmentId.orEmpty(), projectId))?.text.orEmpty()) }
    // True once the user changed text, project or settings: a draft that loads later must not overwrite that.
    var touched by rememberSaveable { mutableStateOf(false) }
    // Projects whose draft this sheet session created: only those may be moved away from; older drafts stay put.
    var createdHere by rememberSaveable { mutableStateOf(listOf<String>()) }
    // Nothing is editable before the stored drafts load, so no edit can replace a stored prompt or settings.
    val loaded = composerDrafts.loaded
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pickerCollapsed by rememberSaveable { mutableStateOf(initiallyCollapsed ?: onlyOneProject(state.projects)) }
    val selectedProject = state.projects.firstOrNull { it.id == projectId }
    val collapsed = pickerCollapsed && selectedProject != null
    var userExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.projects) {
        if (state.projects.none { it.id == projectId }) { projectId = projectsByRecentActivity(state.projects, projectActivity(state.threads)).firstOrNull()?.id.orEmpty(); pickerCollapsed = false }
        if (onlyOneProject(state.projects) && !userExpanded && initiallyCollapsed == null) pickerCollapsed = true
    }
    fun collapsePicker() { pickerCollapsed = true; expanded = false; query = "" }
    var chosenEffort by rememberSaveable { mutableStateOf<String?>(null) }
    var chosenFast by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var chosenEnv by rememberSaveable { mutableStateOf<String?>(null) }
    var envMenu by rememberSaveable { mutableStateOf(false) }
    var modelMenu by rememberSaveable { mutableStateOf(false) }
    val defaults = state.newThreadSettings(projectId.ifEmpty { null })
    val model = state.models.getOrNull(modelIndex) ?: defaults.model
    val reasoning = model?.reasoning?.takeIf { it.selectableChoices.isNotEmpty() }
    // The configured default's options (effort, Fast mode, ...) ride along while its model is used; an effort or Fast
    // mode the user picked replaces the default's.
    val baseOptions = if (model != null && model.sameModelAs(defaults.model)) defaults.options else emptyMap()
    val chosenOptions = listOfNotNull(
        reasoning?.id?.let { id -> chosenEffort?.let { id to it } },
        chosenFast?.let { FAST_MODE_OPTION_ID to it },
    ).toMap()
    val explicitOptions: ModelOptionValues = model?.validOptions(baseOptions + chosenOptions, picked = chosenOptions.keys).orEmpty()
    LaunchedEffect(model, reasoning) { if (chosenEffort != null && (reasoning == null || model.validOptions(mapOf(reasoning.id to chosenEffort!!)).isEmpty())) chosenEffort = null }
    LaunchedEffect(model) { if (chosenFast != null && (model == null || model.validOptions(mapOf(FAST_MODE_OPTION_ID to chosenFast!!)).isEmpty())) chosenFast = null }
    // Seed from the stored draft: it may arrive after the sheet opens (the store loads asynchronously) and is applied
    // only while the user has not touched anything.
    LaunchedEffect(composerDrafts.drafts, loaded, state.models, state.modelPreferences, state.projects, environmentId) {
        if (touched || environmentId == null || !loaded) return@LaunchedEffect
        if (openProjectId == null) recentNewThreadDraft(composerDrafts.drafts, environmentId, state.projects)?.let { recent ->
            val recentProject = (recent.key as ComposerDraftKey.NewThread).projectId
            if (recentProject != projectId && prompt.isBlank() && composerDrafts.get(ComposerDraftKey.NewThread(environmentId, projectId))?.hasContent() != true) projectId = recentProject
        }
        val saved = composerDrafts.get(ComposerDraftKey.NewThread(environmentId, projectId)) ?: return@LaunchedEffect
        if (prompt.isBlank() && saved.text.isNotBlank()) prompt = saved.text
        // A remembered model that is gone or hidden by now gives way to the project's defaults, and a hidden one takes its options with it.
        modelIndex = state.rememberedModelIndex(saved.modelInstanceId, saved.model)
        saved.runtimeMode?.let { chosenMode = it }
        saved.envMode?.let { chosenEnv = it }
        if (state.isHiddenModel(saved.modelInstanceId, saved.model)) { chosenEffort = null; chosenFast = null; return@LaunchedEffect }
        val restored = state.models.getOrNull(modelIndex) ?: state.newThreadSettings(projectId).model
        restored.offeredEffort(saved.effort)?.let { chosenEffort = it }
        restored.offeredFast(saved.fastMode)?.let { chosenFast = it }
    }
    // The selected project's stored prompt as this sheet last saw it. Every edit writes through, so a different stored text was
    // written elsewhere (a transcript appended while the field was read-only) and wins over the field.
    var syncedPrompt by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(composerDrafts.drafts, loaded, projectId, environmentId) {
        if (!loaded || environmentId == null || projectId.isEmpty()) return@LaunchedEffect
        val stored = composerDrafts.get(ComposerDraftKey.NewThread(environmentId, projectId))?.text.orEmpty()
        val synced = syncedPrompt
        syncedPrompt = stored
        if (synced != null && stored.isNotBlank() && stored != synced && stored != prompt) prompt = stored
    }
    val allowedModes = allowedRuntimeModes(model)
    val mode = resolveRuntimeMode(RuntimeMode.fromWire(chosenMode) ?: defaults.runtimeMode, allowedModes)
    // Without a project there is no Git checkout, so a workspace picked for another project does not apply (it stays with the draft).
    val withoutProject = selectedProject?.isScratch == true
    val envMode = if (withoutProject) ThreadEnvMode.Local else ThreadEnvMode.fromWire(chosenEnv) ?: defaults.envMode
    // Write-through: every user change goes to the store (it debounces); initial composition never writes, so it cannot
    // overwrite a draft that has not loaded yet.
    fun persist(text: String = prompt, index: Int = modelIndex, modeWire: String = chosenMode ?: mode.wire, effort: String? = chosenEffort, fast: Boolean? = chosenFast, envWire: String? = chosenEnv ?: envMode.wire.takeUnless { withoutProject }, id: String = projectId) {
        val env = environmentId ?: return
        if (id.isEmpty() || !loaded) return
        val chosen = state.models.getOrNull(index) ?: state.newThreadSettings(id).model
        if (composerDrafts.get(ComposerDraftKey.NewThread(env, id)) == null && id !in createdHere) createdHere = createdHere + id
        composerDrafts.update(ComposerDraftKey.NewThread(env, id), text, chosen?.instanceId, chosen?.model, modeWire.takeIf { chosen != null }, chosen.offeredEffort(effort), chosen.offeredFast(fast), envWire)
    }
    /**
     * Switching project keeps the typed prompt. A draft already stored for the target is never overwritten: one with
     * text is opened instead (this one stays where it is); a settings-only one takes the prompt and keeps its settings.
     * Otherwise the draft moves, or is copied when it existed before this sheet opened or has a pending launch.
     */
    fun pickProject(id: String) {
        if (id == projectId || !loaded) return
        touched = true
        val env = environmentId
        if (env == null) { projectId = id; return }
        val from = ComposerDraftKey.NewThread(env, projectId)
        val target = composerDrafts.get(ComposerDraftKey.NewThread(env, id))
        if (target != null) {
            projectId = id
            if (target.hasContent()) prompt = target.text
            if (target.model != null) modelIndex = state.rememberedModelIndex(target.modelInstanceId, target.model)
            target.runtimeMode?.let { chosenMode = it }
            chosenEnv = target.envMode
            val hiddenTarget = state.isHiddenModel(target.modelInstanceId, target.model)
            chosenEffort = target.effort.takeUnless { hiddenTarget }
            chosenFast = target.fastMode.takeUnless { hiddenTarget }
            if (!target.hasContent() && prompt.isNotBlank()) {
                persist()
                val source = composerDrafts.get(from)
                if (from.projectId in createdHere && source?.pendingLaunch == null && source != null) composerDrafts.clear(from)
            }
        } else {
            if (prompt.isNotBlank() && composerDrafts.move(from, ComposerDraftKey.NewThread(env, id), from.projectId !in createdHere)) createdHere = createdHere + id
            projectId = id
        }
    }
    // "No project" was tapped before the server had its scratch project: selected once listed, unless that
    // failed or another project is picked first.
    var awaitingScratch by rememberSaveable { mutableStateOf<String?>(null) }
    // A project just added: select it, carrying the typed prompt over like any other pick.
    val added = projectAdd.state.added?.takeIf { it.environmentId == environmentId }
    LaunchedEffect(added, loaded, state.projects) {
        if (added == null || !loaded || state.projects.none { it.id == added.projectId }) return@LaunchedEffect
        awaitingScratch = null
        pickProject(added.projectId)
        collapsePicker()
        projectAdd.actions?.consumeAdded()
    }
    val scratchProject = state.projects.firstOrNull { it.isScratch }
    val scratchOpen = awaitingScratch?.takeIf { it == environmentId }?.let { projectAdd.state.scratch[it] }
    val openedScratch = scratchOpen?.takeIf { it.error == null }?.let { open -> state.projects.firstOrNull { it.id == open.projectId } ?: scratchProject }
    LaunchedEffect(openedScratch?.id, loaded) {
        if (openedScratch == null || !loaded) return@LaunchedEffect
        awaitingScratch = null
        // With no project before, the list update already selected it and the typed prompt had no draft to go to.
        val unsaved = projectId == openedScratch.id && prompt.isNotBlank() && composerDrafts.get(ComposerDraftKey.NewThread(environmentId.orEmpty(), projectId))?.hasContent() != true
        pickProject(openedScratch.id)
        if (unsaved) persist(envWire = chosenEnv)
        collapsePicker()
    }
    // A failure is said on the row, so the list has to show.
    LaunchedEffect(scratchOpen?.error) { if (scratchOpen?.error != null) pickerCollapsed = false }
    fun chooseProject(id: String) { awaitingScratch = null; pickProject(id); collapsePicker() }
    fun chooseNoProject() {
        if (scratchProject != null) chooseProject(scratchProject.id)
        else if (loaded) { awaitingScratch = environmentId; projectAdd.actions?.openScratch() }
    }
    // Attachments live on the project's NewThread draft, like the prompt; uploads still running (or failed) hold Start.
    val attachments = LocalComposerAttachments.current
    val attachmentKey = environmentId?.let { env -> projectId.takeIf { it.isNotEmpty() }?.let { ComposerDraftKey.NewThread(env, it) } }
    val attachmentHold = attachments.sendHold(attachmentKey)
    val clone = selectedProject?.let { state.unfinishedClone(it.id) }
    // Until the clone stream has answered on this connection, an unfinished clone of the project is unknown: hold Start.
    val cloneStatusLoading = selectedProject != null && state.addProjectConfig?.cloneSupported == true && !state.projectClonesLoaded
    val canStart = state.canLaunchThreads && !state.busy && selectedProject != null && model != null && attachmentHold == null && clone == null && !cloneStatusLoading && scratchOpen?.busy != true
    // Ctrl/Meta+Enter starts the thread exactly as the Start button does, under the same rule, once: a held key or a second press does nothing.
    var startedByKey by remember { mutableStateOf(false) }
    // `/fork` forks an existing thread; here there is none, and the command must not become the first prompt.
    var forkRefused by rememberSaveable { mutableStateOf(false) }
    val forkTyped = isForkCommand(prompt) && attachments.of(attachmentKey).isEmpty()
    /** False when nothing was started. */
    fun startThread(): Boolean {
        val chosen = model ?: return false
        if (forkTyped) { forkRefused = true; return false }
        start(ThreadDraft(projectId, chosen, mode, modelOptions = chosen.validOptions(explicitOptions), envMode = envMode), prompt)
        return true
    }
    // The field edits a TextFieldValue that follows the prompt (as the message box does), so the key handler can see an IME composition.
    var promptEdit by remember { mutableStateOf(TextFieldValue(prompt, TextRange(prompt.length))) }
    val promptValue = if (promptEdit.text == prompt) promptEdit else TextFieldValue(prompt, TextRange(prompt.length))
    // Voice dictation into the prompt: the project's NewThread draft key is the target, the same one a new-thread conversation uses.
    val promptEditable = !state.busy && loaded
    val dictationKey = environmentId?.let { env -> projectId.takeIf { it.isNotEmpty() }?.let { ComposerDraftKey.NewThread(env, it) } }
    val dictationTarget = dictationKey?.dictationTarget()
    fun insertDictation(transcript: String): Boolean {
        // A read-only field (drafts loading, a start in flight) takes nothing; the transcript then goes to the stored draft.
        if (!promptEditable) return false
        val (next, cursor) = insertTranscript(promptValue.text, promptValue.selection.min, promptValue.selection.max, transcript)
        promptEdit = TextFieldValue(next, TextRange(cursor))
        if (next != prompt) { prompt = next; touched = true; persist(text = next) }
        return true
    }
    // Every edit of the field (typing, a menu pick) writes through to the draft.
    fun editPrompt(next: TextFieldValue) { promptEdit = next; if (next.text != prompt) { prompt = next.text; touched = true; persist(text = next.text) } }
    // "/" commands and "$" skills complete exactly as in the conversation composer. The catalog is the selected model's provider in the
    // selected project's folder, so it loads again when either changes. No thread exists yet: no side chat, and `/model` opens this sheet's
    // own model picker, offered while its pill can open.
    val promptFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val menuTarget = model?.let { composerCatalogTarget(state, ThreadDraft(projectId, it)) }
    val modelPillEnabled = state.models.isNotEmpty() || modelPickerLoading(state.models, state.connection)
    val menu = rememberComposerMenu(promptValue, promptEditable, commands, environmentId, menuTarget) { trigger ->
        // Only "is a draft" matters to the context, and a missing model leaves the target empty, so a blank placeholder stands in for it.
        composerMenuContext(trigger, ComposerParts(promptValue.text, emptyList(), emptyList()), state, ThreadDraft(projectId, model ?: ModelOption("", "")), menuTarget?.instanceId, modelPillEnabled)
    }
    fun selectMenuItem(item: ComposerMenuItem) {
        val trigger = menu.trigger ?: return
        val selection = applyComposerMenuSelection(promptValue.text, trigger, item)
        if (selection.openModelPicker && !modelPillEnabled) return
        editPrompt(composerSelectionValue(selection))
        if (selection.openModelPicker) { keyboard?.hide(); modelMenu = true } else promptFocus.requestFocus()
    }

    val activity = remember(state.threads) { projectActivity(state.threads) }
    // The scratch project has a row of its own ("No project") above the list.
    val ordered = remember(state.projects, activity) { projectsByRecentActivity(state.projects.filter { !it.isScratch }, activity) }
    val searchable = ordered.size > RECENT_PROJECT_LIMIT
    val searching = query.isNotBlank()
    val filtered = remember(ordered, query) { searchProjects(ordered, query) }
    val shown = when {
        expanded || searching || filtered.size <= RECENT_PROJECT_LIMIT -> filtered
        else -> {
            val head = filtered.take(RECENT_PROJECT_LIMIT)
            val selected = filtered.firstOrNull { it.id == projectId }
            if (selected == null || selected in head) head else filtered.take(RECENT_PROJECT_LIMIT - 1) + selected
        }
    }
    val hidden = filtered.size - shown.size
    val fixedClock = LocalFixedClock.current
    val now = remember { fixedClock ?: System.currentTimeMillis() }
    fun lastActive(id: String) = activity[id]?.let { relativeThreadTime(java.time.Instant.ofEpochMilli(it).toString(), now) }
    val noProjectShown = (scratchProject != null || (projectAdd.actions != null && state.addProjectConfig?.scratchSupported == true)) &&
        (!searching || NO_PROJECT.contains(query.trim(), ignoreCase = true))

    // The layout pieces are shared by the one-column body (phone sheet, 520dp dialog) and the two-pane body (640dp dialog).
    val titleRow: @Composable () -> Unit = {
        Row(Modifier.padding(start = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("New thread", style = MaterialTheme.typography.headlineSmall, color = c.text, modifier = Modifier.weight(1f))
            TfIconButton(TfIcons.Close, "Close", dismiss, Modifier.size(48.dp), tint = c.text)
        }
    }
    val addProjectEntry: @Composable () -> Unit = {
        projectAdd.actions?.let { actions -> AddProjectEntry(state, actions::open) }
    }
    val noProjectRow: @Composable () -> Unit = {
        if (noProjectShown) NoProjectRow(
            selected = withoutProject, enabled = scratchProject != null || state.canOpenScratchProject, busy = scratchOpen?.busy == true,
            detail = scratchProject?.let { lastActive(it.id) }, error = scratchOpen?.error.takeIf { scratchProject == null }, onClick = ::chooseNoProject,
        )
    }
    val projectPicker: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp).heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("PROJECT", style = TrefoilType.section, color = c.muted, modifier = Modifier.weight(1f))
        }
        AnimatedContent(
            selectedProject.takeIf { collapsed }, label = "projectPicker",
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(100)) using SizeTransform(clip = false) },
        ) { target ->
            if (target != null) SelectedProjectPill(target) { pickerCollapsed = false; userExpanded = true }
            else Column {
                if (searchable) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search projects") }, shape = TfFieldShape, colors = tfFieldColors(),
                    leadingIcon = { Icon(TfIcons.Search, null, Modifier.size(18.dp), tint = c.muted) },
                    trailingIcon = { if (query.isNotEmpty()) TfIconButton(TfIcons.Close, "Clear search", { query = "" }, iconSize = 18.dp, tint = c.muted) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { if (searching) filtered.firstOrNull()?.let { chooseProject(it.id) } ?: run { if (noProjectShown) chooseNoProject() } }),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).semantics { contentDescription = "Search projects" })
                if (state.projects.isEmpty() && !noProjectShown) Text("No projects reported by this environment.", style = TrefoilType.preview, color = c.muted, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
                else if (filtered.isEmpty() && !noProjectShown) Text("No projects match \"${query.trim()}\".", style = TrefoilType.preview, color = c.muted, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
                Column(Modifier.padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    noProjectRow()
                    shown.forEach { project ->
                        ProjectRow(project, project.id == projectId, lastActive(project.id)) { chooseProject(project.id) }
                    }
                    if (hidden > 0) Row(
                        Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp)).focusRing().handPointer().clickable(role = Role.Button, onClickLabel = "Show all projects", onClick = { expanded = true })
                            .semantics(mergeDescendants = true) { contentDescription = "Show all ${filtered.size} projects" }.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Show all ${filtered.size} projects", style = TrefoilType.meta.copy(fontSize = 14.sp), color = c.accent, modifier = Modifier.weight(1f))
                        Icon(TfIcons.ChevronDown, null, Modifier.size(16.dp), tint = c.accent)
                    }
                    addProjectEntry()
                }
            }
        }
    }

    // Two panes show every project at once, so there is nothing to collapse and a pick or a focus change keeps the search.
    val projectColumn: @Composable () -> Unit = {
        Column(Modifier.width(NEW_THREAD_PROJECT_COLUMN_WIDTH).fillMaxHeight().background(c.rail)) {
            Text("PROJECT", style = TrefoilType.section, color = c.muted, modifier = Modifier.padding(start = 20.dp, end = 16.dp, top = 20.dp, bottom = 8.dp))
            // The 216dp column is too narrow for "Search projects" next to the icon: the shorter hint stays on one line (the accessible name is unchanged).
            if (ordered.size > 1) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search", maxLines = 1) }, shape = TfFieldShape, colors = tfFieldColors(),
                leadingIcon = { Icon(TfIcons.Search, null, Modifier.size(18.dp), tint = c.muted) },
                trailingIcon = { if (query.isNotEmpty()) TfIconButton(TfIcons.Close, "Clear search", { query = "" }, iconSize = 18.dp, tint = c.muted) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (searching) filtered.firstOrNull()?.let { awaitingScratch = null; pickProject(it.id) } ?: run { if (noProjectShown) chooseNoProject() } }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp).semantics { contentDescription = "Search projects" })
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (state.projects.isEmpty() && !noProjectShown) Text("No projects reported by this environment.", style = TrefoilType.preview, color = c.muted, modifier = Modifier.padding(start = 12.dp, top = 6.dp))
                else if (filtered.isEmpty() && !noProjectShown) Text("No projects match \"${query.trim()}\".", style = TrefoilType.preview, color = c.muted, modifier = Modifier.padding(start = 12.dp, top = 6.dp))
                noProjectRow()
                filtered.forEach { project -> ProjectRow(project, project.id == projectId, lastActive(project.id)) { awaitingScratch = null; pickProject(project.id) } }
                addProjectEntry()
            }
        }
    }

    val editor: @Composable (Dp, Boolean) -> Unit = { top, collapsesPicker ->
        // The list sits above the field (inside the scrolling sheet, which already lifts above the keyboard), as in the conversation.
        if (clone != null) ProjectCloneBanner(state, clone, selectedProject?.title.orEmpty(), projectAdd, Modifier.padding(top = top))
        val gap = if (clone != null) 8.dp else top
        ComposerMenuPopover(menu, ::selectMenuItem, Modifier.padding(top = gap, bottom = 6.dp))
        Column(Modifier.padding(top = if (menu.shown) 0.dp else gap).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(c.s1).border(1.dp, c.line, RoundedCornerShape(24.dp))) {
            ComposerAttachmentChips(attachments.of(attachmentKey), { id -> attachmentKey?.let { attachments.onRemove(it, id) } }, { id -> attachmentKey?.let { attachments.onRetry(it, id) } })
            // Material's TextField taken apart (BasicTextField plus its DecorationBox, same look) so the prompt scrolls past 10 lines
            // with a drag and keeps the caret and dragged selection handles in view; see MultilineFieldScroll.
            val promptStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 24.sp)
            val promptColors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, disabledContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
                cursorColor = c.accent, focusedPlaceholderColor = c.muted, unfocusedPlaceholderColor = c.muted,
            )
            val promptInteraction = remember { MutableInteractionSource() }
            val promptFocused by promptInteraction.collectIsFocusedAsState()
            val promptScroll = rememberMultilineFieldScroll(promptValue, 10, promptStyle, verticalPadding = 32.dp)
            CompositionLocalProvider(LocalTextSelectionColors provides promptColors.textSelectionColors) {
                BasicTextField(
                    promptValue, ::editPrompt,
                    Modifier.fillMaxWidth().defaultMinSize(TextFieldDefaults.MinWidth, TextFieldDefaults.MinHeight).heightIn(min = 140.dp).then(menu.keys).then(promptScroll.modifier)
                        // After the scroll viewport, so both attach to the field's own focus target.
                        .focusRequester(promptFocus).onFocusChanged { if (it.isFocused && collapsesPicker && selectedProject != null) collapsePicker() },
                    enabled = promptEditable, minLines = 5, interactionSource = promptInteraction, onTextLayout = promptScroll.onTextLayout,
                    textStyle = promptStyle.copy(color = when { !promptEditable -> promptColors.disabledTextColor; promptFocused -> promptColors.focusedTextColor; else -> promptColors.unfocusedTextColor }),
                    cursorBrush = SolidColor(promptColors.cursorColor),
                    decorationBox = { inner ->
                        TextFieldDefaults.DecorationBox(promptValue.text, { Box(promptScroll.textModifier) { inner() } }, promptEditable, singleLine = false,
                            visualTransformation = VisualTransformation.None, interactionSource = promptInteraction,
                            placeholder = { Text("What should the agent do?", fontSize = 17.sp, lineHeight = 24.sp) }, colors = promptColors)
                    },
                )
            }
            val actionRowPadding = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp, top = 2.dp)
            DictationActionRow(dictationTarget, ::insertDictation, actionRowPadding, editable = promptEditable) { Row(Modifier.fillMaxWidth().then(actionRowPadding), verticalAlignment = Alignment.CenterVertically) {
                if (attachmentHold != null) Text(attachmentHold, Modifier.weight(1f).padding(start = 8.dp).testTag("attachment-hold-notice"), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.amber)
                else if (clone != null) Text(CLONE_HOLD, Modifier.weight(1f).padding(start = 8.dp).testTag("clone-hold-notice"), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.amber)
                else if (cloneStatusLoading) Text(CLONE_STATUS_HOLD, Modifier.weight(1f).padding(start = 8.dp).testTag("clone-status-hold-notice"), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.muted)
                else if (forkRefused && forkTyped) Text(FORK_UNAVAILABLE, Modifier.weight(1f).padding(start = 8.dp).testTag("fork-notice"), style = TrefoilType.meta.copy(fontSize = 12.sp), color = c.red)
                else Spacer(Modifier.weight(1f))
                AttachButton(attachmentKey)
                DictationMicButton(dictationTarget, enabled = promptEditable,
                    hints = { dictationHintInput(state, dictationKey!!, promptValue.text.substring(0, promptValue.selection.min.coerceIn(0, promptValue.text.length))) })
                TfTooltip("Start") { FilledIconButton(
                    onClick = { startThread() }, enabled = canStart, modifier = Modifier.size(48.dp).focusRing().handPointer(canStart),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = c.accent, contentColor = c.onAccent, disabledContainerColor = c.accent.copy(alpha = .35f), disabledContentColor = c.onAccent.copy(alpha = .7f)),
                ) { Icon(TfIcons.Send, "Start") } }
            } }
        }

        FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            var effortMenu by remember { mutableStateOf(false) }
            var modeMenu by remember { mutableStateOf(false) }
            Box {
                val modelsLoading = modelPickerLoading(state.models, state.connection)
                val driver = modelDriver(model, state.providers)
                val account = modelAccount(model, state.providers)
                SheetPill(modelPillLabel(model, explicitOptions, modelsLoading, empty = "No models"), TfIcons.Sparkle, withAccountName(modelPillDescription(model, explicitOptions, modelsLoading), account), enabled = state.models.isNotEmpty() || modelsLoading,
                    leading = { ModelPillIcon(driver, 16.dp, account) }) { modelMenu = true }
            }
            if (model != null && reasoning != null) {
                val choices = reasoning.selectableChoices
                val current = reasoningChoice(model, explicitOptions)
                val currentIndex = choices.indexOfFirst { it.id == current?.id }
                val currentLabel = current?.label ?: "Default"
                Box {
                    SheetPill(null, TfIcons.effort(effortBarCount(currentIndex, choices.size)), "${reasoning.label.ifBlank { "Reasoning" }}: $currentLabel") { effortMenu = true }
                    DropdownMenu(effortMenu, { effortMenu = false }, containerColor = c.sheet, shape = RoundedCornerShape(16.dp)) {
                        choices.forEachIndexed { index, option ->
                            DropdownMenuItem(
                                text = { Column { Text(option.label); option.description?.let { Text(it, style = TrefoilType.meta, color = c.muted) } } },
                                leadingIcon = { Icon(TfIcons.effort(effortBarCount(index, choices.size)), null, Modifier.size(18.dp), tint = c.muted) },
                                trailingIcon = { if (option.id == current?.id) Icon(TfIcons.Check, null, Modifier.size(18.dp), tint = c.accent) },
                                onClick = { if (loaded) { chosenEffort = option.id; touched = true; persist(effort = option.id) }; effortMenu = false })
                        }
                    }
                }
            }
            Box {
                SheetPill(null, mode.icon, "Access: ${mode.label}") { modeMenu = true }
                DropdownMenu(modeMenu, { modeMenu = false }, containerColor = c.sheet, shape = RoundedCornerShape(16.dp)) {
                    allowedModes.forEach { option ->
                        DropdownMenuItem(
                            text = { Column { Text(option.label); Text(option.description, style = TrefoilType.meta, color = c.muted) } },
                            leadingIcon = { Icon(option.icon, null, Modifier.size(18.dp), tint = c.muted) },
                            trailingIcon = { if (option == mode) Icon(TfIcons.Check, null, Modifier.size(18.dp), tint = c.accent) },
                            onClick = { if (loaded) { chosenMode = option.wire; touched = true; persist(modeWire = option.wire) }; modeMenu = false })
                    }
                }
            }
            if (!withoutProject) Box {
                SheetPill(null, envMode.icon, "Workspace: ${envMode.label}") { envMenu = true }
                DropdownMenu(envMenu, { envMenu = false }, containerColor = c.sheet, shape = RoundedCornerShape(16.dp)) {
                    ThreadEnvMode.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Column { Text(option.label); Text(option.description, style = TrefoilType.meta, color = c.muted) } },
                            leadingIcon = { Icon(option.icon, null, Modifier.size(18.dp), tint = c.muted) },
                            trailingIcon = { if (option == envMode) Icon(TfIcons.Check, null, Modifier.size(18.dp), tint = c.accent) },
                            onClick = { if (loaded) { chosenEnv = option.wire; touched = true; persist(envWire = option.wire) }; envMenu = false })
                    }
                }
            }
        }
        if (state.models.isEmpty() && !modelPickerLoading(state.models, state.connection)) Text("No models reported by this environment. Reconnect to refresh configuration.", style = TrefoilType.meta, color = c.muted, modifier = Modifier.padding(start = 4.dp, top = 10.dp))
    }

    // The container's own width picks the layout: the 640dp dialog is two panes, the 520dp dialog and the phone sheet one column.
    BoxWithConstraints(modifier.fillMaxWidth().onPreviewKeyEvent { event ->
        if (!isStartThreadChord(event)) return@onPreviewKeyEvent false
        // While the IME composes, the key belongs to it (the message box does the same): starting now would send half-composed text.
        if (promptValue.composition != null) return@onPreviewKeyEvent false
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 && canStart && !startedByKey) {
            startedByKey = startThread()
        }
        true
    }) {
        if (maxWidth >= AdaptiveSpec.DialogNewThreadWidth.dp) {
            val height = if (constraints.hasBoundedHeight) minOf(maxHeight, NEW_THREAD_TWO_PANE_HEIGHT) else NEW_THREAD_TWO_PANE_HEIGHT
            Row(Modifier.fillMaxWidth().height(height)) {
                projectColumn()
                VerticalDivider(color = c.line)
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 20.dp)) {
                    titleRow()
                    editor(0.dp, false)
                }
            }
        } else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            titleRow()
            projectPicker()
            editor(20.dp, true)
        }
        // Outside the layout branches so the picker keeps its place when the dialog crosses 840dp; it is a window of its own.
        if (modelMenu) ModelPickerSheet(
            models = state.models, providers = state.providers, current = model, explicit = explicitOptions, enabled = loaded, dismiss = { modelMenu = false },
            onSetModel = { option -> state.models.indexOfFirst { it.sameModelAs(option) }.takeIf { it >= 0 && loaded }?.let { index -> modelIndex = index; touched = true; persist(index = index) } },
            // An effort pick takes the chosenEffort path, the Fast switch the chosenFast one; both persist with the draft.
            onSetModelOption = { id, value ->
                val effortId = model?.reasoning?.id
                val effort = id == effortId && value is String
                val fast = id == FAST_MODE_OPTION_ID && value is Boolean && model?.fastMode != null
                if (loaded && model != null && (effort || fast)) {
                    // A pick can move the other control's earlier pick, which is then kept as it moved.
                    val next = model.pickOptionValue(explicitOptions, id, value)
                    if (effort) chosenEffort = value as String else if (chosenEffort != null) chosenEffort = next[effortId] as? String
                    if (fast) chosenFast = value as Boolean else if (chosenFast != null) chosenFast = next[FAST_MODE_OPTION_ID] as? Boolean
                    touched = true; persist()
                }
            },
            preferences = state.modelPreferences, canWriteSettings = state.canWriteSettings, onToggleFavorite = onSetModelFavorite, showFast = true,
            loading = modelPickerLoading(state.models, state.connection),
        )
    }
}

@Composable
private fun SelectedProjectPill(project: Project, onClick: () -> Unit) {
    val c = Tf.colors
    val title = if (project.isScratch) NO_PROJECT else project.title
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.padding(top = 6.dp).height(40.dp).widthIn(max = 320.dp).clip(shape).border(1.dp, c.line, shape)
            .focusRing().handPointer().clickable(onClickLabel = "Change project", role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) { contentDescription = "Project: $title" }
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (project.isScratch) NoProjectTile(24.dp) else ProjectTile(project.title, size = 24.dp, key = project.id)
        Text(title, style = TrefoilType.meta.copy(fontSize = 14.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Icon(TfIcons.ChevronDown, null, Modifier.size(14.dp), tint = c.muted)
    }
}

/** "Add project" under the project list; says why when the connection cannot add one. */
@Composable
private fun AddProjectEntry(state: ClientState, onClick: () -> Unit) {
    val c = Tf.colors
    val enabled = state.canCreateProjects
    val reason = when {
        enabled -> null
        !state.addProjectOnline -> "Offline or out of date. Changes wait for a live connection."
        else -> "This connection cannot add projects."
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).focusRing().handPointer(enabled)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics(mergeDescendants = true) {}.testTag("add-project-entry")
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(TfIcons.Plus, null, Modifier.size(18.dp), tint = if (enabled) c.accent else c.muted)
        Column(Modifier.weight(1f)) {
            Text("Add project", style = TrefoilType.meta.copy(fontSize = 14.sp), color = if (enabled) c.accent else c.muted)
            reason?.let { Text(it, style = TrefoilType.meta, color = c.muted) }
        }
    }
}

/** One project in the picker: tile, title, and when it was last active plus where it lives. */
@Composable
private fun ProjectRow(project: Project, selected: Boolean, lastActive: String?, onClick: () -> Unit) {
    val c = Tf.colors
    val shape = RoundedCornerShape(12.dp)
    val detail = listOfNotNull(lastActive?.takeIf { it.isNotEmpty() }, shortProjectPath(project.path).takeIf { it.isNotEmpty() && it != project.title }).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(shape).background(if (selected) c.accentSoft else Color.Transparent)
            .focusRing().handPointer().clickable(role = Role.RadioButton, onClick = onClick).semantics(mergeDescendants = true) { this.selected = selected }
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ProjectTile(project.title, size = 32.dp, key = project.id)
        Column(Modifier.weight(1f)) {
            Text(project.title, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) Icon(TfIcons.Check, null, Modifier.size(18.dp), tint = c.accent)
    }
}

private const val NO_PROJECT = "No project"

/** Nothing to choose between: one project, not counting the scratch project beside it. */
private fun onlyOneProject(projects: List<Project>): Boolean = projects.isNotEmpty() && projects.count { !it.isScratch } <= 1

@Composable
private fun NoProjectTile(size: Dp) {
    val c = Tf.colors
    Box(Modifier.size(size).background(c.s2, RoundedCornerShape(7.dp)), contentAlignment = Alignment.Center) { Icon(TfIcons.Threads, null, Modifier.size(size / 2), tint = c.muted) }
}

/** Starts the thread in the server's scratch folder. [busy] while the server finds or creates it. */
@Composable
private fun NoProjectRow(selected: Boolean, enabled: Boolean, busy: Boolean, detail: String?, error: String?, onClick: () -> Unit) {
    val c = Tf.colors
    val shape = RoundedCornerShape(12.dp)
    val clickable = enabled && !busy
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(shape).background(if (selected) c.accentSoft else Color.Transparent)
            .focusRing().handPointer(clickable).clickable(enabled = clickable, role = Role.RadioButton, onClick = onClick).semantics(mergeDescendants = true) { this.selected = selected }
            .testTag("no-project-row").padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NoProjectTile(32.dp)
        Column(Modifier.weight(1f)) {
            Text(NO_PROJECT, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = if (enabled) c.text else c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (error != null) Text(error, style = TrefoilType.meta, color = c.red)
            else if (!detail.isNullOrEmpty()) Text(detail, style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (busy) WorkingSpinner(size = 18.dp) else if (selected) Icon(TfIcons.Check, null, Modifier.size(18.dp), tint = c.accent)
    }
}

@Composable
private fun SheetPill(label: String?, icon: ImageVector, description: String, enabled: Boolean = true, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val c = Tf.colors
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.height(36.dp).clip(shape).background(c.s2, shape).focusRing().handPointer(enabled).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description }.padding(horizontal = if (label == null) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (label == null) 4.dp else 6.dp),
    ) {
        if (leading != null) Box(Modifier.alpha(if (enabled) 1f else .5f)) { leading() }
        else Icon(icon, null, Modifier.size(if (label == null) 18.dp else 14.dp), tint = if (enabled) c.text else c.muted)
        if (label != null) Text(label, Modifier.weight(1f, fill = false), style = TrefoilType.meta, color = if (enabled) c.text else c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(TfIcons.ChevronDown, null, Modifier.size(14.dp), tint = c.muted)
    }
}

/** [effort] when [this] model offers it, so a pick made for another model is never stored or restored. */
private fun ModelOption?.offeredEffort(effort: String?): String? =
    effort?.takeIf { e -> this?.reasoning?.id?.let { offersOptionValue(it, e) } == true }

/** [fast] when [this] model has the Fast mode switch. */
private fun ModelOption?.offeredFast(fast: Boolean?): Boolean? = fast?.takeIf { this?.offersOptionValue(FAST_MODE_OPTION_ID, it) == true }
