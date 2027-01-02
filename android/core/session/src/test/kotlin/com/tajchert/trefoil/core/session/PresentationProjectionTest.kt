package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PresentationProjectionTest {
    @Test fun commandsKeepTheAgentsDescription() {
        val rows = toolActivities(fixture("""{"turnItems":[
            {"id":"a","type":"command_execution","input":"ls","description":" List files "},{"id":"b","type":"command_execution","input":"ls","description":" "},
            {"id":"c","type":"command_execution","input":"ls"},{"id":"d","type":"dynamic_tool","description":"other"}]}"""))
        assertEquals(listOf("List files", null, null, null), rows.map { it.description })
    }

    @Test fun threadSummaryKeepsModelOptions() {
        val row = threadSummary(fixture("""{"id":"t","modelSelection":{"instanceId":"claude","model":"m","options":[{"id":"effort","value":"medium"},{"id":"fastMode","value":false},{"id":"bad"}]}}"""))
        assertEquals(mapOf("effort" to "medium", "fastMode" to "false"), row.modelOptions)
        val patched = applyThreadSummaryPatch(row, fixture("""{"modelSelection":{"instanceId":"claude","model":"m","options":[{"id":"effort","value":"high"}]}}"""))
        assertEquals(mapOf("effort" to "high"), patched.modelOptions)
        assertEquals(row.modelOptions, applyThreadSummaryPatch(row, fixture("""{"title":"New"}""")).modelOptions)
        assertTrue(threadSummary(fixture("""{"id":"t"}""")).modelOptions.isEmpty())
    }

    @Test fun structuredFileReadsShowTheFileTextInsteadOfJson() {
        fun read(output: String, extra: String = "") = toolActivities(fixture(
            """{"turnItems":[{"id":"i","type":"dynamic_tool","status":"completed","toolName":"Read","input":{"path":"/a.kt"},"output":$output$extra}]}""",
        )).single()
        val body = "val a = 1\n\n\tval b"
        val escaped = """val a = 1\n\n\tval b"""
        listOf(
            """{"type":"ReadFile","FileContent":{"absolute_path":"/a.kt","raw_output":"$escaped\n","offset":1,"total_lines":4}}""",
            """{"type":"text","file":{"filePath":"/a.kt","content":"$escaped","startLine":1,"numLines":3,"totalLines":3}}""",
            """{"content":"$escaped\n","totalLines":4,"fileSize":22}""",
            """{"message":"<file name=\"/a.kt\" language=\"kotlin\" >\n<content>\n$escaped\n</content>\n</file>"}""",
        ).forEach { output ->
            val activity = read(output)
            assertEquals(output, body, activity.output)
            assertEquals(body, activity.detail.substringAfter("\n\n"))
        }
        assertEquals("plain\ntext", read(""""plain\ntext"""").output)
        // An empty file has no output rather than its JSON; a read past the line cap stays as it was.
        assertNull(read("""{"type":"text","file":{"filePath":"/a.kt","content":"","startLine":1,"numLines":0}}""").output)
        val huge = "x\\n".repeat(100_001)
        assertTrue(read("""{"content":"$huge","totalLines":100001,"fileSize":200002}""").output!!.startsWith("{"))
        // Unknown shapes, a line count that does not match and unfinished reads stay as they were.
        listOf(
            """{"other":1}""",
            """{"type":"text","file":{"filePath":"/a.kt","content":"x","startLine":1,"numLines":3}}""",
        ).forEach { assertEquals(it, read(it).output) }
        val failed = toolActivities(fixture("""{"turnItems":[{"id":"i","type":"dynamic_tool","status":"failed","output":{"content":"x","totalLines":1,"fileSize":1},"input":{"path":"/a"}}]}""")).single()
        assertTrue(failed.output!!.startsWith("{"))
    }

    @Test fun toolImagesProjectReferencesWithoutBase64AndNormalizeViewedFileUrls() {
        val projection = fixture("""{"visibleTurnItems":[{"position":3,"sourceThreadId":"parent","sourceItemId":"source","item":{"id":"local","type":"dynamic_tool","viewedImagePath":"file:///tmp/a%20b.png","output":[{"type":"image","source":{"type":"base64","media_type":"IMAGE/PNG","data":"SECRET"}},{"type":"image","source":{"type":"url","url":"x"}},{"type":"image","mimeType":"image/svg+xml","data":"svg"}]}}]}""")
        val activity = toolActivities(projection).single()
        assertEquals(2, activity.images.size)
        assertEquals("/tmp/a b.png", activity.images[0].path)
        assertEquals("image/png", activity.images[0].mimeType)
        assertEquals("source", activity.images[1].toolOutputItemId)
        assertEquals(0, activity.images[1].toolOutputIndex)
        assertEquals("parent", activity.images[1].sourceThreadId)
        assertFalse(activity.detail.contains("SECRET"))
        assertEquals("parent", activity.sourceThreadId)
    }

    @Test fun onlyRequestsClosedWithoutAnswersAreUnanswered() {
        val shown = threadPresentation(fixture("""{"messages":[],"turnItems":[],"runs":[],"runtimeRequests":[
            {"id":"open","kind":"user_input","status":"pending"},{"id":"answered","kind":"user_input","status":"resolved","answers":{"q":"yes"}},
            {"id":"empty","kind":"user_input","status":"resolved","answers":{}},{"id":"dismissed","kind":"user_input","status":"resolved"},
            {"id":"expired","kind":"user_input","status":"expired"},{"id":"cancelled","kind":"user_input","status":"cancelled","answers":null},{"id":"unknown"}]}"""))
        assertEquals(setOf("dismissed", "expired", "cancelled"), shown.unansweredRequestIds)
        assertEquals(listOf("open"), shown.requests.map { it.id })
    }

    @Test fun assistantPhaseComesFromItsTurnItemWithOrWithoutTheMessageRecord() {
        val rows = """[{"position":0,"item":{"id":"i1","type":"assistant_message","messageId":"m1","text":"One","phase":"final_answer"}},
            {"position":1,"item":{"id":"i2","type":"assistant_message","messageId":"m2","text":"Two","phase":"commentary"}},
            {"position":2,"item":{"id":"i3","type":"assistant_message","messageId":"m3","text":"Three"}}]"""
        val messages = conversationMessages(fixture("""{"messages":[{"id":"m1","role":"assistant","text":"One"}],"visibleTurnItems":$rows}"""))
        assertEquals(listOf("final_answer", "commentary", null), messages.map { it.phase })
    }

    @Test fun asyncNotesAreMarkedSoTheyNeverCountAsTheAnswer() {
        val messages = conversationMessages(fixture("""{"messages":[],"visibleTurnItems":[
            {"position":0,"item":{"id":"i1","type":"assistant_message","messageId":"m1","text":"Note","delivery":"async"}},
            {"position":1,"item":{"id":"i2","type":"assistant_message","messageId":"m2","text":"Answer"}}]}"""))
        assertEquals(listOf(true, false), messages.map { it.asyncDelivery })
    }

    @Test fun userMessagesCarryTheirTurnItemStatus() {
        val messages = conversationMessages(fixture("""{"messages":[],"visibleTurnItems":[
            {"position":0,"item":{"id":"i1","type":"user_message","messageId":"m1","text":"Go","status":"failed"}},
            {"position":1,"item":{"id":"i2","type":"assistant_message","messageId":"m2","text":"Ok","status":"completed"}}]}"""))
        assertEquals(listOf("failed", null), messages.map { it.itemStatus })
    }

    @Test fun expiredOutputIsNotOfferedForLoadingButABodyReadEarlierStays() {
        val omitted = """{"id":"i","type":"dynamic_tool","status":"completed","input":"q","outputOmitted":true}"""
        val expired = fixture("""{"turnItems":[${omitted.replace("\"outputOmitted\"", "\"outputExpired\":true,\"outputOmitted\"")}]}""")
        assertFalse(activityDetailsOmitted(expired.objects("turnItems").single()))
        toolActivities(expired).single().let { assertTrue(it.outputExpired); assertTrue(it.outputOmitted) }
        val loaded = hydrateActivityProjection(fixture("{\"turnItems\":[$omitted]}"), "i", fixture("""{"id":"i","type":"dynamic_tool","output":"Full"}"""))
        toolActivities(retainHydratedActivities(expired, loaded)).single().let { assertEquals("Full", it.output); assertFalse(it.outputExpired) }
    }

    @Test fun savedOutputPathSaysACommandWasTruncatedEvenWhenNull() {
        fun activity(fields: String, type: String = "command_execution") =
            toolActivities(fixture("""{"turnItems":[{"id":"i","type":"$type","status":"completed","input":"q","output":"x"$fields}]}""")).single()
        activity("").let { assertFalse(it.outputTruncated); assertNull(it.savedOutputPath) }
        activity(""","savedOutputPath":null""").let { assertTrue(it.outputTruncated); assertNull(it.savedOutputPath) }
        activity(""","savedOutputPath":"/tmp/run.log"""").let { assertTrue(it.outputTruncated); assertEquals("/tmp/run.log", it.savedOutputPath) }
        assertFalse(activity(""","savedOutputPath":"/tmp/run.log"""", "dynamic_tool").outputTruncated)
    }

    @Test fun readingOmittedOutputBringsItsTruncationAlong() {
        val compact = fixture("""{"turnItems":[{"id":"i","type":"command_execution","status":"completed","input":"q","outputOmitted":true}]}""")
        assertFalse(toolActivities(compact).single().outputTruncated)
        for ((wire, path) in listOf("null" to null, "\"/tmp/run.log\"" to "/tmp/run.log")) {
            val full = fixture("""{"id":"i","type":"command_execution","status":"completed","input":"q","output":"tail","savedOutputPath":$wire}""")
            toolActivities(hydrateActivityProjection(compact, "i", full)).single().let { assertTrue(it.outputTruncated); assertEquals(path, it.savedOutputPath) }
        }
    }

    @Test fun toolNonExecutionKindIsReadWhenTheServerSendsIt() {
        fun kind(fields: String) =
            toolActivities(fixture("""{"turnItems":[{"id":"i","type":"command_execution","status":"failed","input":"q"$fields}]}""")).single().toolNonExecutionKind
        assertNull(kind(""))
        assertEquals("user-rejected", kind(""","toolNonExecutionKind":"user-rejected""""))
    }

    @Test fun providerRetryIsReadFromErrorItems() {
        fun retry(fields: String, type: String = "error", failureClass: String = "provider_error") =
            toolActivities(fixture("""{"turnItems":[{"id":"i","type":"$type","status":"running","failure":{"class":"$failureClass","message":"Overloaded"}$fields}]}""")).single().providerRetry
        assertNull(retry(""))
        assertNull(retry(""","retry":null"""))
        assertNull(retry(""","retry":{"maxAttempts":5}"""))
        assertNull(retry(""","retry":{"attempt":2}""", type = "dynamic_tool"))
        assertEquals(ProviderRetry(2), retry(""","retry":{"attempt":2,"maxAttempts":null,"retryDelayMs":null}"""))
        assertEquals(ProviderRetry(2, 5, 1500, usageLimit = true), retry(""","retry":{"attempt":2,"maxAttempts":5,"retryDelayMs":1500}""", failureClass = "usage_limit"))
    }

    @Test fun toolImageCapAndRevisionSensitiveIdentity() {
        val blocks = (0..9).joinToString(",") { "{\"type\":\"image\",\"mimeType\":\"image/jpeg\",\"data\":\"hidden\"}" }
        val first = toolActivities(fixture("""{"turnItems":[{"id":"i","type":"dynamic_tool","revision":"r1","output":[$blocks]}]}""")).single()
        val next = toolActivities(fixture("""{"turnItems":[{"id":"i","type":"dynamic_tool","revision":"r2","output":[$blocks]}]}""")).single()
        assertEquals(8, first.images.size)
        assertNotEquals(first.images[0].identity, next.images[0].identity)
    }
    @Test fun legacyTerminalCompletionFallsBackToUpdatedOnlyWhenOptionalFieldIsAbsent() {
        val base = """"id":"legacy","latestRunId":"run","status":"failed","updatedAt":"2026-11-07T11:00:00Z""""
        assertEquals("2026-11-07T11:00:00Z", threadSummary(fixture("{$base}")).latestRunCompletedAt)
        assertNull(threadSummary(fixture("{$base,\"latestRunCompletedAt\":null}")).latestRunCompletedAt)
    }
    private fun fixture(value: String) = Json.parseToJsonElement(value).jsonObject

    @Test fun aMessageSomeoneElseSentIsNotTheUsersOwn() {
        fun present(fields: String, id: String = "m", role: String = "user", text: String = "Go") = conversationMessages(fixture(
            """{"messages":[{"id":"$id","role":"$role","text":"$text"$fields}]}""")).single().let { it.text to it.origin }
        assertEquals("Go" to null, present(""))
        assertEquals("Go" to null, present(""","createdBy":"user","creationSource":"web""""))
        assertEquals("Go" to MessageOrigin.Agent("t-2"), present(""","createdBy":"agent","creationSource":"mcp","senderThreadId":"t-2""""))
        assertEquals("Go" to MessageOrigin.Agent(null, "Far"), present(""","createdBy":"agent","linkedSender":{"environmentId":"e","threadId":"x","title":"Far"}"""))
        assertEquals("Go" to MessageOrigin.T3Code, present(""","createdBy":"agent","creationSource":"server""""))
        assertEquals("Go" to MessageOrigin.Automation, present(""","scheduledTaskId":"task","createdBy":"agent""""))
        assertEquals("Hi there" to MessageOrigin.Guest("Ada"), present(""","context":{"guest":{"guestMessageId":"g","name":"Ada","text":"Hi there"}}"""))
        val legacy = "[Triggered by schedule task: Nightly]\\n\\nRun it"
        assertEquals("Run it" to MessageOrigin.Automation, present("", id = "scheduled-task-message:task:12:scheduled", text = legacy))
        assertEquals("Run it" to MessageOrigin.Automation, present(""","createdBy":"agent"""", text = legacy))
        // Typed by the user, the same words stay theirs; and only user messages have another sender.
        assertEquals("[Triggered by schedule task: Nightly]\n\nRun it" to null, present("", text = legacy))
        assertEquals("Go" to null, present(""","createdBy":"agent"""", role = "assistant"))
        // Without a message record the turn item says who sent it.
        val fromItem = conversationMessages(fixture("""{"visibleTurnItems":[{"item":{"id":"i","type":"user_message",
            "messageId":"m","text":"Go","createdBy":"agent","senderThreadId":"t-2"}}]}""")).single()
        assertEquals(MessageOrigin.Agent("t-2"), fromItem.origin)
    }

    @Test fun aLinkedSendersTitleMayComeFromTheTurnItem() {
        val message = conversationMessages(fixture("""{"messages":[{"id":"m","role":"user","text":"Go","createdBy":"agent"}],
            "visibleTurnItems":[{"item":{"id":"i","type":"user_message","messageId":"m","text":"Go",
            "linkedSender":{"environmentId":"e","threadId":"x","title":"Far"}}}]}""")).single()
        assertEquals(MessageOrigin.Agent(null, "Far"), message.origin)
        assertEquals("e", message.linkedSenderEnvironmentId)
    }

    @Test fun theStandInPromptOfAnAttachmentOnlyMessageIsNotShown() {
        val prompt = "[User attached one or more files without additional text. Respond using the conversation context and the attached files.]"
        fun text(value: String, role: String = "user") =
            conversationMessages(fixture("""{"messages":[{"id":"m","role":"$role","text":"$value"}]}""")).single().text
        assertEquals("", text(prompt))
        assertEquals("", text("Ultrathink:\\n$prompt"))
        assertEquals("$prompt Really.", text("$prompt Really."))
        assertEquals(prompt, text(prompt, role = "assistant"))
    }

    @Test fun aSendToUserItemCarriesItsMessageAndNoToolText() {
        val row = toolActivities(fixture("""{"turnItems":[{"id":"s","type":"dynamic_tool","status":"completed",
            "toolName":"mcp__t3-code__send_to_user","input":{"message":"Draft"},"output":{"sentMessage":"Draft"},"outputOmitted":true}]}""")).single()
        assertEquals("Draft", row.sentMessage)
        assertNull(row.input); assertNull(row.output); assertEquals("", row.detail)
    }

    @Test fun shellPreservesChildLineageAndRuntimeIdentityForParentAttention() {
        val thread = threadSummary(fixture("""{
          "id":"child", "projectId":"p", "title":"Child", "status":"completed",
          "lineage":{"parentThreadId":"parent","rootThreadId":"root","relationshipToParent":"subagent","sideChat":true},
          "creationSource":"provider", "deletedAt":"2026-11-06T10:00:00Z",
          "activeProviderThreadId":"provider-thread", "activityRunStatus":null
        }"""))
        assertEquals("parent", thread.parentThreadId)
        assertEquals("subagent", thread.relationshipToParent)
        assertTrue(thread.sideChat)
        assertEquals("provider", thread.creationSource)
        assertEquals("2026-11-06T10:00:00Z", thread.deletedAt)
        assertEquals("provider-thread", thread.activeProviderThreadId)
        assertTrue(thread.activityRunStatusPresent)
        assertNull(thread.activityRunStatus)
        val legacy = threadSummary(fixture("""{}"""))
        assertNull(legacy.parentThreadId)
        assertNull(legacy.relationshipToParent)
        assertFalse(legacy.sideChat)
        assertFalse(legacy.activityRunStatusPresent)
    }

    @Test fun shellRetainsSnoozeRequestAndPlanMetadataIncludingNonblockingQuestions() {
        val thread = threadSummary(fixture("""{
          "snoozedAt":"2026-11-06T09:00:00Z", "pendingGuestMessageCount":2,
          "pendingRuntimeRequest":{"id":"question","kind":"user_input","createdAt":"2026-11-06T08:00:00Z","blocking":false},
          "interactionMode":"plan", "hasActionableProposedPlan":true
        }"""))
        assertEquals("2026-11-06T09:00:00Z", thread.snoozedAt)
        assertEquals("question", thread.pendingRequestId)
        assertEquals("user_input", thread.pendingRequestKind)
        assertEquals("2026-11-06T08:00:00Z", thread.pendingRequestCreatedAt)
        assertEquals(false, thread.pendingRequestBlocking)
        assertEquals(2, thread.pendingGuestMessageCount)
        assertEquals("plan", thread.interactionMode)
        assertTrue(thread.hasActionableProposedPlan)
        assertEquals(true, threadSummary(fixture("""{"pendingRuntimeRequest":{"blocking":true}}""")).pendingRequestBlocking)
        val legacy = threadSummary(fixture("""{}"""))
        assertNull(legacy.snoozedAt)
        assertNull(legacy.pendingRequestId)
        assertNull(legacy.pendingRequestCreatedAt)
        assertNull(legacy.pendingRequestBlocking)
        assertEquals(0, legacy.pendingGuestMessageCount)
        assertFalse(legacy.hasActionableProposedPlan)
    }

    @Test fun explicitNullAuthoredMessageTimestampDoesNotBecomeLegacyAbsence() {
        assertFalse(threadSummary(fixture("""{}""")).latestUserAuthoredMessageAtPresent)
        val explicitNull = threadSummary(fixture("""{"latestUserAuthoredMessageAt":null}"""))
        assertTrue(explicitNull.latestUserAuthoredMessageAtPresent)
        assertNull(explicitNull.latestUserAuthoredMessageAt)
        val dated = threadSummary(fixture("""{"latestUserAuthoredMessageAt":"2026-11-06T08:00:00Z"}"""))
        assertTrue(dated.latestUserAuthoredMessageAtPresent)
        assertEquals("2026-11-06T08:00:00Z", dated.latestUserAuthoredMessageAt)
    }

    @Test fun pendingBackgroundWorkMatchesT3CompletionHoldsAndUnknownKindFallback() {
        val cases = listOf(
            """{"taskId":"command","kind":"command"}""" to false,
            """{"taskId":"monitor","kind":"monitor"}""" to false,
            """{"taskId":"command","kind":"command","awaited":true}""" to true,
            """{"taskId":"monitor","kind":"monitor","awaited":true}""" to true,
            """{"taskId":"subagent","kind":"subagent"}""" to true,
            """{"taskId":"background","kind":"background_task"}""" to true,
            """{"taskId":"future","kind":"future_task"}""" to true,
            """{"taskId":"legacy"}""" to true,
        )
        for ((task, expected) in cases) {
            assertEquals(task, expected, threadSummary(fixture("""{"pendingBackgroundTasks":[$task]}""")).completionHeldBackgroundWork)
        }
        assertTrue(threadSummary(fixture("""{"pendingBackgroundTasks":[{"taskId":"command","kind":"command"},{"taskId":"child","kind":"subagent"}]}""")).completionHeldBackgroundWork)
        assertFalse(threadSummary(fixture("""{"pendingBackgroundTasks":[]}""")).completionHeldBackgroundWork)
        assertFalse(threadSummary(fixture("""{}""")).completionHeldBackgroundWork)
    }

    @Test fun awarenessShellFieldsParseAndTolerateAbsentOrWrongTypes() {
        val thread = threadSummary(fixture("""{"latestRunStopRequested":true,"latestRunBackgroundWake":true,
            "pendingRuntimeRequest":{"kind":"user_input","userOnly":true},"lineage":{"workflowStep":true},
            "pendingBackgroundTasks":[{"taskId":"tail","kind":"monitor"}]}"""))
        assertTrue(thread.latestRunStopRequested); assertTrue(thread.latestRunBackgroundWake)
        assertTrue(thread.pendingRequestUserOnly); assertTrue(thread.workflowStep); assertTrue(thread.monitorHoldsWakeCompletion)
        for (legacy in listOf("""{}""", """{"latestRunStopRequested":"yes","latestRunBackgroundWake":1,
            "pendingRuntimeRequest":{"userOnly":{}},"lineage":{"workflowStep":null},"pendingBackgroundTasks":"x"}""",
            """{"latestRunStopRequested":"true","latestRunBackgroundWake":"true","pendingRuntimeRequest":{"userOnly":"true"},
            "lineage":{"workflowStep":"true"},"pendingBackgroundTasks":[{"taskId":"tail","kind":"monitor"}]}""")) {
            val row = threadSummary(fixture(legacy))
            assertFalse(legacy, row.latestRunStopRequested || row.latestRunBackgroundWake || row.pendingRequestUserOnly ||
                row.workflowStep || row.monitorHoldsWakeCompletion)
        }
    }

    @Test fun monitorHoldsWakeCompletionMatchesT3() {
        val cases = listOf(
            """true,"pendingBackgroundTasks":[{"taskId":"tail","kind":"monitor"}]""" to true,
            """true,"pendingBackgroundTasks":[{"kind":"monitor"}]""" to false,
            """true,"pendingBackgroundTasks":[{"taskId":"  ","kind":"monitor"}]""" to false,
            """true,"pendingBackgroundTasks":[{"taskId":7,"kind":"monitor"}]""" to false,
            """true,"pendingBackgroundTasks":[{"taskId":"pull-request-watch:github.com/o/r#1","kind":"monitor","awaited":true}]""" to false,
            """true,"pendingBackgroundTasks":[{"taskId":"pull-request-watch:x","kind":"monitor"},{"taskId":"tail","kind":"monitor"}]""" to true,
            """true,"pendingBackgroundTasks":[{"taskId":"cmd","kind":"command"},{"taskId":"agent","kind":"subagent"}]""" to false,
            """false,"pendingBackgroundTasks":[{"taskId":"tail","kind":"monitor"}]""" to false,
            """true,"pendingBackgroundTasks":[]""" to false,
        )
        for ((tail, expected) in cases) {
            assertEquals(tail, expected, threadSummary(fixture("""{"latestRunBackgroundWake":$tail}""")).monitorHoldsWakeCompletion)
        }
    }

    @Test fun providerCatalogAndThreadMetadataKeepRoutingIdentitySeparateFromModelNames() {
        val providers = providerInstances(fixture("""{"providers":[
          {"instanceId":"work-account","driver":"codex","displayName":"Work","accentColor":"#123456","enabled":false},
          {"instanceId":"custom-server","driver":"claudeAgent","enabled":true}
        ]}"""))
        assertEquals(listOf("work-account", "custom-server"), providers.map { it.instanceId })
        assertEquals("codex", providers.first().driver)
        assertEquals("Work", providers.first().displayName)
        assertEquals("#123456", providers.first().accentColor)
        assertFalse(providers.first().enabled)
        val thread = threadSummary(fixture("""{"providerInstanceId":"work-account",
          "modelSelection":{"instanceId":"custom-server","model":"codex-named-model","options":{"effort":"high"}},
          "providerInstanceHistory":["old-account","work-account"],
          "latestRunId":"latest","activeRunId":"active","latestRunStartedAt":"2026-11-06T10:00:00Z",
          "activityRunStartedAt":null}"""))
        assertEquals("work-account", thread.providerInstanceId)
        assertEquals("custom-server", thread.modelInstanceId)
        assertEquals(listOf("old-account", "work-account"), thread.providerInstanceHistory)
        assertEquals("latest", thread.latestRunId)
        assertEquals("active", thread.activeRunId)
        assertEquals("2026-11-06T10:00:00Z", thread.latestRunStartedAt)
        assertTrue(thread.activityRunStartedAtPresent)
        assertNull(thread.activityRunStartedAt)
        assertFalse(threadSummary(fixture("""{}""")).activityRunStartedAtPresent)
    }

    @Test fun runsAndAttemptsPreserveCompletionAndRecoveryBoundaries() {
        val projection = fixture("""{"runs":[{"id":"run","ordinal":2,"status":"completed",
          "requestedAt":"2026-11-06T10:00:00Z","startedAt":"2026-11-06T10:00:01Z",
          "completedAt":"2026-11-06T10:00:06Z","workStartedAt":"2026-11-06T09:59:00Z",
          "activeAttemptId":"retry","userMessageId":"prompt","providerInstanceId":"work",
          "modelSelection":{"instanceId":"work","model":"model"}}],
          "attempts":[{"id":"initial","runId":"run","attemptOrdinal":1,"status":"superseded","reason":"initial"},
          {"id":"retry","runId":"run","attemptOrdinal":2,"status":"completed","reason":"provider_recovery",
          "rootNodeId":"node","providerTurnId":"turn","providerInstanceId":"work",
          "startedAt":"2026-11-06T10:00:03Z","completedAt":"2026-11-06T10:00:06Z"}]}""")
        val run = conversationRuns(projection).single()
        assertEquals("run", run.id)
        assertEquals("completed", run.status)
        assertEquals("2026-11-06T10:00:00Z", run.requestedAt)
        assertEquals("2026-11-06T10:00:01Z", run.startedAt)
        assertEquals("2026-11-06T10:00:06Z", run.completedAt)
        assertEquals("2026-11-06T09:59:00Z", run.workStartedAt)
        assertEquals("retry", run.activeAttemptId)
        assertEquals("prompt", run.userMessageId)
        assertEquals("work", run.providerInstanceId)
        val attempts = runAttempts(projection)
        assertEquals(listOf("initial", "retry"), attempts.map { it.id })
        assertEquals(listOf(1, 2), attempts.map { it.attemptOrdinal })
        assertEquals("provider_recovery", attempts.last().reason)
        assertEquals("turn", attempts.last().providerTurnId)
        assertEquals("2026-11-06T10:00:06Z", attempts.last().completedAt)
    }

    @Test fun activityDetailsAndAttemptIdsUseStructuredWireFields() {
        val projection = fixture("""{"messages":[{"id":"answer","role":"assistant","text":"done"}],
          "attempts":[{"id":"retry","runId":"run","rootNodeId":"root","status":"completed"}],
          "providerTurns":[{"id":"turn","runAttemptId":"retry"}],"turnItems":[
          {"id":"command","type":"command_execution","runId":"run","providerTurnId":"turn","nodeId":"node",
          "input":"./gradlew test","output":"failed","exitCode":1,"outputIndicatesFailure":true,"status":"completed"},
          {"id":"file","type":"file_change","fileName":"Main.kt","diffStr":"+hello","oldStr":"old","newStr":"new"},
          {"id":"search","type":"file_search","pattern":"hello","results":[{"fileName":"Main.kt","line":7,"preview":"hello"}]},
          {"id":"error","type":"error","failure":{"class":"unknown","message":"Process failed","code":null,"retryable":false}},
          {"id":"agent","type":"subagent","subagentId":"sub-1","title":"Explore","status":"running","prompt":"Look around"},
          {"id":"a","type":"assistant_message","messageId":"answer","providerTurnId":"turn","runId":"run"}
        ]}""")
        val command = toolActivities(projection).first()
        assertEquals("./gradlew test", command.input)
        assertEquals("failed", command.output)
        assertEquals(1, command.exitCode)
        assertEquals(true, command.outputIndicatesFailure)
        assertEquals("retry", command.runAttemptId)
        assertEquals("node", command.nodeId)
        val file = toolActivities(projection)[1]
        assertEquals("Main.kt", file.fileName)
        assertEquals("+hello", file.diffStr)
        assertTrue(file.detail.contains("+hello"))
        assertTrue(toolActivities(projection)[2].searchResults.orEmpty().contains("Main.kt"))
        assertEquals("hello", toolActivities(projection)[2].input)
        assertEquals("Process failed", toolActivities(projection)[3].failure)
        assertNull(toolActivities(projection)[3].subagentId)
        assertEquals("sub-1", toolActivities(projection)[4].subagentId)
        assertEquals("retry", conversationMessages(projection).single().runAttemptId)
    }

    @Test fun omittedOutputHydrationPreservesProjectedPositionAndSourceIdentity() {
        val projection = fixture("""{"visibleTurnItems":[{"position":8,"sourceThreadId":"parent","sourceItemId":"source",
          "item":{"id":"projected","type":"command_execution","threadId":"parent","runId":"run","ordinal":91,
          "status":"completed","updatedAt":"2026-11-06T10:00:00Z","input":"test","outputOmitted":true}}]}""")
        val full = fixture("""{"id":"source","type":"command_execution","threadId":"parent","runId":"run","ordinal":91,
          "status":"completed","updatedAt":"2026-11-06T10:00:00Z","input":"test","output":"Test output","exitCode":0}""")
        val hydrated = toolActivities(hydrateActivityProjection(projection, "projected", full)).single()
        assertEquals("projected", hydrated.id)
        assertEquals(8, hydrated.ordinal)
        assertEquals("parent", hydrated.sourceThreadId)
        assertEquals("source", hydrated.sourceItemId)
        assertEquals("run", hydrated.runId)
        assertEquals("completed", hydrated.status)
        assertEquals("Test output", hydrated.output)
        assertFalse(hydrated.outputOmitted)
    }

    @Test fun attemptResolutionTraversesExecutionNodesAndRejectsDifferentRunsAndCycles() {
        val projection = fixture("""{"attempts":[{"id":"retry","runId":"run","rootNodeId":"root","status":"completed"}],
          "nodes":[{"id":"child","rootNodeId":"root","parentNodeId":null},
          {"id":"parent","rootNodeId":"other","parentNodeId":"child"},
          {"id":"cycle","rootNodeId":"unknown","parentNodeId":"cycle"}],"turnItems":[
          {"id":"tool","type":"dynamic_tool","nodeId":"parent","runId":"run"},
          {"id":"other","type":"dynamic_tool","nodeId":"child","runId":"different-run"},
          {"id":"cycle-tool","type":"dynamic_tool","nodeId":"cycle","runId":"run"}
        ]}""")
        val activities = toolActivities(projection)
        assertEquals("retry", activities[0].runAttemptId)
        assertNull(activities[1].runAttemptId)
        assertNull(activities[2].runAttemptId)
    }

    @Test fun shellPreservesOrderingAndAttentionMetadataWithoutInventingMissingDates() {
        val thread = threadSummary(fixture("""{
            "id":"t", "projectId":"p", "title":"Design", "status":"waiting",
            "createdAt":"2026-11-01T10:00:00Z", "updatedAt":"2026-11-06T10:00:00Z",
            "latestUserAuthoredMessageAt":"2026-11-05T10:00:00Z", "pinnedAt":"2026-11-02T10:00:00Z",
            "pinOrderKey":"a0", "activeOrderKey":"b0", "settledOverride":"active",
            "snoozedUntil":"2026-11-07T10:00:00Z", "unsettledAt":"2026-11-06T11:00:00Z",
            "latestRunRequestedAt":"2026-11-06T09:00:00Z", "latestRunCompletedAt":"2026-11-06T10:00:00Z",
            "pendingRuntimeRequest":{"kind":"approval"}, "latestVisibleMessage":{"text":"Ready"},
            "modelSelection":{"model":"fixture-model"}, "branch":"feature/ui", "futureField":true
        }"""))
        assertEquals("waiting", thread.status)
        assertEquals("2026-11-05T10:00:00Z", thread.latestUserAuthoredMessageAt)
        assertEquals("2026-11-07T10:00:00Z", thread.snoozedUntil)
        assertEquals("2026-11-06T11:00:00Z", thread.unsettledAt)
        assertEquals("2026-11-06T09:00:00Z", thread.latestRunRequestedAt)
        assertEquals("2026-11-06T10:00:00Z", thread.latestRunCompletedAt)
        assertEquals("a0", thread.pinOrderKey)
        assertEquals("b0", thread.activeOrderKey)
        assertEquals("approval", thread.pendingRequestKind)
        assertEquals("Ready", thread.latestMessage)
        assertEquals("fixture-model", thread.model)
        assertEquals("feature/ui", thread.branch)
        assertFalse(thread.archived)
        assertNull(thread.archivedAt)
        assertNull(thread.settledAt)
    }

    @Test fun archivedSnapshotMembershipAndArchivedTimestampBothIdentifyArchivedThreads() {
        val legacy = fixture("""{"id":"a","projectId":"p","title":"Archived","runSummary":{"status":"completed"}}""")
        assertTrue(threadSummary(legacy, archived = true).archived)
        assertEquals("completed", threadSummary(legacy).status)
        assertNull(threadSummary(legacy).createdAt)
        assertTrue(threadSummary(fixture("""{"archivedAt":"2026-11-01T00:00:00Z"}""")).archived)
    }

    @Test fun messagesResolveTimelineOrdinalFromMatchingItemsAndKeepSourceOrder() {
        val projection = fixture("""{
            "messages":[
              {"id":"user","role":"user","text":"Ask","runId":null,"createdAt":"2026-11-06T10:00:00Z"},
              {"id":"answer","role":"assistant","text":"Done","streaming":true,"runId":"run"}],
            "turnItems":[
              {"id":"u","type":"user_message","messageId":"user","ordinal":4,"runId":"run"},
              {"id":"tool","type":"command_execution","ordinal":5,"runId":"run","title":"Run tests","input":"./gradlew test","output":"Passed","status":"completed","startedAt":"2026-11-06T10:00:01Z","completedAt":"2026-11-06T10:00:02Z"},
              {"id":"a","type":"assistant_message","messageId":"answer","ordinal":6,"runId":"run"}]
        }""")
        val messages = conversationMessages(projection)
        assertEquals(listOf("user", "answer"), messages.map { it.id })
        assertEquals(listOf(4, 6), messages.map { it.ordinal })
        assertEquals("run", messages.first().runId)
        assertTrue(messages.last().streaming)
        val activity = toolActivities(projection).single()
        assertEquals(5, activity.ordinal)
        assertEquals("Run tests", activity.title)
        assertEquals("./gradlew test\n\nPassed", activity.detail)
        assertEquals("completed", activity.status)
        assertEquals("command_execution", activity.kind)
        assertEquals("run", activity.runId)
        assertEquals("2026-11-06T10:00:02Z", activity.completedAt)
    }

    @Test fun additiveUnknownActivityAndLegacyMessagesRemainReadable() {
        val projection = fixture("""{"messages":[{"id":"m","role":"assistant","text":"Hello"}],"turnItems":[{"id":"future","type":"future_activity","text":"detail","future":{"value":1}}]}""")
        val message = conversationMessages(projection).single()
        assertNull(message.ordinal)
        assertNull(message.runId)
        assertFalse(message.streaming)
        val activity = toolActivities(projection).single()
        assertEquals("future activity", activity.title)
        assertEquals("detail", activity.detail)
        assertNull(activity.ordinal)
        assertNull(activity.startedAt)
    }
    @Test fun visibleProjectionPositionsOverrideSourceOrdinalsAndHideNonVisibleRows() {
        val projection = fixture("""{
          "messages":[{"id":"hidden","role":"assistant","text":"hidden"},{"id":"local","role":"assistant","text":"Canonical body"}],
          "turnItems":[{"id":"hidden-tool","type":"command_execution","ordinal":2,"input":"hidden"}],
          "visibleTurnItems":[
            {"position":9,"sourceThreadId":"local-thread","sourceItemId":"local-item","item":{"id":"local-item","type":"assistant_message","messageId":"local","ordinal":0,"runId":"local-run","text":""}},
            {"position":8,"sourceThreadId":"local-thread","sourceItemId":"tool-item","item":{"id":"tool-item","type":"dynamic_tool","toolName":"Read source","ordinal":1,"runId":"local-run","status":"completed","input":{"path":"src/main.kt"},"output":[{"text":"ok"}]}},
            {"position":3,"sourceThreadId":"parent-thread","sourceItemId":"inherited-item","item":{"id":"inherited-item","type":"user_message","messageId":"inherited","ordinal":100,"text":"Inherited prompt","runId":"parent-run","startedAt":"2026-11-06T10:00:00Z"}}
          ]
        }""")
        val messages = conversationMessages(projection)
        assertEquals(listOf("inherited", "local"), messages.map { it.id })
        assertEquals(listOf(3, 9), messages.map { it.ordinal })
        assertEquals("Inherited prompt", messages.first().text)
        assertEquals("Canonical body", messages.last().text)
        val activity = toolActivities(projection).single()
        assertEquals("Read source", activity.title)
        assertEquals("completed", activity.status)
        assertEquals(8, activity.ordinal)
        assertEquals("{\"path\":\"src/main.kt\"}\n\n[{\"text\":\"ok\"}]", activity.detail)
    }

    @Test fun emptyVisibleProjectionIsAuthoritative() {
        val projection = fixture("""{"messages":[{"id":"hidden","role":"assistant","text":"hidden"}],"turnItems":[{"id":"hidden-tool","type":"command_execution","input":"hidden"}],"visibleTurnItems":[]}""")
        assertTrue(conversationMessages(projection).isEmpty())
        assertTrue(toolActivities(projection).isEmpty())
    }

    @Test fun shellDistinguishesThreadWaitFromRuntimeApprovalAndPreservesActivityStatus() {
        val waiting = threadSummary(fixture("""{"status":"completed","activityRunStatus":"waiting","blockedOnThreadWait":true}"""))
        assertEquals("completed", waiting.status)
        assertEquals("waiting", waiting.activityRunStatus)
        assertEquals(true, waiting.blockedOnThreadWait)
        assertNull(waiting.pendingRequestKind)
        assertNull(threadSummary(fixture("""{}""")).blockedOnThreadWait)
        assertEquals(false, threadSummary(fixture("""{"blockedOnThreadWait":false}""")).blockedOnThreadWait)
    }

    @Test fun subagentsMapProviderNativeAppOwnedFailedAndRemoteRecords() {
        val agents = subagents(fixture("""{"subagents":[
          {"id":"node-claude","threadId":"parent","runId":"run-1","parentNodeId":"root","origin":"provider_native","createdBy":"agent",
           "driver":"claudeAgent","providerInstanceId":"claude","providerThreadId":"pt","childThreadId":"child-claude",
           "nativeTaskRef":{"driver":"claudeAgent","nativeId":"toolu_1","strength":"strong","ordinal":3},
           "prompt":"Explore the repo","title":"Explore","model":"claude-haiku",
           "modelSelection":{"instanceId":"claude","model":"claude-opus","options":[{"id":"effort","value":"high"},{"id":"fast","value":true},{"id":"","value":"x"}]},
           "status":"running","progress":"Reading files","result":null,
           "startedAt":"2026-11-12T10:00:00.000Z","completedAt":null,"updatedAt":"2026-11-12T10:01:00.000Z","futureField":{"x":1}},
          {"id":"node-task","threadId":"parent","runId":"run-1","parentNodeId":"root","origin":"app_owned","createdBy":"agent",
           "driver":"codex","providerInstanceId":"codex","providerThreadId":null,"childThreadId":"child-task","nativeTaskRef":null,
           "prompt":"Write tests","title":null,"model":null,"status":"completed","result":"All green",
           "startedAt":"2026-11-12T10:00:00.000Z","completedAt":"2026-11-12T10:05:00.000Z","updatedAt":"2026-11-12T10:05:00.000Z"},
          {"id":"node-failed","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child-failed",
           "nativeTaskRef":null,"prompt":"Deploy","title":"Deploy","model":null,"status":"failed","result":"Provider crashed","updatedAt":"2026-11-12T10:06:00.000Z"},
          {"id":"node-remote","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":null,
           "remoteChild":{"environmentId":"env-2","threadId":"remote-thread","label":"Build box","runId":"r","stoppedThere":false},
           "nativeTaskRef":null,"prompt":"Build","title":"Build","model":null,"status":"running","result":null,"updatedAt":"2026-11-12T10:07:00.000Z"}
        ]}"""))
        assertEquals(listOf("node-claude", "node-task", "node-failed", "node-remote"), agents.map { it.id })
        val claude = agents[0]
        assertEquals("parent", claude.threadId); assertEquals("run-1", claude.runId)
        assertTrue(claude.isProviderNative); assertEquals("claudeAgent", claude.driver); assertEquals("claude", claude.providerInstanceId)
        assertEquals("child-claude", claude.childThreadId)
        assertEquals(SubagentNativeTaskRef("toolu_1", "strong"), claude.nativeTaskRef)
        assertEquals("Explore the repo", claude.prompt); assertEquals("Explore", claude.title); assertEquals("claude-haiku", claude.model)
        assertEquals("claude", claude.selectionInstanceId); assertEquals("claude-opus", claude.selectionModel)
        assertEquals(mapOf("effort" to "high", "fast" to "true"), claude.selectionOptions)
        assertEquals("running", claude.status); assertEquals("Reading files", claude.progress); assertNull(claude.result)
        assertEquals("2026-11-12T10:00:00.000Z", claude.startedAt); assertNull(claude.completedAt)
        assertEquals("2026-11-12T10:01:00.000Z", claude.updatedAt)
        assertTrue(claude.canStop); assertNull(claude.workflow); assertNull(claude.remoteChild)
        val task = agents[1]
        assertTrue(task.isAppOwned); assertEquals("child-task", task.childThreadId); assertNull(task.nativeTaskRef)
        assertNull(task.title); assertNull(task.model); assertNull(task.selectionModel); assertTrue(task.selectionOptions.isEmpty())
        assertEquals("completed", task.status); assertEquals("All green", task.result); assertTrue(task.isTerminal); assertFalse(task.canStop)
        assertEquals("2026-11-12T10:05:00.000Z", task.completedAt)
        val failed = agents[2]
        assertEquals("failed", failed.status); assertEquals("Provider crashed", failed.result); assertNull(failed.startedAt)
        val remote = agents[3]
        assertNull(remote.childThreadId)
        assertEquals(SubagentRemoteChild("env-2", "remote-thread", "Build box"), remote.remoteChild)
        assertFalse("remote tasks are not stopped from the parent row", remote.canStop)
    }

    @Test fun aCaptainsHeldThreadsComeFromItsRecordNotTheirTasks() {
        fun task(id: String, claim: String?, run: String = "run-1") = """{"id":"$id","threadId":"captain","runId":"$run","origin":"app_owned","status":"completed",
            "remoteChild":{"environmentId":"env-2","threadId":"remote-$id","label":"Build box"${claim?.let { ""","claimId":"$it"""" }.orEmpty()}}}"""
        fun claim(id: String) = """{"claimId":"$id","environmentId":"env-2","threadId":"remote-$id","label":"Build box","title":"Fix $id",
            "modelSelection":{"instanceId":"codex","model":"gpt-5"}}"""
        fun projection(linked: String) = fixture("""{"thread":{"id":"captain","createdAt":"2026-12-01T10:00:00.000Z"$linked},
            "runs":[{"id":"run-1","status":"completed"},{"id":"run-0","status":"rolled_back"}],
            "subagents":[${task("plain", null)},${task("held", "held")},${task("returned", "returned")},${task("undone", "undone", "run-0")}]}""")
        val agents = subagents(projection(""","linkedThreads":[${claim("held")},${claim("untasked")},${claim("undone")},{"claimId":"broken"},{"threadId":"x"}]"""))
        assertEquals(listOf("plain", "held", "undone", "linked-thread:untasked", "linked-thread:undone"), agents.map { it.id })
        assertEquals("held", agents[1].remoteChild?.claimId); assertNull(agents[0].remoteChild?.claimId)
        val row = agents[3]
        assertEquals(SubagentRemoteChild("env-2", "remote-untasked", "Build box", "Fix untasked", "untasked"), row.remoteChild)
        assertEquals("captain", row.threadId); assertNull(row.runId); assertEquals("completed", row.status); assertFalse(row.canStop)
        assertEquals("Fix untasked", row.title); assertEquals("gpt-5", row.model); assertEquals("codex", row.providerInstanceId)
        assertEquals("2026-12-01T10:00:00.000Z", row.updatedAt)
        assertEquals("Given back, its tasks go too", listOf("plain"), subagents(projection("")).map { it.id })
    }

    @Test fun subagentsMapWorkflowsAndTolerateMissingOrUnknownFields() {
        val agents = subagents(fixture("""{"subagents":[
          {"id":"node-flow","threadId":"parent","runId":null,"origin":"provider_native","driver":"claudeAgent","childThreadId":"coordinator",
           "nativeTaskRef":{"driver":"claudeAgent","nativeId":"wf","strength":"strong"},"prompt":"","title":"Review","model":null,"status":"running","result":null,
           "updatedAt":"2026-11-12T10:00:00.000Z",
           "workflow":{"name":"review-flow","phases":[{"index":0,"title":"Scan"}],"agents":[
             {"index":0,"label":"Scanner","state":"completed","childThreadId":"scan-child","model":"haiku","phaseIndex":0,"phaseTitle":"Scan","startedAt":1762941600000},
             {"index":1,"label":"Fixer","state":"queued","stopped":true}]}},
          {"id":"","threadId":"parent","status":"running"},
          {"threadId":"parent","status":"running"},
          {"id":"node-minimal"},
          {"id":"node-future","origin":"remote_native","status":"paused","nativeTaskRef":{"nativeId":null},"remoteChild":{"label":"no ids"},"workflow":{}}
        ]}"""))
        assertEquals(listOf("node-flow", "node-minimal", "node-future"), agents.map { it.id })
        val flow = agents[0].workflow!!
        assertEquals("review-flow", flow.name)
        assertEquals(listOf(SubagentWorkflowAgent(0, "Scanner", "completed", "scan-child", "haiku", "Scan"), SubagentWorkflowAgent(1, "Fixer", "queued", stopped = true)), flow.agents)
        assertNull(agents[0].runId); assertFalse("workflow stop is deferred", agents[0].canStop)
        val minimal = agents[1]
        assertEquals(Subagent(id = "node-minimal", threadId = ""), minimal)
        assertFalse(minimal.isActive); assertFalse(minimal.isTerminal); assertFalse(minimal.canStop)
        val future = agents[2]
        assertEquals("remote_native", future.origin); assertEquals("paused", future.status)
        assertEquals(SubagentNativeTaskRef(null, "none"), future.nativeTaskRef)
        assertNull("a remote child without its environment and thread is ignored", future.remoteChild)
        assertEquals(SubagentWorkflow(), future.workflow)
        assertFalse(future.isActive); assertFalse(future.isTerminal)
        assertTrue(subagents(fixture("""{}""")).isEmpty())
        assertTrue(subagents(fixture("""{"subagents":null}""")).isEmpty())
    }

    @Test fun pendingBackgroundUserActionFieldsParseWithNewestTimestampAndTieBreaking() {
        val absent = threadSummary(fixture("""{"pendingBackgroundTasks":[{"taskId":"dev","kind":"command","awaited":true}]}"""))
        assertFalse(absent.backgroundWorkNeedsUserAction)
        assertNull(absent.backgroundWorkUserActionAt)
        assertNull(absent.backgroundWorkUserWaitId)

        val undated = threadSummary(fixture("""{"pendingBackgroundTasks":[{"taskId":"login","kind":"command","awaited":true,"needsUserAction":true}]}"""))
        assertTrue(undated.backgroundWorkNeedsUserAction)
        assertNull(undated.backgroundWorkUserActionAt)
        assertEquals("background:login", undated.backgroundWorkUserWaitId)

        val multi = threadSummary(fixture("""{"pendingBackgroundTasks":[
            {"taskId":"login","kind":"command","awaited":true,"needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:10.000Z"},
            {"taskId":"dev","kind":"command","awaited":true,"needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:20.000Z"},
            {"taskId":"ignored","kind":"command","needsUserAction":"true","needsUserActionAt":"2026-12-07T12:05:00.000Z"},
            {"taskId":"other","kind":"command","needsUserActionAt":"2026-12-07T12:09:00.000Z"}
        ]}"""))
        assertTrue(multi.backgroundWorkNeedsUserAction)
        assertEquals("2026-12-07T12:00:20.000Z", multi.backgroundWorkUserActionAt)
        assertEquals("background:dev@2026-12-07T12:00:20.000Z", multi.backgroundWorkUserWaitId)

        val tied = threadSummary(fixture("""{"pendingBackgroundTasks":[
            {"taskId":"alpha","kind":"command","needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:20.000Z"},
            {"taskId":"zeta","kind":"command","needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:20.000Z"}
        ]}"""))
        assertEquals("background:zeta@2026-12-07T12:00:20.000Z", tied.backgroundWorkUserWaitId)

        val blankTaskId = threadSummary(fixture("""{"pendingBackgroundTasks":[
            {"kind":"command","needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:20.000Z"},
            {"taskId":"   ","kind":"command","needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:20.000Z"}
        ]}"""))
        assertFalse(blankTaskId.backgroundWorkNeedsUserAction)
        assertNull(blankTaskId.backgroundWorkUserActionAt)
        assertNull(blankTaskId.backgroundWorkUserWaitId)

        val unparseable = threadSummary(fixture("""{"pendingBackgroundTasks":[
            {"taskId":"bad","kind":"command","needsUserAction":true,"needsUserActionAt":"not-a-date"},
            {"taskId":"good","kind":"command","needsUserAction":true,"needsUserActionAt":"2026-12-07T12:00:10.000Z"}
        ]}"""))
        assertEquals("2026-12-07T12:00:10.000Z", unparseable.backgroundWorkUserActionAt)
        assertEquals("background:good@2026-12-07T12:00:10.000Z", unparseable.backgroundWorkUserWaitId)
    }

    @Test fun sparseThreadPatchUpdatesOnlyProvidedFieldsAndRecomputesCoupledMonitorWake() {
        val base = threadSummary(fixture("""{
            "id":"t1","projectId":"p1","title":"Original","status":"idle",
            "modelSelection":{"instanceId":"codex","model":"gpt-5.4"},
            "providerInstanceId":"codex",
            "latestRunId":"r1","latestRunCompletedAt":null,"latestRunBackgroundWake":false,
            "pendingBackgroundTasks":[{"taskId":"watch","kind":"monitor"}],
            "lastError":"stale error"
        }"""))
        assertFalse(base.monitorHoldsWakeCompletion)
        assertTrue(base.hasPendingMonitor)

        // Unmodeled-only patch keeps the exact same ThreadSummary instance.
        assertSame(base, applyThreadSummaryPatch(base, fixture("""{"itemCount":7}""")))

        // Flipping latestRunBackgroundWake alone recomputes monitorHoldsWakeCompletion from persisted hasPendingMonitor.
        val woken = applyThreadSummaryPatch(base, fixture("""{"latestRunBackgroundWake":true,"status":"running"}"""))
        assertTrue(woken.latestRunBackgroundWake)
        assertTrue(woken.monitorHoldsWakeCompletion)
        assertEquals("Original", woken.title)
        assertEquals("gpt-5.4", woken.model)
        assertEquals("stale error", woken.lastError)

        // Clearing pendingBackgroundTasks and lastError clears monitorHoldsWakeCompletion and lastError while preserving title.
        val cleared = applyThreadSummaryPatch(woken, fixture("""{
            "pendingBackgroundTasks":[],
            "lastError":null,
            "pendingRuntimeRequest":{"id":"req-1","kind":"user_input","createdAt":"2026-12-08T10:00:00Z","userOnly":true}
        }"""))
        assertFalse(cleared.monitorHoldsWakeCompletion)
        assertFalse(cleared.hasPendingMonitor)
        assertNull(cleared.lastError)
        assertEquals("user_input", cleared.pendingRequestKind)
        assertEquals("req-1", cleared.pendingRequestId)
        assertEquals(true, cleared.pendingRequestUserOnly)

        val requestCleared = applyThreadSummaryPatch(cleared, fixture("""{"pendingRuntimeRequest":null,"title":"Renamed"}"""))
        assertNull(requestCleared.pendingRequestKind)
        assertNull(requestCleared.pendingRequestId)
        assertFalse(requestCleared.pendingRequestUserOnly)
        assertEquals("Renamed", requestCleared.title)
    }

    @Test fun expandedCompactThreadSummaryMatchesUncompactedSemantics() {
        val compact = fixture("""{
            "kind":"snapshot",
            "compactShell":true,
            "ids":["p1","/w","codex","gpt-5.4","t1","run-1"],
            "snapshot":{
                "snapshotSequence":5,
                "projects":[{"id":0,"title":"P","workspaceRoot":1,"createdAt":"2026-10-01T00:00:00Z"}],
                "threads":[{
                    "id":4,"projectId":0,"title":"Compact",
                    "modelSelection":{"instanceId":2,"model":3},
                    "latestRunId":5,
                    "createdAt":"2026-10-01T00:00:00Z"
                }]
            }
        }""")
        val expandedThread = ShellWire.expandStreamItem(compact).obj("snapshot").objects("threads").single()
        val summary = threadSummary(expandedThread)
        assertEquals("t1", summary.id)
        assertEquals("p1", summary.projectId)
        assertEquals("codex", summary.providerInstanceId)
        assertEquals("gpt-5.4", summary.model)
        assertEquals("web", summary.creationSource)
        assertEquals("default", summary.interactionMode)
        assertEquals("2026-10-01T00:00:00Z", summary.updatedAt)
        assertNull("Explicitly expanded null must not synthesize latestRunCompletedAt", summary.latestRunCompletedAt)
        assertTrue(summary.activityRunStartedAtPresent)
        assertTrue(summary.activityRunStatusPresent)
        assertTrue(summary.latestUserAuthoredMessageAtPresent)
    }

    @Test fun parsesAndPatchesThreadGroupAccordingToContract() {
        val maxId = "a".repeat(64)
        val maxName = "N".repeat(80)
        val parsed = threadSummary(fixture("""{
            "id":"t1","projectId":"p1","title":"Grouped",
            "group":{"id":" group_1-a ","name":" Launch week "}
        }"""))
        assertEquals(ThreadGroup("group_1-a", "Launch week"), parsed.group)
        assertEquals(
            ThreadGroup(maxId, maxName),
            threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Max","group":{"id":"$maxId","name":"$maxName"}}""")).group,
        )

        // Malformed, non-object, blank, over-length, and control-character values are ignored.
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Str","group":"launch"}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Arr","group":["g1"]}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Num","group":42}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"BlankId","group":{"id":"   ","name":"Ok"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"BlankName","group":{"id":"ok","name":"   "}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"MissingName","group":{"id":"ok"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"MissingId","group":{"name":"Ok"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Bad id","group":{"id":"bad space","name":"Ok"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"CtrlN","group":{"id":"ok","name":"Bad\nName"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"CtrlTab","group":{"id":"ok","name":"Bad\tName"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"CtrlDel","group":{"id":"ok","name":"Bad\u007fName"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"LongId","group":{"id":"${"a".repeat(65)}","name":"Ok"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"LongName","group":{"id":"ok","name":"${"N".repeat(81)}"}}""")).group)
        assertNull(threadSummary(fixture("""{"id":"t1","projectId":"p1","title":"Null","group":null}""")).group)

        // Sparse patch keeps omitted group, replaces when set, and clears on null.
        val kept = applyThreadSummaryPatch(parsed, fixture("""{"title":"Still grouped"}"""))
        assertEquals(ThreadGroup("group_1-a", "Launch week"), kept.group)

        val updated = applyThreadSummaryPatch(kept, fixture("""{"group":{"id":"g2","name":"Follow-up"}}"""))
        assertEquals(ThreadGroup("g2", "Follow-up"), updated.group)

        val cleared = applyThreadSummaryPatch(updated, fixture("""{"group":null}"""))
        assertNull(cleared.group)
    }

    @Test fun rowsCarryWhatTheCaptainFilterReads() {
        val projection = Json.parseToJsonElement("""{"thread":{"id":"t"},"messages":[
            {"id":"m1","role":"user","text":"a","createdBy":"agent","createdAt":"2026-01-01T09:00:00Z"},{"id":"m2","role":"user","text":"b","createdBy":"user"}],
          "visibleTurnItems":[
            {"position":1,"item":{"id":"i1","type":"user_message","messageId":"m1","createdBy":"user","startedAt":"2026-01-01T10:00:00Z","updatedAt":"2026-01-01T11:00:00Z"}},
            {"position":2,"item":{"id":"i2","type":"user_message","messageId":"m2","updatedAt":"2026-01-01T11:00:00Z"}},
            {"position":3,"item":{"id":"h1","type":"handoff","fromProviderInstanceIds":["codex"],"toProviderInstanceId":"codex","fromModelSelections":[{"model":"a"}],"toModel":"a"}},
            {"position":4,"item":{"id":"h2","type":"handoff","fromProviderInstanceIds":["codex"],"toProviderInstanceId":"codex","fromModelSelections":[{"model":"a"}],"toModel":"b"}},
            {"position":5,"item":{"id":"h3","type":"handoff","fromProviderInstanceIds":["claude","codex"],"toProviderInstanceId":"codex"}},
            {"position":6,"item":{"id":"h4","type":"handoff","fromProviderInstanceIds":[],"toProviderInstanceId":"codex"}}]}""").jsonObject
        val messages = conversationMessages(projection)
        assertEquals("The item's author wins", listOf("user", "user"), messages.map { it.createdBy })
        assertEquals(listOf("2026-01-01T10:00:00Z", "2026-01-01T11:00:00Z"), messages.map { it.itemStartedAt })
        assertEquals(listOf("h2", "h3"), toolActivities(projection).filter { it.handoffChangesModel }.map { it.id })
    }
}
