package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.core.model.ProviderRetry
import com.tajchert.trefoil.core.model.ToolActivity
import org.junit.Assert.*
import org.junit.Test

class WorkLogPresentationTest {
    private var next = 0
    private fun command(input: String = "./gradlew test", status: String = "completed", exitCode: Int? = 0, output: String? = null) =
        ToolActivity("c${next++}", "Command", kind = "command_execution", status = status, input = input, exitCode = exitCode, output = output)
    private fun read(path: String = "/repo/a.kt") = ToolActivity("r${next++}", "Read $path", kind = "dynamic_tool", status = "completed", input = """{"file_path":"$path"}""")
    private fun edit(file: String? = "a.kt") = ToolActivity("e${next++}", "File change", kind = "file_change", status = "completed", fileName = file)
    private fun thought(text: String = "Checking the build.") = ToolActivity("t${next++}", "reasoning", kind = "reasoning", status = "completed", detail = text)
    private fun preview(status: String = "completed", output: String? = null) =
        ToolActivity("p${next++}", "mcp__t3-code__html_preview", kind = "dynamic_tool", status = status, output = output)
    private fun search(pattern: String = "needle") = ToolActivity("s${next++}", "file search", kind = "file_search", status = "completed", input = pattern)
    private fun tool(title: String = "Skill: deploy") = ToolActivity("o${next++}", title, kind = "dynamic_tool", status = "completed")

    @Test fun summaryNamesBucketsInFirstSeenOrderAndDropsReasoning() {
        assertEquals("Ran 1 command and read 2 files", summarizeWorkGroup(listOf(thought(), command(), read(), read("/repo/b.kt"))).label)
        assertEquals(WorkIcon.Mixed, summarizeWorkGroup(listOf(command(), read())).icon)
        assertEquals("Read 2 files", summarizeWorkGroup(listOf(read(), thought(), read("/b"))).label)
        assertEquals(WorkIcon.Read, summarizeWorkGroup(listOf(read(), read("/b"))).icon)
    }

    @Test fun reasoningOnlyGroupsAreThoughts() {
        assertEquals(WorkGroupSummary("Thought", WorkIcon.Reasoning, false), summarizeWorkGroup(listOf(thought())))
        assertEquals("Thought (×2)", summarizeWorkGroup(listOf(thought(), thought())).label)
    }

    @Test fun summaryNamesThreeKindsAndOtherwiseTheTopTwo() {
        assertEquals("Read 1 file, searched code 1 time, and used 1 tool", summarizeWorkGroup(listOf(read(), search(), tool())).label)
        // read (1), command (0), search (1), other (2): command plus first priority-1 bucket win, rest are "other actions".
        assertEquals("Read 1 file, ran 1 command, and performed 2 other actions",
            summarizeWorkGroup(listOf(read(), command(), search(), tool())).label)
        assertEquals("Ran 2 commands and changed 1 file", summarizeWorkGroup(listOf(command(), edit(), command(), edit())).label)
        assertEquals("Searched code 1 time and used 1 tool", summarizeWorkGroup(listOf(search(), tool())).label)
    }

    @Test fun editsCountDistinctFiles() {
        assertEquals("Changed 2 files", summarizeWorkGroup(listOf(edit("a.kt"), edit("a.kt"), edit("b.kt"))).label)
        assertEquals("Changed 2 files", summarizeWorkGroup(listOf(edit("a.kt"), edit(null))).label)
        assertEquals("Changed 1 file", singleWorkLabel(edit("a.kt")))
        assertEquals(WorkIcon.Edit, summarizeWorkGroup(listOf(edit("a.kt"), edit("b.kt"))).icon)
    }

