package com.tajchert.trefoil.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShellWireTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test fun passesThroughUncompactedItemsUnchanged() {
        val snapshot = obj("""{"kind":"snapshot","snapshot":{"schemaVersion":2,"snapshotSequence":5,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t","projectId":"p","title":"T"}]}}""")
        val updated = obj("""{"kind":"thread.updated","sequence":6,"location":"active","thread":{"id":"t","projectId":"p","title":"T"}}""")
        val patched = obj("""{"kind":"thread.patched","sequence":7,"location":"active","threadId":"t","patch":{"title":"Renamed"}}""")
        val cursor = obj("""{"kind":"cursor","sequence":8}""")

        assertSame(snapshot, ShellWire.expandStreamItem(snapshot))
        assertSame(updated, ShellWire.expandStreamItem(updated))
        assertSame(patched, ShellWire.expandStreamItem(patched))
        assertSame(cursor, ShellWire.expandStreamItem(cursor))
        assertFalse("pendingBackgroundTasks" in patched.obj("patch"))
    }

    @Test fun expandsCompactSnapshotWithIdsBeforeDerivedFields() {
        val wire = obj(
            """{
                "kind":"snapshot",
                "compactShell":true,
                "ids":["proj-1","/work/repo","codex-1","gpt-5.4","thread-root","run-9"],
                "snapshot":{
                    "schemaVersion":2,
                    "snapshotSequence":42,
                    "projects":[{
                        "id":0,
                        "title":"Repo",
                        "workspaceRoot":1,
                        "defaultModelSelection":{"instanceId":2,"model":3},
                        "createdAt":"2026-10-01T00:00:00.000Z"
                    }],
                    "threads":[{
                        "id":4,
                        "projectId":0,
                        "title":"Root thread",
                        "modelSelection":{"instanceId":2,"model":3},
                        "latestRunId":5,
                        "activeRunId":5,
                        "providerInstanceHistory":[2],
                        "itemCount":3,
                        "createdAt":"2026-10-01T00:00:00.000Z",
                        "settledAt":"2026-10-02T00:00:00.000Z"
                    },{
                        "id":"thread-side",
                        "projectId":0,
                        "title":"Side chat",
                        "modelSelection":{"instanceId":2,"model":3},
                        "lineage":{"parentThreadId":4,"sideChat":true},
                        "runningSubagentCount":0,
                        "pullRequests":[],
                        "createdAt":"2026-10-01T00:00:00.000Z"
                    }],
                    "olderSettled":{"before":"2026-10-01T00:00:00.000Z","asOfSequence":42,"counts":[{"projectId":0,"count":5}]}
                }
            }""",
        )

        val expanded = ShellWire.expandStreamItem(wire)
        assertFalse("compactShell" in expanded)
        assertFalse("ids" in expanded)

        val snapshot = expanded.obj("snapshot")
        assertEquals(JsonArray(emptyList()), snapshot["archivedThreads"])

        val project = snapshot.objects("projects").single()
        assertEquals("proj-1", project.string("id"))
        assertEquals("/work/repo", project.string("workspaceRoot"))
        assertEquals("codex-1", project.obj("defaultModelSelection").string("instanceId"))
        assertEquals("gpt-5.4", project.obj("defaultModelSelection").string("model"))
        assertEquals(JsonArray(emptyList()), project["scripts"])
        assertEquals("2026-10-01T00:00:00.000Z", project.string("updatedAt"))

        val threads = snapshot.objects("threads")
        assertEquals(2, threads.size)
        val root = threads[0]
        assertEquals("thread-root", root.string("id"))
        assertEquals("proj-1", root.string("projectId"))
        assertEquals("codex-1", root.string("providerInstanceId"))
        assertEquals("run-9", root.string("latestRunId"))
        assertEquals("run-9", root.string("activeRunId"))
        assertEquals(listOf("codex-1"), root["providerInstanceHistory"]!!.jsonArray.map { (it as JsonPrimitive).content })
        assertEquals("user", root.string("createdBy"))
        assertEquals("web", root.string("creationSource"))
        assertEquals("full-access", root.string("runtimeMode"))
        assertEquals("default", root.string("interactionMode"))
        assertEquals("idle", root.string("status"))
        assertEquals(3, (root["visibleItemCount"] as JsonPrimitive).intOrNull)
        assertEquals("2026-10-02T00:00:00.000Z", root.string("updatedAt"))
        assertEquals(JsonNull, root["latestRunCompletedAt"])
        assertEquals(JsonNull, root["activityRunStartedAt"])
        assertEquals(JsonNull, root["activityRunStatus"])
        assertEquals(JsonNull, root["latestUserAuthoredMessageAt"])
        assertEquals(JsonArray(emptyList()), root["pendingBackgroundTasks"])
        assertEquals(false, (root["latestRunBackgroundWake"] as JsonPrimitive).booleanOrNull)
        assertEquals("thread-root", root.obj("lineage").string("rootThreadId"))
        assertEquals(JsonNull, root.obj("lineage")["parentThreadId"])
        assertFalse("pullRequests" in root)
        assertFalse("runningSubagentCount" in root)

        val side = threads[1]
        assertEquals("thread-root", side.obj("lineage").string("parentThreadId"))
        assertEquals("thread-side", side.obj("lineage").string("rootThreadId"))
        assertEquals(JsonNull, side.obj("lineage")["relationshipToParent"])
        assertEquals(true, (side.obj("lineage")["sideChat"] as JsonPrimitive).booleanOrNull)
        assertEquals(0, (side["runningSubagentCount"] as JsonPrimitive).intOrNull)
        assertEquals(JsonArray(emptyList()), side["pullRequests"])

        val countProjectId = snapshot.obj("olderSettled").objects("counts").single().string("projectId")
        assertEquals("proj-1", countProjectId)
    }

    @Test fun expandsCompactSnapshotWithArchivedThreadsAndDistinctProviderInstanceId() {
        val wire = obj(
            """{
                "kind":"snapshot",
                "compactShell":true,
                "ids":["proj-1","/work/repo","codex-1","claude-1","gpt-5.4","t-active","t-archived","run-arch"],
                "snapshot":{
                    "schemaVersion":2,
                    "snapshotSequence":55,
                    "projects":[{"id":0,"title":"Repo","workspaceRoot":1,"createdAt":"2026-10-01T00:00:00.000Z"}],
                    "threads":[{
                        "id":5,
                        "projectId":0,
                        "title":"Active",
                        "providerInstanceId":3,
                        "modelSelection":{"instanceId":2,"model":4},
                        "group":{"id":"g-1","name":"Launch"},
                        "createdAt":"2026-10-01T00:00:00.000Z"
                    }],
                    "archivedThreads":[{
                        "id":6,
                        "projectId":0,
                        "title":"Archived",
                        "modelSelection":{"instanceId":2,"model":4},
                        "latestRunId":7,
                        "providerInstanceHistory":[3,2],
                        "archivedAt":"2026-10-02T00:00:00.000Z",
                        "createdAt":"2026-10-01T00:00:00.000Z"
                    }]
                }
            }""",
        )

        val expanded = ShellWire.expandStreamItem(wire).obj("snapshot")
        val active = expanded.objects("threads").single()
        assertEquals("t-active", active.string("id"))
        assertEquals("claude-1", active.string("providerInstanceId"))
        assertEquals("codex-1", active.obj("modelSelection").string("instanceId"))
        assertEquals("g-1", active.obj("group").string("id"))
        assertEquals("Launch", active.obj("group").string("name"))

        val archived = expanded.objects("archivedThreads").single()
        assertEquals("t-archived", archived.string("id"))
        assertEquals("proj-1", archived.string("projectId"))
        assertEquals("codex-1", archived.string("providerInstanceId"))
        assertEquals("run-arch", archived.string("latestRunId"))
        assertEquals(listOf("claude-1", "codex-1"), archived["providerInstanceHistory"]!!.jsonArray.map { (it as JsonPrimitive).content })
        assertEquals("idle", archived.string("status"))
        assertEquals("2026-10-01T00:00:00.000Z", archived.string("updatedAt"))
        assertEquals("t-archived", archived.obj("lineage").string("rootThreadId"))
        assertFalse("group is kept as omitted when absent", "group" in archived)
    }

    @Test fun preservesExplicitNullGroupOnCompactSnapshotAndThreadUpdated() {
        val snapshot = ShellWire.expandStreamItem(
            obj("""{
                "kind":"snapshot",
                "compactShell":true,
                "ids":["p1","/w","c1","m1"],
                "snapshot":{
                    "schemaVersion":2,
                    "snapshotSequence":3,
                    "projects":[{"id":0,"title":"P","workspaceRoot":1,"createdAt":"2026-10-01T00:00:00.000Z"}],
                    "threads":[{"id":"t1","projectId":0,"title":"Ungrouped","modelSelection":{"instanceId":2,"model":3},"group":null,"createdAt":"2026-10-01T00:00:00.000Z"}]
                }
            }"""),
        )
        assertEquals(JsonNull, snapshot.obj("snapshot").objects("threads").single()["group"])

        val updated = ShellWire.expandStreamItem(
            obj("""{"kind":"thread.updated","sequence":4,"location":"active","compactShell":true,"thread":{"id":"t1","projectId":"p1","title":"Ungrouped","modelSelection":{"instanceId":"c1","model":"m1"},"group":null,"createdAt":"2026-10-01T00:00:00.000Z"}}"""),
        )
        assertEquals(JsonNull, updated.obj("thread")["group"])
    }

    @Test fun expandsCompactThreadUpdatedAndProjectUpdated() {
        val threadUpdated = ShellWire.expandStreamItem(
            obj("""{"kind":"thread.updated","sequence":13,"location":"active","compactShell":true,"thread":{"id":"t1","projectId":"p1","title":"T1","modelSelection":{"instanceId":"c1","model":"m1"},"createdAt":"2026-10-01T00:00:00.000Z"}}"""),
        )
        assertFalse("compactShell" in threadUpdated)
        val thread = threadUpdated.obj("thread")
        assertEquals("c1", thread.string("providerInstanceId"))
        assertEquals("idle", thread.string("status"))
        assertEquals("2026-10-01T00:00:00.000Z", thread.string("updatedAt"))
        assertEquals("t1", thread.obj("lineage").string("rootThreadId"))

        val projectUpdated = ShellWire.expandStreamItem(
            obj("""{"kind":"project.updated","sequence":14,"compactShell":true,"project":{"id":"p1","title":"P1","workspaceRoot":"/w","createdAt":"2026-10-01T00:00:00.000Z"}}"""),
        )
        assertFalse("compactShell" in projectUpdated)
        val project = projectUpdated.obj("project")
        assertEquals(JsonNull, project["defaultModelSelection"])
        assertEquals(JsonArray(emptyList()), project["scripts"])
        assertEquals("2026-10-01T00:00:00.000Z", project.string("updatedAt"))
    }

    @Test fun rejectsUnsupportedCompactMarkerAndInvalidIds() {
        val futureCompact = obj("""{"kind":"snapshot","compactShell":2,"snapshot":{"projects":[],"threads":[]}}""")
        assertThrowsIllegalArgument { ShellWire.expandStreamItem(futureCompact) }

        val falseCompact = obj("""{"kind":"thread.updated","sequence":1,"location":"active","compactShell":false,"thread":{"id":"t"}}""")
        assertThrowsIllegalArgument { ShellWire.expandStreamItem(falseCompact) }

        val nonStringIds = obj("""{"kind":"snapshot","ids":[999],"snapshot":{"projects":[{"id":0,"title":"P","workspaceRoot":"/w"}],"threads":[]}}""")
        assertThrowsIllegalArgument { ShellWire.expandStreamItem(nonStringIds) }

        val outOfBounds = obj("""{"kind":"snapshot","ids":["p1"],"snapshot":{"projects":[],"threads":[{"id":"t","projectId":5,"title":"T"}]}}""")
        assertThrowsIllegalArgument { ShellWire.expandStreamItem(outOfBounds) }

        val negativeIndex = obj("""{"kind":"snapshot","ids":["p1"],"snapshot":{"projects":[],"threads":[{"id":"t","projectId":-1,"title":"T"}]}}""")
        assertThrowsIllegalArgument { ShellWire.expandStreamItem(negativeIndex) }
    }

    @Test fun expandsSyntheticShellCompactionFixture() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null && !File(dir, "protocol/fixtures/shell-compaction-deltas.json").isFile) dir = dir.parentFile
        val fixtureFile = File(dir ?: error("Fixture shell-compaction-deltas.json not found"), "protocol/fixtures/shell-compaction-deltas.json")
        val frames = Json.parseToJsonElement(fixtureFile.readText()).jsonArray
        val values = frames
            .map { it.jsonObject }
            .filter { it.string("_tag") == "Chunk" }
            .flatMap { it.objects("values") }
            .map { ShellWire.expandStreamItem(it) }

        val snapshot = values.first { it.string("kind") == "snapshot" }.obj("snapshot")
        assertEquals(2, snapshot.objects("threads").size)
        assertEquals("project-alpha", snapshot.objects("threads")[0].string("projectId"))
        assertEquals("codex-default", snapshot.objects("threads")[0].string("providerInstanceId"))

        val patched = values.first { it.string("kind") == "thread.patched" }
        assertEquals("thread-alpha", patched.string("threadId"))
        assertTrue("title" in patched.obj("patch"))
        assertFalse("status" in patched.obj("patch"))
        assertTrue(values.any { it.string("kind") == "cursor" && (it["sequence"] as JsonPrimitive).intOrNull == 12 })
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            error("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
