/* Pasted key detection and references adapted from T3 Code `packages/client-runtime/src/secretRequest.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/** The random part's alphabet, checked so camelCase names and readable slugs don't match. */
private enum class KeyBody { Alnum, Letters }

/** [pattern] matches a whole key: group 1 is the documented prefix; group 2, if any, the random part. */
private class KeyShape(val name: String, pattern: String, val body: KeyBody? = KeyBody.Alnum) { val pattern = Regex(pattern) }

// Whole-token matches on documented prefixes and lengths only: a false positive interrupts an ordinary paste, so an unlisted
// key shape is left alone.
private val KEY_SHAPES = listOf(
    KeyShape("OPENROUTER_API_KEY", "(sk-or-v1-)[0-9a-f]{64}", null),
    KeyShape("ANTHROPIC_API_KEY", "(sk-ant-(?:api03|admin01)-)([A-Za-z0-9_-]{93})AA"),
    KeyShape("CLAUDE_CODE_OAUTH_TOKEN", "(sk-ant-oat01-)[A-Za-z0-9_-]{80,120}"),
    KeyShape("OPENAI_API_KEY", "(sk-(?:proj|svcacct|admin)-)(?:[A-Za-z0-9_-]{74}|[A-Za-z0-9_-]{58})T3BlbkFJ(?:[A-Za-z0-9_-]{74}|[A-Za-z0-9_-]{58})"),
    KeyShape("OPENAI_API_KEY", "(sk-)[A-Za-z0-9]{20}T3BlbkFJ[A-Za-z0-9]{20}"),
    KeyShape("GITHUB_TOKEN", "(gh[pousr]_)[A-Za-z0-9]{36}"),
    KeyShape("GITHUB_TOKEN", "(github_pat_)[A-Za-z0-9]{22}_[A-Za-z0-9]{59}"),
    KeyShape("GOOGLE_API_KEY", "(AIza)[0-9A-Za-z_-]{35}"),
    KeyShape("GROQ_API_KEY", "(gsk_)[A-Za-z0-9]{52}"),
    KeyShape("XAI_API_KEY", "(xai-)[A-Za-z0-9]{80}"),
    KeyShape("HF_TOKEN", "(hf_)[A-Za-z]{34}", KeyBody.Letters),
    KeyShape("PERPLEXITY_API_KEY", "(pplx-)[A-Za-z0-9]{48}"),
    KeyShape("REPLICATE_API_TOKEN", "(r8_)[A-Za-z0-9]{37}"),
    KeyShape("STRIPE_SECRET_KEY", "((?:sk|rk)_(?:live|test)_)[A-Za-z0-9]{24,247}"),
    KeyShape("NPM_TOKEN", "(npm_)[A-Za-z0-9]{36}"),
    KeyShape("LINEAR_API_KEY", "(lin_api_)[A-Za-z0-9]{40}"),
    KeyShape("SENDGRID_API_KEY", "(SG\\.)[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}"),
    KeyShape("SLACK_TOKEN", "(xox[bp]-)[0-9]{6,}-[0-9]{6,}(?:-[0-9]{6,})?-[A-Za-z0-9]{24,64}", null),
)

// Build tools ship variables with these prefixes to the browser, so a NAME=value line using one holds a value its owner
// already publishes.
private val PUBLIC_ENV_PREFIXES = listOf("NEXT_PUBLIC_", "NUXT_PUBLIC_", "EXPO_PUBLIC_", "PUBLIC_", "VITE_", "REACT_APP_", "VUE_APP_", "GATSBY_", "STORYBOOK_")

private val ASSIGNMENT = Regex("""(?:export[ \t]+)?([A-Za-z_][A-Za-z0-9_]{0,63})[ \t]*=[ \t]*(["']?)([^\s"'#]+)\2(?:[ \t]*#.*)?""")

private const val MAX_DETECTED_CHARS = 512

/** A recognized key: [value] alone, the [name] its line gave it (or one guessed from its shape) and the line's own [text]. */
class PastedSecret(val value: String, val name: String, val text: String) {
    override fun toString() = "PastedSecret($name, redacted)"
}

/** The keys found in a paste, and the [text] that stays once their lines come out ("" when only blanks are left). */
class PastedSecrets(val secrets: List<PastedSecret>, val text: String) {
    override fun toString() = "PastedSecrets(${secrets.size}, redacted)"
}

