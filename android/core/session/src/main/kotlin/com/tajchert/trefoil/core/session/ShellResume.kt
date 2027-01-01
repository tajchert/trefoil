package com.tajchert.trefoil.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** T3 client-runtime `CACHE_RESUME_MAX_AGE_MILLIS`: rows older than this reload instead of resuming. */
internal const val SHELL_RESUME_MAX_AGE_MS = 12L * 60 * 60 * 1000

/**
 * The server state shell sequences belong to (T3 client-runtime `shellIdentity`). Sequences only mean the
 * same rows on the same environment, build and database migration: migrations rewrite projections without
 * events, so a migrated or updated server answers with a fresh snapshot.
 */
internal data class ShellOrigin(val environmentId: String, val serverVersion: String, val databaseMigration: Long?,
    /**
     * The subscription left rows out (`omitIdleSubagents`/`omitOlderSettled`, T3 `sameShellIdentity`): slim and complete
     * rows never resume each other. A slim one is cached with its cut ([CachedShell.olderSettled]).
     */
    val slim: Boolean = false) {
    /**
     * Read from a descriptor, whether this already excludes [cursor]'s origin. A migration only one of them names excludes
     * nothing: descriptor and config may differ in whether they report it.
     */
    fun rulesOut(cursor: ShellOrigin): Boolean = environmentId != cursor.environmentId || serverVersion != cursor.serverVersion || slim != cursor.slim ||
        databaseMigration != null && cursor.databaseMigration != null && databaseMigration != cursor.databaseMigration
}

