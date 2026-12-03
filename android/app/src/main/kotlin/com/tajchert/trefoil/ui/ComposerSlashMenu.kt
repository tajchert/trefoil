/* Slash command menu logic adapted from T3 Code ThreadRouteView (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.ui.adaptive.focusRing
import com.tajchert.trefoil.ui.adaptive.handPointer

/** An active `/` command token at the cursor in the composer text field. */
internal data class SlashTrigger(
    val rangeStart: Int,
    val rangeEnd: Int,
    val query: String,
)

internal sealed interface SlashMenuAction {
    data object OpenModelPicker : SlashMenuAction
    data class InsertText(val replacement: String) : SlashMenuAction
}

internal enum class SlashMenuCategory(val order: Int, val badge: String) {
    BuiltIn(0, "Built-in"),
    Provider(1, "Command"),
    Skill(2, "Skill"),
}

internal data class SlashMenuItem(
    val id: String,
    val category: SlashMenuCategory,
    val matchName: String,
    val label: String,
    val description: String,
    val action: SlashMenuAction,
)

/**
 * Detects a `/` trigger ending at [cursor] (like T3 Code's composer slash menu).
 * Ignores file paths containing additional slashes (e.g. `/Users/me/file`).
 */
internal fun detectSlashTrigger(text: String, cursor: Int): SlashTrigger? {
    if (cursor !in 1..text.length) return null
    var start = cursor
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    if (start >= cursor || text[start] != '/') return null
    val query = text.substring(start + 1, cursor)
    if ('/' in query) return null
    // Avoid firing in the middle of a token that continues with non-whitespace after cursor.
    if (cursor < text.length && !text[cursor].isWhitespace()) return null
    return SlashTrigger(rangeStart = start, rangeEnd = cursor, query = query)
}

/** Replaces the active [trigger] range with [replacement] and places the caret right after it. */
internal fun applySlashMenuSelection(value: TextFieldValue, trigger: SlashTrigger, replacement: String): TextFieldValue {
    val start = trigger.rangeStart.coerceIn(0, value.text.length)
    val end = trigger.rangeEnd.coerceIn(start, value.text.length)
    // Avoid duplicating a trailing space when one already follows the replaced token.
    val effectiveEnd = if (replacement.endsWith(' ') && end < value.text.length && value.text[end] == ' ') end + 1 else end
    val nextText = value.text.replaceRange(start, effectiveEnd, replacement)
    val nextCursor = start + replacement.length
    return TextFieldValue(nextText, TextRange(nextCursor))
}

/**
 * Builds and ranks slash command candidates for [trigger], matching T3 Code's built-in commands,
 * active provider `slashCommands`, and enabled user-invocable `skills`.
 */
internal fun buildSlashMenuItems(
    trigger: SlashTrigger,
    state: ClientState,
    draft: ThreadDraft?,
    hasAttachments: Boolean = false,
): List<SlashMenuItem> {
    val atStart = trigger.rangeStart == 0
    val isDraft = draft != null
    val activeInstanceId = (if (isDraft) draft.model.instanceId else state.selectedModel?.instanceId)
        ?: state.defaultModelSelection?.instanceId
        ?: state.models.firstOrNull()?.instanceId
    val catalog = activeInstanceId?.let { state.providerCommands[it] } ?: ProviderCommandCatalog()

    val items = mutableListOf<SlashMenuItem>()
    items += SlashMenuItem(
        id = "slash:model",
        category = SlashMenuCategory.BuiltIn,
        matchName = "model",
        label = "/model",
        description = "Switch response model for this thread",
        action = SlashMenuAction.OpenModelPicker,
    )
    if (atStart && !hasAttachments && sideChatsAvailable(state, isDraft)) {
        items += SlashMenuItem(
            id = "slash:side",
            category = SlashMenuCategory.BuiltIn,
            matchName = "side",
            label = "/side",
            description = "Ask a side question in a new side chat",
            action = SlashMenuAction.InsertText("/side "),
        )
        items += SlashMenuItem(
            id = "slash:btw",
            category = SlashMenuCategory.BuiltIn,
            matchName = "btw",
            label = "/btw",
            description = "Same as /side",
            action = SlashMenuAction.InsertText("/btw "),
        )
    }
    if (atStart) {
        val reserved = setOf("model", "side", "btw")
        val seen = mutableSetOf<String>()
        catalog.slashCommands.forEach { cmd ->
            val key = cmd.name.lowercase()
            if (key in reserved || !seen.add(key)) return@forEach
            items += SlashMenuItem(
                id = "provider-slash-command:${activeInstanceId.orEmpty()}:${cmd.name}",
                category = SlashMenuCategory.Provider,
                matchName = cmd.name,
                label = "/${cmd.name}",
                description = cmd.description ?: cmd.inputHint ?: "Run provider command",
                action = SlashMenuAction.InsertText("/${cmd.name} "),
            )
        }
    }
    catalog.skills.filter { it.userInvocable }.forEach { skill ->
        items += SlashMenuItem(
            id = "skill:${activeInstanceId.orEmpty()}:${skill.name}",
            category = SlashMenuCategory.Skill,
            matchName = skill.name,
            label = "/skill:${skill.name}",
            description = skill.shortDescription ?: skill.description ?: skill.scope?.let { "$it skill" } ?: "Run provider skill",
            action = SlashMenuAction.InsertText("$${skill.name} "),
        )
    }

    val query = trigger.query.trim().trimStart('/').lowercase()
    if (query.isEmpty()) return items
    return items.mapNotNull { item ->
        slashItemScore(item, query)?.let { score -> item to score }
    }.sortedWith(compareBy<Pair<SlashMenuItem, Int>>({ it.second }, { it.first.category.order }, { it.first.matchName.lowercase() }))
        .map { it.first }
}

