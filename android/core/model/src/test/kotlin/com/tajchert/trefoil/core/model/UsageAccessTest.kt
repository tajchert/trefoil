package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class UsageAccessTest {
    private val claude = UsageAccessRequest("claudeAgent", "claudeAgent", "claude")
    private val codex = UsageAccessRequest("codex", "codex", "codex")
    private val providers = listOf(ProviderInstance("claudeAgent", "claudeAgent"), ProviderInstance("codex", "codex"))

    @Test fun requestsOnlyForSessionsThatCanAnswerWithLoadedSettings() {
        assertEquals(listOf(claude, codex), unansweredUsageAccessRequests(true, listOf(claude, codex), emptyMap(), providers))
        assertTrue("No providers:manage, no prompt", unansweredUsageAccessRequests(false, listOf(claude), emptyMap(), providers).isEmpty())
        assertTrue("Settings not loaded yet", unansweredUsageAccessRequests(true, listOf(claude), null, providers).isEmpty())
    }

    @Test fun answeredRemovedAndDisabledInstancesAreDropped() {
        val result = unansweredUsageAccessRequests(
            true, listOf(claude, codex, UsageAccessRequest("gone", "opencode", "opencode")), mapOf("codex" to "denied"),
            listOf(ProviderInstance("claudeAgent", "claudeAgent"), ProviderInstance("codex", "codex"), ProviderInstance("off", "grok", enabled = false)),
        )
        assertEquals(listOf(claude), result)
        assertTrue(unansweredUsageAccessRequests(true, listOf(claude), emptyMap(), listOf(ProviderInstance("claudeAgent", "claudeAgent", enabled = false))).isEmpty())
    }

    @Test fun limitsThatNeedAccessAskToo() {
        val needs = ProviderUsageLimits(checkedAt = "2026-01-01T00:00:00Z", needsUsageAccess = true)
        val withLimits = listOf(ProviderInstance("claudeAgent", "claudeAgent", usageLimits = needs), ProviderInstance("codex", "codex", usageLimits = needs.copy(needsUsageAccess = false)))
        val result = unansweredUsageAccessRequests(true, emptyList(), emptyMap(), withLimits)
        assertEquals(listOf("claudeAgent"), result.map { it.instanceId })
        // A request and a limits hint for the same instance list it once.
        assertEquals(1, unansweredUsageAccessRequests(true, listOf(claude), emptyMap(), withLimits).size)
        assertTrue(anyLimitsNeedUsageAccess(withLimits))
        assertFalse(anyLimitsNeedUsageAccess(providers))
        assertFalse(anyLimitsNeedUsageAccess(listOf(ProviderInstance("claudeAgent", "claudeAgent", enabled = false, usageLimits = needs))))
    }

    @Test fun limitsNoticeExplainsTheMissingAccess() {
        val limits = ProviderUsageLimits(checkedAt = "x", needsUsageAccess = true, unavailableReason = "probeFailed", unavailableMessage = "boom")
        assertEquals(USAGE_ACCESS_LIMITS_NOTICE, limits.notice)
        assertEquals("boom", limits.copy(needsUsageAccess = false).notice)
    }

    @Test fun agentsWithUsageTurnedOffAreNotAsked() {
        val denied = ProviderUsageLimits(checkedAt = "x", needsUsageAccess = true, usageAccessDenied = true)
        val off = listOf(ProviderInstance("claudeAgent", "claudeAgent", usageLimits = denied))
        assertTrue(unansweredUsageAccessRequests(true, listOf(claude), emptyMap(), off).isEmpty())
        assertFalse(anyLimitsNeedUsageAccess(off))
    }

    @Test fun readsLabelNamesWhatTheServerReads() {
        assertEquals("Session history and sign-in", usageAccessReadsLabel("claudeAgent"))
        assertEquals("Usage database and Go key", usageAccessReadsLabel("opencode"))
        assertEquals("Conversation history", usageAccessReadsLabel("antigravity"))
        assertEquals("Session history", usageAccessReadsLabel("codex"))
    }

    @Test fun providersManageComesFromPermissionsThenLegacyScopes() {
        assertTrue(grantsProvidersManage(listOf("providers:manage"), emptyList()))
        assertFalse("Permissions are authoritative", grantsProvidersManage(listOf("orchestration:read"), listOf("orchestration:operate")))
        assertTrue("Legacy session without permissions", grantsProvidersManage(null, listOf("orchestration:operate")))
        assertFalse(grantsProvidersManage(null, listOf("orchestration:read")))
        assertFalse(grantsProvidersManage(emptyList(), emptyList()))
    }
}
