package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.withUiOverlays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The narrow state views equal across transcript-only changes, and answer every question their screens ask as the full state does. */
class StateViewsTest {
    private val environment = SavedEnvironment("env", "Env", "https://e.test", "t")
    private val base = ClientState(environment = environment, connection = ConnectionStatus.Connected, canWrite = true, sideChatsSupported = true,
        projects = listOf(Project("p", "Project")), threads = listOf(ThreadSummary("t", "p", "Thread", "running"), ThreadSummary("u", "p", "Other")),
        selectedThreadId = "t", activeRunId = "run", canStop = true, canSteer = true,
        promptSuggestion = null)
    private fun streaming(text: String) = base.copy(messages = listOf(
        ConversationMessage("m0", "user", "Start", runId = "run"), ConversationMessage("m1", "assistant", text, streaming = true, runId = "run")))

    @Test fun textDeltasLeaveBothViewsEqual() {
        assertEquals(streaming("a").composerView(), streaming("ab").composerView())
        assertEquals(streaming("a").threadListView(), streaming("ab").threadListView())
        assertEquals(streaming("a").threadListView(), base.threadListView())
    }

    @Test fun composerViewChangesWithWhatTheComposerShows() {
        assertNotEquals(streaming("a").composerView(), streaming("a").copy(queuedMessages = listOf(QueuedMessage("run", "q", "next"))).composerView())
        assertNotEquals(streaming("a").composerView(), streaming("a").copy(canWrite = false).composerView())
        // From nothing to an assistant message to a user message: the menu's "has conversation" and side-chat availability.
        assertNotEquals(base.composerView(), base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))).composerView())
        assertNotEquals(base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))).composerView(), streaming("a").composerView())
    }

    @Test fun composerHelpersAnswerAsOnTheFullState() {
        val states = listOf(base, streaming("a"), base.copy(messages = listOf(ConversationMessage("a", "assistant", "hi"))),
            streaming("a").copy(activeRunId = null, canStop = false, canSteer = false), streaming("a").copy(canWrite = false))
        states.forEach { full ->
            val view = full.composerView()
            listOf(false, true).forEach { draft ->
                assertEquals(sideChatsAvailable(full, draft), sideChatsAvailable(view, draft))
                assertEquals(sideChatQuestion("/side why?", full, draft), sideChatQuestion("/side why?", view, draft))
                assertEquals(resolveComposerButton(full, draft, "text", false, false), resolveComposerButton(view, draft, "text", false, false))
                assertEquals(composerPlaceholder(full, draft), composerPlaceholder(view, draft))
                assertEquals(promptSuggestionCandidate(full, draft, "", false, true, emptySet()), promptSuggestionCandidate(view, draft, "", false, true, emptySet()))
            }
            assertEquals(full.threadBusy, view.threadBusy)
            assertEquals(full.messages.isNotEmpty(), view.messages.isNotEmpty())
            assertEquals(composerModelPickerAvailable(full), composerModelPickerAvailable(view))
        }
    }

    @Test fun overlaysKeepTheSameInstanceWhenNothingApplies() {
        val state = streaming("a")
        assertSame(state, withUiOverlays(state, null, false))
        assertEquals(state.copy(error = "Nope"), withUiOverlays(state, "Nope", false))
        assertEquals(state.copy(busy = true), withUiOverlays(state, null, true))
        assertEquals("Server", withUiOverlays(state.copy(error = "Server"), null, true).error)
    }

    @Test fun threadListModelMatchesTheStepByStepDerivation() {
        val now = java.time.Instant.parse("2026-12-18T12:00:00Z").toEpochMilli()
        val threads = (0 until 40).map { i ->
            ThreadSummary("t$i", if (i % 3 == 0) "p" else "q", "Thread $i", if (i % 5 == 0) "running" else "idle",
                updatedAt = "2026-12-${(i % 17 + 1).toString().padStart(2, '0')}T10:00:00Z", branch = "feat/b$i", latestMessage = "message $i",
                pinnedAt = if (i % 11 == 0) "2026-12-01T00:00:00Z" else null, archived = i % 13 == 0, pendingRequestKind = if (i % 7 == 0) "approval" else null)
        }
        val projects = listOf(Project("p", "Alpha"), Project("q", "Beta")).associateBy { it.id }
        listOf(null, "p").forEach { projectId ->
            listOf("", "  thread 1 ", "alpha", "feat/b2").forEach { query ->
                ThreadFilter.entries.forEach { filter ->
                    val model = threadListModel(ThreadListInputs(threads, "env", projects, projectId, query, filter, now, null))
                    val listed = threadListRows(threads, "env")
                    val inProject = listed.filter { projectId == null || it.projectId == projectId }
                    val filtered = inProject.filter { thread -> query.isBlank() || listOf(thread.title, thread.latestMessage, projects[thread.projectId]?.title.orEmpty(), thread.branch.orEmpty()).any { it.contains(query.trim(), ignoreCase = true) } }
                    val shelves = threadShelves(filtered, now)
                    assertEquals(olderSettledSections(threadSections(shelves, filter), null, projectId, threads, filter, query), model.sections)
                    assertEquals(threadFilterCounts(shelves), model.counts)
                    assertEquals(0, model.olderUnloaded)
                }
            }
        }
    }
}