private fun slashItemScore(item: SlashMenuItem, query: String): Int? {
    if (item.category == SlashMenuCategory.Skill) {
        if (query == "skill") return 0
        val skillQuery = query.removePrefix("skill:")
        if (skillQuery.isEmpty()) return 0
        val nameScore = matchTextScore(item.matchName.lowercase(), skillQuery, exact = 0, prefix = 2, boundary = 4, includes = 6)
        val descScore = matchTextScore(item.description.lowercase(), skillQuery, exact = 20, prefix = 22, boundary = 24, includes = 26)
        val best = listOfNotNull(nameScore, descScore).minOrNull()
        if (best != null) return best
        return if ("skill".startsWith(query)) 100 else null
    }
    val nameScore = matchTextScore(item.matchName.lowercase(), query, exact = 0, prefix = 2, boundary = 4, includes = 6)
    val descScore = matchTextScore(item.description.lowercase(), query, exact = 20, prefix = 22, boundary = 24, includes = 26)
    return listOfNotNull(nameScore, descScore).minOrNull()
}

private fun matchTextScore(value: String, query: String, exact: Int, prefix: Int, boundary: Int, includes: Int): Int? {
    if (value == query) return exact
    if (value.startsWith(query)) return prefix
    val idx = value.indexOf(query)
    if (idx < 0) return null
    val atBoundary = idx > 0 && value[idx - 1] in setOf('-', '_', '/', ' ')
    return if (atBoundary) boundary else includes
}

private val SLASH_MENU_MAX_HEIGHT = 220.dp

@Composable
internal fun SlashCommandMenu(
    items: List<SlashMenuItem>,
    onSelect: (SlashMenuItem) -> Unit,
) {
    val c = Tf.colors
    val shape = RoundedCornerShape(16.dp)
    Surface(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .testTag("slash-command-menu"),
        shape = shape,
        color = c.s1,
        contentColor = c.text,
        border = BorderStroke(1.dp, c.line),
        shadowElevation = 4.dp,
    ) {
        if (items.isEmpty()) {
            Text(
                "No matching command.",
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp).testTag("slash-command-empty"),
                style = TrefoilType.meta,
                color = c.muted,
            )
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = SLASH_MENU_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                items.forEach { item ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .focusRing()
                            .handPointer()
                            .clickable(role = Role.Button, onClick = { onSelect(item) })
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("slash-command-item:${item.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(slashItemIcon(item), null, Modifier.size(16.dp), tint = if (item.category == SlashMenuCategory.Skill) c.accent else c.muted)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                item.label,
                                style = TrefoilType.mono.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                color = c.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.description.isNotBlank()) {
                                Text(
                                    item.description,
                                    style = TrefoilType.meta.copy(fontSize = 12.sp),
                                    color = c.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            item.category.badge,
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.s2)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            style = TrefoilType.meta.copy(fontSize = 11.sp),
                            color = c.muted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private fun slashItemIcon(item: SlashMenuItem): ImageVector = when {
    item.id == "slash:model" -> TfIcons.Sparkle
    item.id == "slash:side" || item.id == "slash:btw" -> TfIcons.Agents
    item.category == SlashMenuCategory.Skill -> TfIcons.Bolt
    else -> TfIcons.Terminal
}