/** `server.getConfig` `environment` descriptor; null when it does not name its build or names another environment. */
internal fun shellOrigin(environmentId: String, config: JsonObject): ShellOrigin? {
    val environment = config["environment"] as? JsonObject ?: return null
    fun text(key: String) = (environment[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    val version = text("serverVersion").ifEmpty { return null }
    val reported = text("environmentId")
    if (reported.isNotEmpty() && reported != environmentId) return null
    val migration = environment["databaseMigration"]
    val databaseMigration = when {
        migration == null -> null
        migration is JsonPrimitive && !migration.isString -> migration.longOrNull ?: return null
        else -> return null
    }
    return ShellOrigin(environmentId, version, databaseMigration)
}

/**
 * The same origin from the credential-free descriptor, so a resume need not wait for the config (T3 client-runtime
 * `descriptorShellIdentity`); the config still has to confirm it ([UnverifiedShell]). Null unless the descriptor names
 * `shellThreadFamilies`: an older server's may leave out what decides whether rows are complete.
 */
internal fun descriptorShellOrigin(environmentId: String, descriptor: JsonObject, slim: Boolean): ShellOrigin? {
    if ((descriptor["capabilities"] as? JsonObject)?.containsKey("shellThreadFamilies") != true) return null
    return shellOrigin(environmentId, JsonObject(mapOf("environment" to descriptor)))?.copy(slim = slim)
}

/** More held items than this cost more to keep than a fresh snapshot. */
internal const val UNVERIFIED_SHELL_MAX_ITEMS = 2_000

/**
 * What the shell stream [streamId] sent while the config that confirms its [origin] was still on its way. It resumed from a
 * cursor on the descriptor's word, so nothing of it is shown, counted or made writable before that. An authoritative
 * snapshot replaces the items before it. Past [maxItems] they are dropped and [usable] turns false until such a snapshot.
 */
internal class UnverifiedShell(val streamId: String, val origin: ShellOrigin, private val maxItems: Int = UNVERIFIED_SHELL_MAX_ITEMS) {
    private val held = mutableListOf<JsonObject>()
    val items: List<JsonObject> get() = held
    var usable = true
        private set
    /** The server ended the stream; nothing follows [items]. */
    var ended = false
        private set
    val snapshotRequired: Boolean get() = held.any { (it["kind"] as? JsonPrimitive)?.content == "snapshot-required" }

    /** Records the end of stream [id]; false when that is another stream. */
    fun end(id: String): Boolean = (id == streamId).also { if (it) ended = true }

    fun add(values: List<JsonObject>) {
        for (item in values) {
            if ((item["kind"] as? JsonPrimitive)?.content == "snapshot" && item["resolvedRepositoryIdentityRoots"] !is JsonArray) { held.clear(); usable = true }
            if (!usable) continue
            held += item
            if (held.size > maxItems) { held.clear(); usable = false }
        }
    }
}

/**
 * The row lists a cursor describes, compared by identity: only the exact lists the tracked items produced
 * can resume, never rows that reached the state another way (an empty start, a re-paired environment).
 */
internal class ShellRows(val projects: List<*>, val threads: List<*>) {
    fun sameAs(other: ShellRows) = projects === other.projects && threads === other.threads
}

/**
 * The shell rows' cursor: the highest applied `sequence` since the authoritative snapshot taken at [snapshotAtMillis].
 * [origin] is null only while the subscription that recorded it waits for `server.getConfig`; such a cursor never resumes.
 * [eventLogId] names the server run whose event log [sequence] was read from (T3 `EventLogId`): a database restored from a
 * backup reuses sequence numbers, so the cursor is sent only with the id it came with. Null from servers without it.
 */
internal data class ShellCursor(val origin: ShellOrigin?, val sequence: Long, val snapshotAtMillis: Long, val rows: ShellRows,
    val eventLogId: String? = null)

/**
 * `OrchestrationV2SubscribeShellInput`. Without `httpSnapshotFallback`, a gap the server cannot replay answers a socket
 * snapshot; with it (only when resuming held rows) the server answers the single item `snapshot-required` and the client
 * loads the HTTP shell snapshot instead (ShellHttpSnapshot.kt). [knownProjectIdentities] is the `projectIdentities` of
 * the HTTP snapshot whose cursor is [afterSequence], so the server skips resending repository identities it holds.
 * [eventLogId] is the one [afterSequence] came with ([ShellCursor.eventLogId]), never sent without it.
 * [slim] ([slimShellSupported]) leaves idle subagents and older settled threads to on-demand reads
 * (ShellOlderSettled.kt); otherwise the complete shell is asked for, exactly as before. Older servers drop the keys.
 */
internal fun shellSubscribeInput(
    afterSequence: Long?,
    slim: Boolean = false,
    httpSnapshotFallback: Boolean = false,
    knownProjectIdentities: String? = null,
    eventLogId: String? = null,
): JsonObject = buildJsonObject {
    afterSequence?.let { put("afterSequence", it) }
    if (afterSequence != null) eventLogId?.let { put("eventLogId", it) }
    if (afterSequence != null && httpSnapshotFallback) put("httpSnapshotFallback", true)
    if (afterSequence != null) knownProjectIdentities?.let { put("knownProjectIdentities", it) }
    put("requestCompletionMarker", true)
    put("omitIdleSubagents", slim); put("omitOlderSettled", slim)
    put("compactShell", true); put("compactIds", true); put("acceptShellDeltas", true)
}

private val shellDeltaKinds = setOf("project.updated", "project.removed", "thread.updated", "thread.patched", "thread.removed", "cursor")

private fun JsonObject.sequence(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }

private fun JsonObject.eventLogId(): String? = (this["eventLogId"] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * Memory-only shell cursors per environment, so a reconnect to an environment whose rows are retained
 * subscribes with `afterSequence` and the server replays the missed deltas instead of a full snapshot.
 *
 * A cursor exists only while it exactly describes the retained rows: an authoritative snapshot sets it,
 * each delta raises it to its `sequence`, and anything it cannot account for (a snapshot or delta without a
 * sequence, `snapshot-required`, an unknown server build) drops it, so the next subscription loads a snapshot.
 * Project enrichment snapshots never move it: their `snapshotSequence` can be ahead of the deltas delivered.
 * Not thread-safe; the client calls it under its lifecycle lock.
 */
internal class ShellResume(private val clockMillis: () -> Long = System::currentTimeMillis) {
    private val cursors = mutableMapOf<String, ShellCursor>()
    private val sequences = mutableMapOf<String, Long>()
    private var active: ShellOrigin? = null
    private var activeEnvironmentId: String? = null
    /** The active subscription started before its origin was known; see [beginBeforeOrigin]. */
    private var originPending = false
    private var replaying = false
    private var waitingForSync = false
    private var receivedAuthoritativeSnapshot = false

    fun cursor(environmentId: String): ShellCursor? = cursors[environmentId]

    fun sequence(environmentId: String): Long? = sequences[environmentId]

    /**
     * Whether [environmentId] has a cursor that could resume [rows] if the server origin still matches. False means
     * no origin can make [begin] resume, so the subscription may start before `server.getConfig` answers.
     */
    fun mayResume(environmentId: String, rows: ShellRows): Boolean {
        val cursor = cursors[environmentId] ?: return false
        val age = clockMillis() - cursor.snapshotAtMillis
        return cursor.origin != null && cursor.rows.sameAs(rows) && age in 0 until SHELL_RESUME_MAX_AGE_MS
    }

    /**
     * Starts a snapshot subscription for [environmentId] before the server origin is known (only when [mayResume] is
     * false). The snapshot it records waits for [originKnown]: a known origin completes the cursor, none drops it.
     */
    fun beginBeforeOrigin(environmentId: String, retainedEnvironments: Set<String>) {
        cursors.keys.retainAll(retainedEnvironments + environmentId)
        sequences.keys.retainAll(retainedEnvironments + environmentId)
        activeEnvironmentId = environmentId
        active = null
        originPending = true
        replaying = false; waitingForSync = true; receivedAuthoritativeSnapshot = false
        cursors.remove(environmentId)
        sequences.remove(environmentId)
    }

    /** The origin of a subscription started with [beginBeforeOrigin]; a no-op otherwise. */
    fun originKnown(origin: ShellOrigin?) {
        if (!originPending) return
        originPending = false
        active = origin
        val environmentId = activeEnvironmentId ?: return
        val cursor = cursors[environmentId] ?: return
        if (origin == null) cursors.remove(environmentId) else cursors[environmentId] = cursor.copy(origin = origin)
    }

    /**
     * Starts a shell subscription for [environmentId] showing [rows]. Returns the `afterSequence` to resume
     * from, or null to load a snapshot: only the very rows the cursor was recorded with resume. Cursors of
     * environments not in [retainedEnvironments] are dropped with their rows.
     */
    fun begin(environmentId: String, origin: ShellOrigin?, rows: ShellRows, retainedEnvironments: Set<String>): Long? {
        cursors.keys.retainAll(retainedEnvironments + environmentId)
        sequences.keys.retainAll(retainedEnvironments + environmentId)
        activeEnvironmentId = environmentId
        active = origin
        originPending = false
        val cursor = cursors[environmentId]
        val age = cursor?.let { clockMillis() - it.snapshotAtMillis }
        val resumable = cursor != null && cursor.rows.sameAs(rows) && origin != null && cursor.origin == origin &&
            age != null && age in 0 until SHELL_RESUME_MAX_AGE_MS
        replaying = resumable; waitingForSync = true; receivedAuthoritativeSnapshot = false
        if (!resumable) { cursors.remove(environmentId); sequences.remove(environmentId); return null }
        sequences[environmentId] = cursor.sequence
        return cursor.sequence
    }

    /**
     * Installs a cursor read back from the local cache for rows restored as [cursor]'s [ShellCursor.rows]. It resumes
     * only under the same rules as any other ([begin]: same origin, same row lists, younger than
     * [SHELL_RESUME_MAX_AGE_MS]); a cursor without an origin or with a negative sequence is ignored.
     */
    fun restore(environmentId: String, cursor: ShellCursor) {
        if (cursor.origin == null || cursor.origin.environmentId != environmentId || cursor.sequence < 0) return
        cursors[environmentId] = cursor
        sequences[environmentId] = cursor.sequence
    }

    /** Drops the active environment's cursor; the next subscription loads a snapshot. */
    fun invalidate() {
        activeEnvironmentId?.let { cursors.remove(it); sequences.remove(it) }
        replaying = false; waitingForSync = true; receivedAuthoritativeSnapshot = false
    }

    /** Drops the cursor of [environmentId], or every cursor when null. */
    fun forget(environmentId: String?) {
        if (environmentId == null) { cursors.clear(); sequences.clear() }
        else { cursors.remove(environmentId); sequences.remove(environmentId) }
    }

    /** Records [item] after the client applied it to the active environment's rows, which are now [rows]. */
    fun applied(item: JsonObject, rows: ShellRows) {
        val environmentId = activeEnvironmentId ?: return
        when ((item["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            "snapshot" -> if (item["resolvedRepositoryIdentityRoots"] !is JsonArray) {
                receivedAuthoritativeSnapshot = true
                val origin = active
                val sequence = (item["snapshot"] as? JsonObject)?.sequence("snapshotSequence")
                if (sequence == null) { cursors.remove(environmentId); sequences.remove(environmentId) }
                else {
                    sequences[environmentId] = sequence
                    if (origin == null && !originPending) cursors.remove(environmentId)
                    else cursors[environmentId] = ShellCursor(origin, sequence, clockMillis(), rows, (item["snapshot"] as? JsonObject)?.eventLogId())
                }
                return
            }
            "snapshot-required" -> { cursors.remove(environmentId); sequences.remove(environmentId); return }
            in shellDeltaKinds -> {
                val sequence = item.sequence("sequence")
                if (sequence == null) { cursors.remove(environmentId); sequences.remove(environmentId); return }
                sequences[environmentId]?.let { prev -> sequences[environmentId] = maxOf(sequence, prev) }
                val cursor = cursors[environmentId] ?: return
                if (cursor.origin != active) { cursors.remove(environmentId); return }
                cursors[environmentId] = cursor.copy(sequence = maxOf(sequence, cursor.sequence), rows = rows)
                return
            }
            "synchronized" -> {
                val wasWaiting = waitingForSync
                waitingForSync = false
                val through = item.sequence("throughSequence")
                // The server accepted the cursor, so later events extend it under the server's own id.
                item.eventLogId()?.let { id -> cursors[environmentId]?.let { cursors[environmentId] = it.copy(eventLogId = id) } }
                if (wasWaiting && replaying && !receivedAuthoritativeSnapshot && through != null) {
                    sequences[environmentId]?.let { prev -> if (through > prev) sequences[environmentId] = through }
                    cursors[environmentId]?.let { cursor ->
                        if (cursor.origin == active && through > cursor.sequence) {
                            cursors[environmentId] = cursor.copy(sequence = through, rows = rows)
                            return
                        }
                    }
                }
            }
        }
        // Enrichment and markers keep the sequence; the rows they leave are still the cursor's.
        cursors[environmentId]?.let { cursors[environmentId] = it.copy(rows = rows) }
    }
}
