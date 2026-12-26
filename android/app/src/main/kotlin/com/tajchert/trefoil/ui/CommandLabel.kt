package com.tajchert.trefoil.ui

internal enum class CommandAction { Read, Search, Run }

internal data class CommandLabel(val text: String, val action: CommandAction)

/**
 * Short label for a finished shell command: "Read B.kt", "Searched “foo” in a.csv", "Read 3 files and listed files", "Wrote a.py
 * and ran uv" or "Ran gradlew :app:test". Null when the command cannot be parsed, so the caller shows the command itself.
 *
 * Read and Search are claimed only when every step is known to do just that. Anything that writes, substitutes, loops or uses
 * an option this file does not know is "Ran <program>". A [failed] command only claims which programs ran, except a search with
 * [exitCode] 1, which found nothing. Option values are never shown. Runs during composition: one forward pass, no recursion.
 */
internal fun commandLabel(command: String, failed: Boolean = false, exitCode: Int? = null): CommandLabel? {
    if (command.length > maxParsedCommand) return null
    val lexer = ShellLexer(withoutShellWrapper(command))
    if (!lexer.run()) return null
    val script = parseScript(lexer.tokens) ?: return null
    val steps = script.steps
    val main = steps.filter { it.kind != StepKind.Noise }
    val plain = !lexer.effects && !lexer.substitution && !script.control && steps.none { it.effects } && main.none { it.conditional }
    if (plain) readOnlyLabel(main)?.let { label ->
        val noMatch = exitCode == 1 && label.action == CommandAction.Search && main.all { it.kind != StepKind.List && it.name != "find" }
        if (!failed || noMatch) return label.copy(text = boundedLabel(label.text))
    }
    // A step behind `||`, a test or an `if` may not have run: it is named only when nothing else can be.
    val named = main.filter { !it.conditional }.ifEmpty { main }.ifEmpty { if (lexer.substitution) emptyList() else steps }
    val writes = if (failed || script.control) emptyList() else named.filter { it.write != null && !it.conditional }
    val names = (named - writes.toSet()).mapTo(LinkedHashSet()) { it.name }.toList()
    val text = when {
        writes.isNotEmpty() -> writeLabel(writes) + when (names.size) {
            0 -> ""
            1 -> " and ran ${names[0]}"
            2 -> " and ran ${names[0]} and ${names[1]}"
            else -> " and ran ${names[0]} and ${names.size - 1} more"
        }
        names.isEmpty() -> return null
        names.size == 1 -> "Ran ${names[0]}"
        names.size == 2 -> "Ran ${names[0]} and ${names[1]}"
        else -> "Ran ${names[0]}, ${names[1]} and ${names.size - 2} more"
    }
    return CommandLabel(boundedLabel(text), CommandAction.Run)
}

/** What proven read-only [steps] did together, or null when one of them is not proven. */
private fun readOnlyLabel(steps: List<Step>): CommandLabel? {
    val reads = steps.filter { it.kind == StepKind.Read }
    val searches = steps.filter { it.kind == StepKind.Search }
    val lists = steps.any { it.kind == StepKind.List }
    val filters = steps.count { it.kind == StepKind.Filter }
    if (reads.size + searches.size + filters + steps.count { it.kind == StepKind.List } != steps.size) return null
    return when {
        reads.isEmpty() && searches.isEmpty() -> if (lists) CommandLabel("Listed files", CommandAction.Run) else null
        searches.isEmpty() && !lists -> CommandLabel(readLabel(reads), CommandAction.Read)
        reads.isEmpty() && !lists -> CommandLabel(searchLabel(searches), CommandAction.Search)
        else -> {
            val parts = listOfNotNull(if (reads.isEmpty()) null else readLabel(reads, maxNames = 1), if (searches.isEmpty()) null else "searched code", if (lists) "listed files" else null)
            val text = if (parts.size == 3) "${parts[0]}, ${parts[1]} and ${parts[2]}" else parts.joinToString(" and ")
            CommandLabel(text.replaceFirstChar { it.uppercaseChar() }, if (reads.isEmpty()) CommandAction.Search else CommandAction.Read)
        }
    }
}

private const val maxParsedCommand = 32_768
private const val maxShownPattern = 60

private fun readLabel(steps: List<Step>, maxNames: Int = 2): String {
    val files = steps.flatMap { it.files }.distinctBy { it.text }
    val names = files.map { it.baseName }
    return when {
        files.any { it.glob } -> "Read files"
        names.size > maxNames || names.distinct().size != names.size -> "Read ${names.size} files"
        else -> "Read ${names.joinToString(" and ")}"
    }
}

private fun writeLabel(steps: List<Step>): String {
    val targets = steps.map { it.write!! }.distinctBy { it.text }
    val verb = if (steps.all { it.write!!.redirect == Redirect.Append }) "Appended to" else "Wrote"
    return when {
        targets.size == 1 -> "$verb ${targets[0].takeIf { it.hasPlainName }?.baseName ?: "a file"}"
        // Two unknown names may be one file or two.
        targets.any { it.dynamic } -> "$verb files"
        else -> "$verb ${targets.size} files"
    }
}

