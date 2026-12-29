/* Composer "/" command and "$" skill menu ported from T3 Code (MIT): packages/shared/src/composerTrigger.ts
 * (`detectComposerTrigger`, `isPathWord`, `isCurrencyAmountQuery`, `replaceTextRange`),
 * packages/shared/src/composerContextReferences.ts (`isInsideMarkdownCode`), packages/shared/src/searchRanking.ts
 * (`scoreQueryMatch`, `scoreSubsequenceMatch`), packages/client-runtime/src/providerSkills.ts (skill filters and
 * `resolveProviderSkillSourceKind`) and apps/mobile/src/features/threads/{use-composer-command-menu,composerSlashSkillSearch}.ts.
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

import java.text.Normalizer

/** A provider's slash command (`/name`); [inputHint] is the wire `input.hint`. */
data class ProviderSlashCommand(val name: String, val description: String? = null, val inputHint: String? = null)

/** A provider skill (`$name`). [userInvocable] false is an agent-only skill (Claude `user-invocable: false`). */
data class ProviderSkill(
    val name: String,
    val path: String,
    val enabled: Boolean = true,
    val displayName: String? = null,
    val description: String? = null,
    val shortDescription: String? = null,
    val scope: String? = null,
    val userInvocable: Boolean = true,
)

/** The slash commands and skills a provider instance offers in [cwd]; [pending] while the server is still scanning. */
data class ProviderCommandCatalog(
    val instanceId: String,
    val cwd: String,
    val slashCommands: List<ProviderSlashCommand>,
    val skills: List<ProviderSkill>,
    val pending: Boolean = false,
)

enum class ComposerTriggerKind { Slash, Skill }

/** The trigger token under the caret: it spans `[rangeStart, rangeEnd)` and [query] is the token without its prefix. */
data class ComposerTrigger(val kind: ComposerTriggerKind, val query: String, val rangeStart: Int, val rangeEnd: Int)

/**
 * The `/` or `$` trigger ending at [cursor] (a collapsed selection), or null. The token runs from the last whitespace
 * before the caret to the caret. `/` triggers anywhere unless its whole word holds another `/` or `\` (a path); `$` or
 * any other currency symbol triggers unless the rest reads as an amount (`$5`, `€9.99`, `$10k.`). Nothing triggers in
 * Markdown inline code or a fenced block (including one still being typed). The sigil is read as a code point, so a
 * supplementary currency symbol triggers too; a caret between the halves of a surrogate pair triggers nothing.
 */
fun detectComposerTrigger(text: String, cursor: Int): ComposerTrigger? {
    val caret = cursor.coerceIn(0, text.length)
    if (caret in 1 until text.length && text[caret - 1].isHighSurrogate() && text[caret].isLowSurrogate()) return null
    var index = caret - 1
    while (index >= 0 && !text[index].isWhitespace()) index--
    val tokenStart = index + 1
    val token = text.substring(tokenStart, caret)
    val trigger = when {
        token.startsWith("/") ->
            if (isPathWord(text, tokenStart, caret)) null
            else ComposerTrigger(ComposerTriggerKind.Slash, token.substring(1), tokenStart, caret)
        token.isNotEmpty() && isCurrencySymbol(token.codePointAt(0)) -> {
            val query = token.substring(Character.charCount(token.codePointAt(0)))
            if (isCurrencyAmountQuery(query)) null else ComposerTrigger(ComposerTriggerKind.Skill, query, tokenStart, caret)
        }
        else -> null
    }
    return trigger?.takeUnless { isInsideMarkdownCode(text, caret) }
}

/** A second slash or backslash makes the whole word a path, even when the caret precedes it. */
private fun isPathWord(text: String, wordStart: Int, cursor: Int): Boolean {
    var wordEnd = cursor
    while (wordEnd < text.length && !text[wordEnd].isWhitespace()) wordEnd++
    return text.substring(wordStart + 1, wordEnd).any { it == '/' || it == '\\' }
}

private fun isCurrencySymbol(codePoint: Int) = Character.getType(codePoint) == Character.CURRENCY_SYMBOL.toInt()

