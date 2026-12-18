package com.tajchert.trefoil.ui

import com.tajchert.trefoil.PreviewFixtures
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * JVM timing of [parseMarkdown] and [threadSections] on synthetic fixtures (docs/reference/perf-measurement.md). Without
 * `-Ptrefoil.perf` each test is one smoke pass that checks the fixture shape; with it, a warm-up and measured iterations
 * print the median and p90 and append them to `build/perf/ui-timing.txt`.
 */
class UiTimingTest {
    @Test fun parseMarkdownOnAMixedReply() {
        val text = PreviewFixtures.markdownReply(7)
        val nodes = UiPerfTiming.measure("parseMarkdown(one ${text.length}-char reply)", iterations = 200) { parseMarkdown(text) }
        assertTrue(nodes.any { it is MdNode.Code })
        assertTrue(nodes.any { it is MdNode.Table })
        assertTrue(nodes.any { it is MdNode.ListBlock })
    }

    @Test fun parseMarkdownOnTheWholeTranscript() {
        val replies = PreviewFixtures.transcript(120).first.filter { it.role == "assistant" }
        val total = UiPerfTiming.measure("parseMarkdown(120 replies)") { replies.sumOf { parseMarkdown(it.text).size } }
        assertTrue(total > 120 * 5)
    }

    /** What a streaming reply costs today: the whole text re-parsed on every delta, from the first delta to the last. */
    @Test fun parseMarkdownAcrossAStreamingReply() {
        val text = PreviewFixtures.streamingReply()
        val deltas = PreviewFixtures.deltas(text, 9)
        val parsed = UiPerfTiming.measure("parseMarkdown(streaming ${text.length} chars, ${deltas.size} deltas)", warmup = 2, iterations = 8) {
            val buffer = StringBuilder()
            var nodes = 0
            for (delta in deltas) { buffer.append(delta); nodes += parseMarkdown(buffer.toString()).size }
            nodes
        }
        assertTrue(parsed > deltas.size)
    }

    @Test fun threadSectionsOnALargeShell() {
        val shelves = threadShelves(PreviewFixtures.threads(800))
        val sections = UiPerfTiming.measure("threadSections(800 threads)") { threadSections(shelves) }
        assertTrue(sections.size >= 3)
        assertTrue(sections.sumOf { it.threads.size } > 600)
    }

    @Test fun threadShelvesOnALargeShell() {
        val threads = PreviewFixtures.threads(800)
        val shelves = UiPerfTiming.measure("threadShelves(800 threads)") { threadShelves(threads) }
        assertTrue(shelves.any { it.title == "Pinned" })
        assertTrue(shelves.any { it.title == "Archived" })
    }
}

/** Median/p90 timing helper; one smoke pass unless `-Ptrefoil.perf` set `trefoil.perf`. */
internal object UiPerfTiming {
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
        val line = "PERF %-56s median=%.3f ms p90=%.3f ms min=%.3f ms n=%d".format(name, millis[millis.size / 2], millis[(millis.size * 9) / 10], millis.first(), iterations)
        println(line)
        File("build/perf").apply { mkdirs() }.resolve("ui-timing.txt").appendText(line + "\n")
        return result
    }
}