/** [PastedSecrets] of one edit: [start] until [end] bound the inserted text in the edited one. */
class PastedSecretEdit(val start: Int, val end: Int, val secrets: List<PastedSecret>, val text: String) {
    override fun toString() = "PastedSecretEdit($start, $end, ${secrets.size}, redacted)"
}

// Random bodies have both cases with two capitals in a row somewhere (and a digit, when the alphabet has digits); camelCase
// names and Title-Case slugs almost never do.
private val TWO_CAPITALS = Regex("[A-Z]{2}")
private fun looksRandom(body: String, alphabet: KeyBody) =
    body.any { it in 'a'..'z' } && TWO_CAPITALS.containsMatchIn(body) && (alphabet == KeyBody.Letters || body.any { it in '0'..'9' })

private fun matchPastedKey(value: String): String? {
    for (shape in KEY_SHAPES) {
        val match = shape.pattern.matchEntire(value) ?: continue
        val body = match.groups.let { if (it.size > 2) it[2]?.value else null } ?: value.substring(match.groupValues[1].length)
        return if (shape.body != null && !looksRandom(body, shape.body)) null else shape.name
    }
    return null
}

/** T3 `detectPastedSecret`: the key when the whole [text] is one known API key shape, optionally as a single `NAME=value`. */
fun detectPastedSecret(text: String): PastedSecret? {
    val trimmed = jsTrim(text)
    if (trimmed.isEmpty() || trimmed.length > MAX_DETECTED_CHARS) return null
    val assignment = ASSIGNMENT.matchEntire(trimmed)
    val assigned = assignment?.groupValues?.get(1)
    if (assigned != null && PUBLIC_ENV_PREFIXES.any { assigned.startsWith(it, ignoreCase = true) }) return null
    val value = assignment?.groupValues?.get(3) ?: trimmed
    val name = matchPastedKey(value) ?: return null
    return PastedSecret(value, assigned ?: name, text)
}

private val LINE = Regex("""([^\r\n]*)(\r\n?|\n|\z)""")

/** T3 `detectPastedSecrets`: line by line, so a paste of several keeps its other lines. Null when there is no key. */
fun detectPastedSecrets(text: String): PastedSecrets? {
    val secrets = ArrayList<PastedSecret>()
    val remaining = StringBuilder()
    for (line in LINE.findAll(text)) {
        val secret = detectPastedSecret(line.groupValues[1])
        if (secret == null) remaining.append(line.value) else secrets += secret
    }
    return if (secrets.isEmpty()) null else PastedSecrets(secrets, if (remaining.all(::isJsWhitespace)) "" else remaining.toString())
}

// The shortest recognized key is longer than this, so typing never pays for detection.
private const val MIN_INSERT = 20

/** T3 `pastedSecretsInEdit`: the recognized keys one edit inserted, for a field that reports a paste only as a text change. */
fun pastedSecretsInEdit(previous: String, next: String): PastedSecretEdit? {
    if (next.length < MIN_INSERT) return null
    var prefix = 0
    while (prefix < previous.length && prefix < next.length && previous[prefix] == next[prefix]) prefix++
    var suffix = 0
    while (suffix < previous.length - prefix && suffix < next.length - prefix && previous[previous.length - 1 - suffix] == next[next.length - 1 - suffix]) suffix++
    // A replaced selection counts what was inserted, not how much the text grew.
    if (next.length - suffix - prefix < MIN_INSERT) return null
    // Keys are whole tokens; an insert sharing letters with its neighbours must not lose them.
    fun word(index: Int) = index in next.indices && !isJsWhitespace(next[index])
    var start = prefix
    var end = next.length - suffix
    if (word(start)) while (word(start - 1)) start--
    if (word(end - 1)) while (word(end)) end++
    val paste = detectPastedSecrets(next.substring(start, end)) ?: return null
    return PastedSecretEdit(start, end, paste.secrets, paste.text)
}

private const val MAX_NAME_CHARS = 64

/** T3 `uniquePastedSecretName`: [name], or `name_2`, `name_3`… within the 64 characters a reference allows. */
fun uniquePastedSecretName(name: String, taken: Set<String>): String {
    var candidate = name
    var index = 2
    while (candidate in taken) {
        val suffix = "_${index++}"
        candidate = name.take(MAX_NAME_CHARS - suffix.length) + suffix
    }
    return candidate
}

