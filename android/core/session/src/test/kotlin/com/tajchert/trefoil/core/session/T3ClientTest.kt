package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.TimeUnit

class T3ClientTest {
 /** A hang fails in seconds instead of parking the test worker. */
 @get:Rule val timeout: Timeout = Timeout.seconds(30)
 private fun T3Client.derivedHttp() = T3Client::class.java.getDeclaredField("http").apply { isAccessible = true }.get(this) as OkHttpClient

 @Test fun sharedHttpKeepsThePoolAndClosingASiblingLeavesItWarm() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
   val shared = OkHttpClient()
   val client = T3Client(scope, http = shared); val sibling = T3Client(scope, http = shared)
   try {
     val http = client.derivedHttp()
     assertSame(shared.connectionPool, http.connectionPool)
     assertSame(shared.connectionPool, sibling.derivedHttp().connectionPool)
     assertFalse(http.followRedirects); assertFalse(http.followSslRedirects)
     assertTrue("The shared client itself is left as it was", shared.followRedirects)
     repeat(2) { server.enqueue(MockResponse().setBody("ok")) }
     http.newCall(Request.Builder().url(server.url("/a")).build()).execute().use { it.body!!.string() }
     assertEquals(0, server.takeRequest().sequenceNumber)
     sibling.close()
     assertEquals("Closing a sibling keeps the shared pool's warm connection", 1, shared.connectionPool.idleConnectionCount())
     http.newCall(Request.Builder().url(server.url("/b")).build()).execute().use { it.body!!.string() }
     assertEquals("Second request reuses the pooled connection", 1, server.takeRequest().sequenceNumber)
   } finally { client.close(); scope.cancel(); shared.connectionPool.evictAll(); server.shutdown() }
 }

 @Test fun privatePoolIsEvictedOnClose() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
   val client = T3Client(scope)
   try {
     server.enqueue(MockResponse().setBody("ok"))
     val http = client.derivedHttp()
     http.newCall(Request.Builder().url(server.url("/a")).build()).execute().use { it.body!!.string() }
     assertEquals(1, http.connectionPool.idleConnectionCount())
     client.close()
     assertEquals(0, http.connectionPool.idleConnectionCount())
   } finally { scope.cancel(); server.shutdown() }
 }

 @Test fun cancellationDuringConfigurationClosesSession() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
   val client = T3Client(scope)
   val requested = CompletableDeferred<Unit>()
   server.enqueue(json(descriptor))
   server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}"""))
   server.enqueue(json("""{"ticket":"fixture-ticket"}"""))
   server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
     override fun onMessage(webSocket: WebSocket, text: String) { if (text.contains("subscribeServerConfig")) requested.complete(Unit) }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
   }))
   try {
     val attempt = launch { client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "fixture-token")) }
     withTimeout(5000) { requested.await() }
     attempt.cancelAndJoin()
     assertEquals(ConnectionStatus.Disconnected, client.state.value.connection)
     assertFalse(client.state.value.canWrite)
   } finally { client.close(); scope.cancel(); server.shutdown() }
 }

 @Test fun configurationTimeoutClosesSessionAndReportsFailure() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
   val client = T3Client(scope, requestTimeoutMillis = 100)
   server.enqueue(json(descriptor))
   server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}"""))
   server.enqueue(json("""{"ticket":"fixture-ticket"}"""))
   server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
   }))
   try {
     try { client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "fixture-token")); fail("A configuration timeout must fail") }
     catch (error: PairingException) { assertTrue(error.message.orEmpty().contains("timed out")) }
     assertEquals(ConnectionStatus.Error, client.state.value.connection)
     assertFalse(client.state.value.canWrite)
     assertTrue(client.state.value.error.orEmpty().contains("timed out"))
   } finally { client.close(); scope.cancel(); runCatching { server.shutdown() } }
 }

 private val descriptor = """{"environmentId":"env-1","label":"Test","orchestrationProtocolVersion":2,"capabilities":{}}"""
 private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
 @Test fun privateLanHttpRequiresOptInAndNeverAllowsPublicHosts() = runBlocking {
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   try {
     try { client.pair("http://192.168.1.20:3773/pair#token=fixture-token", "Phone"); fail("Consent required before any request") }
     catch (error: PairingException) { assertTrue(error.message.orEmpty().contains("unencrypted HTTP")); assertFalse(error.message.orEmpty().contains("fixture-token")) }
     val savedLan = SavedEnvironment("fixture", "Test", "http://192.168.1.20/", "fixture-token", allowInsecureHttp = true)
     assertEquals("192.168.1.20", validatedEnvironmentUrl(savedLan.baseUrl, savedLan.allowInsecureHttp).host)
     try { validatedEnvironmentUrl(savedLan.baseUrl, savedLan.copy(allowInsecureHttp = false).allowInsecureHttp); fail("Saved LAN flag is required") } catch (_: PairingException) { }
     listOf("http://8.8.8.8/", "http://192.168.1.20.example.test/", "http://169.254.1.1/", "http://100.64.1.1/", "http://010.0.0.1/", "http://10.1/", "http://%31%30.0.0.1/").forEach {
       try { validatedEnvironmentUrl(it, true); fail("Public or ambiguous HTTP must fail") } catch (_: PairingException) { }
     }
     assertTrue(validatedEnvironmentUrl("https://example.test/", false).isHttps)
     try { client.connect(SavedEnvironment("fixture", "Test", "http://8.8.8.8/", "fixture-token", allowInsecureHttp = true)); fail("Saved flag cannot allow public HTTP") } catch (_: PairingException) { }
   } finally { client.close(); scope.cancel() }
 }
 @Test fun loopbackNeedsNoConsentAndServerResponsesAreSanitized() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"access_token":"fixture-token","token_type":"Bearer"}"""))
     val saved = client.pair(server.url("/pair#token=fixture-bootstrap").toString(), "Phone", true)
     // Loopback requires no exception and does not persist an unnecessary LAN permission.
     assertFalse(saved.allowInsecureHttp)
     server.enqueue(json(descriptor)); server.enqueue(json("invalid fixture-sensitive-response"))
     try { client.pair(server.url("/pair#token=fixture-bootstrap").toString(), "Phone"); fail("Invalid response") }
     catch (error: PairingException) { assertFalse(error.message.orEmpty().contains("fixture-sensitive-response")) }
   } finally { client.close(); scope.cancel(); server.shutdown() }
 }
 @Test fun exchangesOnlyBootstrapAndRejectsRedirect() = runBlocking {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"access_token":"bearer-secret","token_type":"Bearer"}"""))
     val saved = client.pair(server.url("/pair#token=bootstrap-secret").toString(), "Phone")
     assertEquals("bearer-secret", saved.accessToken); assertFalse(saved.baseUrl.contains("secret"))
     assertEquals("/.well-known/t3/environment", server.takeRequest().path)
     val exchange = server.takeRequest(); assertEquals("/oauth/token", exchange.path)
     assertTrue(exchange.body.readUtf8().contains("subject_token=bootstrap-secret"))
     server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.invalid/"))
     try { client.pair(server.url("/pair#token=secret").toString(), "Phone"); fail("Redirect must fail") } catch (_: PairingException) { }
     assertEquals(3, server.requestCount)
   } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
 }
 @Test fun rejectsRemoteHttpAndIncompatibleProtocolBeforeTokenExchange() = runBlocking {
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val server = MockWebServer(); server.start()
   try {
     try { client.pair("http://remote.example/pair#token=secret", "Phone"); fail("TLS required") } catch (_: IllegalArgumentException) { }
     server.enqueue(json("""{"environmentId":"env","orchestrationProtocolVersion":1}"""))
     try { client.pair(server.url("/pair#token=secret").toString(), "Phone"); fail("Protocol must fail") } catch (_: IllegalArgumentException) { }
     assertEquals(1, server.requestCount)
   } finally { client.disconnect(); scope.cancel(); server.shutdown() }
 }
 @Test fun newerEventKeepsWritesDisabledUntilItsRefreshCompletes() = runBlocking {
   val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val websocket = CompletableDeferred<WebSocket>(); val threadStream = CompletableDeferred<String>()
   val reads = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val projection = """{"thread":{"id":"t"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
   val listener = object : WebSocketListener() {
     override fun onOpen(webSocket: WebSocket, response: Response) { websocket.complete(webSocket) }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
       val id = frame.string("id")
       when (frame.string("tag")) {
         "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"providers":[]}}}""")
         "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
         "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
         "orchestration.subscribeThread" -> { threadStream.complete(id); webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":$projection},{"kind":"event","sequence":0,"event":{"type":"future.additive"}},{"kind":"synchronized"}]}""") }
         "orchestration.getThreadProjection" -> reads.trySend(id)
       }
     }
   }
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite } }; client.selectThread("t")
     val socket = websocket.await(); val stream = threadStream.await()
     val replayRead = withTimeout(5000) { reads.receive() }; assertFalse(client.state.value.canWrite)
     socket.send("""{"_tag":"Exit","requestId":"$replayRead","exit":{"_tag":"Success","value":$projection}}""")
     withTimeout(5000) { client.state.first { it.canWrite } }
     fun event(sequence: Int) { socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[{"kind":"event","sequence":$sequence,"event":{"type":"future.additive"}}]}""") }
     fun complete(id: String) { socket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$projection}}""") }
     event(1); val first = withTimeout(5000) { reads.receive() }; assertFalse(client.state.value.canWrite)
     event(2)
     // The next ping is processed after event 2 on the ordered WebSocket input.
     socket.send("""{"_tag":"Pong"}""")
     delay(100)
     complete(first)
     val second = withTimeout(5000) { reads.receive() }; assertFalse(client.state.value.canWrite)
     complete(second); withTimeout(5000) { client.state.first { it.canWrite } }; Unit
   } finally { client.disconnect(); scope.cancel(); server.shutdown() }
 }
 @Test fun writeDuringEventRefreshWaitsForFreshProjectionAndSendsOnce() = runBlocking {
   val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val websocket = CompletableDeferred<WebSocket>(); val threadStream = CompletableDeferred<String>()
   val reads = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val dispatched = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val projection = """{"thread":{"id":"t"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
   val listener = object : WebSocketListener() {
     override fun onOpen(webSocket: WebSocket, response: Response) { websocket.complete(webSocket) }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
       val id = frame.string("id")
       when (frame.string("tag")) {
         "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"providers":[]}}}""")
         "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
         "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
         "orchestration.subscribeThread" -> { threadStream.complete(id); webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":$projection},{"kind":"synchronized"}]}""") }
         "orchestration.getThreadProjection" -> reads.trySend(id)
         "orchestration.dispatchCommand" -> { dispatched.trySend(frame.obj("payload").string("type")); webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":9}}}""") }
       }
     }
   }
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite } }; client.selectThread("t")
     val socket = websocket.await(); val stream = threadStream.await()
     withTimeout(5000) { client.state.first { it.canWrite && it.selectedThreadId == "t" } }
     // An agent event makes the projection stale; the shell (and so new threads) stays writable.
     socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[{"kind":"event","sequence":1,"event":{"type":"future.additive"}}]}""")
     val read = withTimeout(5000) { reads.receive() }
     assertFalse(client.state.value.canWrite); assertTrue(client.state.value.canWriteThreads)
     val send = scope.async { client.sendMessage("fixture") }
     delay(200)
     assertTrue("nothing is sent against a stale projection", dispatched.tryReceive().isFailure)
     socket.send("""{"_tag":"Exit","requestId":"$read","exit":{"_tag":"Success","value":$projection}}""")
     withTimeout(5000) { send.await() }
     assertEquals("message.dispatch", dispatched.tryReceive().getOrNull())
     delay(100); assertTrue("sent exactly once", dispatched.tryReceive().isFailure)
   } finally { client.disconnect(); scope.cancel(); server.shutdown() }
 }
 @Test fun writeWaitingForRefreshFailsWithoutSendingWhenConnectionDrops() = runBlocking {
   val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val websocket = CompletableDeferred<WebSocket>(); val threadStream = CompletableDeferred<String>()
   val reads = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val dispatched = java.util.concurrent.atomic.AtomicInteger()
   val projection = """{"thread":{"id":"t"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
   val listener = object : WebSocketListener() {
     override fun onOpen(webSocket: WebSocket, response: Response) { websocket.complete(webSocket) }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
       val id = frame.string("id")
       when (frame.string("tag")) {
         "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"providers":[]}}}""")
         "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
         "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
         "orchestration.subscribeThread" -> { threadStream.complete(id); webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":$projection},{"kind":"synchronized"}]}""") }
         "orchestration.getThreadProjection" -> reads.trySend(id)
         "orchestration.dispatchCommand" -> dispatched.incrementAndGet()
       }
     }
   }
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite } }; client.selectThread("t")
     val socket = websocket.await(); val stream = threadStream.await()
     withTimeout(5000) { client.state.first { it.canWrite && it.selectedThreadId == "t" } }
     socket.send("""{"_tag":"Chunk","requestId":"$stream","values":[{"kind":"event","sequence":1,"event":{"type":"future.additive"}}]}""")
     withTimeout(5000) { reads.receive() }
     val send = scope.async { runCatching { client.sendMessage("fixture") } }
     delay(200)
     socket.close(1001, "fixture drop")
     assertTrue(withTimeout(5000) { send.await() }.isFailure)
     delay(100); assertEquals(0, dispatched.get())
   } finally { client.disconnect(); scope.cancel(); server.shutdown() }
 }
 @Test fun streamsFullProjectionAcknowledgesAndDoesNotReplayMutation() = runBlocking {
   val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val mutations = mutableListOf<JsonObject>(); val acks = mutableListOf<String>()
   var ws: WebSocket? = null
   val listener = object : WebSocketListener() {
     override fun onOpen(webSocket: WebSocket, response: Response) { ws = webSocket }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val request = EffectRpc.decode(text).single()
       if (request.string("_tag") == "Ack") { synchronized(acks) { acks.add(request.string("requestId")) }; return }
       if (request.string("_tag") != "Request") return
       val id = request.string("id")
       fun chunk(value: String) { webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
       when (request.string("tag")) {
         "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"providers":[{"instanceId":"codex","driver":"codex","displayName":"Fixture Codex","accentColor":"#123456","enabled":true,"models":[{"slug":"test","name":"Test"}]},{"instanceId":"historical-account","driver":"claudeAgent","displayName":"Previous account","enabled":false,"models":[{"slug":"hidden","name":"Hidden"}]}]}}}""")
         "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[{"instanceId":"codex","driver":"codex","displayName":"Fixture Codex","accentColor":"#123456","enabled":true,"models":[{"slug":"test","name":"Test"}]},{"instanceId":"historical-account","driver":"claudeAgent","displayName":"Previous account","enabled":false,"models":[{"slug":"hidden","name":"Hidden"}]}]}}]}""")
         "orchestration.subscribeShell" -> chunk("""{"kind":"snapshot","snapshot":{"snapshotSequence":1,"projects":[{"id":"p","title":"Project","workspaceRoot":"/tmp/p"}],"threads":[{"id":"t","projectId":"p","title":"Thread","status":"idle"}],"archivedThreads":[]}}, {"kind":"synchronized"}""")
         "orchestration.subscribeThread" -> chunk("""{"kind":"snapshot","snapshotSequence":2,"projection":{"thread":{"id":"t"},"runs":[{"id":"run","status":"waiting","requestedAt":"2026-11-06T10:00:00Z","activeAttemptId":"attempt"}],"attempts":[{"id":"attempt","runId":"run","status":"running","attemptOrdinal":1,"reason":"initial"}],"messages":[{"id":"m","role":"assistant","text":"Hello","streaming":true}],"turnItems":[{"id":"item","type":"user_input_request","requestId":"optional","questions":[{"id":"q","question":"Optional?","options":[],"required":false}]},{"id":"typed-item","type":"user_input_request","requestId":"typed","questions":[{"id":"pick","question":"Pick","options":[{"label":"Yes","value":"y"}],"allowCustomAnswer":false},{"id":"many","question":"Many","options":[{"label":"A"},{"label":"B"}],"multiSelect":true,"minSelections":2,"required":true},{"id":"free","question":"Free","options":[{"label":"Ok","value":"ok"}]}]}],"runtimeRequests":[{"id":"optional","kind":"user_input","status":"pending","responseCapability":{"type":"live"}},{"id":"typed","kind":"user_input","status":"pending","responseCapability":{"type":"live"}},{"id":"unsupported","kind":"auth_refresh","status":"pending","responseCapability":{"type":"not_resumable"}}]}}, {"kind":"synchronized"}""")
         "orchestration.dispatchCommand" -> { synchronized(mutations) { mutations.add(request.obj("payload")) }
           if (request.obj("payload").string("type") == "runtime-request.respond") webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"sequence":3}}}""")
           else webSocket.close(1000, "disconnect before receipt") }
       }
     }
   }
   fun enqueueConnect() {
     server.enqueue(json(descriptor))
     server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}"""))
     server.enqueue(json("""{"ticket":"ticket-secret"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
   }
   try {
     enqueueConnect()
     val env = SavedEnvironment("env-1", "Test", server.url("/").toString(), "bearer-secret")
     client.connect(env)
     withTimeout(5_000) { client.state.first { it.canWrite } }
     client.selectThread("t")
     val ready = withTimeout(5_000) { client.state.first { it.canWrite && it.messages.isNotEmpty() } }
     assertEquals("Hello", ready.messages.single().text); assertEquals("run", ready.activeRunId)
     assertEquals(listOf("codex", "historical-account"), ready.providers.map { it.instanceId })
     assertEquals("Fixture Codex", ready.providers.first().displayName)
     assertEquals("#123456", ready.providers.first().accentColor)
     assertFalse(ready.providers.last().enabled)
     assertEquals(listOf("test"), ready.models.map { it.model })
     assertEquals("2026-11-06T10:00:00Z", ready.runs.single().requestedAt)
     assertEquals("attempt", ready.attempts.single().id)
     assertFalse(ready.requests.first { it.id == "optional" }.questions.single().required)
     assertTrue(ready.requests.first { it.id == "optional" }.canApprove)
     assertFalse(ready.requests.first { it.id == "unsupported" }.canApprove)
     try { client.respond("unsupported", "accept"); fail("Unsupported request must fail") } catch (_: IllegalStateException) { }
     client.respond("optional", "", emptyMap())
     assertEquals("", mutations.single().obj("answers").string("q"))
     val typed = ready.requests.first { it.id == "typed" }.questions
     assertEquals(listOf(false, true, true), typed.map { it.allowCustom })
     assertEquals(listOf<Int?>(null, 2, null), typed.map { it.minSelections })
     // Validation failures send nothing: a required question without a usable answer, too few selections for minSelections.
     try { client.answer("typed", mapOf("many" to listOf("A", "B")), mapOf("pick" to "typed")); fail("Custom text cannot answer allowCustomAnswer=false") } catch (_: IllegalArgumentException) { }
     try { client.answer("typed", mapOf("pick" to listOf("Yes"), "many" to listOf("A")), mapOf("many" to "typed")); fail("Custom text cannot answer a selection-required multi-select") } catch (_: IllegalArgumentException) { }
     assertEquals(1, mutations.size)
     client.answer("typed", mapOf("pick" to listOf("Yes"), "many" to listOf("A", "B")), mapOf("free" to "  Ok  ", "pick" to "ignored"))
     val sent = mutations.last().obj("answers")
     assertEquals("y", sent.string("pick"))
     assertEquals(listOf("A", "B"), sent.getValue("many").jsonArray.map { it.jsonPrimitive.content })
     assertEquals("Ok", sent.string("free"))
     assertEquals(2, mutations.size)
     try { client.sendMessage("next"); fail("Uncertain mutation must fail explicitly") } catch (_: IllegalStateException) { }
     assertFalse(client.state.value.canWrite)
     assertEquals("queue_after_active", mutations.last().obj("dispatchMode").string("type"))
     assertTrue(mutations.last().string("commandId").isNotBlank())
     enqueueConnect(); client.reconnect(); withTimeout(5_000) { client.state.first { it.canWrite } }
     assertEquals(3, mutations.size)
     assertTrue(synchronized(acks) { acks.size >= 2 })
     val requests = (1..8).mapNotNull { server.takeRequest(1, TimeUnit.SECONDS) }
     assertTrue(requests.any { it.path?.startsWith("/ws?wsTicket=ticket-secret&orchestrationProtocol=2") == true })
     assertTrue(requests.filter { it.path?.contains("websocket-ticket") == true }.all { it.getHeader("Authorization") == "Bearer bearer-secret" })
     client.forgetEnvironment()
     assertNull(client.state.value.environment)
     assertFalse(client.state.value.canWrite)
     assertTrue(client.state.value.messages.isEmpty())
     assertTrue(client.state.value.runs.isEmpty())
     assertTrue(client.state.value.attempts.isEmpty())
     assertTrue(client.state.value.providers.isEmpty())
   } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
 }
 /** Connects to a fixture server that answers `Ping` with `Pong` only when [answerPings]. */
 private suspend fun linkCheck(answerPings: Boolean, check: suspend (T3Client) -> Unit) {
   val server = MockWebServer(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val listener = object : WebSocketListener() {
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val frame = EffectRpc.decode(text).single()
       if (frame.string("_tag") == "Ping") { if (answerPings) webSocket.send("""{"_tag":"Pong"}"""); return }
       if (frame.string("_tag") != "Request") return
       val id = frame.string("id")
       when (frame.string("tag")) {
         "server.getConfig" -> webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":{"providers":[]}}}""")
         "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[]}}]}""")
         "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
       }
     }
   }
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite } }
     check(client)
   } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
 }

 @Test fun linkCheckPassesWhenThePongArrives() = runBlocking {
   linkCheck(answerPings = true) { client ->
     assertTrue(client.verifyLink(5_000))
     assertEquals(ConnectionStatus.Connected, client.state.value.connection)
     assertTrue(client.state.value.canWrite)
   }
 }

 @Test fun silentLinkFailsTheConnectionWithWritesDisabled() = runBlocking {
   linkCheck(answerPings = false) { client ->
     assertFalse(client.verifyLink(300))
     assertEquals(ConnectionStatus.Error, client.state.value.connection)
     assertFalse(client.state.value.canWrite)
     assertNull(client.state.value.activeRoute)
     assertTrue(client.state.value.error.orEmpty().contains("uncertain"))
     assertFalse("nothing left to verify", client.verifyLink(300))
   }
 }

 @Test fun threadGroupsFollowCapabilitySettingAndBlankWhileOff() = runBlocking {
   val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
   val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
   val connections = kotlinx.coroutines.channels.Channel<Triple<WebSocket, String, String>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val shellAfterSequences = kotlinx.coroutines.channels.Channel<Long?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
   val threadGroupsEnabled = java.util.concurrent.atomic.AtomicBoolean(false)
   val expectResumeOnly = java.util.concurrent.atomic.AtomicBoolean(false)
   val listener = object : WebSocketListener() {
     private var configId: String? = null
     private var socketRef: WebSocket? = null
     override fun onOpen(webSocket: WebSocket, response: Response) { socketRef = webSocket }
     override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
     override fun onMessage(webSocket: WebSocket, text: String) {
       val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
       val id = frame.string("id")
       when (frame.string("tag")) {
         "subscribeServerConfig" -> {
           configId = id
           webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"environment":{"environmentId":"env-1","serverVersion":"1.2.3","databaseMigration":40,"capabilities":{"threadGroups":true}},"settings":{"threadGroupsEnabled":${threadGroupsEnabled.get()}},"providers":[]}}]}""")
         }
         "orchestration.subscribeShell" -> {
           val afterSeq = (frame.obj("payload")["afterSequence"] as? JsonPrimitive)?.longOrNull
           shellAfterSequences.trySend(afterSeq)
           connections.trySend(Triple(socketRef ?: webSocket, configId!!, id))
           if (expectResumeOnly.get()) {
             if (afterSeq == null) fail("Expected afterSequence on resume, got null")
             webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"thread.patched","sequence":13,"location":"active","threadId":"t2","patch":{"title":"Two patched","group":{"id":"g2","name":"Second"}}},{"kind":"synchronized","throughSequence":14}]}""")
           } else {
             webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":[{"id":"p","title":"P","workspaceRoot":"/w"}],"threads":[{"id":"t1","projectId":"p","title":"One","group":{"id":"g1","name":"Launch"}},{"id":"t2","projectId":"p","title":"Two","group":{"id":"g1","name":"Launch"}},{"id":"t3","projectId":"p","title":"Three"}]}},{"kind":"synchronized"}]}""")
           }
         }
       }
     }
   }
   try {
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite } }
     assertNull(withTimeout(5000) { shellAfterSequences.receive() })
     val (ws, cfgId, shellId) = withTimeout(5000) { connections.receive() }
     assertTrue(client.state.value.threadGroupsSupported)
     assertFalse(client.state.value.threadGroupsEnabled)
     assertEquals(listOf<ThreadGroup?>(null, null, null), client.state.value.threads.map { it.group })

     // A patch arriving while off is retained and revealed when the setting turns on.
     ws.send("""{"_tag":"Chunk","requestId":"$shellId","values":[{"kind":"thread.patched","sequence":11,"location":"active","threadId":"t3","patch":{"group":{"id":"g1","name":"Launch"}}}]}""")
     withTimeout(5000) { while (client.shellCacheEntry("env-1")?.cursor?.sequence != 11L) yield() }
     assertEquals(listOf<ThreadGroup?>(null, null, null), client.state.value.threads.map { it.group })

     ws.send("""{"_tag":"Chunk","requestId":"$cfgId","values":[{"version":1,"type":"settingsUpdated","payload":{"settings":{"threadGroupsEnabled":true}}}]}""")
     withTimeout(5000) { client.state.first { it.threadGroupsEnabled } }
     val expectedGroup = ThreadGroup("g1", "Launch")
     assertEquals(listOf<ThreadGroup?>(expectedGroup, expectedGroup, expectedGroup), client.state.value.threads.map { it.group })

     // Sparse patch clears and sets group while enabled.
     ws.send("""{"_tag":"Chunk","requestId":"$shellId","values":[{"kind":"thread.patched","sequence":12,"location":"active","threadId":"t3","patch":{"group":null}}]}""")
     withTimeout(5000) { client.state.first { s -> s.threads.first { it.id == "t3" }.group == null } }

     // A live config snapshot also toggles threadGroupsEnabled and blanks/reveals groups.
     ws.send("""{"_tag":"Chunk","requestId":"$cfgId","values":[{"version":1,"type":"snapshot","config":{"environment":{"environmentId":"env-1","serverVersion":"1.2.3","databaseMigration":40,"capabilities":{"threadGroups":false}},"settings":{"threadGroupsEnabled":false},"providers":[]}}]}""")
     withTimeout(5000) { client.state.first { !it.threadGroupsEnabled && !it.threadGroupsSupported } }
     assertEquals(listOf<ThreadGroup?>(null, null, null), client.state.value.threads.map { it.group })
     assertEquals(expectedGroup, client.shellCacheEntry("env-1")?.threads?.first { it.id == "t1" }?.group)

     ws.send("""{"_tag":"Chunk","requestId":"$cfgId","values":[{"version":1,"type":"snapshot","config":{"environment":{"environmentId":"env-1","serverVersion":"1.2.3","databaseMigration":40,"capabilities":{"threadGroups":true}},"settings":{"threadGroupsEnabled":true},"providers":[]}}]}""")
     withTimeout(5000) { client.state.first { it.threadGroupsEnabled && it.threadGroupsSupported } }
     assertEquals(expectedGroup, client.state.value.threads.first { it.id == "t1" }.group)

     // Reconnecting on the same client with grouped threads must resume via afterSequence (no full snapshot).
     expectResumeOnly.set(true)
     threadGroupsEnabled.set(false)
     client.disconnect()
     server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
     client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
     withTimeout(5000) { client.state.first { it.canWrite && it.threads.any { t -> t.title == "Two patched" } } }
     assertEquals(12L, withTimeout(5000) { shellAfterSequences.receive() })
     val (ws2, cfgId2, _) = withTimeout(5000) { connections.receive() }
     // While threadGroupsEnabled is off, ClientState blanks the patched group, but rawShellThreads kept it.
     assertNull(client.state.value.threads.first { it.id == "t2" }.group)
     ws2.send("""{"_tag":"Chunk","requestId":"$cfgId2","values":[{"version":1,"type":"settingsUpdated","payload":{"settings":{"threadGroupsEnabled":true}}}]}""")
     withTimeout(5000) { client.state.first { it.threadGroupsEnabled } }
     val secondGroup = ThreadGroup("g2", "Second")
     assertEquals(secondGroup, client.state.value.threads.first { it.id == "t2" }.group)
     assertEquals(14L, client.shellCacheEntry("env-1")?.cursor?.sequence)

     // Restoring from cache with grouped threads on a fresh client also resumes via afterSequence.
     val cached = client.shellCacheEntry("env-1")!!
     client.disconnect()
     val restoredClient = T3Client(scope)
     try {
       assertTrue(restoredClient.restoreShell(cached))
       // Restored cache keeps raw groups while offline; once connect loads them, ClientState blanks group until config enables it.
       assertEquals(listOf<ThreadGroup?>(expectedGroup, secondGroup, null), restoredClient.shellCacheEntry("env-1")?.threads?.map { it.group })
       var blankedBeforeConfig: List<ThreadGroup?>? = null
       restoredClient.beforeConnectPublished = { blankedBeforeConfig = restoredClient.state.value.threads.map { it.group } }
       threadGroupsEnabled.set(true)
       server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(json("""{"ticket":"ticket"}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
       restoredClient.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
       withTimeout(5000) { restoredClient.state.first { it.canWrite && it.threadGroupsEnabled } }
       assertEquals(listOf<ThreadGroup?>(null, null, null), blankedBeforeConfig)
       assertEquals(14L, withTimeout(5000) { shellAfterSequences.receive() })
       assertEquals(expectedGroup, restoredClient.state.value.threads.first { it.id == "t1" }.group)
       assertEquals(secondGroup, restoredClient.state.value.threads.first { it.id == "t2" }.group)
     } finally { restoredClient.close() }
   } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
 }
}