private fun searchLabel(steps: List<Step>): String {
    val patterns = steps.map { it.pattern }.distinct()
    val file = steps.flatMap { it.files }.distinctBy { it.text }.singleOrNull()?.takeIf { !it.glob && it.hasPlainName && steps.all { step -> step.files.size == 1 } }?.baseName
    val suffix = if (file == null) "" else " in $file"
    return when {
        patterns.size > 2 -> "Searched code ${steps.size} times"
        patterns.any { it == null } -> "Searched ${file ?: "files"}"
        else -> "Searched ${patterns.joinToString(" and ") { "“$it”" }}$suffix"
    }
}

// region Lexer

/** Stands for text only the shell knows (`$var`, `$(…)`), so a name containing it is never shown. */
private const val dynamicMark = '\u0000'

/** One shell word with its quotes removed. [redirect] marks a redirection of standard input or output, not an argument. */
private class Word(val text: String, val quoted: Boolean = false, val glob: Boolean = false, val redirect: Redirect? = null) {
    val input: Boolean get() = redirect == Redirect.Read
    val dynamic: Boolean get() = dynamicMark in text
    val baseName: String get() = text.trimEnd('/').substringAfterLast('/')
    /** A real file or folder whose name can be shown. */
    fun isKeyword(words: Set<String>): Boolean = !quoted && redirect == null && text in words
    val hasPlainName: Boolean get() = baseName.let { it.isNotBlank() && it != "." && it != ".." && it != "-" && dynamicMark !in it && !secretShape.containsMatchIn(it) } &&
        !text.startsWith("/dev/") && !text.startsWith("/proc/")
}

/** A word, or an operator: `;` (also a newline), `&`, `&&`, `||`, `|`, `(`, `)`. */
private class ShellToken(val word: Word?, val op: String = "")

/** [Other] is output that ends up somewhere else than a plain `> file` says, [Ignore] never reaches the parser. */
private enum class Redirect { Read, Write, Append, Heredoc, Other, Ignore }

/** Unlike `shellSegments`, keeps what decides whether a command is a plain read: redirections, substitutions, heredocs and globs. */
private class ShellLexer(private val source: String) {
    val tokens = mutableListOf<ShellToken>()
    /** Writes to a file, or is fed a script or text by a heredoc. */
    var effects = false
    var substitution = false

    private class Heredoc(val delimiter: String, val stripTabs: Boolean)

    private var at = 0
    private val text = StringBuilder()
    private var started = false
    private var quoted = false
    private var glob = false
    private var redirect: Redirect? = null
    /** The redirection being read writes, unless its target turns out to be harmless. */
    private var pendingEffects = false
    private var inTest = false
    private val heredocs = mutableListOf<Heredoc>()

    private fun peek(offset: Int): Char? = source.getOrNull(at + offset)
    private fun append(char: Char) { text.append(char); started = true }

    /** False when the command is unbalanced or uses syntax that is not understood. */
    fun run(): Boolean {
        while (at < source.length) if (!step()) return false
        endWord()
        return redirect == null && !inTest
    }

    private fun step(): Boolean {
        val char = source[at]
        when {
            char == '\\' -> when (val next = peek(1)) {
                null -> { append(char); at++ }
                '\n' -> at += 2
                else -> { append(next); quoted = true; at += 2 }
            }
            char == '\'' -> {
                val end = source.indexOf('\'', at + 1)
                if (end < 0) return false
                text.append(source, at + 1, end); started = true; quoted = true; at = end + 1
            }
            char == '"' -> return doubleQuoted()
            char == '`' || char == '$' -> return expansion()
            char == '\n' -> { if (!operator(";", 1)) return false; at = skipHeredocs(heredocs, at) }
            char.isWhitespace() -> { endWord(); at++ }
            char == '#' && !started -> at = source.indexOf('\n', at).let { if (it < 0) source.length else it }
            inTest && !quoted && char in ";&|)" && text.contentEquals("]]") -> endWord() // `]];` closes the test; the operator is read next.
            inTest -> { append(char); at++ }
            char == ';' -> return peek(1) != ';' && peek(1) != '&' && operator(";", 1)
            char == '&' -> return when (peek(1)) {
                '&' -> operator("&&", 2)
                '>' -> { endWord(); effects = true; if (peek(2) == '>') startRedirect(Redirect.Append, 3) else startRedirect(Redirect.Write, 2) }
                else -> operator("&", 1)
            }
            char == '|' -> return if (peek(1) == '|') operator("||", 2) else operator("|", if (peek(1) == '&') 2 else 1)
            char == '(' -> return openParen()
            char == ')' -> return operator(")", 1)
            char == '<' || char == '>' -> return redirection(char)
            else -> { if (char == '*' || char == '?' || char == '[' || char == '{') glob = true; append(char); at++ }
        }
        return true
    }

    private fun doubleQuoted(): Boolean {
        started = true; quoted = true; at++
        while (at < source.length) {
            val char = source[at]
            when {
                char == '"' -> { at++; return true }
                char == '\\' && at + 1 < source.length -> {
                    val next = source[at + 1]
                    if (next !in "\"\\$`\n") text.append(char)
                    if (next != '\n') text.append(next)
                    at += 2
                }
                char == '`' || char == '$' -> if (!expansion(inQuotes = true)) return false
                else -> { text.append(char); at++ }
            }
        }
        return false
    }

