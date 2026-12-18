package com.tajchert.trefoil.ui

import com.tajchert.trefoil.AgentUpdateRow
import com.tajchert.trefoil.ServerUpdateViewState
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerReleaseCheck
import com.tajchert.trefoil.core.model.ServerSelfUpdateKind
import com.tajchert.trefoil.core.model.ServerUpdateState
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatesAvailableCountTest {
    private val maintenance = ServerMaintenance("env", "0.37.0", ServerSelfUpdateKind.BootService, false, true, true, null, null, true)
    private val actions = ServerUpdateActions({}, {}, {}, {})
    private fun server(update: ServerUpdateState, m: ServerMaintenance? = maintenance) = ServerUpdateUi(ServerUpdateViewState(update), m, actions)
    private val found = ServerUpdateState.Checked("env", ServerReleaseCheck("0.37.0", "0.38.0", 41))
    private fun row(behind: Boolean) = AgentUpdateRow("codex", "codex", "Codex", "1", "2", behind, null, false, false, null, null, null)

    @Test fun serverTargetCounts() = assertEquals(1, updatesAvailableCount("env", true, server(found), emptyList()))
    @Test fun upToDateOrUncheckedDoesNotCount() {
        assertEquals(0, updatesAvailableCount("env", true, server(ServerUpdateState.Checked("env", ServerReleaseCheck("0.37.0", null))), emptyList()))
        assertEquals(0, updatesAvailableCount("env", true, server(ServerUpdateState.Idle), emptyList()))
        assertEquals(0, updatesAvailableCount("env", true, null, emptyList()))
    }
    @Test fun managedOrOtherMachineDoesNotCount() {
        assertEquals(0, updatesAvailableCount("env", true, server(found, maintenance.copy(updatesManagedBy = "Acme")), emptyList()))
        assertEquals(0, updatesAvailableCount("env", true, server(ServerUpdateState.Checked("other", ServerReleaseCheck("0.37.0", "0.38.0"))), emptyList()))
        assertEquals(0, updatesAvailableCount("env", true, server(found, maintenance.copy(environmentId = "other")), emptyList()))
    }
    @Test fun onlyBehindAgentsCount() = assertEquals(1, updatesAvailableCount("env", true, null, listOf(row(true), row(false))))
    @Test fun serverAndAgentsAdd() = assertEquals(3, updatesAvailableCount("env", true, server(found), listOf(row(true), row(true))))
    @Test fun disconnectedOrNoMachineIsZero() {
        assertEquals(0, updatesAvailableCount("env", false, server(found), listOf(row(true))))
        assertEquals(0, updatesAvailableCount(null, true, server(found), listOf(row(true))))
    }
}
