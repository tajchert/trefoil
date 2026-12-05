package com.tajchert.trefoil.ui

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.voice.CredentialCheck
import com.tajchert.trefoil.voice.DictationController
import com.tajchert.trefoil.voice.DictationState
import com.tajchert.trefoil.voice.Transcript
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.tajchert.trefoil.voice.VoiceSettings
import com.tajchert.trefoil.core.session.ComposerDraftStore
import kotlinx.coroutines.test.runTest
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

    /** What an append to an empty stored draft holds (the insertion fits capitalisation and spacing). */
    private fun appended(text: String) = insertTranscript("", 0, 0, text).first

    /** A router over an in-memory draft store, as the view model wires it to the composer draft store. */
    private class Drafts {
        val texts = mutableMapOf<ComposerDraftKey, String>()
        val router = DictationRouter({ texts[it] }, { k, v -> texts[k] = v })
    }

    @Test fun registeredEditableComposerTakesTheTextAtItsCursor() {
        val d = Drafts()
        val key = ComposerDraftKey.Reply("e", "t")
        val got = mutableListOf<String>()
        d.router.register(key.dictationTarget(), { true }) { got += it; true }
        assertTrue(d.router.route(Transcript(key.dictationTarget(), "hello")))
        assertEquals(listOf("hello"), got)
        assertTrue("nothing appended to the stored draft", d.texts.isEmpty())
        assertEquals(0, d.router.draftAppends)
    }

    @Test fun noComposerOnScreenAppendsToTheStoredDraft() {
        val d = Drafts()
        val key = ComposerDraftKey.Reply("e", "t")
        d.texts[key] = "Fix the"
        assertTrue(d.router.route(Transcript(key.dictationTarget(), "parser")))
        assertEquals(insertTranscript("Fix the", 7, 7, "parser").first, d.texts[key])
        assertEquals(1, d.router.draftAppends)
    }

    @Test fun readOnlyOrDecliningComposerFallsBackToTheStoredDraft() {
        val d = Drafts()
        val key = ComposerDraftKey.NewThread("e", "p")
        var editable = false
        var inserted = 0
        d.router.register(key.dictationTarget(), { editable }) { inserted++; true }
        assertFalse(d.router.canInsert(key.dictationTarget()))
        d.router.route(Transcript(key.dictationTarget(), "one"))
        assertEquals(0, inserted)
        assertEquals(appended("one"), d.texts[key])
        editable = true
        assertTrue(d.router.canInsert(key.dictationTarget()))
        d.router.route(Transcript(key.dictationTarget(), "two"))
        assertEquals(1, inserted)
        val other = ComposerDraftKey.NewThread("e", "q")
        d.router.register(other.dictationTarget(), { true }) { false }
        d.router.route(Transcript(other.dictationTarget(), "three"))
        assertEquals(appended("three"), d.texts[other])
    }

    @Test fun switchingThreadOrProjectRoutesTheOldTargetToItsOwnDraft() {
        val d = Drafts()
        val threadA = ComposerDraftKey.Reply("e", "a")
        val threadB = ComposerDraftKey.Reply("e", "b")
        val onScreen = mutableListOf<String>()
        // The composer re-registers under B after the switch; A's registration is removed.
        val removeA = d.router.register(threadA.dictationTarget(), { true }) { onScreen += "a:$it"; true }
        removeA()
        d.router.register(threadB.dictationTarget(), { true }) { onScreen += "b:$it"; true }
        assertFalse(d.router.isRegistered(threadA.dictationTarget()))
        d.router.route(Transcript(threadA.dictationTarget(), "for a"))
        assertTrue("B's composer never receives A's text", onScreen.isEmpty())
        assertEquals(appended("for a"), d.texts[threadA])
        val projectP = ComposerDraftKey.NewThread("e", "p")
        val projectQ = ComposerDraftKey.NewThread("e", "q")
        var current = projectQ.dictationTarget()
        // A stale registration (its composer already shows Q) declines, as DictationActionRow's target check does.
        d.router.register(projectP.dictationTarget(), { current == projectP.dictationTarget() }) { current == projectP.dictationTarget() }
        d.router.route(Transcript(projectP.dictationTarget(), "for p"))
        assertEquals(appended("for p"), d.texts[projectP])
        assertNull(d.texts[projectQ])
    }

    @Test fun newestComposerOfATargetWinsAndBlankOrUnknownTargetsAreIgnored() {
        val d = Drafts()
        val target = ComposerDraftKey.Reply("e", "t").dictationTarget()
        val got = mutableListOf<String>()
        d.router.register(target, { true }) { got += "first:$it"; true }
        val removeSecond = d.router.register(target, { true }) { got += "second:$it"; true }
        d.router.route(Transcript(target, "a"))
        removeSecond()
        d.router.route(Transcript(target, "b"))
        assertEquals(listOf("second:a", "first:b"), got)
        assertTrue(d.router.route(Transcript("bogus", "  ")))
        assertFalse(d.router.route(Transcript("bogus", "text")))
        assertTrue(d.texts.isEmpty())
    }

    @Test fun orphanedRecordingStopsOnlyWhenNoComposerOfItsTargetRemains() {
        val d = Drafts()
        val target = ComposerDraftKey.Reply("e", "t").dictationTarget()
        val controller = RecordingController(target)
        val remove = d.router.register(target, { true }) { true }
        stopOrphanedRecording(controller, d.router, target)
        assertEquals(0, controller.stops)
        remove()
        stopOrphanedRecording(controller, d.router, "reply:e:other")
        assertEquals("another target's composer leaving does nothing", 0, controller.stops)
        stopOrphanedRecording(controller, d.router, target)
        assertEquals(1, controller.stops)
    }

    @Test fun saveErrorsNeverEchoTheTokenAndCancellationPropagates() = kotlinx.coroutines.runBlocking {
        val secret = "tok\nen-secret"
        assertNull(saveVoiceSettings { })
        val invalid = saveVoiceSettings { throw IllegalArgumentException("bad header value: $secret") }
        assertEquals("Token contains invalid characters.", invalid)
        val other = saveVoiceSettings { throw IllegalStateException("keystore: $secret") }
        assertEquals("Couldn't save. Try again.", other)
        assertFalse(invalid!!.contains(secret) || other!!.contains(secret))
        try {
            saveVoiceSettings { throw kotlinx.coroutines.CancellationException("left") }
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(CredentialCheck.Error, verifyVoiceCredentials(object : DictationController by RecordingController("x") {
            override suspend fun verifyCredentials(): CredentialCheck = throw IllegalStateException("boom")
        }))
    }

    /** A controller recording for [target] that counts stops. */
    private class RecordingController(target: String) : DictationController {
        var stops = 0
        override val state: StateFlow<DictationState> = MutableStateFlow(DictationState.Recording(target, 1_000, .5f))
        override val settings: StateFlow<VoiceSettings> = MutableStateFlow(VoiceSettings())
        override val transcripts: Flow<Transcript> = emptyFlow()
        override fun start(target: String, prompt: String?) = Unit
        override fun stop() { stops++ }
        override fun cancel() = Unit
        override fun retry() = Unit
        override fun dismiss() = Unit
        override suspend fun saveSettings(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) = Unit
        override suspend fun verifyCredentials(): CredentialCheck = CredentialCheck.Ok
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

    @Test fun promptIsSkippedWithoutBuildingHintsWhenHintsAreOff() = runTest {
        assertNull(dictationPrompt(VoiceSettings(useThreadHints = false)) { error("hints must not be built") })
        assertEquals("Rozmowa o kodzie. Nazwy: TrefoilViewModel.",
            dictationPrompt(VoiceSettings(useThreadHints = true)) { TranscriptionHintInput(recentMessages = listOf("TrefoilViewModel")) })
    }

    @Test fun aTranscriptThatWouldOverfillTheStoredDraftIsNotAppended() {
        val notices = mutableListOf<String>()
        val texts = mutableMapOf<ComposerDraftKey, String>()
        val router = DictationRouter({ texts[it] }, { k, v -> texts[k] = v }, { notices += it })
        val key = ComposerDraftKey.Reply("e", "t")
        val full = "a".repeat(ComposerDraftStore.MAX_TEXT - 3)
        texts[key] = full
        assertTrue(router.route(Transcript(key.dictationTarget(), "one two")))
        assertEquals(full, texts[key])
        assertEquals(listOf(DRAFT_FULL_MESSAGE), notices)
        assertEquals(0, router.draftAppends)
        assertTrue(router.route(Transcript(key.dictationTarget(), "ok")))
        assertEquals(ComposerDraftStore.MAX_TEXT, texts[key]!!.length)
        assertEquals(1, notices.size)
    }

    @Test fun aComposerShowsItsOwnStateAndAnOffScreenTargetsTranscriptionOrFailure() {
        val d = Drafts()
        val mine = ComposerDraftKey.Reply("e", "mine").dictationTarget()
        val gone = ComposerDraftKey.Reply("e", "gone").dictationTarget()
        d.router.register(mine, { true }) { true }
        assertNull(shownDictationState(DictationState.Idle, mine, d.router))
        val own = DictationState.Recording(mine, 1, 0f)
        assertEquals(own, shownDictationState(own, mine, d.router))
        // Another target's recording is stopped by its composer leaving; only its transcription or failure is shown here.
        assertNull(shownDictationState(DictationState.Recording(gone, 1, 0f), mine, d.router))
        val transcribing = DictationState.Transcribing(gone)
        val failed = DictationState.Failed(gone, com.tajchert.trefoil.voice.DictationFailure.Network, canRetry = true)
        assertEquals(transcribing, shownDictationState(transcribing, mine, d.router))
        assertEquals(failed, shownDictationState(failed, mine, d.router))
        // While that target's own composer is on screen, it shows the state there instead.
        val remove = d.router.register(gone, { true }) { true }
        assertNull(shownDictationState(failed, mine, d.router))
        remove()
        assertEquals(failed, shownDictationState(failed, mine, d.router))
    }

    @Test fun elapsedFormatsAsMinutesAndSeconds() {
        assertEquals("0:00", dictationElapsed(0))
        assertEquals("0:14", dictationElapsed(14_900))
        assertEquals("2:05", dictationElapsed(125_000))
    }
}