    private fun expansion(inQuotes: Boolean = false): Boolean {
        val next = peek(1)
        when {
            source[at] == '`' -> { at = skipBackticks(at + 1); if (at < 0) return false }
            next == '(' && peek(2) == '(' -> { at = skipNested(at + 3, "aa"); if (at < 0) return false }
            next == '(' -> { substitution = true; at = skipNested(at + 2, ")"); if (at < 0) return false }
            next == '{' -> { at = skipNested(at + 2, braceCloser(at + 2, inQuotes).toString()); if (at < 0) return false }
            next == '\'' && !inQuotes -> {
                at += 2
                while (at < source.length && source[at] != '\'') { if (source[at] == '\\') append(source[at++]); if (at < source.length) append(source[at++]) }
                started = true; quoted = true; at++
                return at <= source.length
            }
            next == '"' && !inQuotes -> { at++; return true }
            next != null && (next.isLetter() || next == '_') -> { at++; while (at < source.length && (source[at].isLetterOrDigit() || source[at] == '_')) at++ }
            next != null && (next.isDigit() || next in "@*#?$!-") -> at += 2
            else -> { append('$'); at++; return true } // A lone `$`, as in the pattern `end$`.
        }
        append(dynamicMark)
        return true
    }

    private fun openParen(): Boolean {
        if (started) {
            if (!text.endsWith("=")) return false // `name()` defines a function; `*(…)` is an extended glob.
            if (text.contentEquals("=")) substitution = true // zsh `=(…)` runs a command.
            at = skipNested(at + 1, ")")
            append(dynamicMark)
            return at >= 0
        }
        if (peek(1) != '(') return operator("(", 1)
        at = skipNested(at + 2, "aa")
        if (at < 0 || source[at - 2] != ')') return false
        tokens += ShellToken(Word(arithmetic))
        return true
    }

    private fun redirection(char: Char): Boolean {
        val next = peek(1)
        if (next == '(') { // `<(…)`, `>(…)`
            substitution = true
            at = skipNested(at + 2, ")")
            append(dynamicMark)
            return at >= 0
        }
        var output = char == '>'
        if (started && !quoted && text.all { it.isDigit() }) { output = output && text.toString() == "1"; text.clear(); started = false } // The descriptor in `2>`.
        endWord()
        return when {
            char == '<' && next == '<' && peek(2) == '<' -> { effects = true; startRedirect(Redirect.Ignore, 3) }
            char == '<' && next == '<' -> { effects = true; at = readHeredoc(at + 2, heredocs); tokens += ShellToken(Word("", redirect = Redirect.Heredoc)); redirect == null && at >= 0 }
            next == '&' -> {
                val target = peek(2)
                if (target == '-' || target?.isDigit() == true || char == '<') startRedirect(if (output) Redirect.Other else Redirect.Ignore, 2)
                else { effects = true; startRedirect(Redirect.Write, 2) }
            }
            char == '<' && next == '>' -> { effects = true; startRedirect(Redirect.Other, 2) }
            char == '<' -> startRedirect(Redirect.Read, 1)
            else -> {
                pendingEffects = true
                startRedirect(if (!output) Redirect.Ignore else if (next == '>') Redirect.Append else Redirect.Write, if (next == '>' || next == '|') 2 else 1)
            }
        }
    }

    private fun startRedirect(kind: Redirect, length: Int): Boolean {
        if (redirect != null) return false
        redirect = kind
        at += length
        return true
    }

    private fun operator(op: String, length: Int): Boolean {
        endWord()
        if (redirect != null) return false
        at += length
        if (inTest) return true
        // `name () {` defines a function.
        if (op == "(" && tokens.lastOrNull()?.word?.let { !it.isKeyword(controlWords) } == true) return false
        tokens += ShellToken(null, op)
        return true
    }

    private fun endWord() {
        if (!started) return
        val word = Word(text.toString(), quoted, glob, redirect = redirect)
        text.clear(); started = false; quoted = false; glob = false
        val kind = redirect
        redirect = null
        if (pendingEffects && word.text !in harmlessTargets) effects = true
        pendingEffects = false
        if (kind == Redirect.Ignore) return
        if (kind == null && !word.quoted && word.text == "[[" && tokens.lastOrNull().let { it?.word == null || it.word.isKeyword(controlWords) }) inTest = true
        else if (inTest && !word.quoted && word.text == "]]") inTest = false
        tokens += ShellToken(word)
    }

    private fun skipBackticks(from: Int): Int {
        substitution = true
        var index = from
        while (index < source.length) when (source[index]) { '`' -> return index + 1; '\\' -> index += 2; else -> index++ }
        return -1
    }

