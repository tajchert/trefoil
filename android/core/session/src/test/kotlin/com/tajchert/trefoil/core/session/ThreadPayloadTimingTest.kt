package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.protocol.EffectRpc
import com.tajchert.trefoil.core.protocol.ThreadWire
import com.tajchert.trefoil.core.protocol.obj
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Payload size and decode time of a large bounded thread snapshot, full (older servers, or before the opt-ins) against
 * the `compactIds` + `compactTurnItems` + `dedupeBodies` wire form (docs/reference/perf-measurement.md). The compact form is
 * produced by [compact], a test-only mirror of T3 Code's server encoders @ 53262fd9d93. Without `-Ptrefoil.perf` this is
 * one smoke pass that checks the round trip.
 */
class ThreadPayloadTimingTest {
    @Test fun largeBoundedSnapshotPayload() {
        val full = snapshot(turns = 400)
        val fullText = full.toString()
        val compactText = compact(full).toString()
        assertEquals(full, ThreadWire.decodeSnapshot(EffectRpc.json.parseToJsonElement(compactText).jsonObject))
        assertTrue("compact must be smaller", compactText.length < fullText.length)
        PerfTiming.measure("boundedSnapshot full: parse(400 turns)") { EffectRpc.json.parseToJsonElement(fullText).jsonObject.let(ThreadWire::decodeSnapshot) }
        PerfTiming.measure("boundedSnapshot compact: parse+decode(400 turns)") { ThreadWire.decodeSnapshot(EffectRpc.json.parseToJsonElement(compactText).jsonObject) }
        if (System.getProperty("trefoil.perf") == "true") {
            val line = "PERF %-48s full=%d B compact=%d B (%.0f%%) notModified=0 B".format(
                "boundedSnapshot bytes(400 turns)", fullText.length, compactText.length, 100.0 * compactText.length / fullText.length,
            )
            println(line)
            File("build/perf").apply { mkdirs() }.resolve("session-timing.txt").appendText(line + "\n")
        }
    }

    /** A `/bounded` body whose every local item is visible (the usual window), with message, checkpoint and subagent records. */
    private fun snapshot(turns: Int): JsonObject {
        val items = ArrayList<JsonObject>()
        val messages = ArrayList<JsonObject>()
        val checkpoints = ArrayList<JsonObject>()
        val subagents = ArrayList<JsonObject>()
        var ordinal = 0
        repeat(turns) { t ->
            val prompt = "Prompt $t: make the conversation calmer."
            messages += buildJsonObject { put("id", "user-$t"); put("threadId", THREAD); put("role", "user"); put("text", prompt); put("runId", "run-$t") }
            items += buildJsonObject { put("id", "item-user-$t"); put("threadId", THREAD); put("type", "user_message"); put("messageId", "user-$t"); put("text", prompt); put("createdBy", "user"); put("runId", "run-$t"); put("ordinal", ordinal++) }
            repeat(3) { s ->
                items += buildJsonObject {
                    put("id", "item-$t-$s"); put("threadId", THREAD); put("type", "command_execution"); put("status", "completed"); put("runId", "run-$t")
                    put("title", "Step $s"); put("ordinal", ordinal++); put("input", "./gradlew :app:test --tests '*Case$s*'")
                    put("output", (1..14).joinToString("\n") { "Fixture$it > case $it PASSED" })
                }
            }
            val files = buildJsonArray { repeat(3) { f -> add(buildJsonObject { put("path", "src/main/kotlin/Feature$t/File$f.kt"); put("kind", "modified"); put("additions", 4); put("deletions", 1) }) } }
            checkpoints += buildJsonObject { put("id", "cp-$t"); put("threadId", THREAD); put("status", "ready"); put("files", files) }
            items += buildJsonObject { put("id", "item-cp-$t"); put("threadId", THREAD); put("type", "checkpoint"); put("checkpointId", "cp-$t"); put("files", files); put("runId", "run-$t"); put("ordinal", ordinal++) }
            if (t % 10 == 0) {
                subagents += buildJsonObject { put("id", "sub-$t"); put("threadId", THREAD); put("prompt", "Investigate area $t in depth"); put("result", "Findings for $t: ".repeat(10)); put("status", "completed") }
                items += buildJsonObject { put("id", "item-sub-$t"); put("threadId", THREAD); put("type", "subagent"); put("subagentId", "sub-$t"); put("prompt", "Investigate area $t in depth"); put("result", "Findings for $t: ".repeat(10)); put("runId", "run-$t"); put("ordinal", ordinal++) }
            }
            val reply = "## Result $t\n\nThe change keeps **related work together**.\n\n" + "Paragraph with detail. ".repeat(20)
            messages += buildJsonObject { put("id", "assistant-$t"); put("threadId", THREAD); put("role", "assistant"); put("text", reply); put("runId", "run-$t") }
            items += buildJsonObject { put("id", "item-assistant-$t"); put("threadId", THREAD); put("type", "assistant_message"); put("messageId", "assistant-$t"); put("text", reply); put("runId", "run-$t"); put("ordinal", ordinal++) }
        }
        val rows = items.mapIndexed { position, item ->
            buildJsonObject { put("position", position); put("visibility", "local"); put("sourceThreadId", THREAD); put("sourceItemId", item.string("id")); put("item", item) }
        }
        val projection = buildJsonObject {
            put("thread", buildJsonObject { put("id", THREAD); put("projectId", "perf-project"); put("title", "Perf") })
            put("messages", JsonArray(messages)); put("checkpoints", JsonArray(checkpoints)); put("subagents", JsonArray(subagents))
            put("runs", buildJsonArray { repeat(turns) { t -> add(buildJsonObject { put("id", "run-$t"); put("status", "completed"); put("userMessageId", "user-$t") }) } })
            put("turnItems", JsonArray(items)); put("visibleTurnItems", JsonArray(rows))
        }
        return buildJsonObject { put("snapshotSequence", 9_000); put("projection", projection); put("historyCursor", "cursor"); put("hasMoreHistory", true) }
    }

