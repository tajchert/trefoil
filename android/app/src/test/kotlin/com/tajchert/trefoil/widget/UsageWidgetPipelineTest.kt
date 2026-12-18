package com.tajchert.trefoil.widget

import android.content.Intent
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import com.tajchert.trefoil.parseUsageWidgetIntent
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageWidgetPipelineTest {
    @get:Rule val temporary = TemporaryFolder()
    private val environment = SavedEnvironment("sample", "Saved name", "https://example.invalid", "fake")

    @Test fun storeRoundTripsMergesAndDeletesWithoutRedundantNotifications() = runBlocking {
        val file = File(temporary.root, "snapshot.json")
        var updates = 0
        val store = UsageWidgetStore(AtomicFile(file)) { updates++ }
        store.update { mergeWidgetSnapshot(it, environment, emptyList(), 100, true) }
        store.update { mergeWidgetSnapshot(it, environment, emptyList(), 200, true) }
        assertEquals(1, updates)
        val report = UsageWidgetSamples.report(UsageRange.Month).copy(sources = listOf(UsageSourceState("codex", "failed", "private path")))
        store.update { mergeWidgetReport(it, report, 300) }
        val restored = UsageWidgetStore(AtomicFile(file)) {}.read()!!
        assertEquals(store.snapshot.value, restored)
        assertNull(restored.reports[UsageRange.Month]!!.sources.single().message)
        assertFalse(file.readText().contains("private path"))
        store.update { null }
        assertNull(store.read())
        assertFalse(file.exists())
        assertEquals(3, updates)
    }

    @Test fun mapsEnabledProvidersAndOmitsServerMessages() {
        val providers = widgetProviders(listOf(ProviderInstance("a", "codex", usageLimits = ProviderUsageLimits("now", unavailableMessage = "private")),
            ProviderInstance("b", "claudeAgent", enabled = false)))
        assertEquals(listOf("a"), providers.map { it.instanceId })
        assertEquals("codex", providers.single().displayName)
        assertNull(providers.single().limits?.unavailableMessage)
    }

    @Test fun mergesReportsAndDoesNotChurnUnchangedLimits() {
        val sample = UsageWidgetSamples.snapshot(1_000)
        val mapped = mergeWidgetSnapshot(sample, environment, sample.providers, 2_000, true)
        assertEquals("Saved name", mapped.machineName)
        assertEquals(sample.limitsUpdatedAtMillis, mapped.limitsUpdatedAtMillis)
        assertEquals(mapped, mergeWidgetSnapshot(mapped, environment, mapped.providers, 3_000, true))
        val report = UsageWidgetSamples.report(UsageRange.Today, 4_000)
        val merged = mergeWidgetReport(mapped, report, 5_000)!!
        assertEquals(3, merged.reports.size)
        assertEquals(report, merged.reports[UsageRange.Today])
        assertSame(merged, mergeWidgetReport(merged, report, 6_000))
        assertSame(merged, mergeWidgetReport(merged, report.copy(environmentId = "other"), 6_000))
    }

    @Test fun pendingUsageAccessIsAFlagOnlyAndNeverStoresInstances() {
        val base = mergeWidgetSnapshot(UsageWidgetSamples.snapshot(1_000), environment, UsageWidgetSamples.snapshot(1_000).providers, 2_000, true)
        val empty = UsageWidgetSamples.report(UsageRange.Today, 4_000).copy(
            totalCostUsd = 0.0, tokens = UsageTokens(), providers = emptyList(), models = emptyList(),
            accessRequests = listOf(UsageAccessRequest("secret-instance", "claudeAgent", "claude")),
        )
        val pending = mergeWidgetReport(base, empty, 5_000)!!
        assertTrue(pending.usageAccessPending)
        assertTrue(pending.reports.getValue(UsageRange.Today).accessRequests.isEmpty())
        assertFalse(com.tajchert.trefoil.widget.usage.usageWidgetNeedsAccess(base))
        val blank = pending.copy(reports = pending.reports.mapValues { it.value.copy(providers = emptyList(), tokens = UsageTokens()) })
        assertTrue(com.tajchert.trefoil.widget.usage.usageWidgetNeedsAccess(blank))
        // Same report again changes nothing; once nothing waits any more the flag clears.
        assertSame(pending, mergeWidgetReport(pending, empty, 6_000))
        assertFalse(mergeWidgetReport(pending, empty.copy(accessRequests = emptyList()), 7_000)!!.usageAccessPending)
        // Reports with data keep the widget on its numbers even while some agent still waits.
        assertFalse(com.tajchert.trefoil.widget.usage.usageWidgetNeedsAccess(pending.copy(
            reports = mapOf(UsageRange.Today to UsageWidgetSamples.report(UsageRange.Today, 4_000)))))
    }

    @Test fun environmentSwitchDiscardsReportsAndErrors() {
        val old = UsageWidgetSamples.snapshot().copy(lastError = "failed")
        val next = mergeWidgetSnapshot(old, environment.copy(id = "new"), emptyList(), 10, false)
        assertEquals("new", next.environmentId)
        assertTrue(next.reports.isEmpty())
        assertNull(next.lastError)
        assertNull(next.limitsUpdatedAtMillis)
        val changed = mergeWidgetSnapshot(next, environment.copy(id = "new"), old.providers, 20, false)
        assertEquals(20L, changed.limitsUpdatedAtMillis)
    }

    @Test fun throttleIsPerEnvironmentAndIncludesFailedAttempts() {
        val throttle = WidgetFetchThrottle()
        assertTrue(throttle.acquire("a", 0))
        assertFalse(throttle.acquire("a", WIDGET_FETCH_INTERVAL_MS - 1))
        assertTrue(throttle.acquire("b", 1))
        assertTrue(throttle.acquire("a", WIDGET_FETCH_INTERVAL_MS))
    }

    @Test fun workerReadsThroughALiveConnectionAndOnlySkipsPeriodicFreshSnapshots() {
        val snapshot = UsageWidgetSamples.snapshot().copy(updatedAtMillis = 100)
        assertTrue(readsThroughLiveConnection(snapshot, "sample"))
        assertFalse(readsThroughLiveConnection(snapshot, "other"))
        assertFalse(readsThroughLiveConnection(snapshot, null))
        assertTrue(skipWidgetNetwork(snapshot, true, 101))
        assertFalse(skipWidgetNetwork(snapshot, false, 101))
        assertFalse(skipWidgetNetwork(snapshot, true, 100 + WIDGET_FETCH_INTERVAL_MS))
        assertFalse(skipWidgetNetwork(snapshot, true, 99))
    }

    @Test fun backgroundSshRequiresSavedCredentialsAndPinnedKey() {
        assertTrue(widgetRefreshEligible(environment, emptyList()))
        val ssh = environment.copy(ssh = SshProfile("host", username = "user", fingerprint = "pin", keyType = "ed25519", password = "fake"))
        assertTrue(widgetRefreshEligible(ssh, emptyList()))
        assertFalse(widgetRefreshEligible(ssh.copy(ssh = ssh.ssh!!.copy(password = null)), emptyList()))
        val unpinned = ssh.copy(ssh = ssh.ssh!!.copy(fingerprint = ""))
        assertFalse(widgetRefreshEligible(unpinned, emptyList()))
        val keys = listOf(SshHostKey("HOST", 22, "ed25519", "vault-pin"))
        assertTrue(widgetRefreshEligible(unpinned, keys))
        assertEquals("vault-pin", widgetPinnedFingerprint(ssh, keys))
        assertFalse(widgetRefreshEligible(ssh.copy(ssh = ssh.ssh!!.copy(port = 0)), keys))
    }

    @Test fun parsesOnlyUsageActionsWithSafeDefaultTab() {
        assertNull(parseUsageWidgetIntent(null))
        assertNull(parseUsageWidgetIntent(Intent(Intent.ACTION_MAIN).putExtra(EXTRA_OPEN_USAGE_TAB, "Cost")))
        assertEquals(UsageWidgetTab.Limits, parseUsageWidgetIntent(Intent(ACTION_OPEN_USAGE)))
        assertEquals(UsageWidgetTab.Limits, parseUsageWidgetIntent(Intent(ACTION_OPEN_USAGE).putExtra(EXTRA_OPEN_USAGE_TAB, "unknown")))
        UsageWidgetTab.entries.forEach {
            assertEquals(it, parseUsageWidgetIntent(Intent(ACTION_OPEN_USAGE).putExtra(EXTRA_OPEN_USAGE_TAB, it.name)))
        }
    }

    @Test fun footerShowsMachineAndAgeOrSavedRefreshHint() {
        val now = 10 * 60 * 60_000L
        val snapshot = UsageWidgetSamples.snapshot(now).copy(lastError = "Open Trefoil to refresh this machine.")
        assertEquals("Open Trefoil to refresh this machine · 3h 0m ago", widgetFooterText(snapshot, now - 3 * 60 * 60_000L, now))
        assertEquals("Studio · 3h 0m ago", widgetFooterText(snapshot.copy(lastError = null), now - 3 * 60 * 60_000L, now))
        assertEquals("Studio · just now", widgetFooterText(snapshot.copy(lastError = null), now - 30_000L, now))
        assertTrue(widgetAlert(snapshot, now, now))
        assertTrue(widgetAlert(snapshot.copy(lastError = null), now - 3 * 60 * 60_000L, now))
        assertFalse(widgetAlert(snapshot.copy(lastError = null), now - 60_000L, now))
    }

    @Test fun chromeDropsFooterFirstAndKeepsAlertFooterOverHeader() {
        val footer = widgetFooterDp(1f)
        val content = 40f
        val full = WIDGET_HEADER_DP + WIDGET_PAD_V + content + footer
        assertEquals(WidgetChromeParts(header = true, footer = true), widgetChromeParts(full, 1f, content, alert = false))
        assertEquals(WidgetChromeParts(header = true, footer = false), widgetChromeParts(full - 1, 1f, content, alert = false))
        assertEquals(WidgetChromeParts(header = false, footer = true), widgetChromeParts(full - 1, 1f, content, alert = true))
        assertEquals(WidgetChromeParts(header = false, footer = false), widgetChromeParts(2 * WIDGET_PAD_V + content, 1f, content, alert = true))
        assertTrue(widgetFooterDp(2f) > footer)
    }

    @Test fun pillGroupsShareARowOnlyWhenTheyFit() {
        val range = widgetPillGroupWidth(listOf("Today", "7d", "30d"), 1f)
        val metric = widgetPillGroupWidth(listOf("Cost", "Tokens"), 1f)
        val grouping = widgetPillGroupWidth(listOf("Models", "Providers"), 1f)
        val widths = listOf(range, metric, grouping)
        assertEquals(listOf(listOf(0, 1, 2)), packPillGroups(widths, 1000f))
        assertEquals(listOf(listOf(0, 1), listOf(2)), packPillGroups(widths, range + metric + WIDGET_PILL_GAP_DP))
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), packPillGroups(widths, range))
        assertTrue(widgetPillGroupWidth(listOf("Cost"), 2f) > widgetPillGroupWidth(listOf("Cost"), 1f))
    }

    @Test fun aCheckTimeOnlyChangeDoesNotChangeTheWidgetProjectionOrRewriteTheStore() = runBlocking {
        fun providers(checkedAt: String) = listOf(ProviderInstance("a", "codex", usageLimits = ProviderUsageLimits(checkedAt)))
        assertEquals(widgetProviders(providers("2026-12-18T10:00:00Z")), widgetProviders(providers("2026-12-18T10:01:00Z")))
        val limits = ProviderUsageLimits("2026-12-18T10:00:00Z", windows = listOf(UsageLimitWindow("5h", "session", "5 hours", 40.0)))
        val changed = widgetProviders(listOf(ProviderInstance("a", "codex", usageLimits = limits.copy(windows = listOf(UsageLimitWindow("5h", "session", "5 hours", 41.0))))))
        assertNotEquals(widgetProviders(listOf(ProviderInstance("a", "codex", usageLimits = limits))), changed)

        var updates = 0
        val store = UsageWidgetStore(AtomicFile(File(temporary.root, "checked.json"))) { updates++ }
        store.update { mergeWidgetSnapshot(it, environment, widgetProviders(providers("2026-12-18T10:00:00Z")), 100, true) }
        store.update { mergeWidgetSnapshot(it, environment, widgetProviders(providers("2026-12-18T10:01:00Z")), 200, true) }
        store.update { mergeWidgetSnapshot(it, environment, widgetProviders(providers("2026-12-18T10:02:00Z")), 300, true) }
        assertEquals(1, updates)
        assertEquals(100L, store.snapshot.value!!.updatedAtMillis)
    }

    @Test fun theFetchThrottleReportsHowLongToWait() {
        val throttle = WidgetFetchThrottle()
        assertEquals(0L, throttle.waitMillis("env", 1_000))
        assertTrue(throttle.acquire("env", 1_000))
        assertEquals(WIDGET_FETCH_INTERVAL_MS, throttle.waitMillis("env", 1_000))
        assertEquals(WIDGET_FETCH_INTERVAL_MS - 60_000, throttle.waitMillis("env", 61_000))
        assertEquals(0L, throttle.waitMillis("env", 1_000 + WIDGET_FETCH_INTERVAL_MS))
        assertEquals(0L, throttle.waitMillis("other", 61_000))
    }

    @Test fun aForcedAcquireIgnoresTheIntervalAndAReleaseFreesIt() {
        val throttle = WidgetFetchThrottle()
        assertTrue(throttle.acquire("env", 0))
        assertFalse(throttle.acquire("env", 1))
        assertTrue(throttle.acquire("env", 2, force = true))
        assertEquals(WIDGET_FETCH_INTERVAL_MS - 1, throttle.waitMillis("env", 3))
        throttle.release("env")
        assertTrue(throttle.acquire("env", 4))
    }

    @Test fun aMovedCheckTimeAdvancesTheLimitsStampOnlyAfterTheBumpInterval() {
        fun providers(checkedAt: String) = widgetProviders(listOf(ProviderInstance("a", "codex", usageLimits = ProviderUsageLimits(checkedAt))))
        val first = mergeWidgetSnapshot(null, environment, providers("t0"), 1_000, true, checkMoved = true)
        assertEquals(1_000L, first.limitsUpdatedAtMillis)
        val soon = mergeWidgetSnapshot(first, environment, providers("t1"), 1_000 + WIDGET_CHECK_BUMP_MS - 1, true, checkMoved = true)
        assertEquals(first, soon)
        val later = mergeWidgetSnapshot(first, environment, providers("t2"), 1_000 + WIDGET_CHECK_BUMP_MS, true, checkMoved = true)
        assertEquals(1_000 + WIDGET_CHECK_BUMP_MS, later.limitsUpdatedAtMillis)
        assertEquals(1_000 + WIDGET_CHECK_BUMP_MS, later.updatedAtMillis)
        // Without a moved check time nothing advances.
        assertEquals(first, mergeWidgetSnapshot(first, environment, providers("t3"), 1_000 + 2 * WIDGET_CHECK_BUMP_MS, true))
    }
}