    /**
     * Index after the construct opened just before [from], or -1. [open] holds the closers still expected, innermost last:
     * `)` commands, `a` an arithmetic parenthesis, `}` a parameter expansion, `q` one where `'` is literal, `"` a double-quoted string.
     */
    private fun skipNested(from: Int, open: String): Int {
        val stack = StringBuilder(open)
        val pending = mutableListOf<Heredoc>()
        var index = from
        while (index < source.length) {
            val char = source[index]
            val next = source.getOrNull(index + 1)
            val inside = stack.last()
            when {
                char == '\\' -> index += 2
                char == '`' -> { index = skipBackticks(index + 1); if (index < 0) return -1 }
                char == '$' && next == '(' && source.getOrNull(index + 2) == '(' -> { stack.append("aa"); index += 3 }
                char == '$' && next == '(' -> { substitution = true; stack.append(')'); index += 2 }
                char == '$' && next == '{' -> { stack.append(braceCloser(index + 2, inside == '"' || inside == 'q')); index += 2 }
                char == '"' -> { if (inside == '"') stack.setLength(stack.length - 1) else stack.append('"'); index++ }
                inside == '"' -> index++
                char == '\'' && inside != 'q' -> { index = source.indexOf('\'', index + 1) + 1; if (index == 0) return -1 }
                char == '}' && (inside == '}' || inside == 'q') || char == ')' && (inside == ')' || inside == 'a') -> { stack.setLength(stack.length - 1); index++; if (stack.isEmpty()) return index }
                char == '(' && inside != '}' && inside != 'q' -> { stack.append(inside); index++ }
                (char == '<' || char == '>') && next == '(' -> { substitution = true; index++ }
                inside != ')' -> index++
                char == '#' && source[index - 1].let { it.isWhitespace() || it == ';' || it == '(' } -> index = source.indexOf('\n', index).also { if (it < 0) return -1 }
                char == '<' && next == '<' && source.getOrNull(index + 2) == '<' -> index += 3
                char == '<' && next == '<' -> { index = readHeredoc(index + 2, pending); if (index < 0) return -1 }
                char == '\n' -> index = skipHeredocs(pending, index + 1)
                else -> index++
            }
        }
        return -1
    }

    /** Closer of the `${` whose name starts at [from]: inside double quotes a `'` is literal, except in patterns such as `${a%'x'}`. */
    private fun braceCloser(from: Int, inQuotes: Boolean): Char {
        var index = from
        if (inQuotes && index < source.length && (source[index] == '#' || source[index] == '!')) index++
        while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
        return if (inQuotes && source.getOrNull(index).let { it == null || it !in "#%/^," }) 'q' else '}'
    }

    /** Reads the delimiter after `<<` into [into]; the bodies start on the next line. */
    private fun readHeredoc(from: Int, into: MutableList<Heredoc>): Int {
        val stripTabs = source.getOrNull(from) == '-'
        var index = if (stripTabs) from + 1 else from
        while (index < source.length && (source[index] == ' ' || source[index] == '\t')) index++
        val delimiter = StringBuilder()
        while (index < source.length && !source[index].isWhitespace() && source[index] !in ";&|<>()") {
            val char = source[index++]
            if (char == '\'' || char == '"') {
                val end = source.indexOf(char, index)
                if (end < 0) return -1
                delimiter.append(source, index, end)
                index = end + 1
            } else if (char != '\\') delimiter.append(char)
        }
        if (delimiter.isEmpty()) return -1
        into += Heredoc(delimiter.toString(), stripTabs)
        return index
    }

    private fun skipHeredocs(pending: MutableList<Heredoc>, from: Int): Int {
        var index = from
        for (heredoc in pending) while (index < source.length) {
            val end = source.indexOf('\n', index).let { if (it < 0) source.length else it }
            val line = source.substring(index, end).removeSuffix("\r")
            index = minOf(end + 1, source.length)
            if ((if (heredoc.stripTabs) line.trimStart('\t') else line) == heredoc.delimiter) break
        }
        pending.clear()
        return index
    }
}

private const val arithmetic = "(("
private val harmlessTargets = setOf("/dev/null", "/dev/stdout", "/dev/stderr", "/dev/tty")

// endregion

// region Script structure

private enum class StepKind { Read, Search, Filter, List, Run, Noise }

/** One simple command. [Filter][StepKind.Filter] is a search of piped text. [effects] rules out a Read or Search label. [write]: the file a heredoc is written to. */
private class Step(
    val kind: StepKind, val name: String, val files: List<Word> = emptyList(), val pattern: String? = null,
    val effects: Boolean = false, val isTest: Boolean = false, val write: Word? = null, var conditional: Boolean = false,
)

private class Script(val steps: List<Step>, val control: Boolean)

/** `if`/loop/group being parsed. [maybe]: its current part may not run; [chainMaybe]: nor may the rest of this `&&`/`||` chain. */
private class Block(val end: String, var maybe: Boolean) { var chainMaybe = false }

private val openers = mapOf("if" to "fi", "while" to "done", "until" to "done", "for" to "done", "{" to "}")
private val controlWords = openers.keys + setOf("then", "elif", "else", "do", "!", "time")
private val unsupportedWords = setOf("case", "select", "function", "coproc", "repeat", "foreach")