// T3 `CURRENCY_AMOUNT_QUERY`: any script's digits, ranges, `mn`/`bn`/`tn`, rates and the punctuation around them.
// The lookahead stops a long run of separators from being retried at every length.
private const val NUMBER = """\p{Nd}[\p{Nd},._٫٬]*(?![\p{Nd},._٫٬])"""
private const val AMOUNT = """$NUMBER(?:[kK]|[mMbBtT]n?|[eE]\p{Nd}+)?"""
private val CURRENCY_AMOUNT = Regex(
    """^[.٫]?$AMOUNT(?:[-–]\p{Sc}?(?:$AMOUNT)?)?(?:\+[\p{L}\p{M}]*|%)?(?:/\p{Sc}?(?:$NUMBER)?[\p{L}\p{M}]*)*""" +
        """[.,;:!?\p{Pe}*~"'«“‘‹’”»›…]*$""",
)

/** `$5`, `€9.99` and `$10k` are money, not skills, including the punctuation prose puts after one (`$10k.`, `($5)`). */
internal fun isCurrencyAmountQuery(query: String): Boolean = CURRENCY_AMOUNT.matches(query)

private val FENCE_OPENER = Regex("""^ {0,3}(`{3,}|~{3,})""")

/**
 * Whether [cursor] sits strictly inside Markdown code: an inline code span, a closed fenced block, or an unclosed fence
 * (which runs to the end of the text, the caret at its very end included). A light reading of what T3 parses with remark.
 */
internal fun isInsideMarkdownCode(markdown: String, cursor: Int): Boolean {
    if ('`' !in markdown && "~~~" !in markdown) return false
    return markdownCodeRanges(markdown).any { it.first < cursor && cursor < it.last + 1 }
}

/** Code ranges as `start..endExclusive-1`; an unclosed fence ends one past the text. */
private fun markdownCodeRanges(markdown: String): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    // Lines with their start offsets; the text between fences is scanned for inline code.
    var lineStart = 0
    var proseStart = 0
    var fence: Pair<String, Int>? = null // opener run and its line start
    while (lineStart <= markdown.length) {
        val newline = markdown.indexOf('\n', lineStart)
        val lineEnd = if (newline == -1) markdown.length else newline
        val line = markdown.substring(lineStart, lineEnd)
        val open = fence
        if (open == null) {
            val run = FENCE_OPENER.find(line)?.groupValues?.get(1)
            // A backtick fence's info string may not contain backticks.
            if (run != null && !(run[0] == '`' && '`' in line.substring(line.indexOf(run) + run.length))) {
                inlineCodeRanges(markdown, proseStart, lineStart, ranges)
                fence = run to lineStart
            }
        } else {
            val trimmed = line.trimStart(' ')
            val indent = line.length - trimmed.length
            val run = trimmed.takeWhile { it == open.first[0] }
            if (indent <= 3 && run.length >= open.first.length && trimmed.substring(run.length).isBlank()) {
                ranges += open.second until lineEnd
                fence = null
                proseStart = lineEnd
            }
        }
        if (newline == -1) break
        lineStart = newline + 1
    }
    val unclosed = fence
    if (unclosed != null) ranges += unclosed.second until markdown.length + 1
    else inlineCodeRanges(markdown, proseStart, markdown.length, ranges)
    return ranges
}

/** Inline code spans in `[start, end)`: a backtick run closed by the next run of the same length within the paragraph. */
private fun inlineCodeRanges(markdown: String, start: Int, end: Int, into: MutableList<IntRange>) {
    var index = start
    while (index < end) {
        if (markdown[index] != '`') { index++; continue }
        var runEnd = index
        while (runEnd < end && markdown[runEnd] == '`') runEnd++
        val length = runEnd - index
        val paragraphEnd = markdown.indexOf("\n\n", runEnd).let { if (it == -1 || it > end) end else it }
        var search = runEnd
        var closed = -1
        while (search < paragraphEnd) {
            if (markdown[search] != '`') { search++; continue }
            var closeEnd = search
            while (closeEnd < paragraphEnd && markdown[closeEnd] == '`') closeEnd++
            if (closeEnd - search == length) { closed = closeEnd; break }
            search = closeEnd
        }
        if (closed == -1) { index = runEnd; continue }
        into += index until closed
        index = closed
    }
}

/** A row of the composer command menu. */
sealed interface ComposerMenuItem {
    /** Stable row key. */
    val key: String

    /** `/model`: clears the trigger and opens the model picker. */
    data object Model : ComposerMenuItem {
        override val key: String get() = "cmd:model"
    }

    /** `/side` or `/btw` ([alias]): a side question in a new side chat. */
    data class SideChat(val alias: String) : ComposerMenuItem {
        override val key: String get() = "cmd:$alias"
    }

    /** `/fork`: forks from the last response as soon as it is chosen. */
    data object Fork : ComposerMenuItem {
        override val key: String get() = "cmd:fork"
    }

