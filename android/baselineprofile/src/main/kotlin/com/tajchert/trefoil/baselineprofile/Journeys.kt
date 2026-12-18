package com.tajchert.trefoil.baselineprofile

import android.content.Intent
import android.net.Uri
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until

internal const val TARGET_PACKAGE = "com.tajchert.trefoil"
private const val TIMEOUT_MS = 5_000L

/** Opens "Pair with link" on the machines screen, waits for the dialog, then dismisses it. */
internal fun MacrobenchmarkScope.openPairDialogAndBack() {
    val pair = device.wait(Until.findObject(By.desc("Pair with link")), TIMEOUT_MS) ?: return
    pair.click()
    device.wait(Until.hasObject(By.text("Pair an environment")), TIMEOUT_MS)
    device.pressBack()
    device.waitForIdle()
}

/**
 * The offline fixture (`PresentationPreviewActivity`, host `bench`; app/src/previewFixtures): a large thread list, then a
 * long transcript that keeps streaming synthetic deltas. No client, vault or network. Present in the benchmark and
 * non-minified variants only.
 */
internal fun benchIntent(threads: Int = 80, turns: Int = 120): Intent =
    Intent(Intent.ACTION_VIEW, Uri.parse("trefoil-preview://bench?threads=$threads&turns=$turns")).setPackage(TARGET_PACKAGE)

/** Cold or warm start straight into the fixture's thread list. */
internal fun MacrobenchmarkScope.startBenchList() {
    startActivityAndWait(benchIntent())
    device.wait(Until.hasObject(By.res("bench-list")), TIMEOUT_MS)
}

/** Scrolls the fixture thread list down and back up. */
internal fun MacrobenchmarkScope.scrollBenchList(rounds: Int = 3) {
    val list = device.wait(Until.findObject(By.res("bench-list")), TIMEOUT_MS) ?: return
    list.setGestureMargin(device.displayWidth / 5)
    repeat(rounds) {
        list.fling(Direction.DOWN)
        device.waitForIdle()
        list.fling(Direction.UP)
        device.waitForIdle()
    }
}

/** Taps the fixture's first thread and waits for the transcript (the streaming reply starts with it). */
internal fun MacrobenchmarkScope.openBenchTranscript() {
    val row = device.wait(Until.findObject(By.textContains("Review the connection flow")), TIMEOUT_MS) ?: return
    row.click()
    device.wait(Until.hasObject(By.res("bench-transcript")), TIMEOUT_MS)
}

/** Scrolls the transcript up and back down while the last reply keeps streaming. */
internal fun MacrobenchmarkScope.scrollBenchTranscript(rounds: Int = 3) {
    val transcript = device.wait(Until.findObject(By.res("bench-transcript")), TIMEOUT_MS) ?: return
    transcript.setGestureMargin(device.displayWidth / 5)
    repeat(rounds) {
        transcript.fling(Direction.UP)
        device.waitForIdle()
        transcript.fling(Direction.DOWN)
        device.waitForIdle()
    }
}

/** Opens the transcript and lets the fixture stream for [millis] without touching it (the follow-the-tail case). */
internal fun MacrobenchmarkScope.watchBenchStream(millis: Long = 4_000) {
    openBenchTranscript()
    Thread.sleep(millis)
}

/** Back to the list from the transcript. */
internal fun MacrobenchmarkScope.backToBenchList() {
    device.pressBack()
    device.wait(Until.hasObject(By.res("bench-list")), TIMEOUT_MS)
}