private fun parseScript(tokens: List<ShellToken>): Script? {
    val steps = mutableListOf<Step>()
    val blocks = mutableListOf(Block("", maybe = false))
    var control = false
    var piped = false
    var lastIsTest = false
    var closed = false
    var index = 0
    while (index < tokens.size) {
        val token = tokens[index]
        val block = blocks.last()
        val word = token.word
        if (word == null) {
            index++
            when (token.op) {
                "(" -> blocks += Block(")", block.maybe || block.chainMaybe)
                ")" -> { if (block.end != ")") return null; blocks.removeAt(blocks.lastIndex) }
                "||" -> block.chainMaybe = true
                "&&" -> if (lastIsTest) block.chainMaybe = true
                ";", "&" -> block.chainMaybe = false
            }
            closed = token.op == ")"
            if (token.op != "(") piped = token.op == "|"
            if (token.op != "|") lastIsTest = false
            continue
        }
        if (closed) { // Only redirections may follow `)`, `done`, `fi` and `}`.
            if (word.redirect == null) return null
            index++
            continue
        }
        val keyword = if (word.quoted || word.redirect != null) "" else word.text
        when {
            keyword in unsupportedWords -> return null
            keyword in openers -> {
                control = true
                blocks += Block(openers.getValue(keyword), block.maybe || block.chainMaybe)
                index++
                if (keyword == "for") while (index < tokens.size && tokens[index].word != null) index++
            }
            keyword == "then" || keyword == "elif" || keyword == "else" -> { if (block.end != "fi") return null; block.maybe = true; index++ }
            keyword == "do" -> { if (block.end != "done") return null; index++ }
            keyword == "!" -> { control = true; index++ }
            keyword == "fi" || keyword == "done" || keyword == "}" -> {
                if (block.end != keyword) return null
                blocks.removeAt(blocks.lastIndex)
                closed = true
                index++
            }
            else -> {
                val words = mutableListOf<Word>()
                val outputs = mutableListOf<Word>()
                while (index < tokens.size) { val next = tokens[index].word ?: break; if (next.redirect == null || next.input) words += next else outputs += next; index++ }
                val parsed = parseStep(words, outputs, piped) ?: return null
                val step = parsed.step
                lastIsTest = step?.isTest == true
                if (step != null) { step.conditional = block.maybe || block.chainMaybe; steps += step }
            }
        }
    }
    return if (blocks.size == 1) Script(steps, control) else null
}

// endregion

// region Simple commands

/** [step] is null for shell state only (`cd`, `export`, an assignment). */
private class ParsedStep(val step: Step?)

private val assignment = Regex("""^[A-Za-z_][A-Za-z0-9_]*(?:\[[^\]]*])?\+?=""")
private val programShape = Regex("""[A-Za-z0-9_][A-Za-z0-9_.+-]{0,63}""")

private val silentPrograms = setOf("cd", "pushd", "popd", "export", "set", "unset", "wait", ":", "local", "readonly", "declare", "typeset", "shopt",
    "setopt", "unsetopt", "alias", "umask", "ulimit", "hash", "break", "continue", "return", "exit", "shift", "read", arithmetic)
private val noisePrograms = setOf("echo", "printf", "true", "false", "sleep", "mkdir", "test", "[", "[[", "source", ".", "eval", "trap", "date", "pwd")
/** Noise that still changes something or runs a script nobody sees. */
private val noiseWithEffects = setOf("mkdir", "source", ".", "eval", "trap")
private val testPrograms = setOf("false", "test", "[", "[[")

/** Null when the program is not a name that can be shown. */
private fun parseStep(words: List<Word>, outputs: List<Word>, piped: Boolean): ParsedStep? {
    var index = 0
    var effects = false
    while (true) {
        while (index < words.size && (words[index].input || assignment.containsMatchIn(words[index].text))) index++
        val word = words.getOrNull(index++) ?: return ParsedStep(null)
        val name = if (word.text == arithmetic) arithmetic else word.baseName.removeSuffix(".exe").removeSuffix(".EXE")
        if (name in silentPrograms) return ParsedStep(null)
        // `date` with anything but a format can set the clock.
        if (name == "date" && words.drop(index).any { it.text != "-u" && !it.text.startsWith("+") }) return ParsedStep(Step(StepKind.Run, name, effects = true))
        if (name in noisePrograms) return ParsedStep(Step(StepKind.Noise, when (name) { "[", "[[" -> "test"; "." -> "source"; else -> name },
            effects = effects || name in noiseWithEffects, isTest = name in testPrograms))
        if (!programShape.matches(name)) return null
        val prefix = prefixes[name]
        if (prefix == null) return ParsedStep(classify(name, words.subList(index, words.size), outputs, piped, effects))
        if (name == "command" && words.getOrNull(index)?.text.let { it == "-v" || it == "-V" }) return ParsedStep(Step(StepKind.Noise, name, isTest = true))
        val next = prefix.programIndex(words, index)
        if (next == null) return ParsedStep(if (name == "exec" && words.size == index) null else Step(StepKind.Run, name, effects = true))
        if (name == "xargs" || name == "nohup") effects = true
        index = next
    }
}