    @Test fun editsAndCommandsThatDidNotHappenAreNotCounted() {
        fun edit(file: String, status: String) = edit(file).copy(status = status)
        fun label(vararg activities: ToolActivity) = summarizeWorkGroup(activities.toList()).label
        assertEquals("Tried to change 2 files", label(edit("a", "failed"), edit("b", "declined"), edit("a", "failed")))
        assertEquals("Changed 1 file", label(edit("a", "failed"), edit("b", "failed"), edit("a", "completed")))
        assertEquals("Changed 3 files", label(edit("a", "running"), edit("b", "stopped"), edit("c", "")))
        assertEquals("Tried to change 1 file", singleWorkLabel(edit("a", "failed")))
        assertEquals("Tried to change 1 file", label(edit("a", "stopped").copy(toolNonExecutionKind = "awaiting-approval")))
        assertEquals("Tried to run 1 command", label(command(status = "failed", exitCode = null).copy(toolNonExecutionKind = "user-rejected")))
        assertEquals("Ran 1 command", label(command(status = "failed", exitCode = 1), command(status = "declined", exitCode = null)))
        assertTrue(summarizeWorkGroup(listOf(edit("a", "failed"))).hasFailure)
    }

    @Test fun htmlPreviewPhrasingFollowsCompletedCalls() {
        assertEquals("Previewed 2 HTML pages", summarizeWorkGroup(listOf(preview(), preview())).label)
        assertEquals("Previewed 1 HTML page", summarizeWorkGroup(listOf(preview(), preview("failed"))).label)
        assertEquals("Tried to preview 1 HTML page", summarizeWorkGroup(listOf(preview("failed"), thought())).label)
        assertEquals("Tried to preview 1 HTML page", summarizeWorkGroup(listOf(preview(output = """{"isError":true,"content":[]}"""))).label)
        assertEquals(WorkIcon.Html, summarizeWorkGroup(listOf(preview(), preview())).icon)
        assertEquals("Previewed an HTML page", singleWorkLabel(preview()))
        assertEquals("Failed to preview an HTML page", singleWorkLabel(preview("failed")))
        assertEquals("Previewing an HTML page", liveWorkLabel(preview("running")))
        assertEquals("Rendered an HTML page", workEntryLabel(ToolActivity("h", "html_render", kind = "dynamic_tool", status = "completed")))
    }

    @Test fun groupFailureIsReportedForAccessibility() {
        assertTrue(summarizeWorkGroup(listOf(command(exitCode = 2), read())).hasFailure)
        assertFalse(summarizeWorkGroup(listOf(command(), read())).hasFailure)
    }

    private fun retried(status: String, retry: ProviderRetry?) = ToolActivity("x", "Provider error", kind = "error", status = status, failure = "Overloaded.", providerRetry = retry)

    @Test fun providerRetryLabels() {
        fun label(status: String, retry: ProviderRetry?) = retried(status, retry).let { activity ->
            workEntryLabel(activity).also { assertEquals(it, singleWorkLabel(activity)); assertEquals(it, liveWorkLabel(activity)) }
        }
        assertEquals("Provider error", label("failed", null))
        assertEquals("Retrying provider (2)", label("running", ProviderRetry(2)))
        assertEquals("Retrying provider (2/5)", label("running", ProviderRetry(2, 5)))
        assertEquals("Provider recovered (1/5 retry)", label("completed", ProviderRetry(1, 5)))
        assertEquals("Provider recovered (2 retries)", label("completed", ProviderRetry(2)))
        assertEquals("Provider error after 5/5 retries", label("failed", ProviderRetry(5, 5)))
        assertEquals("Usage limit reached after 1 retry", label("failed", ProviderRetry(1, usageLimit = true)))
        assertEquals("Provider retry stopped (2/5)", label("interrupted", ProviderRetry(2, 5)))
    }

    @Test fun onlyAFailedProviderRetryIsAFailure() {
        for (status in listOf("running", "completed", "interrupted", "cancelled")) retried(status, ProviderRetry(2)).let {
            assertFalse(status, it.severeFailure); assertFalse(status, it.displayFailure)
        }
        for (activity in listOf(retried("failed", ProviderRetry(2)), retried("completed", null))) {
            assertTrue(activity.severeFailure); assertTrue(activity.displayFailure)
        }
    }

