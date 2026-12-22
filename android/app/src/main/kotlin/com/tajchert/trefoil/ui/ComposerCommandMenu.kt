package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.tajchert.trefoil.R
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ComposerMenuContext
import com.tajchert.trefoil.core.model.ComposerMenuItem
import com.tajchert.trefoil.core.model.ComposerTrigger
import com.tajchert.trefoil.core.model.ComposerTriggerKind
import com.tajchert.trefoil.core.model.ProviderCommandCatalog
import com.tajchert.trefoil.core.model.SkillSourceKind
import com.tajchert.trefoil.core.model.ThreadDraft
import com.tajchert.trefoil.core.model.composerMenuItems
import com.tajchert.trefoil.core.model.detectComposerTrigger
import com.tajchert.trefoil.core.model.sourceKind
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// The popover layout follows T3 Code mobile's ComposerCommandPopover (MIT, (c) T3 Tools): a small header, one-line rows of
// icon, label and muted description, a 180dp scroll cap, and the empty and loading texts.

/** How long the trigger must stay active before the provider catalog is asked for, so a passing "/" costs no request. */
internal const val COMPOSER_CATALOG_DEBOUNCE_MS = 150L
/** The core keeps a pending or failed catalog for 10 s before asking again; wait a little longer than that. */
private const val COMPOSER_CATALOG_RETRY_MS = 10_500L
private const val COMPOSER_CATALOG_ATTEMPTS = 3
private val MenuMaxHeight = 180.dp

/**
 * What the composer needs from the view model for `/` and `$` completion: the cached catalog for an (instance, folder)
 * pair, which never waits on the network, the fetch that fills it, and the revision (connection and provider catalog
 * basis) both answer for. All stay with the connected environment.
 */
data class ComposerCommandsUi(
    val peek: (instanceId: String, cwd: String) -> ProviderCommandCatalog? = { _, _ -> null },
    val load: suspend (instanceId: String, cwd: String) -> ProviderCommandCatalog? = { _, _ -> null },
    val revision: (instanceId: String, cwd: String) -> String? = { _, _ -> null },
    val debounceMs: Long = COMPOSER_CATALOG_DEBOUNCE_MS,
)

/** The provider instance and folder whose commands and skills a composer offers. */
internal data class ComposerCatalogTarget(val instanceId: String, val cwd: String)

/**
 * The selected model's provider instance and the folder the thread runs in (its own worktree, else the project root); a new-thread
 * draft uses its model and its project root. Null when either is unknown, which offers no provider commands.
 */
internal fun composerCatalogTarget(state: ClientState, draft: ThreadDraft?): ComposerCatalogTarget? {
    val instanceId = (if (draft != null) draft.model else state.selectedModel)?.instanceId?.takeIf { it.isNotBlank() } ?: return null
    val thread = if (draft != null) null else state.threads.firstOrNull { it.id == state.selectedThreadId }
    val project = state.projects.firstOrNull { it.id == (draft?.projectId ?: thread?.projectId) }
    val cwd = thread?.worktreePath?.takeIf { it.isNotBlank() } ?: project?.path?.takeIf { it.isNotBlank() } ?: return null
    return ComposerCatalogTarget(instanceId, cwd)
}

/** The trigger at the caret, only while nothing is selected. */
internal fun composerMenuTrigger(value: TextFieldValue): ComposerTrigger? =
    if (value.selection.collapsed) detectComposerTrigger(value.text, value.selection.start) else null

/**
 * Message-level commands (`/side`, provider commands) only complete at the very start of the words with no quote or thread
 * chip before them: a chip makes the words a continuation, not a message start. `/side` and `/btw` are offered only where a
 * side chat can start ([sideChatsAvailable]); `/model` only while the model picker can open ([modelPickerAvailable]); `/fork`
 * only while the thread can be forked ([forkAvailable]).
 */