private fun classify(name: String, args: List<Word>, outputs: List<Word>, piped: Boolean, effects: Boolean): Step {
    val run by lazy(LazyThreadSafetyMode.NONE) { Step(StepKind.Run, subcommand(name, args)?.let { "$name $it" } ?: name, effects = effects) }
    if (name == "cat" && !effects && args.all { !it.input && it.text == "-" }) heredocTarget(outputs)?.let { return Step(StepKind.Run, name, effects = true, write = it) }
    // `ls` has no option that writes.
    if (name == "ls") return Step(StepKind.List, name, effects = effects)
    readers[name]?.let { options ->
        val parsed = options.parse(args) ?: return run
        val operands = parsed.operands.toMutableList()
        if (name == "sed") {
            val script = parsed.values["e"] ?: operands.removeFirstOrNull()?.let(::listOf) ?: return run
            if (script.any { it.dynamic || it.text.length > 200 || !printingSedScript.matches(it.text) }) return run
        }
        val files = (operands + parsed.inputs).filter { it.text != "-" }
        return when {
            files.isEmpty() -> if (piped) Step(StepKind.Noise, name, effects = effects) else run
            files.any { !it.hasPlainName || it.text.startsWith("+") } -> run
            else -> Step(StepKind.Read, name, files, effects = effects)
        }
    }
    pipeFilters[name]?.let { options ->
        val parsed = options.parse(args)
        return if (piped && parsed != null && parsed.inputs.isEmpty() && (name == "tr" || parsed.operands.isEmpty())) Step(StepKind.Noise, name, effects = effects) else run
    }
    if (name == "find") return findStep(args, effects) ?: run
    val options = searchers[name] ?: return run
    val parsed = options.parse(args) ?: return run
    val operands = parsed.operands.toMutableList()
    val given = parsed.values["e"].orEmpty() + parsed.values["regexp"].orEmpty()
    val fromFile = "f" in parsed.values || "file" in parsed.values
    val pattern = if (given.isNotEmpty() || fromFile) given.singleOrNull()?.takeIf { !fromFile } else operands.removeFirstOrNull() ?: return run
    val inverted = "v" in parsed.flags || "invert-match" in parsed.flags
    val files = (operands + parsed.inputs).filter { it.text != "-" }
    val recursive = name == "rg" || parsed.flags.any { it == "r" || it == "R" || it == "recursive" }
    val kind = when {
        files.isNotEmpty() -> StepKind.Search
        piped -> StepKind.Filter
        recursive -> StepKind.Search
        else -> return run
    }
    return Step(kind, name, files, pattern?.takeIf { !inverted }?.let(::shownPattern), effects, isTest = "q" in parsed.flags || "quiet" in parsed.flags)
}

/** The one file that receives the heredoc of a command with these redirections, else null. */
private fun heredocTarget(outputs: List<Word>): Word? {
    val target = outputs.singleOrNull { it.redirect != Redirect.Heredoc } ?: return null
    val written = target.redirect == Redirect.Write || target.redirect == Redirect.Append
    return target.takeIf { written && outputs.size > 1 && !it.text.startsWith("/dev/") && !it.text.startsWith("/proc/") }
}

private fun findStep(args: List<Word>, effects: Boolean): Step? {
    val names = mutableListOf<Word>()
    var index = 0
    var predicates = false
    while (index < args.size) {
        val word = args[index++]
        when {
            word.input -> return null
            word.text in findNames -> { predicates = true; names += args.getOrNull(index++) ?: return null }
            word.text in findValues -> { predicates = true; index++ }
            word.text in findFlags -> predicates = true
            word.text.startsWith("-") || word.text == "!" || word.text.startsWith(dynamicMark) && predicates -> return null
            predicates -> return null
        }
    }
    if (names.isEmpty()) return Step(StepKind.List, "find", effects = effects)
    return Step(StepKind.Search, "find", pattern = names.singleOrNull()?.let(::shownPattern), effects = effects)
}

private val findNames = setOf("-name", "-iname", "-path", "-ipath", "-wholename", "-regex", "-iregex")
private val findValues = setOf("-type", "-maxdepth", "-mindepth", "-size", "-mtime", "-mmin", "-newer")
private val findFlags = setOf("-print", "-print0", "-o", "-or", "-a", "-and", "-empty", "-xdev", "-L", "-H", "-E", "(", ")")

/** Addresses with `p`, `d`, `q` or `=`: these print or drop lines and cannot write or run anything. */
private val printingSedScript = Regex("""\s*(?:(?:(?:\d+|\$|/[^/\n]*/)(?:\s*,\s*(?:\+?\d+|\$|/[^/\n]*/))?)?\s*!?\s*[pdq=]\s*(?:;\s*|$))+""")

private val secretShape = Regex("""(?i)(?:passw(?:or)?d|secret|token|api[_-]?key|credential|authorization)\w*["']?\s*[=:]\s*\S|bearer\s+\S|://[^/\s]*@|(?-i)\b(?:sk|pk|rk|ghp|gho|ghs|ghu|github_pat|glpat|xox[a-z])[-_][A-Za-z0-9_-]{6}|\bAKIA[A-Z0-9]{8}|\beyJ[A-Za-z0-9_-]{8}""")
private val longWord = Regex("""[A-Za-z0-9+/_=-]{20,}""")

/** The searched text, or null when it is unknown, blank or could be a secret. */
private fun shownPattern(word: Word): String? {
    val text = word.text
    if (word.dynamic || text.isBlank() || secretShape.containsMatchIn(text)) return null
    if (longWord.findAll(text).any { match -> match.value.any { it.isDigit() } && match.value.any { it.isLetter() } }) return null
    val line = boundedLabel(text)
    if (line.length <= maxShownPattern) return line
    return line.take(if (line[maxShownPattern - 2].isHighSurrogate()) maxShownPattern - 2 else maxShownPattern - 1).trimEnd() + "…"
}

// endregion

// region Options

/** The options a program may carry without changing what it does: short letters without and with a value, then long names. */
private class Options(private val flags: String = "", private val values: String = "", long: String = "", longValues: String = "", private val numeric: Boolean = false) {
    private val long = long.split(' ').toSet()
    private val longValues = longValues.split(' ').toSet()

    class Parsed(val operands: List<Word>, val inputs: List<Word>, val flags: Set<String>, val values: Map<String, List<Word>>)

