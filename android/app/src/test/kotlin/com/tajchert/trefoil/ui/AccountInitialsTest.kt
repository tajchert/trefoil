package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.ProviderInstance
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountInitialsTest {
    private fun account(id: String, name: String, driver: String = "claudeAgent", enabled: Boolean = true) =
        ProviderInstance(id, driver, name, enabled = enabled)

    private fun badges(catalog: List<ProviderInstance>) = catalog.map { accountInitials(it, catalog) }

    @Test fun accountsThatShareAPrefixAreToldApartByWhatFollowsIt() {
        assertEquals(listOf("OW", "AN"), badges(listOf(account("a", "Job Harness · Owen"), account("b", "Job Harness · Angel"))))
    }

    @Test fun aSingleCamelCaseWordSplitsAtItsHumps() {
        assertEquals("CP", providerInitials("ClaudeProx"))
        assertEquals("CL", providerInitials("claude"))
        assertEquals("CW", providerInitials("Claude (Work)"))
    }

    @Test fun theDefaultAccountPicksFirstAndOtherDriversDoNotCount() {
        val catalog = listOf(
            account("work", "Claude Home"),
            account("claudeAgent", "Claude Hobby"),
            account("codex", "Claude Hack", driver = "codex"),
        )
        // Home comes first in the catalog, yet the default account takes "HO" and Home keeps the shared letters.
        assertEquals(listOf("CH", "HO", "CH"), badges(catalog))
    }
}