    /** Server encoding order: dedupe bodies, omit local visible turn items, intern ids (container `projection`). */
    private fun compact(body: JsonObject): JsonObject {
        val projection = body.obj("projection")
        val texts = projection.objects("messages").associate { it.string("id") to it.string("text") }
        val files = projection.objects("checkpoints").associate { it.string("id") to it["files"] }
        val subagents = projection.objects("subagents").associateBy { it.string("id") }
        fun dedupe(item: JsonObject): JsonObject = when (item.string("type")) {
            "user_message", "assistant_message" -> if (item.string("text").isNotEmpty() && texts[item.string("messageId")] == item.string("text"))
                JsonObject(item + mapOf("text" to JsonPrimitive(""), "textOmitted" to JsonPrimitive(true))) else item
            "checkpoint" -> if (files[item.string("checkpointId")] == item["files"]) JsonObject(item + mapOf("files" to JsonArray(emptyList()), "filesOmitted" to JsonPrimitive(true))) else item
            "subagent" -> subagents[item.string("subagentId")]?.let { record ->
                JsonObject(item + mapOf("prompt" to JsonPrimitive(""), "promptOmitted" to JsonPrimitive(true), "result" to JsonNull, "resultOmitted" to JsonPrimitive(true)))
                    .takeIf { record["prompt"] == item["prompt"] && record["result"] == item["result"] }
            } ?: item
            else -> item
        }
        val rows = projection.objects("visibleTurnItems").map { JsonObject(it + ("item" to dedupe(it.obj("item")))) }
        val turnItems = projection.objects("turnItems").drop(rows.size)
        val ids = LinkedHashMap<String, Int>()
        fun ref(value: JsonElement): JsonElement = (value as? JsonPrimitive)?.takeIf { it.isString }?.let { JsonPrimitive(ids.getOrPut(it.content) { ids.size }) } ?: value
        fun intern(record: JsonObject): JsonObject = JsonObject(record.mapValues { (key, value) ->
            when {
                key == "id" || key.endsWith("Id") -> ref(value)
                key.endsWith("Ids") && value is JsonArray -> JsonArray(value.map(::ref))
                key == "item" && value is JsonObject -> intern(value)
                else -> value
            }
        })
        val compacted = JsonObject(projection + mapOf("visibleTurnItems" to JsonArray(rows), "turnItems" to JsonArray(turnItems))).mapValues { (_, value) ->
            when (value) {
                is JsonArray -> JsonArray(value.map { if (it is JsonObject) intern(it) else it })
                is JsonObject -> intern(value)
                else -> value
            }
        }
        return JsonObject(body + mapOf(
            "projection" to JsonObject(compacted), "turnItemsOmitLocalVisible" to JsonPrimitive(true),
            "ids" to JsonArray(ids.keys.map(::JsonPrimitive)),
        ))
    }

    private companion object { const val THREAD = "perf-thread" }
}