    data class Command(val command: ProviderSlashCommand) : ComposerMenuItem {
        override val key: String get() = "pcmd:${command.name}"
    }

    data class Skill(val skill: ProviderSkill) : ComposerMenuItem {
        override val key: String get() = "skill:${skill.name}"
    }
}

enum class SkillSourceKind { App, Project, Personal, System, Other }

/** Where a skill comes from: plugin paths are apps, otherwise its `scope` (repo/project/workspace/local, user/personal, system). */
fun ProviderSkill.sourceKind(): SkillSourceKind {
    val normalized = path.replace('\\', '/')
    if ("/.codex/plugins/" in normalized || "/.agents/plugins/" in normalized) return SkillSourceKind.App
    return when (scope?.trim()?.lowercase()) {
        "repo", "repository", "project", "workspace", "local" -> SkillSourceKind.Project
        "user", "personal" -> SkillSourceKind.Personal
        "system" -> SkillSourceKind.System
        else -> SkillSourceKind.Other
    }
}

/**
 * [atMessageStart]: the trigger starts the message (offset 0, no quote or thread-reference chips). [hasConversation]:
 * the thread has a conversation to compact. [hasThread]: the composer belongs to an existing thread. [driver]: the
 * selected provider's driver (`codex`, `claudeAgent`, ...). [offersSideChat]: `/side` and `/btw` can start a side chat
 * here. [offersModel]: the model picker can open now (not, say, during a turn), so `/model` is offered. [offersFork]: the
 * thread can be forked now and the draft holds nothing but words, so `/fork` is offered.
 */
data class ComposerMenuContext(
    val atMessageStart: Boolean,
    val hasConversation: Boolean,
    val hasThread: Boolean,
    val driver: String?,
    val offersSideChat: Boolean = false,
    val offersModel: Boolean = true,
    val offersFork: Boolean = false,
)

private const val SKILL_MENU_LIMIT = 20

/**
 * The menu rows for [trigger]. Slash: `/model` (anywhere, while the picker can open), then at the message start only
 * `/side` and `/btw` (where side chats are offered), `/fork` (where a fork is) and the
 * provider's commands (never its own `fork`) matching the query (minus `compact` without a conversation, codex `feedback` without a thread, and
 * commands that duplicate a skill), then the ranked skills (mid-message too). Skill (`$`): up to 20 ranked skills.
 */
fun composerMenuItems(trigger: ComposerTrigger, catalog: ProviderCommandCatalog?, context: ComposerMenuContext): List<ComposerMenuItem> {
    val skills = catalog?.skills.orEmpty()
    return when (trigger.kind) {
        ComposerTriggerKind.Slash -> slashMenuItems(trigger.query, catalog?.slashCommands.orEmpty(), skills, context)
        ComposerTriggerKind.Skill -> skillMenuItems(trigger.query, skills)
    }
}

private val LATIN_LETTER = Regex("""\p{sc=Latin}\p{M}*""")
private val COMBINING_DIACRITIC = Regex("""[\u0300-\u036f]""")

/**
 * T3 `foldSearchText` (packages/shared/src/path.ts): lowercases and folds accented Latin letters ("Zażółć" -> "zazolc"),
 * leaving marks on other scripts intact. A final ς reads as σ, a curly apostrophe as a straight one.
 */
private fun foldSearchText(text: String): String {
    if (text.all { it.code < 128 }) return text.lowercase()
    return Normalizer.normalize(text.lowercase(), Normalizer.Form.NFC)
        .replace(LATIN_LETTER) { match ->
            val plain = match.value.map { AddProjectRules.LATIN_FOLDS[it] ?: it.toString() }.joinToString("")
            Normalizer.normalize(plain, Normalizer.Form.NFKD).replace(COMBINING_DIACRITIC, "")
        }
        .replace('ς', 'σ')
        .straightApostrophes()
}

/** Whether [name] is [query] as typed, accents included: "/résumé" typed in full ranks above "/resume". */
private fun isExactName(name: String, query: String): Boolean =
    Normalizer.normalize(name.lowercase().straightApostrophes(), Normalizer.Form.NFC) ==
        Normalizer.normalize(query.lowercase().straightApostrophes(), Normalizer.Form.NFC)

