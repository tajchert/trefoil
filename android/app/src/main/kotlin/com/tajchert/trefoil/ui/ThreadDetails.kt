/* Rules adapted from T3 Code client-runtime state/models.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ConnectionStatus
import com.tajchert.trefoil.core.model.ProviderInstance
import com.tajchert.trefoil.core.model.ThreadSummary
import java.time.Instant

internal fun validThreadInstant(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
internal fun threadWorkStartedAt(thread: ThreadSummary): String? {
    fun valid(value: String?) = value?.takeIf { validThreadInstant(it) != null }
    if (thread.activityRunStartedAtPresent) return valid(thread.activityRunStartedAt)
    if (thread.latestRunCompletedAt == null && thread.latestRunId != null && thread.latestRunId == thread.activeRunId)
        return valid(thread.latestRunStartedAt) ?: valid(thread.latestRunRequestedAt)
    return null
}
internal fun formatWorkDuration(elapsedMillis: Long): String {
    val seconds = elapsedMillis.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    return when { seconds < 60 -> "${seconds}s"; minutes < 60 -> "${minutes}m"; else -> "${minutes / 60}h ${minutes % 60}m" }
}
internal fun threadStatusLabel(thread: ThreadSummary, now: Long, connection: ConnectionStatus = ConnectionStatus.Connected): String {
    val status = threadIndicator(thread, connection)
    val anchor = when (status.kind) {
        "working" -> threadWorkStartedAt(thread)
        "waiting" -> thread.latestRunCompletedAt
        else -> null
    }
    val elapsed = validThreadInstant(anchor)?.let { " ${formatWorkDuration(now - it)}" }.orEmpty()
    return status.label + elapsed
}
internal fun threadProviders(thread: ThreadSummary, catalog: List<ProviderInstance>): List<ProviderInstance> {
    val currentId = thread.providerInstanceId ?: thread.modelInstanceId ?: return emptyList()
    val current = catalog.firstOrNull { it.instanceId == currentId } ?: return emptyList()
    val previous = thread.providerInstanceHistory.filter { it != currentId }.takeLast(2)
    return previous.mapNotNull { id -> catalog.firstOrNull { it.instanceId == id } } + current
}
internal fun providerDisplayName(provider: ProviderInstance): String {
    val kind = when (provider.driver) { "codex" -> "Codex"; "claudeAgent" -> "Claude"; "opencode" -> "OpenCode"; "cursor" -> "Grok Build"; "grok" -> "Grok Build (legacy ACP)"; "githubCopilot" -> "GitHub Copilot"; else -> humanizeProviderSlug(provider.driver) }
    val supplied = provider.displayName?.trim()?.takeIf { it.isNotEmpty() }
    if (supplied != null && supplied != kind) return supplied
    if (provider.instanceId != provider.driver) return humanizeProviderSlug(provider.instanceId).ifBlank { supplied ?: kind }
    return supplied ?: kind
}
private fun humanizeProviderSlug(value: String): String = value.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace(Regex("[_-]+"), " ").trim()
    .split(Regex("\\s+")).joinToString(" ") { it.replaceFirstChar(Char::titlecase) }
/* Account initials adapted from T3 Code's providerInstanceDisplay.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
private val initialsPunctuation = Regex("(?:(?!['’])\\p{P})+")
private val initialsSpaces = Regex("[\\s\\p{Z}]+")
private val camelHump = Regex("(\\p{Ll})(\\p{Lu})")
private val grapheme = Regex("\\X")
private val visibleGlyph = Regex("[^\\p{M}\\u200d]")

/** Punctuation separates words, and a single camel-case word splits at its humps ("ClaudeProx"). */
private fun providerWords(label: String): List<String> {
    fun words(text: String) = text.split(initialsSpaces).map { it.trim('\'', '’') }.filter(visibleGlyph::containsMatchIn)
    val split = words(initialsPunctuation.replace(java.text.Normalizer.normalize(label, java.text.Normalizer.Form.NFC), " "))
    return if (split.size == 1) words(camelHump.replace(split[0], "$1 $2")) else split
}
private fun glyphs(word: String): List<String> = grapheme.findAll(word).map { it.value }.filter(visibleGlyph::containsMatchIn).toList()
private fun firstGlyph(word: String): String = glyphs(word).firstOrNull().orEmpty().uppercase(java.util.Locale.ROOT)

internal fun providerInitials(label: String): String {
    val words = providerWords(label)
    return if (words.size <= 1) glyphs(words.firstOrNull().orEmpty()).take(2).joinToString("").uppercase(java.util.Locale.ROOT)
    else words.take(2).joinToString("", transform = ::firstGlyph)
}

/** Pairs that tell one of several same-initials accounts apart, best first: they drop the words all [group] names start with. */
private fun distinguishingInitials(name: String, group: List<String>): List<String> {
    val lowered = group.map { label -> providerWords(label).map { it.lowercase(java.util.Locale.ROOT) } }
    val first = lowered.firstOrNull().orEmpty()
    var shared = 0
    while (shared < first.size && lowered.all { it.getOrNull(shared) == first[shared] }) shared++
    val words = providerWords(name)
    val own = words.drop(shared)
    if (shared == 0 || own.isEmpty()) return emptyList()
    return listOf(providerInitials(own.joinToString(" ")), firstGlyph(words[0]) + firstGlyph(own[0]), firstGlyph(words[shared - 1]) + firstGlyph(own[0]))
}

/**
 * [provider]'s badge letters, different from those of the other accounts on its driver. All of them are assigned at once and
 * the default account picks first, so an account reads the same letters everywhere.
 */
internal fun accountInitials(provider: ProviderInstance, catalog: List<ProviderInstance>): String {
    val siblings = catalog.filter { it.driver == provider.driver && (!provider.enabled || it.enabled) }
        .sortedByDescending { it.instanceId == it.driver }
    val names = siblings.map(::providerDisplayName)
    val initials = names.map(::providerInitials)
    val taken = initials.toMutableSet()
    siblings.forEachIndexed { index, sibling ->
        val group = names.filterIndexed { other, _ -> initials[other] == initials[index] }
        val resolved = (if (group.size > 1) distinguishingInitials(names[index], group).firstOrNull { it.isNotEmpty() && it !in taken } else null) ?: initials[index]
        taken += resolved
        if (sibling.instanceId == provider.instanceId) return resolved
    }
    return providerInitials(providerDisplayName(provider))
}

/** One foreground clock per list; snoozes wake at their deadline, not at the next minute. */
internal fun nextThreadClockDelay(now: Long, liveTiming: Boolean, snoozeDeadlines: List<Long>): Long {
    val interval = if (liveTiming) 1000L else 60_000L
    val boundary = interval - Math.floorMod(now, interval)
    val wake = snoozeDeadlines.filter { it > now }.minOrNull()?.let { it - now } ?: boundary
    return minOf(boundary, wake).coerceAtLeast(1)
}
