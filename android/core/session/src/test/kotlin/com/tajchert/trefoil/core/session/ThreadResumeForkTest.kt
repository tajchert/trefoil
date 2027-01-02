package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.RunResume
import com.tajchert.trefoil.core.model.SetupRetry
import com.tajchert.trefoil.core.model.ThreadForkPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which stopped run can be resumed, and which reply a thread can be forked from. */
class ThreadResumeForkTest {
    private fun projection(
        run: String = """{"id":"r1","ordinal":1,"status":"interrupted","rootNodeId":"n1","providerThreadId":"pt","startedAt":"2026-11-06T10:00:00Z"}""",
        items: String = "", thread: String = "", requests: String = "", capabilities: String? = null, extra: String = "",
    ) = Json.parseToJsonElement("""{"thread":{"id":"t"$thread},"runs":[$run],"turnItems":[$items],"runtimeRequests":[$requests],
        "providerThreads":[{"id":"pt","providerSessionId":"s"}],"providerSessions":[{"id":"s"${capabilities?.let { ",\"capabilities\":$it" }.orEmpty()}}]$extra}""").jsonObject
    private fun run(status: String) = """{"id":"r1","ordinal":1,"status":"$status","rootNodeId":"n1","providerThreadId":"pt","startedAt":"2026-11-06T10:00:00Z"}"""
    private fun failure(body: String) = """{"id":"e1","type":"error","status":"failed","runId":"r1","nodeId":"n1","failure":{$body}}"""
    private fun reply(id: String = "a1", run: String = "r1", status: String = "completed", extra: String = "") =
        """{"id":"i-$id","type":"assistant_message","status":"$status","runId":"$run","messageId":"$id","providerThreadId":"pt"$extra}"""