/** T3 `pastedSecretReference`: what the message carries in place of a stored key. The file path is all the agent needs. */
fun pastedSecretReference(name: String, file: String): String = "$name (saved in `$file`; read it inside commands and never print it)"

private const val REFERENCE_END = "never print it)"
private val REFERENCE = Regex("""\b([A-Za-z_][A-Za-z0-9_]{0,63}) \(saved in `([^`\r\n]+[\\/]secrets[\\/]files[\\/][0-9a-f]{32})`; read it inside commands and never print it\)""")

/** The names of the saved keys [text] refers to, in order. */
fun pastedSecretReferenceNames(text: String): List<String> =
    if (REFERENCE_END !in text) emptyList() else REFERENCE.findAll(text).map { it.groupValues[1] }.toList()

/**
 * T3 `linkPastedSecretReferences`: a sent message's display copy, where each saved-key reference is a `secret` context link
 * named by its key. Only display copies change; the message keeps the path.
 */
fun linkPastedSecretReferences(text: String): String {
    if (REFERENCE_END !in text) return text
    var index = 0
    return REFERENCE.replace(text) { "[${it.groupValues[1]}](t3-context://v1/secret/${toComposerContextId("secret", "${index++}")})" }
}

/** [text] with each saved-key reference reduced to the key's name, for one-line previews. */
fun pastedSecretReferencesToNames(text: String): String = if (REFERENCE_END !in text) text else REFERENCE.replace(text) { it.groupValues[1] }

/** Where saving the keys of a [PastedKeyOffer] stands. */
sealed interface PastedKeyStatus {
    /** Waiting for the user to choose. */
    data object Offered : PastedKeyStatus
    data object Saving : PastedKeyStatus
    data class Failed(val message: String) : PastedKeyStatus
    /** The last key may or may not have been saved. */
    data object Unknown : PastedKeyStatus
    /** Every key has a file; the composer puts the references in and takes the offer. */
    data object Saved : PastedKeyStatus
}

/**
 * Keys taken out of a paste before it reached the draft, waiting for the user's choice. Memory only: it holds the raw [pasted]
 * text, so it never goes into saved state, a draft or a log. [before], [rest] and [after] are the draft up to the paste, what
 * stayed of the paste itself, and the draft past it; [files] are the stored files of the first keys, in order.
 */
class PastedKeyOffer(
    val before: String, val rest: String, val pasted: String, val secrets: List<PastedSecret>,
    val files: List<String> = emptyList(), val status: PastedKeyStatus = PastedKeyStatus.Offered, val after: String = "",
) {
    fun with(files: List<String> = this.files, status: PastedKeyStatus = this.status) = PastedKeyOffer(before, rest, pasted, secrets, files, status, after)
    override fun toString() = "PastedKeyOffer(${secrets.size}, ${status::class.simpleName}, redacted)"

    /** Where the paste landed in [words]; null when they are no longer the draft it was taken out of. */
    private fun landing(words: String): Int? = (before.length + rest.length).takeIf { words == before + rest + after }

    /** [words] with the paste back exactly as it was, and the caret after it. If they changed meanwhile, the keys go at the end. */
    fun pastedAsText(words: String): Pair<String, Int> {
        if (landing(words) != null) return before + pasted + after to before.length + pasted.length
        val text = words + gap(words) + secrets.joinToString("\n") { it.text }
        return text to text.length
    }

    /** [words] with a reference per stored key where the paste landed, and the caret after them. */
    fun withReferences(words: String): Pair<String, Int> {
        val taken = pastedSecretReferenceNames(words).toHashSet()
        val references = secrets.zip(files) { secret, file -> pastedSecretReference(uniquePastedSecretName(secret.name, taken).also(taken::add), file) }
        val caret = landing(words) ?: words.length
        val head = words.substring(0, caret)
        val inserted = head + gap(head) + references.joinToString(" ") + " "
        return inserted + words.substring(caret) to inserted.length
    }

    private fun gap(text: String) = if (text.isEmpty() || isJsWhitespace(text.last())) "" else " "
}

/** The server refused to store a pasted key; [message] is its reason and never holds the key. */
class PastedSecretRefused(message: String) : IllegalStateException(message)