internal fun composerMenuContext(
    trigger: ComposerTrigger, parts: ComposerParts, state: ClientState, draft: ThreadDraft?, instanceId: String?,
    modelPickerAvailable: Boolean = composerModelPickerAvailable(state), forkAvailable: Boolean = false,
): ComposerMenuContext =
    ComposerMenuContext(
        atMessageStart = trigger.rangeStart == 0 && parts.citations.isEmpty() && parts.references.isEmpty(),
        hasConversation = draft == null && state.messages.isNotEmpty(),
        hasThread = draft == null && state.selectedThreadId != null,
        driver = instanceId?.let { id -> state.providers.firstOrNull { it.instanceId == id }?.driver },
        offersSideChat = sideChatsAvailable(state, draft != null),
        offersModel = modelPickerAvailable,
        offersFork = forkAvailable,
    )

/** Whether the composer's model pill (and so `/model`) can open the picker: models are loading, or writable and listed. */
internal fun composerModelPickerAvailable(state: ClientState): Boolean =
    modelPickerLoading(state.models, state.connection) || (state.canWrite && !state.busy && state.models.isNotEmpty())

/** What hides the menu once dismissed: the trigger's kind and start, so a new trigger at the same offset shows it again. */
internal data class ComposerMenuDismissal(val kind: ComposerTriggerKind, val rangeStart: Int)

internal fun ComposerTrigger.dismissal() = ComposerMenuDismissal(kind, rangeStart)

/**
 * Asks [load] for the catalog once [debounceMs] has passed, and again after [retryMs] while the answer is still pending
 * (at most [attempts] times; the core applies its own cooldown). [onLoading] is true while a pending answer is awaited
 * (never for [quiet] runs, where a cached catalog is already shown); [onCatalog] gets every answer. Cancelling stops it.
 */
