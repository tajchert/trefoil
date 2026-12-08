/* Per-cwd provider workspace snapshot refresh adapted from T3 Code (MIT): packages/client-runtime/src/providerSkills.ts
 * (`planProviderWorkspaceSnapshotRefresh`, `failProviderWorkspaceSnapshotRefresh`), packages/client-runtime/src/state/server.ts
 * (`snapshotBasis`) and packages/contracts/src/server.ts (`ServerProviderWorkspaceSnapshot`, its TTL and pending check).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.ProviderCommandCatalog
import com.tajchert.trefoil.core.model.ProviderSkill
import com.tajchert.trefoil.core.model.ProviderSlashCommand
import com.tajchert.trefoil.core.protocol.objects
import com.tajchert.trefoil.core.protocol.string
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/** T3 `PROVIDER_WORKSPACE_SNAPSHOT_TTL_MS`. */
internal const val COMMAND_CATALOG_TTL_MS = 5 * 60_000L
/** A failed or pending scan waits this long before the next attempt. */
internal const val COMMAND_CATALOG_RETRY_COOLDOWN_MS = 10_000L
/** Scans per TTL window; a cwd that never scans (a deleted worktree) would otherwise retry forever. */
internal const val COMMAND_CATALOG_MAX_ATTEMPTS = 3
internal const val COMMAND_CATALOG_MAX_ENTRIES = 32
internal const val COMMAND_CATALOG_TIMEOUT_MS = 30_000L

/** `server.refreshProviders` input for one provider instance's workspace snapshot of [cwd]. */
internal fun commandCatalogRequest(instanceId: String, cwd: String, fresh: Boolean): JsonObject = buildJsonObject {
    put("instanceId", instanceId)
    put("cwd", cwd)
    put("workspaceSnapshotsOnDemand", true)
    put("providerCatalogsOnDemand", true)
    if (fresh) put("fresh", true)
}

/**
 * The provider-wide fields a workspace snapshot builds on (T3 `snapshotBasis`): `enabled`, the `catalogDigest` (or the
 * machine lists where a server sends no digest) and `workspaceRescannedAt`. A change means a held snapshot no longer applies.
 */
internal fun commandCatalogBasis(provider: JsonObject): JsonObject = buildJsonObject {
    provider["enabled"]?.let { put("enabled", it) }
    val digest = provider["catalogDigest"]
    if (digest != null) put("catalogDigest", digest)
    else { provider["slashCommands"]?.let { put("slashCommands", it) }; provider["skills"]?.let { put("skills", it) } }
    provider["workspaceRescannedAt"]?.let { put("workspaceRescannedAt", it) }
}

/** The provider-level lists of [provider] as a catalog for [cwd]: what a server without per-cwd snapshots offers. */
internal fun providerLevelCommandCatalog(provider: JsonObject, cwd: String): ProviderCommandCatalog =
    ProviderCommandCatalog(provider.string("instanceId"), cwd, parseSlashCommands(provider["slashCommands"]), parseSkills(provider["skills"]))

/** A `server.refreshProviders` reply's snapshot for [instanceId] in [cwd]: its catalog and `checkedAt` (epoch ms, null if unreadable). */
internal class CommandCatalogSnapshot(val catalog: ProviderCommandCatalog, val checkedAtMillis: Long?)

/** The snapshot of [reply] whose `cwd` matches; it replaces the provider-level lists. Null without one. `models` are ignored. */
internal fun commandCatalogSnapshot(reply: JsonElement, instanceId: String, cwd: String): CommandCatalogSnapshot? {
    val provider = (reply as? JsonObject)?.objects("providers")?.firstOrNull { it.string("instanceId") == instanceId } ?: return null
    val snapshot = provider.objects("workspaceSnapshots").firstOrNull { it.string("cwd") == cwd } ?: return null
    val pending = snapshot.catalogFlag("slashCommandsPending") == true || snapshot.catalogFlag("modelsPending") == true
    val checkedAt = runCatching { Instant.parse(snapshot.string("checkedAt")).toEpochMilli() }.getOrNull()
    return CommandCatalogSnapshot(
        ProviderCommandCatalog(instanceId, cwd, parseSlashCommands(snapshot["slashCommands"]), parseSkills(snapshot["skills"]), pending),
        checkedAt,
    )
}