    @Test fun runningProviderRetrySaysHowLongItWaits() {
        fun text(delay: Long?, status: String = "running") = retried(status, ProviderRetry(2, delayMillis = delay)).failureText
        assertEquals("Overloaded.", text(null))
        assertEquals("Overloaded.", text(0))
        assertEquals("Overloaded.", text(1500, "completed"))
        assertEquals("Overloaded. Waiting 500ms before retry.", text(500))
        assertEquals("Overloaded. Waiting 1.5s before retry.", text(1500))
        assertEquals("Overloaded. Waiting 1200s before retry.", text(1_200_000))
        assertEquals("Overloaded.", retried("failed", null).failureText)
    }

    @Test fun displayFailureRules() {
        assertTrue(command(status = "failed", exitCode = null).displayFailure)
        assertTrue(command(status = "declined", exitCode = null).displayFailure)
        assertTrue(command(exitCode = 1).displayFailure)
        // The exit code outranks failure-looking output text.
        assertFalse(command(exitCode = 0, output = "grep: x: No such file or directory").displayFailure)
        assertTrue(command(exitCode = null, output = "zsh: command not found: foo").displayFailure)
        assertTrue(command(exitCode = null, output = "Process exited with exit code 3").displayFailure)
        assertFalse(command(exitCode = null, output = "exit code 0").displayFailure)
        // The server's own verdict outranks the scan: this output only quotes an error.
        assertFalse(command(exitCode = null, output = "log: command not found").copy(outputIndicatesFailure = false).displayFailure)
        assertTrue(ToolActivity("x", "Command", kind = "command_execution", status = "completed", outputIndicatesFailure = true).displayFailure)
        assertTrue(ToolActivity("x", "Tool", kind = "dynamic_tool", status = "completed", failure = "Boom").displayFailure)
        assertTrue(ToolActivity("x", "Error", kind = "error").displayFailure)
        for (status in listOf("cancelled", "interrupted", "stopped", "canceled", "running", "completed"))
            assertFalse(status, command(status = status, exitCode = null).displayFailure)
        // Reasoning prose is never scanned for failure phrases.
        assertFalse(thought("The file not found case is expected, exit code 2 too.").displayFailure)
        assertTrue(preview(output = """[{"type":"text","text":"{\"isError\":true}"}]""").displayFailure)
        assertFalse(preview(output = """{"content":[{"type":"text","text":"ok"}]}""").displayFailure)
    }

    @Test fun emptyStructuredContentDoesNotHideAFailedT3Result() {
        val failure = """{"type":"text","text":"{\"_tag\":\"OrchestratorMcpFailure\"}"}"""
        listOf("{}", "[]", "null").forEach { empty ->
            assertTrue(empty, preview(output = """{"structuredContent":$empty,"content":[$failure]}""").displayFailure)
        }
    }

    @Test fun oversizedT3FailureResultsAreStillDetected() {
        val filler = "x".repeat(60_000)
        // Trailing flag (typical MCP envelope), leading flag, string-escaped flag, and an error `_tag`.
        assertTrue(preview(output = """{"content":[{"type":"text","text":"$filler"}],"isError":true}""").displayFailure)
        assertTrue(preview(output = """{"isError":true,"content":[{"type":"text","text":"$filler"}]}""").displayFailure)
        assertTrue(preview(output = """[{"type":"text","text":"{\"is_error\":true,\"pad\":\"$filler\"}"}]""").displayFailure)
        assertTrue(preview(output = """{"pad":"$filler","_tag":"PreviewError"}""").displayFailure)
        assertTrue(preview(status = "completed", output = """{"pad":"$filler","isError":true}""").let { singleWorkLabel(it) } == "Failed to preview an HTML page")
        // Large successful results stay successful.
        assertFalse(preview(output = """{"content":[{"type":"text","text":"$filler"}],"isError":false}""").displayFailure)
        assertFalse(preview(output = """{"content":[{"type":"text","text":"$filler"}]}""").displayFailure)
        // Failure-looking fields inside the payload are data, not the envelope's verdict.
        assertFalse(preview(output = """{"isError":false,"structuredContent":{"value":{"_tag":"SyntaxError"}},"pad":"$filler"}""").displayFailure)
        assertFalse(preview(output = """{"isError":false,"pad":"$filler","structuredContent":{"value":{"_tag":"SyntaxError","isError":true}}}""").displayFailure)
        assertFalse(preview(output = """{"content":[{"type":"text","text":"$filler \"isError\":true"}],"isError":false}""").displayFailure)
    }

