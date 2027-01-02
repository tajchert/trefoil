package com.tajchert.trefoil.core.session

import java.net.URI
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val FRESH_THREAD_WAIT_MS = 3_000L
private const val SETUP_RETRY_TIMEOUT_MS = 120_000L
/** From the start of a connect, how long better-ranked routes may take to answer before a verified one is chosen without them. */
internal const val ROUTE_HEAD_START_MS = 500L
/** T3 `FAILED_ROUTE_RETRY_MS`: a route that failed at once is asked again after this, while the others are still silent. */
private const val FAILED_ROUTE_RETRY_MS = 250L
/**
 * T3 `NEARBY_ROUTE_GRACE_MS`: the same wait when all of those routes were silent in the last connect ([SilentRoutes]). Also
 * what LAN routes still silent get once a farther direct route verified: a reachable LAN answers about as soon as that.
 */
internal const val SILENT_ROUTE_GRACE_MS = 100L
internal fun routeHeadStartMillis(silentBefore: Boolean): Long = if (silentBefore) SILENT_ROUTE_GRACE_MS else ROUTE_HEAD_START_MS
private const val LINK_STATE_TIMEOUT_MS = 5_000L
/** Shortest gap between two bounded-window refetches of the selected thread while its events stream in. */
internal const val THREAD_REFRESH_INTERVAL_MS = 400L
/** Two display frames at 60 Hz: a streamed burst repaints at most this often (T3 d090ef318ba coalesces per frame). */
internal const val PRESENTATION_FRAME_MS = 32L
/** T3 `UNANSWERED_REQUEST_CHECK_EVERY`: a request no frame has followed for this long checks the socket ([probeStalledSocket]). */
internal const val UNANSWERED_REQUEST_MS = 1_000L
/** T3 `SILENT_SOCKET_CHECK_AFTER`: a socket probe still unanswered this long asks the host over HTTP. */
internal const val SILENT_SOCKET_CHECK_AFTER_MS = 500L
/** T3 `SILENT_SOCKET_RECHECK_EVERY`: a radio still waking up or a stale pooled connection can fail one host check. */
private const val SILENT_SOCKET_RECHECK_MS = 1_000L
/** T3 `REMOTE_SILENT_SOCKET_AFTER`: off the LAN one lost packet can stall a live socket for a second. The limit on a slow link. */
internal const val REMOTE_SILENT_SOCKET_AFTER_MS = 2_500L
/** The limit on a link without delay: a retransmit after one lost packet takes about this long on top of the round trips. */
internal const val REMOTE_SILENT_SOCKET_BASE_MS = 1_000L
/** How long a socket off the LAN may stay silent when the host itself answered in [hostCheckMillis]: a fast link needs less. */
internal fun remoteSilentSocketAfterMillis(hostCheckMillis: Long): Long =
    (REMOTE_SILENT_SOCKET_BASE_MS + 5 * hostCheckMillis).coerceAtMost(REMOTE_SILENT_SOCKET_AFTER_MS)
/** T3 `RESUME_REPLACEMENT_AFTER`: a resumed socket silent this long after its ping is checked against the host. */
internal const val RESUME_REPLACEMENT_AFTER_MS = 150L
/** T3 `RESUME_HOST_CHECK_EVERY` / `RESUME_HOST_CHECKS`: host checks after a resume, spaced while the radio wakes up. */
internal const val RESUME_HOST_CHECK_EVERY_MS = 300L
internal const val RESUME_HOST_CHECKS = 3
/** T3 `RESUME_HOST_CHECK_LIMIT`: one host check beside a silent socket. */
private const val HOST_CHECK_LIMIT_MS = 1_000L
/** T3 `REPLACEMENT_RETRY_DELAY_MS`: the first wait before the host is asked again after a network change; each next one doubles. */
private const val NETWORK_CHANGE_HOST_RECHECK_MS = 250L
/** The least a socket gets to answer its ping after a network change, however soon the host answers. */
internal const val NETWORK_CHANGE_SOCKET_GRACE_MS = 150L
/** The same while a command awaits its outcome. */
internal const val NETWORK_CHANGE_BUSY_GRACE_MS = 1_000L
internal fun networkChangeGraceMillis(idle: Boolean): Long = if (idle) NETWORK_CHANGE_SOCKET_GRACE_MS else NETWORK_CHANGE_BUSY_GRACE_MS
/** T3 `MAX_TEXT_DELTA_RESYNCS`: text deltas that failed to apply this often for one thread stop being asked for. */
internal const val MAX_TEXT_DELTA_RESYNCS = 2
/** A refused pairing code on a host that can bind codes to another app's sign-in key (T3 `sessionKeyPairing`). */
internal const val PAIRING_REFUSED_BINDABLE = "This pairing link was refused. It expired, was already used, or belongs to another app's sign-in (such as T3 Connect). Generate a new pairing link for this device."
private const val UNSUPPORTED_PROTOCOL = "This environment does not support orchestration protocol 2"

/** Local and Tailnet addresses answer fast or not at all; public HTTPS, the tunnel and SSH forwards get longer. */
internal fun routePreflightTimeoutMillis(kind: RouteKind): Long = when (kind) {
    RouteKind.Lan, RouteKind.Tailnet -> 3_000L
    RouteKind.Public, RouteKind.Ssh, RouteKind.Tunnel -> 15_000L
}

/** `ServerConfig.directEndpoints`: null when absent (the server did not say); entries without a kind or URL are skipped. */
internal fun directEndpointHints(config: JsonObject): List<DirectEndpointHint>? {
    val entries = config["directEndpoints"] as? JsonArray ?: return null
    return entries.mapNotNull { entry ->
        val value = entry as? JsonObject ?: return@mapNotNull null
        val kind = (value["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val url = (value["httpBaseUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (kind.isEmpty() || url.isEmpty()) null else DirectEndpointHint(kind, url)
    }
}

/** `/api/connect/link-state` reply; every field is optional (`tunnelHostname` is newer than the protocol pin). */
internal fun tunnelHint(state: JsonObject): TunnelHint {
    fun flag(key: String) = (state[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val hostname = (state["tunnelHostname"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    return when {
        flag("linked") == false || flag("linkRevoked") == true -> TunnelHint.NotLinked
        flag("linked") == true && flag("managedTunnelActive") != false && hostname.isNotEmpty() -> TunnelHint.Active(hostname)
        else -> TunnelHint.Unknown
    }
}

/** Native direct-environment client. Mutations are never retried or replayed. */
class T3Client(
    private val scope: CoroutineScope,
    private val connectionTimeoutMillis: Long = 20_000,
    private val requestTimeoutMillis: Long = 30_000,
    /** `provider.mcpSignIn.*` may wait ~40 s on the provider (T3 Codex waits up to 10 s for the callback, then 30 s). */
    private val mcpSignInTimeoutMillis: Long = 90_000,
    /** Frames longer than this are not parsed; tests lower it (a test server cannot send a 16 MB frame). */
    private val maxFrameChars: Int = EffectRpc.MAX_FRAME_CHARS,
    private val usageClockMillis: () -> Long = System::currentTimeMillis,
    /** Descriptor preflight timeout per route kind during [connect]. */
    private val routeTimeoutMillis: (RouteKind) -> Long = ::routePreflightTimeoutMillis,
    /**
     * How long after the first route hint a first config snapshot's `directEndpoints` count as complete when no later
     * snapshot changed them. T3 bounds its full discovery (Tailscale probe) to a few seconds.
     */
    private val directEndpointsSettleMillis: Long = 10_000,
    /** This device's DPoP proof key, loaded lazily; needed for DPoP environments (null: bearer only). */
    dpopKey: (() -> DpopKey)? = null,
    /** Renews DPoP sessions; share one per process so renewals of an environment are serialized and persisted. */
    private val tokens: EnvironmentTokenRenewer = EnvironmentTokenRenewer(dpopKey),
    /**
     * Share one per process with the renewer and the probe: this client derives its own from it and keeps its connection
     * pool. A shared pool is never evicted by [close]; null gives this client a private pool that [close] evicts.
     */
    http: OkHttpClient? = null,
    /** How long [startSideChat] waits for the shell to list the forked side chat before giving up; tests lower it. */
    private val sideChatShellWaitMillis: Long = 10_000,
    /** Parses turn diffs off the main thread; see [loadTurnDiff]. */
    private val diffParser: DiffParser = UnifiedDiffParserAdapter,
    /** How long a PR mutation (`runAction`, `comment`) waits before its outcome counts as unknown. */
    private val pullRequestMutationTimeoutMillis: Long = 60_000,
    /** Client timeout of one `POST /api/pull-requests/diff` page (T3 `pullRequestDiffHttp`). */
    private val pullRequestDiffTimeoutMillis: Long = 60_000,
    /** Budget of `issues.list` / `issues.detail`, which wait on tracker APIs. */
    private val issueReadTimeoutMillis: Long = 45_000,
    /** Budget of one Find (`orchestration.searchThread`): the first one in a large thread reads and renders all of it. */
    private val threadFindTimeoutMillis: Long = 60_000,
    /** How long `threadHandoff.start` waits: the server answers only after the whole depart (pack, upload, import there). */
    private val handoffStartTimeoutMillis: Long = 600_000,
    /**
     * Ping interval. T3 `PING_TIMEOUT`: a server busy for a few seconds stops answering pings, so the socket is dropped
     * only when a whole interval (15 s) after a ping brought no frame of any kind.
     */
    private val heartbeatIntervalMillis: Long = 15_000,
    /** T3 `CONNECTION_PROBE_TIMEOUT`: how long [probeStalledSocket] waits for any frame when the host check cannot decide. */
    private val socketProbeTimeoutMillis: Long = 15_000,
    /**
     * This install's `server.reportClientActivity` client id (T3 mobile `mobile-<device id>`); null never reports, as for
     * a widget's short-lived client. An invalid id is treated as null.
     */
    clientActivityId: String? = null,
    /** How often a foreground app renews its activity lease; tests lower it. */
    private val clientActivityIntervalMillis: Long = CLIENT_ACTIVITY_INTERVAL_MS,
    /** Budget of one `server.refreshProviders` workspace snapshot read for the composer command menu. */
    private val providerCatalogTimeoutMillis: Long = COMMAND_CATALOG_TIMEOUT_MS,
    /** Shortest gap between the starts of two refetches of the selected thread's window during an event burst. */
    private val threadRefreshIntervalMillis: Long = THREAD_REFRESH_INTERVAL_MS,
    /** One frame of a live burst: applied stream items show together at most this often (see [presenter]). */
    presentationFrameMillis: Long = PRESENTATION_FRAME_MS,
    /** Where a live burst's presentation is derived, off [lifecycleLock]. */
    presentationContext: CoroutineContext = Dispatchers.Default,
    /** Encrypted on-disk copies of opened threads (see [ThreadDiskCache]); null keeps threads in memory only. */
    private val threadDiskCache: ThreadDiskCache? = null,
    /** Where [checkServerRelease] looks up releases on servers without `npmReleaseLookup`; tests point it at a local server. */
    private val releaseUrls: ServerReleaseUrls = ServerReleaseUrls(),
    /** T3 mobile `environmentReleaseCheckAtom`: a release check gives up after 20 s. */
    private val releaseCheckTimeoutMillis: Long = 20_000,
    /** How long [updateServer] follows the server's download and install before its outcome counts as unknown. */
    private val serverUpdateTimeoutMillis: Long = 900_000,
    /** Time since boot, sleep included, for ages that a wall clock change must not touch; the app passes `elapsedRealtime`. */
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    /** How long a DPoP upgrade by headers may take to open before a ticket replaces it; tests change it. */
    private val headerSocketPatienceMillis: Long = HEADER_SOCKET_PATIENCE_MS,
    /** How long a route's descriptor may stay silent before it is asked a second time ([hedged]); tests change it. */
    private val descriptorHedgeMillis: Long = 2_000,
    /** How long after its start a connect waits for better-ranked routes, by whether all of those were silent before; tests change it. */
    private val headStartMillis: (silentBefore: Boolean) -> Long = ::routeHeadStartMillis,
    /** How long a socket may stay silent after a network change once its host answered, by whether it is idle; tests change it. */
    private val networkChangeGraceMillis: (idle: Boolean) -> Long = ::networkChangeGraceMillis,
) : TrefoilClient {
    private val clientActivityId = clientActivityId?.takeIf(::clientActivityIdValid)
    private val authorizer = tokens.authorizer
    private var renewJob: Job? = null
    private val mutable = MutableStateFlow(ClientState())
    override val state: StateFlow<ClientState> = mutable.asStateFlow()
    private val maintenance = MutableStateFlow<ServerMaintenance?>(null)
    override val serverMaintenance: StateFlow<ServerMaintenance?> = maintenance.asStateFlow()
    /** The live connection's session grants, which [serverMaintenance] reads again with each config snapshot. */
    private var maintenanceSession: JsonObject? = null
    private val ownsPool = http == null
    private val http = (http ?: OkHttpClient()).newBuilder().followRedirects(false).followSslRedirects(false).build()
    /**
     * [http] limited to HTTP/1.1, for the requests that lead up to a socket (descriptor, session, ticket). OkHttp opens a
     * WebSocket over HTTP/1.1 only and pools connections per protocol list, so the upgrade reuses the connection these
     * left behind, where after an HTTP/2 request it would pay for a second TCP and TLS handshake. All of them use it: one
     * on [http] would open a connection of its own. Everything after the connect stays on [http].
     */
    private val handshakeHttp = this.http.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
    private val fileDownloads = mutableSetOf<Call>()
    /** Attachment uploads in flight; cancelled with the connection (never resumed or repeated). */
    private val attachmentCalls = mutableSetOf<Call>()
    private val headerUpgrades = HeaderUpgradeMemory(elapsedMillis)
    private val liveOrigins = LiveOrigins(elapsedMillis)
    private val evictionMutex = Mutex()
    private val silentRoutes = SilentRoutes()
    private val checkedDescriptors = CheckedDescriptors(elapsedMillis)
    @Volatile private var socket: WebSocket? = null
    /** The live socket's Ack batching (`?ackWindow`); replaced with each socket. Guarded by [lifecycleLock]. */
    private var chunkAcks = ChunkAcks()
    @Volatile private var generation = 0L
    private var heartbeat: Job? = null
    private var threadSubscription: String? = null
    /** Server setting `promptSuggestionsEnabled` of the live connection (missing or not a boolean: false). Guarded by [lifecycleLock]. */
    private var promptSuggestionsEnabled = false
    /** Request id of the live `orchestration.subscribePromptSuggestion` stream; null once it ended. */
    private var suggestionSubscription: String? = null
    /** Thread the suggestion stream was started for; kept after the stream ends so it is never retried for that thread. */
    private var suggestionThread: String? = null
    /** Bumped on every suggestion stream start and stop; a handler of an older stream never publishes. */
    private var suggestionGeneration = 0L
    /** Capability `htmlPreviewTheme` of the live connection (only a JSON `true`). Guarded by [lifecycleLock]. */
    private var htmlPreviewThemeSupported = false
    /** The device's current `html_render` theme (see [setHtmlPreviewTheme]); a device setting, kept across connections. */
    private var htmlPreviewTheme: HtmlPreviewTheme? = null
    /** Request id of the live `subscribeHtmlPreviewTheme` stream; null once it ended. */
    private var themeSubscription: String? = null
    /** Thread and theme the stream was started for; kept after the stream ends so it is never retried for that pair. */
    private var themeKey: Pair<String, HtmlPreviewTheme>? = null
    private val visits = ThreadVisitTracker()
    private var visitTimer: Job? = null
    private var threadViewing = false
    private var shellReady = false
    /** The current shell subscription (not just the connection) delivered its `synchronized` marker; see [checkpointShell]. */
    private var shellSynced = false
    /** The connect of this generation decided how to subscribe the shell; a cache restore after that is refused. */
    private var shellPlannedEpoch = -1L
    /** A thread selected before the shell of this connection was synchronized; subscribed (or dropped) at the marker. */
    private var deferredThread: String? = null
    /** Request id of the live `orchestration.subscribeShell` stream; replaced by [refreshThreads]. */
    private var shellSubscription: String? = null
    /** The shell stream that asked for `httpSnapshotFallback`, whose `snapshot-required` loads the HTTP snapshot. */
    private var shellHttpFallbackStream: String? = null
    /** The HTTP shell snapshot read in flight ([loadShellOverHttp]); cancelled with its connection or by a user refresh. */
    private var shellHttpLoad: Job? = null
    /** The connection ([generation]) whose HTTP shell snapshot failed: its resumes stop asking for the fallback. */
    private var shellHttpFallbackOffEpoch = -1L
    /** Completes when the current shell stream's snapshot is synchronized; shared by concurrent [refreshThreads] calls. */
    private var shellRefresh: CompletableDeferred<Unit>? = null
    /** The live shell subscription sent `afterSequence` and is still replaying deltas; a full refresh upgrades it. */
    private var shellReplaying = false
    /** A full refresh asked for before the connect subscribed the shell: that subscription is then a full snapshot. */
    private var shellFullWanted = false
    /** Test seam: runs once the config is parsed, just before the connection is published. */
    @Volatile internal var beforeConnectPublished: (() -> Unit)? = null
    /** Shell origin of the live connection from its first server config; what [resyncThreads] resumes against. */
    private var liveShellOrigin: ShellOrigin? = null
    /** A shell resumed on the descriptor's origin, until the config confirms it. Guarded by [lifecycleLock]. */
    private var unverifiedShell: UnverifiedShell? = null
    /** The live connection's shell is slim ([slimShellSupported], from the route's descriptor). Guarded by [lifecycleLock]. */
    private var slimShell = false
    /** Rows a slim shell left out and were read on demand (ShellOlderSettled.kt); environment [shellExtrasEnvironment]. */
    private val shellExtras = ShellExtraRows()
    private var shellExtrasEnvironment: String? = null
    /**
     * Family reads in flight per thread, and the threads whose failed read was tried again, both for the current snapshot; the
     * finished ones are [ClientState.familiesRead]. Guarded by [lifecycleLock].
     */
    private val familyReads = mutableMapOf<String, Int>()
    private val familyRetries = mutableSetOf<String>()
    private var olderCountJob: Job? = null
    /** Counts authoritative shell snapshots: on-demand reads of an earlier one are dropped. Guarded by [lifecycleLock]. */
    private var shellSnapshots = 0L
    private var threadReady = false
    private var authorized = false
    private var previewAuthorized = false
    /** The session holds `settings:write`; [ClientState.canWriteSettings] also needs a live shell. */
    private var settingsAuthorized = false
    /** `settings.providerInstances` the live connection's server last reported (null until loaded). Memory only, never logged. */
    private var settingsProviderInstances: Map<String, JsonObject>? = null
    /** Model preferences the live connection's server last reported, before [pendingFavorites] apply. */
    private var serverPreferences = ModelPreferences()
    /** Favourite changes sent on this connection and not answered yet, oldest first: shown optimistically, never resent. */
    private val pendingFavorites = mutableListOf<FavoriteChange>()
    private var serverBrowser = false
    private var browserScreensFresh = false
    private var deviceScreensFresh = false
    private var screenRead = 0L
    private var deviceScreenRevision = -1L
    private var previewScreenValue = JsonObject(emptyMap())
    private val previewScreenEvents = ArrayDeque<JsonObject>()
    private var previewScreenSubscription: String? = null
    private var deviceScreenSubscription: String? = null
    private val optionalScreenStreams = mutableSetOf<String>()
    /** Request id of the live `subscribeDiscoveredLocalServers` stream; optional, never fails the session. */
    private var discoverySubscription: String? = null
    /** Request id of the live `subscribeProjectClones` stream; optional, never fails the session. Guarded by [lifecycleLock]. */
    private var cloneSubscription: String? = null
    /** Connection generation the clone stream was started for; at most once per connection. */
    private var cloneEpoch = -1L
    /** The live connection's `ServerConfig`, with its latest `settings`, for [ClientState.addProjectConfig]. Guarded by [lifecycleLock]. */
    private var addProjectSource: JsonObject? = null
    /** Connection generation the discovery stream was started (or rejected) for; it starts at most once per connection. */
    private var discoveryEpoch = -1L
    /** Loopback forwards of the live connection by remote port; see [LoopbackPortForwarder]. */
    private val portForwarders = linkedMapOf<Int, LoopbackPortForwarder>()
    /** The live connection's shared media ticket for tunnel connections, keyed by connection generation. */
    private var tunnelTickets: Pair<Long, MediaTicketCache>? = null
    /** One admission for every forward, matching [tunnelHttp]'s own dispatcher, so tunnels never queue or starve RPC. */
    private val tunnelAdmission = TunnelAdmission()
    private val releaseLookup by lazy { ServerReleaseLookup(this.http, releaseUrls) }
    private val tunnelHttp: OkHttpClient by lazy { tunnelClient(this.http, tunnelAdmission) }
    @Volatile private var pongAt = 0L
    /**
     * Threads of the live connection whose text deltas failed to apply [MAX_TEXT_DELTA_RESYNCS] times: their subscription
     * asks for full events instead (T3 `acceptTextDeltas: deltaResyncs < MAX_TEXT_DELTA_RESYNCS`). Guarded by [lifecycleLock].
     */
    private val fullEventThreads = HashSet<String>()
    /** Arrival of the live connection's latest frame of any kind; a large snapshot in transit keeps it fresh. */
    @Volatile private var frameAt = 0L
    /** Counts pongs of the live connection, so [verifyLink] can wait for one newer than its ping. */
    private val pongs = MutableStateFlow(0L)
    /** Frames of any kind the live socket delivered (T3 `inboundFrames`): proof the socket is alive that needs no reply. */
    private val inboundFrames = MutableStateFlow(0L)
    /** A request went out after the last frame came in (T3 `awaitingReply`). Guarded by [lifecycleLock]. */
    private var awaitingReply = false
    /** Watches [awaitingReply] while requests are unanswered; ends once the socket is quiet with nothing awaited. Guarded by [lifecycleLock]. */
    private var replyWatch: Job? = null
    /** Set by [setAppForeground]. Guarded by [lifecycleLock]. */
    private var appForeground = false
    /** Generation the activity reporter is armed for: set once a connection is published, reset with it. Guarded by [lifecycleLock]. */
    private var activityEpoch = -1L
    /** The armed connection's server rejected a report (older server, missing scope); nothing more is sent on it. Guarded by [lifecycleLock]. */
    private var activityRejected = false
    /** A foreground report went out on the armed connection, so backgrounding releases it with one report. Guarded by [lifecycleLock]. */
    private var activityLeased = false
    private var activityJob: Job? = null
    private val serial = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()
    private val streams = ConcurrentHashMap<String, (JsonObject) -> Unit>()
    private val lifecycleLock = Any()
    private data class UsageKey(val environmentId: String, val range: UsageRange, val timeZone: String, val untilDay: String)
    private data class CachedUsage(val report: UsageReport, val at: Long)
    private val usageCache = mutableMapOf<UsageKey, CachedUsage>()
    private val limitsFinished = mutableMapOf<String, Long>()
    private var limitsInFlight: Pair<Long, Deferred<Boolean>>? = null
    /** Validated base of the live connection's route; HTTP side calls (media tickets, downloads, link-state) use it. */
    private var activeBase: HttpUrl? = null
    /** Routes of the last multi-route connect, so [reconnect] walks the same plan. */
    private var lastRoutes: Pair<String, List<EnvironmentRoute>>? = null
    /** Rows and resume cursor per environment as of the last synchronized shell state; what the local cache stores. */
    private class ShellCheckpoint(val projects: List<Project>, val threads: List<ThreadSummary>, val cursor: CachedShellCursor?, val olderSettled: CachedOlderSettled?)
    private val shellCheckpoints = mutableMapOf<String, ShellCheckpoint>()
    private val checkpoints = MutableSharedFlow<String>(extraBufferCapacity = 64, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    /**
     * Environment ids whose [shellCacheEntry] moved: emitted at each `synchronized` marker of a shell subscription (even
     * when the rows did not change) and for each later change applied while it stays synchronized. Rows a subscription
     * applies before its marker (a catch-up or a full refresh) never become a checkpoint, so a failure keeps the last one.
     */
    val shellCheckpointed: Flow<String> = checkpoints.asSharedFlow()
    private val hints = MutableSharedFlow<RouteHints>(extraBufferCapacity = 8, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    override val routeHints: Flow<RouteHints> = hints.asSharedFlow()
    /** Last `directEndpoints` reported for the live connection (null: not reported); snapshots emit only on change. */
    private var directEndpoints: List<DirectEndpointHint>? = null
    private var configSubscription: String? = null
    /** The live connection's first `subscribeServerConfig` snapshot while [firstServerConfig] waits for it. */
    private var firstConfig: CompletableDeferred<JsonObject>? = null
    /** When the live connection asked for its first config; bounds the host clock reading ([HostClock]). */
    private var configRequestedAt = 0L
    /** The live connection's first config carried `serverTime`, so its host also answers `server.probe` with it. */
    @Volatile private var hostReportsTime = false
    /** Whether the connection published its first config; config stream events wait in [earlyConfigEvents] until then. */
    private var configPublished = false
    private val earlyConfigEvents = mutableListOf<JsonObject>()
    /** The live connection's providers as the config stream last reported them: the base of `providerStatusDeltas`. */
    private var configProviders: List<JsonObject> = emptyList()
    /** Per-cwd slash commands and skills of the live connection, fetched on demand. Guarded by [lifecycleLock]. */
    private val commandCatalogs = ProviderCommandCatalogs(usageClockMillis)
    /** The live connection's server answers `server.refreshProviders` with per-cwd workspace snapshots. Guarded by [lifecycleLock]. */
    private var providerSnapshotsOnDemand = false
    /** The server takes `setAgentMcpServerOff`, per the first config of this connection. */
    private var agentMcpServerUpdates = false
    /** The connected server names skills itself in Find (`threadFindServerSkills`). Guarded by [lifecycleLock]. */
    private var threadFindServerSkills = false
    /** The live connection's preview-tunnel config, kept current by [serverConfigEvent]. Guarded by [lifecycleLock]. */
    private var tunnelConfig = PreviewTunnelConfig()
    private var linkStateJob: Job? = null
    /** [startRouteHints] for the live connection, run at its first shell `synchronized` marker. */
    private var pendingRouteHints: (() -> Unit)? = null
    /** Whether the first (first config + link-state) hint went out; earlier snapshots only update [directEndpoints]. */
    private var initialHintSent = false
    /**
     * Whether [directEndpoints] came from the first config snapshot, which T3 builds before network discovery finishes
     * (e.g. without the Tailscale endpoint), and no later snapshot or [directEndpointsSettleMillis] confirmed it yet.
     * Hints from such a list only add routes.
     */
    private var endpointsProvisional = false
    /** Mutations between their first local check and their outcome; see [isIdleForRouteSwitch]. */
    private val mutationsInFlight = java.util.concurrent.atomic.AtomicInteger()
    fun millisSinceLastPong(): Long? = synchronized(lifecycleLock) {
        if (socket == null) null else (System.currentTimeMillis() - maxOf(pongAt, frameAt)).coerceAtLeast(0)
    }
    private var refreshSignals: Channel<Unit>? = null
    private var refreshJob: Job? = null
    /** Counts every assignment of [projection], so [steerRecorded] can wait for the next one. */
    private val projectionChanges = MutableStateFlow(0L)
    private var projection = JsonObject(emptyMap())
        set(value) { field = value; projectionChanges.update { it + 1 } }
    private var projectionRevision = 0L
    private var threadGeneration = 0L
    /**
     * Server-paged history of the selected thread (see [loadEarlierHistory]); all guarded by [lifecycleLock]. [heldHistory]
     * holds the top cursor and any older rows beyond [historyWindow], the last bounded window the server sent. The cursor
     * is opaque and never logged.
     */
    private var heldHistory = HeldHistory.EMPTY
    private var historyWindow: JsonObject? = null
    private var historyLoading = false
    private var historyError: String? = null
    private var historyCursorKey = 0
    /**
     * Identity of the history top: the key of the oldest held row (or, with nothing held, of the window's oldest row).
     * The server encodes its snapshot sequence into each cursor, so a refetch returns a new cursor string for the same top;
     * the held cursor stays valid and is kept while this identity is unchanged.
     */
    private var historyTopKey: String? = null
    /** Connection generation whose server lacks the orchestration thread routes (two consecutive 404s without a typed body). */
    private var historyUnsupportedEpoch = -1L
    /** Consecutive untyped 404s from the thread routes in [historyMissEpoch]; one can be a proxy during a server restart. */
    private var historyRouteMisses = 0
    private var historyMissEpoch = -1L
    /** The server rejected the held cursor: the next window replaces the held history instead of keeping it. */
    private var historyResetPending = false
    // Memory only (opened threads go to disk only through [threadDiskCache]). A retained state
    // keeps its rows and `shellLoaded`, so reconnecting to it shows them at once; a new environment starts unloaded.
    private val environmentStates = linkedMapOf<String, ClientState>()
    /** Raw shell threads with server-reported `group` intact, before blanking for `threadGroupsEnabled == false`. */
    private var rawShellThreads: List<ThreadSummary> = emptyList()
    private val retainedRawThreads = mutableMapOf<String, List<ThreadSummary>>()
    private var threadGroupsEnabled = false
    // Recently viewed threads with their derived rows, so a revisit paints at once (memory only, bounded; see the class).
    private val threadProjections = ThreadProjectionCache()
    /** `/bounded` windows by ETag (see [boundedRead]). */
    private val boundedEtags = BoundedEtagCache<BoundedWindow>()
    /** The read-only side-thread stream beside the selected thread; see [InspectorStream]. Guarded by [lifecycleLock]. */
    private val inspector = InspectorStream(scope, lifecycleLock, object : InspectorStream.Host {
        override val epoch: Long get() = generation
        override fun subscribe(threadId: String, handler: (JsonObject) -> Unit): String =
            subscribe("orchestration.subscribeThread", buildJsonObject { put("threadId", threadId); put("requestCompletionMarker", true) }, handler)
        override fun interrupt(requestId: String) { streams.remove(requestId); runCatching { send(EffectRpc.signal("Interrupt", requestId)) } }
        override suspend fun projection(threadId: String, epoch: Long): JsonObject =
            rpc("orchestration.getThreadProjection", buildJsonObject { put("threadId", threadId) }, epoch).jsonObject
        override fun publish(transform: (InspectorThread?) -> InspectorThread?) = update { it.copy(inspector = transform(it.inspector)) }
        override fun cached(threadId: String): CachedThread? = state.value.environment?.id?.let { threadProjections[it to threadId] }
        override fun remember(threadId: String, entry: CachedThread) {
            val environmentId = state.value.environment?.id ?: return
            threadProjections.put(environmentId to threadId, entry, keep = state.value.selectedThreadId?.let { environmentId to it })
        }
    })
    /** Parsed turn diffs per environment (memory only, bounded); see [loadTurnDiff]. */
    private val turnDiffs = TurnDiffCache()
    /** Whether [projection] came from the selected thread's own stream since it was selected, not from [threadProjections]. */
    private var projectionLive = false
    /** The projection the shown rows were derived from, with them; base of the text-only patch. Guarded by [lifecycleLock]. */
    private var presented: CachedThread? = null
    /** Rows streamed text grew since [presented]; see [TextDeltaTargets]. Guarded by [lifecycleLock]. */
    private val textTargets = TextDeltaTargets()
    /**
     * Shows stream items the selected thread's subscription applied to [projection], one frame at a time: a burst of deltas
     * is derived once, off [lifecycleLock], and a text-only burst re-derives just its rows ([patchTextPresentation]). Every
     * publish re-checks the connection, the selection and the thread, so a stale frame is dropped; a direct [showProjection]
     * cancels the frame under way. Paused while the app is in the background ([setAppForeground]): [projection] keeps
     * following the stream, notifications read only the shell, and the newest state is derived once on return.
     */
    private val presenter = FramePresenter(scope, lifecycleLock, presentationFrameMillis, presentationContext,
        capture = ::captureFrame, derive = ::deriveFrame, publish = ::publishFrame, failed = ::frameFailed)
    /**
     * Repairs the selected thread after its rows failed to derive: the subscription's refetch, set per subscription in
     * [selectThreadNow]. Guarded by [lifecycleLock].
     */
    private var refetchSelected: ((epoch: Long, selection: Long) -> Unit)? = null
    /** The shell rows plus the slim shell's on-demand rows ([shellExtras]), as [visibleShellThreads] shows them. */
    private fun shownShellThreads(threads: List<ThreadSummary>, groupsEnabled: Boolean = threadGroupsEnabled): List<ThreadSummary> =
        visibleShellThreads(shellExtras.merge(threads), groupsEnabled)
    private fun visibleShellThreads(threads: List<ThreadSummary>, groupsEnabled: Boolean = threadGroupsEnabled): List<ThreadSummary> {
        if (groupsEnabled || threads.none { it.group != null }) return threads
        return threads.map { if (it.group == null) it else it.copy(group = null) }
    }

    private fun cacheState() {
        val current = state.value
        current.environment?.id?.let { id ->
            retainedRawThreads.remove(id)
            retainedRawThreads[id] = rawShellThreads
            environmentStates.remove(id)
            environmentStates[id] = current.copy(threadError = null, canWrite = false, canWriteThreads = false, canWriteSettings = false, canWriteSourceControl = false, canReadFiles = false, addProjectConfig = null, projectClones = emptyMap(), projectClonesLoaded = false, pullRequestsSupported = false, pullRequestChecksSupported = false, canRead = false, shellLive = false, canReadUsage = false, queuedMessages = emptyList(), queueHeld = false, runResume = null, forkPoint = null, canSteer = false, canStop = false, busy = false, error = null, screens = ScreenCatalog(), localServers = LocalServerCatalog(), portForwards = emptyList(), promptSuggestion = null, inspector = null, sideChatsSupported = false, threadWorkspaceMovesSupported = false, threadHandoffSupported = false, commandOutputStreamingSupported = false, threadFindSupported = false, pastedSecretFilesSupported = false, hostPressure = null, canManageProviders = false, usageAccessAnswers = null, threads = visibleShellThreads(rawShellThreads, false), olderSettled = current.olderSettled?.idle(), threadGroupsSupported = false, threadGroupsEnabled = false)
            evictRetained()
        }
    }
    /** Keeps the four most recently retained environments; an evicted one loses its cursor and thread projections. */
    private fun evictRetained() {
        while (environmentStates.size > 4) {
            val evicted = environmentStates.keys.first()
            environmentStates.remove(evicted)
            retainedRawThreads.remove(evicted)
            if (evicted != state.value.environment?.id) shellCheckpoints.remove(evicted)
            shellResume.forget(evicted)
            threadProjections.forgetEnvironment(evicted)
            boundedEtags.forgetEnvironment(evicted)
            turnDiffs.forgetEnvironment(evicted)
        }
    }
    private fun update(block: (ClientState) -> ClientState) = mutable.update(block)
    private fun url(value: String, allowInsecureHttp: Boolean = false): HttpUrl = validatedEnvironmentUrl(value, allowInsecureHttp)
    /**
     * [enqueued] runs the call on OkHttp's dispatcher and only suspends for it, so a cancelled caller returns at once
     * even while the call is stuck where cancelling it does not reach (a DNS lookup); route preflights use it so a
     * losing route never holds up the winner.
     */
    private suspend fun fetch(request: Request, timeoutMillis: Long? = null, enqueued: Boolean = false, maxBodyBytes: Long? = null, client: OkHttpClient = http, onSuccess: ((Response) -> Unit)? = null): JsonObject {
        if (liveOrigins.stale(request.url)) evictIdleConnections(request.url)
        val startedAt = elapsedMillis()
        return try { call(request, timeoutMillis, enqueued, maxBodyBytes, client, onSuccess) } catch (error: Exception) {
            // A caller that stopped waiting says nothing about the host, unless its time limit ran out or the request was stuck.
            val cause = try { currentCoroutineContext().ensureActive(); error } catch (cancelled: CancellationException) { cancelled }
            if (cause is java.io.IOException || cause is TimeoutCancellationException) liveOrigins.failed(request.url)
            else if (cause is CancellationException) liveOrigins.cancelled(request.url, startedAt)
            throw error
        }
    }
    /**
     * Idle connections only: the live socket and calls in flight keep theirs, and every client here shares one pool. Off the
     * caller's thread, because closing a TLS connection writes to it. Requests that find [staleFor] stale together wait for one
     * eviction; the origins stay stale until it is done, also when its caller gives up.
     */
    private suspend fun evictIdleConnections(staleFor: HttpUrl? = null) = evictionMutex.withLock {
        if (staleFor != null && !liveOrigins.stale(staleFor)) return@withLock
        withContext(Dispatchers.IO) { http.connectionPool.evictAll() }
        liveOrigins.forget()
    }
    private suspend fun call(request: Request, timeoutMillis: Long?, enqueued: Boolean, maxBodyBytes: Long?, client: OkHttpClient, onSuccess: ((Response) -> Unit)?): JsonObject {
        val call = client.newCall(request)
        timeoutMillis?.let { call.timeout().timeout(it, java.util.concurrent.TimeUnit.MILLISECONDS) }
        if (!enqueued) return execute(call, onSuccess, maxBodyBytes)
        val response = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) { if (continuation.isActive) continuation.resume(response) else response.close() }
                override fun onFailure(call: Call, e: java.io.IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
            })
        }
        // Cancelling the call reaches a body read stalled after the headers; the response is closed even when
        // cancellation lands before the IO dispatch runs the read.
        return try {
            withContext(Dispatchers.IO) {
                val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
                try { response.use { parseFetched(it, onSuccess, maxBodyBytes) } } finally { cancellation.cancel() }
            }
        } finally { response.close() }
    }
    /** [onSuccess] sees a 2xx response's headers before its body is read (the `/bounded` ETag). */
    private fun parseFetched(response: Response, onSuccess: ((Response) -> Unit)? = null, maxBodyBytes: Long? = null): JsonObject {
        liveOrigins.answered(response.request.url)
        if (!response.isSuccessful) {
            val body = if (response.code in ERROR_BODY_STATUSES || response.code == 401) errorBody(response) else null
            // A 401 may say why the credential failed (`credentialFailureReason`); only that word is kept, never the body.
            throw HttpFailure(response.code, authorizer.shouldRetry(response), body.takeIf { response.code in ERROR_BODY_STATUSES },
                credentialFailureReason(body.takeIf { response.code == 401 }))
        }
        onSuccess?.invoke(response)
        val body = response.body ?: error("Empty server response")
        val text = if (maxBodyBytes == null) body.string() else readCappedBody(body, maxBodyBytes)
        return EffectRpc.json.parseToJsonElement(text).jsonObject
    }
    private suspend fun execute(call: Call, onSuccess: ((Response) -> Unit)? = null, maxBodyBytes: Long? = null): JsonObject = withContext(Dispatchers.IO) {
        // A cancelled caller (superseded connect, abandoned preflight) cancels the blocking call instead of waiting it out.
        val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { parseFetched(it, onSuccess, maxBodyBytes) }
        } finally { cancellation.cancel() }
    }
    /**
     * Authenticated HTTP to an already verified [url] with the saved token's scheme. A DPoP token due for renewal is
     * renewed at [url]'s host first. A DPoP `replay` or clock-skew answer gets exactly one retry with a fresh proof; any
     * other DPoP 401 renews once and retries; anything else propagates (401/403: pair again). [headers] are added to
     * every attempt (e.g. [ORCHESTRATION_PROTOCOL_HEADER]).
     */
    private suspend fun authorizedFetch(environment: SavedEnvironment, method: String, url: HttpUrl, timeoutMillis: Long? = null, body: JsonObject? = null, headers: Map<String, String> = emptyMap(), maxBodyBytes: Long? = null, client: OkHttpClient = http, onSuccess: ((Response) -> Unit)? = null): JsonObject {
        val base = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
        var current = usableToken(environment, base)
        // Off the caller's thread: a DPoP proof is a keystore signature.
        suspend fun request() = withContext(Dispatchers.IO) {
            authorizer.authorize(Request.Builder().url(url).apply { headers.forEach { (name, value) -> header(name, value) } }, current, method, url).apply { if (method == "POST") post(body?.toString()?.toRequestBody(JSON_MEDIA_TYPE) ?: ByteArray(0).toRequestBody()) }.build()
        }
        return try { fetch(request(), timeoutMillis, maxBodyBytes = maxBodyBytes, client = client, onSuccess = onSuccess) } catch (error: HttpFailure) {
            when {
                error.dpopRetry -> fetch(request(), timeoutMillis, maxBodyBytes = maxBodyBytes, client = client, onSuccess = onSuccess)
                error.status == 401 && current.tokenType == AccessTokenType.DPoP -> {
                    current = tokens.fresh(current, base, rejectedToken = current.accessToken).also(::adoptToken)
                    fetch(request(), timeoutMillis, maxBodyBytes = maxBodyBytes, client = client, onSuccess = onSuccess)
                }
                else -> throw error
            }
        }
    }
    /** The newest token for [environment], renewed when due; a renewal that cannot reach the host keeps an unexpired token. */
    private suspend fun usableToken(environment: SavedEnvironment, base: HttpUrl): SavedEnvironment {
        if (environment.tokenType != AccessTokenType.DPoP) return environment
        return try { tokens.fresh(environment, base).also(::adoptToken) } catch (error: TokenRenewalUnavailable) {
            tokens.current(environment).takeUnless(tokens::isExpired) ?: throw error
        }
    }
    /**
     * A renewal keeps the live session (and its socket); only the connected environment's token fields change, and only
     * when [renewed] renews the live token's own session: a late renewal of an older session never replaces a newer pairing.
     */
    private fun adoptToken(renewed: SavedEnvironment) = synchronized(lifecycleLock) {
        update { state ->
            val live = state.environment?.takeIf { it.id == renewed.id && it.accessToken != renewed.accessToken } ?: return@update state
            tokens.current(live).takeIf { it.accessToken == renewed.accessToken }?.let { state.copy(environment = live.withTokenOf(renewed)) } ?: state
        }
    }
    /**
     * Renews the live connection's DPoP token [EnvironmentTokenRenewer.RENEW_BEFORE_EXPIRY_MS] before it expires, at the
     * verified [base]. A failed attempt retries (the session outlives the token); a definite refusal ends the connection.
     */
    private fun startRenewal(epoch: Long, base: HttpUrl) = synchronized(lifecycleLock) {
        if (epoch != generation || state.value.environment?.tokenType != AccessTokenType.DPoP) return@synchronized
        renewJob?.cancel()
        renewJob = scope.launch {
            var failed = false
            while (isActive && epoch == generation) {
                val environment = state.value.environment?.let(tokens::current) ?: break
                val expiresAt = environment.accessTokenExpiresAtMillis ?: break
                val now = System.currentTimeMillis()
                val wait = expiresAt - EnvironmentTokenRenewer.RENEW_BEFORE_EXPIRY_MS - now
                // The floor spaces out retries and keeps a short-lived token or a clock jump from spinning.
                delay(if (failed) maxOf(wait, if (now < expiresAt) 5_000 else EnvironmentTokenRenewer.RENEW_BEFORE_EXPIRY_MS) else maxOf(wait, 0))
                if (epoch != generation) break
                failed = try { adoptToken(tokens.fresh(state.value.environment ?: break, base)); false }
                catch (error: CancellationException) { throw error }
                catch (_: TokenRenewalUnavailable) { true }
                catch (error: Exception) { fail(epoch, error.message ?: "Sign-in expired; pair again"); break }
                if (!failed) delay(1_000)
            }
        }
    }
    /** [dpopRetry]: a DPoP rejection one fresh proof can fix (see [EnvironmentAuthorizer.shouldRetry]). */
    /** A small JSON error body (T3 HttpApi errors), or null; it may hold host text, so it is never logged. */
    private fun errorBody(response: Response): JsonObject? =
        runCatching { EffectRpc.json.parseToJsonElement(response.peekBody(65_536).string()) as? JsonObject }.getOrNull()
    /**
     * [body]: the parsed error object of a 400, 404, 500 or 503 (T3 HttpApi errors; PR endpoints answer their typed errors with a 503).
     * [credentialFailureReason]: why a 401 rejected the credential; a known reason replaces the generic text.
     */
    private class HttpFailure(val status: Int, val dpopRetry: Boolean = false, val body: JsonObject? = null, val credentialFailureReason: String? = null) : IllegalStateException(when {
        // A replay or clock miss that survived its one retry with a fresh proof: not a verdict on the sign-in.
        dpopRetry -> DPOP_PROOF_REFUSED
        status == 401 && credentialFailureReason in KNOWN_CREDENTIAL_FAILURES -> credentialFailureMessage(credentialFailureReason)
        status == 401 || status == 403 -> "Authorization expired or denied; pair again"
        else -> "Server HTTP error $status"
    })
    /** The server answered with a failure Exit: a definite answer, not a lost reply. */
    /**
     * A definite rejection: [error] is the first typed `Fail` error as sent (PR failures map it), [reason] the same error reduced to
     * content-free fields (null for a `Die`). [unknownMethod]: the server does not have the method.
     */
    private class ServerRejected(val error: JsonObject? = null, val reason: RpcFailReason? = null, val unknownMethod: Boolean = false) : IllegalStateException("Server rejected request; refresh before trying again")
    /** A local check stopped the command before anything was transmitted: nothing changed, so the session stays usable. */
    private class CommandNotSent(message: String = "The thread changed or went stale; the command was not sent") : IllegalStateException(message)
    /** A success Exit whose value is not a dispatch receipt (`{sequence: non-negative integer}`): the outcome is uncertain. */
    private class MalformedReceipt : IllegalStateException("Server answered without a command receipt")
    /** Part of a stop was sent, but work remains that nothing this client may send can stop. */
    private class PartialStop : IllegalStateException("Some agent work could not be stopped from here; use another T3 client")
    /** The server answered with an interrupted Exit: it stopped handling the request, so the outcome is unknown. */
    private class RequestInterrupted : IllegalStateException("Server interrupted the request; the outcome is uncertain")
    /** No reply in time. Deliberately not a CancellationException, so callers cannot swallow it as cancellation. */
    internal class RequestTimedOut : IllegalStateException("Server did not answer in time; the outcome is uncertain")
    /** The config stream was rejected or ended before its first snapshot: the connect asks `server.getConfig` instead. */
    private class ConfigStreamUnavailable : IllegalStateException("Server config stream unavailable")
    /** Credential-free: the public descriptor never receives a token. */
    private suspend fun descriptor(base: HttpUrl, timeoutMillis: Long? = null, enqueued: Boolean = false, requireProtocol: Boolean = true, client: OkHttpClient = http): JsonObject = fetch(Request.Builder().url(base.resolve("/.well-known/t3/environment")!!).build(), timeoutMillis, enqueued, client = client).also {
        if (requireProtocol && !supportsProtocol(it)) throw PairingException(UNSUPPORTED_PROTOCOL)
    }
    private fun supportsProtocol(descriptor: JsonObject) = (descriptor["orchestrationProtocolVersion"] as? JsonPrimitive)?.intOrNull == 2
    override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment {
        // T3 3520bf5c: a host with `sessionKeyPairing` can bind a code to the key of the session that asked for it, and
        // answers any other key exactly like an unknown code; the refusal then names that case too.
        var bindableCodes = false
        return try { pairWith(pairingUrl, name, allowInsecureHttp) { bindableCodes = it } }
        catch (error: CancellationException) { throw error }
        catch (error: PairingException) { throw error }
        catch (error: HttpFailure) { throw PairingException(when {
            (error.status == 401 || error.status == 403) && bindableCodes -> PAIRING_REFUSED_BINDABLE
            error.status == 401 || error.status == 403 -> "Pairing token expired or was denied. Generate a new pairing link."
            else -> "Pairing server returned HTTP ${error.status}. Check the server and try again."
        }) }
        catch (_: Exception) { throw PairingException("Pairing failed. Check the link, network, and server compatibility, then try again.") }
    }
    private suspend fun pairWith(pairingUrl: String, name: String, allowInsecureHttp: Boolean, bindable: (Boolean) -> Unit): SavedEnvironment {
        val target = parsePairingLink(pairingUrl)
        val base = url(target.baseUrl, allowInsecureHttp)
        val credential = target.token
        val info = descriptor(base)
        bindable((info["capabilities"] as? JsonObject)?.get("sessionKeyPairing")?.let { it as? JsonPrimitive }?.takeUnless { it.isString }?.booleanOrNull == true)
        val form = FormBody.Builder().add("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
            .add("subject_token", credential).add("subject_token_type", "urn:t3:params:oauth:token-type:environment-bootstrap")
            .add("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
            .add("client_label", name.ifBlank { "Trefoil" }).add("client_device_type", "mobile").add("client_os", "Android").build()
        currentCoroutineContext().ensureActive()
        val tokenUrl = base.resolve("/oauth/token")!!
        // A host advertising `accessTokenRenewal` binds a token exchanged with a proof (no `ath`) to this key, on a session
        // the device renews itself (T3 client runtime `preparePairingRegistration`). It checks the proof before spending
        // the credential, so one retry after `replay`/clock skew is safe. Other hosts, or no usable key: plain bearer.
        val renewable = (info["capabilities"] as? JsonObject)?.get("accessTokenRenewal")?.let { it as? JsonPrimitive }?.takeUnless { it.isString }?.booleanOrNull == true
        suspend fun exchange(): Request {
            val proof = if (renewable && authorizer.supportsDpop) withContext(Dispatchers.IO) { try { authorizer.proof("POST", tokenUrl, null) } catch (_: DpopKeyUnavailable) { null } } else null
            return Request.Builder().url(tokenUrl).post(form).apply { if (proof != null) header("DPoP", proof) }.build()
        }
        val sent = exchange()
        val token = try { fetch(sent) } catch (error: HttpFailure) { if (!error.dpopRetry || sent.header("DPoP") == null) throw error; fetch(exchange()) }
        currentCoroutineContext().ensureActive()
        val tokenType = when (token.string("token_type")) {
            "Bearer" -> AccessTokenType.Bearer
            "DPoP" -> AccessTokenType.DPoP.also { require(sent.header("DPoP") != null) { "Server issued a DPoP token without a proof" } }
            else -> throw IllegalArgumentException("Server issued an unsupported token type")
        }
        require(token.string("access_token").isNotBlank()) { "Server returned an empty access token" }
        val expiresAt = (token["expires_in"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it > 0 }?.let { System.currentTimeMillis() + (it * 1000).toLong() }
        return SavedEnvironment(info.string("environmentId").ifBlank { error("Missing environment identity") }, name.ifBlank { info.string("label") }, base.toString(), token.string("access_token"), allowInsecureHttp = allowInsecureHttp && base.scheme == "http" && isPrivateLanAddress(base.host),
            tokenType = tokenType, accessTokenExpiresAtMillis = expiresAt).also { tokens.forget(it.id) }
    }

    /** Connects to `environment.baseUrl` as a single route (an SSH environment's ephemeral loopback is an `Ssh` route). */
    override suspend fun connect(environment: SavedEnvironment) {
        val kind = if (environment.ssh != null) RouteKind.Ssh else classifyRoute(environment.baseUrl, environment.tunnelHost())
        synchronized(lifecycleLock) { lastRoutes = null }
        connectThrough(environment, listOf(EnvironmentRoute(kind, environment.baseUrl, RouteSource.Paired)))
    }

    override suspend fun connect(environment: SavedEnvironment, routes: List<EnvironmentRoute>) {
        if (routes.isEmpty()) throw PairingException("No address to reach this machine. Pair it again.")
        synchronized(lifecycleLock) { lastRoutes = environment.id to routes.toList() }
        connectThrough(environment, routes)
    }

    private data class SelectedRoute(val route: EnvironmentRoute, val verified: VerifiedRoute, val session: JsonObject)
    /**
     * A route whose descriptor answered as the saved machine, with what the connect needs from that descriptor.
     * [ackWindow]: `capabilities.wsAckWindow`, resolved by [ChunkAcks.resolve] (1 when absent). [slimShell]: see
     * [slimShellSupported]. [shellOrigin]: see [descriptorShellOrigin]. [reused]: the host check that read the descriptor;
     * null when this connect did.
     */
    private class VerifiedRoute(val base: HttpUrl, val ackWindow: Int, val slimShell: Boolean, val shellOrigin: ShellOrigin?, val reused: CheckedDescriptors.Checked?)
    /** A route's preflight that did not verify, with why ([ConnectFailure]). */
    private class RouteFailure(val kind: ConnectFailure, val error: Exception, val incompatible: Boolean = false)
    /** [selectRoute] found no usable route; [error] is the one reported (its message is kept), [kind] the typed reason. */
    private class RouteSelectionFailed(val kind: ConnectFailure, val error: Exception, val incompatible: Boolean = false) : Exception(error.message)

    /** A route that failed before a successful session check, other than a rejected sign-in, policy or identity. */
    private fun preSessionKind(error: Exception): ConnectFailure = when (error) {
        is PairingException -> ConnectFailure.Identity
        else -> ConnectFailure.Unreachable
    }

    /** One route's preflight: a [VerifiedRoute] or a [RouteFailure]. What a host check just read there stands in for its request ([CheckedDescriptors]). */
    private suspend fun askRoute(environment: SavedEnvironment, route: EnvironmentRoute): Any {
        val timeout = routeTimeoutMillis(route.kind)
        return try {
            val base = try { url(route.baseUrl, environment.allowInsecureHttp) }
                catch (error: PairingException) { throw RouteSelectionFailed(ConnectFailure.UrlPolicy, error) }
            // OkHttp's call timeout cannot interrupt a DNS lookup; the coroutine timeout ends the wait regardless.
            var asked = false
            // An SSH forward listens on loopback but reaches another host, and its port may be another forward's by now.
            val reused = if (route.kind == RouteKind.Ssh) null else checkedDescriptors.take(environment.id, base)
            val answer = reused?.descriptor ?: withTimeoutOrNull(timeout) {
                hedged(descriptorHedgeMillis) {
                    // The second one never takes another connection from before the silence.
                    if (asked) liveOrigins.failed(base)
                    asked = true
                    descriptor(base, timeout, enqueued = true, requireProtocol = false, client = handshakeHttp)
                }
            } ?: throw java.io.InterruptedIOException("timeout")
            if (answer.string("environmentId") != environment.id) throw PairingException("Environment identity changed; pair again")
            // The saved machine itself answered: an incompatible server is the same server on every route (T3 `unsupported`).
            if (!supportsProtocol(answer)) throw RouteSelectionFailed(ConnectFailure.Identity, PairingException(UNSUPPORTED_PROTOCOL), incompatible = true)
            val slim = slimShellSupported(answer["capabilities"] as? JsonObject)
            VerifiedRoute(base, ChunkAcks.resolve(answer.obj("capabilities")["wsAckWindow"]), slim, descriptorShellOrigin(environment.id, answer, slim), reused)
        } catch (error: CancellationException) { throw error }
        catch (error: RouteSelectionFailed) { RouteFailure(error.kind, error.error, error.incompatible) }
        catch (error: Exception) { RouteFailure(preSessionKind(error), error) }
            .also { outcome ->
                if ((outcome as? RouteFailure)?.error is java.io.InterruptedIOException) silentRoutes.add(environment.id, route)
                else silentRoutes.remove(environment.id, route)
            }
    }

    /** A failure that may pass by itself: the address could not be reached or its server failed. Not a timeout, which had its time. */
    private fun Any.transient(): Boolean = when (val error = (this as? RouteFailure)?.error) {
        is java.io.IOException -> error !is java.io.InterruptedIOException
        is HttpFailure -> error.status >= 500
        else -> false
    }

    /**
     * Preflights [routes] concurrently: each passes the URL policy and must answer the credential-free descriptor as
     * `environment.id` within its kind's timeout before the bearer may go to it. The best-ranked verified route wins;
     * better-ranked routes still in flight have [headStartMillis] from the start (within their own timeout) to answer
     * before a worse verified one is chosen (LAN routes at most [SILENT_ROUTE_GRACE_MS] once a Tailnet or public route
     * verified; a tunnel's answer cuts nothing short), and are remembered as silent when they do not. The token goes to the
     * chosen route only. A route that is blocked, silent, failing or another machine is skipped (one that failed at once is
     * asked once more while the others are silent), and so is one whose session read fails or is refused without T3's verdict (a bare 401/403 may be a proxy guarding that route only: [ConnectFailure.Denied]); a host that
     * rejects the token itself (not authenticated, or a 401 with `credentialFailureReason`) stops, since the token belongs
     * to the host and is dead on every route. Losers are cancelled. When every route fails, the error reported is, as in T3 `connectOverRoutes`
     * (#43674, #44365): this machine answering with an unsupported protocol (the same server on every route), else a
     * route that answered and then failed (it retries), else a direct route's refusal (URL policy or
     * another machine: a silent route cannot explain why an answering host refused), else a route that never answered,
     * else a tunnel refusal (a T3 Connect refusal says nothing about the direct routes, so it never outranks them).
     * Within each, the last route's, as in a walk in order.
     */
    private suspend fun selectRoute(environment: SavedEnvironment, routes: List<EnvironmentRoute>, epoch: Long): SelectedRoute = coroutineScope {
        // Per route: null while its preflight runs, then a [VerifiedRoute] or a [RouteFailure].
        val preflights = java.util.concurrent.atomic.AtomicReferenceArray<Any?>(routes.size)
        val settled = MutableStateFlow(0)
        val startedAt = System.nanoTime()
        // When the first direct route beyond the LAN verified.
        val fartherAt = java.util.concurrent.atomic.AtomicReference<Long?>()
        fun noteFarther(route: EnvironmentRoute, outcome: Any) {
            if (outcome is VerifiedRoute && (route.kind == RouteKind.Tailnet || route.kind == RouteKind.Public)) fartherAt.compareAndSet(null, System.nanoTime())
        }
        routes.forEachIndexed { index, route ->
            launch {
                val outcome = askRoute(environment, route)
                noteFarther(route, outcome)
                preflights.set(index, outcome)
                settled.update { it + 1 }
                // Just after a network change a route can fail before the radio is ready for it. The failure is on record, so
                // nothing waits for this second try: it ends with the last of the others.
                if (!outcome.transient()) return@launch
                delay(FAILED_ROUTE_RETRY_MS)
                val others = routes.indices.filter { it != index }.map { preflights.get(it) }
                if (others.any { it is VerifiedRoute } || others.none { it == null }) return@launch
                val again = askRoute(environment, route)
                if (again is VerifiedRoute) { noteFarther(route, again); preflights.set(index, again); settled.update { it + 1 } }
            }
        }
        val failures = arrayOfNulls<Exception>(routes.size)
        val kinds = arrayOfNulls<ConnectFailure>(routes.size)
        val tried = BooleanArray(routes.size)
        // The route answered its descriptor as this machine, then its session read failed.
        val answered = BooleanArray(routes.size)
        // The route answered as this machine with an orchestration protocol this app does not speak.
        val incompatible = BooleanArray(routes.size)
        try {
            while (true) {
                val index = preferredRoute(environment.id, routes, preflights, tried, settled, startedAt) { fartherAt.get() } ?: break
                tried[index] = true
                var verified = preflights.get(index) as VerifiedRoute
                // A host check's answer that the wait for better routes or a network change made void is no proof any more.
                if (verified.reused?.let(checkedDescriptors::holds) == false) {
                    val again = askRoute(environment, routes[index])
                    preflights.set(index, again)
                    verified = again as? VerifiedRoute ?: continue
                }
                currentCoroutineContext().ensureActive()
                if (epoch != generation) throw RouteSelectionFailed(ConnectFailure.Other, IllegalStateException("Connection was cancelled"))
                // Identity verified: the bearer goes to this route only.
                val session = try { authorizedFetch(environment, "GET", verified.base.resolve("/api/auth/session")!!, client = handshakeHttp) }
                catch (error: CancellationException) { throw error }
                catch (error: HttpFailure) {
                    // T3's own verdict on the credential holds on every route; a bare refusal may be a proxy on this one.
                    if (error.status == 401 && error.credentialFailureReason != null) throw RouteSelectionFailed(ConnectFailure.AuthRejected, error)
                    val refused = (error.status == 401 || error.status == 403) && !error.dpopRetry
                    failures[index] = error; kinds[index] = if (refused) ConnectFailure.Denied else ConnectFailure.Unreachable; answered[index] = true; continue
                }
                // This device's key is a local problem, the same on every route; it may come back (a locked keystore).
                catch (error: DpopKeyUnavailable) { throw RouteSelectionFailed(ConnectFailure.Other, error) }
                catch (error: TokenRenewalRejected) {
                    if (error.credentialFailureReason != null) throw RouteSelectionFailed(ConnectFailure.AuthRejected, error)
                    failures[index] = error; kinds[index] = ConnectFailure.Denied; answered[index] = true; continue
                }
                catch (error: Exception) { failures[index] = error; kinds[index] = ConnectFailure.Unreachable; answered[index] = true; continue }
                if (session["authenticated"]?.jsonPrimitive?.booleanOrNull != true)
                    throw RouteSelectionFailed(ConnectFailure.AuthRejected, PairingException(credentialFailureMessage(null), ConnectFailure.AuthRejected))
                return@coroutineScope SelectedRoute(routes[index], verified, session)
            }
            routes.indices.forEach { index ->
                if (failures[index] == null) (preflights.get(index) as? RouteFailure)?.let { failures[index] = it.error; kinds[index] = it.kind; incompatible[index] = it.incompatible }
            }
            fun lastFailed(predicate: (Int) -> Boolean) = routes.indices.lastOrNull { failures[it] != null && predicate(it) }
            val refused = { index: Int -> kinds[index] != ConnectFailure.Unreachable }
            val reported = lastFailed { incompatible[it] }
                ?: lastFailed { answered[it] }
                ?: lastFailed { refused(it) && routes[it].kind != RouteKind.Tunnel }
                ?: lastFailed { !refused(it) }
                ?: lastFailed { true }
                ?: throw RouteSelectionFailed(ConnectFailure.Other, PairingException("No address to reach this machine. Pair it again."))
            throw RouteSelectionFailed(kinds[reported]!!, failures[reported]!!)
        } finally { coroutineContext.cancelChildren() }
    }

    /**
     * The best-ranked untried route whose preflight verified, once no better-ranked untried route is still running or
     * their head start since [startedAt] is over (see [selectRoute]); null when every untried route failed its preflight.
     */
    private suspend fun preferredRoute(environmentId: String, routes: List<EnvironmentRoute>, preflights: java.util.concurrent.atomic.AtomicReferenceArray<Any?>, tried: BooleanArray, settled: StateFlow<Int>, startedAt: Long, fartherAt: () -> Long?): Int? {
        while (true) {
            val seen = settled.value
            val running = mutableListOf<EnvironmentRoute>()
            var verified = -1
            for (index in 0 until preflights.length()) {
                if (tried[index]) continue
                when (preflights.get(index)) {
                    null -> running += routes[index]
                    is VerifiedRoute -> { verified = index; break }
                }
            }
            if (running.isEmpty()) return verified.takeIf { it >= 0 }
            if (verified < 0) { settled.first { it != seen }; continue }
            val now = System.nanoTime()
            fun left(millis: Long, since: Long) = millis - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(now - since)
            val headStart = left(headStartMillis(running.all { silentRoutes.contains(environmentId, it) }), startedAt)
            val farther = if (running.all { it.kind == RouteKind.Lan }) fartherAt() else null
            val remaining = if (farther == null) headStart else minOf(headStart, left(SILENT_ROUTE_GRACE_MS, farther))
            if (remaining <= 0 || withTimeoutOrNull(remaining) { settled.first { it != seen } } == null) {
                running.forEach { silentRoutes.add(environmentId, it) }
                return verified
            }
        }
    }

    private suspend fun connectThrough(environment: SavedEnvironment, routes: List<EnvironmentRoute>) {
        disconnect()
        val epoch = generation
        synchronized(lifecycleLock) {
            if (state.value.environment?.id != environment.id) usageCache.clear()
            fullEventThreads.clear()
            forgetPullRequests { it != environment.id }
            turnDiffs.retainOnly(environment.id)
            val retained = environmentStates[environment.id] ?: ClientState()
            rawShellThreads = retainedRawThreads[environment.id] ?: retained.threads
            olderCountJob?.cancel()
            // A read the old connection dropped is asked again; a finished one stays with the rows it read.
            familyReads.clear(); familyRetries.clear()
            val keepsExtras = shellExtrasEnvironment == environment.id
            if (!keepsExtras) { shellExtras.clear(); shellExtrasEnvironment = environment.id }
            slimShell = false
            threadGroupsEnabled = false
            clearProjection()
            // The inspector's stream ended with the old connection; a reconnect to the same environment keeps its stale rows.
            val staleInspector = state.value.inspector?.takeIf { state.value.environment?.id == environment.id }?.copy(ready = false)
            update { retained.copy(inspector = staleInspector, sideChatsSupported = false, threadWorkspaceMovesSupported = false, threadHandoffSupported = false, commandOutputStreamingSupported = false, threadFindSupported = false, pastedSecretFilesSupported = false, hostPressure = null, canManageProviders = false, usageAccessAnswers = null, environment = environment, connection = ConnectionStatus.Connecting, canWrite = false, canWriteThreads = false, canWriteSettings = false, canWriteSourceControl = false, canReadFiles = false, addProjectConfig = null, projectClones = emptyMap(), projectClonesLoaded = false, pullRequestsSupported = false, pullRequestChecksSupported = false, modelPreferences = ModelPreferences(), canRead = false, shellLive = false, canReadUsage = false, queuedMessages = emptyList(), queueHeld = false, runResume = null, forkPoint = null, canSteer = false, canStop = false, busy = false, error = null, settlementUndo = null, threadActionsConfigured = false, activeRoute = null,
                localServers = LocalServerCatalog(), previewTunnelSetting = null, previewTunnelDisabled = false, portForwards = emptyList(), promptSuggestion = null, threads = shownShellThreads(rawShellThreads, false), olderSettled = retained.olderSettled?.let { if (shellExtras.isEmpty) it.copy(pages = emptyMap()) else it.idle() }, familiesRead = retained.familiesRead?.let { if (keepsExtras) it else emptySet() }, threadGroupsSupported = false, threadGroupsEnabled = false) }
        }
        // Set once the session check succeeded: any later failure is [ConnectFailure.AfterSession].
        var sessionChecked = false
        try {
            val (route, verified, session) = selectRoute(environment, routes, epoch)
            val base = verified.base
            val ackWindow = verified.ackWindow
            sessionChecked = true
            suspend fun ticketRequest(path: String) = authorizedFetch(environment, "POST", base.resolve(path)!!, client = handshakeHttp)
            val permissions = (session["permissions"] ?: session["scopes"]) as? JsonArray
            val mayOperate = permissions?.any { it.jsonPrimitive.content == "orchestration:operate" } == true
            val mayReadUsage = permissions?.any { (it as? JsonPrimitive)?.contentOrNull == "diagnostics:read" } == true
            val mayWriteSettings = permissions?.any { (it as? JsonPrimitive)?.contentOrNull == "settings:write" } == true
            val mayManageProviders = grantsProvidersManage(
                (session["permissions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                (session["scopes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty())
            val mayWriteSourceControl = permissions?.any { (it as? JsonPrimitive)?.contentOrNull == "source-control:write" } == true
            val mayReadFiles = permissions?.any { (it as? JsonPrimitive)?.contentOrNull == "filesystem:read" } == true
            synchronized(lifecycleLock) { check(epoch == generation) { "Connection was cancelled" }; activeBase = base; chunkAcks = ChunkAcks(ackWindow); slimShell = verified.slimShell }
            val socketBase = base.newBuilder().encodedPath("/ws").query(null).build()
            // `frameParts` (T3 `socketFrameParts.ts`): the server splits a large frame into parts, each a frame of its own, so
            // a multi-MB snapshot keeps the socket visibly alive while it arrives. Old servers ignore it and send whole frames.
            // `ackWindow` only where the descriptor advertises `wsAckWindow`: a server without it would stall on batched Acks.
            fun endpoint(ticket: String?, upgradeProof: String?) = socketBase.newBuilder()
                .apply { if (ticket != null) addQueryParameter("wsTicket", ticket) }.addQueryParameter("orchestrationProtocol", "2")
                .addQueryParameter(FramePartJoiner.QUERY_PARAM, "1")
                .apply { if (ackWindow > 1) addQueryParameter(ChunkAcks.QUERY_PARAM, ackWindow.toString()) }
                .apply { if (upgradeProof != null) addQueryParameter("dpop", upgradeProof) }.build()
            suspend fun ticketed(): Request {
                val ticket = try { ticketRequest("/api/auth/websocket-ticket/rpc") } catch (error: HttpFailure) {
                    if (error.status != 404) throw error
                    ticketRequest("/api/auth/websocket-ticket")
                }
                require(ticket.string("ticket").isNotBlank()) { "Missing WebSocket ticket" }
                // A DPoP session's RPC ticket is bound to the key; the upgrade cannot carry headers, so its proof (GET, the
                // http(s) /ws URL, `ath` over the ticket) travels in the `dpop` query parameter.
                val upgradeProof = if (environment.tokenType == AccessTokenType.DPoP) withContext(Dispatchers.IO) { authorizer.proof("GET", socketBase, ticket.string("ticket")) } else null
                return Request.Builder().url(endpoint(ticket.string("ticket"), upgradeProof)).build()
            }
            // A bearer session presents its token on the upgrade itself (T3 `resolveDirectBearerWebSocketConnection`,
            // server `authenticateWebSocketUpgrade` falling back to `authenticateRequest`), which saves the ticket round
            // trip on every connect. Same verified origin as every other request; redirects are off, so the header never
            // leaves it. A server that refuses it (401/403 on the upgrade, before any session exists) gets one ticketed retry.
            // A DPoP session does the same with its token and a proof (T3 8083cb1681), except over a tunnel, whose edge may drop
            // such headers; an origin that refused them or stayed silent is asked with a ticket for a while ([headerUpgrades]).
            val bearerUpgrade = environment.tokenType != AccessTokenType.DPoP
            val originKey = base.origin
            val token = tokens.current(environment)
            val headerRequest = when {
                bearerUpgrade -> Request.Builder().url(endpoint(null, null)).header("Authorization", "Bearer ${environment.accessToken}").build()
                route.kind == RouteKind.Tunnel || headerUpgrades.usesTicket(originKey) -> null
                // Off the caller's thread: the proof is a keystore signature.
                else -> withContext(Dispatchers.IO) { authorizer.authorize(Request.Builder().url(endpoint(null, null)), token, "GET", socketBase).build() }
            }
            // Set by a 401/403 or by silence; any other failure (no answer at all, a proxy's 502) may be over by the next connect.
            var headersAtFault = false
            val authenticated = headerRequest != null && try {
                // No request has shown yet that the host takes a DPoP credential on an upgrade, and a proxy in front of it may
                // answer with anything or drop the connection, so any failure to open leaves it to the ticket.
                val opened = openSocket(epoch, headerRequest) { !bearerUpgrade || it?.code == 401 || it?.code == 403 }
                when {
                    bearerUpgrade -> { withTimeout(connectionTimeoutMillis) { opened.await() }; true }
                    withTimeoutOrNull(headerSocketPatienceMillis) { opened.await() } != null -> true
                    abandonUnopened(epoch, opened) -> { headersAtFault = true; false }
                    // It was decided just as the time ran out.
                    else -> { opened.await(); true }
                }
            } catch (refusal: UpgradeRefused) { headersAtFault = refusal.credential; false }
            if (authenticated) { if (!bearerUpgrade) headerUpgrades.worked(originKey) }
            else {
                synchronized(lifecycleLock) { check(epoch == generation) { "Connection was cancelled" } }
                val request = ticketed()
                // A newer connect may have started during the ticket round trip; this one must not open a socket over it.
                synchronized(lifecycleLock) { check(epoch == generation) { "Connection was cancelled" } }
                withTimeout(connectionTimeoutMillis) { openSocket(epoch, request).await() }
                // Remembered only now: the ticket opened what the headers did not, so neither the network, a newer connect
                // nor a token renewed meanwhile was the reason.
                if (headersAtFault && !bearerUpgrade && tokens.current(environment).accessToken == token.accessToken) headerUpgrades.refused(originKey)
            }
            pongAt = System.currentTimeMillis()
            heartbeat = scope.launch {
                // Pings go out only while the socket is idle (T3 f1f5c2b4: a frame of any kind already proves it alive).
                // Counting frames instead of reading the clock keeps a device waking from doze from dropping a socket
                // whose pong arrived before it slept. [framesAtPing] is the count when the outstanding ping went out.
                // Idleness counts frames other than pongs, so the pong to the last ping leaves the next tick idle: an idle
                // socket is pinged every interval and its last frame stays under twice the interval old (the 20 s and
                // 30 s freshness checks rely on that), and a dead one fails within about two intervals.
                fun traffic() = inboundFrames.value - pongs.value
                var trafficAtTick = traffic()
                var framesAtPing: Long? = null
                while (isActive && epoch == generation) {
                    delay(heartbeatIntervalMillis)
                    // A socket torn down between the delay and the ping must not crash the app scope.
                    synchronized(lifecycleLock) {
                        if (epoch != generation) return@launch
                        val frames = inboundFrames.value
                        if (framesAtPing == frames) { fail(epoch, "Connection timed out; any pending command outcome is uncertain. Reconnect to refresh."); return@launch }
                        framesAtPing = null
                        val traffic = traffic()
                        val idle = traffic == trafficAtTick
                        trafficAtTick = traffic
                        if (idle) {
                            if (socket?.send(EffectRpc.signal("Ping").toString()) != true) { fail(epoch, "Connection lost; reconnect to refresh"); return@launch }
                            framesAtPing = frames
                        }
                    }
                }
            }
            // Without a cursor that could resume these rows, the shell snapshot does not depend on the config: ask for both
            // at once (config first, so its small snapshot leads). With one, the server's origin decides whether the cursor
            // still resumes. A descriptor that names it lets the resume go out with the config too, held back until the config
            // confirms it ([settleUnverifiedShell]); otherwise the shell waits for the config.
            val plan = synchronized(lifecycleLock) {
                check(epoch == generation) { "Connection was cancelled" }
                shellPlannedEpoch = epoch
                val rows = ShellRows(state.value.projects, rawShellThreads)
                when {
                    !shellResume.mayResume(environment.id, rows) -> ShellPlan.Snapshot
                    verified.shellOrigin == null -> ShellPlan.AfterConfig
                    shellResume.cursor(environment.id)?.origin == verified.shellOrigin -> ShellPlan.Resume
                    // Ruled out whatever the config says: a snapshot needs no confirmation.
                    shellResume.cursor(environment.id)?.origin?.let(verified.shellOrigin::rulesOut) != false -> ShellPlan.Snapshot
                    // Only one of them names its migration: the config decides.
                    else -> ShellPlan.AfterConfig
                }
            }
            val config = coroutineScope {
                val reply = async(start = CoroutineStart.UNDISPATCHED) { firstServerConfig(epoch, environment.id) }
                when (plan) {
                    ShellPlan.Snapshot -> subscribeShellBeforeOrigin(epoch, environment.id)
                    ShellPlan.Resume -> verified.shellOrigin?.let { subscribeUnverifiedShell(epoch, environment.id, it) }
                    ShellPlan.AfterConfig -> Unit
                }
                reply.await()
            }
            // Parsed outside the lock; the epoch check and everything this connection publishes then happen in one locked
            // block, so a stream failure in between can never be overwritten by a stale Connected.
            val mayPreview = permissions?.any { it.jsonPrimitive.content == "preview:operate" } == true
            val browserCapable = config.obj("environment").obj("capabilities")["serverBrowser"]?.jsonPrimitive?.booleanOrNull == true
            val threadStop = (config.obj("environment").obj("capabilities")["threadStop"] as? JsonPrimitive)?.booleanOrNull == true
            val sideChats = (config.obj("environment").obj("capabilities")["sideChats"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
            val pullRequestsCapable = (config.obj("environment").obj("capabilities")["pullRequests"] as? JsonPrimitive)?.booleanOrNull == true
            val pullRequestChecksCapable = (config.obj("environment").obj("capabilities")["pullRequestChecks"] as? JsonPrimitive)?.booleanOrNull == true
            val issues = (config.obj("environment").obj("capabilities")["issues"] as? JsonPrimitive)?.booleanOrNull == true
            val snapshotsOnDemand = (config.obj("environment").obj("capabilities")["providerWorkspaceSnapshotsOnDemand"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
            val handoffSupported = threadHandoffSupported(config)
            val streamsCommandOutput = commandOutputStreamingCapability(config)
            val findSupported = threadFindCapability(config)
            val workspaceMoves = threadWorkspaceMovesSupported(config)
            val pastedSecretFiles = pastedSecretFilesSupported(config)
            val issueLinkedThreads = issues && (config.obj("environment").obj("capabilities")["issueLinkedThreads"] as? JsonPrimitive)?.booleanOrNull == true
            // The capability only says the server honors `enablePreviewTunnel` (absent where the tunnel cannot be switched off);
            // whether the tunnel is off comes from the config's effective value.
            val tunnel = PreviewTunnelConfig().withConfig(config)
            val models = catalogModels(config.objects("providers"))
            val defaultMode = RuntimeMode.fromWire(config.obj("settings").string("defaultRuntimeMode"))
            val defaultEnvMode = ThreadEnvMode.fromWire(config.obj("settings").string("defaultThreadEnvMode"))
            val (defaultModel, projectDefaults) = newThreadDefaults(config["settings"] as? JsonObject)
            val preferences = modelPreferences(config["settings"] as? JsonObject, ModelPreferences())
            val origin = shellOrigin(environment.id, config)?.copy(slim = synchronized(lifecycleLock) { slimShell })
            val providers = providerInstances(config)
            val endpoints = directEndpointHints(config)
            val suggestions = promptSuggestionsSetting(config["settings"] as? JsonObject)
            val threadGroupsSupported = threadGroupsCapability(config)
            val groupsEnabled = threadGroupsSetting(config["settings"] as? JsonObject)
            val uploads = attachmentUploadSupport(config)
            val addProject = addProjectConfig(config)
            val maintenanceFacts = parseServerMaintenance(environment.id, config, session)
            beforeConnectPublished?.invoke()
            synchronized(lifecycleLock) {
                check(epoch == generation) { "Connection was cancelled" }
                promptSuggestionsEnabled = suggestions
                threadGroupsEnabled = groupsEnabled
                htmlPreviewThemeSupported = htmlPreviewThemeCapability(config)
                maintenanceSession = session; maintenance.value = maintenanceFacts
                authorized = mayOperate; previewAuthorized = mayPreview; settingsAuthorized = mayWriteSettings; serverPreferences = preferences; serverBrowser = browserCapable
                directEndpoints = endpoints; tunnelConfig = tunnel; liveShellOrigin = origin; shellResume.originKnown(origin)
                configProviders = config.objects("providers")
                providerSnapshotsOnDemand = snapshotsOnDemand
                threadFindServerSkills = threadFindServerSkillsCapability(config)
                agentMcpServerUpdates = (config.obj("environment").obj("capabilities")["agentMcpServerUpdates"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
                applyScratchRoot(scratchWorkspaceRoot(config))
                addProjectSource = config
                update { it.copy(addProjectConfig = addProject, canReadFiles = mayReadFiles) }
                settingsProviderInstances = providerInstanceSettings(config["settings"] as? JsonObject)
                update { it.copy(canManageProviders = mayManageProviders, usageAccessAnswers = settingsProviderInstances?.let(::usageAccessAnswers)) }
                // An early shell synchronized before its origin was known has a checkpoint without its cursor.
                if (shellSynced) checkpointShell(marker = false)
                update { it.copy(connection = ConnectionStatus.Connected, threadActionsConfigured = true, activeRoute = route, canReadUsage = mayReadUsage, models = models, providers = providers, defaultRuntimeMode = defaultMode, defaultThreadEnvMode = defaultEnvMode, defaultModelSelection = defaultModel, projectDefaults = projectDefaults, modelPreferences = preferences, threadStopSupported = threadStop, sideChatsSupported = sideChats, threadWorkspaceMovesSupported = workspaceMoves, pastedSecretFilesSupported = pastedSecretFiles, issuesSupported = issues, issueLinkedThreadsSupported = issueLinkedThreads, pullRequestsSupported = pullRequestsCapable, pullRequestChecksSupported = pullRequestChecksCapable, threadHandoffSupported = handoffSupported, commandOutputStreamingSupported = streamsCommandOutput, threadFindSupported = findSupported, canWriteSourceControl = mayWriteSourceControl, previewTunnelSetting = tunnel.capability, previewTunnelDisabled = tunnel.disabled,
                    threadGroupsSupported = threadGroupsSupported, threadGroupsEnabled = groupsEnabled, threads = shownShellThreads(rawShellThreads, groupsEnabled),
                    selectedModel = it.selectedModel?.let { selected -> models.firstOrNull { m -> m.instanceId == selected.instanceId && m.model == selected.model } ?: selected }) }
                // Route hints (a second config snapshot and the link-state read) would compete with the snapshot on a slow
                // link; they wait for the shell's synchronized marker.
                pendingRouteHints = { startRouteHints(epoch, environment, base) }
                update { it.copy(attachmentUploads = uploads) }
                syncPromptSuggestion()
                syncHtmlPreviewTheme()
                activityEpoch = epoch; activityRejected = false; activityLeased = false
                scheduleActivityReports()
                // Without a live config stream (rejected, or ended), nothing keeps the setting and policy current.
                if (configSubscription == null) configStreamLost() else parseHostPressure(config["hostPressure"])?.let(::applyHostPressure)
                // Stream events that followed the first snapshot apply on top of it, in order.
                configPublished = true
                earlyConfigEvents.toList().also { earlyConfigEvents.clear() }.forEach { serverConfigEvent(epoch, environment.id, it) }
                if (epoch == generation) settleUnverifiedShell(epoch, environment.id, origin)
            }
            if (plan == ShellPlan.AfterConfig) subscribeShell(epoch, environment.id, origin)
            // An early shell may already be synchronized; writes still needed Connected, so re-evaluate them now.
            synchronized(lifecycleLock) { if (epoch == generation) { writable(); shellLive() } }
            startRenewal(epoch, base)
            synchronized(lifecycleLock) {
                if (epoch != generation) return@synchronized
                // An early shell is already synchronized: a selected thread it no longer lists is dropped, never subscribed.
                state.value.selectedThreadId?.let { id -> if (shellReady) settleSelection(id) else selectThreadNow(id) }
            }
        } catch (error: CancellationException) {
            if (error is TimeoutCancellationException && currentCoroutineContext().isActive) {
                val message = "T3 connection timed out. Check the server and network, then try again."
                fail(epoch, message)
                throw PairingException(message, if (sessionChecked) ConnectFailure.AfterSession else ConnectFailure.Other)
            }
            // Superseded, paused or cancelled by the user: close, but never silently.
            synchronized(lifecycleLock) { if (epoch == generation) disconnectNow("Connection attempt was cancelled. Reconnect to continue.") }
            throw error
        }
        catch (thrown: Exception) {
            val kind = when {
                thrown is RouteSelectionFailed -> thrown.kind
                sessionChecked -> ConnectFailure.AfterSession
                else -> ConnectFailure.Other
            }
            val error = (thrown as? RouteSelectionFailed)?.error ?: thrown
            val message = when (error) {
                is PairingException -> error.message ?: "Connection failed"
                is HttpFailure, is DpopKeyUnavailable, is TokenRenewalRejected, is TokenRenewalUnavailable -> error.message ?: "Connection failed"
                is RequestTimedOut, is java.io.InterruptedIOException -> "T3 connection timed out. Check the server and network, then try again."
                else -> "Connection failed. Check the network and server, or pair again."
            }
            fail(epoch, message)
            throw PairingException(message, kind)
        }
    }
    /** How a connect asks for the shell: a full snapshot or a resume alongside the config, or only once the config answered. */
    private enum class ShellPlan { Snapshot, Resume, AfterConfig }
    /**
     * The upgrade failed before any session existed; the caller retries once with a ticket. [credential]: it was answered
     * with 401/403, so what the upgrade carried was the reason.
     */
    private class UpgradeRefused(val credential: Boolean) : IllegalStateException("WebSocket upgrade refused")
    /**
     * Gives up on the socket that should have completed [opened], so a ticketed one can take its place. False when it opened
     * after all. It stops being [socket] before it is cancelled, so its failure can no longer end the connection.
     */
    private fun abandonUnopened(epoch: Long, opened: CompletableDeferred<Unit>): Boolean {
        val abandoned = synchronized(lifecycleLock) {
            check(epoch == generation) { "Connection was cancelled" }
            if (opened.isCompleted) return false
            socket.also { socket = null }
        }
        abandoned?.cancel()
        return true
    }
    /**
     * Opens [request] as the live socket of [epoch]; the result completes once it is open. When [refused] accepts a failure
     * before that (with the answer, if there was one), it completes with [UpgradeRefused] instead of failing the connection.
     * A socket that is no longer [socket] says nothing about the connection, even within the same epoch.
     */
    private fun openSocket(epoch: Long, request: Request, refused: (Response?) -> Boolean = { false }): CompletableDeferred<Unit> {
        val opened = CompletableDeferred<Unit>()
        // This socket's parts; a new socket starts with a new joiner, and a superseded one drops what it held. Only the
        // socket's reader thread touches it.
        val parts = FramePartJoiner(maxFrameChars)
        // Caller holds [lifecycleLock].
        fun current(webSocket: WebSocket) = epoch == generation && webSocket === socket
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { synchronized(lifecycleLock) { if (current(webSocket)) opened.complete(Unit) else webSocket.cancel() } }
            override fun onMessage(webSocket: WebSocket, text: String) {
                // Every part is a frame on the wire, so each one proves the socket alive (T3 counts socket messages). It is
                // counted before the decode, so a link check never mistakes a socket busy decoding a large frame for a silent one.
                synchronized(lifecycleLock) {
                    if (!current(webSocket)) { parts.reset(); return }
                    frameAt = System.currentTimeMillis(); awaitingReply = false; inboundFrames.update { it + 1 }
                }
                // Joined and parsed on the reader thread outside the lock (T3 audit: a multi-MB snapshot parsed under the
                // lock blocked every UI call for its whole decode); only dispatch needs the lock.
                var frames: List<JsonObject>? = null
                var failure: Exception? = null
                val whole = try { parts.accept(text) } catch (error: Exception) { failure = error; null }
                if (whole != null) try { frames = EffectRpc.decode(whole, maxFrameChars) } catch (error: Exception) { failure = error }
                synchronized(lifecycleLock) {
                    if (!current(webSocket)) { parts.reset(); return }
                    when (val error = failure) {
                        is FrameTooLarge -> oversizedFrame(epoch, error)
                        null -> try { frames?.forEach { if (epoch == generation) receive(it) } } catch (_: Exception) { fail(epoch, "Invalid server RPC response") }
                        else -> fail(epoch, "Invalid server RPC response")
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!opened.isCompleted && refused(response)) { opened.completeExceptionally(UpgradeRefused(response?.code == 401 || response?.code == 403)); return }
                synchronized(lifecycleLock) {
                    val live = current(webSocket)
                    opened.completeExceptionally(IllegalStateException("Connection failed"))
                    if (live) fail(epoch, "Connection lost; any pending command outcome is uncertain. Reconnect to refresh.")
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { synchronized(lifecycleLock) { if (current(webSocket)) fail(epoch, "Connection closed; reconnect to refresh") } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
        }
        // Created and published under the lock, and only for the current connection: a newer connect keeps its own
        // socket, and no callback (which takes the lock) runs before the field is set. `newWebSocket` only enqueues.
        synchronized(lifecycleLock) {
            if (epoch == generation) socket = http.newWebSocket(request, listener)
            else opened.completeExceptionally(IllegalStateException("Connection was cancelled"))
        }
        return opened
    }

    /**
     * The connection's first server config: the first `subscribeServerConfig` snapshot (T3 mobile's `initialConfig`),
     * so the full config never travels twice. The stream stays open for later updates (see [serverConfigEvent]); it
     * is optional, so its later end never fails the session. A server that rejects or ends it before the snapshot
     * answers `server.getConfig` instead, and the stream then counts as lost.
     */
    private suspend fun firstServerConfig(epoch: Long, environmentId: String): JsonObject {
        val first = CompletableDeferred<JsonObject>()
        synchronized(lifecycleLock) {
            check(epoch == generation) { "Connection was cancelled" }
            firstConfig = first; configPublished = false; earlyConfigEvents.clear()
            configRequestedAt = System.currentTimeMillis()
            val normalizer = ConfigStreamNormalizer()
            configSubscription = subscribe("subscribeServerConfig", SERVER_CONFIG_SUBSCRIPTION_INPUT) { event ->
                val normalized = normalizer.normalize(event)
                if (normalized != null) serverConfigEvent(epoch, environmentId, normalized)
                // A compact first snapshot that cannot be expanded: read the first config with `server.getConfig` instead.
                else if (event.string("type") == "compactSnapshot" && epoch == generation) firstConfig?.takeUnless { it.isCompleted }?.completeExceptionally(ConfigStreamUnavailable())
            }
        }
        val snapshot = try { withTimeoutOrNull(requestTimeoutMillis) { first.await() } ?: throw RequestTimedOut() } catch (_: ConfigStreamUnavailable) { null }
        // getConfig resolves discovery fully; the stream's first snapshot may not have.
        synchronized(lifecycleLock) { if (epoch == generation) endpointsProvisional = snapshot != null }
        if (snapshot != null) return snapshot
        val requestedAt = System.currentTimeMillis()
        return rpc("server.getConfig", buildJsonObject {}, epoch).jsonObject.also { config ->
            synchronized(lifecycleLock) { if (epoch == generation) recordHostClock(environmentId, config, requestedAt) }
        }
    }

    /** Reads the host's clock from the connection's first [config]; one without `serverTime` forgets it. Caller holds [lifecycleLock]. */
    private fun recordHostClock(environmentId: String, config: JsonObject, requestedAt: Long) {
        val serverTime = HostClock.parse(config["serverTime"])
        hostReportsTime = serverTime != null
        HostClock.record(environmentId, serverTime, requestedAt, System.currentTimeMillis())
    }

    /**
     * Raises the host's clock to a live update's [stamp], received with the socket message being handled ([frameAt]). Replayed
     * updates are left out: they may predate a backward correction of that clock. Caller holds [lifecycleLock].
     */
    private fun observeHostTime(stamp: JsonElement?) {
        if (!hostReportsTime) return
        HostClock.observe(state.value.environment?.id ?: return, HostClock.parse(stamp) ?: return, frameAt)
    }

    /**
     * T3 `server.probe` after a resumed or re-checked link: the host's clock may have moved while this device or the host
     * slept. A read that is never awaited; no answer keeps the last reading.
     */
    private fun probeHostClock(epoch: Long) {
        val environmentId = synchronized(lifecycleLock) { if (epoch == generation && hostReportsTime) state.value.environment?.id else null } ?: return
        scope.launch {
            val requestedAt = System.currentTimeMillis()
            val reply = try { rpc("server.probe", JsonObject(emptyMap()), epoch) } catch (error: CancellationException) { throw error } catch (_: Exception) { return@launch }
            val receivedAt = System.currentTimeMillis()
            val serverTime = HostClock.parse((reply as? JsonObject)?.get("serverTime")) ?: return@launch
            synchronized(lifecycleLock) { if (epoch == generation) HostClock.record(environmentId, serverTime, requestedAt, receivedAt) }
        }
    }

    /**
     * Route hints of the live connection: one [RouteHints] with the first config's `directEndpoints` and the link-state
     * tunnel, then one per `subscribeServerConfig` snapshot whose `directEndpoints` change. The link-state read dies
     * with the connection. Started at the connection's first shell `synchronized` marker (see [shellLive]), never before.
     */
    private fun startRouteHints(epoch: Long, environment: SavedEnvironment, base: HttpUrl) = synchronized(lifecycleLock) {
        if (epoch != generation) return@synchronized
        linkStateJob = scope.launch {
            val tunnel = linkState(base, environment)
            synchronized(lifecycleLock) {
                if (epoch == generation) { initialHintSent = true; hints.tryEmit(RouteHints(environment.id, directEndpoints, tunnel, additive = endpointsProvisional)) }
            }
            // No later snapshot changed the first snapshot's list: T3 found nothing more, so it may now remove routes.
            if (synchronized(lifecycleLock) { !endpointsProvisional || directEndpoints == null }) return@launch
            delay(directEndpointsSettleMillis)
            synchronized(lifecycleLock) {
                if (epoch == generation && endpointsProvisional) {
                    endpointsProvisional = false
                    directEndpoints?.let { hints.tryEmit(RouteHints(environment.id, it, TunnelHint.Unknown)) }
                }
            }
        }
    }

    /**
     * The first `snapshot` is the connection's first config ([firstServerConfig]); events after it wait until that config
     * is published. Later, a `snapshot` feeds the route hints, the preview-tunnel config, the model preferences and the
     * providers; a `settingsUpdated` event the tunnel config and preferences (it carries no policy, so the last snapshot's
     * policy stands); `providerStatuses` and `providerStatusDeltas` the providers. Every other event is ignored. A
     * snapshot without `directEndpoints` says nothing and keeps the last hint.
     */
    private fun serverConfigEvent(epoch: Long, environmentId: String, event: JsonObject) {
        if (epoch != generation) return
        firstConfig?.takeUnless { it.isCompleted }?.let { first ->
            // The server sends its snapshot first; nothing before it can apply yet.
            // The clock is read first, so the first timers already use it.
            if (event.string("type") == "snapshot") (event["config"] as? JsonObject)?.let { recordHostClock(environmentId, it, configRequestedAt); first.complete(it) } ?: first.completeExceptionally(IllegalStateException("Invalid server config"))
            return
        }
        if (!configPublished) { earlyConfigEvents += event; return }
        if (event.string("type") == PROVIDER_CHECK_STAMPS_EVENT) { applyProviderCheckStamps(event); return }
        streamProviders(event, configProviders)?.let(::applyConfigProviders)
        when (event.string("type")) {
            "settingsUpdated" -> ((event["payload"] as? JsonObject)?.get("settings") as? JsonObject)?.let { applyAddProjectSource(addProjectSourceWithSettings(addProjectSource, it)); applyTunnelConfig(tunnelConfig.withSettings(it)); applyModelPreferences(it); applyPromptSuggestionsSetting(promptSuggestionsSetting(it)); applyThreadGroupsSetting(threadGroupsSetting(it)) }
            "snapshot" -> (event["config"] as? JsonObject)?.let { applyServerMaintenance(environmentId, it); scratchWorkspaceRoot(it)?.let(::applyScratchRoot); applyAddProjectSource(it); applyTunnelConfig(tunnelConfig.withConfig(it)); applyModelPreferences(it["settings"] as? JsonObject); applyPromptSuggestionsSetting(promptSuggestionsSetting(it["settings"] as? JsonObject)); applyThreadGroupsConfig(it); applyPastedSecretFiles(it); parseHostPressure(it["hostPressure"])?.let(::applyHostPressure) }
            "hostPressureUpdated" -> parseHostPressure(event["payload"])?.let(::applyHostPressure)
        }
        if (event.string("type") != "snapshot") return
        val endpoints = directEndpointHints(event.obj("config")) ?: return
        // A later snapshot carries T3's fully resolved list (it sends one only when that list differs).
        if (endpoints == directEndpoints) return
        directEndpoints = endpoints; endpointsProvisional = false
        if (initialHintSent) hints.tryEmit(RouteHints(environmentId, endpoints, TunnelHint.Unknown))
    }

    /** A later config snapshot's version, capabilities and managed policy; one without a server version keeps the last. Caller holds [lifecycleLock]. */
    private fun applyServerMaintenance(environmentId: String, config: JsonObject) {
        val session = maintenanceSession ?: return
        parseServerMaintenance(environmentId, config, session)?.let { maintenance.value = it }
    }

    /** Publishes the catalog and provider instances of the config stream's [providers]. Caller holds [lifecycleLock]. */
    private fun applyConfigProviders(providers: List<JsonObject>) {
        if (providers == configProviders) return
        // A provider status refresh that only moves check times (T3 9e33bae4 `serverProviderCheckStamps`) keeps the
        // model catalog, and unchanged lists keep their instances, so nothing that reads them recomposes.
        val catalogChanged = withoutCheckTimes(providers) != withoutCheckTimes(configProviders)
        configProviders = providers
        val current = state.value
        val models = if (!catalogChanged) current.models else catalogModels(providers).takeUnless { it == current.models } ?: current.models
        val instances = providerInstances(providers).takeUnless { it == current.providers } ?: current.providers
        if (models === current.models && instances === current.providers) return
        update { it.copy(models = models, providers = instances,
            selectedModel = it.selectedModel?.let { selected -> models.firstOrNull { m -> m.instanceId == selected.instanceId && m.model == selected.model } ?: selected }) }
    }

    /**
     * A check-stamp refresh ([PROVIDER_CHECK_STAMPS_EVENT]) moves only check times: the restamped providers replace
     * their held copies and their instances (usage limits show `checkedAt`); the model catalog stays as it is, with no
     * rebuild or full-list compare. Caller holds [lifecycleLock].
     */
    private fun applyProviderCheckStamps(event: JsonObject) {
        val stamped = ((event["payload"] as? JsonObject)?.get("providers") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (stamped.isEmpty()) return
        configProviders = replaceProviders(configProviders, stamped)
        val byInstance = stamped.associateBy { it.string("instanceId") }
        val current = state.value.providers
        val instances = current.map { instance -> byInstance[instance.instanceId]?.let { providerInstances(listOf(it)).single() } ?: instance }
        if (instances != current) update { it.copy(providers = instances) }
    }

    /**
     * The config stream is not live (it never started, ended or failed), so nothing keeps the connect-time setting and
     * policy current: they stop counting, and the `TunnelDisabled` handshake decides. Prompt suggestions turn off, so a
     * setting switched off meanwhile never keeps them running. Caller holds [lifecycleLock].
     */
    private fun configStreamLost() {
        applyTunnelConfig(tunnelConfig.copy(settingEnabled = null, policyAllows = null))
        applyPromptSuggestionsSetting(false)
        applyHostPressure(null)
    }

    /** Publishes the host's live pressure (null clears it: the config stream that carried it is gone). Caller holds [lifecycleLock]. */
    private fun applyHostPressure(pressure: HostPressure?) {
        if (state.value.hostPressure != pressure) update { it.copy(hostPressure = pressure) }
    }

    /** Adopts the model preferences of server [settings] (a missing key keeps the last value). Caller holds [lifecycleLock]. */
    private fun applyModelPreferences(settings: JsonObject?) {
        serverPreferences = modelPreferences(settings, serverPreferences)
        publishModelPreferences()
        applyUsageAccessSettings(settings)
    }
    /** Adopts the usage access answers of server [settings] (absent settings keep the last ones). Caller holds [lifecycleLock]. */
    private fun applyUsageAccessSettings(settings: JsonObject?) {
        settingsProviderInstances = providerInstanceSettings(settings) ?: settingsProviderInstances
        publishUsageAccess()
    }
    private fun publishUsageAccess() {
        val answers = settingsProviderInstances?.let(::usageAccessAnswers)
        if (state.value.usageAccessAnswers != answers) update { it.copy(usageAccessAnswers = answers) }
    }
    /** Publishes [serverPreferences] with the [pendingFavorites] on top. Caller holds [lifecycleLock]. */
    private fun publishModelPreferences() {
        val favorites = pendingFavorites.fold(serverPreferences.favorites) { list, change ->
            if (!change.favorite) list - change.key else if (change.key in list) list else list + change.key
        }
        val shown = serverPreferences.copy(favorites = favorites)
        if (state.value.modelPreferences != shown) update { it.copy(modelPreferences = shown) }
    }

    /** Publishes the preview-tunnel config. Caller holds [lifecycleLock]. */
    private fun applyTunnelConfig(config: PreviewTunnelConfig) {
        tunnelConfig = config
        if (state.value.previewTunnelDisabled != config.disabled) update { it.copy(previewTunnelDisabled = config.disabled) }
    }

    /** Adopts a `promptSuggestionsEnabled` value from a config snapshot or settings update. Caller holds [lifecycleLock]. */
    private fun applyPromptSuggestionsSetting(enabled: Boolean) {
        if (promptSuggestionsEnabled == enabled) return
        promptSuggestionsEnabled = enabled
        syncPromptSuggestion()
    }

    /** Adopts `capabilities.threadGroups` and `settings.threadGroupsEnabled` from a config snapshot. Caller holds [lifecycleLock]. */
    private fun applyThreadGroupsConfig(config: JsonObject) {
        val supported = threadGroupsCapability(config)
        val enabled = threadGroupsSetting(config["settings"] as? JsonObject)
        val prevEnabled = threadGroupsEnabled
        threadGroupsEnabled = enabled
        val shown = if (prevEnabled != enabled) shownShellThreads(rawShellThreads, enabled) else state.value.threads
        if (state.value.threadGroupsSupported != supported || state.value.threadGroupsEnabled != enabled || shown !== state.value.threads) {
            update { it.copy(threadGroupsSupported = supported, threadGroupsEnabled = enabled, threads = shown) }
        }
    }

    /** Adopts `pastedSecretFiles` from a config snapshot. Caller holds [lifecycleLock]. */
    private fun applyPastedSecretFiles(config: JsonObject) {
        val supported = pastedSecretFilesSupported(config)
        if (state.value.pastedSecretFilesSupported != supported) update { it.copy(pastedSecretFilesSupported = supported) }
    }

    /** Adopts `settings.threadGroupsEnabled` from a settings update, blanking or revealing `group`. Caller holds [lifecycleLock]. */
    private fun applyThreadGroupsSetting(enabled: Boolean) {
        if (threadGroupsEnabled == enabled) return
        threadGroupsEnabled = enabled
        update { it.copy(threadGroupsEnabled = enabled, threads = shownShellThreads(rawShellThreads, enabled)) }
    }

    /**
     * Keeps `orchestration.subscribePromptSuggestion` running for the selected thread exactly while the setting is on, the
     * connection is up and that thread's own subscription is live. The stream is optional: its end or rejection clears the
     * suggestion and is never retried for the same thread (a thread switch, setting change or reconnect starts afresh).
     * Caller holds [lifecycleLock].
     */
    private fun syncPromptSuggestion() {
        val threadId = state.value.selectedThreadId
        val wanted = promptSuggestionsEnabled && socket != null && state.value.connection == ConnectionStatus.Connected &&
            threadId != null && threadSubscription != null
        if (wanted && suggestionThread == threadId) return
        stopPromptSuggestion()
        if (!wanted) return
        val epoch = generation
        val token = suggestionGeneration
        suggestionThread = threadId
        suggestionSubscription = runCatching {
            subscribe("orchestration.subscribePromptSuggestion", buildJsonObject { put("threadId", threadId) }) { item ->
                if (epoch == generation && token == suggestionGeneration && state.value.selectedThreadId == threadId) {
                    val value = promptSuggestion(item)
                    if (state.value.promptSuggestion != value) update { it.copy(promptSuggestion = value) }
                }
            }
        }.getOrNull()
    }

    /**
     * Keeps `subscribeHtmlPreviewTheme` running exactly while the server advertises `htmlPreviewTheme`, the app has a theme,
     * the selected thread's conversation is on screen in the foreground and that thread's own subscription is live: the
     * server then renders the agent's `html_render` pages with this device's colors. The theme is part of the request, so a
     * new theme replaces the stream. The stream is optional: its end or rejection is silent and not retried for the same
     * thread and theme (a thread switch, theme change or reconnect starts afresh). Caller holds [lifecycleLock].
     */
    private fun syncHtmlPreviewTheme() {
        val threadId = state.value.selectedThreadId
        val theme = htmlPreviewTheme
        val wanted = htmlPreviewThemeSupported && theme != null && threadViewing && socket != null &&
            state.value.connection == ConnectionStatus.Connected && threadId != null && threadSubscription != null
        val key = if (threadId != null && theme != null) threadId to theme else null
        if (wanted && themeKey == key) return
        stopHtmlPreviewTheme()
        if (!wanted || key == null) return
        themeKey = key
        themeSubscription = runCatching {
            subscribe("subscribeHtmlPreviewTheme", htmlPreviewThemePayload(threadId!!, theme!!)) { }
        }.getOrNull()
    }

    /** Interrupts the theme stream. Caller holds [lifecycleLock]. */
    private fun stopHtmlPreviewTheme() {
        themeSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        themeSubscription = null; themeKey = null
    }

    override fun setHtmlPreviewTheme(theme: HtmlPreviewTheme?) = synchronized(lifecycleLock) {
        if (htmlPreviewTheme == theme) return@synchronized
        htmlPreviewTheme = theme; syncHtmlPreviewTheme()
    }

    /** Interrupts the suggestion stream and clears its value. Caller holds [lifecycleLock]. */
    private fun stopPromptSuggestion() {
        suggestionGeneration++
        suggestionSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        suggestionSubscription = null; suggestionThread = null
        if (state.value.promptSuggestion != null) update { it.copy(promptSuggestion = null) }
    }

    /** `GET /api/connect/link-state` on the verified route; any failure is [TunnelHint.Unknown] and never fails the connection. */
    private suspend fun linkState(base: HttpUrl, environment: SavedEnvironment): TunnelHint = try {
        val state = withTimeoutOrNull(LINK_STATE_TIMEOUT_MS) {
            authorizedFetch(environment, "GET", base.resolve("/api/connect/link-state")!!, LINK_STATE_TIMEOUT_MS)
        }
        if (state == null) TunnelHint.Unknown else tunnelHint(state)
    } catch (error: CancellationException) { throw error } catch (_: Exception) { TunnelHint.Unknown }

    override suspend fun preflight(environmentId: String, route: EnvironmentRoute, allowInsecureHttp: Boolean, timeoutMillis: Long): Boolean {
        if (route.kind == RouteKind.Ssh || timeoutMillis <= 0) return false
        val base = try { url(route.baseUrl, allowInsecureHttp) } catch (_: PairingException) { return false }
        return try {
            val answers = checkHost(environmentId, base) { withTimeoutOrNull(timeoutMillis) { descriptor(base, timeoutMillis) } }
            if (answers) silentRoutes.remove(environmentId, route)
            answers
        }
        catch (error: CancellationException) { throw error } catch (_: Exception) { false }
    }

    /** Whether [read]'s descriptor is [environmentId]'s; the connect this check leads to may use it instead of its own ([CheckedDescriptors]), unless [forwarded] by SSH. */
    private suspend fun checkHost(environmentId: String, base: HttpUrl, forwarded: Boolean = false, read: suspend () -> JsonObject?): Boolean {
        val network = checkedDescriptors.network
        val answer = try { read()?.takeIf { it.string("environmentId") == environmentId } }
            catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        checkedDescriptors.remember(environmentId, base, answer.takeUnless { forwarded }, network)
        return answer != null
    }

    override fun networkChanged() { silentRoutes.clear(); checkedDescriptors.networkChanged() }

    /**
     * Counts every mutation from its first local check until its outcome: message send, interrupt, thread stop, queue changes, request response,
     * runtime mode and model changes, model favourites, thread launch, subagent stop, thread actions and settlement undo. Reads
     * (configuration, projections, usage, screens, downloads) do not count; a switch only re-reads them.
     */
    override fun isIdleForRouteSwitch(): Boolean =
        mutationsInFlight.get() == 0 && pullRequestEnvironments.values.none { it.actions.hasSendingMutation() }

    /** Any pong after this ping proves the socket; silence, a failed send or a drop meanwhile fails this connection only. */
    override suspend fun verifyLink(timeoutMillis: Long): Boolean {
        val lost = "Connection stopped answering; any pending command outcome is uncertain. Reconnect to refresh."
        val (epoch, before) = synchronized(lifecycleLock) {
            if (socket == null || state.value.connection != ConnectionStatus.Connected) return false
            val epoch = generation; val before = pongs.value
            if (socket?.send(EffectRpc.signal("Ping").toString()) != true) { fail(epoch, lost); return false }
            epoch to before
        }
        val answered = withTimeoutOrNull(timeoutMillis) {
            merge(pongs.filter { it > before }.map { true }, state.filter { it.connection != ConnectionStatus.Connected }.map { false }).first()
        }
        if (answered == true && epoch == generation) { probeHostClock(epoch); return true }
        fail(epoch, lost)
        return false
    }

    /**
     * T3 resume (91b7eff5, dfa94efc), adapted to one socket: after [RESUME_REPLACEMENT_AFTER_MS] of silence the host is asked
     * up to [RESUME_HOST_CHECKS] times, [RESUME_HOST_CHECK_EVERY_MS] apart. See [verifyAgainstHost].
     */
    override suspend fun verifyResumedLink(timeoutMillis: Long): Boolean =
        verifyAgainstHost(timeoutMillis, RESUME_REPLACEMENT_AFTER_MS, generateSequence { RESUME_HOST_CHECK_EVERY_MS }.take(RESUME_HOST_CHECKS - 1))

    /**
     * T3 supervisor on a network change, adapted to one socket: the host is asked at once, on the connection's own address and
     * on [routes] (the address in use may have stayed behind with the old network), again after 250, 500, 1000 ms and so on.
     * The socket still gets [NETWORK_CHANGE_SOCKET_GRACE_MS] to answer, as Android keeps the old network up for a while, and
     * [NETWORK_CHANGE_BUSY_GRACE_MS] while a command awaits its outcome, which would become uncertain. See [verifyAgainstHost].
     */
    override suspend fun verifyLinkAfterNetworkChange(timeoutMillis: Long, routes: List<EnvironmentRoute>): Boolean =
        verifyAgainstHost(timeoutMillis, 0, generateSequence(NETWORK_CHANGE_HOST_RECHECK_MS) { it * 2 }, routes, handshakeHttp) {
            networkChangeGraceMillis(isIdleForRouteSwitch())
        }

    /**
     * Pings, and when no frame of any kind arrives within [hostCheckAfterMillis], evicts the idle pooled connections (those of
     * a suspended process or a left network are usually dead, and a reconnect over one would stall) and asks the host for its
     * credential-free descriptor, again after each of [recheckAfterMillis] while it does not answer. Any one of the
     * connection's own address and [routes] may answer for it; each passes the URL policy. A host that answers while the
     * socket stays silent for [socketGraceMillis] means the socket is dead: the connection fails now and the caller's
     * reconnect replaces it, instead of waiting out [timeoutMillis]. Upstream races a replacement socket against the old one;
     * this client keeps one socket, so the replacement starts right after the old one is declared dead.
     */
    private suspend fun verifyAgainstHost(
        timeoutMillis: Long, hostCheckAfterMillis: Long, recheckAfterMillis: Sequence<Long>, routes: List<EnvironmentRoute> = emptyList(),
        client: OkHttpClient = http, socketGraceMillis: () -> Long = { 0 },
    ): Boolean {
        val lost = "Connection stopped answering; any pending command outcome is uncertain. Reconnect to refresh."
        data class Probe(val epoch: Long, val frames: Long, val base: HttpUrl?, val environment: SavedEnvironment?, val forwarded: Boolean)
        val probe = synchronized(lifecycleLock) {
            if (socket == null || state.value.connection != ConnectionStatus.Connected) return false
            val epoch = generation; val frames = inboundFrames.value
            if (socket?.send(EffectRpc.signal("Ping").toString()) != true) { fail(epoch, lost); return false }
            Probe(epoch, frames, activeBase, state.value.environment, state.value.activeRoute?.kind == RouteKind.Ssh)
        }
        val pingedAt = System.nanoTime()
        fun answered() = inboundFrames.value != probe.frames
        suspend fun hostAnswers(base: HttpUrl, environmentId: String): Boolean =
            checkHost(environmentId, base, probe.forwarded && base == probe.base) { withTimeoutOrNull(HOST_CHECK_LIMIT_MS) { descriptor(base, HOST_CHECK_LIMIT_MS, enqueued = true, client = client) } }
        suspend fun hostAnswersInTime(base: HttpUrl, environmentId: String): Boolean {
            if (hostAnswers(base, environmentId)) return true
            for (wait in recheckAfterMillis) { delay(wait); if (hostAnswers(base, environmentId)) return true }
            return false
        }
        val alive = withTimeoutOrNull(timeoutMillis) {
            merge(
                inboundFrames.filter { it != probe.frames }.map { true },
                flow {
                    delay(hostCheckAfterMillis)
                    if (answered()) return@flow
                    evictIdleConnections()
                    val environment = probe.environment ?: return@flow
                    val others = routes.filter { it.kind != RouteKind.Ssh }
                        .mapNotNull { try { url(it.baseUrl, environment.allowInsecureHttp) } catch (_: PairingException) { null } }
                    val bases = (listOfNotNull(probe.base) + others).distinct()
                    channelFlow { bases.forEach { base -> launch { if (hostAnswersInTime(base, environment.id)) send(Unit) } } }.firstOrNull() ?: return@flow
                    delay(socketGraceMillis() - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingedAt))
                    emit(answered())
                },
            ).first()
        }
        if (alive == true && probe.epoch == generation) { probeHostClock(probe.epoch); return true }
        synchronized(lifecycleLock) {
            if (answered()) return probe.epoch == generation
            fail(probe.epoch, lost)
        }
        return false
    }

    private suspend fun <T> mutating(block: suspend () -> T): T {
        mutationsInFlight.incrementAndGet()
        try { return block() } finally { mutationsInFlight.decrementAndGet() }
    }
    private fun send(frame: JsonObject) {
        val tag = (frame["_tag"] as? JsonPrimitive)?.contentOrNull
        // Marked before the frame goes out, so its first Chunk always finds it.
        if (tag == "Request") synchronized(lifecycleLock) { chunkAcks.requested(frame.string("id"), frame.string("tag")) }
        else if (tag == "Interrupt") synchronized(lifecycleLock) { chunkAcks.ended(frame.string("requestId")) }
        try { check(socket?.send(frame.toString()) == true) { "Connection is unavailable" } } catch (error: Exception) {
            if (tag == "Request") synchronized(lifecycleLock) { chunkAcks.ended(frame.string("id")) }
            throw error
        }
        if (tag == "Request") requestSent()
    }

    /** Marks a reply awaited and starts [watchReplies] unless one runs. Nothing runs while no request is awaited. */
    private fun requestSent() = synchronized(lifecycleLock) {
        awaitingReply = true
        if (socket == null || replyWatch?.isActive == true) return@synchronized
        val epoch = generation
        replyWatch = scope.launch { watchReplies(epoch) }
    }

    /**
     * T3 supervisor `requestUnanswered` (#44784): a request that no frame of any kind followed for [UNANSWERED_REQUEST_MS]
     * probes the socket ([probeStalledSocket]), which the heartbeat would otherwise leave stalled for 15 s or more. Ends
     * as soon as a frame arrives with no request awaited, so an idle socket is never checked and costs no wakeups.
     */
    private suspend fun watchReplies(epoch: Long) {
        val self = currentCoroutineContext()[Job]
        while (true) {
            val frames = synchronized(lifecycleLock) {
                if (epoch != generation || !awaitingReply) { if (replyWatch === self) replyWatch = null; return }
                inboundFrames.value
            }
            if (withTimeoutOrNull(UNANSWERED_REQUEST_MS) { inboundFrames.first { it != frames } } != null) continue
            // During the connect, its own timeout covers a silent socket.
            if (state.value.connection != ConnectionStatus.Connected) continue
            if (!probeStalledSocket(epoch, frames)) return
        }
    }

    /**
     * Pings the live socket and, after [SILENT_SOCKET_CHECK_AFTER_MS], asks the host for its credential-free descriptor
     * on the connection's own route (T3 `awaitSilentSocket`). Any frame proves the socket alive. When the host answers
     * over HTTP while the socket stays silent (off the LAN only once [remoteSilentSocketAfterMillis] passed), or nothing
     * arrives within [socketProbeTimeoutMillis], the socket is dead: this connection fails, its in-flight requests fail
     * and mutations become uncertain (never replayed), and the caller's reconnect replaces it. False once it failed.
     * Nothing is probed when a frame arrived since [framesAtRequest] or no reply is awaited any more, and a frame that
     * arrives before the failure takes the lock keeps the socket.
     */
    private suspend fun probeStalledSocket(epoch: Long, framesAtRequest: Long): Boolean {
        val lost = "Connection stopped answering; any pending command outcome is uncertain. Reconnect to refresh."
        data class Probe(val frames: Long, val base: HttpUrl?, val environmentId: String?, val quick: Boolean)
        val probe = synchronized(lifecycleLock) {
            if (epoch != generation) return false
            val frames = inboundFrames.value
            if (frames != framesAtRequest || !awaitingReply) return true
            if (socket?.send(EffectRpc.signal("Ping").toString()) != true) { fail(epoch, lost); return false }
            Probe(frames, activeBase, state.value.environment?.id, state.value.activeRoute?.kind == RouteKind.Lan)
        }
        val started = System.nanoTime()
        suspend fun hostAnswers(base: HttpUrl, environmentId: String): Boolean = try {
            withTimeoutOrNull(socketProbeTimeoutMillis) { descriptor(base, socketProbeTimeoutMillis, enqueued = true).string("environmentId") == environmentId } == true
        } catch (error: CancellationException) { throw error } catch (_: Exception) { false }
        val alive = withTimeoutOrNull(socketProbeTimeoutMillis) {
            merge(
                inboundFrames.filter { it != probe.frames }.map { true },
                flow {
                    if (probe.base == null || probe.environmentId == null) return@flow
                    delay(SILENT_SOCKET_CHECK_AFTER_MS)
                    // Only the check that got an answer times the link, not the ones that failed before it.
                    var checkedAt = System.nanoTime()
                    while (!hostAnswers(probe.base, probe.environmentId)) { delay(SILENT_SOCKET_RECHECK_MS); checkedAt = System.nanoTime() }
                    if (!probe.quick) {
                        val hostCheck = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - checkedAt)
                        val remaining = remoteSilentSocketAfterMillis(hostCheck) - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                        if (remaining > 0) delay(remaining)
                    }
                    emit(inboundFrames.value != probe.frames)
                },
            ).first()
        }
        if (alive == true) return true
        synchronized(lifecycleLock) {
            if (inboundFrames.value != probe.frames) return epoch == generation
            fail(epoch, lost)
        }
        return false
    }
    /** [onSent] runs (under [lifecycleLock]) once the request frame is on the socket: failures before it were never sent. */
    /** [onSettled] runs where the request settles (a reply under [lifecycleLock]), even if the caller was cancelled meanwhile. */
    /** [interruptOnAbandon] false leaves a request the caller stops waiting for running on the server (a server update). */
    private suspend fun rpc(tag: String, payload: JsonObject, epoch: Long = generation, guard: () -> Boolean = { true }, timeoutMillis: Long = requestTimeoutMillis, onSent: () -> Unit = {}, onSettled: ((Throwable?) -> Unit)? = null, interruptOnAbandon: Boolean = true): JsonElement {
        check(pending.size < 64) { "Too many outstanding requests" }
        val id = serial.incrementAndGet().toString()
        val result = CompletableDeferred<JsonElement>()
        onSettled?.let { handler -> result.invokeOnCompletion { cause -> handler(cause) } }
        pending[id] = result
        val context = currentCoroutineContext()
        var sent = false
        try { synchronized(lifecycleLock) {
            context.ensureActive()
            if (epoch != generation || !guard()) throw CommandNotSent()
            send(EffectRpc.request(id, tag, payload)); sent = true; onSent()
        }; return withTimeoutOrNull(timeoutMillis) { result.await() } ?: throw RequestTimedOut() }
        finally { if (pending.remove(id) != null && sent && interruptOnAbandon) runCatching { send(EffectRpc.signal("Interrupt", id)) } }
    }
    private fun subscribe(tag: String, payload: JsonObject, handler: (JsonObject) -> Unit): String {
        val id = serial.incrementAndGet().toString(); streams[id] = handler
        try { send(EffectRpc.request(id, tag, payload)) } catch (error: Exception) { streams.remove(id); throw error }
        return id
    }
    private fun receive(frame: JsonObject) {
        val id = frame.string("requestId")
        when (frame.string("_tag")) {
            "Pong" -> { pongAt = System.currentTimeMillis(); pongs.update { it + 1 } }
            "Chunk" -> {
                val requestStream = requestStreams[id]
                // PR refresh signals are bare numbers or scoped event objects.
                if (requestStream != null) (frame["values"] as? JsonArray)?.forEach(requestStream.onValue)
                // The suggestion stream's items may be `null` (no suggestion); it gets them as an empty object.
                else if (id == suggestionSubscription) (frame["values"] as? JsonArray)?.forEach { streams[id]?.invoke(it as? JsonObject ?: JsonObject(emptyMap())) }
                else if (id == shellSubscription) applyShellChunk(id, frame.objects("values"))
                // Each clone value is the full list (a JSON array), not an object.
                else if (id == cloneSubscription) (frame["values"] as? JsonArray)?.lastOrNull()?.let(::applyProjectClones)
                else frame.objects("values").forEach { streams[id]?.invoke(it) }
                // One Ack per Chunk, or per window of Chunks when the server advertised `wsAckWindow`.
                if (chunkAcks.chunk(id)) send(EffectRpc.signal("Ack", id))
            }
            "Exit" -> {
                chunkAcks.ended(id)
                val exit = frame.obj("exit")
                // An optional request stream (PR refreshes, server update progress, lifecycle) ends on its own; it never fails the session.
                requestStreams.remove(id)?.onEnd?.invoke(exit)
                val result = pending.remove(id)
                if (exit.string("_tag") == "Success") result?.complete(exit["value"] ?: JsonNull)
                else result?.completeExceptionally(if (exitInterruptedOnly(exit)) RequestInterrupted() else ServerRejected(exitFailError(exit), firstFailReason(exit), exitUnknownMethod(exit)))
                // The shell resumed ahead of the config may end before that is there: what its end means is settled with it.
                if (unverifiedShell?.end(id) == true) Unit
                else if (streams.remove(id) != null) {
                    // The config stream is optional: rejected before its snapshot, the connect asks `server.getConfig`; its
                    // later end leaves the session alone.
                    // Before publication, the connect sees the null subscription and reports the loss itself.
                    if (id == configSubscription) { configSubscription = null; firstConfig?.takeUnless { it.isCompleted }?.completeExceptionally(ConfigStreamUnavailable()); if (configPublished) configStreamLost() }
                    // Prompt suggestions are optional too: an end or rejection clears the value, without a retry.
                    else if (id == suggestionSubscription) { suggestionSubscription = null; suggestionGeneration++; if (state.value.promptSuggestion != null) update { it.copy(promptSuggestion = null) } }
                    // The `html_render` theme stream is optional too: it ends silently and stays unsubscribed for that thread and theme.
                    else if (id == themeSubscription) themeSubscription = null
                    else if (id == discoverySubscription) discoveryEnded(exit)
                    // The clone stream is optional: its end clears the rows it kept current, and the session stays.
                    else if (id == cloneSubscription) { cloneSubscription = null; if (state.value.projectClones.isNotEmpty() || !state.value.projectClonesLoaded) update { it.copy(projectClones = emptyMap(), projectClonesLoaded = true) } }
                    else if (optionalScreenStreams.remove(id)) {
                        if (id == previewScreenSubscription) { previewScreenSubscription = null; browserScreensFresh = false }
                        if (id == deviceScreenSubscription) { deviceScreenSubscription = null; deviceScreensFresh = false }
                        update { it.copy(screens = it.screens.copy(error = "Remote screen updates ended. Refresh screens to try again.")) }
                    } else if (id == inspector.subscription) inspector.ended(id, state.value.threads)
                    // An ended or interrupted stream says nothing about the thread: those reconnect below.
                    else if (id == threadSubscription && exit.string("_tag") == "Failure" && !exitInterruptedOnly(exit)) {
                        threadSubscription = null
                        threadFailed(exitFailError(exit))
                    }
                    else fail(generation, "Subscription ended; reconnect to refresh")
                }
            }
            "Defect", "ClientProtocolError" -> { chunkAcks.clear(); fail(generation, "Server protocol failure; reconnect to refresh") }
        }
    }
    /**
     * A frame too large to parse. The open thread's snapshot or refresh only closes that thread, and any other reply fails
     * only its own request; a frame of another stream, or one that names no request, fails the session as before.
     * Caller holds [lifecycleLock].
     */
    private fun oversizedFrame(epoch: Long, error: FrameTooLarge) {
        if (epoch != generation) return
        val id = error.requestId
        when {
            id != null && id == threadSubscription -> threadTooLarge()
            id != null && id == inspector.subscription -> inspector.tooLarge()
            id != null && commandOutputStreams.contains(id) -> endCommandOutput(id)
            id != null && pending.containsKey(id) && !streams.containsKey(id) -> pending[id]?.completeExceptionally(error)
            else -> fail(epoch, "The server sent more data than this app can load; reconnect to retry")
        }
    }
    /** Drops the selected thread whose data exceeds [EffectRpc.MAX_FRAME_CHARS]; the connection stays up. Caller holds [lifecycleLock]. */
    private fun threadTooLarge() {
        clearThreadSelection()
        update { it.copy(error = THREAD_TOO_LARGE) }
    }
    /**
     * The server answered that it cannot read the selected thread ([error] is its typed error, null for a defect). A thread
     * that is gone, or that the synchronized shell no longer lists, closes as in [settleSelection]; any other stays open
     * with the reason. A refused sign-in concerns the connection, as on the HTTP routes. Caller holds [lifecycleLock].
     */
    private fun threadFailed(error: JsonObject?) {
        if (error?.string("_tag") == "EnvironmentAuthorizationError") { fail(generation, "Subscription ended; reconnect to refresh"); return }
        if (threadNotFound(error)) { clearThreadSelection(); return }
        // The HTTP routes' `EnvironmentInternalError` carries its readable reason as `detail`.
        threadUnreadable(error?.string("message")?.ifBlank { null } ?: error?.string("detail"))
        settleFailedThread()
    }
    /** Closes the selected thread that could not be read once the synchronized shell does not list it. Caller holds [lifecycleLock]. */
    private fun settleFailedThread() {
        val threadId = state.value.selectedThreadId ?: return
        if (state.value.threadError == null || !shellReady || state.value.threads.any { it.id == threadId }) return
        settleSelection(threadId)
    }
    /**
     * The server could not read the selected thread ([reason] in its own words): only that thread stops, with the rows it
     * already had and no writes, and the connection stays up (T3 marks the thread's own state). Selecting it again retries.
     * Caller holds [lifecycleLock].
     */
    private fun threadUnreadable(reason: String?) {
        presenter.flush()
        threadSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        threadSubscription = null; threadReady = false; threadGeneration++
        refreshSignals?.close(); refreshJob?.cancel(); visits.reset(null); visitTimer?.cancel(); visitTimer = null
        historyLoading = false; publishHistory()
        syncPromptSuggestion()
        syncHtmlPreviewTheme()
        update { it.copy(threadError = reason?.trim()?.take(MAX_THREAD_ERROR_CHARS)?.ifEmpty { null } ?: THREAD_UNREADABLE) }
        writable()
    }
    private fun fail(epoch: Long, message: String) = synchronized(lifecycleLock) {
        if (epoch != generation) return@synchronized
        // The rows the stream already applied stay shown (and cached) while the connection is down.
        presenter.flush()
        fileDownloads.forEach { it.cancel() }; fileDownloads.clear()
        attachmentCalls.forEach { it.cancel() }; attachmentCalls.clear()
        generation++
        shellHttpLoad?.cancel(); shellHttpLoad = null
        inspector.suspend()
        // A history read in flight belongs to the lost connection; it is dropped when it answers, never replayed.
        historyLoading = false; publishHistory()
        refreshSignals?.close(); refreshJob?.cancel(); visits.reset(null); visitTimer?.cancel(); visitTimer = null
        shellReady = false; shellSynced = false; deferredThread = null; threadReady = false; authorized = false; previewAuthorized = false; settingsAuthorized = false
        endShellStream(message)
        resetRoute()
        resetScreens()
        stopPortForwards()
        undoPlan = null; pendingModelSelections = null; serverPreferences = ModelPreferences(); pendingFavorites.clear()
        threadGroupsEnabled = false
        update { it.copy(connection =ConnectionStatus.Error, threadError = null, canWrite = false, canWriteThreads = false, canWriteSettings = false, canWriteSourceControl = false, canReadFiles = false, addProjectConfig = null, projectClones = emptyMap(), projectClonesLoaded = false, pullRequestsSupported = false, pullRequestChecksSupported = false, modelPreferences = ModelPreferences(), canRead = false, shellLive = false, canReadUsage = false, queuedMessages = emptyList(), queueHeld = false, runResume = null, forkPoint = null, canSteer = false, canStop = false, busy = false, error = message, threadActionsConfigured = false, settlementUndo = null, activeRoute = null, sideChatsSupported = false, threadWorkspaceMovesSupported = false, threadHandoffSupported = false, commandOutputStreamingSupported = false, threadFindSupported = false, pastedSecretFilesSupported = false, hostPressure = null, issuesSupported = false, issueLinkedThreadsSupported = false, canManageProviders = false, usageAccessAnswers = null, threadGroupsSupported = false, threadGroupsEnabled = false, threads = shownShellThreads(rawShellThreads, false)) }
        pending.values.forEach { it.completeExceptionally(IllegalStateException(message)) }; pending.clear()
        streams.clear(); heartbeat?.cancel(); stopReplyWatch(); socket?.cancel(); socket = null
        pullRequestSessionLost()
    }
    private fun stopReplyWatch() { replyWatch?.cancel(); replyWatch = null; awaitingReply = false }
    private fun resetRoute() { maintenance.value = null; maintenanceSession = null; endDiscovery(); cloneSubscription = null; addProjectSource = null; tunnelConfig = PreviewTunnelConfig(); activeBase = null; liveShellOrigin = null; pendingRouteHints = null; directEndpoints = null; initialHintSent = false; endpointsProvisional = false; configSubscription = null
        firstConfig?.completeExceptionally(IllegalStateException("Connection was cancelled")); firstConfig = null; configPublished = false; earlyConfigEvents.clear(); configProviders = emptyList(); commandCatalogs.clear(); providerSnapshotsOnDemand = false; scratchRoot = null; settingsProviderInstances = null; linkStateJob?.cancel(); linkStateJob = null; renewJob?.cancel(); renewJob = null
        // The socket is gone with its streams; the next connection reads the setting again.
        promptSuggestionsEnabled = false; stopPromptSuggestion()
        htmlPreviewThemeSupported = false; stopHtmlPreviewTheme()
        // The lease ends with the connection's session (its TTL); the next connection reports afresh.
        activityJob?.cancel(); activityJob = null; activityEpoch = -1L; activityRejected = false; activityLeased = false }
    override suspend fun disconnect() = disconnectNow()
    /** [reason] replaces any stale error when the disconnect was not requested by the user. */
    private fun disconnectNow(reason: String? = null) = synchronized(lifecycleLock) {
        // Cache what the stream already applied, not the last frame shown.
        presenter.flush()
        cacheState()
        fileDownloads.forEach { it.cancel() }; fileDownloads.clear()
        attachmentCalls.forEach { it.cancel() }; attachmentCalls.clear()
        generation++; threadGeneration++; shellHttpLoad?.cancel(); shellHttpLoad = null; refreshSignals?.close(); refreshJob?.cancel(); heartbeat?.cancel(); heartbeat = null; stopReplyWatch()
        visits.reset(null); visitTimer?.cancel(); visitTimer = null
        inspector.suspend()
        // A history read in flight belongs to the lost connection; it is dropped when it answers, never replayed.
        historyLoading = false; publishHistory()
        socket?.close(1000, null); socket = null
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Disconnected; pending command outcome may be uncertain")) }
        pending.clear(); streams.clear(); pullRequestSessionLost(); threadSubscription = null; shellReady = false; shellSynced = false; deferredThread = null; threadReady = false; authorized = false; previewAuthorized = false; settingsAuthorized = false
        endShellStream("Disconnected before the thread list refreshed")
        resetRoute()
        resetScreens()
        stopPortForwards()
        undoPlan = null; pendingModelSelections = null; serverPreferences = ModelPreferences(); pendingFavorites.clear()
        threadGroupsEnabled = false
        update { it.copy(connection =ConnectionStatus.Disconnected, threadError = null, canWrite = false, canWriteThreads = false, canWriteSettings = false, canWriteSourceControl = false, canReadFiles = false, addProjectConfig = null, projectClones = emptyMap(), projectClonesLoaded = false, pullRequestsSupported = false, pullRequestChecksSupported = false, modelPreferences = ModelPreferences(), canRead = false, shellLive = false, canReadUsage = false, queuedMessages = emptyList(), queueHeld = false, runResume = null, forkPoint = null, canSteer = false, canStop = false, busy = false, error = reason ?: it.error, threadActionsConfigured = false, settlementUndo = null, activeRoute = null, sideChatsSupported = false, threadWorkspaceMovesSupported = false, threadHandoffSupported = false, commandOutputStreamingSupported = false, threadFindSupported = false, pastedSecretFilesSupported = false, hostPressure = null, issuesSupported = false, issueLinkedThreadsSupported = false, canManageProviders = false, usageAccessAnswers = null, threadGroupsSupported = false, threadGroupsEnabled = false, threads = shownShellThreads(rawShellThreads, false), olderSettled = it.olderSettled?.idle()) }
    }

    private fun usageEnvironment(): SavedEnvironment {
        if (socket == null || state.value.connection != ConnectionStatus.Connected) throw UsageException(UsageFailure.NotConnected, "Connect to view usage.")
        return state.value.environment ?: throw UsageException(UsageFailure.NotConnected, "Connect to view usage.")
    }

    private suspend fun <T> usageRead(block: suspend () -> T): T = try { block() }
    catch (error: CancellationException) { throw error }
    catch (error: UsageException) { throw error }
    catch (_: RequestTimedOut) { throw UsageException(UsageFailure.TimedOut, "Usage request timed out. Try again.") }
    catch (_: Exception) { throw UsageException(UsageFailure.Failed, "This T3 server could not report usage.") }

    override suspend fun usageReport(range: UsageRange, timeZone: String, awaitRefresh: Boolean): UsageReport = usageRead {
        val captured = synchronized(lifecycleLock) {
            val environment = usageEnvironment()
            if (!state.value.canReadUsage) throw UsageException(UsageFailure.NoPermission, "This connection cannot read usage.")
            generation to environment.id
        }
        val today = Instant.ofEpochMilli(usageClockMillis()).atZone(java.time.ZoneId.of(timeZone)).toLocalDate()
        val (since, until) = usageWindow(range, today)
        val key = UsageKey(captured.second, range, timeZone, until)
        synchronized(lifecycleLock) {
            check(captured.first == generation)
            if (!awaitRefresh) usageCache[key]?.takeIf { usageClockMillis() - it.at in 0 until 60_000 }?.let { return@usageRead it.report }
        }
        val reply = rpc("server.getUsageSummary", buildJsonObject {
            put("sinceDay", since); put("untilDay", until); put("timeZone", timeZone)
            if (awaitRefresh) put("awaitRefresh", true) else put("provisional", true)
        }, captured.first, timeoutMillis = if (awaitRefresh) 120_000 else requestTimeoutMillis).jsonObject
        val report = usageSummary(reply, captured.second, range)
        synchronized(lifecycleLock) {
            check(captured.first == generation && captured.second == state.value.environment?.id)
            // A slower provisional request must not replace a fresh result that arrived first.
            if (!report.refreshing || usageCache[key]?.report?.refreshing != false) usageCache[key] = CachedUsage(report, usageClockMillis())
        }
        report
    }

    override fun peekProviderCommandCatalog(instanceId: String, cwd: String): ProviderCommandCatalog? {
        synchronized(lifecycleLock) {
            val provider = connectedCatalogProvider(instanceId) ?: return null
            return if (!providerSnapshotsOnDemand) providerLevelCommandCatalog(provider, cwd)
            else commandCatalogs.peek(instanceId, cwd, commandCatalogBasis(provider))
        }
    }

    override fun providerCommandCatalogRevision(instanceId: String, cwd: String): String? {
        synchronized(lifecycleLock) {
            val provider = connectedCatalogProvider(instanceId) ?: return null
            return "$generation:${commandCatalogBasis(provider).hashCode()}"
        }
    }

    /** The live connection's config provider [instanceId], or null when not connected or unknown. Call under [lifecycleLock]. */
    private fun connectedCatalogProvider(instanceId: String): JsonObject? {
        if (socket == null || state.value.connection != ConnectionStatus.Connected) return null
        return configProviders.firstOrNull { it.string("instanceId") == instanceId }
    }

    /**
     * The composer menu's slash commands and skills for [instanceId] in [cwd] (see [ProviderCommandCatalogs] for the cache
     * rules). The read runs in [scope], so a caller that stops waiting never cancels it for others sharing it. Its reply
     * only feeds the catalog: neither its models nor its provider statuses are applied. A reply that lands after the
     * connection ended answers null; one that lands after the provider's basis changed is not cached and answers the
     * current provider-level lists marked pending, so the caller asks again. While a failed scan may still be retried the
     * answer is marked pending too.
     */
    override suspend fun providerCommandCatalog(instanceId: String, cwd: String, fresh: Boolean): ProviderCommandCatalog? {
        val request = synchronized(lifecycleLock) {
            val provider = connectedCatalogProvider(instanceId) ?: return null
            val fallback = providerLevelCommandCatalog(provider, cwd)
            if (!providerSnapshotsOnDemand) return fallback
            val basis = commandCatalogBasis(provider)
            when (val plan = commandCatalogs.plan(instanceId, cwd, basis, fresh)) {
                is ProviderCommandCatalogs.Plan.Cached -> return plan.catalog
                is ProviderCommandCatalogs.Plan.Hold -> return plan.held.answer(fallback)
                is ProviderCommandCatalogs.Plan.Join -> plan.request
                ProviderCommandCatalogs.Plan.Fetch -> {
                    val epoch = generation
                    val result = CompletableDeferred<ProviderCommandCatalog?>()
                    commandCatalogs.started(instanceId, cwd, basis, result)
                    scope.launch {
                        val snapshot = try {
                            commandCatalogSnapshot(rpc("server.refreshProviders", commandCatalogRequest(instanceId, cwd, fresh), epoch, timeoutMillis = providerCatalogTimeoutMillis), instanceId, cwd)
                        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                        result.complete(synchronized(lifecycleLock) { finishCommandCatalog(instanceId, cwd, epoch, basis, result, snapshot, fallback) })
                    }.invokeOnCompletion {
                        // Cancelled before answering (the client closed): release the key so it is not joined forever.
                        if (!result.isCompleted) synchronized(lifecycleLock) {
                            commandCatalogs.finished(instanceId, cwd, result, null)
                            result.complete(if (epoch == generation) fallback else null)
                        }
                    }
                    result
                }
            }
        }
        return request.await()
    }

    /** Settles a catalog read under [lifecycleLock]: drops it for an ended connection (null) or a changed basis. */
    private fun finishCommandCatalog(
        instanceId: String, cwd: String, epoch: Long, basis: JsonObject, request: CompletableDeferred<ProviderCommandCatalog?>,
        snapshot: CommandCatalogSnapshot?, fallback: ProviderCommandCatalog,
    ): ProviderCommandCatalog? {
        // The cache was cleared with the connection that sent it.
        if (epoch != generation) return null
        val provider = connectedCatalogProvider(instanceId) ?: return null
        if (commandCatalogBasis(provider) != basis) {
            commandCatalogs.drop(instanceId, cwd, request)
            return providerLevelCommandCatalog(provider, cwd).copy(pending = true)
        }
        return commandCatalogs.finished(instanceId, cwd, request, snapshot).answer(fallback)
    }

    private fun ProviderCommandCatalogs.Held.answer(fallback: ProviderCommandCatalog): ProviderCommandCatalog {
        val held = catalog ?: fallback
        return if (held.pending == retry) held else held.copy(pending = retry)
    }

    override suspend fun refreshUsageLimits(automatic: Boolean): Boolean {
        val work = synchronized(lifecycleLock) {
            val environment = usageEnvironment()
            val epoch = generation
            limitsInFlight?.takeIf { it.first == epoch }?.let { return@synchronized it.second }
            if (automatic && limitsFinished[environment.id]?.let { usageClockMillis() - it in 0 until 300_000 } == true) return false
            val result = CompletableDeferred<Boolean>()
            limitsInFlight = epoch to result
            // `limitsOnly` answers with no providers and leaves the result to the config stream, so it needs that stream live.
            val limitsOnly = configSubscription != null
            scope.launch {
                val outcome = runCatching {
                    usageRead {
                        // `limitsOnly` re-reads limits only; the server answers with no providers and the config stream
                        // carries the result. A server that predates it ignores the field and answers with the full list.
                        val reply = rpc("server.refreshProviders", buildJsonObject { if (limitsOnly) put("limitsOnly", true) }, epoch).jsonObject
                        val providers = reply["providers"] as? JsonArray ?: error("Missing providers")
                        require(providers.all { it is JsonObject && it.string("instanceId").isNotBlank() && it.string("driver").isNotBlank() })
                        val instances = providerInstances(reply)
                        synchronized(lifecycleLock) {
                            check(epoch == generation && environment.id == state.value.environment?.id)
                            if (instances.isNotEmpty()) update { it.copy(providers = instances) }
                        }
                        true
                    }
                }
                synchronized(lifecycleLock) {
                    limitsFinished[environment.id] = usageClockMillis()
                    if (limitsInFlight?.second === result) limitsInFlight = null
                }
                outcome.fold(result::complete, result::completeExceptionally)
            }
            result
        }
        return work.await()
    }

    /** Epoch of a live connection whose server serves issues (and linked threads when [linkedThreads]). */
    private fun issueEpoch(linkedThreads: Boolean = false): Long = synchronized(lifecycleLock) {
        val current = state.value
        if (socket == null || current.connection != ConnectionStatus.Connected) throw IssueException(IssueFailure.NotConnected, "Connect to view issues.")
        if (!current.issuesSupported || (linkedThreads && !current.issueLinkedThreadsSupported)) throw IssueException(IssueFailure.NotSupported, "This T3 server does not offer issues.")
        generation
    }

    /**
     * One read-only `issues.*` RPC. Failures become [IssueException] and never change the connection state; a reply that
     * arrives after the connection changed is dropped. Nothing about the request or reply is logged.
     */
    private suspend fun <T> issueRead(tag: String, payload: JsonObject, timeoutMillis: Long = requestTimeoutMillis, linkedThreads: Boolean = false, parse: (JsonObject) -> T?): T {
        val epoch = issueEpoch(linkedThreads)
        val reply = try { rpc(tag, payload, epoch, timeoutMillis = timeoutMillis) }
        catch (error: CancellationException) { throw error }
        catch (error: ServerRejected) { throw issueRejection(error.reason) }
        catch (_: RequestTimedOut) { throw IssueException(IssueFailure.TimedOut, "The issue request timed out. Try again.") }
        catch (_: Exception) {
            if (epoch != generation) throw IssueException(IssueFailure.NotConnected, "Connection changed; reload issues.")
            throw IssueException(IssueFailure.Failed, "This T3 server could not load issues.")
        }
        if (epoch != generation) throw IssueException(IssueFailure.NotConnected, "Connection changed; reload issues.")
        return (reply as? JsonObject)?.let(parse) ?: throw IssueException(IssueFailure.Failed, "This T3 server sent an unreadable issue reply.")
    }

    override suspend fun issuesList(query: IssueQuery, cursors: Map<String, String>?, limit: Int, refresh: Boolean): IssueListPage =
        issueRead("issues.list", issueListInput(query, cursors, limit, refresh), issueReadTimeoutMillis, parse = ::parseIssueListPage)
    override suspend fun issueDetail(ref: IssueRef): IssueDetail =
        issueRead("issues.detail", issueRefPayload(ref), issueReadTimeoutMillis, parse = ::parseIssueDetail)
    /**
     * `issues.detail` with `refresh: true`. A server that predates the flag could refuse the payload (an untyped failure); that
     * read, and only that read, is asked once more without it. Typed failures (not found, unavailable, rate limited) are final.
     */
    override suspend fun issueDetailRefreshed(ref: IssueRef): IssueDetail =
        try { issueRead("issues.detail", issueRefPayload(ref, refresh = true), issueReadTimeoutMillis, parse = ::parseIssueDetail) }
        catch (e: IssueException) { if (e.failure == IssueFailure.Failed) issueDetail(ref) else throw e }
    override suspend fun issueComments(ref: IssueRef, cursor: String): IssueCommentsPage {
        if (cursor.isBlank()) throw IssueException(IssueFailure.Failed, "No older comments to load.")
        return issueRead("issues.comments", issueRefPayload(ref, cursor), parse = ::parseIssueCommentsPage)
    }
    override suspend fun issueLinkedThreads(key: IssueKey): List<IssueLinkedThread> =
        issueRead("issues.linkedThreads", issueKeyPayload(key), linkedThreads = true, parse = ::parseIssueLinkedThreads)

    /**
     * `thread.issue.link`, like [performThreadAction]: a fresh commandId, sent once. A key the row already shows is refused
     * locally. A definite rejection keeps the session; an uncertain outcome fails it and the shell row reconciles later.
     */
    override suspend fun linkIssue(target: ThreadTarget, link: ThreadIssueLink) = issueLinkCommand(target, "issue link") { row ->
        check(row.issues.none { it.key.identity == link.key.identity }) { "Already linked" }
        threadCommand("thread.issue.link", target.threadId, issueLinkFields(link))
    }
    /** `thread.issue.unlink`; a key the row does not show is refused locally. Same rules as [linkIssue]. */
    override suspend fun unlinkIssue(target: ThreadTarget, key: IssueKey) = issueLinkCommand(target, "issue unlink") { row ->
        check(row.issues.any { it.key.identity == key.identity }) { "Not linked" }
        threadCommand("thread.issue.unlink", target.threadId, issueUnlinkFields(key))
    }
    private suspend fun issueLinkCommand(target: ThreadTarget, subject: String, build: (ThreadSummary) -> JsonObject): Unit = mutating {
        val requestedEpoch = synchronized(lifecycleLock) { requireThreadWrite(); generation }
        threadActionMutex.withLock {
            val (epoch, payload) = synchronized(lifecycleLock) {
                check(generation == requestedEpoch) { "Connection changed; action cancelled" }
                requireThreadWrite()
                if (!state.value.issuesSupported) throw IssueException(IssueFailure.NotSupported, "This T3 server does not offer issues.")
                check(state.value.environment?.id == target.environmentId) { "Machine changed; reopen the action" }
                val row = state.value.threads.firstOrNull { it.id == target.threadId && it.deletedAt == null && !it.archived && it.archivedAt == null } ?: error("Thread is unavailable")
                generation to build(row)
            }
            mutation(epoch, subject) { requireReceipt(rpc("orchestration.dispatchCommand", payload, epoch)) }
        }
    }
    override suspend fun selectThread(threadId: String) {
        val token = selectionToken()
        seedFromDisk(threadId)
        synchronized(lifecycleLock) { if (!superseded(token)) selectThreadNow(threadId) }
    }
    override suspend fun selectThreadIn(environmentId: String, threadId: String): Boolean {
        val token = selectionToken()
        seedFromDisk(threadId, environmentId)
        val (epoch, snapshots) = synchronized(lifecycleLock) {
            if (superseded(token)) return false
            // Checked under the lock that every environment switch takes, so the environment cannot change before the selection.
            val current = state.value
            // Only against the live, synchronized shell: retained or cached rows may list a thread deleted meanwhile.
            if (current.environment?.id != environmentId || current.connection != ConnectionStatus.Connected || !current.shellLive) return false
            if (current.threads.any { it.id == threadId }) { selectThreadNow(threadId); return true }
            // A slim shell leaves older settled threads and idle subagents out: the server confirms them with their family.
            if (!slimShell || socket == null) return false
            generation to shellSnapshots
        }
        val reply = try { expandShellReply(rpc("orchestration.getThreadFamily", threadFamilyInput(threadId), epoch).jsonObject) }
            catch (error: CancellationException) { throw error } catch (_: Exception) { return false }
        synchronized(lifecycleLock) {
            val current = state.value
            if (epoch != generation || current.environment?.id != environmentId || current.connection != ConnectionStatus.Connected) return false
            if (superseded(token)) return false
            if (snapshots == shellSnapshots) applyThreadFamily(threadId, reply)
            if (state.value.threads.none { it.id == threadId }) return false
            selectThreadNow(threadId)
            return true
        }
    }
    /**
     * Selects [threadId] on its saved copy (memory or disk) while [environmentId] is current and its shell is not live yet, so
     * a notification tap reads it before the connection is up (T3 #71163, MIT). False, with nothing changed, without a copy or
     * once the shell is live ([selectThreadIn] decides then). Nothing is sent and every write stays disabled: like any
     * selection made before the `synchronized` marker, it is subscribed there if the thread still exists, else cleared.
     * Unlike those it is never subscribed unconfirmed: [savedThreadOpen] follows it.
     */
    suspend fun showSavedThread(environmentId: String, threadId: String): Boolean {
        val token = selectionToken()
        seedFromDisk(threadId, environmentId)
        synchronized(lifecycleLock) {
            val current = state.value
            if (superseded(token) || current.environment?.id != environmentId || shellReady || current.shellLive) return false
            if (threadProjections[environmentId to threadId] == null) return false
            selectThreadNow(threadId, savedCopy = true)
            return true
        }
    }
    private val savedOpen = MutableStateFlow<SavedThreadOpen?>(null)
    /** What became of the copy [showSavedThread] opened; null once another selection replaced it. A thread already open is not tracked. */
    val savedThreadOpen: StateFlow<SavedThreadOpen?> = savedOpen.asStateFlow()
    /** [threadId] is open on a saved copy the live shell has not confirmed. Caller holds [lifecycleLock]. */
    private fun unconfirmedCopy(threadId: String) = savedOpen.value.let {
        it != null && it.status == SavedThreadStatus.Waiting && it.threadId == threadId && it.environmentId == state.value.environment?.id
    }
    /** The live server does not have the selected [threadId]: closes it, and a saved copy of it goes too. Caller holds [lifecycleLock]. */
    private fun selectedThreadGone(threadId: String) {
        val copy = savedOpen.value?.takeIf { unconfirmedCopy(threadId) }
        clearThreadSelection()
        if (copy == null) return
        forgetDeletedThreads(copy.environmentId, setOf(threadId))
        savedOpen.value = SavedThreadOpen(copy.environmentId, threadId, SavedThreadStatus.Gone)
    }
    /** Closes the copy [showSavedThread] opened, while its machine is still not connected. */
    fun closeSavedThread(environmentId: String, threadId: String) = synchronized(lifecycleLock) {
        val current = state.value
        if (current.environment?.id == environmentId && current.selectedThreadId == threadId && current.connection != ConnectionStatus.Connected) clearThreadSelection()
    }
    /**
     * Streams [threadId] read-only beside the selected thread (see [InspectorStream]). Needs a live, synchronized shell
     * listing [threadId] as a side thread of the selected one (its side chat, or the child thread of one of its
     * subagents). Opening the one already streaming is a no-op; any other open replaces it.
     */
    override suspend fun openInspector(threadId: String) {
        synchronized(lifecycleLock) {
            val current = state.value
            check(socket != null && current.connection == ConnectionStatus.Connected && current.shellLive) { "Connect to open this thread" }
            val parent = current.selectedThreadId ?: error("Open a thread first")
            val child = current.threads.firstOrNull { it.id == threadId && it.id != parent } ?: error("This thread is not available")
            val kind = child.sideThreadKind() ?: error("This thread does not open beside its parent")
            check(child.parentThreadId == parent || current.subagents.any { it.childThreadId == threadId }) { "This thread does not belong to the open thread" }
            if (!inspector.isLive(threadId)) inspector.open(threadId, kind)
        }
    }
    override fun closeInspector() = synchronized(lifecycleLock) { inspector.close() }
    /**
     * Shows [threadId] and subscribes it once the current connection's shell is synchronized: a row shown from the cache
     * (or retained) may name a thread deleted meanwhile, whose subscription the server would reject, failing the session.
     * Before the marker the selection is remembered with any cached projection, and [shellItem] subscribes it at the
     * marker only while the shell still lists it; otherwise the selection is cleared.
     */
    private fun selectThreadNow(threadId: String, savedCopy: Boolean = false): Unit = synchronized(lifecycleLock) {
        // Before the selection publishes, so nobody takes a saved copy for a confirmed thread.
        if (state.value.selectedThreadId != threadId) savedOpen.value =
            state.value.environment?.id?.takeIf { savedCopy }?.let { SavedThreadOpen(it, threadId, SavedThreadStatus.Waiting) }
        // The open thread is cached (and a reselect repainted) with every item its stream applied, not the last frame.
        presenter.flush()
        val left = state.value.selectedThreadId?.takeIf { it != threadId }
        if (state.value.selectedThreadId != threadId) { fileDownloads.forEach { it.cancel() }; fileDownloads.clear(); resetScreens(interrupt = true); inspector.close(); resetHistory() }
        // The thread being left is written to disk now rather than after its quiet period, as its bounded window
        // ([resetHistory] has just put expanded history back to it).
        left?.let { id -> state.value.environment?.id?.let { threadDiskCache?.flush(it, id) } }
        if (state.value.connection != ConnectionStatus.Connected) {
            val cached = state.value.environment?.id?.let { threadProjections[it to threadId] }
            threadReady = false
            if (cached != null) { applyCachedThread(cached, threadId); return@synchronized }
            // While the connection comes up, the connect subscribes the selection (see above); offline, there is nothing to show.
            check(state.value.connection == ConnectionStatus.Connecting || state.value.connection == ConnectionStatus.Reconnecting) { "Connect to load this thread" }
            if (state.value.selectedThreadId != threadId) { clearProjection(); showEmptySelection(threadId) }
            return@synchronized
        }
        if (state.value.selectedThreadId == threadId && (threadSubscription != null || deferredThread == threadId)) {
            // Opened again after its family could not be read.
            if (slimShell && shellReady) readThreadFamily(threadId)
            return@synchronized
        }
        if (state.value.error == THREAD_TOO_LARGE) update { it.copy(error = null) }
        if (state.value.threadError != null) {
            val retry = state.value.selectedThreadId == threadId
            update { it.copy(threadError = null) }
            // A retry of a thread the shell no longer lists closes it, or first asks a slim shell's server for it.
            if (retry && shellReady && state.value.threads.none { it.id == threadId }) { settleSelection(threadId); return@synchronized }
        }
        threadSubscription?.let { streams.remove(it); send(EffectRpc.signal("Interrupt", it)) }
        threadSubscription = null
        syncPromptSuggestion()
        syncHtmlPreviewTheme()
        threadReady = false
        val selection = ++threadGeneration
        visits.reset(threadId); visitTimer?.cancel()
        // A new subscription (switch or reconnect) starts again from its snapshot, without older rows.
        resetHistory()
        clearProjection()
        val cached = state.value.environment?.id?.let { threadProjections[it to threadId] }
        if (cached != null) applyCachedThread(cached, threadId)
        else if (state.value.selectedThreadId == threadId) update { it.copy(canWrite = false, canRead = false) }
        else showEmptySelection(threadId)
        val epoch = generation
        refreshSignals?.close(); refreshJob?.cancel()
        if (!shellReady) { deferredThread = threadId; return@synchronized }
        deferredThread = null
        if (unconfirmedCopy(threadId)) savedOpen.value = savedOpen.value?.let { SavedThreadOpen(it.environmentId, threadId, SavedThreadStatus.Confirmed) }
        // A slim shell leaves out idle subagents and side threads the open thread may show (Agents sheet, grouping).
        if (slimShell) readThreadFamily(threadId)
        val signals = Channel<Unit>(Channel.CONFLATED)
        val live = ThreadLiveApply()
        var revision = 0L
        var appliedRevision = 0L
        var synchronizedSeen = false
        refreshSignals = signals
        // Rows that failed to derive are read again, as an item that does not apply is (the Refetch outcome below).
        refetchSelected = { failedEpoch, failedSelection ->
            if (failedEpoch == epoch && failedSelection == selection) { revision++; projectionRevision++; threadReady = false; writable(); signals.trySend(Unit) }
        }
        refreshJob = scope.launch {
            var lastFetchAt = Long.MIN_VALUE / 2
            for (signal in signals) {
                // A burst of events refetches at most once per interval; events during the wait conflate into this fetch,
                // and any event after the revision is read below signals again, so the final state is always fetched.
                val wait = lastFetchAt + threadRefreshIntervalMillis - System.nanoTime() / 1_000_000
                if (wait > 0) { delay(wait); signals.tryReceive() }
                lastFetchAt = System.nanoTime() / 1_000_000
                val startedRevision = synchronized(lifecycleLock) { live.beginFetch(); revision }
                try {
                    val window = boundedWindow(threadId, epoch)
                    synchronized(lifecycleLock) {
                        if (epoch == generation && selection == threadGeneration && state.value.selectedThreadId == threadId) {
                            // Items that arrived during the read and that the window predates are replayed onto it.
                            val replayed = live.window(window.projection, window.sequence, window.latestLocalTurnOrdinal, window.hasMore || window.cursor != null)
                            // A 304 hands back the window already shown: nothing changed since, so it is not presented again.
                            if (replayed.projection !== historyWindow || historyResetPending) applyWindow(replayed.projection, window.cursor, window.hasMore)
                            appliedRevision = if (replayed.state == ThreadLiveApply.WindowState.Current) revision else startedRevision
                            // A replay that did not fit needs another read; no further item may come to ask for it.
                            if (replayed.state == ThreadLiveApply.WindowState.Diverged) { revision++; signals.trySend(Unit) }
                            threadReady = synchronizedSeen && appliedRevision == revision; writable()
                        } else live.abandonFetch()
                    }
                } catch (error: CancellationException) { synchronized(lifecycleLock) { live.abandonFetch() }; throw error }
                catch (_: FrameTooLarge) { synchronized(lifecycleLock) { live.abandonFetch(); if (epoch == generation && selection == threadGeneration) threadTooLarge() }; break }
                catch (error: Exception) {
                    synchronized(lifecycleLock) {
                        live.abandonFetch()
                        if (epoch == generation && selection == threadGeneration) when {
                            // The server's own answer about this thread. A lost reply, a refused sign-in and a status without a
                            // T3 error (a proxy, a rate limit) concern the connection, which recovers by reconnecting.
                            error is ServerRejected -> threadFailed(error.error)
                            error is HttpFailure && error.status != 401 && error.status != 403 && error.body?.string("_tag").orEmpty().isNotEmpty() -> threadFailed(error.body)
                            else -> fail(epoch, "Thread refresh failed; reconnect before writing")
                        }
                    }
                    break
                }
            }
        }
        // The bounded snapshot opt-in sends the latest window with its history cursor instead of the whole transcript.
        // `acceptTextDeltas` (T3 #48441) streams text growth as `text-delta` items; servers that do not know it ignore it.
        // A thread whose deltas keep failing to apply gets full events instead ([fullEventThreads]).
        // The payload opt-ins (protocol/THREAD_PAYLOAD.md) shrink the snapshot and dedupe bodies the client already holds;
        // [ThreadWire] undoes them, and servers that do not know a flag ignore it and send the full shape.
        val textDeltas = threadId !in fullEventThreads
        threadSubscription = subscribe("orchestration.subscribeThread", buildJsonObject {
            put("threadId", threadId); put("requestCompletionMarker", true); put("acceptBoundedSnapshot", true); put("acceptTextDeltas", textDeltas)
            THREAD_PAYLOAD_OPT_INS.forEach { put(it, true) }
        }) { raw ->
            // A malformed id table, or a deduped body whose record is missing, fails the stream item like any undecodable
            // frame: the refetch repairs the thread (and reads without `dedupeBodies` if it has to).
            val item = if (raw.string("kind") != "snapshot") raw else runCatching { ThreadWire.decodeSnapshot(raw) }
                .getOrNull()?.takeUnless { snapshot -> (snapshot["projection"] as? JsonObject)?.let(ThreadWire::hasUnrestoredItems) == true }
                ?: JsonObject(mapOf("kind" to JsonPrimitive("undecodable")))
            if (generation == epoch && selection == threadGeneration && state.value.selectedThreadId == threadId) {
                // A deleted thread's persisted window goes with it (the refetch then reports the thread gone).
                if (item.string("kind") == "event" && (item["event"] as? JsonObject)?.string("type") == "thread.deleted") {
                    state.value.environment?.id?.let { environmentId -> threadDiskCache?.let { cache -> scope.launch { cache.delete(environmentId, threadId) } } }
                }
                when (item.string("kind")) {
                    "snapshot" -> { live.snapshot(item); applyWindow(item.obj("projection"), item.cursor("historyCursor"), item.flagTrue("hasMoreHistory")); appliedRevision = revision }
                    "synchronized" -> { synchronizedSeen = true; threadReady = appliedRevision == revision; writable() }
                    // Events and text deltas apply locally (see [ThreadLiveApply]); what cannot falls back to the throttled refetch.
                    else -> when (val outcome = live.receive(item, projection, historyWindow.takeIf { heldHistory.expanded }, heldHistory.hasMore || heldHistory.cursor != null)) {
                        ThreadLiveApply.Outcome.Skip -> Unit
                        is ThreadLiveApply.Outcome.Applied -> {
                            if (synchronizedSeen) observeHostTime(if (item.string("kind") == "event") (item["event"] as? JsonObject)?.get("occurredAt") else item["occurredAt"])
                            if (heldHistory.expanded) historyWindow = outcome.window
                            applyStreamed(outcome.projection, item)
                            if (!heldHistory.expanded) historyWindow = projection
                            writable()
                        }
                        ThreadLiveApply.Outcome.Refetch -> {
                            revision++; projectionRevision++; threadReady = false; writable(); signals.trySend(Unit)
                            if (textDeltas && live.textDeltaResyncs >= MAX_TEXT_DELTA_RESYNCS) fallBackToFullEvents(threadId, epoch, selection)
                        }
                    }
                }
            }
        }
        syncPromptSuggestion()
        syncHtmlPreviewTheme()
    }
    /**
     * Resubscribes [threadId] without text deltas once they failed to apply [MAX_TEXT_DELTA_RESYNCS] times (T3 dd264fcb);
     * outside the stream's own callback, and only while the same selection of the same connection is shown.
     * Caller holds [lifecycleLock].
     */
    private fun fallBackToFullEvents(threadId: String, epoch: Long, selection: Long) {
        if (!fullEventThreads.add(threadId)) return
        scope.launch {
            synchronized(lifecycleLock) {
                if (epoch != generation || selection != threadGeneration || state.value.selectedThreadId != threadId) return@launch
                threadSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
                threadSubscription = null
                selectThreadNow(threadId)
            }
        }
    }
    private fun showEmptySelection(threadId: String?) { update { projectionLive = false; it.copy(threadError = null, selectedThreadId = threadId, runResume = null, forkPoint = null, messages = emptyList(), requests = emptyList(), unansweredRequestIds = emptySet(), activities = emptyList(), runs = emptyList(), attempts = emptyList(), subagents = emptyList(), backgroundWork = emptyList(), queuedMessages = emptyList(), queueHeld = false, canSteer = false, canStop = false, activeRunId = null, canWrite = false, selectedRuntimeMode = null, selectedModel = null, selectedModelOptions = emptyMap(), selectedProviderLocked = false, checkpoints = emptyList(), threadPullRequests = emptyList(), selectedThreadHandoff = null) }; publishHistory() }
    /** Drops the selection of a thread the synchronized shell no longer lists, without touching the connection. Caller holds [lifecycleLock]. */
    private fun clearThreadSelection() {
        savedOpen.value = null
        threadSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        threadSubscription = null; deferredThread = null; threadReady = false; threadGeneration++
        stopPromptSuggestion()
        stopHtmlPreviewTheme()
        inspector.close()
        refreshSignals?.close(); refreshJob?.cancel(); visits.reset(null); visitTimer?.cancel(); visitTimer = null
        clearProjection()
        resetScreens(interrupt = true)
        resetHistory()
        showEmptySelection(null)
        publishHistory()
        writable()
    }
    /**
     * The latest bounded window of a thread with its history cursor; [cursor] is null when the server reported none.
     * [sequence] is the stream sequence it reflects (`snapshotSequence`), null when the read reported none.
     */
    private class BoundedWindow(val projection: JsonObject, val cursor: String?, val hasMore: Boolean, val sequence: Long? = null, val latestLocalTurnOrdinal: Long? = null)
    /**
     * Reads the selected thread's latest window: `GET /api/orchestration/threads/{id}/bounded` (which also reports the
     * history cursor), or the `orchestration.getThreadProjection` RPC when that route answers a 404 without a typed body.
     * After two consecutive such 404s the RPC stays in use for the connection and older history is hidden; an RPC answer
     * too large to read clears that, so the next refetch tries the route again. A read; never replayed.
     */
    private suspend fun boundedWindow(threadId: String, epoch: Long): BoundedWindow {
        val route = synchronized(lifecycleLock) {
            if (epoch != generation || historyUnsupportedEpoch == epoch) null
            else (state.value.environment ?: error("Disconnected")) to (activeBase ?: error("Disconnected"))
        }
        if (route != null) {
            val (environment, base) = route
            val key = environment.id to threadId
            try {
                val window = boundedRead(environment, boundedUrl(base, threadId, dedupe = true), key, boundedEtags.get(key))
                    // A body the decode could not restore: read once more with every body inline, and keep it out of the cache.
                    ?: boundedRead(environment, boundedUrl(base, threadId, dedupe = false), key = null, cached = null)
                    ?: error("Thread refresh returned an unrestorable body")
                synchronized(lifecycleLock) { routeAnswered(epoch) }
                return window
            } catch (error: HttpFailure) {
                if (error.status != 404 || error.body?.get("_tag") != null) throw error
                synchronized(lifecycleLock) { routeMissing(epoch) }
            }
        }
        try {
            return BoundedWindow(rpc("orchestration.getThreadProjection", buildJsonObject { put("threadId", threadId) }, epoch).jsonObject, null, false)
        } catch (error: FrameTooLarge) {
            // The full transcript does not fit; the bounded route is the only way to open this thread, so try it again.
            synchronized(lifecycleLock) { if (epoch == generation) { historyRouteMisses = 0; if (historyUnsupportedEpoch == epoch) { historyUnsupportedEpoch = -1L; publishHistory() } } }
            throw error
        }
    }
    /** The `/bounded` route with the payload opt-ins; [dedupe] false leaves out `dedupeBodies`. */
    private fun boundedUrl(base: HttpUrl, threadId: String, dedupe: Boolean): HttpUrl =
        base.resolve("/api/orchestration/threads/")!!.newBuilder().addPathSegment(threadId).addPathSegment("bounded")
            .apply { BOUNDED_PAYLOAD_QUERY.forEach { if (dedupe || it != "dedupeBodies") addQueryParameter(it, "1") } }.build()
    /**
     * One `/bounded` read. With [cached], it sends `If-None-Match`; a 304 reuses the cached window (the ETag hashes the
     * whole response, so an equal tag means an equal window). The answer goes into the cache under [key] when it has
     * an ETag; a null [key] caches nothing. Returns null when a deduped body could not be restored.
     */
    private suspend fun boundedRead(environment: SavedEnvironment, url: HttpUrl, key: Pair<String, String>?, cached: BoundedEtagCache.Entry<BoundedWindow>?): BoundedWindow? {
        var etag: String? = null
        val headers = if (cached == null) ORCHESTRATION_HEADERS else ORCHESTRATION_HEADERS + ("If-None-Match" to cached.etag)
        val body = try {
            authorizedFetch(environment, "GET", url, requestTimeoutMillis, headers = headers) { etag = it.header("ETag") }
        } catch (error: HttpFailure) {
            // Without If-None-Match a 304 is a server fault, and fails like any other status.
            if (error.status != 304 || cached == null) throw error
            boundedEtags.notModified()
            return cached.value
        }
        val decoded = ThreadWire.decodeSnapshot(body)
        val projection = decoded["projection"] as? JsonObject ?: error("Thread refresh returned no projection")
        if (ThreadWire.hasUnrestoredItems(projection)) { key?.let(boundedEtags::remove); return null }
        val window = BoundedWindow(projection, decoded.cursor("historyCursor"), decoded.flagTrue("hasMoreHistory"), decoded.longField("snapshotSequence"), decoded.longField("latestLocalTurnOrdinal"))
        if (key != null) etag?.let { boundedEtags.put(key, it, window) } ?: boundedEtags.remove(key)
        return window
    }
    /** A thread route answered: earlier untyped 404s were transient. Caller holds [lifecycleLock]. */
    private fun routeAnswered(epoch: Long) {
        if (epoch == generation && historyMissEpoch == epoch) historyRouteMisses = 0
    }
    /**
     * A thread route answered 404 without a typed body. The second in a row on this connection marks the routes missing
     * (an older server). Returns whether they now count as missing. Caller holds [lifecycleLock].
     */
    private fun routeMissing(epoch: Long): Boolean {
        if (epoch != generation) return false
        if (historyMissEpoch != epoch) { historyMissEpoch = epoch; historyRouteMisses = 0 }
        if (++historyRouteMisses >= 2 && historyUnsupportedEpoch != epoch) { historyUnsupportedEpoch = epoch; publishHistory() }
        return historyUnsupportedEpoch == epoch
    }
    /**
     * Shows a fresh bounded [window] of the selected thread, keeping held older rows that still connect to it (see
     * [ThreadHistoryMerge.reconcileWindow]). Caller holds [lifecycleLock].
     */
    private fun applyWindow(window: JsonObject, cursor: String?, hasMore: Boolean) {
        historyWindow = window
        val reset = historyResetPending
        val held = if (reset) HeldHistory.EMPTY else heldHistory
        val (value, reconciled) = ThreadHistoryMerge.reconcileWindow(window, held, cursor, hasMore)
        val top = ThreadHistoryMerge.topKey(if (reconciled.expanded) reconciled.olderRows else ThreadHistoryMerge.visibleRows(value))
        // Same top: the held cursor (and a load reading it) stays; the window's new cursor string names the same place.
        val sameTop = !reset && top != null && top == historyTopKey && heldHistory.cursor != null && (reconciled.expanded || hasMore)
        val next = if (sameTop && !reconciled.expanded) reconciled.copy(cursor = heldHistory.cursor, hasMore = heldHistory.hasMore) else reconciled
        if (!sameTop && (next.cursor != heldHistory.cursor || top != historyTopKey)) {
            // A load of the top this window replaced is dropped when it answers; it no longer counts as loading.
            historyLoading = false
            historyCursorKey++
        }
        historyResetPending = false
        heldHistory = next; historyTopKey = top
        applyProjection(value)
        publishHistory()
    }
    /** A page merged: a new history top. Caller holds [lifecycleLock]. */
    private fun setHeldHistory(next: HeldHistory) {
        historyCursorKey++
        heldHistory = next; historyTopKey = ThreadHistoryMerge.topKey(next.olderRows)
    }
    /**
     * Drops the selected thread's older rows and paging state, so the next window starts from its snapshot. A thread
     * that held older rows is cached again as its bounded window only: expanded history never outlives the selection.
     * Caller holds [lifecycleLock].
     */
    private fun resetHistory() {
        val current = state.value
        val window = historyWindow
        val environmentId = current.environment?.id
        val threadId = current.selectedThreadId
        if (heldHistory.expanded && window != null && environmentId != null && threadId != null) {
            threadProjections.put(environmentId to threadId, CachedThread(window, threadPresentation(window)))
        }
        if (heldHistory.cursor != null) historyCursorKey++
        heldHistory = HeldHistory.EMPTY; historyTopKey = null; historyWindow = null; historyLoading = false; historyError = null; historyResetPending = false
    }
    /** Publishes [ClientState.threadHistory] for the selected thread. Caller holds [lifecycleLock]. */
    private fun publishHistory() {
        val history = ThreadHistoryState(
            threadId = state.value.selectedThreadId,
            hasMore = heldHistory.hasMore && heldHistory.cursor != null,
            load = when { historyLoading -> HistoryLoadState.Loading; historyError != null -> HistoryLoadState.Error; else -> HistoryLoadState.Idle },
            message = historyError.takeUnless { historyLoading },
            supported = historyUnsupportedEpoch != generation,
            cursorKey = historyCursorKey,
        )
        if (state.value.threadHistory != history) update { it.copy(threadHistory = history) }
    }
    /** What a [loadEarlierHistory] captured before its first read. */
    private class HistoryRead(val epoch: Long, val selection: Long, val threadId: String, val environment: SavedEnvironment, val base: HttpUrl)
    /** The load still owns the selected thread's history top: same connection, same selection, and [cursor] still held. */
    private fun historyCurrent(read: HistoryRead, cursor: String): Boolean =
        read.epoch == generation && read.selection == threadGeneration && state.value.selectedThreadId == read.threadId && heldHistory.cursor == cursor
    /**
     * Pages older history of the selected thread from the server (`GET …/history?cursor=`) and merges it in (T3
     * `loadEarlier`): page after page within the [HistoryContinuation] budget, until the server reports no earlier user
     * prompt (`hasEarlierUserMessage`) or, from older servers, the rows hold a turn start. A read, so it runs
     * while connected even when the thread is stale; disconnected it fails at once, and it is never queued or replayed.
     * A page is applied only while the held cursor is still the one it was read for; otherwise it is dropped.
     */
    override suspend fun loadEarlierHistory(): Result<Unit> {
        val read: HistoryRead
        var requestCursor: String
        synchronized(lifecycleLock) {
            val current = state.value
            val threadId = current.selectedThreadId ?: return Result.failure(IllegalStateException("Select a thread"))
            val environment = current.environment
            val base = activeBase
            if (!shellReady || current.connection != ConnectionStatus.Connected || socket == null || environment == null || base == null) {
                historyLoading = false; historyError = HISTORY_RECONNECT; publishHistory()
                return Result.failure(IllegalStateException(HISTORY_RECONNECT))
            }
            val cursor = heldHistory.cursor
            // Unsupported, already loading, or nothing older: nothing to do.
            if (historyUnsupportedEpoch == generation || historyLoading || cursor == null || !heldHistory.hasMore) return Result.success(Unit)
            historyLoading = true; historyError = null; publishHistory()
            read = HistoryRead(generation, threadGeneration, threadId, environment, base)
            requestCursor = cursor
        }
        try {
            var budget = HistoryContinuation.Budget()
            while (true) {
                val (page, pageBytes) = try { historyPage(read, requestCursor) } catch (error: CancellationException) { throw error }
                catch (error: Exception) { return historyFailed(read, requestCursor, error) }
                synchronized(lifecycleLock) { routeAnswered(read.epoch) }
                val nextBudget = HistoryContinuation.next(page, budget, pageBytes)
                if (nextBudget != null && (page.nextCursor == null || page.nextCursor == requestCursor)) return historyFinished(read, requestCursor, HISTORY_NOT_ADVANCED)
                val more = nextBudget != null
                synchronized(lifecycleLock) {
                    if (!historyCurrent(read, requestCursor)) {
                        return if (read.epoch != generation) Result.failure(IllegalStateException(HISTORY_RECONNECT)) else Result.success(Unit)
                    }
                    val merged = ThreadHistoryMerge.mergeOlderPage(projection, page)
                    val subagents = (heldHistory.subagents + page.subagents).distinctBy { it.string("id") }
                    setHeldHistory(HeldHistory(ThreadHistoryMerge.visibleRows(merged), page.nextCursor, page.hasMore, subagents))
                    historyLoading = more; historyError = null
                    if (merged !== projection) applyProjection(merged, read.threadId, authoritative = false)
                    publishHistory()
                }
                if (!more) return Result.success(Unit)
                budget = nextBudget!!
                requestCursor = page.nextCursor ?: return Result.success(Unit)
            }
        } finally {
            // A cancelled load leaves no spinner behind.
            synchronized(lifecycleLock) { if (historyLoading && historyCurrent(read, requestCursor)) { historyLoading = false; publishHistory() } }
        }
    }
    /**
     * One history page with its response length (`Content-Length`, null when the server streamed it). A page whose
     * deduped body could not be restored is read once more without `dedupeBodies`. The cursor goes only into the query;
     * it is never logged.
     */
    private suspend fun historyPage(read: HistoryRead, cursor: String): Pair<HistoryPage, Long?> {
        suspend fun fetch(dedupe: Boolean): Pair<JsonObject, Long?> {
            val url = read.base.resolve("/api/orchestration/threads/")!!.newBuilder().addPathSegment(read.threadId).addPathSegment("history")
                .addQueryParameter("cursor", cursor).apply { HISTORY_PAYLOAD_QUERY.forEach { if (dedupe || it != "dedupeBodies") addQueryParameter(it, "1") } }.build()
            var bytes: Long? = null
            val body = authorizedFetch(read.environment, "GET", url, HISTORY_PAGE_TIMEOUT_MS, headers = ORCHESTRATION_HEADERS) { response ->
                bytes = response.header("Content-Length")?.toLongOrNull()
            }
            return ThreadWire.decodeHistoryPage(body) to bytes
        }
        val (decoded, bytes) = fetch(dedupe = true).let { first -> if (ThreadWire.hasUnrestoredItems(first.first)) fetch(dedupe = false) else first }
        return HistoryPage.parse(decoded) to bytes
    }
    /** Maps a failed page read to a user-facing [ClientState.threadHistory] error; server detail is never shown. */
    private fun historyFailed(read: HistoryRead, cursor: String, error: Exception): Result<Unit> {
        val failure = error as? HttpFailure
        return when {
            failure?.status == 404 && failure.body?.get("_tag") == null -> synchronized(lifecycleLock) {
                // A second untyped 404 in a row means the route is missing (an older server): hide older history for the
                // rest of the connection. A single one may be a proxy while the server restarts; it stays retryable.
                if (!routeMissing(read.epoch)) return historyFinished(read, cursor, HISTORY_FAILED)
                if (historyCurrent(read, cursor)) historyLoading = false
                publishHistory()
                Result.failure(UnsupportedOperationException(HISTORY_FAILED))
            }
            failure?.status == 404 -> historyFinished(read, cursor, HISTORY_THREAD_GONE)
            failure?.status == 400 && failure.body?.string("reason") == "invalid_history_cursor" -> {
                // The next window replaces the held history and its cursor; ask for one now instead of waiting for an event.
                synchronized(lifecycleLock) { if (historyCurrent(read, cursor)) { historyResetPending = true; refreshSignals?.trySend(Unit) } }
                historyFinished(read, cursor, HISTORY_FAILED)
            }
            failure?.status == 401 || failure?.status == 403 -> historyFinished(read, cursor, failure.message ?: HISTORY_FAILED)
            else -> historyFinished(read, cursor, HISTORY_FAILED)
        }
    }
    private fun historyFinished(read: HistoryRead, cursor: String, message: String): Result<Unit> = synchronized(lifecycleLock) {
        if (read.epoch != generation) return Result.failure(IllegalStateException(HISTORY_RECONNECT))
        if (!historyCurrent(read, cursor)) return Result.success(Unit)
        historyLoading = false; historyError = message; publishHistory()
        Result.failure(IllegalStateException(message))
    }
    override fun setThreadViewing(viewing: Boolean) = synchronized(lifecycleLock) { if (viewing && !threadViewing) visits.returned(); threadViewing = viewing; noteThreadVisit(); syncHtmlPreviewTheme() }
    override fun setAppForeground(foreground: Boolean) = synchronized(lifecycleLock) {
        if (appForeground == foreground) return@synchronized
        appForeground = foreground
        // In the background the open thread keeps applying its stream but derives no rows; the newest are derived on return.
        presenter.pause(!foreground)
        scheduleActivityReports()
    }

    /**
     * T3 mobile's activity reporter (`background-activity.ts`) for the armed connection: debounced, a report now, then a
     * renewal every [clientActivityIntervalMillis] while the app is in the foreground; going to the background sends one
     * `visible: false` report that releases a held lease, then stops. Reports are best effort: a timeout or a lost socket is
     * ignored (the next renewal follows, the lease lapses on its TTL), and a rejection stops them for this connection
     * without surfacing anything. Caller holds [lifecycleLock].
     */
    private fun scheduleActivityReports() {
        activityJob?.cancel(); activityJob = null
        val id = clientActivityId ?: return
        if (activityEpoch != generation || activityRejected || (!appForeground && !activityLeased)) return
        val epoch = generation
        activityJob = scope.launch { reportActivity(epoch, id) }
    }
    private suspend fun reportActivity(epoch: Long, clientId: String) {
        delay(CLIENT_ACTIVITY_DEBOUNCE_MS)
        while (true) {
            val (foreground, environmentId) = synchronized(lifecycleLock) {
                if (epoch != generation || activityRejected || state.value.connection != ConnectionStatus.Connected) return
                activityLeased = appForeground
                appForeground to state.value.environment?.id
            }
            // Renewals keep T3's fixed cadence: the next one is due an interval after this one went out, not after it settled.
            val startedAt = System.nanoTime()
            try {
                rpc("server.reportClientActivity", clientActivityPayload(environmentId, clientId, foreground, Instant.now()), epoch,
                    guard = { state.value.connection == ConnectionStatus.Connected }, timeoutMillis = CLIENT_ACTIVITY_TIMEOUT_MS,
                    // Recorded where the reply lands, so a foreground change that cancels this loop cannot lose the rejection.
                    onSettled = { cause -> if (cause is ServerRejected) synchronized(lifecycleLock) { if (epoch == generation) activityRejected = true } })
            } catch (error: CancellationException) { throw error }
            catch (_: ServerRejected) { return }
            catch (_: Exception) { /* Best effort; see scheduleActivityReports. */ }
            if (!foreground) return
            delay((clientActivityIntervalMillis - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)).coerceAtLeast(0))
        }
    }
    /** Records a visit (T3 `thread.visit`) once, fire-and-forget: a failure is dropped, never retried or surfaced. */
    private fun noteThreadVisit() {
        val current = state.value; val threadId = current.selectedThreadId
        val eligible = threadViewing && current.connection == ConnectionStatus.Connected && current.canWrite
        val unseen = current.threads.firstOrNull { it.id == threadId && !it.archived }?.takeIf { it.hasUnseenCompletion() }?.resultCompletedAt
        when (val action = visits.evaluate(threadId, eligible, projectionRevision, System.nanoTime() / 1_000_000, ThreadVisitTracker.watermark(projection), unseen, live = projectionLive)) {
            ThreadVisitTracker.Action.None -> Unit
            is ThreadVisitTracker.Action.Wait -> if (visitTimer?.isActive != true) {
                val epoch = generation
                visitTimer = scope.launch { delay(action.millis); synchronized(lifecycleLock) { visitTimer = null; if (epoch == generation) noteThreadVisit() } }
            }
            is ThreadVisitTracker.Action.Send -> {
                val epoch = generation
                val payload = ThreadVisitTracker.command(threadId!!, projection, action.opened) ?: return
                scope.launch { try { rpc("orchestration.dispatchCommand", payload, epoch) } catch (error: CancellationException) { throw error } catch (_: Exception) {} }
            }
        }
    }
    /**
     * A user refresh must correct stale rows, so it never resumes from the cursor: the cursor is dropped and a full
     * snapshot requested; that snapshot then seeds a fresh cursor. Caller holds [lifecycleLock].
     */
    private fun subscribeFullShell() {
        shellResume.invalidate()
        shellSubscription = subscribeShellStream(null)
        shellReplaying = false
    }
    /**
     * A silent catch-up resumes from the cursor when it still describes the rows (same origin, same lists, recent);
     * otherwise [ShellResume.begin] drops it and this is a full snapshot. Caller holds [lifecycleLock].
     */
    private fun subscribeResumedShell() {
        val environmentId = state.value.environment?.id ?: error("Connect before refreshing threads")
        val afterSequence = shellResume.begin(environmentId, liveShellOrigin, ShellRows(state.value.projects, rawShellThreads), environmentStates.keys.toSet())
        shellSubscription = subscribeShellStream(afterSequence, httpSnapshotFallback = shellHttpFallbackOffEpoch != generation, eventLogId = shellResume.cursor(environmentId)?.eventLogId)
        shellReplaying = afterSequence != null
    }
    private fun endShellStream(message: String) {
        shellSubscription = null; unverifiedShell = null
        shellRefresh?.completeExceptionally(IllegalStateException(message)); shellRefresh = null; shellReplaying = false; shellFullWanted = false
    }
    override suspend fun refreshThreads() = refreshShell(resume = false)
    /**
     * Next page of older settled threads (`orchestration.getOlderSettledThreads`, T3 client-runtime olderSettledThreads.ts)
     * below [projectId]'s frontier on a slim shell. Read-only and memory-only: a failure marks the scope for Retry, and a
     * reply from an earlier connection or snapshot is dropped.
     */
    override suspend fun loadOlderSettledThreads(projectId: String?) {
        val (epoch, snapshots, cursor) = synchronized(lifecycleLock) {
            val current = state.value
            val older = current.olderSettled ?: return
            if (!slimShell || socket == null || current.connection != ConnectionStatus.Connected || !shellReady) return
            if (older.pages[projectId]?.status == OlderSettledStatus.Loading) return
            val cursor = older.frontier(projectId) ?: return
            update { it.copy(olderSettled = it.olderSettled?.withStatus(projectId, OlderSettledStatus.Loading)) }
            Triple(generation, shellSnapshots, cursor)
        }
        fun current() = epoch == generation && snapshots == shellSnapshots
        val reply = try { expandShellReply(rpc("orchestration.getOlderSettledThreads", olderSettledPageInput(cursor, projectId), epoch).jsonObject) }
        catch (error: CancellationException) {
            synchronized(lifecycleLock) { if (current()) update { it.copy(olderSettled = it.olderSettled?.withStatus(projectId, OlderSettledStatus.Ready)) } }
            throw error
        } catch (_: Exception) { null }
        synchronized(lifecycleLock) {
            if (!current()) return
            if (reply == null) { update { it.copy(olderSettled = it.olderSettled?.withStatus(projectId, OlderSettledStatus.Failed)) }; return }
            val rows = reply.objects("threads").map { threadSummary(it) }
            shellExtras.add(rows, reply.replySequence())
            update { it.copy(olderSettled = it.olderSettled?.withPage(projectId, rows), threads = shownShellThreads(rawShellThreads)) }
        }
    }
    /**
     * Re-reads the older counts (`limit: 0`) after a burst of shell changes that can move them (removals, rows that arrive),
     * as T3 `olderSettledAtom` does. Caller holds [lifecycleLock].
     */
    private fun rereadOlderSettledCounts() {
        val older = state.value.olderSettled ?: return
        if (!slimShell || socket == null) return
        val epoch = generation
        val snapshots = shellSnapshots
        olderCountJob?.cancel()
        olderCountJob = scope.launch {
            delay(OLDER_SETTLED_COUNT_REREAD_MS)
            val reply = try { expandShellReply(rpc("orchestration.getOlderSettledThreads", olderSettledCountInput(older.before), epoch).jsonObject) }
                catch (error: CancellationException) { throw error } catch (_: Exception) { return@launch }
            synchronized(lifecycleLock) {
                if (epoch != generation || snapshots != shellSnapshots) return@synchronized
                update { it.copy(olderSettled = it.olderSettled?.let { o -> if (o.before == older.before) o.copy(counts = olderSettledCounts(reply["counts"])) else o }) }
                if (shellSynced) checkpointShell(marker = false)
            }
        }
    }
    /** Selects [threadId] when listed; a slim shell may have left it out, so its family is read first. Caller holds [lifecycleLock]. */
    private fun settleSelection(threadId: String) = when {
        state.value.threads.any { it.id == threadId } -> selectThreadNow(threadId)
        slimShell -> readThreadFamily(threadId, select = true)
        else -> selectedThreadGone(threadId)
    }
    /** Lists the family's rows and marks it read in one update, so nothing sees it complete without them. Caller holds [lifecycleLock]. */
    private fun applyThreadFamily(threadId: String, reply: JsonObject) {
        val rows = reply.objects("threads").map { threadSummary(it) }
        val changed = shellExtras.add(rows, reply.replySequence())
        val known = rows.any { it.id == threadId }
        if (changed || known) update {
            it.copy(threads = if (changed) shownShellThreads(rawShellThreads) else it.threads,
                familiesRead = if (known) it.familiesRead.orEmpty() + threadId else it.familiesRead)
        }
    }
    /**
     * Reads [threadId]'s family on a slim shell (`orchestration.getThreadFamily`: the root, its forks and their subagent
     * trees, in any run state), once per authoritative snapshot, and lists the rows the shell left out. A failed read of the
     * open thread is tried once more after [FAMILY_RETRY_MS]; selecting the thread again asks again. With [select] the
     * selection that waited for it is subscribed when the family lists the thread or the read fails (a transient failure
     * keeps the open thread, but a saved copy nothing confirmed stays unsubscribed with a Retry), settled again after a newer snapshot, and cleared only when the family confirms it is gone.
     * Read-only. Caller holds [lifecycleLock].
     */
    private fun readThreadFamily(threadId: String, select: Boolean = false) {
        if (!slimShell || socket == null) { if (select) clearThreadSelection(); return }
        if (!select && (threadId in familyReads || threadId in state.value.familiesRead.orEmpty())) return
        val epoch = generation
        val snapshots = shellSnapshots
        familyReads[threadId] = (familyReads[threadId] ?: 0) + 1
        // Both are cleared by a newer connection or snapshot, whose own reads these must not touch. Caller holds the lock.
        fun current() = epoch == generation && snapshots == shellSnapshots
        fun finished() { if (current()) familyReads.computeIfPresent(threadId) { _, reads -> (reads - 1).takeIf { it > 0 } } }
        scope.launch {
            val reply = try { expandShellReply(rpc("orchestration.getThreadFamily", threadFamilyInput(threadId), epoch).jsonObject) }
                catch (error: CancellationException) { synchronized(lifecycleLock) { finished() }; throw error } catch (_: Exception) { null }
            synchronized(lifecycleLock) {
                if (epoch != generation) return@synchronized
                finished()
                if (snapshots == shellSnapshots) {
                    if (reply != null) applyThreadFamily(threadId, reply)
                    // A failed [select] reads again below, when it subscribes the thread.
                    else if (!select && state.value.selectedThreadId == threadId && threadId !in state.value.familiesRead.orEmpty() && familyRetries.add(threadId)) scope.launch {
                        delay(FAMILY_RETRY_MS)
                        synchronized(lifecycleLock) { if (current() && state.value.selectedThreadId == threadId) readThreadFamily(threadId) }
                    }
                }
                if (select && state.value.selectedThreadId == threadId && state.value.connection == ConnectionStatus.Connected) when {
                    // Not readable: it only closes when its family confirms it is gone; opening it again is the user's Retry.
                    state.value.threadError != null && !unconfirmedCopy(threadId) -> if (reply != null && snapshots == shellSnapshots && state.value.threads.none { it.id == threadId }) clearThreadSelection()
                    state.value.threads.any { it.id == threadId } -> selectThreadNow(threadId)
                    // A newer snapshot came first: settle the selection against it.
                    snapshots != shellSnapshots -> settleSelection(threadId)
                    // Nothing confirmed this thread yet, so it is not subscribed: its copy stays read-only until Retry asks again.
                    reply == null && unconfirmedCopy(threadId) -> threadUnreadable(null)
                    // A transient failure never closes the open thread; the subscription reports a thread that is gone.
                    reply == null -> selectThreadNow(threadId)
                    // The server's family does not have it (deleted): nothing to open.
                    else -> selectedThreadGone(threadId)
                }
            }
        }
    }
    override suspend fun resyncThreads() = refreshShell(resume = true)
    /**
     * [refreshThreads] (full snapshot, cursor dropped) and [resyncThreads] (resume from the cursor) share one pending
     * refresh: a second call joins the unsynchronized stream already in flight (a refresh, or the connection's first
     * one) rather than stacking a stream, except that a full refresh upgrades a stream that is replaying deltas from a
     * cursor to a full snapshot on the same completion. Whether a stream replays is what it actually sent, not what
     * was asked for: a resync without a usable cursor is already a full snapshot.
     */
    private suspend fun refreshShell(resume: Boolean) {
        val (epoch, done) = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && socket != null) { "Connect before refreshing threads" }
            val pending = shellRefresh
            val done = pending ?: CompletableDeferred()
            // A user pull does not wait for an HTTP shell snapshot (a proxy may hold `/api`): a socket snapshot supersedes it.
            val httpPending = !resume && shellHttpLoad?.isActive == true
            if (httpPending) { shellHttpLoad?.cancel(); shellHttpLoad = null }
            // The first shell snapshot of this connection is still on its way (or not yet asked for).
            val unsynchronized = !httpPending && (pending != null || !shellReady || shellSubscription == null)
            if (unsynchronized && (resume || !shellReplaying)) {
                if (!resume && shellSubscription == null) shellFullWanted = true
                shellRefresh = done
                return@synchronized generation to done
            }
            shellRefresh = done
            // Stop the old stream first: its late frames are dropped, and the new answer is what the rows follow.
            shellSubscription?.let { old -> streams.remove(old); runCatching { send(EffectRpc.signal("Interrupt", old)) } }
            try { if (resume) subscribeResumedShell() else subscribeFullShell() } catch (error: Exception) {
                shellRefresh = null; shellReplaying = false
                fail(generation, "Thread list refresh failed; reconnect to refresh")
                throw error
            }
            generation to done
        }
        val synced = withTimeoutOrNull(requestTimeoutMillis) { done.await() }
        if (synced == null) {
            // A slow snapshot on a healthy link keeps streaming into the list; only report this refresh. The pending
            // refresh stays, so a retry joins it instead of restarting the snapshot. A dead link is dropped so reconnect
            // handling runs, rather than leaving a list that silently stops updating.
            if (linkStale()) fail(epoch, "Thread list refresh timed out; reconnect to refresh")
            throw RequestTimedOut()
        }
    }
    private fun linkStale(): Boolean = System.currentTimeMillis() - maxOf(pongAt, frameAt) > SHELL_REFRESH_STALE_LINK_MS
    private fun writable() { updateWritable(); noteThreadVisit() }
    private fun updateWritable() = update {
        val fresh = shellReady && (it.selectedThreadId == null || threadReady) && it.connection == ConnectionStatus.Connected
        it.copy(canRead = fresh, canWrite = authorized && fresh,
            canWriteThreads = authorized && shellReady && it.connection == ConnectionStatus.Connected,
            canWriteSettings = settingsAuthorized && shellReady && it.connection == ConnectionStatus.Connected,
            shellLive = shellReady && it.connection == ConnectionStatus.Connected)
    }
    /** Memory-only shell cursors; see [ShellResume]. */
    private val shellResume = ShellResume()
    /**
     * Retained rows of the same environment and server build resume from their cursor (`afterSequence`): the
     * server replays the missed deltas, or answers a snapshot when it cannot (and old servers ignore the field).
     * Writes stay disabled until the `synchronized` marker either way.
     */
    private fun subscribeShell(epoch: Long, environmentId: String, origin: ShellOrigin?) = synchronized(lifecycleLock) {
        check(epoch == generation && state.value.environment?.id == environmentId) { "Connection was cancelled" }
        val resumable = shellResume.begin(environmentId, origin, ShellRows(state.value.projects, rawShellThreads), environmentStates.keys.toSet())
        // A pull made while the config was on its way wants the stale rows corrected, not caught up.
        val afterSequence = if (shellFullWanted) { shellResume.invalidate(); null } else resumable
        shellFullWanted = false
        shellSubscription = subscribeShellStream(afterSequence, httpSnapshotFallback = shellHttpFallbackOffEpoch != generation, eventLogId = shellResume.cursor(environmentId)?.eventLogId)
        shellReplaying = afterSequence != null
    }
    /**
     * The snapshot subscription of a connect with no resumable cursor, sent alongside `server.getConfig`; its cursor
     * gets the origin once the config answers ([ShellResume.originKnown]).
     */
    private fun subscribeShellBeforeOrigin(epoch: Long, environmentId: String) = synchronized(lifecycleLock) {
        check(epoch == generation && state.value.environment?.id == environmentId) { "Connection was cancelled" }
        shellResume.beginBeforeOrigin(environmentId, environmentStates.keys.toSet())
        shellSubscription = subscribeShellStream(null)
        shellReplaying = false; shellFullWanted = false
    }
    /**
     * The resume of a connect whose descriptor names the cursor's own origin, sent alongside `server.getConfig`. What it
     * answers is held until the config confirms that origin ([settleUnverifiedShell]).
     */
    private fun subscribeUnverifiedShell(epoch: Long, environmentId: String, origin: ShellOrigin) {
        synchronized(lifecycleLock) {
            subscribeShell(epoch, environmentId, origin)
            unverifiedShell = shellSubscription?.let { UnverifiedShell(it, origin) }
        }
    }
    /**
     * The config named [origin]: what the unverified resume sent is applied in order when it is the one it resumed on.
     * Otherwise (the server was updated in between, or the descriptor came from elsewhere) it is dropped with the cursor and
     * a full snapshot loads. That also replaces a stream that ended meanwhile, unless its last word was `snapshot-required`
     * (T3 ends the stream after it), which loads the shell its own way. Caller holds [lifecycleLock], with the connection already published.
     */
    private fun settleUnverifiedShell(epoch: Long, environmentId: String, origin: ShellOrigin?) {
        val held = unverifiedShell ?: return
        unverifiedShell = null
        if (held.streamId != shellSubscription) return
        if (held.origin == origin && held.usable && (!held.ended || held.snapshotRequired)) { applyShellChunk(held.streamId, held.items); return }
        streams.remove(held.streamId)
        if (!held.ended) runCatching { send(EffectRpc.signal("Interrupt", held.streamId)) }
        shellFullWanted = true
        subscribeShell(epoch, environmentId, origin)
    }
    /** Starts what waits for both a configured connection and a synchronized shell. Caller holds [lifecycleLock]. */
    private fun shellLive() {
        if (!shellReady || state.value.connection != ConnectionStatus.Connected) return
        startDiscovery()
        startProjectClones()
        pullRequestSessionLive()
        pendingRouteHints?.let { pendingRouteHints = null; it() }
    }
    /** Every shell stream starts unsynchronized: its rows become a checkpoint only from its own marker on. */
    private fun subscribeShellStream(afterSequence: Long?, httpSnapshotFallback: Boolean = false, knownProjectIdentities: String? = null, eventLogId: String? = null): String {
        shellSynced = false
        return subscribe("orchestration.subscribeShell", shellSubscribeInput(afterSequence, slimShell, httpSnapshotFallback, knownProjectIdentities, eventLogId)) {}
            .also { shellHttpFallbackStream = it.takeIf { httpSnapshotFallback && afterSequence != null } }
    }
    /**
     * Records the shown rows and cursor as the environment's checkpoint ([shellCacheEntry]) and emits
     * [shellCheckpointed]; [marker] emits even when nothing changed. Caller holds [lifecycleLock] and the current shell
     * subscription is synchronized.
     */
    private fun checkpointShell(marker: Boolean) {
        val current = state.value
        val id = current.environment?.id ?: return
        if (!current.shellLoaded) return
        val rawThreads = rawShellThreads
        val cursor = shellResume.cursor(id)?.takeIf { it.rows.sameAs(ShellRows(current.projects, rawThreads)) }
        val origin = cursor?.origin
        val older = current.olderSettled?.let { CachedOlderSettled(it.before, it.counts) }
        // A slim shell resumes only with its cut. Pages and rows read on demand stay in memory.
        val stored = if (cursor != null && origin != null && (!origin.slim || older != null)) CachedShellCursor(origin.serverVersion, origin.databaseMigration, cursor.sequence, cursor.snapshotAtMillis, cursor.eventLogId, origin.slim) else null
        val previous = shellCheckpoints[id]
        if (!marker && previous != null && previous.projects === current.projects && previous.threads === rawThreads && previous.cursor == stored && previous.olderSettled == older) return
        shellCheckpoints[id] = ShellCheckpoint(current.projects, rawThreads, stored, older)
        checkpoints.tryEmit(id)
    }
    private fun triggerShellSnapshotReload() {
        shellResume.invalidate()
        shellSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        shellReady = false; shellReplaying = false; writable()
        shellSubscription = subscribeShellStream(null)
    }
    /**
     * `snapshot-required` on a resume that asked for `httpSnapshotFallback`: the stream ends here, the shell snapshot
     * loads over HTTP (verified route base re-checked against the URL policy, DPoP/bearer like every read), and a new
     * stream resumes from its cursor with its `knownProjectIdentities` and no fallback, so a refusal cannot loop. Any
     * failure loads the socket snapshot instead. False when the HTTP load cannot start. Caller holds [lifecycleLock].
     */
    private fun loadShellOverHttp(): Boolean {
        val environment = state.value.environment ?: return false
        val url = try { shellHttpSnapshotUrl((activeBase ?: return false).toString(), environment.allowInsecureHttp, slimShell) } catch (_: Exception) { return false }
        val epoch = generation
        shellResume.invalidate()
        shellSubscription?.let { streams.remove(it); runCatching { send(EffectRpc.signal("Interrupt", it)) } }
        shellSubscription = null; shellHttpFallbackStream = null
        shellReady = false; shellReplaying = false; writable()
        shellHttpLoad?.cancel()
        shellHttpLoad = scope.launch {
            val body = try {
                authorizedFetch(environment, "GET", url, minOf(requestTimeoutMillis, SHELL_HTTP_SNAPSHOT_TIMEOUT_MS), headers = ORCHESTRATION_HEADERS, maxBodyBytes = SHELL_HTTP_SNAPSHOT_MAX_BYTES)
            } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
            synchronized(lifecycleLock) {
                // A reconnect, switch or user refresh since then owns the shell now.
                if (!isActive || epoch != generation || shellSubscription != null || state.value.environment?.id != environment.id) return@launch
                shellHttpLoad = null
                val loaded = body?.let(::parseShellHttpSnapshot)
                if (loaded == null) { shellHttpFallbackFailed(); return@launch }
                try {
                    val id = subscribeShellStream(loaded.sequence, knownProjectIdentities = loaded.projectIdentities, eventLogId = loaded.eventLogId)
                    shellSubscription = id
                    // The HTTP snapshot is the fresh state a pull made meanwhile asked for; the new cursor stays usable.
                    shellFullWanted = false
                    // Applied before any frame of the new stream: those wait for this lock.
                    applyShellChunk(id, listOf(loaded.item))
                } catch (_: Exception) {
                    // A malformed body (bad `ids`) or a socket gone mid-load.
                    shellHttpFallbackFailed()
                }
            }
        }
        return true
    }
    /** The HTTP shell snapshot failed: load the socket snapshot, and resume without the fallback on this connection. */
    private fun shellHttpFallbackFailed() {
        shellHttpFallbackOffEpoch = generation
        runCatching { triggerShellSnapshotReload() }
    }
    private fun applyShellChunk(streamId: String, rawValues: List<JsonObject>) {
        if (streamId != shellSubscription || streams[streamId] == null) return
        unverifiedShell?.takeIf { it.streamId == streamId }?.let { it.add(rawValues); return }
        val items = rawValues.map(ShellWire::expandStreamItem)
        val deltas = mutableListOf<JsonObject>()
        for (item in items) {
            if (streamId != shellSubscription) return
            when (item.string("kind")) {
                "snapshot-required" -> { if (streamId != shellHttpFallbackStream || !loadShellOverHttp()) triggerShellSnapshotReload(); return }
                "snapshot" -> {
                    if (!flushShellDeltas(deltas)) { triggerShellSnapshotReload(); return }
                    deltas.clear()
                    val snapshot = item.obj("snapshot")
                    val projects = snapshot.objects("projects").map(::project)
                    if (item["resolvedRepositoryIdentityRoots"] is JsonArray) {
                        // T3 marks project-only enrichment as a snapshot with empty thread arrays.
                        // It supplements repository identity; it is never an authoritative thread reset.
                        update { current -> current.copy(projects = current.projects.filterNot { p -> projects.any { it.id == p.id } } + projects) }
                    } else {
                        // An authoritative snapshot: from here on an empty list means "no threads", not "loading".
                        val parsedThreads = snapshot.objects("threads").map { threadSummary(it) } + snapshot.objects("archivedThreads").map { threadSummary(it, archived = true) }
                        rawShellThreads = parsedThreads
                        // On-demand rows are read again for this snapshot; a complete shell has no cut.
                        shellExtras.clear(); familyReads.clear(); familyRetries.clear(); olderCountJob?.cancel(); shellSnapshots++
                        val cut = if (slimShell) olderSettledCut(snapshot) else null
                        update { it.copy(projects = projects, threads = visibleShellThreads(parsedThreads), shellLoaded = true, olderSettled = cut, familiesRead = if (slimShell) emptySet() else null) }
                        // A complete shell lists every thread, so persisted windows of the others belong to deleted threads.
                        // A slim one leaves threads out on purpose and deletes nothing.
                        if (!slimShell) state.value.environment?.id?.let { environmentId ->
                            val ids = parsedThreads.mapTo(HashSet()) { it.id }
                            // Queued in snapshot order, so an older list never deletes after a newer one.
                            threadDiskCache?.queueRetainThreads(environmentId, ids)
                        }
                    }
                    shellResume.applied(item, ShellRows(state.value.projects, rawShellThreads))
                    if (shellSynced) { checkpointShell(marker = false); inspector.shellChanged(state.value.threads) }
                }
                "synchronized" -> {
                    if (!flushShellDeltas(deltas)) { triggerShellSnapshotReload(); return }
                    deltas.clear()
                    shellReady = true; shellSynced = true; writable()
                    shellRefresh?.complete(Unit); shellRefresh = null; shellReplaying = false
                    shellLive()
                    val deferred = deferredThread
                    deferredThread?.let { id ->
                        deferredThread = null
                        if (state.value.selectedThreadId == id && state.value.connection == ConnectionStatus.Connected) settleSelection(id)
                    }
                    // A slim snapshot may leave out the open thread (an older settled one, an idle subagent) or its children: read them back.
                    state.value.selectedThreadId?.takeIf { id -> id != deferred && slimShell }?.let { readThreadFamily(it) }
                    settleFailedThread()
                    shellResume.applied(item, ShellRows(state.value.projects, rawShellThreads))
                    if (shellSynced) { checkpointShell(marker = true); inspector.shellChanged(state.value.threads) }
                }
                else -> deltas += item
            }
        }
        if (!flushShellDeltas(deltas)) { triggerShellSnapshotReload(); return }
    }
    /**
     * Applies buffered shell deltas atomically against the current snapshot rows. Returns false when a live
     * `thread.patched` targets an active thread absent from the snapshot, discarding the uncommitted batch so
     * the caller reloads a full snapshot without advancing the cursor past it.
     */
    private fun flushShellDeltas(deltas: List<JsonObject>): Boolean {
        if (deltas.isEmpty()) return true
        val envId = state.value.environment?.id
        var sequence: Long? = envId?.let(shellResume::sequence)
        // Rows change in place (one copy and one id index per batch), not by a filter-and-append per delta; the UI orders them.
        val projectEdits = ShellRowEdits(state.value.projects) { it.id }
        val threadEdits = ShellRowEdits(rawShellThreads) { it.id }
        val applied = mutableListOf<JsonObject>()
        val removedThreads = mutableSetOf<String>()
        var olderCountsStale = false
        // A held row that unsettles, settles below the cut or changes project moves the counts too (T3 `olderSettledCountKey`).
        val olderCut = state.value.olderSettled?.beforeMillis
        fun countsMoved(old: ThreadSummary, new: ThreadSummary) {
            if (olderCut != null && !olderCountsStale && olderSettledCountEntry(old, olderCut) != olderSettledCountEntry(new, olderCut)) olderCountsStale = true
        }
        for (delta in deltas) {
            val deltaSeq = (delta["sequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
            if (deltaSeq != null && sequence != null && deltaSeq <= sequence) continue
            if (!shellReplaying) when (delta.string("kind")) {
                "thread.updated" -> observeHostTime((delta["thread"] as? JsonObject)?.get("updatedAt"))
                "thread.patched" -> observeHostTime((delta["patch"] as? JsonObject)?.get("updatedAt"))
            }
            when (delta.string("kind")) {
                "cursor" -> Unit
                "project.updated" -> projectEdits.upsert(project(delta.obj("project")))
                "project.removed" -> { val projectId = delta.string("projectId"); projectEdits.removeIf { it.id == projectId } }
                "thread.updated" -> {
                    val value = threadSummary(delta.obj("thread"), archived = delta.string("location") == "archive")
                    val replaced = threadEdits.upsert(value)
                    if (replaced == null) olderCountsStale = true else countsMoved(replaced, value)
                }
                "thread.patched" -> {
                    val threadId = delta.string("threadId")
                    if (delta.string("location") == "active") {
                        val existing = threadEdits.single(threadId)?.takeIf { !it.archived }
                        if (existing != null) {
                            val patched = applyThreadSummaryPatch(existing, delta.obj("patch"))
                            if (patched !== existing) { threadEdits.replace(threadId, patched); countsMoved(existing, patched) }
                        } else {
                            // Absent, or listed beside its archived row: the active row is patched where it is.
                            val rows = threadEdits.result
                            val index = rows.indexOfFirst { it.id == threadId && !it.archived }
                            if (index < 0) return false
                            val patched = applyThreadSummaryPatch(rows[index], delta.obj("patch"))
                            if (patched !== rows[index]) { threadEdits.setAt(index, patched); countsMoved(rows[index], patched) }
                        }
                    } else {
                        threadEdits.removeIf { it.id == threadId }
                        shellExtras.removed(threadId, deltaSeq); olderCountsStale = true
                    }
                }
                // Archive moves send `thread.removed` for the old location; it must not drop the row now in the other one.
                "thread.removed" -> {
                    val archived = when (delta.string("location")) { "archive" -> true; "active" -> false; else -> null }
                    val threadId = delta.string("threadId")
                    threadEdits.removeIf { it.id == threadId && (archived == null || (it.archived || it.archivedAt != null) == archived) }
                    if (archived != true) shellExtras.removed(threadId, deltaSeq)
                    removedThreads += threadId
                    olderCountsStale = true
                }
            }
            sequence = if (deltaSeq != null && sequence != null) maxOf(deltaSeq, sequence) else if (deltaSeq == null) null else sequence
            applied += delta
        }
        val projects = projectEdits.result
        val threads = threadEdits.result
        if (projects !== state.value.projects || threads !== rawShellThreads || olderCountsStale) {
            rawShellThreads = threads
            update { it.copy(projects = projects, threads = shownShellThreads(threads)) }
            // The open thread's row may now show a completion its projection was throttled on.
            noteThreadVisit()
        }
        if (olderCountsStale) rereadOlderSettledCounts()
        forgetDeletedThreads(envId, removedThreads)
        // Its stream reports an open thread's deletion; one that already failed has no stream left to do so.
        if (state.value.selectedThreadId in removedThreads) settleFailedThread()
        val rows = ShellRows(state.value.projects, rawShellThreads)
        applied.forEach { shellResume.applied(it, rows) }
        if (shellSynced && applied.isNotEmpty()) { checkpointShell(marker = false); inspector.shellChanged(state.value.threads) }
        return true
    }
    /**
     * [removed] threads left in neither location (an archive move sends `thread.removed` beside the other location's
     * `thread.updated`) were deleted: their remembered and persisted windows go too. A slim shell skips the snapshot-wide
     * retain, so this is what clears a deleted thread there. Caller holds [lifecycleLock].
     */
    private fun forgetDeletedThreads(environmentId: String?, removed: Set<String>) {
        if (environmentId == null || removed.isEmpty()) return
        val rows = shellExtras.merge(rawShellThreads)
        val deleted = removed.filter { id -> rows.none { it.id == id } }
        if (deleted.isEmpty()) return
        deleted.forEach { threadProjections.forget(environmentId to it) }
        threadDiskCache?.let { cache -> scope.launch { deleted.forEach { cache.delete(environmentId, it) } } }
    }
    /** `ServerConfig.scratchWorkspaceRoot` of the live connection; projects at it are scratch (T3 `isScratchProject`). */
    @Volatile private var scratchRoot: String? = null
    private fun project(value: JsonObject) = value.string("workspaceRoot").let { root ->
        Project(value.string("id"), value.string("title"), root,
            isScratch = isScratchProject(root, (value["isScratch"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true, scratchRoot),
            repositoryKey = projectRepositoryKey(value))
    }
    /** Marks listed projects at the config's scratch root (a cached shell predates it; the next snapshot re-parses). Caller holds [lifecycleLock]. */
    private fun applyScratchRoot(root: String?) {
        scratchRoot = root
        if (root != null) update { state -> state.copy(projects = state.projects.map { p -> if (!p.isScratch && isScratchProject(p.path, false, root)) p.copy(isScratch = true) else p }) }
    }
    private fun applyProjection(incoming: JsonObject, threadId: String? = state.value.selectedThreadId, authoritative: Boolean = true) {
        if (authoritative) { projectionRevision++; projectionLive = true }
        val value = if (authoritative) retainHydratedActivities(incoming, projection) else incoming
        showProjection(value, threadPresentation(value), threadId)
    }
    /**
     * Takes [incoming] (one stream [item] applied to [projection]) as the selected thread's projection at once, so the next
     * item applies to it, and leaves its rows to the next frame of [presenter]. Caller holds [lifecycleLock].
     */
    private fun applyStreamed(incoming: JsonObject, item: JsonObject) {
        projectionRevision++; projectionLive = true
        // A text delta only grows text, so it cannot drop fetched bodies; events may replace an item and are checked.
        projection = if (item.string("kind") == "text-delta") incoming else retainHydratedActivities(incoming, projection)
        textTargets.note(item)
        presenter.request()
    }
    /** Clears the selected thread's projection and drops the frame under way. Caller holds [lifecycleLock]. */
    private fun clearProjection() {
        projection = JsonObject(emptyMap())
        resetPresented(null)
    }
    /** [entry] is what the timeline shows now; any frame under way is stale. Caller holds [lifecycleLock]. */
    private fun resetPresented(entry: CachedThread?) {
        presented = entry; frameOpen = false; textTargets.take(); presenter.cancel()
    }
    /** A frame was captured and has not been published: its text targets are gone, so the next frame derives in full. */
    private var frameOpen = false
    /** What one frame derives: the selected thread's projection with the tokens its publish re-checks. */
    private class Frame(val epoch: Long, val selection: Long, val threadId: String, val projectId: String, val projection: JsonObject,
        val base: CachedThread?, val targets: TextDeltaTargets.Targets?)
    /** A frame's rows; [lists] is null when only streamed text changed, which leaves the checkpoints and PR links as shown. */
    private class FrameRows(val presentation: ThreadPresentation, val lists: ThreadLists?)
    private class ThreadLists(val checkpoints: List<ThreadCheckpoint>, val pullRequests: List<ThreadPullRequest>)
    private fun captureFrame(): Frame? {
        val threadId = state.value.selectedThreadId ?: return null
        if (frameOpen) textTargets.invalidate()
        frameOpen = true
        val projectId = projection.obj("thread").string("projectId").ifBlank { state.value.threads.firstOrNull { it.id == threadId }?.projectId.orEmpty() }
        return Frame(generation, threadGeneration, threadId, projectId, projection, presented, textTargets.take())
    }
    private fun deriveFrame(frame: Frame): FrameRows {
        val base = frame.base
        // A burst of streaming text re-derives only the rows it grew; anything else derives the whole presentation.
        val patched = if (base != null && frame.targets != null) patchTextPresentation(base.presentation, frame.projection, frame.targets) else null
        if (patched != null) return FrameRows(patched, null)
        return FrameRows(threadPresentation(frame.projection),
            ThreadLists(threadCheckpoints(frame.projection), threadPullRequestLinks(frame.projection.obj("thread"), frame.projectId)))
    }
    /** The rows could not be derived: nothing is shown, writes wait, and the thread's window is read again. */
    private fun frameFailed(frame: Frame, @Suppress("UNUSED_PARAMETER") error: Exception) {
        frameOpen = false; presented = null
        if (frame.epoch != generation || frame.selection != threadGeneration || state.value.selectedThreadId != frame.threadId) return
        refetchSelected?.invoke(frame.epoch, frame.selection)
    }
    /** Shows what the presenter still owes before the selected thread's state is cached, dropped or checked. */
    private fun flushFrames() = synchronized(lifecycleLock) { presenter.flush() }
    private fun publishFrame(frame: Frame, rows: FrameRows) {
        frameOpen = false
        if (frame.epoch != generation || frame.selection != threadGeneration || state.value.selectedThreadId != frame.threadId) { presented = null; return }
        showProjection(frame.projection, rows.presentation, frame.threadId, framed = true, lists = rows.lists)
    }
    /**
     * Repaints a recently viewed thread from memory: no JSON is parsed, so selecting it on the main thread costs a state
     * copy. Its rows are stale until the thread's own stream answers; the caller has already cleared `threadReady`, so writes
     * stay disabled until then. Caller holds [lifecycleLock].
     */
    /** [threadId]'s window as the memory cache holds it now, for [threadDiskCache]; null once evicted or forgotten. */
    private fun threadDiskWindow(environmentId: String, threadId: String): CachedThreadWindow? = synchronized(lifecycleLock) {
        // Only the window the stream sent is kept: older history paged in and bodies read on demand stay in memory.
        val current = state.value
        val expanded = heldHistory.expanded && current.environment?.id == environmentId && current.selectedThreadId == threadId
        val window = (if (expanded) historyWindow else null) ?: threadProjections[environmentId to threadId]?.projection ?: return@synchronized null
        CachedThreadWindow(environmentId, threadId, withoutFetchedDetails(window), System.currentTimeMillis())
    }
    /** Which selection request this is, and what was selected when it began (see [superseded]). */
    private class SelectionToken(val request: Long, val environmentId: String?, val threadId: String?)
    /** Counts [selectThread]/[selectThreadIn] calls; guarded by [lifecycleLock]. */
    private var selectionRequests = 0L
    private fun selectionToken() = synchronized(lifecycleLock) {
        SelectionToken(++selectionRequests, state.value.environment?.id, state.value.selectedThreadId)
    }
    /**
     * A selection that waited for the disk (each tap is its own coroutine) gives way when a later one was asked for, or the
     * selection or environment changed meanwhile (back, a new draft, a switch). Caller holds [lifecycleLock].
     */
    private fun superseded(token: SelectionToken) = token.request != selectionRequests ||
        token.environmentId != state.value.environment?.id || token.threadId != state.value.selectedThreadId
    /**
     * Puts [threadId]'s on-disk window into the memory cache before it is selected, when memory has none, so the selection
     * repaints it read-only at once (also offline or before the shell is live; see [applyCachedThread]) and the thread's own
     * stream then replaces it. Waits at most [DISK_SEED_WAIT_MS] for the file; a slower read seeds nothing.
     */
    private suspend fun seedFromDisk(threadId: String, environmentId: String? = null) {
        val cache = threadDiskCache ?: return
        val envId = synchronized(lifecycleLock) {
            state.value.environment?.id?.takeIf { (environmentId == null || it == environmentId) && threadProjections[it to threadId] == null }
        } ?: return
        // On the client's scope: a file or Keystore call cannot be interrupted, so only the wait for it is bounded.
        val read = scope.async(Dispatchers.Default) {
            try { cache.read(envId, threadId)?.let { CachedThread(it.projection, threadPresentation(it.projection)) } }
            catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        }
        val seeded = withTimeoutOrNull(DISK_SEED_WAIT_MS) { read.await() } ?: return
        synchronized(lifecycleLock) {
            val current = state.value
            if (current.environment?.id != envId || threadProjections[envId to threadId] != null) return
            threadProjections.put(envId to threadId, seeded, keep = current.selectedThreadId?.let { envId to it })
        }
    }
    private fun applyCachedThread(cached: CachedThread, threadId: String) {
        projectionRevision++; projectionLive = false
        showProjection(cached.projection, cached.presentation, threadId)
    }
    /**
     * Publishes [value] (already derived into [derived]) as the selected thread and remembers both. A [framed] publish comes
     * from [presenter]: [projection] may already be newer and stays; [lists] null keeps the shown checkpoints and PR links.
     * Caller holds [lifecycleLock].
     */
    private fun showProjection(value: JsonObject, derived: ThreadPresentation, threadId: String?, framed: Boolean = false, lists: ThreadLists? = null) {
        if (!framed) projection = value
        val current = state.value
        // Unchanged rows keep their instances, so the timeline skips them; on a switch nothing matches and [derived] is shown as is.
        val shown = if (current.selectedThreadId != threadId) derived else derived.copy(
            messages = stableRows(current.messages, derived.messages) { it.id },
            activities = stableRows(current.activities, derived.activities) { it.id },
            requests = stableValue(current.requests, derived.requests), runs = stableValue(current.runs, derived.runs),
            attempts = stableValue(current.attempts, derived.attempts), subagents = stableValue(current.subagents, derived.subagents),
            backgroundWork = stableValue(current.backgroundWork, derived.backgroundWork), queuedMessages = stableValue(current.queuedMessages, derived.queuedMessages),
        )
        val environmentId = current.environment?.id
        val entry = CachedThread(value, shown)
        if (environmentId != null && threadId != null) {
            threadProjections.put(environmentId to threadId, entry)
            // Only what the thread's own stream sent is persisted (a repaint from memory or disk is not new); debounced.
            if (projectionLive) threadDiskCache?.changed(environmentId, threadId) { threadDiskWindow(environmentId, threadId) }
        }
        if (framed) presented = entry else resetPresented(entry)
        // Small lists read straight from the projection (a cached repaint parses them again); unchanged ones keep their instances.
        val sameThread = current.selectedThreadId == threadId
        val thread = value.obj("thread")
        val checkpoints: List<ThreadCheckpoint>
        val pullRequests: List<ThreadPullRequest>
        if (framed && lists == null) { checkpoints = current.checkpoints; pullRequests = current.threadPullRequests }
        else {
            val projectId = if (lists != null) "" else thread.string("projectId").ifBlank { current.threads.firstOrNull { it.id == threadId }?.projectId.orEmpty() }
            checkpoints = (lists?.checkpoints ?: threadCheckpoints(value)).let { if (sameThread) stableValue(current.checkpoints, it) else it }
            pullRequests = (lists?.pullRequests ?: threadPullRequestLinks(thread, projectId)).let { if (sameThread) stableValue(current.threadPullRequests, it) else it }
        }
        // Steer and Stop are live facts: a projection repainted from memory offers neither, connected or not, until the
        // thread's own stream has answered (a later event only marks it stale, so a running turn keeps its Stop).
        val live = current.connection == ConnectionStatus.Connected && projectionLive
        update { it.copy(selectedThreadId = threadId, canWrite = it.canWrite && threadReady, canRead = it.canRead && threadReady, messages = shown.messages,
            activities = shown.activities, requests = shown.requests, unansweredRequestIds = shown.unansweredRequestIds, activeRunId = shown.activeRunId,
            runs = shown.runs, attempts = shown.attempts, subagents = shown.subagents,
            backgroundWork = shown.backgroundWork,
            queuedMessages = shown.queuedMessages, queueHeld = shown.queueHeld,
            runResume = shown.runResume.takeIf { live },
            forkPoint = shown.forkPoint?.takeIf { point -> live && inheritedForkAllowed(value, threadId, point) { source -> environmentId?.let { id -> threadProjections[id to source]?.projection } } },
            canSteer = live && shown.steerable, canStop = live && shown.stoppable,
            selectedRuntimeMode = shown.runtimeMode,
            selectedModel = selectedModel(shown.modelSelection, it.models),
            selectedModelOptions = shown.modelOptions,
            selectedProviderLocked = shown.providerLocked,
            checkpoints = checkpoints, threadPullRequests = pullRequests, selectedThreadHandoff = threadHandoff(thread["handoff"])) }
        reconcilePendingModelSelections(threadId)
        publishHistory()
    }
    /** T3 `thread.modelSelection {instanceId, model}`; prefers the server catalog entry for its label. */
    private fun selectedModel(selection: JsonObject?, models: List<ModelOption>): ModelOption? {
        val instanceId = selection?.string("instanceId").orEmpty(); val model = selection?.string("model").orEmpty()
        if (instanceId.isBlank() || model.isBlank()) return null
        return models.firstOrNull { it.instanceId == instanceId && it.model == model }
            ?: ModelOption(instanceId, model, supportedRuntimeModes = models.firstOrNull { it.instanceId == instanceId }?.supportedRuntimeModes.orEmpty())
    }
    override suspend fun loadActivity(itemId: String) {
        val (captured, shared, owner) = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && threadReady) { "Wait for a fresh thread connection" }
            val threadId = state.value.selectedThreadId ?: error("Select a thread")
            val item = presentationItems(projection).firstOrNull { it.string("id") == itemId } ?: error("Activity is unavailable")
            check(activityDetailsOmitted(item)) { "Activity details are already loaded" }
            val read = ActivityRead(generation, threadGeneration, projectionRevision, threadId, item)
            // A second tap on the same item revision joins the read in flight instead of sending another.
            val joined = activityReads[read.key]
            if (joined != null) Triple(read, joined, false)
            else Triple(read, CompletableDeferred<Unit>().also { activityReads[read.key] = it }, true)
        }
        if (!owner) return shared.await()
        try {
            readActivity(itemId, captured)
            shared.complete(Unit)
        } catch (error: Throwable) {
            shared.completeExceptionally(error)
            throw error
        } finally {
            synchronized(lifecycleLock) { if (activityReads[captured.key] === shared) activityReads.remove(captured.key) }
        }
    }
    private suspend fun readActivity(itemId: String, captured: ActivityRead) {
        val sourceThreadId = captured.item.string("sourceThreadId").ifBlank { captured.threadId }
        val sourceItemId = captured.item.string("sourceItemId").ifBlank { captured.item.string("id") }
        fun current() = captured.generation == generation && captured.selection == threadGeneration &&
            captured.revision == projectionRevision && state.value.selectedThreadId == captured.threadId &&
            state.value.connection == ConnectionStatus.Connected && threadReady
        val reply = rpc("orchestration.getTurnItem", buildJsonObject {
            put("threadId", sourceThreadId); put("itemId", sourceItemId)
        }, captured.generation, guard = ::current).jsonObject["item"]
        synchronized(lifecycleLock) {
            check(current()) { "Activity changed; load its details again" }
            // T3 answers `item: null` for a body it no longer keeps: a settled fact, not a failure.
            if (reply == JsonNull) {
                applyProjection(expireActivityProjection(projection, itemId), captured.threadId, authoritative = false)
                return
            }
            val full = reply as? JsonObject ?: error("Activity details are unavailable")
            check(full.string("id") == sourceItemId && full.string("type") == captured.item.string("type") &&
                (full["outputOmitted"] as? JsonPrimitive)?.booleanOrNull != true &&
                (full["detailTruncated"] as? JsonPrimitive)?.booleanOrNull != true) { "Activity details are unavailable" }
            check(listOf("status", "startedAt", "completedAt", "updatedAt").all { full[it] == captured.item[it] }) {
                "Activity changed; refresh its details"
            }
            applyProjection(hydrateActivityProjection(projection, itemId, full), captured.threadId, authoritative = false)
        }
    }
    /** Open `orchestration.subscribeCommandOutput` requests, all of them [requestStreams]. */
    private val commandOutputStreams: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /**
     * Follows the connection and the open conversation: while [target] shows there is one subscription per connection, and
     * none otherwise. A stream the server ends or rejects touches nothing else and is not retried until the flow is
     * collected again. Off the caller's thread: opening and closing it wait for [lifecycleLock].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun commandOutput(target: CommandOutputTarget): Flow<CommandOutput> =
        state.map { if (it.showsCommandOutput(target)) generation else null }.distinctUntilChanged()
            .flatMapLatest { epoch -> if (epoch == null) emptyFlow() else commandOutputStream(target, epoch) }
            .transformWhile { emit(it); it.running }.buffer(Channel.CONFLATED).flowOn(Dispatchers.Default)
    private fun commandOutputStream(target: CommandOutputTarget, epoch: Long): Flow<CommandOutput> = callbackFlow<CommandOutput> {
        fun current() = epoch == generation && socket != null && state.value.showsCommandOutput(target)
        val id = serial.incrementAndGet().toString()
        synchronized(lifecycleLock) {
            if (!current()) { close(); return@synchronized }
            val tail = CommandOutputTail()
            requestStreams[id] = RequestStream(
                // A frame that arrives after its conversation closed is dropped with the stream.
                onValue = { value -> if (!current()) endCommandOutput(id) else commandOutputFrame(value)?.let { trySend(tail.apply(it)) } },
                onEnd = { commandOutputStreams.remove(id); close() },
            )
            commandOutputStreams += id
            try {
                this@T3Client.send(EffectRpc.request(id, "orchestration.subscribeCommandOutput", buildJsonObject { put("threadId", target.threadId); put("itemId", target.itemId) }))
            } catch (_: Exception) { requestStreams.remove(id); commandOutputStreams.remove(id); close() }
        }
        awaitClose { synchronized(lifecycleLock) { endCommandOutput(id) } }
    }.buffer(Channel.CONFLATED)
    /** Interrupts an open command output stream and closes its flow. Caller holds [lifecycleLock]. */
    private fun endCommandOutput(id: String) {
        val stream = requestStreams.remove(id) ?: return
        runCatching { send(EffectRpc.signal("Interrupt", id)) }
        stream.onEnd(null)
    }
    private data class ActivityRead(
        val generation: Long, val selection: Long, val revision: Long, val threadId: String, val item: JsonObject,
    ) {
        val key get() = ActivityReadKey(generation, selection, revision, threadId, item.string("id"))
    }
    private data class ActivityReadKey(val generation: Long, val selection: Long, val revision: Long, val threadId: String, val itemId: String)
    /** `orchestration.getTurnItem` reads in flight by connection, selection, projection revision and item (under [lifecycleLock]). */
    private val activityReads = HashMap<ActivityReadKey, CompletableDeferred<Unit>>()
    /**
     * Reads one turn's diff of the selected thread and parses it on [Dispatchers.Default]. A reply for a thread, connection
     * or environment that is no longer current is dropped ([TurnDiffException.THREAD_CHANGED]). Failures are scoped to
     * this request ([TurnDiffException]); the session and its writes are untouched. Ready turns are cached in memory.
     */
    override suspend fun loadTurnDiff(turnCount: Int, ignoreWhitespace: Boolean): DiffDocument {
        val captured = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && socket != null) { "Connect to load this diff" }
            val threadId = state.value.selectedThreadId ?: error("Select a thread")
            val environmentId = state.value.environment?.id ?: error("Select a thread")
            val checkpoint = state.value.checkpoints.firstOrNull { it.turnCount == turnCount } ?: error("This turn has no diff")
            DiffRead(generation, threadGeneration, environmentId, threadId, turnCount, checkpoint.status == CheckpointStatus.Ready)
        }
        turnDiffs.get(captured.environmentId, captured.threadId, turnCount, ignoreWhitespace)?.let { return it }
        val request = turnDiffRequest(captured.threadId, turnCount, ignoreWhitespace)
        val reply = try {
            rpc(request.tag, request.payload, captured.generation, guard = { captured.current() }) as? JsonObject
        } catch (error: CancellationException) { throw error }
        catch (_: FrameTooLarge) { throw TurnDiffException(TurnDiffException.TOO_LARGE) }
        catch (_: Exception) { throw TurnDiffException(if (synchronized(lifecycleLock) { captured.current() }) TurnDiffException.UNAVAILABLE else TurnDiffException.THREAD_CHANGED) }
        reply ?: throw TurnDiffException(TurnDiffException.UNAVAILABLE)
        if (!synchronized(lifecycleLock) { captured.current() }) throw TurnDiffException(TurnDiffException.THREAD_CHANGED)
        val document = try { withContext(Dispatchers.Default) { diffParser.parse(turnDiffParts(reply)) } }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { throw TurnDiffException(TurnDiffException.UNAVAILABLE) }
        synchronized(lifecycleLock) {
            if (!captured.current()) throw TurnDiffException(TurnDiffException.THREAD_CHANGED)
            if (captured.cacheable) turnDiffs.put(captured.environmentId, captured.threadId, turnCount, document, ignoreWhitespace)
        }
        return document
    }
    /** Caller holds [lifecycleLock]. */
    private fun DiffRead.current() = generation == this@T3Client.generation && selection == threadGeneration &&
        state.value.environment?.id == environmentId && state.value.selectedThreadId == threadId &&
        state.value.connection == ConnectionStatus.Connected
    private data class DiffRead(
        val generation: Long, val selection: Long, val environmentId: String, val threadId: String, val turnCount: Int, val cacheable: Boolean,
    )
    private fun resetScreens(interrupt: Boolean = false) {
        listOfNotNull(previewScreenSubscription, deviceScreenSubscription).forEach { id ->
            optionalScreenStreams.remove(id)
            streams.remove(id)
            if (interrupt) runCatching { send(EffectRpc.signal("Interrupt", id)) }
        }
        previewScreenSubscription = null; deviceScreenSubscription = null
        optionalScreenStreams.clear(); browserScreensFresh = false; deviceScreensFresh = false
        deviceScreenRevision = -1L; previewScreenValue = JsonObject(emptyMap()); previewScreenEvents.clear(); screenRead++
        update { it.copy(screens = ScreenCatalog()) }
    }
    private data class ScreenRead(val epoch: Long, val selection: Long, val read: Long, val threadId: String, val environment: SavedEnvironment)
    private fun screenReadCurrent(read: ScreenRead) = read.epoch == generation && read.selection == threadGeneration &&
        state.value.environment?.id == read.environment.id && state.value.selectedThreadId == read.threadId && state.value.connection == ConnectionStatus.Connected
    private fun subscribeScreens(read: ScreenRead) {
        if (serverBrowser && previewScreenSubscription == null) {
            previewScreenSubscription = subscribe("subscribePreviewEvents", buildJsonObject {}) { event ->
                if (screenReadCurrent(read) && event.string("threadId") == read.threadId) {
                    previewScreenEvents.addLast(event)
                    while (previewScreenEvents.size > 200) previewScreenEvents.removeFirst()
                    val next = applyPreviewScreenEvent(previewScreenValue, event)
                    if (next == null) {
                        browserScreensFresh = false
                        update { it.copy(screens = it.screens.copy(browsers = emptyList())) }
                        scope.launch { runCatching { refreshScreens() } }
                    } else {
                        previewScreenValue = next
                        update { it.copy(screens = it.screens.copy(browsers = browserScreens(next, read.threadId, previewAuthorized))) }
                    }
                }
            }.also { optionalScreenStreams.add(it) }
        }
        if (deviceScreenSubscription == null) {
            deviceScreenSubscription = subscribe("subscribeDeviceState", buildJsonObject {}) { value ->
                if (screenReadCurrent(read)) applyDeviceScreens(value, read.threadId)
            }.also { optionalScreenStreams.add(it) }
        }
    }
    private fun applyDeviceScreens(value: JsonObject, threadId: String) {
        val revision = (value["revision"] as? JsonPrimitive)?.longOrNull ?: return
        if (revision < deviceScreenRevision) return
        deviceScreenRevision = revision; deviceScreensFresh = true
        update { it.copy(screens = it.screens.copy(devices = deviceScreens(value, threadId))) }
    }
    override suspend fun refreshScreens() {
        val captured = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && shellReady) { "Connect before refreshing screens" }
            val threadId = state.value.selectedThreadId ?: error("Select a thread")
            val read = ScreenRead(generation, threadGeneration, ++screenRead, threadId, state.value.environment ?: error("Connect an environment"))
            update { it.copy(screens = it.screens.copy(loading = true, error = null)) }
            subscribeScreens(read)
            read
        }
        try {
            supervisorScope {
                val browser = async { if (serverBrowser) runCatching { rpc("preview.list", buildJsonObject { put("threadId", captured.threadId) }, captured.epoch).jsonObject } else Result.success(buildJsonObject { put("sessions", JsonArray(emptyList())) }) }
                val device = async { runCatching { rpc("device.list", buildJsonObject { put("inspectOnly", true) }, captured.epoch).jsonObject } }
                val browsers = browser.await(); val devices = device.await()
                currentCoroutineContext().ensureActive()
                synchronized(lifecycleLock) {
                    if (!screenReadCurrent(captured) || captured.read != screenRead) return@synchronized
                    browsers.getOrNull()?.let { listed ->
                        val listedEpoch = listed.string("serverEpoch")
                        val oldRevision = (previewScreenValue["revision"] as? JsonPrimitive)?.longOrNull ?: -1
                        val listedRevision = (listed["revision"] as? JsonPrimitive)?.longOrNull ?: 0
                        if (previewScreenValue.string("serverEpoch") != listedEpoch || listedRevision >= oldRevision) {
                            previewScreenValue = previewScreenEvents.filter { it.string("serverEpoch") == listedEpoch }.fold(listed) { value, event -> applyPreviewScreenEvent(value, event) ?: value }
                        }
                        browserScreensFresh = true
                        update { it.copy(screens = it.screens.copy(browsers = browserScreens(previewScreenValue, captured.threadId, previewAuthorized))) }
                    }
                    devices.getOrNull()?.let { applyDeviceScreens(it, captured.threadId) }
                    if (browsers.isFailure) browserScreensFresh = false
                    if (devices.isFailure) deviceScreensFresh = false
                    update { it.copy(screens = it.screens.copy(loaded = true, loading = false,
                        error = if (browsers.isFailure || devices.isFailure) "Some remote screens could not be loaded. Refresh to try again." else null)) }
                }
            }
        } catch (error: CancellationException) {
            synchronized(lifecycleLock) { if (screenReadCurrent(captured) && captured.read == screenRead) update { it.copy(screens = it.screens.copy(loading = false)) } }
            throw error
        }
    }
    private fun currentScreenTarget(target: ScreenTarget): ScreenTarget? = state.value.screens.targets.firstOrNull { sameScreenTarget(it, target) }
    override fun isScreenAccessCurrent(access: ScreenAccess): Boolean = synchronized(lifecycleLock) {
        val environment = state.value.environment ?: return@synchronized false
        access.connectionGeneration == generation && access.selectionGeneration == threadGeneration && access.environmentId == environment.id &&
            state.value.connection == ConnectionStatus.Connected && access.target.threadId == state.value.selectedThreadId &&
            currentScreenTarget(access.target) != null && activeBase?.let { validateScreenAccess(access, environment.copy(baseUrl = it.toString(), routes = emptyList())) } == true &&
            (if (access.target is ScreenTarget.Browser) browserScreensFresh else deviceScreensFresh)
    }
    private data class ScreenViewerRead(val epoch: Long, val selection: Long, val environment: SavedEnvironment, val target: ScreenTarget, val base: HttpUrl)
    override suspend fun screenAccess(target: ScreenTarget): ScreenAccess {
        val captured = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && shellReady) { "Connect before opening a remote screen" }
            check(target.threadId == state.value.selectedThreadId) { "Select this screen's thread" }
            check(if (target is ScreenTarget.Browser) browserScreensFresh else deviceScreensFresh) { "Refresh remote screens before opening" }
            val current = currentScreenTarget(target) ?: error("This remote screen is no longer available")
            ScreenViewerRead(generation, threadGeneration, state.value.environment ?: error("Connect an environment"), current, activeBase ?: error("Connect an environment"))
        }
        val (epoch, selection, environment, currentTarget) = captured
        // The live route's base: it passed the URL policy and the identity check before the bearer reached it.
        val base = url(captured.base.toString(), environment.allowInsecureHttp)
        // Media tickets stay unbound on T3 (one ticket serves several requests), so only the mint carries a proof.
        val ticket = try { authorizedFetch(environment, "POST", base.resolve("/api/auth/websocket-ticket/media")!!, timeoutMillis = 8_000).string("ticket") }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { throw IllegalStateException("Remote screen access failed. Refresh and try again.") }
        currentCoroutineContext().ensureActive()
        check(ticket.isNotBlank()) { "Server returned no media ticket" }
        return synchronized(lifecycleLock) {
            check(epoch == generation && selection == threadGeneration && environment.id == state.value.environment?.id && currentScreenTarget(currentTarget) != null &&
                state.value.connection == ConnectionStatus.Connected && currentTarget.threadId == state.value.selectedThreadId &&
                (if (currentTarget is ScreenTarget.Browser) browserScreensFresh else deviceScreensFresh)) { "Remote screen changed; open it again" }
            val httpBase = base.resolve(screenBasePath(currentTarget))!!.toString().removeSuffix("/")
            ScreenAccess(environment.id, epoch, currentTarget, httpBase, httpBase.replaceFirst("http", "ws"),
                buildMap { put("wsTicket", ticket); if (currentTarget is ScreenTarget.Device) put("hostId", currentTarget.hostId) },
                interactive = if (currentTarget is ScreenTarget.Browser) previewAuthorized else authorized, selectionGeneration = selection)
        }
    }
    /**
     * `subscribeDiscoveredLocalServers {}` once the connection's shell is ready, at most once per connection. Each
     * chunk is a full snapshot. A rejection (older server, unknown method, missing scope) marks the catalog
     * unsupported and is never retried on this connection or surfaced as an error. Caller holds [lifecycleLock].
     */
    private fun startDiscovery() {
        if (discoveryEpoch == generation || socket == null || state.value.connection != ConnectionStatus.Connected) return
        val epoch = generation
        discoveryEpoch = epoch
        discoverySubscription = runCatching {
            subscribe("subscribeDiscoveredLocalServers", buildJsonObject {}) { snapshot ->
                if (epoch == generation) discoveredLocalServers(snapshot)?.let { catalog ->
                    val ownPort = currentT3OwnPort()
                    val filtered = if (ownPort == null) catalog else catalog.copy(servers = catalog.servers.filterNot { it.port == ownPort })
                    update { it.copy(localServers = filtered) }
                }
            }
        }.getOrNull()
    }
    /** Port of the connected T3 server on the host, when known (explicit port on a direct non-SSH, non-tunnel route). */
    private fun currentT3OwnPort(): Int? {
        val env = state.value.environment ?: return null
        val route = state.value.activeRoute
        if (route?.kind == RouteKind.Tunnel || route?.kind == RouteKind.Ssh || (route == null && env.ssh != null)) return null
        val base = activeBase ?: return null
        return runCatching { URI(base.toString()).port }.getOrDefault(-1).takeIf { it in 1..65535 }
    }
    /** Drops [port] after a `PortRefused` handshake until the next discovery snapshot lists it again. Caller holds [lifecycleLock]. */
    private fun dropRefusedServer(port: Int) {
        update { state ->
            if (state.localServers.servers.none { it.port == port }) state
            else state.copy(localServers = state.localServers.copy(servers = state.localServers.servers.filterNot { server -> server.port == port }))
        }
    }
    /** A failed Exit is a rejection; an interrupted or successful one ends the live stream and clears stale rows. Caller holds [lifecycleLock]. */
    private fun discoveryEnded(exit: JsonObject) {
        discoverySubscription = null
        val rejected = exit.string("_tag") != "Success" && !exitInterruptedOnly(exit)
        update { it.copy(localServers = LocalServerCatalog(supported = !rejected)) }
    }
    /**
     * `subscribeProjectClones {}` once the shell is live, at most once per connection, when the server tracks clones
     * (`projectCloneTracking`). Each value replaces [ClientState.projectClones]. Caller holds [lifecycleLock].
     */
    private fun startProjectClones() {
        if (cloneEpoch == generation || socket == null || state.value.connection != ConnectionStatus.Connected) return
        if (state.value.addProjectConfig?.cloneSupported != true) return
        val epoch = generation
        cloneEpoch = epoch
        cloneSubscription = runCatching { subscribe(PROJECT_CLONES_STREAM_TAG, buildJsonObject {}) {} }.getOrNull()
        // No stream, nothing to wait for: Start is not held.
        if (cloneSubscription == null) update { it.copy(projectClonesLoaded = true) }
    }
    /** Caller holds [lifecycleLock]. */
    private fun applyProjectClones(value: JsonElement) {
        val clones = projectClones(value)
        if (clones != state.value.projectClones || !state.value.projectClonesLoaded) update { it.copy(projectClones = clones, projectClonesLoaded = true) }
    }
    /** A newer config or settings: republishes [ClientState.addProjectConfig]. Caller holds [lifecycleLock]. */
    private fun applyAddProjectSource(source: JsonObject?) {
        source ?: return
        addProjectSource = source
        val config = addProjectConfig(source)
        if (config != state.value.addProjectConfig) update { it.copy(addProjectConfig = config) }
        // A server that starts tracking clones mid-connection gets its stream.
        if (config.cloneSupported && cloneSubscription == null && shellReady) startProjectClones()
    }
    /** Drops the stream with its connection; the next connection asks again. Caller holds [lifecycleLock]. */
    private fun endDiscovery() {
        discoverySubscription = null
        update { it.copy(localServers = LocalServerCatalog(supported = it.localServers.supported)) }
    }

    /**
     * Forwards belong to the live connection: disconnect, reconnect, environment switch, [close] and a lost SSH
     * tunnel (which fails the socket) all stop them, and nothing restarts them. Caller holds [lifecycleLock].
     */
    private fun stopPortForwards() {
        val open = portForwarders.values.toList()
        portForwarders.clear(); tunnelTickets = null
        open.forEach { it.close() }
        update { it.copy(portForwards = emptyList()) }
    }
    private fun publishPortForwards() = update { it.copy(portForwards = portForwarders.values.map { forwarder -> forwarder.snapshot() }) }

    /**
     * Binds the loopback listener for [remotePort] and returns its state. An existing forward is returned (after
     * its bind finishes); a failed one is replaced, which is how the user retries. A bind failure returns a
     * [PortForwardStatus.Failed] forward rather than throwing. Tunnel failures arrive later, per connection, in
     * [ClientState.portForwards]. Throws when not connected or when the connection changed during the bind.
     */
    override suspend fun startPortForward(remotePort: Int): PortForward {
        require(remotePort in 1..65535) { "Choose a port from 1 to 65535" }
        val (forwarder, created) = synchronized(lifecycleLock) {
            check(state.value.connection == ConnectionStatus.Connected && shellReady && socket != null) { "Connect before forwarding a port" }
            val environment = state.value.environment ?: error("Connect an environment")
            // The live route's base: it passed the URL policy and the identity check (an SSH route is its loopback forward).
            val base = activeBase ?: error("Connect an environment")
            val existing = portForwarders[remotePort]
            if (existing != null && existing.snapshot().status != PortForwardStatus.Failed) return@synchronized existing to false
            existing?.close()
            val epoch = generation
            val tickets = tunnelTickets?.takeIf { it.first == epoch }?.second
                ?: MediaTicketCache { mintTunnelTicket(epoch, environment.id, base) }.also { tunnelTickets = epoch to it }
            val tunnel = base.resolve("/api/preview/tunnel")!!
            val forwarder = LoopbackPortForwarder(environment.id, remotePort, tunnelHttp,
                { ticket -> tunnel.newBuilder().query(null).addQueryParameter("port", remotePort.toString()).addQueryParameter("wsTicket", ticket).build() },
                tickets, onChange = { synchronized(lifecycleLock) { if (epoch == generation) publishPortForwards() } }, admission = tunnelAdmission,
                onPortRefused = { synchronized(lifecycleLock) { if (epoch == generation) dropRefusedServer(remotePort) } })
            portForwarders.remove(remotePort); portForwarders[remotePort] = forwarder
            publishPortForwards()
            forwarder to true
        }
        // Always finishes, so a cancelled caller never leaves a forward stuck in Starting.
        if (created) withContext(NonCancellable + Dispatchers.IO) { forwarder.bind() } else forwarder.bound.await()
        return synchronized(lifecycleLock) {
            if (portForwarders[remotePort] !== forwarder) { if (created) forwarder.close(); error("Connection changed; forward the port again") }
            publishPortForwards()
            forwarder.snapshot()
        }
    }
    override suspend fun stopPortForward(remotePort: Int) = synchronized(lifecycleLock) {
        portForwarders.remove(remotePort)?.let { it.close(); publishPortForwards() }
        Unit
    }
    /** Mints the connection's media ticket at the verified live base; failures map to how a tunnel connection fails. */
    private suspend fun mintTunnelTicket(epoch: Long, environmentId: String, base: HttpUrl): MintedMediaTicket {
        val environment = synchronized(lifecycleLock) {
            state.value.environment?.takeIf { epoch == generation && it.id == environmentId } ?: throw MediaTicketUnavailable(PortForwardError.Unreachable)
        }
        val reply = try { authorizedFetch(environment, "POST", base.resolve("/api/auth/websocket-ticket/media")!!, timeoutMillis = 8_000) }
        catch (error: CancellationException) { throw error }
        catch (error: HttpFailure) {
            throw MediaTicketUnavailable(when (error.status) { 401, 403 -> PortForwardError.Unauthorized; 404 -> PortForwardError.ServerOutdated; else -> PortForwardError.Unreachable })
        }
        catch (_: DpopKeyUnavailable) { throw MediaTicketUnavailable(PortForwardError.Unauthorized) }
        catch (_: TokenRenewalRejected) { throw MediaTicketUnavailable(PortForwardError.Unauthorized) }
        catch (_: Exception) { throw MediaTicketUnavailable(PortForwardError.Unreachable) }
        val ticket = reply.string("ticket")
        if (ticket.isBlank()) throw MediaTicketUnavailable(PortForwardError.Unreachable)
        synchronized(lifecycleLock) { if (epoch != generation) throw MediaTicketUnavailable(PortForwardError.Unreachable) }
        return MintedMediaTicket(ticket, mediaTicketExpiry(reply))
    }
    override suspend fun downloadFile(reference: RemoteFileReference, output: java.io.OutputStream, environmentId: String, threadId: String, onProgress: (FileDownloadProgress) -> Unit): DownloadedFile {
        data class FileRead(val epoch: Long, val selection: Long, val environment: SavedEnvironment, val threadId: String)
        currentCoroutineContext().ensureActive()
        val captured = synchronized(lifecycleLock) {
            check(state.value.environment?.id == environmentId && state.value.selectedThreadId == threadId) { "Download context changed" }
            // Reading a file needs a synced session, not a fresh thread projection (that blinks on every event).
            check(shellReady && state.value.connection == ConnectionStatus.Connected) { "Connect and refresh before downloading a file" }
            // Downloads go to the live route, which passed the URL policy and the identity check.
            val base = activeBase ?: error("Connect an environment")
            FileRead(generation, threadGeneration, (state.value.environment ?: error("Connect an environment")).let { it.copy(baseUrl = base.toString()) }, state.value.selectedThreadId ?: error("Select a thread"))
        }
        fun current() = synchronized(lifecycleLock) {
            generation == captured.epoch && threadGeneration == captured.selection && state.value.environment?.id == captured.environment.id &&
                state.value.selectedThreadId == captured.threadId && state.value.connection == ConnectionStatus.Connected
        }
        try {
            check(listOf(reference.path, reference.attachmentId, reference.toolOutputItemId).count { it != null } == 1) { "Invalid file reference" }
            check(reference.toolOutputItemId != null || reference.toolOutputIndex == null) { "Invalid file reference" }
            val sourceThreadId = reference.sourceThreadId ?: captured.threadId
            check(sourceThreadId.isNotBlank() && sourceThreadId.length <= 256 && sourceThreadId.none { it.isISOControl() }) { "Invalid file reference" }
            val resource = buildJsonObject {
                val attachmentId = reference.attachmentId
                if (attachmentId != null) {
                    check(attachmentId.isNotBlank() && attachmentId.length <= 256) { "Invalid file reference" }
                    put("_tag", "attachment"); put("attachmentId", attachmentId)
                    put("fileName", safeDownloadFileName(reference.fileName)); put("disposition", "attachment")
                    reference.mimeType?.takeIf { it.isNotBlank() && it.length <= 100 }?.let { put("mimeType", it) }
                } else if (reference.toolOutputItemId != null) {
                    val itemId = reference.toolOutputItemId ?: error("Invalid tool image reference")
                    val index = reference.toolOutputIndex
                    check(itemId.isNotBlank() && itemId.length <= 256 && index != null && index >= 0 && index < 8) { "Invalid tool image reference" }
                    put("_tag", "tool-output-image"); put("threadId", sourceThreadId); put("itemId", itemId); put("index", index)
                } else {
                    val path = reference.path ?: error("Invalid file reference")
                    check(path.isNotBlank() && path.length <= (if (reference.workspaceFile) 4096 else 1024) && path.none { it.isISOControl() }) { "Invalid file reference" }
                    // Upstream's Files screen asks for `workspace-file` (no disposition) for a workspace file, `media-file` otherwise.
                    if (reference.workspaceFile) { put("_tag", "workspace-file"); put("threadId", sourceThreadId); put("path", path) }
                    else { put("_tag", "media-file"); put("threadId", sourceThreadId); put("path", path); put("disposition", "attachment") }
                }
            }
            val asset = rpc("assets.createUrl", buildJsonObject { put("resource", resource) }, captured.epoch, ::current).jsonObject
            currentCoroutineContext().ensureActive()
            check(current()) { "Connection or selected thread changed; download cancelled" }
            check((asset["expiresAt"] as? JsonPrimitive)?.doubleOrNull?.let { it.isFinite() && it > System.currentTimeMillis() } == true) { "Download access expired; try again" }
            var registered: Call? = null
            return SignedFileDownloader(http).download(captured.environment, asset.string("relativeUrl"), reference, output, onProgress, ::current) { call ->
                synchronized(lifecycleLock) {
                    if (call == null) { registered?.let { fileDownloads.remove(it) }; registered = null }
                    else { check(current()) { "Connection or selected thread changed; download cancelled" }; registered = call; fileDownloads += call }
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { throw IllegalStateException(if (current()) "File download failed. The file may be unavailable or access may have been denied." else "Connection or selected thread changed; download cancelled") }
    }
    /**
     * `attachments.createUploadUrl`, then the signed POST ([SignedAttachmentUploader]) on the live route. Not a thread
     * mutation: a failure or timeout leaves the session as it is, nothing is retried, and a minted slot whose transfer
     * failed is released once. Bound to this connection: a disconnect cancels the transfer.
     */
    override suspend fun uploadAttachment(environmentId: String, source: AttachmentSource, onProgress: (Long, Long) -> Unit): UploadedAttachment {
        data class Upload(val epoch: Long, val environment: SavedEnvironment)
        currentCoroutineContext().ensureActive()
        val captured = synchronized(lifecycleLock) {
            check(state.value.environment?.id == environmentId) { "Machine changed; attach the file again" }
            requireThreadWrite()
            val support = state.value.attachmentUploads ?: error("This server does not accept attachments")
            AttachmentLimits.refusal(source.kind, source.name, source.mimeType, source.sizeBytes, support)?.let { error(it) }
            val base = activeBase ?: error("Connect an environment")
            Upload(generation, (state.value.environment ?: error("Connect an environment")).copy(baseUrl = base.toString()))
        }
        fun current() = synchronized(lifecycleLock) {
            generation == captured.epoch && state.value.environment?.id == environmentId && state.value.connection == ConnectionStatus.Connected
        }
        val minted = try { rpc("attachments.createUploadUrl", attachmentUploadInput(source), captured.epoch, ::current) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { throw IllegalStateException(if (current()) "Could not prepare the upload. Try again." else "Connection changed; upload cancelled") }
        val slot = attachmentUploadSlot(minted) ?: run {
            attachmentUploadSlotId(minted)?.let { releaseSlot(captured.epoch, it) }
            throw IllegalStateException("Server returned an invalid upload address")
        }
        try {
            var registered: Call? = null
            SignedAttachmentUploader(http).upload(captured.environment, slot.relativeUrl, source, onProgress, ::current) { call ->
                synchronized(lifecycleLock) {
                    if (call == null) { registered?.let { attachmentCalls.remove(it) }; registered = null }
                    else { check(current()) { "Connection changed; upload cancelled" }; registered = call; attachmentCalls += call }
                }
            }
        } catch (error: Throwable) {
            releaseSlot(captured.epoch, slot.attachmentId)
            throw error
        }
        return UploadedAttachment(source.kind, slot.attachmentId, AttachmentLimits.safeName(source.name)!!, attachmentUploadInput(source).string("mimeType"), source.sizeBytes)
    }
    override suspend fun releaseAttachment(environmentId: String, attachmentId: String) {
        val epoch = synchronized(lifecycleLock) {
            if (state.value.environment?.id != environmentId || state.value.connection != ConnectionStatus.Connected || !authorized) return
            generation
        }
        releaseSlot(epoch, attachmentId)
    }
    /** One quiet `attachments.delete` on the same connection; the server also sweeps expired pending uploads. */
    private fun releaseSlot(epoch: Long, attachmentId: String) {
        scope.launch {
            runCatching { rpc("attachments.delete", buildJsonObject { put("attachmentId", attachmentId) }, epoch, { synchronized(lifecycleLock) { epoch == generation } }) }
        }
    }
    /** Also shows any frame still due, so a command validates against rows that include every applied stream item. */
    private fun requireWrite() { flushFrames(); check(state.value.canWrite) { "Wait for a fresh connection before writing" } }
    /** T3 `threadHandoffClosesComposer`: a thread moving, or moved, to another machine takes no messages here. */
    private fun requireNotMoved() { check(!state.value.selectedHandoff.closesComposer) { "This thread moved to another machine" } }
    /**
     * Every thread event marks the projection stale until its refetch lands, which is routine while an
     * agent works. A write issued in that gap waits briefly for the refresh instead of failing. It only
     * proceeds on the same connection and thread selection, so nothing is ever sent late into a new
     * session or another thread; [requireWrite] still decides.
     */
    private suspend fun awaitFreshThread() {
        flushFrames()
        if (state.value.canWrite) return
        val (epoch, selection) = synchronized(lifecycleLock) { generation to threadGeneration }
        withTimeoutOrNull(FRESH_THREAD_WAIT_MS) { state.first { it.canWrite || it.connection != ConnectionStatus.Connected } }
        synchronized(lifecycleLock) { check(epoch == generation && selection == threadGeneration) { "The thread changed; try again" } }
    }
    private fun command(type: String, extra: JsonObject): JsonObject = threadCommand(type, state.value.selectedThreadId ?: error("Select a thread"), extra)
    /** Like [command], for a command that targets an explicit thread (for example a subagent's child). */
    private fun threadCommand(type: String, threadId: String, extra: JsonObject = JsonObject(emptyMap())): JsonObject = buildJsonObject {
        put("type", type); put("commandId", UUID.randomUUID().toString()); put("threadId", threadId); extra.forEach { (key, value) -> put(key, value) }
    }
    /**
     * Sends one mutation once. [extra] runs under the lifecycle lock after the write check, so
     * local validation fails before anything is sent. See [mutation] for failure handling.
     */
    private suspend fun dispatch(type: String, subject: String, extra: () -> JsonObject): Unit = dispatchCommand(subject) { command(type, extra()) }
    /** Like [dispatch] for a command whose type is chosen under the lock: [build] returns the whole command. */
    private suspend fun dispatchCommand(subject: String, build: () -> JsonObject): Unit = mutating {
        awaitFreshThread()
        val (epoch, payload) = synchronized(lifecycleLock) { requireWrite(); generation to build() }
        mutation(epoch, subject) { requireReceipt(rpc("orchestration.dispatchCommand", payload, epoch)) }
    }
    /** A dispatch receipt is `{sequence}` with a non-negative integer; anything else is treated as an uncertain outcome. */
    private fun requireReceipt(result: JsonElement) {
        val sequence = ((result as? JsonObject)?.get("sequence") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        if (sequence == null || sequence < 0) throw MalformedReceipt()
    }
    /**
     * Like [dispatchCommand] for the follow-up, queue and stop commands: [build] runs under the lock with the selected
     * thread captured, and [sendInSession] re-checks that the same thread is still selected and writable when sending.
     */
    private suspend fun dispatchSelected(subject: String, build: () -> JsonObject): Unit = mutating {
        awaitFreshThread()
        val (session, payload) = synchronized(lifecycleLock) { requireWrite(); threadSession() to build() }
        sendInSession(session, subject, payload)
    }
    /**
     * A definite server rejection (a failed Exit with a typed `Fail` or a `Die` defect) changed
     * nothing, so the session stays usable and the caller gets a clear error, as does a [CommandNotSent] guard. Anything else after
     * the send (timeout, disconnect, interrupted Exit) leaves server state unknown to this
     * projection: the session fails (writes disabled) until a reconnect reconciles it.
     */
    private suspend fun <T> mutation(epoch: Long, subject: String, block: suspend () -> T): T = try { block() }
    catch (error: Exception) {
        if (error is CommandNotSent) throw error
        if (error is ServerRejected) throw IllegalStateException("T3 rejected the $subject. Check the conversation and try again.", error)
        val message = "${subject.replaceFirstChar { it.uppercase() }} outcome is uncertain. Reconnect and check the conversation before trying again."
        synchronized(lifecycleLock) { if (epoch == generation) fail(epoch, message) }
        // Caller cancellation still propagates; the session already records the uncertainty.
        if (error is CancellationException) throw error
        throw UncertainOutcomeException(message)
    }
    /** T3 requires creation provenance on every `message.dispatch`; the server stamps `createdBy` itself. */
    private fun JsonObjectBuilder.provenance() { put("createdBy", "user"); put("creationSource", CREATION_SOURCE) }
    /**
     * T3 `message.dispatch` `context`: one record per thread reference marker in [text] that names a thread of this
     * environment, so the server can tell the agent how to read it. Nothing when [text] has no resolvable marker.
     * Caller holds [lifecycleLock].
     */
    private fun JsonObjectBuilder.threadContext(text: String) {
        val environmentId = state.value.environment?.id ?: return
        val records = threadContextRecords(text, state.value.threads, environmentId) ?: return
        put("context", buildJsonObject { put("version", 1); put("records", records) })
    }
    override suspend fun sendMessage(text: String) = sendIdleMessage(text, emptyList())
    private suspend fun sendIdleMessage(text: String, attachments: List<UploadedAttachment>) {
        require(text.isNotBlank()) { "Message is empty" }
        val references = attachmentReferences(attachments)
        dispatch("message.dispatch", "message") { requireNotMoved(); buildJsonObject {
            provenance()
            put("messageId", UUID.randomUUID().toString()); put("text", text); put("attachments", references)
            threadContext(text)
            put("dispatchMode", buildJsonObject { put("type", messageDispatchMode(state.value)) })
        } }
    }
    /* Side chat start adapted from T3 Code mobile `useStartSideChat` (MIT).
     * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    /**
     * Forks the selected thread at its latest stable point into a side chat (`thread.fork` with a client-chosen target id and
     * `sideChat: true`), waits for the shell to list it, then sends [question] there (`message.dispatch`). The selected thread
     * stays selected. Each command is sent once through [mutation]: an uncertain fork or message fails the session and is
     * never replayed. When the side chat never reaches the shell, or its message is definitely rejected, one
     * `thread.delete {onlyIfUnused: true}` drops the empty side chat (a no-op once it has a message). The message carries the
     * same fields as [sendMessage] (no model or runtime mode), so the side chat runs with the settings it forked.
     */
    override suspend fun startSideChat(question: String): String = mutating {
        require(question.isNotBlank()) { "Message is empty" }
        awaitFreshThread()
        val target = UUID.randomUUID().toString()
        val (session, fork) = synchronized(lifecycleLock) {
            requireWrite()
            val current = state.value
            check(current.sideChatsSupported) { "This server does not support side chats" }
            val parentId = current.selectedThreadId ?: error("Select a thread")
            val parent = current.threads.firstOrNull { it.id == parentId } ?: error("Select a thread")
            check(parent.sideThreadKind() == null) { "Side chats start from a main conversation" }
            check(parent.latestUserMessageAt != null || current.messages.any { it.role == "user" }) { "Send a first message before starting a side chat" }
            threadSession() to forkCommand(UUID.randomUUID().toString(), parentId, target, runId = null, title = SIDE_CHAT_TITLE, sideChat = true) { provenance() }
        }
        sendInSession(session, "side chat", fork)
        val epoch = session.epoch
        if (!awaitForkListed(epoch, target)) {
            discardSideChat(epoch, target)
            error("The side chat was created, but it is not here yet. Check the thread list.")
        }
        val message = synchronized(lifecycleLock) {
            if (epoch != generation || !threadWritable()) throw CommandNotSent()
            threadCommand("message.dispatch", target, buildJsonObject {
                provenance()
                put("messageId", UUID.randomUUID().toString()); put("text", question); put("attachments", JsonArray(emptyList()))
                threadContext(question)
                put("dispatchMode", buildJsonObject { put("type", "start_immediately") })
            })
        }
        try {
            mutation(epoch, "side chat message") { requireReceipt(rpc("orchestration.dispatchCommand", message, epoch, guard = ::threadWritable)) }
        } catch (error: Exception) {
            // An uncertain message may have landed (and the session already failed): never delete then.
            if (error is CancellationException || error is UncertainOutcomeException) throw error
            discardSideChat(epoch, target)
            throw error
        }
        target
    }
    /** Waits until the shell of connection [epoch] lists the fork [target]; false when it does not in time or the connection ends. */
    private suspend fun awaitForkListed(epoch: Long, target: String): Boolean {
        withTimeoutOrNull(sideChatShellWaitMillis) {
            state.first { s -> s.connection != ConnectionStatus.Connected || s.threads.any { it.id == target } }
        } ?: return false
        return synchronized(lifecycleLock) { epoch == generation && threadWritable() && state.value.threads.any { it.id == target } }
    }
    /** T3 `forkFromRun`: one `thread.fork` at the last completed reply's run, then a wait for the shell to list the new thread, which stays unselected. */
    override suspend fun forkThread(source: ThreadTarget, point: ThreadForkPoint): String = mutating {
        val sameThread = requestCardCheck(source.environmentId, source.threadId)
        val target = UUID.randomUUID().toString()
        val offered = { state.value.let { it.forkPoint == point && !it.workBlocksFork(point) } }
        val (session, fork) = synchronized(lifecycleLock) {
            sameThread(); requireWrite(); requireNotMoved()
            val current = state.value
            if (!offered()) throw CommandNotSent(FORK_UNAVAILABLE)
            val title = current.threads.firstOrNull { it.id == current.selectedThreadId }?.title?.takeIf { it.isNotBlank() }?.let { "$it fork" }
            threadSession() to forkCommand(UUID.randomUUID().toString(), point.sourceThreadId, target, point.runId, title, sideChat = false) { provenance() }
        }
        sendInSession(session, "fork", fork, offered)
        check(awaitForkListed(session.epoch, target)) { "Fork created. Its thread data did not reach this client. Reconnect and try opening it from the thread list." }
        target
    }
    /* Thread handoff calls adapted from T3 Code mobile `ThreadHandoffSheet` and `HandoffRequestCard` (MIT).
     * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    override suspend fun handoffOptions(threadId: String): List<ThreadHandoffOption> {
        val epoch = synchronized(lifecycleLock) {
            check(state.value.threadHandoffSupported) { "This server cannot move threads" }
            check(threadWritable()) { "Reconnect to move this thread" }
            generation
        }
        val reply = try { rpc("threadHandoff.options", buildJsonObject { put("threadId", threadId) }, epoch) }
        catch (error: CancellationException) { throw error }
        catch (error: ServerRejected) { throw handoffRefusal(error, "Could not load linked machines.") }
        catch (_: Exception) { error("Could not load linked machines.") }
        check(epoch == generation) { "Connection changed; try again" }
        return threadHandoffOptions(reply)
    }
    override suspend fun startHandoff(threadId: String, environmentId: String, projectId: String?, turnItemId: String?) =
        handoffMutation("thread move", handoffStartTimeoutMillis, startedThreadId = threadId) {
            threadHandoffStartPayload(threadId, environmentId, projectId, turnItemId) to "threadHandoff.start"
        }
    override suspend fun cancelHandoff(threadId: String, turnItemId: String?, handoffId: String?) =
        handoffMutation(if (turnItemId == null) "keep-here request" else "move decline", requestTimeoutMillis) { threadHandoffCancelPayload(threadId, turnItemId, handoffId) to "threadHandoff.cancel" }
    override suspend fun adoptHandoff(environmentId: String, threadId: String) {
        refusableMutation(environmentId, "take-over", "threadHandoff.adopt", threadHandoffAdoptPayload(threadId), HANDOFF_ADOPT_ERROR_TAGS,
            "T3 did not let this thread be taken over.", ::ThreadHandoffRefused)
    }
    /**
     * For an answer to a request card, a key pasted, or a Resume or Fork drawn in [threadId]: fails unless that thread is open on [environmentId], waits out a short
     * refresh, and returns the check to repeat under [lifecycleLock] just before sending. A card may come from the cache, so
     * nothing is answered until the thread itself is fresh.
     */
    private suspend fun requestCardCheck(environmentId: String, threadId: String): () -> Unit {
        fun requireOpen() {
            val current = state.value
            if (current.environment?.id != environmentId || current.selectedThreadId != threadId) throw CommandNotSent("Open that thread first")
        }
        requireOpen()
        awaitFreshThread()
        return { requireOpen(); if (!threadReady) throw CommandNotSent() }
    }
    override suspend fun answerSecretRequest(environmentId: String, threadId: String, itemId: String, answer: SecretRequestAnswer): Unit = mutating {
        val check = requestCardCheck(environmentId, threadId)
        refusableMutation(environmentId, "secret answer", "secrets.answerRequest", secretAnswerPayload(threadId, itemId, answer), SECRET_ERROR_TAGS,
            SECRET_ANSWER_FAILED, ::RequestAnswerRefused, ::secretFailure, check)
        Unit
    }
    override suspend fun storePastedSecret(environmentId: String, threadId: String, value: String): String = mutating {
        val check = requestCardCheck(environmentId, threadId)
        val reply = refusableMutation(environmentId, "key save", "secrets.storePasted", pastedSecretPayload(threadId, value), SECRET_ERROR_TAGS,
            PASTED_SECRET_FAILED, ::PastedSecretRefused, ::secretFailure) {
            check()
            if (!state.value.pastedSecretFilesSupported) throw PastedSecretRefused("This server cannot save pasted keys.")
        }
        pastedSecretFile(reply) ?: throw UncertainOutcomeException("The server did not say where it saved the key.")
    }
    override suspend fun answerFeedbackRequest(environmentId: String, threadId: String, itemId: String, send: Boolean, includeConversation: Boolean): Unit = mutating {
        val check = requestCardCheck(environmentId, threadId)
        refusableMutation(environmentId, "feedback answer", "agentFeedback.answerRequest", feedbackAnswerPayload(threadId, itemId, send, includeConversation), FEEDBACK_ERROR_TAGS,
            FEEDBACK_ANSWER_FAILED, ::RequestAnswerRefused, ::feedbackFailure, check)
        Unit
    }
    /* `threads.moveWorkspace` and the workspace check adapted from T3 Code mobile `useThreadWorkspace` (MIT).
     * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    override suspend fun moveThreadWorkspace(environmentId: String, threadId: String, target: ThreadWorkspaceTarget): ThreadWorkspaceMove? {
        val reply = refusableMutation(environmentId, "project change", "threads.moveWorkspace", threadMoveWorkspacePayload(threadId, target),
            WORKSPACE_MOVE_ERROR_TAGS, "T3 could not change this thread's project.", { reason ->
                if (isPartialWorkspaceMove(reason)) ThreadWorkspacePartiallyMoved(reason) else ThreadWorkspaceRefused(reason)
            }) {
            if (!state.value.threadWorkspaceMovesSupported) throw ThreadWorkspaceRefused("This server cannot change a thread's project")
        }
        return threadWorkspaceMove(reply)
    }
    override suspend fun checkWorkspacePath(environmentId: String, path: String): Boolean {
        require(path.isNotBlank()) { "No folder to check" }
        val epoch = synchronized(lifecycleLock) {
            check(state.value.environment?.id == environmentId) { "Switch to that machine to check the folder" }
            check(socket != null && state.value.connection == ConnectionStatus.Connected) { "Reconnect to check the folder" }
            generation
        }
        val reply = try { rpc("filesystem.getMetadata", filesystemMetadataPayload(path), epoch) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { error("Could not check the folder.") }
        check(epoch == generation) { "Connection changed; try again" }
        return filesystemPathIsDirectory(reply)
    }
    /* Add project adapted from T3 Code mobile `AddProjectScreen` and client-runtime `operations/projects.ts` (MIT).
     * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     * Reads never fail the session. Writes go through [refusableMutation]: sent once, never replayed; an unknown outcome
     * fails the session and throws [ProjectCreationUncertain] with the client's project id, to reconcile with [awaitProject].
     */
    private fun projectReadEpoch(environmentId: String, subject: String): Long = synchronized(lifecycleLock) {
        check(state.value.environment?.id == environmentId) { "Switch to that machine to $subject" }
        check(socket != null && state.value.connection == ConnectionStatus.Connected) { "Reconnect to $subject" }
        generation
    }
    override suspend fun discoverSourceControl(environmentId: String): List<SourceControlProvider> {
        val epoch = projectReadEpoch(environmentId, "check source control")
        val reply = try { rpc(DISCOVER_SOURCE_CONTROL_TAG, buildJsonObject {}, epoch) }
        catch (error: CancellationException) { throw error }
        // An older server or a missing scope: no providers to offer.
        catch (_: ServerRejected) { return emptyList() }
        catch (_: Exception) { error("Could not check source control.") }
        check(epoch == generation) { "Connection changed; try again" }
        return sourceControlProviders(reply)
    }
    override suspend fun lookupRepository(environmentId: String, provider: String, repository: String): RepositoryInfo {
        val epoch = projectReadEpoch(environmentId, "look up the repository")
        val payload = buildJsonObject { put("provider", provider); put("repository", repository.trim()) }
        val reply = try { rpc(LOOKUP_REPOSITORY_TAG, payload, epoch) }
        catch (error: CancellationException) { throw error }
        catch (rejected: ServerRejected) { throw ProjectCreationRefused(refusalReason(rejected.error) ?: "Could not find that repository.") }
        catch (_: Exception) { error("Could not look up the repository.") }
        check(epoch == generation) { "Connection changed; try again" }
        return repositoryInfo(reply) ?: error("Could not look up the repository.")
    }
    override suspend fun browseDirectories(environmentId: String, partialPath: String): BrowseResult {
        val epoch = projectReadEpoch(environmentId, "browse folders")
        val reply = try { rpc(FILESYSTEM_BROWSE_TAG, browsePayload(partialPath), epoch) }
        catch (error: CancellationException) { throw error }
        catch (rejected: ServerRejected) {
            return missingBrowseResult(rejected.error, partialPath) ?: throw ProjectCreationRefused(refusalReason(rejected.error) ?: "Could not open that folder.")
        }
        catch (_: Exception) { error("Could not open that folder.") }
        check(epoch == generation) { "Connection changed; try again" }
        return browseResult(reply, partialPath)
    }
    /** T3 `resolveHomePath`: `~` expands on the host, so a registered root asks the host for its home; else [path] as given. */
    private suspend fun resolveHomePath(environmentId: String, path: String): String {
        if (!Regex("""^~(?:[\\/]|$)""").containsMatchIn(path) || !state.value.canReadFiles) return path
        val home = try { browseDirectories(environmentId, "~").parentPath } catch (error: CancellationException) { throw error } catch (_: Exception) { return path }
        return home.trimEnd('/', '\\').takeIf { it.isNotEmpty() }?.let { it + path.substring(1) } ?: path
    }
    private suspend fun projectWrite(environmentId: String, subject: String, tag: String, payload: JsonObject, projectId: String?, fallback: String,
        precheck: () -> Unit = {}): JsonElement = try {
        refusableMutation(environmentId, subject, tag, payload, PROJECT_CREATION_ERROR_TAGS, fallback, ::ProjectCreationRefused, ::refusalReason) {
            if (!state.value.canCreateProjects) throw CommandNotSent()
            precheck()
        }
    } catch (_: CommandNotSent) { throw ProjectCreationNotSent() }
    catch (error: ProjectCreationUncertain) { throw error }
    catch (error: UncertainOutcomeException) { throw ProjectCreationUncertain(projectId, error.message ?: "The outcome is uncertain. Reconnect and check the projects.") }

    override suspend fun addLocalProject(environmentId: String, path: String): CreatedProject {
        val requested = path.trim()
        AddProjectRules.resolvePathError(requested, state.value.addProjectConfig?.windowsHost == true)?.let { throw ProjectCreationRefused(it) }
        val root = resolveHomePath(environmentId, requested)
        // T3 opens an already added folder instead of adding it twice.
        synchronized(lifecycleLock) {
            if (state.value.environment?.id != environmentId) throw ProjectCreationNotSent("Switch to that machine first")
            state.value.projects.firstOrNull { !it.isScratch && it.path.isNotEmpty() && normalizeProjectPath(it.path) == normalizeProjectPath(root) }
        }?.let { return CreatedProject(it.id, it.path, existing = true) }
        val projectId = UUID.randomUUID().toString()
        projectWrite(environmentId, "project creation", PROJECTS_MUTATE_TAG,
            projectCreatePayload(UUID.randomUUID().toString(), projectId, AddProjectRules.titleFromPath(root), root), projectId,
            "T3 could not add this project.") {
            AddProjectRules.resolvePathError(root, state.value.addProjectConfig?.windowsHost == true)?.let { throw ProjectCreationRefused(it) }
        }
        return CreatedProject(projectId, root)
    }
    override suspend fun createNewProject(environmentId: String, name: String): CreatedProject {
        val trimmed = name.trim()
        val reply = projectWrite(environmentId, "project creation", PROJECTS_CREATE_NEW_TAG, createNewProjectPayload(trimmed), null,
            "T3 could not create this project.") {
            if (state.value.addProjectConfig?.newProjectsRoot == null) throw ProjectCreationRefused("This server cannot create new projects")
            if (trimmed.isEmpty()) throw ProjectCreationRefused("Enter a project name.")
            if (trimmed.length > 200) throw ProjectCreationRefused("Use a project name of at most 200 characters.")
        }
        return try { createdProject(reply) } catch (_: IllegalStateException) {
            throw ProjectCreationUncertain(null, "T3 answered without the new project. Check the project list before trying again.")
        }
    }
    override suspend fun ensureScratchProject(environmentId: String): String {
        val reply = projectWrite(environmentId, "project creation", PROJECTS_ENSURE_SCRATCH_TAG, JsonObject(emptyMap()), null,
            "T3 could not open the folder for threads without a project.") {
            if (!state.value.canOpenScratchProject) throw ProjectCreationRefused("This server cannot start threads without a project")
        }
        return (reply as? JsonObject)?.string("projectId")?.takeIf { it.isNotBlank() }
            ?: throw ProjectCreationUncertain(null, "T3 answered without the project.")
    }
    override suspend fun startProjectClone(environmentId: String, remoteUrl: String, destinationPath: String, title: String, repository: RepositoryInfo?): CreatedProject {
        val url = remoteUrl.trim()
        val requested = destinationPath.trim()
        AddProjectRules.resolvePathError(requested, state.value.addProjectConfig?.windowsHost == true)?.let { throw ProjectCreationRefused(it) }
        val destination = resolveHomePath(environmentId, requested)
        val projectId = UUID.randomUUID().toString()
        val reply = projectWrite(environmentId, "clone", PROJECT_CLONE_START_TAG,
            projectCloneStartPayload(projectId, title.trim().ifEmpty { AddProjectRules.titleFromPath(destination) }, Instant.now().toString(), url, destination),
            projectId, "T3 could not start the clone.") {
            if (!state.value.canCloneProjects) throw ProjectCreationRefused("This server cannot clone repositories")
            if (url.isEmpty()) throw ProjectCreationRefused("Enter a repository URL.")
        }
        val row = reply as? JsonObject
        return CreatedProject(row?.string("projectId")?.takeIf { it.isNotBlank() } ?: projectId, row?.string("cwd")?.takeIf { it.isNotBlank() } ?: destination)
    }
    override suspend fun cancelProjectClone(environmentId: String, projectId: String): Boolean = cloneAction(environmentId, PROJECT_CLONE_CANCEL_TAG, projectId, "clone cancel")
    override suspend fun retryProjectClone(environmentId: String, projectId: String): Boolean = cloneAction(environmentId, PROJECT_CLONE_RETRY_TAG, projectId, "clone retry")
    private suspend fun cloneAction(environmentId: String, tag: String, projectId: String, subject: String): Boolean =
        cloneApplied(projectWrite(environmentId, subject, tag, projectClonePayload(projectId), projectId, "T3 could not change the clone.") {
            if (state.value.addProjectConfig?.cloneSupported != true) throw ProjectCreationRefused("This server cannot clone repositories")
        })
    override suspend fun removeProject(environmentId: String, projectId: String) {
        projectWrite(environmentId, "project removal", PROJECTS_MUTATE_TAG, projectDeletePayload(UUID.randomUUID().toString(), projectId), projectId,
            "T3 could not remove this project.")
    }
    override suspend fun awaitProject(environmentId: String, projectId: String, timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) { state.first { it.environment?.id == environmentId && it.projects.any { project -> project.id == projectId } } } != null
    // Workspace file reads (wire in T3ClientWorkspaceFiles.kt): scoped to the request, never fail the session.
    override suspend fun listWorkspaceEntries(environmentId: String, cwd: String, directoryPath: String): WorkspaceListing =
        workspaceListing(workspaceRequest(environmentId, WORKSPACE_LIST_TAG, workspaceListPayload(cwd, directoryPath)))
    override suspend fun searchWorkspaceEntries(environmentId: String, cwd: String, query: String, limit: Int): WorkspaceListing =
        workspaceListing(workspaceRequest(environmentId, WORKSPACE_SEARCH_TAG, workspaceSearchPayload(cwd, query, limit)))
    override suspend fun readWorkspaceFile(environmentId: String, cwd: String, relativePath: String): WorkspaceFileContent =
        workspaceFileContent(workspaceRequest(environmentId, WORKSPACE_READ_TAG, workspaceReadPayload(cwd, relativePath)), relativePath)
    private suspend fun workspaceRequest(environmentId: String, tag: String, payload: JsonObject): JsonElement {
        val epoch = synchronized(lifecycleLock) {
            if (state.value.environment?.id != environmentId || socket == null || state.value.connection != ConnectionStatus.Connected) {
                throw WorkspaceFilesException(WorkspaceFilesFailure.Offline, "Reconnect to browse files")
            }
            generation
        }
        return try { rpc(tag, payload, epoch) }
        catch (error: CancellationException) { throw error }
        catch (rejected: ServerRejected) { throw workspaceRejection(tag, rejected.error) }
        catch (_: CommandNotSent) { throw WorkspaceFilesException(WorkspaceFilesFailure.Offline, "Reconnect to browse files") }
        catch (_: Exception) { throw WorkspaceFilesException(WorkspaceFilesFailure.Unanswered, "The server did not answer; try again") }
    }
    // Message search and Find in Thread (wire in ThreadSearchWire.kt): reads scoped to the request, never fail the session.
    override suspend fun searchMessages(environmentId: String, query: String, projectId: String?): MessageSearchResult {
        val sent = wireSearchQuery(query)
        val (epoch, snapshots, held, before) = synchronized(lifecycleLock) {
            val epoch = threadSearchEpoch(environmentId)
            val current = state.value
            MessageSearchScope(epoch, shellSnapshots, current.threads.mapTo(HashSet()) { it.id }, current.olderSettled?.before?.takeIf { slimShell })
        }
        if (sent.length < MESSAGE_SEARCH_MIN || before == null && !isMessageSearchable(sent)) return MessageSearchResult(emptyList())
        val reply = threadSearchRequest(environmentId, THREADS_SEARCH_TAG, messageSearchPayload(sent, projectId, before), epoch, requestTimeoutMillis,
            unsupported = "Update T3 Code on this machine to search messages", failed = "Message search failed; try again") { value ->
            (value as? JsonObject)?.let { reply -> messageSearchMatches(reply)?.let { it to expandShellReply(reply).objects("threads").map { row -> threadSummary(row) } } }
        }
        return synchronized(lifecycleLock) {
            if (!threadSearchCurrent(environmentId, epoch)) throw threadSearchOffline()
            // Rows the shell lists are fresher there; one it held when asked and dropped since was removed meanwhile.
            val listed = state.value.threads.mapTo(HashSet()) { it.id }
            if (snapshots == shellSnapshots) listed += held
            // Servers without `projectIds` search every project.
            MessageSearchResult(reply.first.filter { projectId == null || it.projectId == projectId },
                visibleShellThreads(reply.second.filter { it.id !in listed && (projectId == null || it.projectId == projectId) }))
        }
    }
    override suspend fun findInThread(environmentId: String, threadId: String, query: String, start: ThreadFindStart?, offset: Int, dark: Boolean): ThreadFindResult {
        val sent = wireSearchQuery(query)
        val (epoch, serverSkills) = synchronized(lifecycleLock) {
            val epoch = threadSearchEpoch(environmentId)
            if (!state.value.threadFindSupported) throw ThreadSearchException(ThreadSearchFailure.Unsupported, THREAD_FIND_UNSUPPORTED)
            epoch to threadFindServerSkills
        }
        if (sent.isEmpty()) return ThreadFindResult(0, 0, null)
        return threadSearchRequest(environmentId, THREAD_FIND_TAG, threadFindPayload(threadId, sent, start, offset, dark, serverSkills), epoch, threadFindTimeoutMillis,
            unsupported = THREAD_FIND_UNSUPPORTED, failed = "Find failed; try again", parse = ::threadFindResult)
    }
    /** What a message search was asked against: the connection, its snapshot, the rows then listed and the slim shell's cut. */
    private data class MessageSearchScope(val epoch: Long, val snapshots: Long, val held: Set<String>, val before: String?)
    private fun threadSearchOffline() = ThreadSearchException(ThreadSearchFailure.Offline, "Reconnect to search")
    /** Caller holds [lifecycleLock]. */
    private fun threadSearchCurrent(environmentId: String, epoch: Long): Boolean =
        epoch == generation && state.value.environment?.id == environmentId && socket != null && state.value.connection == ConnectionStatus.Connected
    /** Caller holds [lifecycleLock]. */
    private fun threadSearchEpoch(environmentId: String): Long =
        generation.also { if (!threadSearchCurrent(environmentId, it)) throw threadSearchOffline() }
    /** One search read; an answer or failure from an earlier connection is [ThreadSearchFailure.Offline]. Nothing thrown carries the query. */
    private suspend fun <T : Any> threadSearchRequest(environmentId: String, tag: String, payload: JsonObject, epoch: Long, timeoutMillis: Long, unsupported: String, failed: String, parse: (JsonElement) -> T?): T {
        var failure = ThreadSearchException(ThreadSearchFailure.Failed, failed)
        val result = try { parse(rpc(tag, payload, epoch, timeoutMillis = timeoutMillis)) }
        catch (error: CancellationException) { throw error }
        catch (rejected: ServerRejected) { if (rejected.unknownMethod) failure = ThreadSearchException(ThreadSearchFailure.Unsupported, unsupported); null }
        catch (_: Exception) { null }
        if (!synchronized(lifecycleLock) { threadSearchCurrent(environmentId, epoch) }) throw threadSearchOffline()
        return result ?: throw failure
    }
    /* `provider.mcpSignIn.*` adapted from T3 Code mobile `McpSignInSheet` (MIT).
     * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    override suspend fun startMcpSignIn(environmentId: String, target: McpSignInTarget): McpSignInStart =
        mcpSignInStep(environmentId, "provider.mcpSignIn.start", mcpSignInStartPayload(target), ::mcpSignInStartResult)
    override suspend fun completeMcpSignIn(environmentId: String, target: McpSignInTarget, callbackUrl: String): String {
        if (!mcpCallbackUrlValid(callbackUrl)) throw McpSignInRefused("Paste the address the browser opened")
        return mcpSignInStep(environmentId, "provider.mcpSignIn.complete", mcpSignInCompletePayload(target, callbackUrl), ::mcpSignInCompleteResult)
    }
    /**
     * One MCP sign-in step on the connected [environmentId] with `providers:manage`, sent once while writable and never
     * replayed. A typed refusal throws [McpSignInRefused]; anything else after the frame left throws
     * [UncertainOutcomeException] without failing the session: the sign-in lives in the provider, not the projection, and
     * starting again reports one that landed. Neither the payload nor the reply (URL, code) is ever logged.
     */
    private suspend fun <T> mcpSignInStep(environmentId: String, tag: String, payload: JsonObject, parse: (JsonElement?) -> T?): T = mutating {
        val epoch = synchronized(lifecycleLock) {
            check(state.value.environment?.id == environmentId) { "Switch to that machine first" }
            if (!state.value.canManageProviders) throw McpSignInRefused("This session may not manage providers")
            if (!providersWritable(environmentId)) throw CommandNotSent()
            generation
        }
        var sent = false
        // T3 authorizes both RPCs with `providers:manage` alone (no `orchestration:operate`); [rpc] also checks the generation.
        val reply = try { rpc(tag, payload, epoch, guard = { providersWritable(environmentId) }, timeoutMillis = mcpSignInTimeoutMillis, onSent = { sent = true }) }
        catch (error: CancellationException) { throw error }
        catch (error: ServerRejected) {
            throw McpSignInRefused(error.error?.let(::mcpSignInRefusal) ?: throw UncertainOutcomeException("The sign-in outcome is uncertain"))
        }
        catch (error: Exception) {
            if (!sent) throw CommandNotSent()
            throw UncertainOutcomeException("The sign-in outcome is uncertain")
        }
        parse(reply) ?: throw UncertainOutcomeException("The sign-in outcome is uncertain")
    }
    /* Server self-update (`protocol/SERVER_UPDATE.md`), adapted from T3 Code `runServerUpdate` and mobile
     * `findEnvironmentUpdate` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    /** The connected, shell-ready [environmentId] whose maintenance facts are known. Caller holds [lifecycleLock] or only reads. */
    private fun maintenanceFresh(environmentId: String) = mcpFresh(environmentId) && socket != null && maintenance.value?.environmentId == environmentId

    /**
     * Read-only. `server.getNpmRelease` on the server's own registry when it advertises `npmReleaseLookup` (Preview builds
     * have no dist-tag), else GitHub's public releases. A newer release on the same track is offered; nothing is sent
     * when the organization manages updates.
     */
    override suspend fun checkServerRelease(environmentId: String): ServerReleaseCheck {
        val (epoch, facts) = synchronized(lifecycleLock) {
            val facts = maintenance.value?.takeIf { maintenanceFresh(environmentId) } ?: throw ServerUpdateException(SERVER_UPDATE_CONNECT)
            generation to facts
        }
        facts.updatesManagedBy?.let { throw ServerUpdateException(managedUpdatesMessage(it)) }
        val from = facts.serverVersion
        val spec = npmReleaseSpec(t3ReleaseChannel(from))
        return try {
            withTimeout(releaseCheckTimeoutMillis) {
                if (facts.npmReleaseLookup && spec != null) {
                    val reply = try { rpc("server.getNpmRelease", npmReleasePayload(spec), epoch, guard = { maintenanceFresh(environmentId) }) }
                    catch (error: CancellationException) { throw error }
                    catch (error: ServerRejected) {
                        throw ServerUpdateException(serverUpdateRefusal(error.error)?.let { "Could not check the configured npm registry: $it" }
                            ?: "Could not check this machine's npm registry. Try again.")
                    }
                    catch (error: Exception) { throw ServerUpdateException(if (error is CommandNotSent) SERVER_UPDATE_CONNECT else "Could not check for updates. Try again.") }
                    val release = npmRelease(reply)
                    releaseOffer(from, release?.version, release?.databaseMigration)
                } else releaseOffer(from, releaseLookup.newerRelease(from))
            }
        } catch (_: TimeoutCancellationException) { throw ServerUpdateException("Checking for updates timed out. Try again.") }
    }

    /**
     * Subscribes to `subscribeServerLifecycle {}` on the live connection to [environmentId] and returns its first `ready`
     * (the server replays it on subscribe), then unsubscribes. Read-only; the stream's end never fails the session.
     */
    override suspend fun serverLifecycleReady(environmentId: String, timeoutMillis: Long): ServerLifecycleReady {
        val ready = CompletableDeferred<ServerLifecycleReady>()
        val id = synchronized(lifecycleLock) {
            if (socket == null || state.value.connection != ConnectionStatus.Connected || state.value.environment?.id != environmentId) {
                throw ServerUpdateException(SERVER_UPDATE_CONNECT)
            }
            val id = serial.incrementAndGet().toString()
            requestStreams[id] = RequestStream(
                onValue = { value -> (value as? JsonObject)?.let(::serverLifecycleReady)?.let(ready::complete) },
                onEnd = { ready.completeExceptionally(ServerUpdateException("The server's status stream ended. Reconnect and try again.")) },
            )
            try { send(EffectRpc.request(id, "subscribeServerLifecycle", JsonObject(emptyMap()))) }
            catch (error: Exception) { requestStreams.remove(id); throw ServerUpdateException(SERVER_UPDATE_CONNECT, error) }
            id
        }
        try {
            return withTimeoutOrNull(timeoutMillis) { ready.await() } ?: throw ServerUpdateException("The server did not report that it is ready.")
        } finally {
            synchronized(lifecycleLock) { if (requestStreams.remove(id) != null) runCatching { send(EffectRpc.signal("Interrupt", id)) } }
        }
    }

    /**
     * Sends `server.updateServerWithProgress` (or unary `server.updateServer` without `serverSelfUpdateProgress`) once, on
     * the live, fresh connection to a host that can update itself, with `environment:maintain` and no managed policy in
     * the way. Never queued or replayed, and its failure never fails the session. Transport loss after the first progress
     * event, or of a unary request on a `boot-service`/`respawn` host, is the server's restart: the update was accepted,
     * and only its `ready` on the target version proves it (the caller waits for [serverLifecycleReady]).
     */
    override suspend fun updateServer(environmentId: String, targetVersion: String, targetDatabaseMigration: Int?, onStage: (ServerUpdateStage) -> Unit): ServerUpdateAccepted = mutating {
        val target = targetVersion.trim()
        val (epoch, facts) = synchronized(lifecycleLock) {
            val facts = maintenance.value?.takeIf { maintenanceFresh(environmentId) && !linkStale() } ?: throw ServerUpdateException(SERVER_UPDATE_NOT_SENT)
            facts.updatesManagedBy?.let { throw ServerUpdateException(managedUpdatesMessage(it)) }
            if (!facts.canMaintain) throw ServerUpdateException("This session may not update T3 Code on this machine.")
            if (!facts.canSelfUpdate) throw ServerUpdateException("This machine cannot update T3 Code from here.")
            generation to facts
        }
        if (!exactT3Version(target)) throw ServerUpdateException("Choose an exact T3 Code version to install.")
        if (crossesT3ReleaseTrack(facts.serverVersion, target)) throw ServerUpdateException("Switching between Stable and Nightly is not supported here.")
        val method = facts.selfUpdate?.wire ?: throw ServerUpdateException("This machine cannot update T3 Code from here.")
        val payload = serverUpdatePayload(target, targetDatabaseMigration)
        val guard = { maintenanceFresh(environmentId) }
        if (facts.progress) updateWithProgress(epoch, target, method, payload, guard, onStage) else updateUnary(epoch, target, method, payload, guard)
    }

    /** T3 `resolveServerUpdateProgressResult`. */
    private suspend fun updateWithProgress(epoch: Long, target: String, method: String, payload: JsonObject, guard: () -> Boolean,
        onStage: (ServerUpdateStage) -> Unit): ServerUpdateAccepted {
        val values = Channel<JsonObject>(Channel.UNLIMITED)
        val ended = CompletableDeferred<JsonObject?>()
        val context = currentCoroutineContext()
        val id = synchronized(lifecycleLock) {
            context.ensureActive()
            if (epoch != generation || !guard()) throw ServerUpdateException(SERVER_UPDATE_NOT_SENT)
            val id = serial.incrementAndGet().toString()
            requestStreams[id] = RequestStream(
                onValue = { value -> (value as? JsonObject)?.let { values.trySend(it) } },
                onEnd = { exit -> ended.complete(exit); values.close() },
            )
            try { send(EffectRpc.request(id, "server.updateServerWithProgress", payload)) }
            catch (error: Exception) { requestStreams.remove(id); throw ServerUpdateException(SERVER_UPDATE_NOT_SENT, error) }
            id
        }
        var progressed = false
        var complete: ServerUpdateAccepted? = null
        try {
            withTimeoutOrNull(serverUpdateTimeoutMillis) {
                for (value in values) when (val event = serverUpdateEvent(value)) {
                    is ServerUpdateEvent.Progress -> { progressed = true; onStage(event.stage) }
                    is ServerUpdateEvent.Complete -> complete = event.accepted
                    null -> Unit
                }
            }
        } finally {
            // Stop listening only: an Interrupt could stop the server mid-install (T3 has no client timeout here).
            synchronized(lifecycleLock) { requestStreams.remove(id) }
        }
        val accepted = complete
        if (!ended.isCompleted) return accepted ?: throw UncertainOutcomeException(SERVER_UPDATE_UNKNOWN)
        val exit = ended.getCompleted()
        // The session ended (the server restarting drops the socket) or the request was interrupted: a handoff loss.
        val handoff = exit == null || exitInterruptedOnly(exit)
        val success = exit?.string("_tag") == "Success"
        if (accepted != null && (success || handoff)) return accepted
        if (success) throw ServerUpdateException("The t3@$target update ended before the server accepted the restart.")
        if (handoff) {
            if (progressed) return ServerUpdateAccepted(target, method, null)
            throw UncertainOutcomeException(SERVER_UPDATE_UNKNOWN)
        }
        throw ServerUpdateException(serverUpdateRefusal(exit?.let(::exitFailError)) ?: SERVER_UPDATE_FAILED)
    }

    /** Unary `server.updateServer`: older servers can drop the socket before their acknowledgement arrives. */
    private suspend fun updateUnary(epoch: Long, target: String, method: String, payload: JsonObject, guard: () -> Boolean): ServerUpdateAccepted {
        var sent = false
        val reply = try { rpc("server.updateServer", payload, epoch, guard = guard, timeoutMillis = serverUpdateTimeoutMillis, onSent = { sent = true }, interruptOnAbandon = false) }
        catch (error: CancellationException) { throw error }
        catch (error: ServerRejected) { throw ServerUpdateException(serverUpdateRefusal(error.error) ?: SERVER_UPDATE_FAILED) }
        catch (error: Exception) {
            if (!sent) throw ServerUpdateException(SERVER_UPDATE_NOT_SENT)
            val lost = error is RequestInterrupted || synchronized(lifecycleLock) { epoch != generation }
            if (lost) return ServerUpdateAccepted(target, method, null)
            throw UncertainOutcomeException(SERVER_UPDATE_UNKNOWN)
        }
        return serverUpdateResult(reply) ?: throw UncertainOutcomeException(SERVER_UPDATE_UNKNOWN)
    }

    /* Agent (provider) update (`protocol/SERVER_UPDATE.md`), adapted from T3 Code `ProviderUpdatesAction` and
     * `getProviderUpdateRunOutcome` (MIT). Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
     */
    /**
     * Sends `server.updateProvider {provider, instanceId, targetVersion?}` once, on the live, fresh connection to
     * [environmentId] with `providers:manage` (T3 `RpcAuthorization`; legacy sessions get it from `orchestration:operate`).
     * The server runs the install to the end (no timeout, and an Interrupt would only stop the wait), then replies with all
     * providers; the instance's `updateState` decides the outcome, as in T3. Progress (`queued`, `running`) and the result
     * reach [ClientState.providers] through the config stream. Never queued or replayed; its failure never fails the session.
     */
    override suspend fun updateProvider(environmentId: String, driver: String, instanceId: String, targetVersion: String?): Unit = mutating {
        val epoch = synchronized(lifecycleLock) {
            if (!providersWritable(environmentId) || socket == null || linkStale()) throw ServerUpdateException(PROVIDER_UPDATE_NOT_SENT)
            val instance = state.value.providers.firstOrNull { it.instanceId == instanceId && it.driver == driver }
                ?: throw ServerUpdateException("This agent is not available on this machine.")
            if (instance.updateState?.isActive == true) throw ServerUpdateException("An update is already running for this provider.")
            generation
        }
        val payload = providerUpdatePayload(driver, instanceId, targetVersion)
        var sent = false
        val reply = try {
            rpc("server.updateProvider", payload, epoch, guard = { providersWritable(environmentId) && socket != null },
                timeoutMillis = serverUpdateTimeoutMillis, onSent = { sent = true }, interruptOnAbandon = false)
        }
        catch (error: CancellationException) { throw error }
        catch (error: ServerRejected) { throw ServerUpdateException(providerUpdateRefusal(error.error) ?: PROVIDER_UPDATE_FAILED) }
        catch (error: Exception) {
            if (!sent) throw ServerUpdateException(PROVIDER_UPDATE_NOT_SENT)
            throw UncertainOutcomeException(PROVIDER_UPDATE_UNKNOWN)
        }
        when (val outcome = providerUpdateOutcome(reply, instanceId)) {
            ProviderUpdateOutcome.Updated -> Unit
            is ProviderUpdateOutcome.Failed -> throw ServerUpdateException(outcome.reason)
            null -> throw UncertainOutcomeException(PROVIDER_UPDATE_UNKNOWN)
        }
    }

    /* MCP server settings (`protocol/MCP_SERVERS.md`). */
    override suspend fun readMcpSettings(environmentId: String): McpSettings {
        val epoch = synchronized(lifecycleLock) {
            if (!mcpFresh(environmentId)) throw McpSettingsException("Connect to this machine to see its MCP servers.")
            generation
        }
        val settings = mcpSettingsObject("server.getSettings", JsonObject(emptyMap()), epoch, environmentId)
        val servers = mcpServerEntries(settings) ?: throw McpSettingsException("This T3 server is too old to manage MCP servers here.")
        if (!state.value.canManageProviders) return McpSettings(servers, agentServers = null)
        return try {
            val reply = mcpSettingsObject("tools.agentMcpServers", JsonObject(emptyMap()), epoch, environmentId)
            val agents = agentMcpEntries(reply, settings)
            McpSettings(servers, agents, if (agents == null) "The server's list of agent servers was not understood." else null)
        } catch (error: McpSettingsException) { McpSettings(servers, agentServers = null, agentServersError = error.message) }
    }
    override suspend fun setMcpServerEnabled(environmentId: String, name: String, enabled: Boolean) =
        writeMcpSettings(environmentId, { providersWritable(environmentId) }) { settings ->
            mcpServerEnabledPatch(settings, name, enabled) ?: throw McpSettingsException("That server is no longer configured.")
        }
    override suspend fun setAgentMcpServerOff(environmentId: String, name: String, off: Boolean) =
        writeMcpSettings(environmentId, { state.value.canWriteSettings && state.value.environment?.id == environmentId }) { settings ->
            if (agentMcpServerUpdates) agentMcpServerOffPatch(name, off) else agentMcpServersOffListPatch(settings, name, off)
        }
    /** The connected, shell-ready [environmentId]. Caller holds [lifecycleLock] or only reads. */
    private fun mcpFresh(environmentId: String) = shellReady && state.value.connection == ConnectionStatus.Connected && state.value.environment?.id == environmentId
    private suspend fun mcpSettingsObject(tag: String, payload: JsonObject, epoch: Long, environmentId: String): JsonObject {
        val reply = try { rpc(tag, payload, epoch, guard = { mcpFresh(environmentId) }) }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            throw McpSettingsException(if (error is ServerRejected) "T3 refused to read the MCP servers." else "The MCP servers could not be read. Try again.", error)
        }
        return reply as? JsonObject ?: throw McpSettingsException("The server's reply was not understood.")
    }
    /**
     * One MCP settings change: reads the settings, builds the patch from them and sends it once while [writable] holds.
     * A lost reply never fails the session (the next read shows the server's state) and nothing is replayed.
     */
    private suspend fun writeMcpSettings(environmentId: String, writable: () -> Boolean, patch: (JsonObject) -> JsonObject): Unit = mutating {
        val notSent = "Wait for a fresh connection before changing MCP servers."
        val epoch = synchronized(lifecycleLock) {
            if (!writable()) throw McpSettingsException(notSent)
            generation
        }
        val settings = mcpSettingsObject("server.getSettings", JsonObject(emptyMap()), epoch, environmentId)
        var sent = false
        try { rpc("server.updateSettings", patch(settings), epoch, guard = writable, onSent = { sent = true }) }
        catch (error: CancellationException) { throw error }
        catch (error: McpSettingsException) { throw error }
        catch (error: Exception) {
            throw McpSettingsException(when {
                error is ServerRejected -> "T3 rejected the change."
                !sent -> notSent
                else -> "The change was not confirmed. Check the list before trying again."
            }, error)
        }
        Unit
    }
    /**
     * A thread mutation on the connected [environmentId], sent once while writable and never replayed. [precheck] runs under
     * [lifecycleLock] before anything is sent, and again at the send itself. Only a typed failure whose `_tag` is in [definiteTags] is a definite rejection:
     * it throws [refused] with the server's own `message` (else [fallback]). A defect, an untyped or unknown failure, or no
     * reply may follow a persisted change, so it fails the session and throws [UncertainOutcomeException].
     */
    private suspend fun refusableMutation(environmentId: String, subject: String, tag: String, payload: JsonObject, definiteTags: Set<String>, fallback: String,
        refused: (String) -> IllegalStateException, reason: (JsonObject?) -> String? = { it?.string("message")?.trim()?.takeIf { text -> text.isNotEmpty() }?.take(300) },
        precheck: () -> Unit = {}): JsonElement = mutating {
        val epoch = synchronized(lifecycleLock) {
            if (state.value.environment?.id != environmentId) throw CommandNotSent("Switch to that machine first")
            precheck()
            if (!threadWritable() || !state.value.canWriteThreads) throw CommandNotSent()
            generation
        }
        try {
            mutation(epoch, subject) {
                try { rpc(tag, payload, epoch, guard = { threadWritable() && runCatching(precheck).isSuccess }) }
                catch (error: ServerRejected) {
                    // Rethrown as a plain failure, [mutation] treats it as uncertain.
                    if (error.error?.string("_tag") !in definiteTags) throw IllegalStateException("Unrecognized failure", error)
                    throw error
                }
            }
        } catch (error: IllegalStateException) {
            val rejected = error.cause as? ServerRejected ?: throw error
            throw refused(reason(rejected.error) ?: fallback)
        }
    }
    /**
     * One `threadHandoff.*` mutation, sent once while writable. A rejection keeps the session and carries the server's reason
     * ([ThreadHandoffRefused]); anything uncertain fails it, except a start whose thread ([startedThreadId]) the stream already
     * shows departing or departed: that move began, whatever became of the reply.
     */
    private suspend fun handoffMutation(subject: String, timeoutMillis: Long, startedThreadId: String? = null, build: () -> Pair<JsonObject, String>): Unit = mutating {
        val (epoch, request) = synchronized(lifecycleLock) {
            check(state.value.threadHandoffSupported) { "This server cannot move threads" }
            if (!threadWritable() || !state.value.canWriteThreads) throw CommandNotSent()
            generation to build()
        }
        try {
            mutation(epoch, subject) {
                try { rpc(request.second, request.first, epoch, guard = ::threadWritable, timeoutMillis = timeoutMillis) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (error is ServerRejected || error is CommandNotSent || startedThreadId == null || !moveUnderWay(startedThreadId)) throw error
                }
            }
        } catch (error: IllegalStateException) {
            val rejected = error.cause as? ServerRejected ?: throw error
            throw handoffRefusal(rejected, error.message ?: "T3 rejected the $subject.")
        }
    }
    /** The stream shows [threadId]'s move under way (`departing` or `departed`). */
    private fun moveUnderWay(threadId: String): Boolean {
        val current = state.value
        val handoff = (if (current.selectedThreadId == threadId) current.selectedThreadHandoff else null) ?: current.threads.firstOrNull { it.id == threadId }?.handoff
        return handoff?.state == HandoffState.Departing || handoff?.state == HandoffState.Departed
    }
    /** The typed failure's own `message` (T3 `ThreadHandoffError`), else [fallback]. */
    private fun handoffRefusal(error: ServerRejected, fallback: String): ThreadHandoffRefused =
        ThreadHandoffRefused(error.error?.string("message")?.trim()?.takeIf { it.isNotEmpty() }?.take(300) ?: fallback)
    /** Shell-level writes (no selected thread needed) on the live connection. Caller holds [lifecycleLock] or reads a snapshot. */
    private fun threadWritable() = authorized && shellReady && state.value.connection == ConnectionStatus.Connected
    /** `providers:manage` on the live, fresh (shell ready) connection to [environmentId]. Caller holds [lifecycleLock]. */
    private fun providersWritable(environmentId: String) = state.value.canManageProviders && shellReady &&
        state.value.connection == ConnectionStatus.Connected && state.value.environment?.id == environmentId
    /**
     * Best effort, after a definite failure only: deletes the side chat [threadId] if it is still unused. Sent once through
     * [mutation] (an uncertain delete fails the session like any other); its own failure is not reported over the original.
     */
    private suspend fun discardSideChat(epoch: Long, threadId: String) {
        val payload = synchronized(lifecycleLock) {
            if (epoch != generation || !threadWritable()) return
            threadCommand("thread.delete", threadId, buildJsonObject { put("onlyIfUnused", true) })
        }
        try { mutation(epoch, "side chat cleanup") { requireReceipt(rpc("orchestration.dispatchCommand", payload, epoch, guard = ::threadWritable)) } }
        catch (error: Exception) { if (error is CancellationException) throw error }
    }
    /**
     * Deletes the side chat [target] (`thread.delete`, no `onlyIfUnused`: the user chose it knowing it may hold messages). Sent once
     * through [mutation] and never replayed: an uncertain outcome fails the session and the shell shows whether the row is gone.
     * Refused locally for anything that is not a live side chat of the connected machine, or while the shell is not writable.
     */
    suspend fun deleteSideChat(target: ThreadTarget): Unit = mutating {
        val (epoch, payload) = synchronized(lifecycleLock) {
            requireThreadWrite()
            check(state.value.environment?.id == target.environmentId) { "Machine changed; reopen the action" }
            val row = state.value.threads.firstOrNull { it.id == target.threadId && it.deletedAt == null } ?: error("Thread is unavailable")
            check(row.sideThreadKind() == SideThreadKind.SideChat) { "Only a side chat can be deleted here" }
            generation to threadCommand("thread.delete", target.threadId)
        }
        mutation(epoch, "delete side chat") { requireReceipt(rpc("orchestration.dispatchCommand", payload, epoch, guard = ::threadWritable)) }
    }
    /**
     * T3 `dispatchThreadMessage`: while the thread works, [FollowUpMode.Queue] is `queue_after_active` and
     * [FollowUpMode.Steer] is `start_immediately` with `deliveryIntent: "steer"`, refused locally unless
     * [ClientState.canSteer]. An idle thread starts immediately either way.
     */
    override suspend fun sendMessage(text: String, mode: FollowUpMode) = sendFollowUp(text, mode, emptyList())
    /** [sendMessage] with uploaded [attachments]; [mode] null takes the idle path. Each attachment is referenced, never re-uploaded. */
    override suspend fun sendMessage(text: String, mode: FollowUpMode?, attachments: List<UploadedAttachment>) =
        if (mode == null) sendIdleMessage(text, attachments) else sendFollowUp(text, mode, attachments)
    private suspend fun sendFollowUp(text: String, mode: FollowUpMode, attachments: List<UploadedAttachment>) {
        require(text.isNotBlank()) { "Message is empty" }
        val references = attachmentReferences(attachments)
        dispatchSelected("message") {
            requireNotMoved()
            val current = state.value
            val busy = messageDispatchMode(current) == "queue_after_active"
            val steer = busy && mode == FollowUpMode.Steer
            if (steer) check(current.canSteer) { "This turn cannot be steered right now; queue the message instead" }
            command("message.dispatch", buildJsonObject {
                provenance()
                put("messageId", UUID.randomUUID().toString()); put("text", text); put("attachments", references)
                threadContext(text)
                if (steer) put("deliveryIntent", "steer")
                put("dispatchMode", buildJsonObject { put("type", if (busy && !steer) "queue_after_active" else "start_immediately") })
            })
        }
    }
    private fun queuedRun(runId: String): QueuedMessage =
        state.value.queuedMessages.firstOrNull { it.runId == runId } ?: error("This message is no longer queued")
    override suspend fun cancelQueuedMessage(runId: String) {
        dispatchSelected("queue change") { command("queued-run.cancel", buildJsonObject { put("runId", queuedRun(runId).runId) }) }
    }
    /**
     * T3 "send now": `queued-run.start` when no run is active, else `queued-message.promote-to-steer` into it. Gated by the
     * row's [QueuedMessage.canSendNow] (T3 queue eligibility), not the composer's [ClientState.canSteer].
     */
    override suspend fun steerQueuedMessage(runId: String) {
        var restart: QueuedSkillRestart? = null
        try { dispatchSelected("queue change") {
            val queued = queuedRun(runId)
            val run = activeThreadRun(projection)
            val active = run?.string("id")?.takeIf { it.isNotEmpty() }
            restart = active?.let { target ->
                val attempt = run?.string("activeAttemptId")?.takeIf { it.isNotEmpty() } ?: return@let null
                QueuedSkillRestart(state.value.environment?.id ?: return@let null, state.value.selectedThreadId ?: return@let null, queued.runId, target, attempt)
            }
            if (active == null) {
                check(queued.canSendNow) { "This conversation is archived" }
                command("queued-run.start", buildJsonObject { put("runId", queued.runId) })
            } else {
                check(queued.canSendNow) { "This turn cannot take this message now; it stays queued" }
                command("queued-message.promote-to-steer", buildJsonObject { put("queuedRunId", queued.runId); put("targetRunId", active) })
            }
        } } catch (error: IllegalStateException) {
            val code = (error.cause as? ServerRejected)?.error?.string("code")
            throw restart?.takeIf { code == SKILL_REQUIRES_NEW_TURN }?.let(::QueuedSkillNeedsNewTurn) ?: error
        }
    }
    override suspend fun restartForQueuedSkill(restart: QueuedSkillRestart) {
        try {
            dispatchSelected("queue change") {
                check(state.value.environment?.id == restart.environmentId && state.value.selectedThreadId == restart.threadId) { "The thread changed; try again" }
                val queued = queuedRun(restart.runId)
                command("queued-message.promote-to-steer", buildJsonObject {
                    put("queuedRunId", queued.runId); put("targetRunId", restart.targetRunId); put("restartForSkillAttemptId", restart.attemptId)
                })
            }
        } catch (error: IllegalStateException) {
            val rejected = error.cause as? ServerRejected ?: throw error
            throw QueuedSkillRestartRefused(refusalReason(rejected.error) ?: "The turn or queue changed. Check the queue and try again.")
        }
    }
    /** T3 `reorderQueuedRun`: both runs must still be in the shown queue (wake deliveries never are), and not the same run. */
    override suspend fun reorderQueuedMessage(runId: String, beforeRunId: String?) {
        dispatchSelected("queue change") {
            val moving = queuedRun(runId)
            val before = beforeRunId?.let { queuedRun(it) }
            check(before?.runId != moving.runId) { "A message cannot move before itself" }
            command("queued-run.reorder", buildJsonObject { put("runId", moving.runId); put("beforeRunId", before?.runId?.let(::JsonPrimitive) ?: JsonNull) })
        }
    }
    override suspend fun resumeQueue(target: ThreadTarget): Unit = mutating {
        val sameThread = requestCardCheck(target.environmentId, target.threadId)
        val offered = { state.value.let { it.queueHeld && it.runResume == null && !it.threadBusy && !it.selectedHandoff.closesComposer } }
        val (session, resume) = synchronized(lifecycleLock) {
            sameThread(); requireWrite(); requireNotMoved()
            check(state.value.queueHeld) { "The queue is not paused" }
            // A run that can be continued goes first; releasing only the queue would skip it.
            if (!offered()) throw CommandNotSent("The conversation changed; try again")
            threadSession() to threadCommand("queue.resume", target.threadId)
        }
        sendInSession(session, "queue change", resume, offered)
    }
    /**
     * T3 `resumeThread`: continues the stopped run, then releases a held queue. Once the continuation is accepted this succeeds:
     * the queue follow-up goes out on the same connection only, whichever thread is open by then, and what became of it shows
     * in [ClientState.queueHeld] (an unknown outcome fails the session like any other). Nothing is replayed.
     */
    override suspend fun resumeThread(target: ThreadTarget, runId: String): Unit = mutating {
        val sameThread = requestCardCheck(target.environmentId, target.threadId)
        val offered = { state.value.let { it.runResume == RunResume(runId) && !it.threadBusy } }
        val (session, message, held) = synchronized(lifecycleLock) {
            sameThread(); requireWrite(); requireNotMoved()
            val resume = state.value.runResume ?: error("There is nothing to resume")
            check(!resume.blocked) { "Answer the pending request first" }
            if (!offered()) throw CommandNotSent("The conversation changed; try again")
            Triple(threadSession(), threadCommand("message.dispatch", target.threadId, resumeRunMessage(runId, UUID.randomUUID().toString()) { provenance() }), state.value.queueHeld)
        }
        refusedWithReason { sendInSession(session, "resume", message, offered) }
        if (held) releaseQueueAfterResume(session.epoch, target.threadId)
    }
    /**
     * T3 `retryWorkspacePreparation`. Sent once. The server first waits for the stopped setup to remove its checkout, which can
     * outlast an ordinary request, so a slow answer is not taken for an unknown outcome too early.
     */
    override suspend fun retryWorkspacePreparation(environmentId: String, retry: SetupRetry): Unit = mutating {
        val sameThread = requestCardCheck(environmentId, retry.threadId)
        val offered = { state.value.activities.any { it.setupRetry == retry } }
        val (session, payload) = synchronized(lifecycleLock) {
            sameThread(); requireWrite(); requireNotMoved()
            if (!offered()) throw CommandNotSent("The conversation changed; try again")
            threadSession() to threadCommand("prepared-run.retry", retry.threadId, buildJsonObject { put("runId", retry.runId) })
        }
        refusedWithReason {
            mutation(session.epoch, "setup retry") {
                requireReceipt(rpc("orchestration.dispatchCommand", payload, session.epoch, guard = { writableSession(session) && offered() },
                    timeoutMillis = maxOf(requestTimeoutMillis, SETUP_RETRY_TIMEOUT_MS)))
            }
        }
    }
    /** A refusal of [send] that says why is thrown as [RunCommandRefused]; every other failure passes through. */
    private suspend fun refusedWithReason(send: suspend () -> Unit) = try { send() } catch (error: IllegalStateException) {
        throw (error.cause as? ServerRejected)?.let { runRefusalReason(it.error) }?.let(::RunCommandRefused) ?: error
    }
    private suspend fun releaseQueueAfterResume(epoch: Long, threadId: String) {
        val payload = synchronized(lifecycleLock) {
            if (epoch != generation || !threadWritable()) return
            threadCommand("queue.resume", threadId)
        }
        try { mutation(epoch, "queue change") { requireReceipt(rpc("orchestration.dispatchCommand", payload, epoch, guard = ::threadWritable)) } }
        catch (error: Exception) { currentCoroutineContext().ensureActive() }
    }
    /**
     * Sends the draft's own `threadId` and `commandId`, so an explicit resend after an uncertain
     * outcome is deduplicated by the server (`resumed`) instead of creating a second thread. The
     * initial `messageId` is derived from the command so a resend carries the same one.
     */
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String): String = launchThread(draft, firstMessage, emptyList())
    override suspend fun launchThread(draft: ThreadDraft, firstMessage: String, attachments: List<UploadedAttachment>): String = mutating {
        require(firstMessage.isNotBlank()) { "Message is empty" }
        require(draft.threadId.isNotBlank() && draft.commandId.isNotBlank()) { "Invalid draft identity" }
        val references = attachmentReferences(attachments)
        val (epoch, payload) = synchronized(lifecycleLock) {
            // A new thread depends on the shell (projects, models), not on whichever thread is open.
            requireThreadWrite()
            check(state.value.projects.any { it.id == draft.projectId }) { "Choose a project from this environment" }
            val model = state.value.models.firstOrNull { it.instanceId == draft.model.instanceId && it.model == draft.model.model } ?: error("Choose a server-provided model")
            check(model.supportedRuntimeModes.isEmpty() || draft.runtimeMode in model.supportedRuntimeModes) { "${model.label} does not support ${draft.runtimeMode.label}" }
            // Only values the catalog still offers are sent; the catalog may have changed since the draft picked them.
            val options = model.validOptions(draft.modelOptions)
            generation to buildJsonObject {
                put("commandId", draft.commandId); put("threadId", draft.threadId); put("creationSource", CREATION_SOURCE)
                put("projectId", draft.projectId); put("title", threadTitleSeed(firstMessage)); put("generateTitle", true)
                put("modelSelection", buildJsonObject {
                    put("instanceId", model.instanceId); put("model", model.model)
                    if (options.isNotEmpty()) put("options", modelOptionsJson(options))
                })
                put("runtimeMode", draft.runtimeMode.wire); put("interactionMode", "default")
                put("workspaceStrategy", workspaceStrategyJson(if (state.value.isScratchProject(draft.projectId)) ThreadEnvMode.Local else draft.envMode))
                put("initialMessage", buildJsonObject {
                    put("messageId", initialMessageId(draft.commandId)); put("text", firstMessage); put("attachments", references)
                })
            }
        }
        val result = mutation(epoch, "new conversation") { rpc("orchestration.launchThread", payload, epoch).jsonObject }
        val threadId = result.string("threadId")
        val projection = result["projection"] as? JsonObject
        synchronized(lifecycleLock) {
            val projectedId = projection?.obj("thread")?.string("id").orEmpty()
            if (threadId != draft.threadId || (projectedId.isNotEmpty() && projectedId != threadId)) {
                val message = "New conversation outcome is uncertain. Reconnect and check the thread list before trying again."
                if (epoch == generation) fail(epoch, message)
                throw UncertainOutcomeException(message)
            }
            // Seed the cache so selecting the new thread shows the first message before its stream syncs.
            val environmentId = state.value.environment?.id
            if (epoch == generation && environmentId != null && projection != null) {
                threadProjections.put(environmentId to threadId, CachedThread(projection, threadPresentation(projection)))
            }
        }
        threadId
    }
    override suspend fun setRuntimeMode(mode: RuntimeMode) {
        dispatch("thread.runtime-mode.set", "mode change") { buildJsonObject { put("runtimeMode", mode.wire) } }
    }
    /**
     * Keeps the thread's provider `options` (e.g. reasoning effort) when the model is unchanged and
     * drops them for another model. A started thread whose provider cannot hand off stays on its
     * provider instance ([ClientState.selectedProviderLocked]).
     */
    override suspend fun setModel(model: ModelOption) {
        dispatchModelSelection("model change") { current, base, pending ->
            val selected = current.models.firstOrNull { it.instanceId == model.instanceId && it.model == model.model } ?: error("Choose a server-provided model")
            check(!current.selectedProviderLocked || base.instanceId.isBlank() || base.instanceId == selected.instanceId) {
                "This conversation has started and its provider cannot change. Choose a model from the same provider."
            }
            val sameModel = base.instanceId == selected.instanceId && base.model == selected.model
            val wire = projection.obj("thread").obj("modelSelection")["options"]
            // Without an accepted change still pending, either projected wire form is passed through unchanged.
            val options: JsonElement? = when {
                !sameModel -> null
                !pending -> wire?.takeIf { it is JsonObject || it is JsonArray }
                base.options.isNotEmpty() -> modelOptionsJson(base.options)
                else -> null
            }
            ModelSelection(selected.instanceId, selected.model, if (sameModel) base.options else emptyMap()) to buildJsonObject { put("modelSelection", buildJsonObject {
                put("instanceId", selected.instanceId); put("model", selected.model); options?.let { put("options", it) }
            }) }
        }
    }
    /**
     * Same instance and model with the thread's options merged: [id] gets [value], the others stay
     * unless the current catalog no longer offers them. Sent in the canonical array form; an id or
     * value the model does not offer is refused locally.
     */
    override suspend fun setModelOption(id: String, value: Any) {
        dispatchModelSelection("model option change") { current, base, _ ->
            check(base.instanceId.isNotBlank() && base.model.isNotBlank()) { "This conversation has no model yet" }
            val model = current.models.firstOrNull { it.instanceId == base.instanceId && it.model == base.model } ?: error("The conversation's model is not offered by this server")
            model.requireOptionValue(id, value)
            val options = model.pickOptionValue(base.options, id, value)
            ModelSelection(model.instanceId, model.model, options) to buildJsonObject { put("modelSelection", buildJsonObject {
                put("instanceId", model.instanceId); put("model", model.model); put("options", modelOptionsJson(options))
            }) }
        }
    }
    /** One favourite change; compared by identity, so two equal changes in flight stay separate. */
    private class FavoriteChange(val key: ModelKey, val favorite: Boolean)
    /**
     * Shows the change at once and sends `server.updateSettings` `setModelFavorites` once on this connection. A reply
     * confirms this key only (its whole-settings snapshot may be older than a `settingsUpdated` already applied); any
     * failure drops this change only, so the last server value (and other changes
     * still in flight) show again. A lost reply never fails the session: the config stream or the next connection
     * reports the server's list. Refused without `settings:write`, a live shell, or a server that reports favourites.
     */
    override suspend fun setModelFavorite(key: ModelKey, favorite: Boolean): Unit = mutating {
        val notSent = "Wait for a fresh connection before changing favourites"
        val (epoch, change) = synchronized(lifecycleLock) {
            check(state.value.canWriteSettings) { notSent }
            check(serverPreferences.synced) { "This T3 server does not sync favourites" }
            val change = FavoriteChange(key, favorite)
            pendingFavorites += change; publishModelPreferences()
            generation to change
        }
        val payload = buildJsonObject { put("patch", buildJsonObject { put("setModelFavorites", buildJsonArray { add(buildJsonObject {
            put("provider", key.instanceId); put("model", key.model); put("favorite", favorite)
        }) }) }) }
        try {
            rpc("server.updateSettings", payload, epoch, guard = { state.value.canWriteSettings })
            synchronized(lifecycleLock) {
                if (epoch == generation) {
                    pendingFavorites.remove(change)
                    val list = serverPreferences.favorites
                    serverPreferences = serverPreferences.copy(favorites = if (!favorite) list - key else if (key in list) list else list + key)
                    publishModelPreferences()
                }
            }
        } catch (error: Exception) {
            synchronized(lifecycleLock) { if (epoch == generation && pendingFavorites.remove(change)) publishModelPreferences() }
            if (error is CancellationException) throw error
            throw IllegalStateException(when (error) {
                is CommandNotSent -> notSent
                is ServerRejected -> "T3 rejected the favourite change. Try again."
                else -> "The favourite change was not confirmed. Favourites show the server's list once it reports it."
            }, error)
        }
    }
    /**
     * Saves usage access answers one instance at a time with `server.updateSettings` (`providerInstanceMutation` upsert of
     * the instance as last saved, plus `usageAccess`). Each request is sent once; a lost reply is never replayed, the
     * config stream or the next connection reports the saved value. Stops at the first failure: answers confirmed before it
     * stay applied and the rest stay unanswered.
     */
    override suspend fun answerUsageAccess(answers: List<UsageAccessAnswer>): Unit = mutating {
        if (answers.isEmpty()) return@mutating
        val epoch = synchronized(lifecycleLock) {
            if (socket == null || state.value.connection != ConnectionStatus.Connected) throw UsageException(UsageFailure.NotConnected, "Connect to save usage access.")
            if (!state.value.canManageProviders) throw UsageException(UsageFailure.NoPermission, "This connection cannot change provider settings.")
            if (settingsProviderInstances == null) throw UsageException(UsageFailure.Failed, "The server settings have not loaded yet. Try again.")
            // The upsert rebuilds the whole instance from the config stream's copy; without the stream it may be stale.
            if (configSubscription == null) throw UsageException(UsageFailure.Failed, "Live server settings are unavailable. Reconnect and try again.")
            generation
        }
        for (answer in answers.distinctBy { it.instanceId }) {
            val instance = synchronized(lifecycleLock) { withUsageAccess(settingsProviderInstances?.get(answer.instanceId), answer) }
            try {
                rpc("server.updateSettings", usageAccessPayload(answer.instanceId, instance), epoch,
                    guard = { state.value.canManageProviders && shellReady && state.value.connection == ConnectionStatus.Connected })
                synchronized(lifecycleLock) {
                    if (epoch == generation) {
                        settingsProviderInstances = settingsProviderInstances.orEmpty() + (answer.instanceId to instance)
                        publishUsageAccess()
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw UsageException(if (error is CommandNotSent) UsageFailure.NotConnected else UsageFailure.Failed, when (error) {
                    is CommandNotSent -> "Wait for a fresh connection before saving usage access."
                    is ServerRejected -> "T3 rejected the usage access change. Try again."
                    else -> "The usage access change was not confirmed. Check it before trying again."
                })
            }
        }
    }
    /** A thread model selection compared by value: instance, model, and explicit options. */
    private data class ModelSelection(val instanceId: String, val model: String, val options: ModelOptionValues)
    /**
     * Model selections T3 accepted for one connection and thread selection that the projection does
     * not show yet, oldest first. The next model-selection change builds on the newest one instead of
     * the stale projection. It is only ever a base for a new user-initiated change, never resent.
     * [base] is the projected selection they were built on.
     */
    private class PendingModelSelections(val epoch: Long, val selection: Long, val threadId: String, var base: ModelSelection, val accepted: MutableList<ModelSelection>)
    private var pendingModelSelections: PendingModelSelections? = null
    private val modelSelectionMutex = Mutex()
    private fun projectedModelSelection(current: ClientState = state.value): ModelSelection {
        val selection = projection.obj("thread").obj("modelSelection")
        return ModelSelection(
            selection.string("instanceId").ifBlank { current.selectedModel?.instanceId.orEmpty() },
            selection.string("model").ifBlank { current.selectedModel?.model.orEmpty() },
            modelOptionValues(selection["options"]),
        )
    }
    private fun livePendingModelSelections(): PendingModelSelections? = pendingModelSelections?.takeIf {
        it.epoch == generation && it.selection == threadGeneration && it.threadId == state.value.selectedThreadId && it.accepted.isNotEmpty()
    }
    /**
     * Drops pending selections the projection now shows (and older ones). A projection that shows
     * neither them nor their base means another change landed: the overlay is discarded.
     */
    private fun reconcilePendingModelSelections(threadId: String?) {
        val pending = pendingModelSelections ?: return
        if (pending.epoch != generation || pending.selection != threadGeneration || pending.threadId != threadId) { pendingModelSelections = null; return }
        val projected = projectedModelSelection()
        val index = pending.accepted.lastIndexOf(projected)
        if (index >= 0) {
            repeat(index + 1) { pending.accepted.removeAt(0) }
            pending.base = projected
            if (pending.accepted.isEmpty()) pendingModelSelections = null
        } else if (projected != pending.base) pendingModelSelections = null
    }
    /**
     * Model-selection changes run one at a time: each builds its payload from the newest accepted
     * selection ([build] gets that base and whether it is a pending one), so overlapping changes never
     * drop each other. Failures follow [mutation]; a rejection records nothing, and an uncertain
     * outcome fails the session, which discards the overlay with its connection generation.
     */
    private suspend fun dispatchModelSelection(subject: String, build: (ClientState, ModelSelection, Boolean) -> Pair<ModelSelection, JsonObject>) = modelSelectionMutex.withLock {
        mutating {
            awaitFreshThread()
            data class Prepared(val epoch: Long, val selection: Long, val threadId: String, val projected: ModelSelection, val sent: ModelSelection, val payload: JsonObject)
            val prepared = synchronized(lifecycleLock) {
                requireWrite()
                val current = state.value
                val threadId = current.selectedThreadId ?: error("Select a thread")
                val projected = projectedModelSelection(current)
                val pending = livePendingModelSelections()
                val (sent, extra) = build(current, pending?.accepted?.last() ?: projected, pending != null)
                Prepared(generation, threadGeneration, threadId, projected, sent, command("thread.model-selection.set", extra))
            }
            try { mutation(prepared.epoch, subject) { rpc("orchestration.dispatchCommand", prepared.payload, prepared.epoch) } }
            catch (error: Throwable) {
                // After a rejection the next change starts again from the projection.
                synchronized(lifecycleLock) { if (prepared.epoch == generation) pendingModelSelections = null }
                throw error
            }
            synchronized(lifecycleLock) {
                // Recorded only while the same session still shows the selection it was built on.
                if (prepared.epoch == generation && prepared.selection == threadGeneration && state.value.selectedThreadId == prepared.threadId) {
                    val projected = projectedModelSelection()
                    val pending = livePendingModelSelections()
                    when {
                        projected == prepared.sent -> pendingModelSelections = null
                        projected != prepared.projected -> pendingModelSelections = null
                        pending != null -> pending.accepted += prepared.sent
                        else -> pendingModelSelections = PendingModelSelections(prepared.epoch, prepared.selection, prepared.threadId, projected, mutableListOf(prepared.sent))
                    }
                }
            }
        }
    }
    /** The pending undo: the connection it belongs to and each settled row's steps back. */
    private class UndoPlan(val undo: SettlementUndo, val epoch: Long, val rows: List<Pair<ThreadTarget, List<Pair<ThreadAction, String?>>>>)
    private var undoPlan: UndoPlan? = null
    private val threadActionMutex = Mutex()

    suspend fun threadAction(target: ThreadTarget, action: ThreadAction, value: String? = null): Unit = mutating {
        val requestedEpoch = synchronized(lifecycleLock) { requireThreadWrite(); generation }
        threadActionMutex.withLock {
            val row = performThreadAction(target, action, value, requestedEpoch)
            if (action == ThreadAction.Settle) offerUndo(requestedEpoch, listOf(target to row))
        }
    }

    private fun requireThreadWrite() { check(authorized && shellReady && state.value.connection == ConnectionStatus.Connected) { "Wait for a fresh connection before writing" } }

    private fun writingOn(epoch: Long) = synchronized(lifecycleLock) { generation == epoch && authorized && shellReady && state.value.connection == ConnectionStatus.Connected }

    /** Offers to undo the rows just [settled], unless their connection has ended. */
    private fun offerUndo(epoch: Long, settled: List<Pair<ThreadTarget, ThreadSummary>>): Unit = synchronized(lifecycleLock) {
        val first = settled.firstOrNull() ?: return@synchronized
        if (epoch != generation) return@synchronized
        val undo = SettlementUndo(UUID.randomUUID().toString(), first.first, settled.size)
        undoPlan = UndoPlan(undo, epoch, settled.map { (target, row) -> target to settlementUndoSteps(row) })
        update { it.copy(settlementUndo = undo) }
    }

    /**
     * Bulk thread changes on the connection captured now: one command per write, none replayed, nothing sent once that
     * connection ends. Returns the writes that did not go through. One undo covers every row it settled.
     */
    suspend fun writeThreads(writes: List<ThreadWrite>): List<ThreadWriteFailure> = mutating {
        val requestedEpoch = synchronized(lifecycleLock) { requireThreadWrite(); generation }
        threadActionMutex.withLock {
            val settled = mutableListOf<Pair<ThreadTarget, ThreadSummary>>()
            val failures = sendThreadWrites(writes, { writingOn(requestedEpoch) }) { write ->
                when (write) {
                    is ThreadWrite.Action -> {
                        val row = performThreadAction(write.target, write.action, write.value, requestedEpoch, bulk = true)
                        if (write.action == ThreadAction.Settle) settled += write.target to row
                    }
                    is ThreadWrite.Group -> performGroupWrite(write, requestedEpoch)
                }
            }
            offerUndo(requestedEpoch, settled)
            failures
        }
    }

    private suspend fun performGroupWrite(write: ThreadWrite.Group, expectedEpoch: Long) {
        val (epoch, payload) = synchronized(lifecycleLock) {
            check(generation == expectedEpoch) { "Connection changed; action cancelled" }
            requireThreadWrite()
            check(state.value.environment?.id == write.target.environmentId) { "Machine changed; reopen the action" }
            check(state.value.threadGroupsEnabled) { "Thread groups are off on this machine" }
            check(state.value.threads.any { it.id == write.target.threadId && it.deletedAt == null && !it.archived && it.archivedAt == null }) { "Thread is unavailable" }
            generation to threadGroupCommand(write, UUID.randomUUID().toString())
        }
        mutation(epoch, "thread group change") { rpc("orchestration.dispatchCommand", payload, epoch) }
    }

    /**
     * Sends one action and returns the row as it was before. It drops the pending undo, except that a [bulk] write
     * leaves an undo of other rows standing.
     */
    private suspend fun performThreadAction(target: ThreadTarget, action: ThreadAction, value: String?, expectedEpoch: Long, restoring: Boolean = false, bulk: Boolean = false): ThreadSummary {
        var restoreVisit: (() -> Unit)? = null
        val (epoch, row, payload) = synchronized(lifecycleLock) {
            check(generation == expectedEpoch) { "Connection changed; action cancelled" }
            requireThreadWrite()
            check(state.value.environment?.id == target.environmentId) { "Machine changed; reopen the action" }
            val row = state.value.threads.firstOrNull { it.id == target.threadId && it.deletedAt == null && !it.archived && it.archivedAt == null } ?: error("Thread is unavailable")
            if (action in setOf(ThreadAction.Pin, ThreadAction.Unpin, ThreadAction.Snooze, ThreadAction.Wake)) check(state.value.threadActionsConfigured) { "Server configuration is unavailable" }
            if (action == ThreadAction.Snooze && !restoring) check(canSnoozeThread(row)) { "Respond to pending requests or wait for the turn to start before snoozing" }
            val actionValue = if (action == ThreadAction.Pin && !restoring && value == null) pinOrderKeyBefore(state.value.threads.filter { it.pinnedAt != null }.mapNotNull { it.pinOrderKey }.minOrNull()) else value
            if (action == ThreadAction.MarkUnread) {
                check(row.canMarkUnread()) { "This thread has no finished run to mark unread" }
                // Before sending, so the open thread's own update cannot record a visit that reads it again.
                // A repaint (memory or disk) shows an older `updatedAt`: the first live projection then becomes the mark's watermark.
                restoreVisit = visits.markUnread(target.threadId, ThreadVisitTracker.watermark(projection), live = projectionLive)
            }
            val command = threadActionCommand(target, action, actionValue, UUID.randomUUID().toString())
            if (!bulk || undoPlan?.rows?.any { it.first == target } == true) {
                undoPlan = null
                update { it.copy(settlementUndo = null) }
            }
            Triple(generation, row, command)
        }
        mutation(epoch, "thread action") {
            try { rpc("orchestration.dispatchCommand", payload, epoch) } catch (error: Exception) {
                // Definitely not applied, so the thread was never made unread. An uncertain outcome ends the session, which resets visits.
                if (error is ServerRejected || error is CommandNotSent) synchronized(lifecycleLock) { if (epoch == generation) { restoreVisit?.invoke(); noteThreadVisit() } }
                throw error
            }
        }
        return row
    }

    /**
     * Restores what [undo] settled, row by row. A step that fails ends that row's steps only, and nothing is sent once
     * the connection ends. Returns the rows that were not restored.
     */
    suspend fun undoSettlement(undo: SettlementUndo): List<ThreadWriteFailure> = mutating { threadActionMutex.withLock {
        val plan = synchronized(lifecycleLock) {
            requireThreadWrite()
            val plan = undoPlan ?: error("Undo expired")
            check(plan.undo == undo && plan.epoch == generation && state.value.environment?.id == undo.target.environmentId) { "Undo expired after connection changed" }
            undoPlan = null
            update { it.copy(settlementUndo = null) }
            plan
        }
        plan.rows.mapNotNull { (target, steps) ->
            threadWriteFailure(target, { writingOn(plan.epoch) }) {
                for ((action, value) in steps) {
                    if (action == ThreadAction.Snooze && !Instant.parse(value).isAfter(Instant.now())) continue
                    performThreadAction(target, action, value, plan.epoch, restoring = true)
                }
            }
        }
    } }
    /**
     * T3 client-runtime `interruptThreadTurn({threadId, subagentId})`. Provider-native: `subagent.stop`
     * on the parent. App-owned: `subagent.stop` (older servers reject it, so a definite rejection is not
     * fatal), then stop the child thread with `thread.stop`, or `run.interrupt` on its active run when
     * the server lacks the `threadStop` capability. Each command is sent once; uncertain outcomes fail
     * the session as for any mutation, and nothing further is sent after the session or selection changes.
     */
    override suspend fun stopSubagent(subagentId: String): Unit = mutating {
        awaitFreshThread()
        val (session, subagent) = synchronized(lifecycleLock) {
            requireWrite()
            val subagent = state.value.subagents.firstOrNull { it.id == subagentId } ?: error("Agent is no longer listed")
            check(subagent.canStop) { "This agent cannot be stopped from here" }
            threadSession() to subagent
        }
        stopSubagentIn(session, subagent)
    }
    /** The connection, thread selection and selected thread a multi-command stop was planned for. */
    private data class ThreadSession(val epoch: Long, val selection: Long, val threadId: String)
    /** Caller holds [lifecycleLock]. */
    private fun threadSession() = ThreadSession(generation, threadGeneration, state.value.selectedThreadId ?: error("Select a thread"))
    private fun sameSession(session: ThreadSession) = synchronized(lifecycleLock) {
        session.epoch == generation && session.selection == threadGeneration && state.value.selectedThreadId == session.threadId &&
            authorized && state.value.connection == ConnectionStatus.Connected
    }
    private fun writableSession(session: ThreadSession) = synchronized(lifecycleLock) { sameSession(session) && state.value.canWrite }
    private fun requireSameSession(session: ThreadSession) { if (!sameSession(session)) throw CommandNotSent() }
    /**
     * Sends one command of [session] once, after waiting briefly for a stale projection to refresh (an earlier command of
     * the same stop marks it stale). The guard re-checks selection and [ClientState.canWrite] under the send lock, so a
     * selection change or a still-stale thread sends nothing ([CommandNotSent], which ends a multi-command stop). [stillOffered]
     * is checked there too, for a command that depends on what the refreshed thread offers.
     */
    private suspend fun sendInSession(session: ThreadSession, subject: String, payload: JsonObject, stillOffered: () -> Boolean = { true }) {
        if (!state.value.canWrite) withTimeoutOrNull(FRESH_THREAD_WAIT_MS) { state.first { it.canWrite || it.connection != ConnectionStatus.Connected } }
        if (!writableSession(session)) throw CommandNotSent()
        mutation(session.epoch, subject) {
            val steer = payload.string("type") == "message.dispatch" && payload.string("deliveryIntent") == "steer"
            // An abandoned steer is never interrupted: the host may still be finishing it, and an older one would leave its attachments behind.
            val send = suspend { requireReceipt(rpc("orchestration.dispatchCommand", payload, session.epoch, guard = { writableSession(session) && stillOffered() }, interruptOnAbandon = !steer)) }
            if (steer)
                replyOrRecord(send) { delay(LATE_STEER_REPLY_MS); steerRecorded(session, payload.string("messageId")) }
            else send()
        }
    }
    /**
     * T3 ad649f69: the reply of [send], or the live thread's [recorded] proof that the host took it, whichever is first (the
     * reply on a tie, so a refusal still wins). The loser is abandoned; nothing is sent again.
     */
    private suspend fun replyOrRecord(send: suspend () -> Unit, recorded: suspend () -> Unit) = coroutineScope {
        val reply = async { runCatching { send() } }
        val record = async { recorded() }
        val outcome = try {
            select { reply.onAwait { it }; record.onAwait { Result.success(Unit) } }
        } finally { reply.cancel(); record.cancel() }
        outcome.getOrThrow()
    }
    /** Returns once the live projection of [session]'s thread holds the steer [messageId] (see [recordsSteer]). */
    private suspend fun steerRecorded(session: ThreadSession, messageId: String) = withContext(Dispatchers.Default) {
        projectionChanges.first {
            val shown = synchronized(lifecycleLock) { projection.takeIf { projectionLive && session.epoch == generation && state.value.selectedThreadId == session.threadId } }
            shown != null && recordsSteer(shown, session.threadId, messageId)
        }
        Unit
    }
    /**
     * [stoppedChildren] holds the child threads this batch already stopped: each task still gets its parent `subagent.stop`,
     * but a child shared by several tasks is stopped once. Without `threadStop` the child gets T3's run-less fallback:
     * `run.interrupt` on [stopRunTarget] (live run, else the run its background work hangs off), else its pull request
     * watches unwatched; work that remains with nothing to stop it is a [PartialStop].
     */
    private suspend fun stopSubagentIn(session: ThreadSession, subagent: Subagent, stoppedChildren: MutableSet<String> = mutableSetOf()) {
        val parentId = session.threadId
        suspend fun send(payload: JsonObject) = sendInSession(session, "agent stop", payload)
        val parentStop = subagent.runId?.let { runId -> threadCommand("subagent.stop", parentId, buildJsonObject { put("runId", runId); put("subagentId", subagent.id) }) }
        if (!subagent.isAppOwned) { send(parentStop ?: error("This agent cannot be stopped from here")); return }
        val childId = subagent.childThreadId ?: error("This agent cannot be stopped from here")
        // The parent ends the task even when its child lost track of it; the child stop below still runs.
        if (parentStop != null) try { send(parentStop) } catch (error: IllegalStateException) { if (error.cause !is ServerRejected) throw error }
        if (!stoppedChildren.add(childId)) return
        requireSameSession(session)
        if (state.value.threadStopSupported) { send(threadCommand("thread.stop", childId)); return }
        val child = rpc("orchestration.getThreadProjection", buildJsonObject { put("threadId", childId) }, session.epoch).jsonObject
        currentCoroutineContext().ensureActive()
        stopRunTarget(child)?.let { runId -> send(threadCommand("run.interrupt", childId, buildJsonObject { put("runId", runId); put("holdQueue", true) })); return }
        pullRequestUnwatches(child).forEach { send(threadCommand("thread.pull-request.watch", childId, it)) }
        val remaining = pendingBackgroundWork(child).any { !it.taskId.startsWith(PULL_REQUEST_WATCH_TASK_ID) } || subagents(child).any { it.isActive }
        if (remaining) throw PartialStop()
    }
    /**
     * T3 thread Stop (`interruptThreadTurn` without a run). With `threadStop`: one `thread.stop` (the server stops the live
     * run or the run with pending background work, holding the queue, and the delegated tasks). Without it:
     * `run.interrupt {runId, holdQueue: true}` on [stopRunTarget]; with no run to interrupt, each active stoppable
     * subagent through [stopSubagentIn] (a shared child stopped once) and each pull request watch unwatched, one after
     * another. Nothing to stop fails locally. Every command is sent once, only while the same thread stays selected and
     * writable (a change ends the loop); a definite rejection or a [PartialStop] of one agent does not skip the others.
     */
    override suspend fun stopThread(): Unit = mutating {
        awaitFreshThread()
        data class Plan(val session: ThreadSession, val commands: List<JsonObject>, val agents: List<Subagent>)
        val plan = synchronized(lifecycleLock) {
            requireWrite()
            val session = threadSession()
            if (state.value.threadStopSupported) return@synchronized Plan(session, listOf(command("thread.stop", JsonObject(emptyMap()))), emptyList())
            stopRunTarget(projection)?.let { runId ->
                return@synchronized Plan(session, listOf(command("run.interrupt", buildJsonObject { put("runId", runId); put("holdQueue", true) })), emptyList())
            }
            val agents = state.value.subagents.filter { it.canStop }
            val unwatches = pullRequestUnwatches(projection).map { command("thread.pull-request.watch", it) }
            if (agents.isEmpty() && unwatches.isEmpty()) error(
                if (state.value.subagents.any { it.isActive }) "These agents cannot be stopped from here; use another T3 client" else "Nothing is running on this thread"
            )
            Plan(session, unwatches, agents)
        }
        var failure: Exception? = null
        val stoppedChildren = mutableSetOf<String>()
        for (agent in plan.agents) {
            try { stopSubagentIn(plan.session, agent, stoppedChildren) }
            catch (error: IllegalStateException) { if (error !is PartialStop && error.cause !is ServerRejected) throw error; if (failure == null) failure = error }
        }
        for (payload in plan.commands) {
            try { sendInSession(plan.session, "stop", payload) }
            catch (error: IllegalStateException) { if (error.cause !is ServerRejected) throw error; if (failure == null) failure = error }
        }
        failure?.let { throw it }
    }
    override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>): Unit = respondToRequest(requestId, decision, answers, emptyMap())
    /** Typed answers to a `user_input` request; shares [respondToRequest] and per-question [userInputAnswers] with [respond]. */
    override suspend fun answer(requestId: String, answers: Map<String, List<String>>, customAnswers: Map<String, String>): Unit = respondToRequest(requestId, "accept", answers, customAnswers, requireUserInput = true)
    private suspend fun respondToRequest(requestId: String, decision: String, answers: Map<String, List<String>>, customAnswers: Map<String, String>, requireUserInput: Boolean = false): Unit = mutating {
        awaitFreshThread()
        requireWrite()
        val request = state.value.requests.firstOrNull { it.id == requestId } ?: error("Request is no longer pending")
        check(request.canApprove) { "Use another T3 client to respond to this request" }
        val item = presentationItems(projection).firstOrNull { it.string("requestId") == requestId } ?: error("Missing request detail")
        val isUserInput = item.string("type") == "user_input_request"
        check(isUserInput || !requireUserInput) { "This request does not take typed answers" }
        dispatch("runtime-request.respond", "response") { buildJsonObject {
            put("requestId", requestId)
            if (isUserInput) put("answers", userInputAnswers(item.objects("questions"), answers, customAnswers))
            else { val offered = item.objects("options").map { it.string("decision") }; require(offered.isEmpty() || decision in offered) { "This response is not offered by the provider" }; require(decision in setOf("accept", "acceptForSession", "acceptAlways", "decline", "cancel")) { "Invalid approval decision" }; put("decision", decision) }
        } }
    }
    override suspend fun reconnect() {
        val environment = state.value.environment ?: error("Pair an environment first")
        val routes = synchronized(lifecycleLock) { lastRoutes?.takeIf { it.first == environment.id }?.second }
        if (routes != null) connect(environment, routes) else connect(environment)
    }
    /** A machine renamed on this device: the live copy shows the new label; nothing is sent. */
    fun renameEnvironment(environmentId: String, name: String) = mutable.update { state ->
        state.environment?.takeIf { it.id == environmentId }?.let { state.copy(environment = it.copy(name = name)) } ?: state
    }
    /** Remove in-memory credentials as well as the local connection; no remote revoke. */
    fun forgetEnvironment(environmentId: String? = state.value.environment?.id) = synchronized(lifecycleLock) {
        if (environmentId == state.value.environment?.id) {
            disconnectNow()
            rawShellThreads = emptyList()
            clearProjection()
            mutable.value = ClientState()
        }
        environmentStates.remove(environmentId)
        retainedRawThreads.remove(environmentId)
        shellCheckpoints.remove(environmentId)
        environmentId?.let(shellResume::forget)
        threadProjections.forgetEnvironment(environmentId)
        boundedEtags.forgetEnvironment(environmentId)
        turnDiffs.forgetEnvironment(environmentId)
        forgetPullRequests { it == environmentId }
        environmentId?.let(tokens::forget)
    }
    /**
     * Stops showing [environmentId] (a failed cold-start connect returns to the machine list) without forgetting it: the
     * connection closes and the visible state is cleared, while its retained rows, resume cursor, thread projections and
     * renewed token stay, as after a disconnect. Unlike [forgetEnvironment], nothing about the machine is dropped.
     */
    fun deselectEnvironment(environmentId: String) = synchronized(lifecycleLock) {
        if (environmentId != state.value.environment?.id) return@synchronized
        disconnectNow()
        rawShellThreads = emptyList()
        clearProjection()
        mutable.value = ClientState()
    }

    /**
     * Restores [shell] (read from the local cache) as [CachedShell.environmentId]'s retained rows, so its next connect
     * shows them at once with `shellLoaded` and, when the cached cursor still matches the server origin and is recent,
     * resumes with `afterSequence`. Restored rows are never live: `canRead`, `canWrite` and `canWriteThreads` stay false
     * and `shellLive` false until the `synchronized` marker of a live connection, and nothing is sent. Rows this process
     * already holds are newer and win, and a connection in progress takes the rows only until it decides how to subscribe
     * the shell: a cache read that finishes later is dropped, never waited for. Returns whether [shell] was restored.
     * The restored lists are [shell]'s own instances, which is what the cursor describes.
     */
    fun restoreShell(shell: CachedShell): Boolean = synchronized(lifecycleLock) {
        val id = shell.environmentId
        val current = state.value
        val shown = current.environment?.id == id
        val connecting = current.connection == ConnectionStatus.Connecting || current.connection == ConnectionStatus.Reconnecting
        if (shown && (current.shellLoaded || current.connection == ConnectionStatus.Connected || connecting && shellPlannedEpoch == generation)) return false
        if (environmentStates[id]?.shellLoaded == true) return false
        val base = (if (shown) current else environmentStates[id]) ?: ClientState()
        retainedRawThreads.remove(id)
        retainedRawThreads[id] = shell.threads
        if (shown) { rawShellThreads = shell.threads; threadGroupsEnabled = false }
        val older = shell.olderSettled?.let { cut -> olderSettledMillis(cut.before)?.let { OlderSettledThreads(cut.before, it, cut.counts) } }
        val restored = base.copy(olderSettled = older, familiesRead = if (older != null) emptySet() else null, projects = shell.projects, threads = visibleShellThreads(shell.threads, groupsEnabled = false), shellLoaded = true, shellLive = false,
            canWrite = false, canWriteThreads = false, canWriteSettings = false, canWriteSourceControl = false, threadFindSupported = false, canReadFiles = false, addProjectConfig = null, projectClones = emptyMap(), projectClonesLoaded = false, pullRequestsSupported = false, pullRequestChecksSupported = false, canRead = false, canReadUsage = false, busy = false, promptSuggestion = null, pastedSecretFilesSupported = false, hostPressure = null, canManageProviders = false, usageAccessAnswers = null, threadGroupsSupported = false, threadGroupsEnabled = false)
        if (shown) mutable.value = restored
        environmentStates.remove(id)
        environmentStates[id] = restored
        evictRetained()
        shellResume.forget(id)
        if (shown || id in environmentStates) shellCheckpoints[id] = ShellCheckpoint(shell.projects, shell.threads, shell.cursor, shell.olderSettled)
        shell.cursor?.takeIf { (shown || id in environmentStates) && (!it.slim || older != null) }?.let { cursor ->
            shellResume.restore(id, ShellCursor(ShellOrigin(id, cursor.serverVersion, cursor.databaseMigration, cursor.slim), cursor.sequence,
                cursor.snapshotAtMillis, ShellRows(shell.projects, shell.threads), cursor.eventLogId))
        }
        true
    }

    /**
     * What the local cache should hold for [environmentId]: its last checkpoint ([shellCheckpointed]), the rows and resume
     * cursor of a synchronized shell; null before any. Rows a failed catch-up or refresh applied before its marker never
     * replace it.
     */
    fun shellCacheEntry(environmentId: String, nowMillis: Long = System.currentTimeMillis()): CachedShell? = synchronized(lifecycleLock) {
        val checkpoint = shellCheckpoints[environmentId] ?: return null
        CachedShell(environmentId, checkpoint.projects, checkpoint.threads, checkpoint.cursor, nowMillis, checkpoint.olderSettled)
    }

    // --- Pull requests (SPEC "Diffs and pull requests") ---

    /** One environment's PR caches and pending actions; memory only, dropped by [forgetEnvironment] or a switch. */
    private class PullRequestEnvironment(val transport: PullRequestTransport, val reads: PullRequestReads, val actions: PullRequestActions)
    /**
     * An open optional request stream (`pullRequests.subscribeRefreshes`, `server.updateServerWithProgress`,
     * `subscribeServerLifecycle`, `orchestration.subscribeCommandOutput`): [onValue] per value, [onEnd] with its Exit (null: the session ended). Its end never
     * fails the session.
     */
    private class RequestStream(val onValue: (JsonElement) -> Unit, val onEnd: (JsonObject?) -> Unit)
    private val pullRequestEnvironments = ConcurrentHashMap<String, PullRequestEnvironment>()
    private val requestStreams = ConcurrentHashMap<String, RequestStream>()
    private val emptyPanel: StateFlow<PrPanelState> = MutableStateFlow(PrPanelState()).asStateFlow()

    /**
     * [PullRequestTransport] bound to [environmentId]. PR failures are scoped to the request: a typed `Fail` is a
     * [PrRpcFailure], a request that never left is [PrRequestNotSent], and a sent request without a definite answer
     * (timeout, disconnect, oversized or interrupted reply) is an [UncertainOutcomeException]. None of them fails the
     * session (unlike thread commands): PR mutations act on the code host, not on orchestration state.
     */
    private inner class PullRequestSocketTransport(private val environmentId: String) : PullRequestTransport {
        // Lock-free: [PullRequestReads] asks while holding its own lock.
        override fun isLive(): Boolean {
            val current = state.value
            return socket != null && current.environment?.id == environmentId && current.connection == ConnectionStatus.Connected &&
                current.shellLive && current.pullRequestsSupported
        }

        override suspend fun request(tag: String, payload: JsonObject): JsonElement {
            val epoch = synchronized(lifecycleLock) { if (!isLive()) throw PrRequestNotSent(); generation }
            var sent = false
            val timeout = if (tag == "pullRequests.runAction" || tag == "pullRequests.comment") pullRequestMutationTimeoutMillis else requestTimeoutMillis
            return try {
                rpc(tag, payload, epoch, guard = ::isLive, timeoutMillis = timeout, onSent = { sent = true })
            } catch (error: CancellationException) { throw error }
            catch (rejected: ServerRejected) { throw PrRpcFailure(tag, rejected.error ?: JsonObject(emptyMap())) }
            catch (_: Exception) {
                if (!sent) throw PrRequestNotSent()
                throw UncertainOutcomeException("The server did not confirm this pull request request; the outcome is unknown")
            }
        }

        override fun refreshes(): Flow<PullRequestRefreshSignal> = callbackFlow<PullRequestRefreshSignal> {
            val id = synchronized(lifecycleLock) {
                if (!isLive()) throw PrRequestNotSent()
                val id = serial.incrementAndGet().toString()
                requestStreams[id] = RequestStream(
                    onValue = { value -> PullRequestRefreshSignal.decode(value)?.let { trySend(it) } },
                    // A Success or Interrupt-only Exit (and the session's end) closes normally; anything else is an error
                    // the reads layer ignores, since the stream is optional.
                    onEnd = { exit ->
                        if (exit == null || exit.string("_tag") == "Success" || exitInterruptedOnly(exit)) close()
                        else close(IllegalStateException("Pull request refreshes ended"))
                    },
                )
                try { this@T3Client.send(EffectRpc.request(id, "pullRequests.subscribeRefreshes", PULL_REQUEST_REFRESHES_INPUT)) }
                catch (error: Exception) { requestStreams.remove(id); throw error }
                id
            }
            awaitClose {
                synchronized(lifecycleLock) { if (requestStreams.remove(id) != null) runCatching { this@T3Client.send(EffectRpc.signal("Interrupt", id)) } }
            }
        }.buffer(Channel.CONFLATED)

        override suspend fun postDiff(body: JsonObject): JsonObject {
            val (epoch, environment, base) = synchronized(lifecycleLock) {
                if (!isLive()) throw PrRequestNotSent("Reconnect to load the pull request diff")
                // The live route passed the shared URL policy (and any private-LAN consent) and the identity check.
                Triple(generation, state.value.environment ?: throw PrRequestNotSent(), activeBase ?: throw PrRequestNotSent())
            }
            val reply = try {
                authorizedFetch(environment, "POST", base.resolve(PULL_REQUEST_DIFF_PATH)!!, pullRequestDiffTimeoutMillis, body)
            } catch (error: CancellationException) { throw error }
            catch (failure: HttpFailure) {
                failure.body?.takeIf { failure.status == 503 }?.let { throw PrRpcFailure("pullRequests.diff", it) }
                throw PullRequestReadException(if (failure.status == 401 || failure.status == 403) failure.message ?: PR_DIFF_FAILED else PR_DIFF_FAILED)
            } catch (_: Exception) { throw PullRequestReadException(PR_DIFF_FAILED) }
            synchronized(lifecycleLock) { if (epoch != generation) throw PullRequestReadException("The connection changed; load the diff again") }
            return reply
        }
    }

    private fun pullRequestEnvironment(): PullRequestEnvironment? {
        val environmentId = state.value.environment?.id ?: return null
        return pullRequestEnvironments.getOrPut(environmentId) {
            val transport = PullRequestSocketTransport(environmentId)
            val reads = PullRequestReads(transport, scope, checksSupported = {
                state.value.let { it.environment?.id == environmentId && it.pullRequestChecksSupported }
            })
            PullRequestEnvironment(transport, reads, PullRequestActions(transport, reads))
        }
    }

    /** Caller holds [lifecycleLock]. Reopens watched panels' refreshes and reconciles unknown actions, off the lock. */
    private fun pullRequestSessionLive() {
        val environment = state.value.environment?.id?.let(pullRequestEnvironments::get) ?: return
        scope.launch {
            environment.reads.sessionLive()
            environment.actions.reconcile()
        }
    }

    /** Caller holds [lifecycleLock]. Ends refresh streams and in-flight reads; cached panels stay for the stale view. */
    private fun pullRequestSessionLost() {
        requestStreams.values.toList().also { requestStreams.clear() }.forEach { it.onEnd(null) }
        pullRequestEnvironments.values.forEach { it.reads.sessionLost() }
    }

    private fun forgetPullRequests(which: (String) -> Boolean) {
        pullRequestEnvironments.keys.filter(which).forEach { id ->
            pullRequestEnvironments.remove(id)?.let { it.reads.forget(); it.actions.forget() }
        }
    }

    /**
     * The connected environment's panel for [key], painted from the thread link's snapshot. The same flow comes back
     * while it is collected, so recomposition never restarts its reads. Network reads need `pullRequests` support.
     */
    override fun prPanel(key: PullRequestKey): StateFlow<PrPanelState> {
        val environment = pullRequestEnvironment() ?: return emptyPanel
        val snapshot = state.value.threadPullRequests.firstOrNull { it.key == key }?.snapshot
        return environment.reads.panel(key, snapshot)
    }

    override suspend fun refreshPullRequest(key: PullRequestKey) {
        pullRequestEnvironment()?.reads?.refresh(key)
    }

    override suspend fun loadPullRequestDiff(key: PullRequestKey, cursor: String?): PrDiffPage {
        check(state.value.pullRequestsSupported) { "This server does not offer pull requests" }
        val environment = pullRequestEnvironment() ?: throw PrRequestNotSent("Connect to load the pull request diff")
        return environment.reads.loadDiff(key, cursor)
    }

    override suspend fun pullRequestFilesViewed(key: PullRequestKey): PrFilesViewed {
        check(state.value.pullRequestsSupported) { "This server does not offer pull requests" }
        val environment = pullRequestEnvironment() ?: throw PrRequestNotSent("Connect to load the viewed files")
        return environment.reads.loadFilesViewed(key)
    }

    override suspend fun setPullRequestFileViewed(key: PullRequestKey, path: String, viewed: Boolean) {
        pullRequestWriter().actions.setFileViewed(key, path, viewed)
    }

    override suspend fun runPullRequestAction(key: PullRequestKey, action: PrAction, mergeMethod: PrMergeMethod?) {
        pullRequestWriter().actions.run(key, action, mergeMethod)
    }

    override suspend fun commentOnPullRequest(key: PullRequestKey, body: String) {
        pullRequestWriter().actions.comment(key, body)
    }

    // PR list, artifacts and link reads (wire in T3ClientPullRequests.kt): scoped to the request, never fail the session.
    override suspend fun pullRequestList(query: PrListQuery, cursors: Map<String, String>?, limit: Int): PrListPage =
        decodePrListPage(prBrowse(PR_LIST_TAG, prListPayload(query, cursors, limit)))
    override suspend fun resolvePullRequestLink(link: PrLink): PullRequestKey =
        resolvePrLink(decodePrListPage(prBrowse(PR_LIST_TAG, prLinkPayload(link))), link)
    override suspend fun pullRequestArtifacts(key: PullRequestKey, page: Int, headSha: String?): PrArtifactsPage =
        decodePrArtifactsPage(prBrowse(PR_ARTIFACTS_TAG, prArtifactsPayload(key, page, headSha)))
    override suspend fun pullRequestHtmlArtifact(key: PullRequestKey, number: Int, updatedAt: String, page: Int, headSha: String?): String =
        decodePrHtmlArtifact(prBrowse(PR_ARTIFACTS_TAG, prArtifactsPayload(key, page, headSha, number to updatedAt)))
    private suspend fun prBrowse(tag: String, payload: JsonObject): JsonElement {
        if (!state.value.pullRequestsSupported) throw PullRequestBrowseException(PrBrowseFailure.NotSupported, "This server does not offer pull requests")
        val environment = pullRequestEnvironment() ?: throw PullRequestBrowseException(PrBrowseFailure.Offline, "Connect to read pull requests")
        return prBrowseRead(environment.transport, tag, payload)
    }

    private fun pullRequestWriter(): PullRequestEnvironment {
        val current = state.value
        check(current.pullRequestsSupported) { "This server does not offer pull requests" }
        check(current.canWriteSourceControl) { "This connection cannot change pull requests" }
        if (!current.canWrite) throw PrRequestNotSent("Wait for a fresh connection before changing this pull request")
        return pullRequestEnvironment() ?: throw PrRequestNotSent()
    }

    /** Test hook: whether the connected environment's refresh stream is open. */
    internal val pullRequestStreamOpen: Boolean get() = state.value.environment?.id?.let(pullRequestEnvironments::get)?.reads?.streamOpen == true

    override fun close() {
        disconnectNow(); forgetPullRequests { true }; environmentStates.clear(); retainedRawThreads.clear(); rawShellThreads = emptyList(); shellCheckpoints.clear(); shellResume.forget(null); threadProjections.clear(); boundedEtags.clear()
        // Only this client's own calls and socket end above; a pool shared with the probe, the renewer and sibling clients keeps its warm connections.
        if (ownsPool) CoroutineScope(Dispatchers.IO).launch { http.connectionPool.evictAll() }
    }
}

private const val CREATION_SOURCE = "mobile"
/** T3 mobile's fork title for a new side chat (`useStartSideChat`). */
private const val SIDE_CHAT_TITLE = "Side chat"
private val JSON_MEDIA_TYPE = "application/json".toMediaType()
private const val PULL_REQUEST_DIFF_PATH = "/api/pull-requests/diff"
private const val PR_DIFF_FAILED = "Couldn't load the pull request diff"
/** Error statuses whose small JSON body ([HttpFailure.body]) is read: T3 HttpApi errors carry `{_tag, code, reason}`. */
private val ERROR_BODY_STATUSES = setOf(400, 404, 500, 503)
/** T3 `EnvironmentAuthCredentialFailureReason` values with their own message; others keep the generic 401 text. */
private val KNOWN_CREDENTIAL_FAILURES = setOf("session_expired", "session_revoked")
/** T3 `ORCHESTRATION_PROTOCOL_HEADER`; a required literal on `/api/orchestration` routes (missing: 400). */
internal const val ORCHESTRATION_PROTOCOL_HEADER = "x-t3-orchestration-protocol"
private val ORCHESTRATION_HEADERS = mapOf(ORCHESTRATION_PROTOCOL_HEADER to "2")
/** [body] as text, refused with an [java.io.IOException] past [maxBytes] before it is buffered whole. */
internal fun readCappedBody(body: ResponseBody, maxBytes: Long): String {
    if (body.contentLength() > maxBytes) throw java.io.IOException("Server response too large")
    val source = body.source()
    if (source.request(maxBytes + 1)) throw java.io.IOException("Server response too large")
    return source.buffer.readUtf8()
}
/** The HTTP shell snapshot gives up sooner than a normal request: the socket snapshot is the fallback. */
internal const val SHELL_HTTP_SNAPSHOT_TIMEOUT_MS = 15_000L
/** A larger HTTP shell body is refused before it is buffered; the socket snapshot loads the shell instead. */
internal const val SHELL_HTTP_SNAPSHOT_MAX_BYTES = 16L * 1024 * 1024
/** One older-history page read, like T3's own (6 s) with room for a slow tunnel. */
internal const val HISTORY_PAGE_TIMEOUT_MS = 15_000L
/** Pages one [T3Client.loadEarlierHistory] reads at most while looking for a turn start. */
/** T3 `MAX_AUTO_CONTINUE_HISTORY_PAGES`/`_ITEMS`/`_BYTES`: one Load earlier pages at most this far. */
internal const val MAX_HISTORY_PAGES = 16
internal const val MAX_HISTORY_ITEMS = 4_000
internal const val MAX_HISTORY_BYTES = 8L * 1_048_576
internal const val HISTORY_RECONNECT = "Reconnect to load earlier messages"
internal const val HISTORY_FAILED = "Couldn't load earlier messages"
internal const val HISTORY_NOT_ADVANCED = "History did not advance."
internal const val HISTORY_THREAD_GONE = "This thread is no longer available"

/** The typed error of a failure Exit (`Fail` reason), or null for defects and interruptions. */
internal fun exitFailError(exit: JsonObject): JsonObject? {
    val reasons = when (val cause = exit["cause"]) {
        is JsonArray -> cause.mapNotNull { it as? JsonObject }
        is JsonObject -> listOf(cause)
        else -> emptyList()
    }
    return reasons.firstOrNull { it.string("_tag") == "Fail" }?.get("error") as? JsonObject
}
private const val SKILL_REQUIRES_NEW_TURN = "skill_requires_new_turn"
private const val THREAD_FIND_UNSUPPORTED = "Update T3 Code on this machine to use Find"
internal const val SERVER_UPDATE_CONNECT = "Connect to this machine to check for T3 Code updates."
internal const val SERVER_UPDATE_NOT_SENT = "Wait for a fresh connection to this machine; the update was not sent."
internal const val SERVER_UPDATE_UNKNOWN = "The server did not confirm the update; its outcome is unknown. Reconnect to see its version."
internal const val SERVER_UPDATE_FAILED = "T3 Code could not update on this machine."
/** T3 `managedUpdatesMessage`. */
internal fun managedUpdatesMessage(organization: String) = "$organization manages T3 Code updates."
/** Longest server-written [ClientState.threadError]. */
internal const val MAX_THREAD_ERROR_CHARS = 300
/** Whether a typed thread error means the thread does not exist: the HTTP routes' 404, or the RPC error's encoded cause chain. */
internal fun threadNotFound(error: JsonObject?): Boolean {
    if (error?.string("_tag") == "EnvironmentResourceNotFoundError" || error?.string("reason") == "thread_not_found") return true
    return generateSequence(error?.get("cause") as? JsonObject) { it["cause"] as? JsonObject }.take(8)
        .any { it.string("_tag") == "ProjectionStoreThreadNotFoundError" || it.string("name") == "ProjectionStoreThreadNotFoundError" }
}
enum class SavedThreadStatus { /** No live answer about the thread yet. */ Waiting, /** The live shell or family lists it. */ Confirmed, /** The live server does not have it: deleted, or not available any more. */ Gone }
/** A thread opened on its saved copy before the shell was live ([T3Client.showSavedThread]). Each change is its own instance. */
class SavedThreadOpen(val environmentId: String, val threadId: String, val status: SavedThreadStatus)
/** [ClientState.threadError] when the server gave no reason of its own. */
internal const val THREAD_UNREADABLE = "The server could not read this thread."
/** Shown when the selected thread's data is larger than this app loads (no bounded snapshots yet). */
internal const val THREAD_TOO_LARGE = "This thread is too large to open on mobile yet. Open it in T3 Code on your computer."

/** No pong or frame for this long (two missed 15 s heartbeats) means a timed-out shell refresh sits on a dead link. */
internal const val SHELL_REFRESH_STALE_LINK_MS = 30_000L

/** Server setting `promptSuggestionsEnabled`; only a JSON `true` counts (older servers omit it and lack the method). */
internal fun promptSuggestionsSetting(settings: JsonObject?): Boolean =
    (settings?.get("promptSuggestionsEnabled") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
/** Capability `environment.capabilities.threadGroups`: only a JSON `true` means the server supports thread groups. */
internal fun threadGroupsCapability(config: JsonObject): Boolean =
    ((config["environment"] as? JsonObject)?.get("capabilities") as? JsonObject)?.get("threadGroups").let { it is JsonPrimitive && !it.isString && it.booleanOrNull == true }
/** Setting `settings.threadGroupsEnabled`: only a JSON `true` reveals thread groups. */
internal fun threadGroupsSetting(settings: JsonObject?): Boolean =
    (settings?.get("threadGroupsEnabled") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/** Capability `environment.capabilities.htmlPreviewTheme`: only a JSON `true` means the server has `subscribeHtmlPreviewTheme`. */
internal fun htmlPreviewThemeCapability(config: JsonObject): Boolean =
    ((config["environment"] as? JsonObject)?.get("capabilities") as? JsonObject)?.get("htmlPreviewTheme").let { it is JsonPrimitive && !it.isString && it.booleanOrNull == true }

/** `subscribeHtmlPreviewTheme` payload: `{threadId, theme: {appearance, colors}}` (T3 `HtmlPreviewTheme`). */
internal fun htmlPreviewThemePayload(threadId: String, theme: HtmlPreviewTheme): JsonObject = buildJsonObject {
    put("threadId", threadId)
    put("theme", buildJsonObject {
        put("appearance", theme.appearance)
        put("colors", buildJsonObject { theme.colors.forEach { (name, value) -> put(name, value) } })
    })
}

/** One `orchestration.subscribePromptSuggestion` item; `null`, a malformed item or blank text is no suggestion. */
internal fun promptSuggestion(item: JsonObject): PromptSuggestion? {
    val runId = (item["runId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return null
    val text = (item["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return null
    return PromptSuggestion(runId, text)
}

/** Stable per launch command, so an explicit resend of the same draft names the same first message. */
/**
 * The `answers` object of a `user_input` `runtime-request.respond`, mirroring T3 `buildPendingUserInputAnswers` /
 * `resolvePendingUserInputAnswer`. A non-blank [customAnswers] entry is sent trimmed as the question's literal string (also for
 * multi-select, never mapped to an option) unless the question has `allowCustomAnswer == false` or is a multi-select with
 * wire `required == true` and `minSelections` (selections required). Otherwise the chosen option labels are normalised
 * (offered options only, deduplicated by sent value, in order; an option's `value` is sent exactly, `""` included, and only an
 * absent `value` falls back to the label). A multi-select needs at least `minSelections ?: 1` of them; none answers `[]`
 * unless selections are required or `required == true`, and more than `maxSelections` is an [IllegalArgumentException] even for
 * an optional question, so picks are never dropped silently. An optional (`required == false`) free-text question with no options
 * answers `""`. A question with no answer is omitted when `required == false`, else [IllegalArgumentException] before anything is sent.
 */
internal fun userInputAnswers(questions: List<JsonObject>, answers: Map<String, List<String>>, customAnswers: Map<String, String>): JsonObject = buildJsonObject {
    questions.forEach { q ->
        val id = q.string("id")
        val options = q.objects("options")
        val multiple = q["multiSelect"]?.jsonPrimitive?.booleanOrNull == true
        val required = q["required"]?.jsonPrimitive?.booleanOrNull
        val minSelections = q["minSelections"]?.jsonPrimitive?.intOrNull
        val selectionsRequired = multiple && required == true && minSelections != null
        val maxSelections = q["maxSelections"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
        val custom = customAnswers[id]?.trim().orEmpty()
            .takeIf { it.isNotEmpty() && q["allowCustomAnswer"]?.jsonPrimitive?.booleanOrNull != false }
        val selected = (answers[id].orEmpty()).mapNotNull { label ->
            options.firstOrNull { it.string("label").trim() == label.trim() }?.let { option ->
                val value = option["value"]?.jsonPrimitive?.takeIf { it.isString }?.content
                value ?: label.trim()
            }
        }.distinct()
        require(!multiple || (custom != null && !selectionsRequired) || maxSelections == null || selected.size <= maxSelections) { "Choose up to $maxSelections" }
        val answer: JsonElement? = when {
            custom != null && !selectionsRequired -> JsonPrimitive(custom)
            required == false && options.isEmpty() -> JsonPrimitive("")
            multiple -> when {
                selected.isEmpty() -> if (selectionsRequired || required == true) null else JsonArray(emptyList())
                selected.size >= (minSelections ?: 1) -> JsonArray(selected.map(::JsonPrimitive))
                else -> null
            }
            else -> selected.firstOrNull()?.let(::JsonPrimitive)
        }
        if (answer != null) put(id, answer) else require(required == false) { "Answer each required question" }
    }
}
internal fun initialMessageId(commandId: String): String = UUID.nameUUIDFromBytes("$commandId:initial-message".toByteArray()).toString()

private val worktreeBranchRandom = java.security.SecureRandom()

/** T3 shared `buildTemporaryWorktreeBranchName`: `t3/` plus 4 random bytes as lowercase hex. */
internal fun temporaryWorktreeBranchName(): String =
    "t3/" + ByteArray(4).also(worktreeBranchRandom::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * `launchThread` `workspaceStrategy`: [ThreadEnvMode.Local] runs in the project root; [ThreadEnvMode.Worktree] asks the
 * server for a new worktree from `HEAD` on a temporary branch. `startFromOrigin` and `repositories` are omitted so the
 * server decides (T3 web new-thread flow).
 */
internal fun workspaceStrategyJson(mode: ThreadEnvMode): JsonObject = when (mode) {
    ThreadEnvMode.Local -> buildJsonObject { put("type", "root") }
    ThreadEnvMode.Worktree -> buildJsonObject { put("type", "worktree"); put("baseRef", "HEAD"); put("branch", temporaryWorktreeBranchName()) }
}

/** T3 client-runtime `deriveThreadTitleSeed`: whitespace-normalized, at most 50 code points plus "...". */
internal fun threadTitleSeed(text: String, maxLength: Int = 50): String {
    val normalized = text.trim().replace(Regex("\\s+"), " ")
    if (normalized.isEmpty()) return "New thread"
    val count = normalized.codePointCount(0, normalized.length)
    if (count <= maxLength) return normalized
    return normalized.substring(0, normalized.offsetByCodePoints(0, maxLength)) + "..."
}

/** Policy applies before every environment request; redirects remain disabled on the HTTP client. */
internal fun validatedEnvironmentUrl(value: String, allowInsecureHttp: Boolean = false): HttpUrl {
    val target = try { value.toHttpUrl() } catch (_: Exception) { throw PairingException("Invalid environment address") }
    if (target.username.isNotEmpty() || target.password.isNotEmpty()) throw PairingException("Credentials in URL authority are unsupported")
    if (target.isHttps) return target
    if (target.host in setOf("localhost", "127.0.0.1", "::1")) return target
    val literalHost = try { java.net.URI(value).host } catch (_: Exception) { null }
    if (literalHost == target.host && isPrivateLanAddress(target.host)) {
        if (allowInsecureHttp) return target
        throw PairingException("This link uses unencrypted HTTP. Enable private LAN HTTP for this environment or use SSH/HTTPS.")
    }
    throw PairingException("Use HTTPS or SSH for remote environments. HTTP is only allowed for private LAN IP addresses with explicit consent.")
}