private fun JsonObject.catalogFlag(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.catalogText(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

/** Wire `ServerProviderSlashCommand`s, leniently: entries without a name are skipped, additive fields ignored. */
internal fun parseSlashCommands(value: JsonElement?): List<ProviderSlashCommand> =
    (value as? JsonArray).orEmpty().mapNotNull { element ->
        val command = element as? JsonObject ?: return@mapNotNull null
        val name = command.catalogText("name") ?: return@mapNotNull null
        ProviderSlashCommand(name, command.catalogText("description"), (command["input"] as? JsonObject)?.catalogText("hint"))
    }

/** Wire `ServerProviderSkill`s, leniently: entries without a name are skipped; a missing `enabled` reads as enabled. */
internal fun parseSkills(value: JsonElement?): List<ProviderSkill> =
    (value as? JsonArray).orEmpty().mapNotNull { element ->
        val skill = element as? JsonObject ?: return@mapNotNull null
        val name = skill.catalogText("name") ?: return@mapNotNull null
        ProviderSkill(
            name = name,
            path = skill.catalogText("path").orEmpty(),
            enabled = skill.catalogFlag("enabled") != false,
            displayName = skill.catalogText("displayName"),
            description = skill.catalogText("description"),
            shortDescription = skill.catalogText("shortDescription"),
            scope = skill.catalogText("scope"),
            userInvocable = skill.catalogFlag("userInvocable") != false,
        )
    }

/**
 * Per-connection cache of provider command catalogs, keyed by instance and cwd (the client is per environment). Not
 * thread-safe: the owner calls it under its lock and [clear]s it whenever the connection ends.
 *
 * A complete snapshot stays fresh for [COMMAND_CATALOG_TTL_MS] from its `checkedAt` (or from when it arrived, so a server
 * clock behind this one cannot loop rescans). A pending snapshot, a reply without one, or a failure cools down
 * [COMMAND_CATALOG_RETRY_COOLDOWN_MS] and is retried at most [COMMAND_CATALOG_MAX_ATTEMPTS] times per TTL window. A
 * changed provider basis drops the entry. At most [COMMAND_CATALOG_MAX_ENTRIES] entries are kept, least recently used
 * evicted first. Concurrent callers for one key share its in-flight request.
 */
internal class ProviderCommandCatalogs(private val clock: () -> Long) {
    private data class Key(val instanceId: String, val cwd: String)

    private class Entry(val basis: JsonObject) {
        /** The last snapshot's catalog, complete or pending; null before any. */
        var catalog: ProviderCommandCatalog? = null
        var checkedAt: Long? = null
        var receivedAt: Long? = null
        /** Start of the current attempt window. */
        var windowStart: Long? = null
        var failedAttempts = 0
        var retryNotBefore: Long? = null
        var request: Deferred<ProviderCommandCatalog?>? = null
        val complete get() = catalog?.pending == false
    }

    sealed interface Plan {
        /** Fresh: answer with it. */
        data class Cached(val catalog: ProviderCommandCatalog) : Plan
        /** Cooling down or out of attempts: answer with what is held (null: nothing held). */
        data class Hold(val catalog: ProviderCommandCatalog?) : Plan
        /** A request for the key is in flight: await it. */
        data class Join(val request: Deferred<ProviderCommandCatalog?>) : Plan
        /** Send a request and register it with [started]. */
        data object Fetch : Plan
    }

    private val entries = object : LinkedHashMap<Key, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>): Boolean = size > COMMAND_CATALOG_MAX_ENTRIES
    }

    val size: Int get() = entries.size

    fun clear() { entries.clear() }

    /** The held catalog (possibly stale or pending) while [basis] still matches; null when unknown. */
    fun peek(instanceId: String, cwd: String, basis: JsonObject): ProviderCommandCatalog? =
        current(Key(instanceId, cwd), basis)?.catalog

    fun plan(instanceId: String, cwd: String, basis: JsonObject, fresh: Boolean): Plan {
        val key = Key(instanceId, cwd)
        val entry = current(key, basis) ?: Entry(basis).also { entries[key] = it }
        entry.request?.let { return Plan.Join(it) }
        val now = clock()
        if (fresh) return startWindow(entry, now)
        if (entry.complete && (entry.checkedAt.isFresh(now) || entry.receivedAt.isFresh(now))) return Plan.Cached(entry.catalog!!)
        entry.retryNotBefore?.let { if (now < it) return Plan.Hold(entry.catalog) else entry.retryNotBefore = null }
        val windowOpen = entry.windowStart?.let { now - it in 0 until COMMAND_CATALOG_TTL_MS } == true
        if (windowOpen && entry.failedAttempts >= COMMAND_CATALOG_MAX_ATTEMPTS) return Plan.Hold(entry.catalog)
        return startWindow(entry, now)
    }

    /** Registers the request a [Plan.Fetch] sent for the key. */
    fun started(instanceId: String, cwd: String, request: Deferred<ProviderCommandCatalog?>) {
        entries[Key(instanceId, cwd)]?.request = request
    }

    /**
     * Records the outcome of [request] for the key: [snapshot] from the reply, or null when the reply had none or the
     * request failed. Returns the catalog to answer with (null: nothing held). An entry replaced meanwhile (the basis
     * changed) is left alone.
     */
    fun finished(instanceId: String, cwd: String, request: Deferred<ProviderCommandCatalog?>, snapshot: CommandCatalogSnapshot?): ProviderCommandCatalog? {
        val entry = entries[Key(instanceId, cwd)]?.takeIf { it.request === request } ?: return snapshot?.catalog
        entry.request = null
        val now = clock()
        if (snapshot != null) entry.catalog = snapshot.catalog
        if (snapshot != null && !snapshot.catalog.pending) {
            entry.checkedAt = snapshot.checkedAtMillis
            entry.receivedAt = now
            entry.windowStart = null; entry.failedAttempts = 0; entry.retryNotBefore = null
        } else {
            entry.failedAttempts++
            entry.retryNotBefore = if (entry.failedAttempts < COMMAND_CATALOG_MAX_ATTEMPTS) now + COMMAND_CATALOG_RETRY_COOLDOWN_MS else null
        }
        return entry.catalog
    }

    private fun current(key: Key, basis: JsonObject): Entry? {
        val entry = entries[key] ?: return null
        if (entry.basis == basis) return entry
        entries.remove(key)
        return null
    }

    private fun startWindow(entry: Entry, now: Long): Plan {
        if (entry.windowStart?.let { now - it in 0 until COMMAND_CATALOG_TTL_MS } != true) { entry.windowStart = now; entry.failedAttempts = 0 }
        return Plan.Fetch
    }

    private fun Long?.isFresh(now: Long) = this != null && now - this < COMMAND_CATALOG_TTL_MS
}