    /** Null on an option that is not listed. */
    fun parse(args: List<Word>): Parsed? {
        val operands = mutableListOf<Word>()
        val inputs = mutableListOf<Word>()
        val seen = mutableSetOf<String>()
        val given = mutableMapOf<String, MutableList<Word>>()
        var onlyOperands = false
        var index = 0
        while (index < args.size) {
            val word = args[index++]
            val text = word.text
            when {
                word.input -> inputs += word
                onlyOperands || text == "-" || !text.startsWith("-") -> operands += word
                text == "--" -> onlyOperands = true
                text.startsWith("--") -> {
                    val name = text.substring(2).substringBefore('=')
                    if (name !in long && name !in longValues) return null
                    seen += name
                    if ('=' in text) given.getOrPut(name) { mutableListOf() } += Word(text.substringAfter('='))
                    else if (name in longValues) given.getOrPut(name) { mutableListOf() } += args.getOrNull(index++) ?: return null
                }
                numeric && text.drop(1).all { it.isDigit() } -> Unit
                else -> for (position in 1 until text.length) {
                    val letter = text[position]
                    seen += letter.toString()
                    if (letter in flags) continue
                    if (letter !in values) return null
                    given.getOrPut(letter.toString()) { mutableListOf() } += if (position + 1 < text.length) Word(text.substring(position + 1)) else args.getOrNull(index++) ?: return null
                    break
                }
            }
        }
        return Parsed(operands, inputs, seen, given)
    }

    /** Index of the program a prefix such as `sudo` runs, after its options and [positional] arguments; null when unsure. */
    fun programIndex(words: List<Word>, from: Int, positional: Int): Int? {
        var index = from
        while (index < words.size) {
            val text = words[index].text
            if (!text.startsWith("-") || text == "-") break
            index++
            if (text == "--") break
            if (numeric && text.drop(1).all { it.isDigit() }) continue
            if (text.startsWith("--")) {
                val name = text.substring(2).substringBefore('=')
                if (name in longValues) { if ('=' !in text) index++ } else if (name !in long) return null
                continue
            }
            for (position in 1 until text.length) {
                if (text[position] in flags) continue
                if (text[position] !in values) return null
                if (position + 1 == text.length) index++
                break
            }
        }
        return (index + positional).takeIf { it < words.size }
    }
}

private class Prefix(private val options: Options, private val positional: Int = 0) {
    fun programIndex(words: List<Word>, from: Int): Int? = options.programIndex(words, from, positional)
}

private val timeoutPrefix = Prefix(Options("vfp", "ks", "preserve-status foreground verbose", "kill-after signal"), positional = 1)
private val prefixes = mapOf(
    "sudo" to Prefix(Options("nEHS", "ug", "non-interactive preserve-env", "user group")),
    "env" to Prefix(Options("i", "uC", "ignore-environment", "unset chdir")),
    "time" to Prefix(Options("plh")),
    "exec" to Prefix(Options("cl", "a")),
    "command" to Prefix(Options("p")),
    "nohup" to Prefix(Options()),
    "builtin" to Prefix(Options()),
    "nice" to Prefix(Options("", "n", "", "adjustment", numeric = true)),
    "timeout" to timeoutPrefix,
    "gtimeout" to timeoutPrefix,
    "caffeinate" to Prefix(Options("dimsu", "tw")),
    "setsid" to Prefix(Options("cfw", "", "ctty fork wait")),
    "ionice" to Prefix(Options("t", "cn", "ignore", "class classdata")),
    "stdbuf" to Prefix(Options("", "ioe", "", "input output error")),
    "xargs" to Prefix(Options("0rtx", "nIPLdsE", "null no-run-if-empty verbose", "max-args max-procs max-lines delimiter replace")),
)

private val pager = Options("NRSFXeEin")
private val headTail = Options("qvfFr", "nc", "quiet silent verbose follow", "lines bytes", numeric = true)
private val readers = mapOf(
    "cat" to Options("AbeEnstTuv", "", "number number-nonblank show-all show-ends show-tabs show-nonprinting squeeze-blank"),
    "bat" to Options("pnA", "lrH", "plain number no-pager show-all", "style color paging line-range language theme highlight-line decorations wrap"),
    "less" to pager, "more" to pager,
    "head" to headTail, "tail" to headTail,
    "nl" to Options("", "bnwsvi"),
    "sed" to Options("nErsu", "e", "quiet silent regexp-extended"),
)

/** Programs that only reshape piped text. */
private val pipeFilters = mapOf(
    "wc" to Options("lwcmL", "", "lines words bytes chars"),
    "sort" to Options("bdfgiMhnRrVcusz", "kt", "numeric-sort reverse unique human-numeric-sort version-sort", "key field-separator"),
    "uniq" to Options("cdiu", "fsw", "count repeated unique ignore-case"),
    "cut" to Options("sn", "dfcb", "complement only-delimited", "delimiter fields characters bytes output-delimiter"),
    "tr" to Options("cCdsu", "", "delete squeeze-repeats complement"),
    "column" to Options("tx", "sc", "table", "separator"),
)

private val grep = Options("rRinwlLcoEFGPsHhqavxIzZyU", "eABCmf",
    "recursive ignore-case line-number word-regexp files-with-matches files-without-match count only-matching extended-regexp fixed-strings perl-regexp no-messages with-filename no-filename quiet silent text invert-match line-regexp color colour null",
    "include exclude exclude-dir after-context before-context context max-count regexp file", numeric = true)