    @Test fun onlyStoppedUsageLimitedOrFolderMissingRunsResume() {
        assertEquals(RunResume("r1"), runResume(projection()))
        assertEquals(RunResume("r1"), runResume(projection(run("failed"), failure(""""code":"t3_workspace_missing","message":"gone""""))))
        assertEquals(RunResume("r1"), runResume(projection(run("failed"), failure(""""class":"usage_limit","message":"limit""""))))
        assertNull(runResume(projection(run("failed"), failure(""""class":"provider","message":"boom""""))))
        for (status in listOf("completed", "running", "waiting", "cancelled")) assertNull(status, runResume(projection(run(status))))
        assertNull(runResume(projection(run = "")))
    }

    @Test fun archivedThreadsAndPendingRequestsStopAResume() {
        assertNull(runResume(projection(thread = ""","archivedAt":"2026-11-06T10:00:00Z"""")))
        assertEquals(RunResume("r1", blocked = true), runResume(projection(requests = """{"id":"q","status":"pending"}""")))
        assertEquals(RunResume("r1"), runResume(projection(requests = """{"id":"q","status":"resolved"}""")))
    }

    @Test fun withoutNativeResumeOnlyAPromptTheProviderNeverGotResumes() {
        val noResume = """{"turns":{"supportsNativeResume":false}}"""
        val attempts = ""","attempts":[{"id":"at","runId":"r1","attemptOrdinal":1}]"""
        assertEquals(RunResume("r1"), runResume(projection(capabilities = noResume, extra = attempts)))
        assertNull(runResume(projection(capabilities = noResume, extra = """$attempts,"providerTurns":[{"id":"pt1","runAttemptId":"at"}]""")))
        assertEquals(RunResume("r1"), runResume(projection(capabilities = """{"turns":{"supportsNativeResume":true}}""", extra = """$attempts,"providerTurns":[{"id":"pt1","runAttemptId":"at"}]""")))
    }

    @Test fun theLastCompletedReplyIsTheForkPoint() {
        fun point(p: kotlinx.serialization.json.JsonObject) = threadForkPoint(p, p.getValue("turnItems").let { a -> (a as kotlinx.serialization.json.JsonArray).map { it.jsonObject } })
        assertEquals(ThreadForkPoint("t", "r1", "a2"), point(projection(run("completed"), reply("a1") + "," + reply("a2") + "," + reply("a3", status = "running"))))
        assertNull(point(projection(run("completed"))))
        assertNull(point(projection(run("running"), reply())))
        assertNull(point(projection(run("completed"), reply(), requests = """{"id":"q","status":"pending"}""")))
        assertNull(point(projection(run("completed"), reply(), thread = ""","deletedAt":"2026-11-06T10:00:00Z"""")))
        // A reply inherited from the fork's source runs there, whatever this thread's agent can do.
        assertEquals(ThreadForkPoint("source", "old", "a1"), point(projection(run("completed"), reply(run = "old", extra = ""","sourceThreadId":"source""""), capabilities = "{}")))
    }

    @Test fun anInheritedReplyFollowsItsSourceThreadWhenThatIsInMemory() {
        val fork = projection(run("completed"), reply(run = "old", extra = ""","sourceThreadId":"source""""))
        val point = ThreadForkPoint("source", "old", "a1")
        fun source(status: String, capabilities: String? = null) = projection(run(status).replace("r1", "old"), capabilities = capabilities)
        fun allowed(source: kotlinx.serialization.json.JsonObject?) = inheritedForkAllowed(fork, "t", point) { id -> source.also { assertEquals("source", id) } }
        assertEquals("not in memory: the server decides", true, allowed(null))
        assertEquals(true, allowed(source("completed")))
        assertEquals(true, allowed(source("waiting")))
        assertEquals(false, allowed(source("running")))
        assertEquals(false, allowed(source("completed", capabilities = "{}")))
        assertEquals("its own reply was already checked", true, inheritedForkAllowed(fork, "t", point.copy(sourceThreadId = "t")) { error("not read") })
    }

    @Test fun theAgentMustBeAbleToForkOrHandOverTheThread() {
        fun point(capabilities: String?): ThreadForkPoint? {
            val p = projection(run("completed"), reply(), capabilities = capabilities)
            return threadForkPoint(p, (p.getValue("turnItems") as kotlinx.serialization.json.JsonArray).map { it.jsonObject })
        }
        val allowed = ThreadForkPoint("t", "r1", "a1")
        assertEquals("unknown capabilities allow it", allowed, point(null))
        assertEquals(allowed, point("""{"threads":{"canForkThread":true,"canForkFromTurn":true},"identity":{"nativeThreadIds":"strong"}}"""))
        assertEquals(allowed, point("""{"context":{"supportsFullThreadHandoff":true}}"""))
        assertNull(point("""{"threads":{"canForkThread":true,"canForkFromTurn":true},"identity":{"nativeThreadIds":"weak"}}"""))
        assertNull(point("{}"))
    }

    private fun setupRun(status: String, extra: String = ""","completedAt":"T1"""", preparation: String? = """{"type":"worktree"}""") =
        """{"id":"r1","ordinal":1,"status":"$status"$extra${preparation?.let { ""","workspacePreparation":$it""" }.orEmpty()}}"""
    private val setupError = failure(""""code":"workspace_preparation_failed","message":"branch exists"""")
    private fun setupCommand(status: String = "interrupted", input: String = "Preparing workspace") =
        """{"id":"c1","type":"command_execution","status":"$status","runId":"r1","input":"$input"}"""
    private val stopRow = """{"id":"s1","type":"run_interrupt_result","status":"completed","runId":"r1"}"""
    /** The row that offers Retry, as the timeline gets it. */
    private fun retries(run: String, items: String, thread: String = "") = projection(run, items, thread).let { p ->
        toolActivities(p, (p.getValue("turnItems") as kotlinx.serialization.json.JsonArray).map { it.jsonObject }).filter { it.setupRetry != null }.associate { it.id to it.setupRetry }
    }

    @Test fun aFailedSetupIsRetriedFromItsErrorRow() {
        val retry = SetupRetry("t", "r1", "T1")
        assertEquals(mapOf("e1" to retry), retries(setupRun("failed"), setupError))
        assertEquals("any preparation type", mapOf("e1" to retry), retries(setupRun("failed", preparation = """{"type":"later"}"""), setupError))
        val none = emptyMap<String, SetupRetry>()
        assertEquals("an older server", none, retries(setupRun("failed", preparation = null), setupError))
        assertEquals("null", none, retries(setupRun("failed", preparation = "null"), setupError))
        assertEquals("another failure", none, retries(setupRun("failed"), failure(""""code":"other","message":"boom"""")))
        assertEquals("already retried", none, retries(setupRun("failed"), setupError.replace("\"failed\",\"runId", "\"cancelled\",\"runId")))
        assertEquals("running again", none, retries(setupRun("running", extra = ""), setupError))
        assertEquals("still settling", none, retries(setupRun("failed", extra = ""), setupError))
        assertEquals("archived", none, retries(setupRun("failed"), setupError, ""","archivedAt":"T2""""))
    }

    @Test fun aSetupStoppedBeforeTheTurnIsRetriedFromItsInterruptRow() {
        val items = "${setupCommand()},$stopRow"
        val none = emptyMap<String, SetupRetry>()
        assertEquals(mapOf("s1" to SetupRetry("t", "r1", "T1")), retries(setupRun("interrupted"), items))
        assertEquals("the turn had started", none, retries(setupRun("interrupted", extra = ""","startedAt":"T0","completedAt":"T1""""), items))
        assertEquals("not a worktree", none, retries(setupRun("interrupted", preparation = """{"type":"later"}"""), items))
        assertEquals("setup finished", none, retries(setupRun("interrupted"), "${setupCommand(status = "completed")},$stopRow"))
        assertEquals("another command", none, retries(setupRun("interrupted"), "${setupCommand(input = "ls")},$stopRow"))
    }
}
