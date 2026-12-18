package com.tajchert.trefoil

import com.tajchert.trefoil.core.model.*
import java.time.Instant

/**
 * Deterministic synthetic data for [PresentationPreviewActivity]'s `bench` mode and the JVM timing tests. No network, vault
 * or real thread: everything is generated from indexes. Compiled into the debug and the benchmark variants only
 * (`app/src/previewFixtures`, wired in `app/build.gradle.kts`); never into the shipped release.
 */
internal object PreviewFixtures {
    val projects = listOf(Project("trefoil", "Trefoil"), Project("t3", "T3 Code"), Project("docs", "Docs"))

    /** A shell of [count] threads spread over the shelves (pinned, working, needs-you, recent, settled, archived). */
    fun threads(count: Int, now: Instant = Instant.now()): List<ThreadSummary> {
        fun ago(minutes: Long) = now.minusSeconds(minutes * 60).toString()
        return List(count) { i ->
            val project = projects[i % projects.size].id
            val title = TITLES[i % TITLES.size] + if (i >= TITLES.size) " (${i / TITLES.size + 1})" else ""
            val updated = ago(1L + i * 7L)
            when {
                i == 0 -> ThreadSummary("bench-0", project, "Review the connection flow", "running", pendingRequestKind = "approval", updatedAt = updated, createdAt = ago(500))
                i % 23 == 1 -> ThreadSummary("bench-$i", project, title, "completed", pinnedAt = ago(1_000L + i), updatedAt = updated, createdAt = ago(900L + i), branch = "feat/bench-$i")
                i % 7 == 2 -> ThreadSummary("bench-$i", project, title, "running", latestUserMessageAt = updated, updatedAt = updated, createdAt = ago(700L + i))
                i % 11 == 3 -> ThreadSummary("bench-$i", project, title, "completed", settledAt = ago(2_000L + i), updatedAt = updated, createdAt = ago(3_000L + i))
                i % 31 == 4 -> ThreadSummary("bench-$i", project, title, "completed", archived = true, archivedAt = ago(4_000L + i), updatedAt = updated, createdAt = ago(5_000L + i))
                else -> ThreadSummary("bench-$i", project, title, "completed", updatedAt = updated, createdAt = ago(600L + i))
            }
        }
    }

    /**
     * A transcript of [turns] user turns, each with one assistant reply of markdown (headings, lists, code, a table)
     * and four tool activities, in wire ordinal order. The last assistant message is never streaming.
     */
    fun transcript(turns: Int, now: Instant = Instant.now()): Pair<List<ConversationMessage>, List<ToolActivity>> {
        fun ago(seconds: Long) = now.minusSeconds(seconds).toString()
        val messages = ArrayList<ConversationMessage>(turns * 2)
        val activities = ArrayList<ToolActivity>(turns * 4)
        var ordinal = 0
        repeat(turns) { turn ->
            val run = "run-$turn"
            val at = (turns - turn) * 90L
            messages += ConversationMessage("user-$turn", "user", USER_PROMPTS[turn % USER_PROMPTS.size], createdAt = ago(at + 80), runId = run, ordinal = ordinal++)
            repeat(4) { step ->
                activities += ToolActivity("tool-$turn-$step", TOOL_TITLES[step], TOOL_DETAILS[step], kind = if (step == 3) "file_change" else "command_execution", status = "completed",
                    startedAt = ago(at + 70 - step), completedAt = ago(at + 60 - step), runId = run, ordinal = ordinal++,
                    input = if (step == 3) null else "./gradlew :app:testDebugUnitTest --tests '*Step$step*'", output = TOOL_OUTPUT, exitCode = 0)
            }
            messages += ConversationMessage("assistant-$turn", "assistant", markdownReply(turn), createdAt = ago(at + 10), runId = run, ordinal = ordinal++)
        }
        return messages to activities
    }

    /** About 2.5 KB of mixed markdown; varies by [index] so parse caches cannot trivially hit. */
    fun markdownReply(index: Int): String = buildString {
        append("## Result $index\n\n")
        append("The change keeps **related work together** and makes `code` easier to scan. See [the notes](https://example.invalid/notes/$index) for details.\n\n")
        append("- Related activity stays in one expandable stack.\n- Code is easier to read and copy.\n  - Nested point with *emphasis* and a `inline span`.\n- New replies follow naturally as they arrive.\n\n")
        append("```kotlin\nfun render(state: State, index: Int = $index) {\n    state.messages.forEach { message ->\n        println(\"\${message.id}: \${message.text.length}\")\n    }\n}\n```\n\n")
        append("| Step | Status | Notes |\n| --- | :---: | ---: |\n| parse | done | $index ms |\n| layout | done | ${index + 1} ms |\n| draw | pending | n/a |\n\n")
        append("> Remember to re-record the screenshots afterwards.\n\n")
        append("1. First measure.\n2. Then change.\n3. Then measure again.\n\n")
        repeat(3) { append("Plain paragraph $it of reply $index with enough words to wrap over several lines on a narrow phone screen, mentioning ThreadFeed.tsx and `useThread`.\n\n") }
    }

    /** One long reply (about [paragraphs] paragraphs plus a code fence and a list) used as the streaming source. */
    fun streamingReply(paragraphs: Int = 18): String = buildString {
        append("## Streaming reply\n\nHere is what I found while looking at the **thread feed**.\n\n")
        repeat(paragraphs) { p ->
            append("Paragraph $p explains one more detail of the change, with `inline code`, *emphasis* and a link to [the docs](https://example.invalid/$p). ")
            append("It is long enough to wrap, so the layout has to measure it again on every delta that lands in the last block.\n\n")
            if (p % 5 == 2) append("```kotlin\nval chunk$p = deltas.take($p)\nstate = state.copy(messages = base + reply.copy(text = chunk$p))\n```\n\n")
            if (p % 5 == 4) append("- point ${p}a\n- point ${p}b with more words in it\n- point ${p}c\n\n")
        }
        append("Done.\n")
    }

    /** [text] cut into token-sized deltas of about [size] characters (the last one may be shorter). */
    fun deltas(text: String, size: Int = 9): List<String> = text.chunked(size)

    private val TITLES = listOf(
        "Give every conversation a little more clarity", "Polish the Android thread list", "Keep activity in the right order", "Add fixtures for streamed responses",
        "Secure environment storage", "Investigate the reconnect storm", "Draft the release notes", "Trim startup work", "Fix the usage widget loop", "Plan the file browser",
    )
    private val USER_PROMPTS = listOf(
        "Make the conversation feel calmer and easier to follow.", "Why does the list jump when a reply streams in?", "Add a test for the reconnect path and run it.",
        "Summarize what changed since the last release.", "Can you check the usage numbers against the server?",
    )
    private val TOOL_TITLES = listOf("Read ThreadFeed.tsx", "Search the codebase", "Run Android checks", "Edit ConversationUi.kt")
    private val TOOL_DETAILS = listOf("Inspect conversation spacing and message groups", "rg 'streaming' android/app", "BUILD SUCCESSFUL", "Apply the spacing change")
    private val TOOL_OUTPUT = "> Task :app:compileDebugKotlin\n> Task :app:testDebugUnitTest\n\n" + (1..12).joinToString("\n") { "com.tajchert.trefoil.ui.Fixture$it > case $it PASSED" } + "\n\nBUILD SUCCESSFUL in 12s"
}
