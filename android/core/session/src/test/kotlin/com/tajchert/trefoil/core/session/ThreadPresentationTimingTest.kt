package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * JVM timing of [threadPresentation] on a large synthetic thread (docs/reference/perf-measurement.md). Without
 * `-Ptrefoil.perf` this is a single smoke pass that checks the fixture still yields the expected rows; with it, a warm-up
 * and measured iterations print the median and p90 and append them to `build/perf/session-timing.txt`.
 */
class ThreadPresentationTimingTest {
    @Test fun largeThreadPresentation() {
        val projection = largeProjection(turns = 400)
        val presentation = PerfTiming.measure("threadPresentation(400 turns, 2400 items)") { threadPresentation(projection) }
        assertEquals(800, presentation.messages.size)
        assertEquals(1_600, presentation.activities.size)
        assertEquals(400, presentation.runs.size)
        assertEquals("completed", presentation.runs.last().status)
    }

    @Test fun smallThreadPresentation() {
        val projection = largeProjection(turns = 20)
        val presentation = PerfTiming.measure("threadPresentation(20 turns, 120 items)", iterations = 200) { threadPresentation(projection) }
        assertEquals(40, presentation.messages.size)
        assertEquals(80, presentation.activities.size)
    }

    /** The projection wire shape the client derives from: `thread`, `messages`, `turnItems`, `runs` (plain `turnItems` path). */
    internal fun largeProjection(turns: Int): JsonObject = buildJsonObject {
        put("thread", buildJsonObject { put("id", "perf-thread"); put("runtimeMode", "full-access"); put("status", "completed") })
        val messages = buildJsonArray {
            repeat(turns) { t ->
                add(buildJsonObject { put("id", "user-$t"); put("role", "user"); put("text", "Prompt $t: make the conversation calmer."); put("createdAt", stamp(t, 0)); put("runId", "run-$t") })
                add(buildJsonObject { put("id", "assistant-$t"); put("role", "assistant"); put("text", reply(t)); put("createdAt", stamp(t, 40)); put("runId", "run-$t") })
            }
        }
        put("messages", messages)
        put("turnItems", buildJsonArray {
            var ordinal = 0
            repeat(turns) { t ->
                add(buildJsonObject { put("id", "item-user-$t"); put("type", "user_message"); put("messageId", "user-$t"); put("text", "Prompt $t"); put("runId", "run-$t"); put("ordinal", ordinal++) })
                repeat(4) { s ->
                    add(buildJsonObject {
                        put("id", "item-$t-$s"); put("type", if (s == 3) "file_change" else "command_execution"); put("status", "completed"); put("runId", "run-$t")
                        put("toolName", "tool-$s"); put("title", "Step $s"); put("ordinal", ordinal++); put("startedAt", stamp(t, 10 + s)); put("completedAt", stamp(t, 20 + s))
                        if (s == 3) put("diffStr", (1..30).joinToString("\n") { "+ line $it of change $t" }) else put("input", "./gradlew :app:test --tests '*Case$s*'")
                        put("output", (1..14).joinToString("\n") { "Fixture$it > case $it PASSED" })
                        put("exitCode", 0)
                    })
                }
                add(buildJsonObject { put("id", "item-assistant-$t"); put("type", "assistant_message"); put("messageId", "assistant-$t"); put("text", reply(t)); put("runId", "run-$t"); put("ordinal", ordinal++) })
            }
        })
        put("runs", buildJsonArray {
            repeat(turns) { t ->
                add(buildJsonObject { put("id", "run-$t"); put("status", "completed"); put("ordinal", t); put("requestedAt", stamp(t, 0)); put("startedAt", stamp(t, 1)); put("completedAt", stamp(t, 45)); put("userMessageId", "user-$t") })
            }
        })
    }

    private fun stamp(turn: Int, second: Int) = "2026-12-01T%02d:%02d:%02dZ".format((turn / 60) % 24, turn % 60, second % 60)
    private fun reply(t: Int) = "## Result $t\n\nThe change keeps **related work together**.\n\n- one\n- two\n\n```kotlin\nval t = $t\n```\n\n" + "Paragraph with detail. ".repeat(20)
}

/** Median/p90 timing helper; one smoke pass unless `-Ptrefoil.perf` set `trefoil.perf`. Duplicated per module on purpose (no shared test fixtures module). */
internal object PerfTiming {
    private val enabled = System.getProperty("trefoil.perf") == "true"

    fun <T> measure(name: String, warmup: Int = 8, iterations: Int = 30, block: () -> T): T {
        var result = block()
        if (!enabled) return result
        repeat(warmup) { result = block() }
        val millis = DoubleArray(iterations) {
            val start = System.nanoTime()
            result = block()
            (System.nanoTime() - start) / 1e6
        }.sorted()
        val line = "PERF %-48s median=%.3f ms p90=%.3f ms min=%.3f ms n=%d".format(name, millis[millis.size / 2], millis[(millis.size * 9) / 10], millis.first(), iterations)
        println(line)
        File("build/perf").apply { mkdirs() }.resolve("session-timing.txt").appendText(line + "\n")
        return result
    }
}
