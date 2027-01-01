package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.SecretRequest
import com.tajchert.trefoil.core.model.SecretRequestStatus

import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Test

class ConversationTimelineTest {
    @Test fun consecutiveWorkOfOneRunGroupsRegardlessOfKindOrFailure() {
        val entries = conversationTimeline(listOf(ConversationMessage("m", "assistant", "Hi", ordinal = 3)), listOf(
            ToolActivity("a", "Command", kind = "command_execution", status = "failed", runId = "r", ordinal = 0),
            ToolActivity("b", "Command", kind = "command_execution", runId = "r", ordinal = 1),
            ToolActivity("c", "Read", kind = "file_read", runId = "r", ordinal = 2),
            ToolActivity("d", "Command", kind = "command_execution", runId = "r", ordinal = 4)))
        assertEquals(listOf("activity:a", "message:m", "activity:d"), entries.map { it.key })
        assertEquals(listOf("a", "b", "c"), (entries.first() as ConversationEntry.Activities).activities.map { it.id })
    }
    @Test fun emptyAndCompletedCheckpointHaveNoExpandableDetail() {
        assertFalse(ToolActivity("a", "Run command").hasExpandableDetail())
        assertFalse(ToolActivity("b", "Checkpoint", detail = "completed").hasExpandableDetail())
        assertTrue(ToolActivity("c", "Checkpoint", diffStr = "+change").hasExpandableDetail())
    }
    @Test fun filesInCommentaryStayVisibleAfterSuccessfulRunFolds() {
        val entries = conversationTimeline(listOf(
            ConversationMessage("artifact", "assistant", "Path: `/fixture/output.apk`", runId = "r", ordinal = 1),
            ConversationMessage("answer", "assistant", "Ready to test", runId = "r", ordinal = 3)),
            listOf(ToolActivity("test", "Test", status = "completed", runId = "r", ordinal = 2)))
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed")))
        assertTrue(folded.any { it is ConversationEntry.Message && it.message.id == "artifact" })
    }
    @Test fun repliesWithoutARunEachAnswerTheMessageAboveThem() {
        val messages = listOf(ConversationMessage("u1", "user", "One"), ConversationMessage("a1", "assistant", "First"),
            ConversationMessage("u2", "user", "Two"), ConversationMessage("a2", "assistant", "Second"),
            ConversationMessage("note", "assistant", "By the way", asyncDelivery = true))
        val entries = conversationTimeline(messages, emptyList())
        assertEquals(setOf("u1", "a1", "u2", "a2"), messageMetadataIds(entries, messages, null))
        // An unrelated active run does not hide imported replies; runless work still writing does.
        assertEquals(setOf("u1", "a1", "u2", "a2"), messageMetadataIds(entries, messages, "r"))
        assertEquals(setOf("u1", "u2"), messageMetadataIds(entries, messages, null, runlessWorkActive = true))
    }
    @Test fun userMessagesSayWhatHappenedToTheirDelivery() {
        assertEquals(UserDelivery.NotSent, userMessageDelivery(null, "failed", false))
        assertEquals(UserDelivery.SteerNotSent, userMessageDelivery("steer", "failed", true))
        assertEquals(UserDelivery.Cancelled, userMessageDelivery("steer", "cancelled", true))
        assertEquals(UserDelivery.Unread, userMessageDelivery("steer", "pending", false))
        assertEquals(UserDelivery.Sent, userMessageDelivery("steer", "completed", false))
        assertEquals(UserDelivery.Promoted, userMessageDelivery("promoted_queued_to_steer", "completed", false))
        assertNull(userMessageDelivery("steer", "completed", true))
        assertNull(userMessageDelivery("steer", "pending", true))
        assertNull(userMessageDelivery(null, "cancelled", false))
        assertNull(userMessageDelivery("queued_turn", null, false))
    }
    @Test fun onlyASteerDirectlyAfterAnotherSteerContinuesIt() {
        fun user(id: String, intent: String?, linked: Boolean = false) = ConversationMessage(id, "user", id, inputIntent = intent, linkedSender = linked)
        val entries = conversationTimeline(listOf(user("a", null), user("b", "steer"), user("c", "steer"), user("d", "steer", linked = true), user("e", "steer")), emptyList())
        assertEquals(listOf(false, false, true, false, false), entries.map { (it as ConversationEntry.Message).continuesSteer })
    }
    @Test fun anotherSendersMessageNeitherStacksNorContinuesASteer() {
        fun user(id: String, origin: MessageOrigin? = null) = ConversationMessage(id, "user", id, inputIntent = "steer", origin = origin)
        val entries = conversationTimeline(listOf(user("a"), user("b", MessageOrigin.Agent()), user("c"), user("d")), emptyList())
            .map { it as ConversationEntry.Message }
        assertEquals(listOf(false, false, false, true), entries.map { it.stacked })
        assertEquals(listOf(false, false, false, true), entries.map { it.continuesSteer })
    }
    @Test fun aSentMessageShowsItsActionsOnceItsTurnSettles() {
        fun sent(id: String, runId: String?) = ConversationEntry.SentMessage(ToolActivity(id, "send_to_user", runId = runId, sentMessage = "Hi"))
        val entries = listOf(sent("old", "r1"), sent("live", "r2"), sent("runless", null))
        assertEquals(setOf("old", "runless"), messageMetadataIds(entries, emptyList(), activeRunId = "r2"))
        assertEquals(setOf("old", "live"), messageMetadataIds(entries, emptyList(), activeRunId = null, runlessWorkActive = true))
    }
    @Test fun theFoldedSummaryIsTheFirstWrittenLineWithLinksByLabel() {
        assertEquals("Review Main.kt and Other.kt now", senderSummary("\n  \n  Review [Main.kt](file:///a/Main.kt) and [Other.kt](b) now  \nThen report."))
        assertEquals("[not a link] (kept)", senderSummary("[not a link] (kept)"))
        assertEquals("", senderSummary(" \n"))
    }
    @Test fun aPendingSteerKeepsItsLabelUnderADeliveredOne() {
        fun steer(id: String, status: String) = ConversationMessage(id, "user", id, inputIntent = "steer", itemStatus = status)
        val entries = conversationTimeline(listOf(steer("a", "completed"), steer("b", "pending"), steer("c", "pending")), emptyList())
        assertEquals(listOf(false, false, true), entries.map { (it as ConversationEntry.Message).continuesSteer })
    }
    @Test fun aRunCutOffByHistoryPagingIsTimedFromItsOwnStart() {
        val run = ConversationRun("r", "completed", startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:05:00Z", userMessageId = "u")
        val newer = ConversationRun("n", "completed", ordinal = 2)
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 2, createdAt = "2026-01-01T12:04:59Z")),
            listOf(ToolActivity("t", "Test", status = "completed", runId = "r", ordinal = 1, startedAt = "2026-01-01T12:04:00Z")))
        fun label(hasMore: Boolean) = foldConversationTimeline(entries, runs = listOf(run, newer), hasMoreHistory = hasMore).filterIsInstance<ConversationEntry.Work>().single().label
        assertEquals("Worked for 59s", label(false))
        assertEquals("Worked for 4m 59s", label(true))
    }
    @Test fun turnTimersFloorToWholeSeconds() {
        assertEquals(listOf("0s", "0s", "9s", "59s", "1m 5s"), listOf(-1L, 800L, 9_900L, 59_900L, 65_000L).map(::wholeSecondsDuration))
    }
    @Test fun onlyTheThreadsOwnPendingSecretCardMovesToTheEnd() {
        fun card(id: String, thread: String, status: SecretRequestStatus, ordinal: Int, inherited: Boolean = false) =
            ToolActivity(id, "Secret", kind = "secret_request", status = "completed", ordinal = ordinal,
                secretRequest = SecretRequest(id, thread, status, "Token", inherited = inherited))
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Later reply", ordinal = 9)),
            listOf(card("mine", "t", SecretRequestStatus.Pending, 0), card("saved", "t", SecretRequestStatus.Saved, 1),
                card("child", "c", SecretRequestStatus.Pending, 2), card("forked", "t", SecretRequestStatus.Pending, 3, inherited = true)))
        assertEquals(listOf("activity:saved", "activity:child", "activity:forked", "message:a", "activity:mine"), pendingSecretsLast(entries, "t").map { it.key })
        assertTrue(pendingSecretsLast(entries, "other") === entries)
    }
    @Test fun everyFinalAnswerStaysOutOfTheFoldWhileOtherPhasesFold() {
        fun message(id: String, phase: String?, ordinal: Int) = ConversationMessage(id, "assistant", id, runId = "r", ordinal = ordinal, phase = phase)
        val entries = conversationTimeline(listOf(message("note", "commentary", 0), message("first", "final_answer", 2), message("part", "partial_answer", 3),
            message("plain", null, 4), message("last", null, 6)),
            listOf(ToolActivity("a", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 1), ToolActivity("b", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 5)))
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-11-06T10:00:00Z")))
        assertEquals(listOf("first", "last"), folded.filterIsInstance<ConversationEntry.Message>().map { it.message.id })
        assertEquals(listOf("message:note", "activity:a", "message:part", "message:plain", "activity:b"), folded.filterIsInstance<ConversationEntry.Work>().flatMap { it.entries }.map { it.key })
    }
    @Test fun prominentPlansAndNoticesNeverJoinOrdinaryWorkOrDisappearIntoSuccessfulFold() {
        val activities = listOf(
            ToolActivity("command", "Run command", kind = "command_execution", status = "completed", runId = "r", ordinal = 0),
            ToolActivity("plan", "Proposed plan", kind = "proposed_plan", status = "completed", runId = "r", ordinal = 1),
            ToolActivity("notice", "System notice", kind = "system_notice", status = "completed", runId = "r", ordinal = 2))
        val ordered = conversationTimeline(listOf(ConversationMessage("answer", "assistant", "Done", runId = "r", ordinal = 3)), activities)
        val folded = foldConversationTimeline(ordered, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-11-06T10:00:00Z")))
        assertEquals(listOf("run:r", "activity:plan", "activity:notice", "message:answer"), folded.map { it.key })
    }
    @Test fun toolWorkStaysBetweenUserPromptAndAssistantAnswer() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Help", ordinal = 0), ConversationMessage("a", "assistant", "Done", ordinal = 3)), listOf(ToolActivity("t1", "Read", runId = "r", ordinal = 1), ToolActivity("t2", "Edit", runId = "r", ordinal = 2)))
        assertEquals(listOf("message:u", "activity:t1", "message:a"), entries.map { it.key })
        assertEquals(2, (entries[1] as ConversationEntry.Activities).activities.size)
    }
    @Test fun unmatchedMessageDoesNotInvalidateKnownTimelineOrder() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Help", ordinal = 0), ConversationMessage("extra", "assistant", "Extra", createdAt = "2026-01-01T12:00:02Z"), ConversationMessage("a", "assistant", "Done", createdAt = "2026-01-01T12:00:03Z", ordinal = 3)), listOf(ToolActivity("t", "Read", startedAt = "2026-01-01T12:00:01Z", ordinal = 1)))
        assertEquals(listOf("message:u", "activity:t", "message:extra", "message:a"), entries.map { it.key })
    }
    @Test fun unknownRunsStaySeparateButFailuresJoinTheirRun() {
        val entries = conversationTimeline(emptyList(), listOf(ToolActivity("t1", "Read", ordinal = 0), ToolActivity("t2", "Edit", ordinal = 1), ToolActivity("t3", "Fail", status = "failed", runId = "r", ordinal = 2), ToolActivity("t4", "Edit", runId = "r", ordinal = 3)))
        assertEquals(listOf("activity:t1", "activity:t2", "activity:t3"), entries.map { it.key })
        assertEquals(listOf("t3", "t4"), (entries.last() as ConversationEntry.Activities).activities.map { it.id })
    }
    @Test fun runlessWorkGroupsOnlyWithinOneProviderTurnOfOneThread() {
        fun work(id: String, ordinal: Int, turn: String?, thread: String? = "child", kind: String = "command_execution", runId: String? = null) =
            ToolActivity(id, "Command", kind = kind, runId = runId, providerTurnId = turn, sourceThreadId = thread, ordinal = ordinal)
        fun groups(vararg activities: ToolActivity) = conversationTimeline(emptyList(), activities.toList()).map { entry -> (entry as ConversationEntry.Activities).activities.joinToString("") { it.id } }
        assertEquals(listOf("abc"), groups(work("a", 0, "t"), work("b", 1, "t", kind = "reasoning"), work("c", 2, "t")))
        assertEquals(listOf("a", "b"), groups(work("a", 0, "t1"), work("b", 1, "t2")))
        assertEquals(listOf("a", "b"), groups(work("a", 0, "t", "one"), work("b", 1, "t", "two")))
        assertEquals(listOf("a", "b"), groups(work("a", 0, null), work("b", 1, null)))
        assertEquals(listOf("a", "b"), groups(work("a", 0, "t"), work("b", 1, "t", runId = "r")))
        assertEquals(listOf("a", "b", "c"), groups(work("a", 0, "t"), work("b", 1, "t", kind = "subagent"), work("c", 2, "t")))
        assertEquals(listOf("a", "b"), groups(work("a", 0, "t"), work("b", 1, "t", kind = "error")))
        // Runs still decide wherever there is one, whatever the turn.
        assertEquals(listOf("ab", "c"), groups(work("a", 0, "t1", runId = "r"), work("b", 1, "t2", runId = "r"), work("c", 2, "t2", runId = "s")))
    }
    @Test fun runlessGroupIsLiveOnlyAsTheLastEntryOfAWorkingThread() {
        fun group(id: String, runId: String? = null, turn: String? = "t") =
            ConversationEntry.Activities(listOf(ToolActivity(id, "Command", kind = "command_execution", status = "running", runId = runId, providerTurnId = turn)))
        val group = group("a")
        assertTrue(workGroupIsLive(group, group, null, "running"))
        assertFalse(workGroupIsLive(group, group, null, null))
        assertFalse(workGroupIsLive(group, group("b"), null, "running"))
        assertFalse(workGroupIsLive(group, group, "r", "running"))
        assertFalse(workGroupIsLive(group("a", turn = null), group("a", turn = null), null, "running"))
        assertTrue(workGroupIsLive(group("a", "r"), group("b"), "r", null))
        assertFalse(workGroupIsLive(group("a", "r"), group("a", "r"), null, "running"))
        assertFalse(workGroupIsLive(group("a", "r"), group("a", "r"), "s", "running"))
    }
    @Test fun reasoningJoinsCommandsButErrorsAndStandaloneKindsBreakGroups() {
        val entries = conversationTimeline(emptyList(), listOf(
            ToolActivity("think", "Reasoning", kind = "reasoning", detail = "Plan", runId = "r", ordinal = 0),
            ToolActivity("cmd", "Command", kind = "command_execution", runId = "r", ordinal = 1),
            ToolActivity("edit", "Edit", kind = "file_change", runId = "r", ordinal = 2),
            ToolActivity("err", "Error", kind = "error", status = "failed", runId = "r", ordinal = 3),
            ToolActivity("read", "Read /a", kind = "dynamic_tool", runId = "r", ordinal = 4),
            ToolActivity("ask", "Question", kind = "notification", runId = "r", ordinal = 5),
            ToolActivity("grep", "Searched x", kind = "dynamic_tool", runId = "r", ordinal = 6)))
        assertEquals(listOf("activity:think", "activity:err", "activity:read", "activity:ask", "activity:grep"), entries.map { it.key })
        assertEquals(3, (entries.first() as ConversationEntry.Activities).activities.size)
    }
    @Test fun timestampFallbackInterleavesActivitiesWithoutInventingOrder() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Help", createdAt = "2026-01-01T12:00:00Z"), ConversationMessage("a", "assistant", "Done", createdAt = "2026-01-01T12:00:03Z")), listOf(ToolActivity("t", "Read", startedAt = "2026-01-01T12:00:01Z")))
        assertEquals(listOf("message:u", "activity:t", "message:a"), entries.map { it.key })
    }
    @Test fun differentRunsDoNotCollapseTogether() {
        val entries = conversationTimeline(emptyList(), listOf(ToolActivity("t1", "Read", runId = "r1", ordinal = 0), ToolActivity("t2", "Edit", runId = "r2", ordinal = 1)))
        assertEquals(2, entries.size)
    }
    @Test fun legacyMessagesKeepServerOrderAndOnlyConsecutiveUsersStack() {
        val entries = conversationTimeline(listOf(ConversationMessage("u1", "user", "One"), ConversationMessage("u2", "user", "Two"), ConversationMessage("a", "assistant", "Three"), ConversationMessage("u3", "user", "Four")), emptyList()).filterIsInstance<ConversationEntry.Message>()
        assertEquals(listOf(false, true, false, false), entries.map { it.stacked })
    }
    @Test fun successfulWorkFoldsCommentaryAndToolsButLeavesFinalAnswer() {
        val entries = conversationTimeline(listOf(
            ConversationMessage("u", "user", "Help", runId = "r", ordinal = 0),
            ConversationMessage("comment", "assistant", "Checking files", runId = "r", ordinal = 1),
            ConversationMessage("answer", "assistant", "Finished", runId = "r", ordinal = 3),
        ), listOf(ToolActivity("tool", "Read", status = "completed", runId = "r", ordinal = 2)))
        val folded = foldConversationTimeline(entries)
        assertEquals(listOf("message:u", "run:r", "message:answer"), folded.map { it.key })
        assertEquals(listOf("message:comment", "activity:tool"), (folded[1] as ConversationEntry.Work).entries.map { it.key })
    }
    @Test fun activeInterruptedAndUnknownWorkNeverFoldsButToolFailuresDo() {
        fun legacy(status: String) = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Commentary", runId = "r", ordinal = 0), ConversationMessage("b", "assistant", "Answer", runId = "r", ordinal = 2)), listOf(ToolActivity("t", "Tool", status = status, runId = "r", ordinal = 1)))
        for (status in listOf("running", "interrupted", "cancelled", "stopped", "")) {
            val entries = legacy(status)
            assertEquals("status=$status", entries, foldConversationTimeline(entries))
        }
        // A failed or declined tool call is settled work: T3 folds the turn (legacy snapshots have no run status).
        for (status in listOf("failed", "declined"))
            assertEquals("status=$status", listOf("run:r", "message:b"), foldConversationTimeline(legacy(status)).map { it.key })
        val completed = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 1)), listOf(ToolActivity("t", "Tool", status = "completed", runId = "r", ordinal = 0)))
        assertEquals(completed, foldConversationTimeline(completed, activeRunId = "r"))
    }
    @Test fun standaloneNoticesKeepTheirPositionOutsideFold() {
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 3)), listOf(ToolActivity("t", "Read", status = "completed", runId = "r", ordinal = 0), ToolActivity("n", "Notice", kind = "notification", status = "completed", runId = "r", ordinal = 1), ToolActivity("t2", "Write", status = "completed", runId = "r", ordinal = 2)))
        val folded = foldConversationTimeline(entries)
        assertTrue(folded[0] is ConversationEntry.Work)
        assertEquals("activity:n", folded[1].key)
        assertTrue(folded[2] is ConversationEntry.Work)
        assertEquals("message:a", folded[3].key)
    }
    @Test fun durationMatchesMobileRoundingAndDoesNotInventMissingTimes() {
        assertEquals("1ms", workDuration(0))
        assertEquals("1.5s", workDuration(1500))
        assertEquals("6.3s", workDuration(6346))
        assertEquals("10s", workDuration(9950))
        // T3 formatDuration keeps zero seconds once minutes show, and picks the unit after rounding.
        assertEquals("1m 0s", workDuration(59500))
        assertEquals("2m 5s", workDuration(125000))
        assertEquals("1h", workDuration(3600000))
        assertEquals("1h 1m 1s", workDuration(3661000))
        assertEquals("0ms", workDuration(-1))
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 1)), listOf(ToolActivity("t", "Tool", status = "completed", runId = "r", ordinal = 0)))
        assertEquals("Worked", (foldConversationTimeline(entries).first() as ConversationEntry.Work).label)
    }
    @Test fun attemptAndSubagentBoundariesPreventUnrelatedGroups() {
        val entries = conversationTimeline(emptyList(), listOf(
            ToolActivity("a", "Read", runId = "r", runAttemptId = "one", ordinal = 0),
            ToolActivity("b", "Read", runId = "r", runAttemptId = "two", ordinal = 1),
            ToolActivity("c", "Agent", kind = "subagent", runId = "r", runAttemptId = "two", providerTurnId = "turn-1", ordinal = 2),
            ToolActivity("d", "Agent", kind = "subagent", runId = "r", runAttemptId = "two", providerTurnId = "turn-2", ordinal = 3)))
        assertEquals(4, entries.size)
    }
    @Test fun explicitRunOutcomeControlsFoldingAndAuthoritativeDuration() {
        val entries = conversationTimeline(listOf(ConversationMessage("c", "assistant", "Checking", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 1)), emptyList())
        for (status in listOf("failed", "interrupted", "cancelled", "waiting", "running"))
            assertEquals(entries, foldConversationTimeline(entries, runs = listOf(ConversationRun("r", status, startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:01:00Z"))))
        val work = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:01:00Z"))).first() as ConversationEntry.Work
        assertEquals("Worked for 1m 0s", work.label)
    }
    @Test fun toolFailuresFoldInSuccessfulRunButOngoingChildOrInterruptDoesNot() {
        val messages = listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 2))
        val run = listOf(ConversationRun("r", "completed", completedAt = "2026-01-01T12:01:00Z"))
        for (tool in listOf(
            ToolActivity("t", "Command", kind = "command_execution", status = "completed", exitCode = 1, runId = "r", ordinal = 0),
            ToolActivity("t", "Command", kind = "command_execution", status = "completed", outputIndicatesFailure = true, runId = "r", ordinal = 0),
            ToolActivity("t", "mcp__t3-code__html_preview", kind = "dynamic_tool", status = "failed", runId = "r", ordinal = 0))) {
            val entries = conversationTimeline(messages, listOf(tool))
            assertEquals(listOf("run:r", "message:a"), foldConversationTimeline(entries, runs = run).map { it.key })
        }
        for (tool in listOf(
            ToolActivity("t", "Child", status = "running", kind = "subagent", runId = "r", ordinal = 0),
            ToolActivity("t", "Interrupted", status = "completed", kind = "run_interrupt_result", runId = "r", ordinal = 0))) {
            val entries = conversationTimeline(messages, listOf(tool))
            assertEquals(entries, foldConversationTimeline(entries, runs = run))
        }
    }
    @Test fun legacyRunWithTopLevelProviderErrorDoesNotFold() {
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 2)), listOf(
            ToolActivity("t", "Command", kind = "command_execution", status = "completed", runId = "r", ordinal = 0),
            ToolActivity("e", "Error", kind = "error", status = "failed", failure = "Provider crashed", runId = "r", ordinal = 1)))
        assertEquals(entries, foldConversationTimeline(entries))
    }
    @Test fun legacyRunWhoseProviderRecoveredStillFolds() {
        fun entries(status: String) = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Answer", runId = "r", ordinal = 2)), listOf(
            ToolActivity("t", "Command", kind = "command_execution", status = "completed", runId = "r", ordinal = 0),
            ToolActivity("e", "Error", kind = "error", status = status, failure = "Overloaded", runId = "r", ordinal = 1, providerRetry = ProviderRetry(2))))
        assertNotEquals(entries("completed"), foldConversationTimeline(entries("completed")))
        assertEquals(entries("failed"), foldConversationTimeline(entries("failed")))
    }
    @Test fun fencedMarkdownKeepsShorterFenceAsCodeAndSupportsTildes() {
        assertEquals(listOf(MarkdownBlock("```\ninside", true, "markdown")), markdownBlocks("````markdown\n```\ninside\n````"))
        assertEquals(listOf(MarkdownBlock("echo test", true, "sh")), markdownBlocks("~~~sh\necho test\n~~~"))
    }
    @Test fun unfinishedCodeFenceRemainsCodeDuringStreaming() {
        val blocks = markdownBlocks("Hello\n\n```kotlin\nval answer = 42")
        assertEquals(2, blocks.size)
        assertEquals(MarkdownBlock("val answer = 42", true, "kotlin"), blocks.last())
    }

    private val render = HtmlRenderReference("attachment-1", "Chart", 300)
    private fun htmlActivity(id: String, ordinal: Int, runId: String? = "r") =
        ToolActivity(id, "mcp__t3-code__html_render", kind = "dynamic_tool", status = "completed", runId = runId, ordinal = ordinal, htmlRender = render)

    @Test fun htmlRenderKeepsOrdinalPositionAndSplitsActivityStacks() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 5)), listOf(
            ToolActivity("t1", "Read", kind = "file_read", runId = "r", ordinal = 1),
            ToolActivity("t2", "Read", kind = "file_read", runId = "r", ordinal = 2),
            htmlActivity("h", 3),
            ToolActivity("t3", "Read", kind = "file_read", runId = "r", ordinal = 4)))
        assertEquals(listOf("message:u", "activity:t1", "html-render:h", "activity:t3", "message:a"), entries.map { it.key })
        assertEquals(2, (entries[1] as ConversationEntry.Activities).activities.size)
        assertEquals(listOf("t3"), (entries[3] as ConversationEntry.Activities).activities.map { it.id })
        assertTrue(entries.filterIsInstance<ConversationEntry.Activities>().flatMap { it.activities }.none { it.htmlRender != null })
    }

    @Test fun htmlRenderStaysVisibleInActiveRun() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0)), listOf(
            ToolActivity("t1", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 1), htmlActivity("h", 2)))
        val folded = foldConversationTimeline(entries, activeRunId = "r", runs = listOf(ConversationRun("r", "running")))
        assertEquals(entries, folded)
        assertEquals(1, folded.count { it is ConversationEntry.HtmlRender })
    }

    @Test fun htmlRenderStaysStandaloneWhenCompletedRunFolds() {
        val entries = conversationTimeline(listOf(ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 5)), listOf(
            ToolActivity("t1", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 1),
            htmlActivity("h", 2),
            ToolActivity("t2", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 3),
            ToolActivity("t3", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 4)))
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-11-06T10:00:00Z")))
        assertEquals(listOf("message:u", "run:r", "html-render:h", "run:r:activity:t2", "message:a"), folded.map { it.key })
        // No duplicate: the render is not inside any Work group.
        assertTrue(folded.filterIsInstance<ConversationEntry.Work>().none { work -> work.entries.any { it is ConversationEntry.HtmlRender || (it as? ConversationEntry.Activities)?.activities?.any { a -> a.htmlRender != null } == true } })
        assertEquals(1, folded.count { it is ConversationEntry.HtmlRender })
    }

    @Test fun runSplitByAnHtmlRenderLabelsEachRowFromItsOwnEntries() {
        fun timed(id: String, ordinal: Int, start: String, end: String, kind: String = "file_change") =
            ToolActivity(id, "Edit", kind = kind, status = "completed", runId = "r", ordinal = ordinal, startedAt = start, completedAt = end)
        val entries = conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 6, createdAt = "2026-01-01T12:10:00Z")), listOf(
            timed("t1", 1, "2026-01-01T12:00:01Z", "2026-01-01T12:00:05Z"),
            htmlActivity("h", 2).copy(startedAt = "2026-01-01T12:00:06Z", completedAt = "2026-01-01T12:00:07Z"),
            timed("t2", 3, "2026-01-01T12:05:00Z", "2026-01-01T12:05:30Z"),
            timed("t3", 4, "2026-01-01T12:05:31Z", "2026-01-01T12:05:40Z")))
        val run = ConversationRun("r", "completed", startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:10:00Z")
        val folded = foldConversationTimeline(entries, runs = listOf(run))
        val work = folded.filterIsInstance<ConversationEntry.Work>()
        assertEquals(listOf("run:r", "run:r:activity:t2"), work.map { it.key })
        assertEquals(listOf("Worked for 4s", "Worked for 40s"), work.map { it.label })
        // A split row whose only entry never recorded an end shows no duration rather than "Worked for 1ms".
        val openEnded = foldConversationTimeline(conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 6, createdAt = "2026-01-01T12:10:00Z")), listOf(
            timed("t1", 1, "2026-01-01T12:00:01Z", "2026-01-01T12:00:05Z"),
            htmlActivity("h", 2).copy(startedAt = "2026-01-01T12:00:06Z", completedAt = "2026-01-01T12:00:07Z"),
            timed("t2", 3, "2026-01-01T12:05:00Z", "2026-01-01T12:05:30Z").copy(completedAt = null))), runs = listOf(run))
        assertEquals(listOf("Worked for 4s", "Worked"), openEnded.filterIsInstance<ConversationEntry.Work>().map { it.label })
        // A run that folds into a single row keeps the authoritative whole-run duration.
        val single = foldConversationTimeline(conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 6, createdAt = "2026-01-01T12:10:00Z")),
            listOf(timed("t1", 1, "2026-01-01T12:00:01Z", "2026-01-01T12:00:05Z"))), runs = listOf(run))
        assertEquals("Worked for 10m 0s", single.filterIsInstance<ConversationEntry.Work>().single().label)
    }

    // Two settled turns, each: prompt, one command, reasoning, final reply, then the turn's checkpoint item.
    private fun twoTurnThread(): List<ConversationEntry> {
        fun work(id: String, kind: String, run: String, ordinal: Int, start: String, end: String) =
            ToolActivity(id, kind, kind = kind, status = "completed", runId = run, ordinal = ordinal, startedAt = start, completedAt = end)
        return conversationTimeline(listOf(
            ConversationMessage("u1", "user", "Fix it", runId = "r1", ordinal = 10, createdAt = "2026-01-01T11:59:00.000Z", updatedAt = "2026-01-01T11:59:00.000Z"),
            ConversationMessage("a1", "assistant", "Fixed", runId = "r1", ordinal = 13, createdAt = "2026-01-01T11:59:09.170Z", updatedAt = "2026-01-01T11:59:09.179Z"),
            ConversationMessage("u2", "user", "Check now", runId = "r2", ordinal = 20, createdAt = "2026-01-01T12:00:00.000Z", updatedAt = "2026-01-01T12:00:00.000Z"),
            ConversationMessage("a2", "assistant", "Done", runId = "r2", ordinal = 23, createdAt = "2026-01-01T12:00:06.330Z", updatedAt = "2026-01-01T12:00:06.333Z"),
        ), listOf(
            work("c1", "command_execution", "r1", 11, "2026-01-01T11:59:03.000Z", "2026-01-01T11:59:03.040Z"),
            work("t1", "reasoning", "r1", 12, "2026-01-01T11:59:05.000Z", "2026-01-01T11:59:09.170Z"),
            work("k1", "checkpoint", "r1", 14, "2026-01-01T11:59:09.209Z", "2026-01-01T11:59:09.209Z"),
            work("c2", "command_execution", "r2", 21, "2026-01-01T12:00:02.950Z", "2026-01-01T12:00:03.200Z"),
            work("t2", "reasoning", "r2", 22, "2026-01-01T12:00:04.958Z", "2026-01-01T12:00:06.330Z"),
            work("k2", "checkpoint", "r2", 24, "2026-01-01T12:00:06.369Z", "2026-01-01T12:00:06.369Z"),
        ))
    }
    private val twoTurnRuns = listOf(
        ConversationRun("r1", "completed", ordinal = 1, startedAt = "2026-01-01T11:59:00.500Z", completedAt = "2026-01-01T11:59:09.900Z"),
        ConversationRun("r2", "completed", ordinal = 2, startedAt = "2026-01-01T12:00:00.026Z", completedAt = "2026-01-01T12:00:06.369Z"))

    @Test fun checkpointsAddNoWorkRowAfterAReplyOrBeforeTheNextPrompt() {
        val folded = foldConversationTimeline(twoTurnThread(), runs = twoTurnRuns)
        // No trailing "Worked" row after the last reply, nor between a reply and the next prompt.
        assertEquals(listOf("message:u1", "run:r1", "message:a1", "message:u2", "run:r2", "message:a2"), folded.map { it.key })
        assertTrue(folded.filterIsInstance<ConversationEntry.Work>().flatMap { it.entries }
            .filterIsInstance<ConversationEntry.Activities>().flatMap { it.activities }.none { it.kind == "checkpoint" })
    }

    @Test fun latestRunIsTimedByItsRunAndEarlierTurnsFromPromptToFinalReply() {
        val labels = foldConversationTimeline(twoTurnThread(), runs = twoTurnRuns).filterIsInstance<ConversationEntry.Work>().associate { it.runId to it.label }
        // Latest run: run start to completion (6.343s, floored), not first command to reply (3.4s).
        assertEquals("Worked for 6s", labels["r2"])
        // Earlier turn: prompt to final reply update (9.179s), not its run timestamps (9.4s).
        assertEquals("Worked for 9s", labels["r1"])
    }

    @Test fun settledWorkAfterTheFinalReplyJoinsTheTurnFoldButFailedWorkStays() {
        fun tool(id: String, ordinal: Int, exitCode: Int? = null) =
            ToolActivity(id, "Command", kind = "command_execution", status = "completed", runId = "r", ordinal = ordinal, exitCode = exitCode)
        val messages = listOf(ConversationMessage("u", "user", "Go", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 2))
        val run = listOf(ConversationRun("r", "completed", startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:00:30Z"))
        val folded = foldConversationTimeline(conversationTimeline(messages, listOf(tool("t1", 1), tool("t2", 3))), runs = run)
        assertEquals(listOf("message:u", "run:r", "message:a"), folded.map { it.key })
        assertEquals(listOf("t1", "t2"), (folded[1] as ConversationEntry.Work).entries.flatMap { (it as ConversationEntry.Activities).activities }.map { it.id })
        assertEquals("Worked for 30s", (folded[1] as ConversationEntry.Work).label)
        // Only trailing work: the fold still sits before the reply.
        val onlyTrailing = foldConversationTimeline(conversationTimeline(messages, listOf(tool("t2", 3))), runs = run)
        assertEquals(listOf("message:u", "run:r", "message:a"), onlyTrailing.map { it.key })
        // A failed command after the reply stays inspectable.
        val failed = foldConversationTimeline(conversationTimeline(messages, listOf(tool("t1", 1), tool("t2", 3, exitCode = 1))), runs = run)
        assertEquals(listOf("message:u", "run:r", "message:a", "activity:t2"), failed.map { it.key })
    }

    // r2's run timestamps (8s) differ from its prompt-to-reply time (6s), so the label shows which rule applied.
    private fun r2Label(vararg runs: ConversationRun): String? = foldConversationTimeline(twoTurnThread(), runs = listOf(*runs))
        .filterIsInstance<ConversationEntry.Work>().firstOrNull { it.runId == "r2" }?.label
    private val r2Run = ConversationRun("r2", "completed", ordinal = 2, startedAt = "2026-01-01T12:00:00.026Z", completedAt = "2026-01-01T12:00:09.000Z")

    @Test fun latestRunSelectionFollowsT3ActivityRun() {
        assertEquals("Worked for 8s", r2Label(r2Run))
        // A live later run is the latest: the settled turn falls back to prompt-to-reply timing.
        assertEquals("Worked for 6s", r2Label(r2Run, ConversationRun("r3", "running", ordinal = 3)))
        // A held queued run is skipped; an unheld queued run is the latest.
        assertEquals("Worked for 8s", r2Label(r2Run, ConversationRun("r3", "queued", ordinal = 3, queueHeld = true)))
        assertEquals("Worked for 6s", r2Label(r2Run, ConversationRun("r3", "queued", ordinal = 3)))
        // A usage-limited run presented as latest wins over higher ordinals.
        assertEquals("Worked for 6s", r2Label(ConversationRun("r1", "failed", ordinal = 1, presentedAsLatest = true), r2Run))
        // A run a steer cancelled before it started is skipped.
        assertEquals("Worked for 8s", r2Label(r2Run, ConversationRun("r3", "cancelled", ordinal = 3, completedAt = "2026-01-01T12:00:05Z")))
        // Without ordinals the newest (last listed) run is the latest.
        assertEquals("Worked for 8s", r2Label(ConversationRun("r1", "completed"), r2Run.copy(ordinal = null)))
        assertEquals("Worked for 6s", r2Label(r2Run.copy(ordinal = null), ConversationRun("r3", "completed")))
    }

    @Test fun trailingWorkJoinsTheLastPartOfARenderSplitTurn() {
        fun timed(id: String, ordinal: Int, start: String, end: String) =
            ToolActivity(id, "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = ordinal, startedAt = start, completedAt = end)
        val folded = foldConversationTimeline(conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 4, createdAt = "2026-01-01T12:00:21Z")), listOf(
            timed("t1", 1, "2026-01-01T12:00:01Z", "2026-01-01T12:00:05Z"),
            htmlActivity("h", 2).copy(startedAt = "2026-01-01T12:00:06Z", completedAt = "2026-01-01T12:00:07Z"),
            timed("t2", 3, "2026-01-01T12:00:10Z", "2026-01-01T12:00:20Z"),
            timed("t3", 5, "2026-01-01T12:00:25Z", "2026-01-01T12:00:30Z"))),
            runs = listOf(ConversationRun("r", "completed", startedAt = "2026-01-01T12:00:00Z", completedAt = "2026-01-01T12:00:30Z")))
        assertEquals(listOf("message:u", "run:r", "html-render:h", "run:r:activity:t2", "message:a"), folded.map { it.key })
        val work = folded.filterIsInstance<ConversationEntry.Work>()
        assertEquals(listOf(listOf("t1"), listOf("t2", "t3")), work.map { w -> w.entries.flatMap { (it as ConversationEntry.Activities).activities }.map { it.id } })
        assertEquals(listOf("Worked for 4s", "Worked for 20s"), work.map { it.label })
    }

    @Test fun trailingGroupHidesSettledItemsAndKeepsOnlyTheFailedOne() {
        fun tool(id: String, ordinal: Int, exitCode: Int? = null) =
            ToolActivity(id, "Command", kind = "command_execution", status = "completed", runId = "r", ordinal = ordinal, exitCode = exitCode)
        val entries = conversationTimeline(
            listOf(ConversationMessage("u", "user", "Go", runId = "r", ordinal = 0), ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 2)),
            listOf(tool("t1", 1), tool("t2", 3), tool("t3", 4, exitCode = 1), tool("t4", 5)))
        assertEquals(3, (entries.last() as ConversationEntry.Activities).activities.size)
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-01-01T12:00:30Z")))
        assertEquals(listOf("message:u", "run:r", "message:a", "activity:t3"), folded.map { it.key })
        assertEquals(listOf("t1", "t2", "t4"), (folded[1] as ConversationEntry.Work).entries.flatMap { (it as ConversationEntry.Activities).activities }.map { it.id })
    }

    @Test fun notificationStartsAResponseAndSteersDoNot() {
        val reply = ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 3, createdAt = "2026-01-01T12:00:10Z", updatedAt = "2026-01-01T12:00:10Z")
        val tool = ToolActivity("t", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 2, startedAt = "2026-01-01T12:00:08Z")
        val notified = foldConversationTimeline(conversationTimeline(listOf(reply), listOf(
            ToolActivity("n", "Notice", kind = "notification", status = "completed", runId = "r", ordinal = 1, startedAt = "2026-01-01T12:00:00Z"), tool)))
        assertEquals(listOf("activity:n", "run:r", "message:a"), notified.map { it.key })
        assertEquals("Worked for 10s", (notified[1] as ConversationEntry.Work).label)
        val steered = foldConversationTimeline(conversationTimeline(listOf(
            ConversationMessage("u", "user", "Go", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("s", "user", "Also this", runId = "r", ordinal = 1, createdAt = "2026-01-01T12:00:03Z", inputIntent = "steer"),
            reply), listOf(tool)))
        assertEquals("Worked for 10s", steered.filterIsInstance<ConversationEntry.Work>().single().label)
    }

    @Test fun labelFallsBackToEntryTimesWhenThePromptHasNone() {
        val reply = ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 2, updatedAt = "2026-01-01T12:00:04Z")
        fun label(tool: ToolActivity) = foldConversationTimeline(conversationTimeline(
            listOf(ConversationMessage("u", "user", "Go", runId = "r", ordinal = 0), reply), listOf(tool)))
            .filterIsInstance<ConversationEntry.Work>().single().label
        val base = ToolActivity("t", "Read", kind = "file_read", status = "completed", runId = "r", ordinal = 1)
        assertEquals("Worked for 3s", label(base.copy(startedAt = "2026-01-01T12:00:01Z")))
        // T3 times work from startedAt ?? updatedAt.
        assertEquals("Worked for 2s", label(base.copy(updatedAt = "2026-01-01T12:00:02Z", completedAt = "2026-01-01T12:00:03Z")))
        // No start anywhere: no invented duration.
        assertEquals("Worked", label(base))
    }

    @Test fun htmlRenderWithoutOrdinalFallsBackToTimestampPosition() {
        val unordered = htmlActivity("h", 0).copy(ordinal = null, startedAt = "2026-01-01T12:00:02Z")
        val mixed = conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", runId = "r", ordinal = 0, createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 4, createdAt = "2026-01-01T12:00:09Z")), listOf(
            ToolActivity("t1", "Read", kind = "file_read", runId = "r", ordinal = 1, startedAt = "2026-01-01T12:00:01Z"),
            unordered,
            ToolActivity("t2", "Read", kind = "file_read", runId = "r", ordinal = 3, startedAt = "2026-01-01T12:00:03Z")))
        assertEquals(listOf("message:u", "activity:t1", "html-render:h", "activity:t2", "message:a"), mixed.map { it.key })
        // With no ordinals at all, timestamps order everything.
        val allTimed = conversationTimeline(listOf(
            ConversationMessage("u", "user", "Draw", createdAt = "2026-01-01T12:00:00Z"),
            ConversationMessage("a", "assistant", "Done", createdAt = "2026-01-01T12:00:09Z")), listOf(
            ToolActivity("t1", "Read", kind = "file_read", startedAt = "2026-01-01T12:00:01Z"),
            unordered,
            ToolActivity("t2", "Read", kind = "file_read", startedAt = "2026-01-01T12:00:03Z")))
        assertEquals(listOf("message:u", "activity:t1", "html-render:h", "activity:t2", "message:a"), allTimed.map { it.key })
    }

    @Test fun aSentMessageStaysOutOfTheFoldedRun() {
        val sent = ToolActivity("s", "send_to_user", kind = "dynamic_tool", status = "completed", runId = "r", ordinal = 2, sentMessage = "Read this")
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 4)), listOf(
            ToolActivity("t1", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 1), sent,
            ToolActivity("t2", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 3)))
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-01-01T12:00:00Z")))
        assertEquals(listOf("run:r", "sent-message:s", "run:r:activity:t2", "message:a"), folded.map { it.key })
        // Find names the item by its id, and the row scrolls to the hit itself.
        assertTrue(folded[1].holdsFindEntry("s") && folded[1].placesFindHit("s"))
        assertEquals(1, citationScrollIndex(folded, "s", leading = 0, headerAt = null))
    }

    @Test fun runSplitByAnHtmlRenderKeepsDistinctWorkKeys() {
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 6)), listOf(
            ToolActivity("t1", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 1),
            htmlActivity("h", 2),
            ToolActivity("t2", "Edit", kind = "file_change", status = "completed", runId = "r", ordinal = 3)))
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-01-01T12:00:00Z")))
        val keys = folded.filterIsInstance<ConversationEntry.Work>().map { it.key }
        assertEquals(2, keys.size)
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(listOf("run:r", "html-render:h", "run:r:activity:t2", "message:a"), folded.map { it.key })
    }

    @Test fun htmlRenderOnlyRunKeepsRenderVisibleAndNonHtmlDynamicToolsStayActivities() {
        val entries = conversationTimeline(listOf(ConversationMessage("a", "assistant", "Done", runId = "r", ordinal = 2)), listOf(
            htmlActivity("h", 1),
            ToolActivity("p", "mcp__t3-code__html_preview", kind = "dynamic_tool", status = "completed", runId = "r", ordinal = 0)))
        assertEquals(listOf("activity:p", "html-render:h", "message:a"), entries.map { it.key })
        val folded = foldConversationTimeline(entries, runs = listOf(ConversationRun("r", "completed", completedAt = "2026-11-06T10:00:00Z")))
        assertTrue(folded.any { it is ConversationEntry.HtmlRender })
    }

    @Test fun htmlToolHeadlines() {
        fun tool(name: String, status: String = "completed") = ToolActivity("x", name, kind = "dynamic_tool", status = status)
        assertEquals("Rendered HTML", activityHeadline(tool("mcp__t3-code__html_render")))
        assertEquals("Rendering HTML", activityHeadline(tool("html_render", "running")))
        assertEquals("Previewed HTML", activityHeadline(tool("mcp__t3-code__html_preview")))
        assertEquals("Previewing HTML", activityHeadline(tool("html_preview", "in_progress")))
        assertEquals("other_tool", activityHeadline(tool("other_tool")))
    }
}
