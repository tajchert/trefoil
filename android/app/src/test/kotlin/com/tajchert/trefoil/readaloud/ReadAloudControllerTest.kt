package com.tajchert.trefoil.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudControllerTest {
    private class FakeEngine(override val maxChars: Int = 4000) : SpeechEngine {
        val spoken = mutableListOf<List<String>>()
        var callback: ((Boolean) -> Unit)? = null
        var stops = 0
        var shutdowns = 0
        override fun speak(chunks: List<String>, onFinished: (ok: Boolean) -> Unit) { spoken += chunks; callback = onFinished }
        override fun stop() { stops++; callback = null }
        override fun shutdown() { shutdowns++ }
    }

    @Test fun toggleStartsReadingAndFinishingClearsIt() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "Hello **world**")
        assertEquals("m1", controller.state.value.speakingId)
        assertEquals(listOf(listOf("Hello world")), engine.spoken)
        engine.callback!!(true)
        assertNull(controller.state.value.speakingId)
    }

    @Test fun stopMatchingStopsOnlyAMessageItClaims() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "Hello")
        controller.stopMatching { it == "m2" }
        assertEquals("m1", controller.state.value.speakingId)
        controller.stopMatching { it == "m1" }
        assertNull(controller.state.value.speakingId)
        assertEquals(1, engine.stops)
    }

    @Test fun secondTapOnTheSameMessageStops() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "Hello"); controller.toggle("m1", "Hello")
        assertNull(controller.state.value.speakingId)
        assertEquals(1, engine.stops); assertEquals(1, engine.spoken.size)
    }

    @Test fun anotherMessageReplacesTheCurrentOne() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "First"); val stale = engine.callback!!
        controller.toggle("m2", "Second")
        assertEquals("m2", controller.state.value.speakingId)
        // A late callback of the first reading must not clear the second.
        stale(true)
        assertEquals("m2", controller.state.value.speakingId)
    }

    @Test fun codeOnlyMessageSpeaksTheNoticeAndEmptyMessageNothing() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "```\ncode\n```")
        assertEquals(listOf(listOf(SpeechText.CODE_BLOCK_NOTICE)), engine.spoken)
        controller.toggle("m2", "   ")
        assertEquals(1, engine.spoken.size)
    }

    @Test fun missingEngineReportsUnavailableWithoutReading() {
        val controller = ReadAloudController { null }
        controller.toggle("m1", "Hello")
        assertNull(controller.state.value.speakingId); assertTrue(controller.state.value.unavailable)
        controller.clearUnavailable()
        assertFalse(controller.state.value.unavailable)
    }

    @Test fun engineErrorEndsReadingAndReportsUnavailable() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.toggle("m1", "Hello"); engine.callback!!(false)
        assertNull(controller.state.value.speakingId); assertTrue(controller.state.value.unavailable)
    }

    @Test fun failedEngineIsShutDownAndReplacedOnTheNextRead() {
        val engines = mutableListOf<FakeEngine>()
        val controller = ReadAloudController { FakeEngine().also { engines += it } }
        controller.toggle("m1", "Hello"); engines[0].callback!!(false)
        assertEquals(1, engines[0].shutdowns)
        controller.toggle("m2", "Hello")
        assertEquals(2, engines.size); assertEquals("m2", controller.state.value.speakingId)
    }

    @Test fun stopAndReleaseAreSafeWhenIdle() {
        val engine = FakeEngine(); val controller = ReadAloudController { engine }
        controller.stop(); controller.release()
        assertEquals(0, engine.stops); assertEquals(0, engine.shutdowns)
        controller.toggle("m1", "Hello"); controller.release()
        assertNull(controller.state.value.speakingId); assertEquals(1, engine.shutdowns)
    }

    @Test fun longMessageIsQueuedInChunksThatFitTheEngine() {
        val engine = FakeEngine(maxChars = 100); val controller = ReadAloudController { engine }
        controller.toggle("m1", List(50) { "Sentence number $it ends here." }.joinToString(" "))
        assertTrue(engine.spoken.single().size > 1)
        assertTrue(engine.spoken.single().all { it.length <= 100 })
    }
}
