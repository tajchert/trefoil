package com.tajchert.trefoil

import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.T3Client
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * How long the app is without a connection in the cases a phone meets every day, against fixture hosts on loopback. Virtual
 * time follows real time here, so each time is what a user would wait, plus the network's round trips. Without
 * `-Ptrefoil.perf` each case is one smoke pass that only checks that it recovers; with it, the median of several runs is
 * printed and goes to `build/perf/reconnect-timing.txt`. No time is asserted: the rules behind them have their own tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ReconnectTimingTest {
    private val hosts = mutableListOf<Host>()
    private val models = mutableListOf<TrefoilViewModel>()

    @After fun tearDown() {
        models.forEach { it.viewModelScope.cancel(); it.client().close() }
        hosts.forEach { runCatching { it.server.shutdown() } }
    }

    /** A fixture host. Its open sockets die with [loseSockets]; while [gone], it answers nothing at all. */
    private inner class Host {
        val server = MockWebServer().also { hosts += this }
        private val live = CopyOnWriteArrayList<WebSocket>()
        @Volatile var gone = false
        @Volatile var upgrades = 0
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        gone -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                        path == "/.well-known/t3/environment" -> json("""{"environmentId":"env-1","label":"Fixture","orchestrationProtocolVersion":2}""")
                        path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")
                        path.startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(listener)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
        }
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        private val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { live += webSocket; upgrades++ }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !in live) return
                val parsed = Json.parseToJsonElement(text)
                for (frame in (parsed as? JsonArray)?.map { it.jsonObject } ?: listOf(parsed.jsonObject)) {
                    val id = frame["id"]?.jsonPrimitive?.content
                    when (frame["_tag"]?.jsonPrimitive?.content) {
                        "Ping" -> webSocket.send("""{"_tag":"Pong"}""")
                        "Request" -> when (frame["tag"]?.jsonPrimitive?.content) {
                            "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
                            "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
                        }
                    }
                }
            }
        }
        val url: String get() = server.url("/").toString()
        /** The open sockets stay open but deliver nothing more, as after the phone left their network. */
        fun loseSockets() = live.clear()
        /** The host closes its sockets, as when it restarts. */
        fun dropSockets() = live.toList().forEach { it.close(1001, null) }
    }

    private fun field(name: String) = TrefoilViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun TrefoilViewModel.client() = field("client").get(this) as T3Client

    private var realAt = System.nanoTime()
    /** Runs the main looper, its clock following the real one, until [done]. */
    private fun follow(stuck: () -> String = { "" }, done: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        realAt = System.nanoTime()
        while (!done()) {
            if (System.nanoTime() >= deadline) fail("Recovers within a minute ${stuck()}")
            Thread.sleep(2)
            val now = System.nanoTime(); val passed = (now - realAt) / 1_000_000
            realAt += passed * 1_000_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(passed))
        }
    }
    /** Lets [millis] of the app's time pass quickly, with enough real time for the host to answer its pings. */
    private fun pass(millis: Long) = repeat((millis / 100).toInt()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)); Thread.sleep(3) }

    private fun connected(paired: Host, vararg learned: Pair<RouteKind, Host>): Pair<TrefoilViewModel, SavedEnvironment> {
        val model = TrefoilViewModel(RuntimeEnvironment.getApplication()).also { models += it }
        follow { (field("initialized").get(model) as Deferred<*>).isCompleted }
        val environment = SavedEnvironment("env-1", "Fixture", paired.url, "fixture", allowInsecureHttp = true,
            routes = learned.map { (kind, host) -> EnvironmentRoute(kind, host.url, RouteSource.Learned) })
        @Suppress("UNCHECKED_CAST")
        (field("_environments").get(model) as MutableStateFlow<List<SavedEnvironment>>).value = listOf(environment)
        model.onDefaultNetwork(1)
        model.connect(environment)
        follow({ "connection=${model.state.value.connection} error=${model.state.value.error} shellLive=${model.state.value.shellLive} working=${model.working.value}" }) { model.live() }
        return model to environment
    }
    private fun TrefoilViewModel.live() = state.value.connection == ConnectionStatus.Connected && state.value.shellLive && !working.value

    private fun measure(name: String, run: () -> Long) {
        if (System.getProperty("trefoil.perf") != "true") { run(); return }
        val times = List(3) { run() }
        val line = "RECONNECT $name: ${times.sorted()[times.size / 2]} ms $times"
        println(line)
        java.io.File("build/perf").apply { mkdirs() }.resolve("reconnect-timing.txt").appendText(line + "\n")
    }
    private fun TrefoilViewModel.timeUntilLiveOn(host: Host, event: () -> Unit): Long {
        val before = host.upgrades
        val started = System.nanoTime()
        event()
        follow({ "connection=${state.value.connection} error=${state.value.error} shellLive=${state.value.shellLive} working=${working.value} upgrades=$before->${host.upgrades}" }) { host.upgrades > before && live() }
        return (System.nanoTime() - started) / 1_000_000
    }

    @Test fun networkChangeWithADeadSocketAndALiveHost() = measure("network change, dead socket, live host") {
        val host = Host(); val (model, _) = connected(host)
        host.loseSockets()
        model.timeUntilLiveOn(host) { model.onDefaultNetwork(2) }
    }

    @Test fun networkChangeThatLeavesTheActiveRouteBehind() = measure("network change, active LAN route gone, other route answers") {
        val lan = Host(); val public = Host(); val (model, _) = connected(lan, RouteKind.Public to public)
        assertEquals(0, public.upgrades)
        lan.gone = true; lan.loseSockets()
        model.timeUntilLiveOn(public) { model.onDefaultNetwork(2) }
    }

    @Test fun dropAfterAStableConnection() = measure("drop after a stable connection") {
        val host = Host(); val (model, _) = connected(host)
        pass(31_000)
        assertTrue(model.live())
        model.timeUntilLiveOn(host) { host.dropSockets() }
    }

    @Test fun reconnectBesideASilentBetterAddress() = measure("reconnect with a silent better address") {
        val lan = Host().apply { gone = true }; val public = Host()
        val (model, environment) = connected(lan, RouteKind.Public to public)
        model.timeUntilLiveOn(public) { model.connect(environment) }
    }
}
