// Adapted from T3 Code (MIT), packages/client-runtime/src/diffFileOrder.ts @ 513119bf6d
package com.tajchert.trefoil.core.model

private val LAST_TIER_PATH = Regex("""(?:^|/)(?:__snapshots__|dist|build|vendor)/|\.snap$""")

/** Source files (0), then tests (1), then generated files (2). */
private fun reviewTier(path: String): Int {
    // Build output and snapshots go last even when the breakdown counts them as code or test fixtures.
    if (LAST_TIER_PATH.containsMatchIn(path)) return 2
    return when (classifyChangedFile(path)) {
        ChangedFileKind.Generated -> 2
        ChangedFileKind.Tests, ChangedFileKind.Mocks -> 1
        ChangedFileKind.Code, ChangedFileKind.Docs -> 0
    }
}

// ICU orders punctuation before digits before letters, and compares letters case-insensitively first.
private const val ICU_PUNCTUATION = " _-,;:!?.'\"()[]{}@*/\\&#%`^+<=>|~$"

private fun collationRank(c: Char): Int = when {
    c.isLetter() -> 2000 + c.lowercaseChar().code
    c.isDigit() -> 1000 + c.code
    else -> ICU_PUNCTUATION.indexOf(c).let { if (it >= 0) it else ICU_PUNCTUATION.length + c.code }
}

/** Approximation of JS `localeCompare` for paths: punctuation < digits < letters, case-insensitive, lowercase first on ties. */
private val pathCollator = Comparator<String> { left, right ->
    val common = minOf(left.length, right.length)
    for (index in 0 until common) {
        val difference = collationRank(left[index]) - collationRank(right[index])
        if (difference != 0) return@Comparator difference
    }
    if (left.length != right.length) return@Comparator left.length - right.length
    for (index in left.indices) {
        val l = left[index]
        val r = right[index]
        if (l != r) return@Comparator if (l.isLowerCase()) -1 else 1
    }
    0
}

/** Keeps each directory's files together, in the order each entry first appears. */
private fun groupByDirectory(paths: List<String>, depth: Int = 0): List<String> {
    val groups = LinkedHashMap<String, MutableList<String>>()
    for (path in paths) {
        val segments = path.split('/')
        val key = if (segments.size > depth + 1) "${segments[depth]}/" else segments[depth]
        groups.getOrPut(key) { mutableListOf() }.add(path)
    }
    return groups.flatMap { (key, group) -> if (key.endsWith('/')) groupByDirectory(group, depth + 1) else group }
}

/** Where each file, and each directory (with a trailing slash), first appears in [paths]. */
fun diffFileTreePositions(paths: List<String>): Map<String, Int> {
    val positions = LinkedHashMap<String, Int>()
    paths.forEachIndexed { index, path ->
        positions[path] = index
        var directory = ""
        val segments = path.split('/')
        for (segment in segments.subList(0, segments.size - 1)) {
            directory += "$segment/"
            positions.putIfAbsent(directory, index)
        }
    }
    return positions
}

/**
 * Review order shared by every client: source, then tests, then generated files, each by path, with every directory kept
 * together so the list matches a file tree built from [diffFileTreePositions]. It reads paths only, never imports. A path
 * listed twice (a type change is a delete and an add under one path) keeps both entries, adjacent.
 */
fun orderDiffFilesForReview(paths: List<String>): List<String> {
    val tiers = paths.associateWith(::reviewTier).toMutableMap()
    for (base in generatedFlutterLocalizationBases(paths)) if (tiers[base] == 0) tiers[base] = 2
    return groupByDirectory(paths.sortedWith(compareBy<String> { tiers.getValue(it) }.then(pathCollator)))
}
