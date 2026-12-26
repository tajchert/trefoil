/*
 * Adapted from T3 Code (MIT), packages/client-runtime/src/work-log/itemDetail.ts and
 * packages/shared/src/toolActivity.ts.
 * Copyright (c) 2026 T3 Tools Inc. Licensed under the MIT License.
 */
package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

private const val maxReadLines = 100_000
private const val maxBlockDepth = 4

/**
 * The file text of a completed structured read, which would otherwise print as JSON. Empty for an empty
 * file. Null leaves the output as it is, also for output with text blocks. Only the provider shapes without text blocks can reach T3's excerpt.
 */
internal fun structuredFileReadText(item: JsonObject): String? {
    if ((item["type"] as? JsonPrimitive)?.content != "dynamic_tool" || (item["status"] as? JsonPrimitive)?.content != "completed") return null
    if ((item["outputOmitted"] as? JsonPrimitive)?.content == "true") return null
    val output = item["output"] as? JsonObject ?: return null
    if (hasTextBlocks(output, 0)) return null
    return fileReadLines(output, item["input"])?.joinToString("\n")
}

private fun fileReadLines(output: JsonObject, input: JsonElement?): List<String>? {
    val type = output.stringValue("type")
    val grok = if (type == "ReadFile") output["FileContent"] as? JsonObject else null
    if (grok != null && !grok.stringValue("absolute_path").isNullOrEmpty()) {
        grok.stringValue("raw_output")?.let { return readLines(it) }
    }
    val file = if (type == "text") output["file"] as? JsonObject else null
    if (file != null && !file.stringValue("filePath").isNullOrEmpty()) {
        file.stringValue("content")?.let { content ->
            val count = file.numberValue("numLines")
            val lines = readLines(content, count)
            val start = file.numberValue("startLine")
            return lines?.takeIf { start != null && start >= 1 && start % 1 == 0.0 }
        }
    }
    val content = output.stringValue("content")
    if (content != null && output.numberValue("totalLines") != null && output.numberValue("fileSize") != null &&
        filePaths(input).size == 1
    ) return readLines(content)
    val envelope = output.stringValue("message")?.let(fileEnvelope::matchEntire) ?: return null
    return readLines(envelope.groupValues[1])
}

private val fileEnvelope = Regex(
    """<file name="[^"\r\n]+"(?: language="[^"\r\n]+")?[ \t]*>\r?\n<content>\r?\n([\s\S]*)\r?\n</content>\r?\n</file>\r?\n?""",
)
private val lineBreak = Regex("\r?\n")

private fun readLines(text: String, expectedCount: Double? = null): List<String>? {
    var lines = text.split(lineBreak, maxReadLines + 2)
    if (lines.last().isEmpty() && lines.size.toDouble() != expectedCount) lines = lines.dropLast(1)
    return lines.takeIf { it.size <= maxReadLines && (expectedCount == null || it.size.toDouble() == expectedCount) }
}

/** Whether T3's `textFromBlocks` reads this output as text. */
private fun hasTextBlocks(value: JsonElement, depth: Int): Boolean {
    if (depth > maxBlockDepth) return false
    if (value is JsonPrimitive) return value.isString
    if (value is JsonArray) return value.all { hasTextBlocks(it, depth + 1) }
    value as JsonObject
    val type = value.stringValue("type")
    if (type == "text" && value.stringValue("text") != null) return true
    if (type == "content" && value["content"] is JsonObject) return hasTextBlocks(value.getValue("content"), depth + 1)
    if (type == "image") return true
    if (type == "resource_link" && value.stringValue("uri") != null) return true
    val resource = if (type == "resource") value["resource"] as? JsonObject else null
    if (resource != null && (resource.stringValue("text") != null || resource.stringValue("uri") != null)) return true
    val keys = value.keys - setOf("isError", "is_error", "_meta")
    return (keys == setOf("content") || keys == setOf("content", "structuredContent")) &&
        value["content"]?.let { hasTextBlocks(it, depth + 1) } == true
}

private val pathKeys = listOf("path", "filePath", "file_path", "relativePath", "filename", "fileName", "newPath", "oldPath")
private val nestedPathKeys = listOf("locations", "item", "input", "result", "rawInput", "data", "changes")

/** The distinct paths a tool's input names. */
private fun filePaths(input: JsonElement?): Set<String> {
    val paths = mutableSetOf<String>()
    fun collect(value: JsonElement?, depth: Int) {
        if (depth > maxBlockDepth) return
        when (value) {
            is JsonArray -> value.forEach { collect(it, depth + 1) }
            is JsonObject -> {
                pathKeys.forEach { key -> value.stringValue(key)?.takeIf { it.isNotBlank() }?.let(paths::add) }
                nestedPathKeys.forEach { collect(value[it], depth + 1) }
            }
            else -> Unit
        }
    }
    collect(input, 1)
    return paths
}

private fun JsonObject.stringValue(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.numberValue(key: String): Double? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