private val searchers = mapOf(
    "grep" to grep, "egrep" to grep, "fgrep" to grep,
    "rg" to Options("inwlcoFPsSUuvxNHIqLap.0", "egtTABCmfjMrd",
        "hidden no-ignore no-ignore-vcs files-with-matches files-without-match count count-matches ignore-case smart-case case-sensitive line-number no-line-number heading no-heading fixed-strings word-regexp line-regexp multiline multiline-dotall only-matching with-filename no-filename pcre2 json trim vimgrep quiet invert-match column no-messages no-config text follow pretty null stats",
        "glob iglob type type-not max-count max-depth max-columns max-filesize context after-context before-context color sort sortr replace regexp file threads"),
)

/** Where a program keeps its subcommand: [values] options take the next word, [flags] stand alone. Any other option ends the search. */
private class Subcommands(known: String, values: String = "", flags: String = "", private val attached: List<String> = emptyList(), private val shape: Regex? = null) {
    private val known = known.split(' ').toSet()
    private val values = values.split(' ').toSet()
    private val flags = flags.split(' ').toSet()

    fun find(args: List<Word>): String? {
        var index = 0
        while (index < args.size) {
            val word = args[index++]
            val text = word.text
            when {
                word.input || text in flags -> Unit
                text in values -> index++
                attached.any { text.length > it.length && text.startsWith(it) } -> Unit
                text.startsWith("--") && '=' in text && text.substringBefore('=') in values -> Unit
                text.startsWith("-") || word.dynamic -> return null
                else -> return text.takeIf { it in known || (shape != null && it.length <= 80 && shape.matches(it) && !secretShape.containsMatchIn(it)) }
            }
        }
        return null
    }
}

private val gradleTasks = Subcommands("", "-p --project-dir -x --exclude-task -I --init-script -b --build-file -g --gradle-user-home -P -D --console --max-workers --warning-mode --tests",
    "-q --quiet -i --info -d --debug -s --stacktrace -S --full-stacktrace -w --warn --parallel --no-parallel --offline --daemon --no-daemon --continue --rerun-tasks --build-cache --no-build-cache --configuration-cache --no-configuration-cache --configure-on-demand --refresh-dependencies --profile --scan --no-scan",
    listOf("-P", "-D"), Regex(""":?[A-Za-z][A-Za-z0-9_.-]*(?::[A-Za-z0-9_.-]+)*"""))
private val nodeScripts = "install i ci test run build start exec publish add remove uninstall update upgrade audit outdated ls list pack view version link unlink init create why dedupe prune dlx rebuild"
private val subcommands = mapOf(
    "git" to Subcommands("add am apply archive bisect blame branch bundle cat-file check-ignore checkout cherry-pick clean clone commit config describe diff fetch format-patch fsck gc grep init log ls-files ls-remote ls-tree merge merge-base mv notes pull push range-diff rebase reflog remote reset restore rev-list rev-parse revert rm shortlog show show-ref sparse-checkout stash status submodule switch symbolic-ref tag update-index update-ref worktree",
        "-C -c --git-dir --work-tree --namespace", "--no-pager -P -p --paginate --no-optional-locks --bare --literal-pathspecs"),
    "gradlew" to gradleTasks, "gradle" to gradleTasks,
    "npm" to Subcommands(nodeScripts, "--prefix -w --workspace", "-s --silent -g --global"),
    "pnpm" to Subcommands(nodeScripts, "-C --dir -F --filter", "-s --silent -r --recursive -w --workspace-root"),
    "gh" to Subcommands("alias api attestation auth browse cache codespace extension gist gpg-key issue label org pr project release repo ruleset run search secret ssh-key status variable workflow", "-R --repo"),
    "docker" to Subcommands("attach build buildx commit compose container context cp create diff events exec export history image images import info inspect kill load login logout logs network pause port ps pull push rename restart rm rmi run save search start stats stop system tag top unpause update version volume wait",
        "-H --host -c --context --config -l --log-level", "-D --debug --tls"),
    "adb" to Subcommands("bugreport connect devices disconnect emu exec-out forward get-state install install-multiple kill-server logcat mdns pair pull push reboot reverse root shell start-server tcpip uninstall unroot version wait-for-device", "-s -t -H -P -L", "-d -e -a"),
    "cargo" to Subcommands("add bench build check clean clippy doc fetch fix fmt init install metadata new nextest package publish remove run search test tree uninstall update vendor", "--color --config -C -Z", "-q --quiet -v --verbose --locked --offline --frozen"),
    "swift" to Subcommands("build package run test"),
    "xcodebuild" to Subcommands("analyze archive build build-for-testing clean docbuild install test test-without-building",
        "-scheme -project -workspace -target -destination -destination-timeout -configuration -sdk -arch -derivedDataPath -resultBundlePath -testPlan -xcconfig -jobs -clonedSourcePackagesDirPath -parallel-testing-enabled -parallel-testing-worker-count -maximum-parallel-testing-workers",
        "-quiet -verbose -allowProvisioningUpdates -skipMacroValidation -skipPackagePluginValidation -disableAutomaticPackageResolution", listOf("-only-testing:", "-skip-testing:")),
)

private fun subcommand(program: String, args: List<Word>): String? = subcommands[program]?.find(args)

// endregion