private fun slashMenuItems(typed: String, commands: List<ProviderSlashCommand>, skills: List<ProviderSkill>, context: ComposerMenuContext): List<ComposerMenuItem> {
    val query = foldSearchText(typed)
    val items = mutableListOf<ComposerMenuItem>()
    if (context.offersModel && "model".contains(query)) items += ComposerMenuItem.Model
    val visibleSkills = userInvocableSkills(skills)
    // Providers expand commands only at the start of a message.
    if (context.atMessageStart) {
        if (context.offersSideChat) for (alias in listOf("side", "btw")) if (alias.contains(query)) items += ComposerMenuItem.SideChat(alias)
        if (context.offersFork && "fork".contains(query)) items += ComposerMenuItem.Fork
        // Claude Code lists each user-invocable skill as a native command too; the skill row stands for it.
        val skillNames = visibleSkills.mapTo(HashSet()) { it.name.trim().lowercase() }
        for (command in commands.sortedBy { !isExactName(it.name, typed) }) {
            if (!foldSearchText(command.name).contains(query)) continue
            if (command.name.trim().lowercase() == "fork") continue
            if (command.name == "compact" && !context.hasConversation) continue
            if (command.name == "feedback" && context.driver == "codex" && !context.hasThread) continue
            if (command.name.trim().lowercase() in skillNames) continue
            items += ComposerMenuItem.Command(command)
        }
    }
    visibleSkills.mapNotNull { skill -> scoreSlashSkillQuery(skill, typed)?.let { skill to it } }
        .sortedBy { it.second }
        .mapTo(items) { ComposerMenuItem.Skill(it.first) }
    return items
}

private fun skillMenuItems(rawQuery: String, skills: List<ProviderSkill>): List<ComposerMenuItem> {
    val enabled = userInvocableSkills(skills)
    var leading = rawQuery.trim()
    while (leading.isNotEmpty() && isCurrencySymbol(leading.codePointAt(0))) leading = leading.substring(Character.charCount(leading.codePointAt(0)))
    fun fold(text: String) = text.lowercase().straightApostrophes()
    val query = fold(leading)
    if (query.isEmpty()) return enabled.take(SKILL_MENU_LIMIT).map(ComposerMenuItem::Skill)
    data class Ranked(val skill: ProviderSkill, val score: Int, val tieBreaker: String)
    return enabled.mapNotNull { skill ->
        val label = fold(skill.displayName ?: skill.name)
        listOfNotNull(
            scoreQueryMatch(fold(skill.name), query, 0, 2, 4, 6, fuzzyBase = 100, boundaryMarkers = NAME_BOUNDARIES),
            scoreQueryMatch(label, query, 1, 3, 5, 7, fuzzyBase = 110),
            scoreQueryMatch(fold(skill.shortDescription.orEmpty()), query, 20, 22, 24, 26),
            scoreQueryMatch(fold(skill.description.orEmpty()), query, 30, 32, 34, 36),
        ).minOrNull()?.let { Ranked(skill, it, "$label\u0000${skill.name}") }
    }.sortedWith(compareBy<Ranked> { it.score }.thenBy { it.tieBreaker })
        .take(SKILL_MENU_LIMIT)
        .map { ComposerMenuItem.Skill(it.skill) }
}

/** Enabled skills a user may start (not agent-only), first of each name (case-insensitive). */
private fun userInvocableSkills(skills: List<ProviderSkill>): List<ProviderSkill> =
    skills.filter { it.enabled && it.userInvocable }.distinctBy { it.name.trim().lowercase() }

private val NAME_BOUNDARIES = listOf("-", "_", "/")

/** Lower is better; null when [skill] does not match. `skill` alone, or a `skill:` prefix, narrows to skills only. */
internal fun scoreSlashSkillQuery(skill: ProviderSkill, query: String): Int? {
    if (!skill.enabled) return null
    val typed = query.lowercase().let { if (it == "skill") "" else it.removePrefix("skill:") }
    val skillQuery = foldSearchText(typed)
    if (skillQuery.isEmpty()) return 0
    // Upstream keeps accents apart for skills and folds them for commands only; folding both is what finds "Rédige" by "redige".
    return listOfNotNull(
        scoreQueryMatch(foldSearchText(skill.name), skillQuery, if (isExactName(skill.name, typed)) 0 else 1, 2, 4, 6, fuzzyBase = 100, boundaryMarkers = NAME_BOUNDARIES),
        scoreQueryMatch(foldSearchText(skill.displayName.orEmpty()), skillQuery, 1, 3, 5, 7, fuzzyBase = 110),
        scoreQueryMatch(foldSearchText(skill.shortDescription.orEmpty()), skillQuery, 20, 22, 24, 26),
        scoreQueryMatch(foldSearchText(skill.description.orEmpty()), skillQuery, 30, 32, 34, 36),
    ).minOrNull()
}

