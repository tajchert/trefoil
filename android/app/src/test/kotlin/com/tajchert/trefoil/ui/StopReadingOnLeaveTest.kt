package com.tajchert.trefoil.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class StopReadingOnLeaveTest {
    @get:Rule val compose = createComposeRule()

    @Test fun leavingAThreadOrClosingStopsOnlyWhatThatThreadShowed() {
        var thread by mutableStateOf("a")
        var messages by mutableStateOf(listOf("a1"))
        var open by mutableStateOf(true)
        val stops = mutableListOf<List<String>>()
        compose.setContent {
            if (open) StopReadingOnLeave(thread, messages, { it }) { matches -> stops += listOf("a1", "a2", "b1").filter(matches) }
        }
        compose.runOnIdle { messages = listOf("a1", "a2") }
        compose.runOnIdle { assertEquals(emptyList<List<String>>(), stops); thread = "b"; messages = listOf("b1") }
        compose.runOnIdle { assertEquals(listOf(listOf("a1", "a2")), stops); open = false }
        compose.runOnIdle { assertEquals(listOf(listOf("a1", "a2"), listOf("b1")), stops) }
    }
}
