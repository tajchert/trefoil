package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.PairingException
import com.tajchert.trefoil.core.protocol.ShellWire
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ShellHttpSnapshotTest {
    private fun fixture(name: String): JsonObject {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return Json.parseToJsonElement(File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText()).jsonObject
    }

    @Test fun resumeAsksForTheHttpFallbackAndEchoesProjectIdentities() {
        val fresh = shellSubscribeInput(afterSequence = null, httpSnapshotFallback = true, knownProjectIdentities = "v1:x")
        assertFalse("httpSnapshotFallback" in fresh)
        assertFalse("knownProjectIdentities" in fresh)
        val resumed = shellSubscribeInput(afterSequence = 9, httpSnapshotFallback = true)
        assertEquals(JsonPrimitive(true), resumed["httpSnapshotFallback"])
        assertFalse("knownProjectIdentities" in resumed)
        val afterHttp = shellSubscribeInput(afterSequence = 42, knownProjectIdentities = "v1:proj-1@/work/widgets")
        assertFalse("httpSnapshotFallback" in afterHttp)
        assertEquals(JsonPrimitive("v1:proj-1@/work/widgets"), afterHttp["knownProjectIdentities"])
        assertEquals(JsonPrimitive(42), afterHttp["afterSequence"])
    }

    @Test fun cappedBodyReadRefusesALargerBody() {
        fun body(text: String, declared: Boolean) = okio.Buffer().writeUtf8(text).let { buffer ->
            okhttp3.ResponseBody.Companion.run { buffer.asResponseBody(null, if (declared) text.length.toLong() else -1L) }
        }
        assertEquals("{}", readCappedBody(body("{}", declared = true), 2))
        assertEquals("{}", readCappedBody(body("{}", declared = false), 2))
        assertThrows(java.io.IOException::class.java) { readCappedBody(body("{ }", declared = true), 2) }
        assertThrows(java.io.IOException::class.java) { readCappedBody(body("{ }", declared = false), 2) }
        assertEquals(16L * 1024 * 1024, SHELL_HTTP_SNAPSHOT_MAX_BYTES)
        assertTrue(SHELL_HTTP_SNAPSHOT_TIMEOUT_MS < 30_000L)
    }

    @Test fun snapshotUrlKeepsTheCompactQueryAndDropsTheBaseQuery() {
        val url = shellHttpSnapshotUrl("https://t3.example/some/path?token=x", allowInsecureHttp = false, slim = false)
        assertEquals("https://t3.example/api/orchestration/shell?compactShell=1&compactIds=1", url.toString())
        val slim = shellHttpSnapshotUrl("https://t3.example", allowInsecureHttp = false, slim = true)
        assertEquals("1", slim.queryParameter("omitIdleSubagents"))
        assertEquals("1", slim.queryParameter("omitOlderSettled"))
    }

    @Test fun snapshotUrlHonoursTheSharedUrlPolicy() {
        assertThrows(PairingException::class.java) { shellHttpSnapshotUrl("http://t3.example", allowInsecureHttp = true, slim = false) }
        assertThrows(PairingException::class.java) { shellHttpSnapshotUrl("http://192.168.1.20:3773", allowInsecureHttp = false, slim = false) }
        assertEquals("http", shellHttpSnapshotUrl("http://192.168.1.20:3773", allowInsecureHttp = true, slim = false).scheme)
        assertEquals("http", shellHttpSnapshotUrl("http://127.0.0.1:3773", allowInsecureHttp = false, slim = false).scheme)
    }

    @Test fun httpBodyBecomesTheSocketSnapshotItem() {
        val loaded = parseShellHttpSnapshot(fixture("shell-http-snapshot.json"))!!
        assertEquals(42L, loaded.sequence)
        assertEquals("v1:proj-1@/work/widgets", loaded.projectIdentities)
        val item = ShellWire.expandStreamItem(loaded.item)
        assertEquals(JsonPrimitive("snapshot"), item["kind"])
        val snapshot = item.getValue("snapshot").jsonObject
        assertFalse("projectIdentities" in snapshot)
        assertEquals(JsonPrimitive(42), snapshot["snapshotSequence"])
        val project = snapshot.getValue("projects").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("proj-1"), project["id"])
        assertEquals(JsonPrimitive("/work/widgets"), project["workspaceRoot"])
        val thread = snapshot.getValue("threads").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("proj-1"), thread["projectId"])
        assertEquals(JsonPrimitive("codex-1"), thread["providerInstanceId"])
    }

    @Test fun resumableOrMalformedBodiesAreFailedLoads() {
        assertNull(parseShellHttpSnapshot(buildJsonObject { put("resumable", true) }))
        assertNull(parseShellHttpSnapshot(buildJsonObject { put("projects", JsonArray(emptyList())) }))
        assertNull(parseShellHttpSnapshot(buildJsonObject { put("snapshotSequence", "7") }))
        // An uncompacted body (no markers) still loads.
        val plain = parseShellHttpSnapshot(buildJsonObject { put("snapshotSequence", 3); put("projects", JsonArray(emptyList())); put("threads", JsonArray(emptyList())) })!!
        assertNull(plain.projectIdentities)
        assertFalse("compactShell" in plain.item)
    }
}