/** T3 `scoreQueryMatch`; [value] and [query] are already trimmed and lowercased (or folded). */
internal fun scoreQueryMatch(
    value: String,
    query: String,
    exactBase: Int,
    prefixBase: Int? = null,
    boundaryBase: Int? = null,
    includesBase: Int? = null,
    fuzzyBase: Int? = null,
    boundaryMarkers: List<String> = listOf(" ", "-", "_", "/"),
): Int? {
    if (value.isEmpty() || query.isEmpty()) return null
    if (value == query) return exactBase
    val penalty = minOf(64, maxOf(0, value.length - query.length))
    if (prefixBase != null && value.startsWith(query)) return prefixBase + penalty
    if (boundaryBase != null) {
        boundaryMarkers.mapNotNull { marker -> value.indexOf(marker + query).takeIf { it >= 0 }?.plus(marker.length) }.minOrNull()
            ?.let { return boundaryBase + it * 2 + penalty }
    }
    if (includesBase != null) {
        val index = value.indexOf(query)
        if (index >= 0) return includesBase + index * 2 + penalty
    }
    if (fuzzyBase != null) scoreSubsequenceMatch(value, query)?.let { return fuzzyBase + it }
    return null
}

/** T3 `scoreSubsequenceMatch`: [query]'s code points in order within [value], scored by position, gaps, span and length. */
internal fun scoreSubsequenceMatch(value: String, query: String): Int? {
    if (query.isEmpty()) return 0
    var queryIndex = 0
    var queryCodePoint = query.codePointAt(0)
    var firstMatch = -1
    var previousMatch = -1
    var gapPenalty = 0
    var valueIndex = 0
    while (valueIndex < value.length) {
        val codePoint = value.codePointAt(valueIndex)
        val step = Character.charCount(codePoint)
        if (codePoint == queryCodePoint) {
            if (firstMatch == -1) firstMatch = valueIndex
            if (previousMatch != -1) gapPenalty += valueIndex - previousMatch - 1
            previousMatch = valueIndex + step - 1
            queryIndex += step
            if (queryIndex == query.length) {
                val spanPenalty = previousMatch - firstMatch + 1 - query.length
                return firstMatch * 2 + gapPenalty * 3 + spanPenalty + minOf(64, value.length - query.length)
            }
            queryCodePoint = query.codePointAt(queryIndex)
        }
        valueIndex += step
    }
    return null
}

/** The composer after choosing a row: new [text] and [cursor]; [openModelPicker] for `/model`, [fork] for `/fork`. */
data class ComposerMenuSelection(val text: String, val cursor: Int, val openModelPicker: Boolean = false, val fork: Boolean = false)

/**
 * Replaces [trigger]'s range with the chosen row: `/name ` for commands and side chats, `$name ` for skills (the server
 * translates it per provider), absorbing one space already after the range; the caret lands after the insert. `/model`
 * only removes the trigger and asks for the model picker, `/fork` likewise asks for a fork.
 */
fun applyComposerMenuSelection(text: String, trigger: ComposerTrigger, item: ComposerMenuItem): ComposerMenuSelection {
    val start = trigger.rangeStart.coerceIn(0, text.length)
    val end = trigger.rangeEnd.coerceIn(start, text.length)
    val replacement = when (item) {
        ComposerMenuItem.Model -> return ComposerMenuSelection(text.substring(0, start) + text.substring(end), start, openModelPicker = true)
        ComposerMenuItem.Fork -> return ComposerMenuSelection(text.substring(0, start) + text.substring(end), start, fork = true)
        is ComposerMenuItem.SideChat -> "/${item.alias} "
        is ComposerMenuItem.Command -> "/${item.command.name} "
        is ComposerMenuItem.Skill -> "$${item.skill.name} "
    }
    val absorbedEnd = if (end < text.length && text[end] == ' ') end + 1 else end
    return ComposerMenuSelection(text.substring(0, start) + replacement + text.substring(absorbedEnd), start + replacement.length)
}

/** `/reload-skills` and `/reload-plugins` change what the provider offers: an accepted one makes the cached menu stale. */
fun isSkillReloadCommand(prompt: String): Boolean = prompt.trim().lowercase().let { it == "/reload-skills" || it == "/reload-plugins" }

/** Keyboards type curly apostrophes; folder names, commands and searches match the straight one. */
fun String.straightApostrophes(): String = replace('\u2018', '\'').replace('\u2019', '\'')
