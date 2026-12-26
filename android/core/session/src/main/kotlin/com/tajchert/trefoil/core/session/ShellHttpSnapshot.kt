/*
 * The HTTP shell snapshot route as T3 Code serves it at 53262fd9d93 (apps/server/src/orchestration-v2/http.ts,
 * `OrchestrationV2ShellHttpSnapshot` in packages/contracts/src/orchestrationV2.ts, client flow in
 * packages/client-runtime/src/state/environmentShells.ts), MIT. Copyright (c) 2026 T3 Tools Inc.
 * See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl

/** `GET` route of the shell snapshot; authenticated like every environment read, with the v2 protocol header. */
internal const val SHELL_HTTP_SNAPSHOT_PATH = "/api/orchestration/shell"

/**
 * The shell snapshot URL on [base], built only after [base] passes the shared URL policy again
 * ([validatedEnvironmentUrl]: HTTPS or loopback, or a literal private-LAN IP over HTTP with [allowInsecureHttp] consent).
 * The query matches the socket subscription (compact wire, string interning, and [slim]'s omissions), or omitted rows
 * would come back through the socket. Throws [com.tajchert.trefoil.core.model.PairingException] when the policy refuses.
 */
internal fun shellHttpSnapshotUrl(base: String, allowInsecureHttp: Boolean, slim: Boolean): HttpUrl =
    validatedEnvironmentUrl(base, allowInsecureHttp).newBuilder()
        .encodedPath(SHELL_HTTP_SNAPSHOT_PATH)
        .query(null)
        .apply { if (slim) { addQueryParameter("omitIdleSubagents", "1"); addQueryParameter("omitOlderSettled", "1") } }
        .addQueryParameter("compactShell", "1")
        .addQueryParameter("compactIds", "1")
        .build()

/** A loaded HTTP shell snapshot: the stream [item] it equals, and the [projectIdentities] and [eventLogId] to echo when resuming from it. */
internal class ShellHttpSnapshot(val item: JsonObject, val sequence: Long, val projectIdentities: String?, val eventLogId: String?)

/**
 * The HTTP route's body as the socket's `snapshot` stream item: the snapshot fields move under `snapshot`, and the
 * `compactShell` and `ids` wire markers stay on the item, where [com.tajchert.trefoil.core.protocol.ShellWire] expands
 * them. Null for a `{resumable: true}` answer (never asked for: Trefoil sends no `resumeFrom`) or a body without a
 * `snapshotSequence`, which the caller treats as a failed load.
 */
internal fun parseShellHttpSnapshot(body: JsonObject): ShellHttpSnapshot? {
    if ("resumable" in body) return null
    val sequence = (body["snapshotSequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 } ?: return null
    val markers = listOf("compactShell", "ids")
    val snapshot = JsonObject(body - markers - "projectIdentities")
    val item = JsonObject(buildMap {
        put("kind", JsonPrimitive("snapshot"))
        put("snapshot", snapshot)
        markers.forEach { key -> body[key]?.let { put(key, it) } }
    })
    val identities = (body["projectIdentities"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return ShellHttpSnapshot(item, sequence, identities, (body["eventLogId"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
}