    @Test fun commandProgramNameSkipsProcessWrappersAndTheirValues() {
        for (command in listOf("stdbuf -o L rg x", "stdbuf -oL rg x", "setsid -f rg x", "caffeinate -i -t 60 rg x", "ionice -c 3 -n 7 rg x", "nice -n 10 rg x")) {
            assertEquals(command, "rg", commandProgramName(command))
        }
    }

    @Test fun scheduledTaskCallsSayWhetherTheyCreateOrUpdate() {
        fun schedule(input: String?) = ToolActivity("t", "mcp__t3-code__schedule_task", kind = "dynamic_tool", status = "completed", input = input)
        assertEquals("Scheduled a task", workEntryLabel(schedule("""{"prompt":"x"}""")))
        assertEquals("Scheduled a task", workEntryLabel(schedule(null)))
        assertEquals("Updated a scheduled task", workEntryLabel(schedule("""{"scheduledTaskId":"s1"}""")))
        assertEquals("Updated a scheduled task", workEntryLabel(schedule("""{"args":{"scheduledTaskId":"s1"}}""")))
        assertEquals("Listed scheduled tasks", workEntryLabel(ToolActivity("l", "mcp__t3-code__list_scheduled_tasks", kind = "dynamic_tool", status = "completed")))
    }

    @Test fun captainToolsHaveTheirOwnLabels() {
        fun call(name: String, status: String = "completed", input: String? = null) =
            ToolActivity("t", "mcp__t3-code__$name", kind = "dynamic_tool", status = status, input = input)
        assertEquals("Updated its status", workEntryLabel(call("user_status_update")))
        assertEquals("Sending a message", liveWorkLabel(call("message_user", "running")))
        assertEquals("Failed to send a message", singleWorkLabel(call("message_user", "failed")))
        assertEquals("Took over a thread", workEntryLabel(call("t3_captain_thread", input = """{"action":"take_over","threadId":"a"}""")))
        assertEquals("Gave back a thread", workEntryLabel(call("t3_captain_thread", input = """{"action":"give_back","threadId":"a"}""")))
        assertEquals("Giving back a thread", liveWorkLabel(call("t3_captain_thread", "running", """{"args":{"action":"give_back"}}""")))
        assertEquals("Took over a thread", workEntryLabel(call("t3_captain_thread")))
        assertEquals("Updated T3 thread metadata", workEntryLabel(call("t3_thread_captain_claim")))
        assertEquals("Updating T3 thread metadata", liveWorkLabel(call("t3_thread_captain_claim", "running")))
    }

    @Test fun commandProgramNameSkipsNavigationEnvAndWrappers() {
        assertEquals("gradlew", commandProgramName("cd /x; FOO=1 ./gradlew test"))
        assertEquals("npm", commandProgramName("cd app && npm test"))
        assertEquals("git", commandProgramName("/bin/zsh -lc \"cd /repo && git status --short\""))
        assertEquals("python3", commandProgramName("sudo -E env A=b /usr/bin/python3 script.py | tail -5"))
        assertEquals("rg", commandProgramName("rg 'a|b' src"))
        assertNull(commandProgramName("cd /x"))
        assertNull(commandProgramName("echo 'unbalanced"))
        assertEquals("Running gradlew", liveWorkLabel(command(input = "cd /x; FOO=1 ./gradlew test", status = "running", exitCode = null)))
        assertEquals("Running command", liveWorkLabel(command(input = "cd /x", status = "running", exitCode = null)))
    }

