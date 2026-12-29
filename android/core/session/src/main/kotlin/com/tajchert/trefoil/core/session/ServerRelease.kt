package com.tajchert.trefoil.core.session

/* Server self-update wire and release lookup (`protocol/SERVER_UPDATE.md`), adapted from T3 Code (MIT):
 * packages/contracts/src/{auth.ts,server.ts,environment.ts}, packages/shared/src/cliRelease.ts,
 * apps/mobile/src/features/settings/environment-maintenance.ts and packages/client-runtime/src/state/server.ts.
 * Copyright (c) 2026 T3 Tools Inc. See protocol/T3-LICENSE.txt.
 */

import com.tajchert.trefoil.core.model.ServerInstallation
import com.tajchert.trefoil.core.model.ServerLifecycleReady
import com.tajchert.trefoil.core.model.ServerMaintenance
import com.tajchert.trefoil.core.model.ServerReleaseCheck
import com.tajchert.trefoil.core.model.ServerSelfUpdateKind
import com.tajchert.trefoil.core.model.ServerUpdateAccepted
import com.tajchert.trefoil.core.model.ServerUpdateException
import com.tajchert.trefoil.core.model.ServerUpdateOutcome
import com.tajchert.trefoil.core.model.ServerUpdateStage
import com.tajchert.trefoil.core.model.compareT3Versions
import com.tajchert.trefoil.core.model.t3ReleaseChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val ENVIRONMENT_MAINTAIN_SCOPE = "environment:maintain"
private const val LEGACY_MAINTAIN_PARENT = "orchestration:operate"
/** T3 ServerSelfUpdateInput.targetVersion: an exact npm version, never a dist-tag. */
private val EXACT_VERSION = Regex("""^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$""")
private const val MAX_REASON_CHARS = 300

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
private fun JsonObject.boolField(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
private fun JsonObject.child(key: String): JsonObject? = get(key) as? JsonObject
private fun JsonObject.strings(key: String): List<String>? =
    (get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

/**
 * T3 `sessionGrantsScope(session, "environment:maintain")`: an explicit `permissions` list decides alone; else a
 * `scopes` grant, or, on servers whose `auth` descriptor predates `serverUpdateScope`, `orchestration:operate`.
 */
internal fun grantsEnvironmentMaintain(session: JsonObject): Boolean {
    if (session.boolField("authenticated") != true) return false
    session.strings("permissions")?.let { return ENVIRONMENT_MAINTAIN_SCOPE in it }
    val scopes = session.strings("scopes").orEmpty()
    if (ENVIRONMENT_MAINTAIN_SCOPE in scopes) return true
    if (session.child("auth")?.containsKey("serverUpdateScope") == true) return false
    return LEGACY_MAINTAIN_PARENT in scopes
}

/** `capabilities.serverInstallation`; an unknown or malformed entry is null (T3 ForwardCompatibleOptional). */
internal fun serverInstallation(capabilities: JsonObject): ServerInstallation? {
    val value = capabilities.child("serverInstallation") ?: return null
    // Paths are not trimmed: a path that differs from the installed one would update the wrong home.
    fun path(key: String) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
    return when (val kind = value.text("kind")) {
        "npx", "pnpm-dlx", "bunx" -> ServerInstallation(kind)
        "npm-global" -> value.text("prefix")?.let { ServerInstallation(kind, prefix = it) }
        "t3-launcher" -> {
            val launcher = path("launcher"); val baseDir = path("baseDir")
            if (launcher != null && baseDir != null) ServerInstallation(kind, launcher = launcher, baseDir = baseDir) else null
        }
        else -> null
    }
}

/**
 * The self-update facts of a connected server: its config's `environment` (version, capabilities), `managedPolicy`
 * and the session's grants. Null when the config names no server version.
 */
internal fun parseServerMaintenance(environmentId: String, config: JsonObject, session: JsonObject): ServerMaintenance? {
    val environment = config.child("environment") ?: return null
    val version = environment.text("serverVersion") ?: return null
    val capabilities = environment.child("capabilities") ?: JsonObject(emptyMap())
    val policy = config.child("managedPolicy")
    val updatesOff = policy?.child("limits")?.child("updates")?.text("mode") == "off"
    return ServerMaintenance(
        environmentId = environmentId,
        serverVersion = version,
        selfUpdate = ServerSelfUpdateKind.fromWire(capabilities.text("serverSelfUpdate")),
        desktopAppUpdate = capabilities.boolField("desktopAppUpdate") == true,
        progress = capabilities.boolField("serverSelfUpdateProgress") == true,
        npmReleaseLookup = capabilities.boolField("npmReleaseLookup") == true,
        installation = serverInstallation(capabilities),
        // T3 managedUpdatesMessage needs the organization; a policy without one still turns updates off.
        updatesManagedBy = if (updatesOff) policy?.text("organization") ?: "Your organization" else null,
        canMaintain = grantsEnvironmentMaintain(session),
        refusedUpdates = refusedUpdates(config),
    )
}

/** `ServerConfig.refusedUpdates`; the first entry for a version wins, malformed entries are skipped. */
internal fun refusedUpdates(config: JsonObject): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (entry in (config["refusedUpdates"] as? JsonArray).orEmpty()) {
        val refusal = entry as? JsonObject ?: continue
        val target = refusal.text("targetVersion") ?: continue
        out.putIfAbsent(target, (refusal.text("reason") ?: continue).take(MAX_REASON_CHARS))
    }
    return out
}

/** The npm dist-tag of [channel]; Preview builds have none and are looked up on GitHub. */
internal fun npmReleaseSpec(channel: String): String? = when (channel) {
    "stable" -> "latest"
    "nightly" -> "nightly"
    else -> null
}

internal fun npmReleasePayload(spec: String): JsonObject = buildJsonObject { put("spec", spec) }

internal data class NpmRelease(val version: String, val databaseMigration: Int?)

/** `server.getNpmRelease` success: `{version, databaseMigration?}` or null (no such release). Unparsable throws. */
internal fun npmRelease(reply: JsonElement?): NpmRelease? {
    if (reply == null || reply is kotlinx.serialization.json.JsonNull) return null
    val value = reply as? JsonObject ?: throw ServerUpdateException("The server's release lookup was not understood.")
    val version = value.text("version") ?: throw ServerUpdateException("The server's release lookup was not understood.")
    return NpmRelease(version, value.int("databaseMigration"))
}

/** Offers [found] only when it is an exact version on [fromVersion]'s track and newer (T3 findEnvironmentUpdate). */
internal fun releaseOffer(fromVersion: String, found: String?, databaseMigration: Int? = null): ServerReleaseCheck {
    val offered = found?.takeIf {
        EXACT_VERSION.matches(it) && t3ReleaseChannel(it) == t3ReleaseChannel(fromVersion) && compareT3Versions(it, fromVersion) > 0
    }
    return ServerReleaseCheck(fromVersion, offered, databaseMigration.takeIf { offered != null })
}

internal fun exactT3Version(version: String): Boolean = EXACT_VERSION.matches(version)

/** T3 ServerSelfUpdateInput, without a track switch (`channel`) or staging (`stageOnly`). */
internal fun serverUpdatePayload(targetVersion: String, targetDatabaseMigration: Int?): JsonObject = buildJsonObject {
    put("targetVersion", targetVersion)
    if (targetDatabaseMigration != null) put("targetDatabaseMigration", targetDatabaseMigration)
}

internal sealed interface ServerUpdateEvent {
    data class Progress(val stage: ServerUpdateStage) : ServerUpdateEvent
    data class Complete(val accepted: ServerUpdateAccepted) : ServerUpdateEvent
}

/** One `server.updateServerWithProgress` chunk value; null when not understood. */
internal fun serverUpdateEvent(value: JsonObject): ServerUpdateEvent? = when (value.text("type")) {
    "progress" -> when (value.text("stage")) {
        "downloading" -> ServerUpdateEvent.Progress(ServerUpdateStage.Downloading)
        "installing" -> ServerUpdateEvent.Progress(ServerUpdateStage.Installing)
        else -> null
    }
    "complete" -> value.child("result")?.let(::serverUpdateResult)?.let { ServerUpdateEvent.Complete(it) }
    else -> null
}

/** T3 ServerSelfUpdateResult `{targetVersion, method, updateId?}`; a desktop token is never kept. */
internal fun serverUpdateResult(value: JsonElement?): ServerUpdateAccepted? {
    val result = value as? JsonObject ?: return null
    val target = result.text("targetVersion") ?: return null
    val method = result.text("method") ?: return null
    return ServerUpdateAccepted(target, method, result.text("updateId"))
}

/** The reason of a typed `ServerSelfUpdateError` / `ServerNpmReleaseError`, or an `EnvironmentAuthorizationError` message. */
internal fun serverUpdateRefusal(error: JsonObject?): String? {
    error ?: return null
    val text = when (error.text("_tag")) {
        "ServerSelfUpdateError", "ServerNpmReleaseError" -> error.text("reason")
        "EnvironmentAuthorizationError" -> error.text("message") ?: "This session may not update T3 Code."
        else -> null
    }
    return text?.take(MAX_REASON_CHARS)
}

/** One `subscribeServerLifecycle` value when it is a `ready` event; welcome and other events are null. */
internal fun serverLifecycleReady(event: JsonObject): ServerLifecycleReady? {
    if (event.text("type") != "ready") return null
    val payload = event.child("payload") ?: return null
    val version = payload.child("environment")?.text("serverVersion") ?: return null
    val outcome = payload.child("updateOutcome")?.let { value ->
        val id = value.text("id") ?: return@let null
        ServerUpdateOutcome(id, value.text("fromVersion").orEmpty(), value.text("targetVersion").orEmpty(),
            value.text("status") ?: return@let null, value.text("reason")?.take(MAX_REASON_CHARS))
    }
    return ServerLifecycleReady(payload.text("at").orEmpty(), version, outcome)
}

private val RELEASE_TAG = Regex("""^v(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)$""")
private val ATOM_TAG = Regex("""<id>tag:github\.com,2008:Repository/\d+/([^<]+)</id>""")

/** T3 newestCliReleaseVersion: the first published `vX.Y.Z[-pre]` tag on [channel], in the order given. */
internal fun newestReleaseVersion(releases: List<Pair<String, Boolean>>, channel: String): String? {
    for ((tag, draft) in releases) {
        if (draft) continue
        val version = RELEASE_TAG.find(tag)?.groupValues?.get(1) ?: continue
        if (t3ReleaseChannel(version) == channel) return version
    }
    return null
}

internal fun atomReleaseTags(feed: String): List<String> = ATOM_TAG.findAll(feed).map { it.groupValues[1] }.toList()

/** T3's public release locations; tests point both at a local server. */
data class ServerReleaseUrls(
    val releasesPage: HttpUrl = "https://github.com/pingdotgg/t3code/releases".toHttpUrl(),
    val releasesApi: HttpUrl = "https://api.github.com/repos/pingdotgg/t3code/releases".toHttpUrl(),
)

/**
 * The newest T3 Code release on GitHub for a server version's track, as T3 mobile `findEnvironmentUpdate`: Stable
 * reads `releases/latest` as JSON, Nightly and Preview the `releases.atom` feed, then the paged releases API when the
 * feed's ten entries hold none of that track. No credentials, HTTPS only (loopback is allowed for tests), and nothing
 * about the request or reply is logged.
 */
class ServerReleaseLookup(http: OkHttpClient, private val urls: ServerReleaseUrls = ServerReleaseUrls()) {
    private val http = http.newBuilder().followRedirects(true).followSslRedirects(false).build()

    /** The newest release on [currentVersion]'s track, or null when it is not newer. Throws [ServerUpdateException]. */
    suspend fun newerRelease(currentVersion: String): String? {
        val channel = t3ReleaseChannel(currentVersion)
        val pageUrl = urls.releasesPage
        val version = if (channel == "stable") {
            val latest = parse(fetch(pageUrl.newBuilder().addPathSegment("latest").build(), "application/json")) as? JsonObject
            newestReleaseVersion(listOfNotNull(latest?.text("tag_name")?.let { it to false }), channel)
        } else {
            val atom = pageUrl.newBuilder().encodedPath(pageUrl.encodedPath.trimEnd('/') + ".atom").build()
            newestReleaseVersion(atomReleaseTags(fetch(atom, "application/atom+xml")).map { it to false }, channel)
        } ?: pagedRelease(channel)
            ?: throw ServerUpdateException("No $channel release was found.")
        return version.takeIf { compareT3Versions(it, currentVersion) > 0 }
    }

    /** Pages until the track matches; nightlies can push preview or stable releases past the first page. */
    private suspend fun pagedRelease(channel: String): String? {
        for (page in 1..MAX_PAGES) {
            val url = urls.releasesApi.newBuilder().setQueryParameter("per_page", PAGE_SIZE.toString()).setQueryParameter("page", page.toString()).build()
            val releases = (parse(fetch(url, "application/vnd.github+json")) as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?: throw ServerUpdateException("Could not read the release list. Try again.")
            newestReleaseVersion(releases.mapNotNull { r -> r.text("tag_name")?.let { it to (r.boolField("draft") == true) } }, channel)?.let { return it }
            if (releases.size < PAGE_SIZE) return null
        }
        return null
    }

    private fun parse(body: String): JsonElement =
        try { Json.parseToJsonElement(body) } catch (_: Exception) { throw ServerUpdateException("Could not read the release list. Try again.") }

    private suspend fun fetch(url: HttpUrl, accept: String): String {
        if (!url.isHttps && url.host != "localhost" && url.host != "127.0.0.1") throw ServerUpdateException("Release checks need HTTPS.")
        val call = http.newCall(Request.Builder().url(url).header("Accept", accept).build())
        val response = try { call.await() } catch (error: IOException) { throw ServerUpdateException("Could not check releases. Check the network and try again.", error) }
        return response.use {
            if (!it.isSuccessful) throw ServerUpdateException("Could not check releases (${it.code}). Try again.")
            withContext(Dispatchers.IO) {
                try {
                    val source = it.body?.source() ?: throw ServerUpdateException("Could not check releases. Try again.")
                    if (source.request(MAX_BODY_BYTES + 1)) throw ServerUpdateException("The release list was too large. Try again.")
                    source.buffer.readUtf8()
                } catch (error: IOException) { throw ServerUpdateException("Could not check releases. Check the network and try again.", error) }
            }
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) { if (continuation.isActive) continuation.resume(response) else response.close() }
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
        })
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val MAX_PAGES = 10
        const val MAX_BODY_BYTES = 8L * 1024 * 1024
    }
}
