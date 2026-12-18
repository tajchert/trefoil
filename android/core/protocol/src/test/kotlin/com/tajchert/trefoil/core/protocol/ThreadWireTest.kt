package com.tajchert.trefoil.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThreadWireTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    private val fixture: JsonObject by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null && !File(dir, FIXTURE).isFile) dir = dir.parentFile
        obj(File(dir ?: error("Fixture $FIXTURE not found"), FIXTURE).readText())
    }

    private companion object { const val FIXTURE = "protocol/fixtures/thread-payload-compact.json" }

    @Test fun decodesCompactSnapshotToTheFullShape() {
        val snapshot = fixture.obj("snapshot")
        assertEquals(snapshot.obj("full"), ThreadWire.decodeSnapshot(snapshot.obj("compact")))
    }

    @Test fun decodesCompactHistoryPageToTheFullShape() {
        val page = fixture.obj("historyPage")
        assertEquals(page.obj("full"), ThreadWire.decodeHistoryPage(page.obj("compact")))
    }

    @Test fun olderServerPayloadsPassThroughUnchanged() {
        val snapshot = fixture.obj("snapshot").obj("full")
        val page = fixture.obj("historyPage").obj("full")
        assertSame(snapshot, ThreadWire.decodeSnapshot(snapshot))
        assertSame(page, ThreadWire.decodeHistoryPage(page))
    }

    @Test fun idTableExpandsOnlyIdKeysOfRecordsAndTheirItem() {
        val container = obj("""{"rows":[{"id":0,"sourceItemId":1,"childThreadIds":[0,1,"keep"],"count":1,"item":{"messageId":1,"nested":{"id":0}}}],"thread":{"id":1},"sequence":3}""")
        val ids = JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))
        val expanded = ThreadWire.expandRecordIds(container, ids)
        assertEquals(
            obj("""{"rows":[{"id":"a","sourceItemId":"b","childThreadIds":["a","b","keep"],"count":1,"item":{"messageId":"b","nested":{"id":0}}}],"thread":{"id":"b"},"sequence":3}"""),
            expanded,
        )
    }

    @Test fun malformedIdTableFails() {
        val ids = JsonArray(listOf(JsonPrimitive("a")))
        assertThrows(IllegalArgumentException::class.java) { ThreadWire.expandRecordIds(obj("""{"thread":{"id":4}}"""), ids) }
        assertThrows(IllegalArgumentException::class.java) { ThreadWire.expandRecordIds(obj("""{"thread":{"id":0.5}}"""), ids) }
    }

    @Test fun restoresMessageTextOnlyWhenTheRecordExists() {
        val item = obj("""{"id":"i","type":"assistant_message","messageId":"m","text":"","textOmitted":true}""")
        val source = ThreadWire.projectionSource(obj("""{"messages":[{"id":"m","text":"old"},{"id":"m","text":"Hello"}]}"""))
        assertEquals(obj("""{"id":"i","type":"assistant_message","messageId":"m","text":"Hello"}"""), ThreadWire.restoreTurnItemBodies(item, source))
        val missing = ThreadWire.projectionSource(obj("""{"messages":[]}"""))
        val unchanged = ThreadWire.restoreTurnItemBodies(item, missing)
        assertSame(item, unchanged)
        assertTrue(ThreadWire.hasUnrestoredBody(unchanged))
    }

    @Test fun cappedCheckpointFilesKeepTheirMarkers() {
        val item = obj("""{"id":"i","type":"checkpoint","checkpointId":"c","files":[],"filesOmitted":true,"filesTotal":{"count":3,"additions":1,"deletions":1}}""")
        val capped = ThreadWire.projectionSource(obj("""{"checkpoints":[{"id":"c","files":[{"path":"a"}]}]}"""))
        val restored = ThreadWire.restoreTurnItemBodies(item, capped)
        assertEquals(1, (restored["files"] as JsonArray).size)
        assertTrue(restored.containsKey("filesOmitted"))
        assertFalse(ThreadWire.hasUnrestoredBody(restored))
        val whole = ThreadWire.projectionSource(obj("""{"checkpoints":[{"id":"c","files":[{"path":"a"},{"path":"b"},{"path":"c"}]}]}"""))
        val full = ThreadWire.restoreTurnItemBodies(item, whole)
        assertFalse(full.containsKey("filesOmitted"))
        assertFalse(full.containsKey("filesTotal"))
    }

    @Test fun subagentRestoreFollowsTheRecord() {
        val payload = obj("""{"id":"s","prompt":"","promptOmitted":true,"result":null,"resultOmitted":true,"status":"completed"}""")
        val previous = obj("""{"id":"s","prompt":"Task","result":"Done","status":"running"}""")
        assertEquals(obj("""{"id":"s","prompt":"Task","result":"Done","status":"completed"}"""), ThreadWire.restoreSubagentBodies(payload, previous))
        // A record without a result leaves that body marked: the caller refetches.
        val partial = ThreadWire.restoreSubagentBodies(payload, obj("""{"id":"s","prompt":"Task","result":null}"""))
        assertEquals(JsonNull, partial["result"])
        assertTrue(ThreadWire.hasUnrestoredBody(partial))
    }

    @Test fun unrestoredItemsAreFoundInSnapshotsAndPagesButNotSubagents() {
        val blank = """{"id":"i","type":"assistant_message","messageId":"m","text":"","textOmitted":true}"""
        assertTrue(ThreadWire.hasUnrestoredItems(obj("""{"turnItems":[$blank]}""")))
        assertTrue(ThreadWire.hasUnrestoredItems(obj("""{"visibleTurnItems":[{"item":$blank}]}""")))
        assertTrue(ThreadWire.hasUnrestoredItems(obj("""{"items":[{"item":$blank}]}""")))
        assertFalse(ThreadWire.hasUnrestoredItems(obj("""{"items":[{"item":{"type":"subagent","prompt":"","promptOmitted":true}}]}""")))
        assertFalse(ThreadWire.hasUnrestoredItems(ThreadWire.decodeSnapshot(fixture.obj("snapshot").obj("compact")).obj("projection")))
        assertFalse(ThreadWire.hasUnrestoredItems(ThreadWire.decodeHistoryPage(fixture.obj("historyPage").obj("compact"))))
    }
}