    @Test fun commandDisplayTextDropsSingleScriptShellWrapper() {
        assertEquals("cd /repo && git status", commandDisplayText("bash -lc 'cd /repo && git status'"))
        assertEquals("bash -lc 'echo hi' extra", commandDisplayText("bash -lc 'echo hi' extra"))
        assertEquals("echo ␛[0m", commandDisplayText("echo \u001b[0m"))
        assertEquals("Ran git status", workEntryLabel(command(input = "/bin/zsh -lc \"cd /repo && git status\"")))
    }

    @Test fun commandRowsPreferTheDescriptionThenTheDerivedLabelThenTheCommand() {
        assertEquals("Run the unit tests", workEntryLabel(command().copy(description = " Run the\nunit tests ")))
        assertEquals("Run the unit tests", singleWorkLabel(command().copy(description = "Run the unit tests")))
        assertEquals("Read B.kt", workEntryLabel(command(input = "cd /x && sed -n 1,9p a/B.kt").copy(description = " ")))
        assertEquals("Ran gradlew test", singleWorkLabel(command()))
        assertEquals("cat 'open", workEntryLabel(command(input = "cat 'open")))
    }

    @Test fun failedCommandsClaimOnlyTheProgram() {
        val read = command(input = "cat missing.txt", exitCode = 1)
        assertEquals("Ran cat", workEntryLabel(read))
        assertEquals(WorkIcon.Command, workEntryIcon(read))
        assertEquals("Ran 1 command", summarizeWorkGroup(listOf(read)).label)
        assertEquals("Ran cat", workEntryLabel(command(input = "cat missing.txt", status = "failed", exitCode = null)))
        val noMatch = command(input = "grep foo a.txt", exitCode = 1)
        assertEquals("Searched “foo” in a.txt", workEntryLabel(noMatch))
        assertEquals(WorkIcon.CodeSearch, workEntryIcon(noMatch))
        val broken = command(input = "grep foo missing.txt", exitCode = 2)
        assertEquals("Ran grep", workEntryLabel(broken))
        assertEquals("Ran 1 command", summarizeWorkGroup(listOf(broken)).label)
        assertEquals("Ran gradlew test", workEntryLabel(command(exitCode = 1)))
        assertEquals("Check the notes", workEntryLabel(read.copy(description = "Check the notes")))
    }

    @Test fun commandsWithoutAnOutcomeShowTheCommand() {
        val stale = command(input = "cat a.txt", status = "running", exitCode = null)
        assertEquals("cat a.txt", workEntryLabel(stale))
        assertEquals("cat a.txt", singleWorkLabel(stale))
        assertEquals("Ran 1 command", summarizeWorkGroup(listOf(stale)).label)
        assertEquals("Check the notes", workEntryLabel(stale.copy(description = "Check the notes")))
    }

    @Test fun commandsThatDidNotRunAreNotLabelledAsDone() {
        assertEquals("Declined cat", workEntryLabel(command(input = "cat a.txt", status = "declined", exitCode = null)))
        assertEquals("Stopped gradlew", singleWorkLabel(command(status = "interrupted", exitCode = null)))
        assertEquals("Tried to run 1 command", summarizeWorkGroup(listOf(command(input = "cat a.txt", status = "declined", exitCode = null))).label)
    }

    @Test fun liveCommandsShowTheDescriptionButKeepAFailureVerb() {
        val running = command(status = "running", exitCode = null).copy(description = "Run the unit tests")
        assertEquals("Run the unit tests", liveWorkLabel(running))
        assertEquals("Running gradlew", liveWorkLabel(running.copy(description = null)))
        assertEquals("Failed gradlew", liveWorkLabel(running.copy(status = "failed")))
        assertEquals("Declined gradlew", liveWorkLabel(running.copy(status = "declined")))
        assertEquals("Stopped gradlew", liveWorkLabel(running.copy(status = "stopped")))
    }

