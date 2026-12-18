package com.tajchert.trefoil.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records two journeys. Neither connects to a T3 server, so neither uses real user threads or credentials.
 *
 * - [generate]: the startup path of a fresh install: cold start, the machines screen, and the pairing dialog. Also feeds
 *   the startup profile.
 * - [generateThreadJourney]: the paths a returning user hits after pairing, driven through the offline fixture
 *   (`trefoil-preview://bench`): a populated thread list and its scroll, opening a long transcript with markdown, code and
 *   work groups, scrolling it, and watching synthetic text deltas stream into the last reply. Kept out of the startup
 *   profile so it does not slow cold start.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(packageName = TARGET_PACKAGE, includeInStartupProfile = true) {
        pressHome()
        startActivityAndWait()
        openPairDialogAndBack()
    }

    @Test
    fun generateThreadJourney() = rule.collect(packageName = TARGET_PACKAGE, includeInStartupProfile = false) {
        pressHome()
        startBenchList()
        scrollBenchList()
        openBenchTranscript()
        scrollBenchTranscript()
        Thread.sleep(3_000)
        backToBenchList()
    }
}
