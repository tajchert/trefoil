package com.tajchert.trefoil.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Frame timing (`frameDurationCpuMs`, `frameOverrunMs`) on the offline fixture activity, for before/after comparisons of
 * rendering and state fan-out changes (docs/reference/perf-measurement.md). Each journey runs with no AOT compilation and
 * with the shipped baseline profile, so the first-open JIT cost and the steady-state cost read separately.
 */
@RunWith(AndroidJUnit4::class)
class FrameTimingBenchmarks {
    @get:Rule val rule = MacrobenchmarkRule()

    @Test fun threadListScrollNoCompilation() = threadListScroll(CompilationMode.None())
    @Test fun threadListScrollBaselineProfile() = threadListScroll(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test fun transcriptScrollNoCompilation() = transcriptScroll(CompilationMode.None())
    @Test fun transcriptScrollBaselineProfile() = transcriptScroll(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test fun streamingTranscriptNoCompilation() = streamingTranscript(CompilationMode.None())
    @Test fun streamingTranscriptBaselineProfile() = streamingTranscript(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun threadListScroll(mode: CompilationMode) = rule.measureRepeated(
        packageName = TARGET_PACKAGE, metrics = listOf(FrameTimingMetric()), compilationMode = mode,
        startupMode = StartupMode.WARM, iterations = 8, setupBlock = { startBenchList() },
    ) { scrollBenchList() }

    /** Scrolls the open transcript. It keeps streaming under the gesture, like a real reply that arrives while reading. */
    private fun transcriptScroll(mode: CompilationMode) = rule.measureRepeated(
        packageName = TARGET_PACKAGE, metrics = listOf(FrameTimingMetric()), compilationMode = mode,
        startupMode = StartupMode.WARM, iterations = 8, setupBlock = { startBenchList(); openBenchTranscript() },
    ) { scrollBenchTranscript() }

    /** Opens the transcript and watches deltas stream in without touching it: first-open cost plus the per-delta cost. */
    private fun streamingTranscript(mode: CompilationMode) = rule.measureRepeated(
        packageName = TARGET_PACKAGE, metrics = listOf(FrameTimingMetric()), compilationMode = mode,
        startupMode = StartupMode.WARM, iterations = 8, setupBlock = { startBenchList() },
    ) { watchBenchStream() }
}