    @Test fun readAndSearchCommandsCountAsReadsAndSearches() {
        val read = command(input = "cat a.txt")
        val search = command(input = "rg foo src")
        assertEquals(WorkIcon.Read, workEntryIcon(read))
        assertEquals(WorkIcon.CodeSearch, workEntryIcon(search))
        assertEquals(WorkIcon.Command, workEntryIcon(command(input = "cat a.txt > b.txt")))
        assertEquals("Read 1 file and searched code 1 time", summarizeWorkGroup(listOf(read, search)).label)
        assertEquals("Read 1 file and ran 3 commands", summarizeWorkGroup(listOf(read, command(), command(), command())).label)
        // The description names the row; the command still decides the bucket.
        assertEquals("Read 2 files", summarizeWorkGroup(listOf(read, read.copy(description = "Check the notes"))).label)
    }

    @Test fun entryLabelsAndIcons() {
        assertEquals("Read /repo/a.kt", workEntryLabel(read()))
        assertEquals("Read /repo/b.kt", workEntryLabel(ToolActivity("r", "Read", kind = "dynamic_tool", input = """{"file_path":"/repo/b.kt"}""")))
        assertEquals("Read file", workEntryLabel(ToolActivity("r", "read_file", kind = "dynamic_tool")))
        assertEquals("a.kt", workEntryLabel(edit("a.kt")))
        assertEquals("Searched needle", workEntryLabel(search()))
        assertEquals("Skill: deploy", workEntryLabel(tool()))
        assertEquals("Checking the build.", workEntryLabel(thought("Checking the build. Then tests.")))
        assertEquals("Checking the build.", singleWorkLabel(thought("Checking the build. Then tests.")))
        assertEquals(WorkIcon.Command, workEntryIcon(command()))
        assertEquals(WorkIcon.Read, workEntryIcon(read()))
        assertEquals(WorkIcon.Edit, workEntryIcon(edit()))
        assertEquals(WorkIcon.CodeSearch, workEntryIcon(search()))
        assertEquals(WorkIcon.CodeSearch, workEntryIcon(ToolActivity("g", "Searched foo in src", kind = "dynamic_tool")))
        assertEquals(WorkIcon.WebSearch, workEntryIcon(ToolActivity("w", "web search", kind = "web_search")))
        assertEquals(WorkIcon.Html, workEntryIcon(preview()))
        assertEquals(WorkIcon.Reasoning, workEntryIcon(thought()))
        assertEquals(WorkIcon.Error, workEntryIcon(ToolActivity("x", "Error", kind = "error")))
        assertEquals(WorkIcon.Agent, workEntryIcon(ToolActivity("a", "Agent", kind = "subagent")))
        assertEquals(WorkIcon.Other, workEntryIcon(tool()))
    }

    @Test fun commandAndSearchLabelsAreSingleLineAndCapped() {
        val multiline = command(input = "git commit -m \"one\n\n  two\"\t&& echo   done")
        assertEquals("git commit -m \"one two\" && echo done", commandDisplayText(multiline.input!!))
        assertEquals("Ran git commit", workEntryLabel(multiline))
        val long = command(input = "echo '" + "word ".repeat(100))
        val label = workEntryLabel(long)
        assertEquals(maxLabelLength, label.length)
        assertTrue(label.endsWith("…"))
        assertFalse(label.contains('\n'))
        assertEquals(label, singleWorkLabel(long))
        val query = ToolActivity("s", "file search", kind = "file_search", status = "completed", input = "first line\n   second\tline " + "x".repeat(400))
        val searched = workEntryLabel(query)
        assertTrue(searched.startsWith("Searched first line second line xxx"))
        assertEquals(maxLabelLength, searched.length)
        assertEquals(maxLabelLength, boundedLabel("a ".repeat(500)).length)
        val webSearch = singleWorkLabel(ToolActivity("w", "first line\nsecond line " + "x".repeat(400), kind = "web_search", status = "completed"))
        assertEquals(maxLabelLength, webSearch.length)
        assertTrue(webSearch.startsWith("first line second line xxx"))
        // An emoji straddling the cut is dropped whole, never split into a lone surrogate.
        val emoji = boundedLabel("a".repeat(maxLabelLength - 2) + "\uD83D\uDE00bb")
        assertEquals("a".repeat(maxLabelLength - 2) + "…", emoji)
        assertTrue(emoji.none { it.isSurrogate() })
        assertEquals("short label", boundedLabel("  short \n label ".replace("short \n label", "short   label")))
    }

