package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.string
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ThreadWritesTest {
    private val icon = buildJsonObject { put("type", "monogram"); put("text", "L") }
    private val launch = ThreadGroup("g1", "Launch", icon)
    private val member = ThreadSummary("a", "p", "A", group = launch)
    private val plain = ThreadSummary("b", "p", "B")
    private val archived = ThreadSummary("c", "p", "C", group = launch, archived = true)
    private fun target(id: String) = ThreadTarget("env", id)

    @Test fun everyWriteIsSentOnceAndFailuresAreReportedPerThread() = runBlocking {
        val writes = listOf("a", "b", "c", "d").map { ThreadWrite.Action(target(it), ThreadAction.Settle) }
        val sent = mutableListOf<String>()
        var connected = true
        val failures = sendThreadWrites(writes, { connected }) { write ->
            sent += write.target.threadId
            when (write.target.threadId) {
                "a" -> error("refused")
                "c" -> { connected = false; throw UncertainOutcomeException("lost") }
            }
        }
        assertEquals(listOf("a", "b", "c"), sent)
        assertEquals(
            listOf(
                ThreadWriteFailure(target("a"), ThreadWriteOutcome.Failed),
                ThreadWriteFailure(target("c"), ThreadWriteOutcome.Unknown),
                ThreadWriteFailure(target("d"), ThreadWriteOutcome.NotSent),
            ),
            failures,
        )
    }

    @Test fun groupCommandCarriesTheExpectedMembershipAndKeepsTheIcon() {
        val move = threadGroupCommand(ThreadWrite.Group(target("a"), ThreadGroup("g2", "Cleanup"), launch), "command")
        assertEquals("thread.group.set", move.string("type"))
        assertEquals("command", move.string("commandId"))
        assertEquals("a", move.string("threadId"))
        assertEquals(buildJsonObject { put("id", "g2"); put("name", "Cleanup") }, move["group"])
        assertEquals(buildJsonObject { put("id", "g1"); put("name", "Launch"); put("icon", icon) }, move["expectedGroup"])
        val leave = threadGroupCommand(ThreadWrite.Group(target("b"), null, null), "command")
        assertEquals(JsonNull, leave["group"])
        assertEquals(JsonNull, leave["expectedGroup"])
    }

    @Test fun membershipEditsTouchOnlyTheThreadsThatChange() {
        val threads = listOf(member, plain, archived)
        assertEquals(listOf(member), threadGroupMembers(threads, "g1"))
        assertEquals(listOf(ThreadWrite.Group(target("b"), launch, null)), joinThreadGroupWrites("env", listOf(member, plain), launch))
        assertEquals(listOf(ThreadWrite.Group(target("a"), null, launch)), leaveThreadGroupWrites("env", listOf(member, plain)))
        assertEquals(listOf(ThreadWrite.Group(target("a"), launch.copy(name = "Ship"), launch)), renameThreadGroupWrites("env", threads, "g1", "Ship"))
        assertTrue(renameThreadGroupWrites("env", threads, "g1", "Launch").isEmpty())
    }

    @Test fun aTypedNameJoinsTheListedGroupElseStartsANewOne() {
        assertSame(launch, threadGroupNamed(listOf(launch), "launch", "new"))
        assertEquals(ThreadGroup("new", "Cleanup"), threadGroupNamed(listOf(launch), "Cleanup", "new"))
    }
}
