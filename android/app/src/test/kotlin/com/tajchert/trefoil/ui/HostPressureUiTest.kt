package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HostPressureUiTest {
    private val severe = HostPressureLevel.Severe
    private fun agent(thread: String?, memory: Long = 1_610_612_736, cores: Double? = null) = HostPressureAgent(thread, "claude", memory, cores)
    private fun thread(id: String) = ThreadSummary(id = id, projectId = "p", title = id)

    @Test fun titlesShareOneOverloadedHeadingForCpuAndIo() {
        assertEquals("Memory is slowing agents down", hostPressureTitle(HostPressureKind.Memory))
        assertEquals("Almost out of disk space", hostPressureTitle(HostPressureKind.Disk))
        assertEquals(hostPressureTitle(HostPressureKind.Cpu), hostPressureTitle(HostPressureKind.Io))
    }

    @Test fun diskExplanationNamesTheFreeSpaceOnlyWhenReported() {
        assertEquals(true, hostPressureExplanation(HostPressureKind.Disk, HostPressure(disk = severe, diskFreeBytes = 536_870_912)).startsWith("512 MB left"))
        assertEquals(false, hostPressureExplanation(HostPressureKind.Disk, HostPressure(disk = severe)).contains("left where"))
        assertEquals(false, hostPressureExplanation(HostPressureKind.Disk, null).contains("left where"))
    }

    @Test fun bytesUseBinaryUnitsAndTrimAWholeFraction() {
        assertEquals("0 B", formatHostBytes(-5)); assertEquals("512 B", formatHostBytes(512))
        assertEquals("2 KB", formatHostBytes(2048)); assertEquals("1.5 GB", formatHostBytes(1_610_612_736))
        assertEquals("3 TB", formatHostBytes(3L * 1024 * 1024 * 1024 * 1024))
    }

    @Test fun bytesJustUnderTheNextUnitRoundIntoIt() {
        assertEquals("1023 B", formatHostBytes(1023)); assertEquals("1 KB", formatHostBytes(1024))
        assertEquals("1 MB", formatHostBytes(1_048_575)); assertEquals("1 GB", formatHostBytes(1_073_741_823))
        assertEquals("1023.9 KB", formatHostBytes(1_048_473))
    }

    @Test fun fileLabelsRoundIntoTheNextUnit() {
        assertEquals("1023 B", fileByteLabel(1023)); assertEquals("1.0 KB", fileByteLabel(1024))
        assertEquals("1.0 MB", fileByteLabel(1_048_575)); assertEquals("1.0 GB", fileByteLabel(1_073_741_823))
        assertEquals("1023.9 KB", fileByteLabel(1_048_473)); assertEquals("2048.0 GB", fileByteLabel(2048L * 1024 * 1024 * 1024))
    }

    @Test fun agentUsageIsCoresOnlyWhenRankedByCpuAndKnown() {
        assertEquals("1.5 GB", hostPressureAgentUsage(agent("t", cores = 2.0), HostPressureKind.Memory))
        assertEquals("2 cores", hostPressureAgentUsage(agent("t", cores = 2.0), HostPressureKind.Cpu))
        assertEquals("1 core", hostPressureAgentUsage(agent("t", cores = 1.0), HostPressureKind.Cpu))
        assertEquals("1.5 GB", hostPressureAgentUsage(agent("t"), HostPressureKind.Cpu))
    }

    @Test fun rowNoteAppearsOnlyForALiveCulpritThread() {
        val pressure = HostPressure(memory = severe, heaviestAgents = listOf(agent("t1"), agent(null)))
        val live = ClientState(connection = ConnectionStatus.Connected, hostPressure = pressure)
        assertEquals("Using 1.5 GB while memory is slowing agents down. Stopping it helps the rest.", hostPressureThreadNote(live, thread("t1")))
        assertNull(hostPressureThreadNote(live, thread("t2")))
        assertNull("Stale while the connection is not live", hostPressureThreadNote(live.copy(connection = ConnectionStatus.Reconnecting), thread("t1")))
        assertNull(hostPressureThreadNote(live.copy(hostPressure = null), thread("t1")))
        val cpu = live.copy(hostPressure = HostPressure(cpu = severe, heaviestAgents = listOf(agent("t1", cores = 2.5))))
        assertNotNull(hostPressureThreadNote(cpu, thread("t1")))
        assertEquals("Using 2.5 cores while this machine is overloaded. Stopping it helps the rest.", hostPressureThreadNote(cpu, thread("t1")))
    }
}
