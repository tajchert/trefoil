package com.tajchert.trefoil.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.tajchert.trefoil.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class OlderSettledListTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val cut = "2026-11-01T00:00:00Z"
    private val older = OlderSettledThreads(cut, olderSettledMillis(cut)!!, counts = mapOf("trefoil" to 30))
    private val threads = listOf(
        ThreadSummary("open", "trefoil", "Polish the Android thread list", "completed"),
        ThreadSummary("recent", "trefoil", "Secure environment storage", settledOverride = "settled", settledAt = "2026-11-06T08:00:00Z"),
        // A held older row (pinned elsewhere, kept by the server) below the cut waits for its page.
        ThreadSummary("held", "trefoil", "Old held thread", settledOverride = "settled", settledAt = "2026-10-01T00:00:00Z"),
    )
    private val state = ClientState(connection = ConnectionStatus.Connected, canWrite = true, projects = listOf(Project("trefoil", "Trefoil")), threads = threads, olderSettled = older)

    @Test fun settledShelfHidesRowsBelowTheFrontierAndCountsTheRest() {
        val sections = olderSettledSections(threadSections(threadShelves(threads)), older, null, threads, ThreadFilter.All, "")
        assertEquals(listOf("recent"), sections.single { it.title == "Settled" }.threads.map { it.id })
        assertEquals(29, older.unloaded(null, threads))
        // A search or another chip leaves the shelf alone.
        assertEquals(threadSections(threadShelves(threads), ThreadFilter.Working), olderSettledSections(threadSections(threadShelves(threads), ThreadFilter.Working), older, null, threads, ThreadFilter.Working, ""))
    }

    @Test fun searchListsHeldRowsBelowTheFrontier() {
        val held = threads.filter { it.id == "held" }
        val sections = olderSettledSections(threadSections(threadShelves(held)), older, null, threads, ThreadFilter.All, "Old held")
        assertEquals(listOf("held"), sections.single { it.title == "Settled" }.threads.map { it.id })
    }

    @Test fun settledShelfStaysWhileOlderThreadsRemainEvenWithNoneHeld() {
        val open = threads.take(1)
        val sections = olderSettledSections(threadSections(threadShelves(open)), older, null, open, ThreadFilter.All, "")
        assertTrue(sections.single { it.title == "Settled" }.threads.isEmpty())
        // A search keeps the shelf with its Load row: unpaged older threads may match.
        assertTrue(olderSettledSections(threadSections(threadShelves(open)), older, null, open, ThreadFilter.All, "query").any { it.title == "Settled" })
        // Servers without the capability: unchanged sections.
        assertEquals(threadSections(threadShelves(open)), olderSettledSections(threadSections(threadShelves(open)), null, null, open, ThreadFilter.All, ""))
    }

    @Test fun loadOlderRowAsksForTheNextPageOfTheShownScope() {
        val asked = mutableListOf<String?>()
        compose.setContent { TrefoilTheme { ThreadList(state, {}, {}, onLoadOlder = { asked += it }) } }
        compose.onNodeWithContentDescription("Settled shelf").performClick()
        compose.onNodeWithText("Old held thread").assertDoesNotExist()
        compose.onNodeWithText("Load older threads").performScrollTo().performClick()
        assertEquals(listOf<String?>(null), asked)
    }

    @Test fun loadOlderRowIsDisabledWhileDisconnectedAndOffersRetryAfterFailure() {
        val asked = mutableListOf<String?>()
        val failed = state.copy(olderSettled = older.copy(pages = mapOf(null to OlderSettledPages(older.frontier(null), OlderSettledStatus.Failed))))
        compose.setContent { TrefoilTheme { ThreadList(failed.copy(connection = ConnectionStatus.Disconnected, canWrite = false), {}, {}, onLoadOlder = { asked += it }) } }
        compose.onNodeWithContentDescription("Settled shelf").performClick()
        compose.onNodeWithText("Couldn't load older threads. Retry").performScrollTo().assertIsNotEnabled().performClick()
        assertTrue(asked.isEmpty())
    }
}
