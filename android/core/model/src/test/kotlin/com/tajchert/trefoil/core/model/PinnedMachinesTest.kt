package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PinnedMachinesTest {
    private fun machine(id: String, pinned: Boolean = false) = SavedEnvironment(id, id, "https://$id.example/", "token", pinned = pinned)

    @Test fun pinnedMachinesLeadAndEachGroupKeepsItsOrder() {
        val saved = listOf(machine("a"), machine("b", pinned = true), machine("c"), machine("d", pinned = true))
        assertEquals(listOf("b", "d", "a", "c"), saved.pinnedFirst().map { it.id })
        assertEquals(listOf("a", "c"), listOf(machine("a"), machine("c")).pinnedFirst().map { it.id })
    }
}
