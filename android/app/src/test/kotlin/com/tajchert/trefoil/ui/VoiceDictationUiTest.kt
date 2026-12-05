package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.voice.Transcript
import com.tajchert.trefoil.voice.VoiceSettings
import org.junit.Assert.*
import org.junit.Test

class VoiceDictationUiTest {
    @Test fun targetsRoundTripIncludingSeparatorsInIds() {
        val keys = listOf(ComposerDraftKey.Reply("env:1", "thread/ä 2"), ComposerDraftKey.NewThread("e", "p:x"))
        keys.forEach { assertEquals(it, parseDictationTarget(it.dictationTarget())) }
        assertNotEquals(ComposerDraftKey.Reply("e", "p").dictationTarget(), ComposerDraftKey.NewThread("e", "p").dictationTarget())
    }

    @Test fun malformedTargetsParseToNull() {
        listOf("", "reply", "reply:e", "reply::t", "reply:e:", "other:e:t", "reply:e:t:extra", "reply:%zz:t").forEach {
            assertNull(it, parseDictationTarget(it))
        }
    }

    @Test fun insertsGoToTheNewestComposerForTheTargetAndUnregister() {
        val inserts = DictationInserts()
        val got = mutableListOf<String>()
        val removeFirst = inserts.register("t") { got += "first:$it"; true }
        val removeSecond = inserts.register("t") { got += "second:$it"; true }
        assertTrue(inserts.deliver(Transcript("t", "a")))
        removeSecond()
        assertTrue(inserts.deliver(Transcript("t", "b")))
        removeFirst()
        assertFalse(inserts.deliver(Transcript("t", "c")))
        assertFalse(inserts.deliver(Transcript("other", "d")))
        assertEquals(listOf("second:a", "first:b"), got)
    }

    @Test fun routeFallsBackToTheStoredDraftWhenNoComposerIsOnScreen() {
        val key = ComposerDraftKey.Reply("e", "t")
        val drafts = mutableMapOf<ComposerDraftKey, String>(key to "Fix the")
        val routed = routeTranscript(Transcript(key.dictationTarget(), "parser"), DictationInserts(), { drafts[it] }, { k, v -> drafts[k] = v })
        assertTrue(routed)
        assertEquals(insertTranscript("Fix the", 7, 7, "parser").first, drafts[key])
    }

    @Test fun routePrefersTheComposerOnScreenAndIgnoresBlankOrUnknownTargets() {
        val inserts = DictationInserts()
        val key = ComposerDraftKey.NewThread("e", "p")
        var inserted: String? = null
        inserts.register(key.dictationTarget()) { inserted = it; true }
        val drafts = mutableMapOf<ComposerDraftKey, String>()
        assertTrue(routeTranscript(Transcript(key.dictationTarget(), "hello"), inserts, { drafts[it] }, { k, v -> drafts[k] = v }))
        assertEquals("hello", inserted)
        assertTrue(routeTranscript(Transcript("bogus", "  "), inserts, { drafts[it] }, { k, v -> drafts[k] = v }))
        assertFalse(routeTranscript(Transcript("bogus", "text"), inserts, { drafts[it] }, { k, v -> drafts[k] = v }))
        assertTrue(drafts.isEmpty())
    }

    private val state = ClientState(
        projects = listOf(Project("p1", "trefoil")),
        threads = listOf(ThreadSummary("t1", "p1", "Voice input", branch = "feat/voice"), ThreadSummary("t2", "p1", "Other")),
        selectedThreadId = "t1",
        messages = listOf(
            ConversationMessage("m1", "user", "Rename DictationInserts"),
            ConversationMessage("m2", "assistant", " "),
            ConversationMessage("m3", "assistant", "Done in VoiceDictationUi.kt"),
        ),
        checkpoints = listOf(
            ThreadCheckpoint("c1", 1, CheckpointStatus.Ready, listOf(CheckpointFile("a.kt", "modified", 1, 0), CheckpointFile("b.kt", "added", 2, 0))),
            ThreadCheckpoint("c2", 2, CheckpointStatus.Ready, listOf(CheckpointFile("b.kt", "modified", 1, 1), CheckpointFile("c.kt", "added", 3, 0))),
        ),
    )

    @Test fun replyHintsUseTheSelectedThreadNewestFirst() {
        val input = dictationHintInput(state, ComposerDraftKey.Reply("e", "t1"), "Then ")
        assertEquals("trefoil", input.projectTitle)
        assertEquals("Voice input", input.threadTitle)
        assertEquals("feat/voice", input.branch)
        assertEquals(listOf("Done in VoiceDictationUi.kt", "Rename DictationInserts"), input.recentMessages)
        assertEquals(listOf("b.kt", "c.kt", "a.kt"), input.filePaths)
        assertEquals("Then ", input.draftBeforeCursor)
    }

    @Test fun hintsForAnotherThreadOrANewThreadCarryNoConversation() {
        val other = dictationHintInput(state, ComposerDraftKey.Reply("e", "t2"), "")
        assertEquals("Other", other.threadTitle)
        assertTrue(other.recentMessages.isEmpty() && other.filePaths.isEmpty())
        val fresh = dictationHintInput(state, ComposerDraftKey.NewThread("e", "p1"), "x")
        assertEquals(TranscriptionHintInput(projectTitle = "trefoil", draftBeforeCursor = "x"), fresh)
    }

    @Test fun promptIsSkippedWithoutBuildingHintsWhenHintsAreOff() {
        assertNull(dictationPrompt(VoiceSettings(useThreadHints = false)) { error("hints must not be built") })
    }

    @Test fun elapsedFormatsAsMinutesAndSeconds() {
        assertEquals("0:00", dictationElapsed(0))
        assertEquals("0:14", dictationElapsed(14_900))
        assertEquals("2:05", dictationElapsed(125_000))
    }
}