    @Test fun aRunningItemThatCompletesChangesItsLabelAndIcon() {
        val running = ToolActivity("d", "Run", kind = "dynamic_tool", status = "running")
        val done = running.copy(title = "Read /repo/a.kt", status = "completed")
        assertNotEquals(workEntryLabel(running), workEntryLabel(done))
        assertEquals("Read /repo/a.kt", workEntryLabel(done))
        assertNotEquals(workEntryIcon(running), workEntryIcon(done))
        assertEquals(WorkIcon.Read, workEntryIcon(done))
        // The live label hands over to the settled one for a T3 tool, and a failed result flips it again.
        val previewing = preview("running")
        assertEquals("Previewing an HTML page", liveWorkLabel(previewing))
        assertEquals("Previewed an HTML page", singleWorkLabel(previewing.copy(status = "completed")))
        assertEquals("Failed to preview an HTML page", singleWorkLabel(previewing.copy(status = "completed", output = """{"isError":true}""")))
    }

    @Test fun liveLabelForReasoningUsesThoughtLineOrThinking() {
        assertEquals("Thinking", liveWorkLabel(ToolActivity("t", "reasoning", kind = "reasoning", status = "running")))
        assertEquals("Planning", liveWorkLabel(ToolActivity("t", "reasoning", kind = "reasoning", status = "running", detail = "**Planning**\nLong text.")))
    }

    @Test fun thoughtPreviewPortsLiveThoughtLine() {
        assertEquals("Inspecting the timeline", thoughtPreview("**Inspecting the timeline**\n\nI will read the file. Then more."))
        assertEquals("I will read ConversationTimeline.kt first.", thoughtPreview("I will read `ConversationTimeline.kt` first. Then the tests."))
        assertEquals("See docs and bold text", thoughtPreview("- See [docs](https://x.test) and **bold** _text_"))
        assertEquals("No sentence end", thoughtPreview("  No   sentence\nend  "))
        assertEquals("", thoughtPreview("   "))
    }

    @Test fun visibilityAndImages() {
        assertFalse(thought("  ").visibleInGroup())
        assertTrue(thought().visibleInGroup())
        assertTrue(command(status = "running", exitCode = null).visibleInGroup())
        assertTrue(command(status = "inProgress", exitCode = null).visibleInGroup())
        assertTrue(ToolActivity("a", "Approve", kind = "approval_request", status = "pending").visibleInGroup())
        assertTrue(ToolActivity("u", "Question", kind = "user_input_request", status = "pending").visibleInGroup())
        assertTrue(thought("  ").copy(outputOmitted = true).visibleInGroup())
        assertTrue(thought("  ").copy(detailsOmitted = true).visibleInGroup())
        val image = RemoteFileReference(path = "/tmp/a.png", fileName = "a.png")
        val viewed = ToolActivity("v", "Read /tmp/a.png", kind = "dynamic_tool", images = listOf(image))
        assertEquals(listOf(image), viewedImages(listOf(viewed, viewed.copy(id = "v2"), command())))
    }

    @Test fun systemNoticesReadTheirMessageAndWarnUnlessInfo() {
        val message = "The RevenueCat MCP server is not logged in. Run `codex mcp login RevenueCat`."
        val warning = ToolActivity("n", "MCP server RevenueCat failed to start", detail = message, kind = "system_notice", status = "completed")
        assertEquals(message, singleWorkLabel(warning))
        assertEquals(message, workEntryLabel(warning))
        assertTrue(warning.isWarningNotice)
        assertFalse(warning.copy(noticeLevel = "info").isWarningNotice)
        assertTrue(warning.copy(noticeLevel = "warning").isWarningNotice)
        assertFalse(command().isWarningNotice)
        assertEquals("MCP server RevenueCat failed to start", singleWorkLabel(warning.copy(detail = " ")))
    }
}
