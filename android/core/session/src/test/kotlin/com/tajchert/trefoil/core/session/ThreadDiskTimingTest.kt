package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * JVM timing of the persisted-thread cold open (docs/reference/perf-measurement.md): decode a cached 400-turn window and
 * derive its presentation, which is what [T3Client] does off the main thread before the first paint. AES-GCM runs in the
 * app's store and is not part of this number. Without `-Ptrefoil.perf` this is one smoke pass.
 */
class ThreadDiskTimingTest {
    private val projection: JsonObject = ThreadPresentationTimingTest().largeProjection(turns = 400)
    private val window = CachedThreadWindow("env", "perf-thread", projection, savedAtMillis = 1L)

    @Test fun cachedWindowColdOpen() {
        val bytes = PerfTiming.measure("ThreadDiskCodec.encode(400 turns)") { ThreadDiskCodec.encode(window) }
        assertNotNull(bytes)
        val json = projection.toString().toByteArray().size
        if (System.getProperty("trefoil.perf") == "true") {
            val line = "PERF %-48s json=%d B gzip=%d B".format("ThreadDiskCodec size(400 turns)", json, bytes!!.size)
            println(line)
            File("build/perf").apply { mkdirs() }.resolve("session-timing.txt").appendText(line + "\n")
        }
        val presentation = PerfTiming.measure("cold open: decode + threadPresentation(400)") {
            threadPresentation(ThreadDiskCodec.decode(bytes!!, "env", "perf-thread")!!.projection)
        }
        assertEquals(800, presentation.messages.size)
        assertTrue(bytes!!.size < json)
    }
}