internal suspend fun loadComposerCatalog(
    instanceId: String, cwd: String, load: suspend (String, String) -> ProviderCommandCatalog?,
    quiet: Boolean, onLoading: (Boolean) -> Unit, onCatalog: (ProviderCommandCatalog) -> Unit,
    debounceMs: Long = COMPOSER_CATALOG_DEBOUNCE_MS, retryMs: Long = COMPOSER_CATALOG_RETRY_MS, attempts: Int = COMPOSER_CATALOG_ATTEMPTS,
) {
    if (!quiet) onLoading(true)
    try {
        delay(debounceMs)
        repeat(attempts) { attempt ->
            val answer = try { load(instanceId, cwd) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val catalog = answer ?: return
            onCatalog(catalog)
            if (!catalog.pending) return
            if (quiet) onLoading(true)
            if (attempt < attempts - 1) delay(retryMs)
        }
    } finally {
        onLoading(false)
    }
}

internal data class ComposerCatalogState(val catalog: ProviderCommandCatalog?, val loading: Boolean)

/** The client's cache is current for the revision; a fetched answer (say, the provider-level lists after a failure) only fills in. */
internal fun composerCatalogShown(peeked: ProviderCommandCatalog?, fetched: ProviderCommandCatalog?): ProviderCommandCatalog? = peeked ?: fetched

/**
 * The catalog to offer for [target] now while a trigger is [active]: what the client has cached, else what the fetch brought.
 * Everything is keyed on the client's revision too, so a reconnect to the same environment or a changed provider catalog
 * drops what was fetched and loads again.
 */
@Composable
internal fun rememberComposerCatalog(ui: ComposerCommandsUi, environmentId: String?, target: ComposerCatalogTarget?, active: Boolean): ComposerCatalogState {
    val revision = target?.let { ui.revision(it.instanceId, it.cwd) }
    var fetched by remember(environmentId, target, revision) { mutableStateOf<ProviderCommandCatalog?>(null) }
    var loading by remember(environmentId, target, revision) { mutableStateOf(false) }
    val current by rememberUpdatedState(ui)
    val live = active && target != null
    val peeked = if (live) ui.peek(target!!.instanceId, target.cwd) else null
    // Keyed on the trigger being active, not on what is typed: a keystroke must not cancel a fetch that is under way.
    LaunchedEffect(environmentId, target, live, revision) {
        if (!live || target == null) return@LaunchedEffect
        loadComposerCatalog(target.instanceId, target.cwd, { instance, cwd -> current.load(instance, cwd) },
            quiet = current.peek(target.instanceId, target.cwd)?.pending == false,
            onLoading = { loading = it }, onCatalog = { fetched = it }, debounceMs = current.debounceMs)
    }
    return ComposerCatalogState(composerCatalogShown(peeked, fetched), loading && live)
}

/**
 * What a field shows for `/` and `$` completion right now: the [trigger] at its caret, whether the list is [shown] (the trigger
 * exists and was not dismissed), its [items] and whether the catalog is still [loading]. [keys] is the Escape handler for the
 * field; Back is handled by [rememberComposerMenu] itself.
 */
internal class ComposerMenuState(
    val trigger: ComposerTrigger?, val shown: Boolean, val items: List<ComposerMenuItem>, val loading: Boolean, private val onDismiss: () -> Unit,
) {
    /** Hides the list for the current trigger until the trigger changes. */
    fun dismiss() = onDismiss()

    /** Escape hides the list while it shows; every other key (and Escape with no list) is left alone. */
    val keys: Modifier get() = Modifier.onPreviewKeyEvent { event ->
        if (shown && event.type == KeyEventType.KeyDown && event.key == Key.Escape) { dismiss(); true } else false
    }
}

/**
 * The completion state of one text field, shared by the conversation composer and the New thread prompt. The trigger is read from
 * [value] (caret only, no selection) while [enabled]; Escape or Back hides the list for that trigger until it changes, and it goes
 * away with the trigger. [context] describes where the field is (see [composerMenuContext]); the catalog comes for [target].
 */
@Composable
internal fun rememberComposerMenu(
    value: TextFieldValue, enabled: Boolean, commands: ComposerCommandsUi, environmentId: String?, target: ComposerCatalogTarget?,
    context: (ComposerTrigger) -> ComposerMenuContext,
): ComposerMenuState {
    val trigger = if (enabled) composerMenuTrigger(value) else null
    var dismissed by remember { mutableStateOf<ComposerMenuDismissal?>(null) }
    LaunchedEffect(trigger == null) { if (trigger == null) dismissed = null }
    val shown = trigger != null && trigger.dismissal() != dismissed
    val catalog = rememberComposerCatalog(commands, environmentId, target, shown)
    val items = if (shown) composerMenuItems(trigger!!, catalog.catalog, context(trigger)) else emptyList()
    fun dismiss() { trigger?.let { dismissed = it.dismissal() } }
    BackHandler(enabled = shown) { dismiss() }
    return ComposerMenuState(trigger, shown, items, catalog.loading, ::dismiss)
}

/** The list for [menu] when it is shown: rows come from [ComposerMenuState.items], a pick goes to [onSelect]. */
@Composable
internal fun ComposerMenuPopover(menu: ComposerMenuState, onSelect: (ComposerMenuItem) -> Unit, modifier: Modifier = Modifier) {
    if (menu.shown) ComposerCommandMenu(menu.trigger!!.kind, menu.items, menu.loading, onSelect, modifier)
}

internal enum class ComposerMenuIcon { Command, App, Project, Personal, System, Other }

/** One row as shown: [prefix] is the muted lead of a skill in the slash menu, [description] may be empty. */
internal data class ComposerMenuRow(val key: String, val icon: ComposerMenuIcon, val prefix: String?, val label: String, val description: String)

/** The row for [item] in the menu opened by [kind]; [modelDescription], [sideDescription] and [forkDescription] describe the built-in commands. */
internal fun composerMenuRow(item: ComposerMenuItem, kind: ComposerTriggerKind, modelDescription: String, sideDescription: String, skillPrefix: String = "skill:", forkDescription: String = ""): ComposerMenuRow = when (item) {
    is ComposerMenuItem.Model -> ComposerMenuRow(item.key, ComposerMenuIcon.Command, null, "/model", modelDescription)
    is ComposerMenuItem.SideChat -> ComposerMenuRow(item.key, ComposerMenuIcon.Command, null, "/${item.alias}", sideDescription)
    is ComposerMenuItem.Fork -> ComposerMenuRow(item.key, ComposerMenuIcon.Command, null, "/fork", forkDescription)
    is ComposerMenuItem.Command -> ComposerMenuRow(item.key, ComposerMenuIcon.Command, null, "/${item.command.name}", item.command.description ?: item.command.inputHint ?: "")
    is ComposerMenuItem.Skill -> ComposerMenuRow(
        item.key,
        when (item.skill.sourceKind()) {
            SkillSourceKind.App -> ComposerMenuIcon.App
            SkillSourceKind.Project -> ComposerMenuIcon.Project
            SkillSourceKind.Personal -> ComposerMenuIcon.Personal
            SkillSourceKind.System -> ComposerMenuIcon.System
            SkillSourceKind.Other -> ComposerMenuIcon.Other
        },
        skillPrefix.takeIf { kind == ComposerTriggerKind.Slash }, item.skill.displayName?.takeIf { it.isNotBlank() } ?: item.skill.name,
        item.skill.shortDescription ?: item.skill.description ?: "",
    )
}

private fun ComposerMenuIcon.vector(): ImageVector = when (this) {
    ComposerMenuIcon.Command -> TfIcons.Terminal
    ComposerMenuIcon.App -> TfIcons.Grid
    ComposerMenuIcon.Project -> TfIcons.Folder
    ComposerMenuIcon.Personal -> TfIcons.Person
    ComposerMenuIcon.System -> TfIcons.Settings
    ComposerMenuIcon.Other -> TfIcons.Cube
}

/**
 * The `/` (commands, then skills) or `$` (skills) completion list above the composer. Selecting a row calls [onSelect]; the
 * list never takes focus, so the field keeps the keyboard. [loading] shows "Loading…" instead of the empty text.
 */
@Composable
internal fun ComposerCommandMenu(kind: ComposerTriggerKind, items: List<ComposerMenuItem>, loading: Boolean, onSelect: (ComposerMenuItem) -> Unit, modifier: Modifier = Modifier) {
    val c = Tf.colors
    val header = stringResource(if (kind == ComposerTriggerKind.Slash) R.string.composer_menu_commands else R.string.composer_menu_skills)
    val modelDescription = stringResource(R.string.composer_menu_model_description)
    val sideDescription = stringResource(R.string.composer_menu_side_description)
    val forkDescription = stringResource(R.string.composer_menu_fork_description)
    val skillPrefix = stringResource(R.string.composer_menu_skill_prefix)
    Surface(modifier.fillMaxWidth().testTag("composer-command-menu"), shape = RoundedCornerShape(16.dp), color = c.s1, contentColor = c.text, border = BorderStroke(1.dp, c.line)) {
        Column {
            Text(header.uppercase(), Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp).semantics { heading() }, style = TrefoilType.section, color = c.muted, maxLines = 1)
            if (items.isEmpty()) {
                val empty = stringResource(when {
                    loading -> R.string.composer_menu_loading
                    kind == ComposerTriggerKind.Slash -> R.string.composer_menu_empty_commands
                    else -> R.string.composer_menu_empty_skills
                })
                Text(empty, Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("composer-command-menu-empty"),
                    style = TrefoilType.meta, color = c.muted)
            } else {
                LazyColumn(Modifier.heightIn(max = MenuMaxHeight)) {
                    itemsIndexed(items, key = { _, item -> item.key }) { index, item ->
                        val row = composerMenuRow(item, kind, modelDescription, sideDescription, skillPrefix, forkDescription)
                        ComposerCommandRow(row) { onSelect(item) }
                        if (index < items.lastIndex) HorizontalDivider(color = c.line)
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerCommandRow(row: ComposerMenuRow, onClick: () -> Unit) {
    val c = Tf.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).focusRing().handPointer().clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp).testTag("composer-command:${row.key}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(row.icon.vector(), null, Modifier.size(16.dp), tint = c.muted)
        Text(
            buildAnnotatedString {
                row.prefix?.let { withStyle(SpanStyle(color = c.muted)) { append(it) } }
                append(row.label)
            },
            style = TrefoilType.preview.copy(color = c.text), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        if (row.description.isNotEmpty()) Text(row.description, Modifier.weight(1f), style = TrefoilType.meta, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The field's value after [selection] was applied: the caret goes where the core put it. */
internal fun composerSelectionValue(selection: com.tajchert.trefoil.core.model.ComposerMenuSelection): TextFieldValue =
    TextFieldValue(selection.text, TextRange(selection.cursor.coerceIn(0, selection.text.length)))
