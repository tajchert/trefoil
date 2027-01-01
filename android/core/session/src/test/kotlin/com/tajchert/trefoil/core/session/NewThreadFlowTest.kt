package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Fixture T3 server; it validates `message.dispatch` provenance like the pinned T3 decoder. */
class NewThreadFlowTest {
  private val descriptor = """{"environmentId":"env-1","label":"Test","orchestrationProtocolVersion":2,"capabilities":{}}"""
  private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
  private val config = """{"settings":{"defaultRuntimeMode":"auto-accept-edits","defaultThreadEnvMode":"worktree","defaultModelSelection":{"instanceId":"codex","model":"gpt-5","options":[{"id":"reasoningEffort","value":"high"},{"id":"future","value":"x"}]},"projectSettingsOverrides":{"p":{"defaultModelSelection":{"instanceId":"claude","model":"sonnet"},"defaultRuntimeMode":"full-access","defaultThreadEnvMode":"local"},"gone":{"defaultModelSelection":{"instanceId":"cursor","model":"x"}},"modeOnly":{"defaultRuntimeMode":"future-mode","defaultThreadEnvMode":"future-env","enableAgentDeviceAccess":true}}},"providers":[{"instanceId":"codex","driver":"codex","enabled":true,"supportedRuntimeModes":["approval-required","full-access","future-mode"],"models":[{"slug":"gpt-5","name":"GPT-5","capabilities":{"optionDescriptors":[{"id":"reasoningEffort","label":"Reasoning","type":"select","options":[{"id":"low","label":"Low"},{"id":"medium","label":"Medium","isDefault":true},{"id":"high","label":"High"}]},{"id":"fastMode","label":"Fast mode","type":"boolean"},{"id":"future","label":"Future","type":"dial"}]}},{"slug":"gpt-5-mini","name":"Mini","capabilities":null}]},{"instanceId":"claude","driver":"claudeAgent","enabled":true,"models":[{"slug":"sonnet","name":"Sonnet"}]}]}"""
  private val existingThread = """{"thread":{"id":"t","runtimeMode":"full-access","modelSelection":{"instanceId":"codex","model":"gpt-5-mini","options":{"reasoningEffort":"high"}},"futureField":1},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""

  /** Effect RPC decode failure as T3 v0.1.x sends it for a payload missing a required key. */
  private fun dieExit(id: String, key: String) =
    """{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Die","defect":"Missing key\n  at [\"$key\"]"}]}}"""
  private fun typedFailure(id: String) =
    """{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationDispatchCommandError","message":"Command rejected"}}]}}"""
  private fun success(id: String, value: String) = """{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}"""

  private class Fixture(val client: T3Client, val requests: MutableList<JsonObject>, val enqueueConnect: () -> Unit) {
    fun payloads(tag: String) = synchronized(requests) { requests.filter { it.string("tag") == tag }.map { it.obj("payload") } }
    suspend fun reconnect() { enqueueConnect(); client.reconnect(); withTimeout(30_000) { client.state.first { it.canWrite } } }
  }

  /** [custom] returns true when it handled the request itself. */
  private fun withServer(
    timeoutMillis: Long = 30_000,
    projections: Map<String, String> = emptyMap(),
    custom: (WebSocket, String, String, JsonObject) -> Boolean = { _, _, _, _ -> false },
    block: suspend CoroutineScope.(Fixture) -> Unit,
  ) = runBlocking {
    val server = MockWebServer(); server.dispatcher = LinkStateTolerantQueue(); server.start()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val client = T3Client(scope, requestTimeoutMillis = timeoutMillis)
    val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
    val projections = ConcurrentHashMap(mapOf("t" to existingThread) + projections)
    val launched = ConcurrentHashMap<String, String>()
    val shellThreads = { projections.keys.joinToString(",") { """{"id":"$it","projectId":"p","title":"Thread","status":"idle"}""" } }
    val listener = object : WebSocketListener() {
      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
      override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
        requests.add(frame)
        val id = frame.string("id"); val tag = frame.string("tag"); val payload = frame.obj("payload")
        if (custom(webSocket, id, tag, payload)) return
        when (tag) {
          "server.getConfig" -> webSocket.send(success(id, config))
          "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":$config}]}""")
          "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[{"id":"p","title":"Project","workspaceRoot":"/fixture/p"},{"id":"ps","title":"No project","workspaceRoot":"/fixture/scratch","isScratch":true}],"threads":[${shellThreads()}],"archivedThreads":[]}},{"kind":"synchronized"}]}""")
          "orchestration.subscribeThread" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":${projections[payload.string("threadId")]}},{"kind":"synchronized"}]}""")
          "orchestration.getThreadProjection" -> webSocket.send(success(id, projections.getValue(payload.string("threadId"))))
          "orchestration.dispatchCommand" -> {
            val missing = if (payload.string("type") == "message.dispatch") listOf("createdBy", "creationSource").firstOrNull { payload[it] == null } else null
            webSocket.send(if (missing != null) dieExit(id, missing) else success(id, """{"sequence":4}"""))
          }
          "orchestration.launchThread" -> {
            // Like T3: the client's threadId is used, and a repeated commandId resumes the first launch.
            val threadId = payload.string("threadId").ifBlank { "t-new" }
            launched[payload.string("commandId")]?.let { webSocket.send(success(id, """{"threadId":"$threadId","projection":${projections.getValue(it)},"resumed":true}""")); return }
            val message = payload.obj("initialMessage")
            val projection = buildJsonObject {
              put("thread", buildJsonObject { put("id", threadId); put("projectId", payload.string("projectId")); put("title", payload.string("title")); put("runtimeMode", payload.string("runtimeMode")); put("modelSelection", payload.obj("modelSelection")); put("creationSource", payload.string("creationSource")) })
              put("messages", JsonArray(listOf(buildJsonObject { put("id", message.string("messageId")); put("role", "user"); put("text", message.string("text")) })))
              put("runs", JsonArray(emptyList())); put("turnItems", JsonArray(emptyList())); put("runtimeRequests", JsonArray(emptyList()))
            }.toString()
            projections[threadId] = projection; launched[payload.string("commandId")] = threadId
            webSocket.send(success(id, """{"threadId":"$threadId","projection":$projection,"resumed":false,"sequence":5}"""))
          }
        }
      }
    }
    fun enqueueConnect() {
      server.enqueue(json(descriptor))
      server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}"""))
      server.enqueue(MockResponse().withWebSocketUpgrade(listener))
    }
    enqueueConnect()
    try {
      client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "fixture-token"))
      withTimeout(30_000) { client.state.first { it.canWrite } }
      block(Fixture(client, requests, ::enqueueConnect))
    } finally { client.close(); scope.cancel(); runCatching { server.shutdown() } }
  }

  private suspend fun T3Client.openExisting() {
    selectThread("t"); withTimeout(30_000) { state.first { it.canWrite && it.selectedThreadId == "t" && it.selectedRuntimeMode != null } }
  }

  /** Regression: every send failed T3 payload decoding because `createdBy`/`creationSource` were missing. */
  @Test fun messageDispatchCarriesCreationProvenanceRequiredByServer() = withServer { f ->
    f.client.openExisting()
    f.client.sendMessage("hello")
    val payload = f.payloads("orchestration.dispatchCommand").single()
    assertEquals("message.dispatch", payload.string("type"))
    assertEquals("user", payload.string("createdBy"))
    assertEquals("mobile", payload.string("creationSource"))
    assertEquals("t", payload.string("threadId"))
    assertEquals("start_immediately", payload.obj("dispatchMode").string("type"))
    assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
    assertTrue(f.client.state.value.canWrite)
  }

  /** A definite rejection changed nothing: report it and keep the session (and writes) alive. */
  @Test fun serverRejectionIsReportedWithoutFailingTheSession() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.dispatchCommand") { ws.send(dieExit(id, "createdBy")); true } else false
  }) { f ->
    f.client.openExisting()
    val error = try { f.client.sendMessage("hello"); null } catch (e: IllegalStateException) { e }
    assertNotNull("A rejected send must fail explicitly", error)
    assertFalse("A definite rejection is not an uncertain outcome", error is UncertainOutcomeException)
    assertTrue(error!!.message.orEmpty().contains("rejected the message"))
    assertFalse("Conversation content must not leak into errors", error.message.orEmpty().contains("hello"))
    val state = f.client.state.value
    assertEquals(ConnectionStatus.Connected, state.connection)
    assertTrue(state.canWrite)
    assertNull(state.error)
    assertEquals(1, f.payloads("orchestration.dispatchCommand").size)
  }

  @Test fun typedRejectionOfModeAndModelChangesKeepsTheSession() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.dispatchCommand") { ws.send(typedFailure(id)); true } else false
  }) { f ->
    f.client.openExisting()
    val mode = runCatching { f.client.setRuntimeMode(RuntimeMode.ApprovalRequired) }.exceptionOrNull()
    assertTrue(mode is IllegalStateException && mode !is UncertainOutcomeException && mode.message.orEmpty().contains("rejected the mode change"))
    val model = runCatching { f.client.setModel(ModelOption("codex", "gpt-5")) }.exceptionOrNull()
    assertTrue(model is IllegalStateException && model !is UncertainOutcomeException && model.message.orEmpty().contains("rejected the model change"))
    assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
    assertTrue(f.client.state.value.canWrite)
    assertEquals(2, f.payloads("orchestration.dispatchCommand").size)
  }

  /** The server interrupted the handler: it may or may not have applied, so writes stop. */
  @Test fun interruptedExitIsAnUncertainOutcome() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.dispatchCommand") { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Interrupt","fiberId":7}]}}"""); true } else false
  }) { f ->
    f.client.openExisting()
    try { f.client.setRuntimeMode(RuntimeMode.FullAccess); fail("Interrupted mutation must fail") } catch (_: UncertainOutcomeException) { }
    assertEquals(ConnectionStatus.Error, f.client.state.value.connection)
    assertFalse(f.client.state.value.canWrite)
  }

  @Test fun unansweredSendTimesOutAsUncertainNotAsCancellation() = withServer(timeoutMillis = 300, custom = { _, _, tag, _ -> tag == "orchestration.dispatchCommand" }) { f ->
    f.client.openExisting()
    try { f.client.sendMessage("hello"); fail("Unanswered send must fail") }
    catch (e: CancellationException) { fail("A timeout must not look like cancellation: $e") }
    catch (_: UncertainOutcomeException) { }
    assertEquals(ConnectionStatus.Error, f.client.state.value.connection)
    assertTrue(f.client.state.value.error.orEmpty().contains("uncertain"))
    assertFalse(f.client.state.value.canWrite)
    delay(400)
    assertEquals("Uncertain mutations are never replayed", 1, f.payloads("orchestration.dispatchCommand").size)
  }

  @Test fun launchThreadCreatesThreadWithItsFirstMessageLikeT3Web() = withServer { f ->
    val text = "  Fix   the\nbuild\tplease  "
    val draft = ThreadDraft("p", ModelOption("codex", "gpt-5"), RuntimeMode.FullAccess, threadId = "t-new", commandId = "launch-1")
    val id = f.client.launchThread(draft, text)
    assertEquals("t-new", id)
    val payload = f.payloads("orchestration.launchThread").single()
    assertEquals("The draft's ids are sent so the launch can be reconciled", "launch-1", payload.string("commandId"))
    assertEquals("t-new", payload.string("threadId"))
    assertEquals("mobile", payload.string("creationSource"))
    assertEquals("p", payload.string("projectId"))
    assertEquals("Fix the build please", payload.string("title"))
    assertEquals(true, payload["generateTitle"]?.jsonPrimitive?.booleanOrNull)
    assertEquals("codex", payload.obj("modelSelection").string("instanceId"))
    assertEquals("gpt-5", payload.obj("modelSelection").string("model"))
    assertEquals("full-access", payload.string("runtimeMode"))
    assertEquals("default", payload.string("interactionMode"))
    assertEquals("A local draft runs in the project root", buildJsonObject { put("type", "root") }, payload.obj("workspaceStrategy"))
    val message = payload.obj("initialMessage")
    assertEquals(initialMessageId("launch-1"), message.string("messageId"))
    assertEquals(text, message.string("text"))
    assertEquals(0, (message["attachments"] as JsonArray).size)
    // The first message is part of the launch; nothing is dispatched separately.
    assertTrue(f.payloads("orchestration.dispatchCommand").isEmpty())

    f.client.selectThread(id)
    val opened = withTimeout(30_000) { f.client.state.first { it.selectedThreadId == "t-new" && it.messages.isNotEmpty() } }
    assertEquals(text, opened.messages.single().text)
    assertEquals(RuntimeMode.FullAccess, opened.selectedRuntimeMode)
    assertEquals("GPT-5", opened.selectedModel?.label)
    withTimeout(30_000) { f.client.state.first { it.canWrite && it.selectedThreadId == "t-new" } }
  }

  @Test fun launchThreadInANewWorktreeSendsATemporaryBranchFromHead() = withServer { f ->
    f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), commandId = "wt-1", envMode = ThreadEnvMode.Worktree), "hello")
    f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), commandId = "wt-2", envMode = ThreadEnvMode.Worktree), "again")
    val strategies = f.payloads("orchestration.launchThread").map { it.obj("workspaceStrategy") }
    for (strategy in strategies) {
      assertEquals(setOf("type", "baseRef", "branch"), strategy.keys)
      assertEquals("worktree", strategy.string("type"))
      assertEquals("HEAD", strategy.string("baseRef"))
      assertTrue(strategy.string("branch"), Regex("^t3/[0-9a-f]{8}$").matches(strategy.string("branch")))
    }
    assertNotEquals("Each launch gets its own branch", strategies[0].string("branch"), strategies[1].string("branch"))
  }

  @Test fun launchThreadWithoutAProjectNeverAsksForAWorktree() = withServer { f ->
    f.client.launchThread(ThreadDraft("ps", ModelOption("codex", "gpt-5"), commandId = "s-1", envMode = ThreadEnvMode.Worktree), "hello")
    assertEquals("root", f.payloads("orchestration.launchThread").single().obj("workspaceStrategy").string("type"))
  }

  @Test fun temporaryWorktreeBranchNamesMatchT3() {
    val names = List(200) { temporaryWorktreeBranchName() }
    assertTrue(names.all { Regex("^t3/[0-9a-f]{8}$").matches(it) })
    assertTrue("Names are random", names.toSet().size > 190)
  }

  @Test fun launchThreadUncertainOutcomeDisablesWritesWithoutReplay() = withServer(timeoutMillis = 300, custom = { _, _, tag, _ -> tag == "orchestration.launchThread" }) { f ->
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5")), "hello"); fail("Unanswered launch must fail") }
    catch (_: UncertainOutcomeException) { }
    val state = f.client.state.value
    assertEquals(ConnectionStatus.Error, state.connection)
    assertFalse(state.canWrite)
    assertTrue(state.error.orEmpty().contains("uncertain"))
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5")), "hello"); fail("Writes stay disabled") } catch (_: IllegalStateException) { }
    delay(400)
    assertEquals(1, f.payloads("orchestration.launchThread").size)
  }

  @Test fun launchThreadRejectsInvalidResultAsUncertain() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.launchThread") { ws.send(success(id, """{"threadId":"t-new","projection":{"thread":{"id":"other"}}}""")); true } else false
  }) { f ->
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), threadId = "t-new"), "hello"); fail("Mismatched projection must fail") }
    catch (_: UncertainOutcomeException) { }
    assertFalse(f.client.state.value.canWrite)
  }

  @Test fun launchThreadResultForAnotherThreadIsUncertain() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.launchThread") { ws.send(success(id, """{"threadId":"someone-else","projection":{"thread":{"id":"someone-else"}},"resumed":false}""")); true } else false
  }) { f ->
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), threadId = "mine"), "hello"); fail("A result for another thread must fail") }
    catch (_: UncertainOutcomeException) { }
    assertFalse(f.client.state.value.canWrite)
  }

  @Test fun launchWaitsForTheReconnectedShellToSynchronize() {
    val held = kotlinx.coroutines.channels.Channel<Pair<WebSocket, String>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    val shells = java.util.concurrent.atomic.AtomicInteger()
    withServer(custom = { ws, id, tag, _ -> tag == "orchestration.subscribeShell" && shells.getAndIncrement() > 0 && held.trySend(ws to id).isSuccess }) { f ->
      assertTrue(f.client.state.value.canWriteThreads)
      f.client.disconnect()
      assertFalse("Disconnected: no thread writes", f.client.state.value.canWriteThreads)
      f.enqueueConnect(); f.client.reconnect()
      val (ws, id) = withTimeout(30_000) { held.receive() }
      val replaying = withTimeout(30_000) { f.client.state.first { it.connection == ConnectionStatus.Connected } }
      assertFalse("Retained rows never carry the old connection's write gate", replaying.canWriteThreads)
      val draft = ThreadDraft("p", ModelOption("codex", "gpt-5"))
      try { f.client.launchThread(draft, "hello"); fail("The shell is still replaying") } catch (_: IllegalStateException) { }
      assertTrue(f.payloads("orchestration.launchThread").isEmpty())
      ws.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[{"id":"p","title":"Project","workspaceRoot":"/fixture/p"}],"threads":[],"archivedThreads":[]}},{"kind":"synchronized"}]}""")
      withTimeout(30_000) { f.client.state.first { it.canWriteThreads } }
      assertEquals(draft.threadId, f.client.launchThread(draft, "hello"))
    }
  }

  /** After an uncertain launch, an explicit resend of the same draft is deduplicated by the server. */
  @Test fun explicitResendAfterUncertainLaunchReusesTheDraftIds() {
    var answer = false
    withServer(timeoutMillis = 500, custom = { _, _, tag, _ -> tag == "orchestration.launchThread" && !answer }) { f ->
      val draft = ThreadDraft("p", ModelOption("codex", "gpt-5"))
      try { f.client.launchThread(draft, "hello"); fail("Unanswered launch must fail") } catch (_: UncertainOutcomeException) { }
      answer = true
      f.reconnect()
      assertEquals(draft.threadId, f.client.launchThread(draft, "hello"))
      assertEquals("Resending the same draft returns the same thread", draft.threadId, f.client.launchThread(draft, "hello"))
      val (first, second, third) = f.payloads("orchestration.launchThread")
      for (resend in listOf(second, third)) {
        assertEquals(first.string("commandId"), resend.string("commandId"))
        assertEquals(first.string("threadId"), resend.string("threadId"))
        assertEquals(first.obj("initialMessage").string("messageId"), resend.obj("initialMessage").string("messageId"))
      }
      assertEquals(draft.commandId, first.string("commandId"))
      assertEquals(draft.threadId, first.string("threadId"))
    }
  }

  @Test fun launchThreadRejectionKeepsTheSession() = withServer(custom = { ws, id, tag, _ ->
    if (tag == "orchestration.launchThread") { ws.send(typedFailure(id)); true } else false
  }) { f ->
    val error = runCatching { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5")), "hello") }.exceptionOrNull()
    assertTrue(error is IllegalStateException && error !is UncertainOutcomeException)
    assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
    assertTrue(f.client.state.value.canWrite)
  }

  @Test fun launchThreadRefusesARuntimeModeTheModelDoesNotSupport() = withServer { f ->
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), RuntimeMode.Auto), "hello"); fail("Unsupported mode must fail") }
    catch (e: IllegalStateException) { assertFalse(e is UncertainOutcomeException) }
    // A provider that reports no modes allows all of them.
    f.client.launchThread(ThreadDraft("p", ModelOption("claude", "sonnet"), RuntimeMode.Auto), "hello")
    assertEquals(1, f.payloads("orchestration.launchThread").size)
  }

  @Test fun configReportsDefaultRuntimeModeAndProviderModes() = withServer { f ->
    val state = f.client.state.value
    assertEquals(RuntimeMode.AutoAcceptEdits, state.defaultRuntimeMode)
    assertEquals(listOf(RuntimeMode.ApprovalRequired, RuntimeMode.FullAccess), state.models.first { it.model == "gpt-5" }.supportedRuntimeModes)
    assertEquals(listOf(RuntimeMode.ApprovalRequired, RuntimeMode.FullAccess), state.models.first { it.model == "gpt-5-mini" }.supportedRuntimeModes)
    assertTrue(state.models.first { it.model == "sonnet" }.supportedRuntimeModes.isEmpty())
  }

  @Test fun configReportsNewThreadDefaultsWithProjectOverrides() = withServer { f ->
    val state = f.client.state.value
    assertEquals(ThreadEnvMode.Worktree, state.defaultThreadEnvMode)
    assertEquals(ThreadEnvMode.Local, state.projectDefaults.getValue("p").envMode)
    assertEquals("A project without an env override uses the server default", ThreadEnvMode.Worktree, state.newThreadSettings("other").envMode)
    assertEquals(ThreadEnvMode.Local, state.newThreadSettings("p").envMode)
    assertEquals(ThreadEnvMode.Worktree, state.newThreadSettings("modeOnly").envMode)
    assertEquals(ModelDefault("codex", "gpt-5", mapOf("reasoningEffort" to "high", "future" to "x")), state.defaultModelSelection)
    assertEquals(setOf("p", "gone"), state.projectDefaults.keys)
    val environment = state.newThreadSettings("other")
    assertEquals(Triple("gpt-5", mapOf<String, Any>("reasoningEffort" to "high"), RuntimeMode.AutoAcceptEdits), Triple(environment.model?.model, environment.options, environment.runtimeMode))
    val project = state.newThreadSettings("p")
    assertEquals(Triple("sonnet", emptyMap<String, Any>(), RuntimeMode.FullAccess), Triple(project.model?.model, project.options, project.runtimeMode))
    // A project default the catalog does not offer falls back to the environment default.
    assertEquals("gpt-5", state.newThreadSettings("gone").model?.model)
    // Without any configured default the catalog's first model is used.
    assertEquals("gpt-5", state.copy(defaultModelSelection = null, projectDefaults = emptyMap()).newThreadSettings("p").model?.model)
  }

  @Test fun setModelKeepsOptionsForTheSameModelAndDropsThemOtherwise() = withServer { f ->
    f.client.openExisting()
    f.client.setModel(ModelOption("codex", "gpt-5-mini"))
    withTimeout(30_000) { f.client.state.first { it.canWrite } }
    f.client.setModel(ModelOption("codex", "gpt-5"))
    val (same, other) = f.payloads("orchestration.dispatchCommand").map { it.obj("modelSelection") }
    assertEquals("high", same.obj("options").string("reasoningEffort"))
    assertNull("Another model's options are not carried over", other["options"])
  }

  @Test fun startedThreadWithoutHandoffCannotSwitchProviderInstance() = withServer(projections = mapOf("started" to startedThread(handoff = false))) { f ->
    f.client.selectThread("started")
    val state = withTimeout(30_000) { f.client.state.first { it.canWrite && it.selectedThreadId == "started" && it.selectedModel != null } }
    assertTrue(state.selectedProviderLocked)
    try { f.client.setModel(ModelOption("claude", "sonnet")); fail("Cross-provider change must be refused") }
    catch (e: IllegalStateException) { assertFalse(e is UncertainOutcomeException) }
    assertTrue("Local refusal sends nothing", f.payloads("orchestration.dispatchCommand").isEmpty())
    assertTrue(f.client.state.value.canWrite)
    f.client.setModel(ModelOption("codex", "gpt-5-mini"))
    assertEquals(1, f.payloads("orchestration.dispatchCommand").size)
  }

  @Test fun startedThreadWithHandoffMaySwitchProviderInstance() = withServer(projections = mapOf("started" to startedThread(handoff = true))) { f ->
    f.client.selectThread("started")
    val state = withTimeout(30_000) { f.client.state.first { it.canWrite && it.selectedThreadId == "started" && it.selectedModel != null } }
    assertFalse(state.selectedProviderLocked)
    f.client.setModel(ModelOption("claude", "sonnet"))
    assertEquals("claude", f.payloads("orchestration.dispatchCommand").single().obj("modelSelection").string("instanceId"))
  }

  @Test fun messageToThreadStillPreparingIsQueued() = withServer(projections = mapOf("prep" to """{"thread":{"id":"prep","runtimeMode":"full-access","modelSelection":{"instanceId":"codex","model":"gpt-5"}},"messages":[],"runs":[{"id":"r1","status":"preparing"}],"turnItems":[],"runtimeRequests":[]}""")) { f ->
    f.client.selectThread("prep")
    withTimeout(30_000) { f.client.state.first { it.canWrite && it.selectedThreadId == "prep" && it.runs.isNotEmpty() } }
    f.client.sendMessage("next")
    assertEquals("queue_after_active", f.payloads("orchestration.dispatchCommand").single().obj("dispatchMode").string("type"))
  }

  @Test fun launchThreadValidatesDraftBeforeSending() = withServer { f ->
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "not-offered")), "hello"); fail("Unknown model must fail") } catch (_: IllegalStateException) { }
    try { f.client.launchThread(ThreadDraft("missing", ModelOption("codex", "gpt-5")), "hello"); fail("Unknown project must fail") } catch (_: IllegalStateException) { }
    try { f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5")), "   "); fail("Blank message must fail") } catch (_: IllegalArgumentException) { }
    assertTrue(f.payloads("orchestration.launchThread").isEmpty())
    assertTrue("Local validation must not fail the session", f.client.state.value.canWrite)
  }

  @Test fun projectionMapsRuntimeModeAndModelToCatalogEntries() = withServer { f ->
    f.client.openExisting()
    val state = f.client.state.value
    assertEquals(RuntimeMode.FullAccess, state.selectedRuntimeMode)
    // The catalog entry is reused so the UI shows the server's display name.
    assertEquals(ModelOption("codex", "gpt-5-mini", "Mini", listOf(RuntimeMode.ApprovalRequired, RuntimeMode.FullAccess)), state.selectedModel)
    assertFalse("A thread that never ran may still change provider", state.selectedProviderLocked)
  }

  @Test fun setRuntimeModeAndModelDispatchThreadCommands() = withServer { f ->
    f.client.openExisting()
    f.client.setRuntimeMode(RuntimeMode.AutoAcceptEdits)
    withTimeout(30_000) { f.client.state.first { it.canWrite } }
    f.client.setModel(ModelOption("codex", "gpt-5"))
    val (mode, model) = f.payloads("orchestration.dispatchCommand")
    assertEquals("thread.runtime-mode.set", mode.string("type"))
    assertEquals("t", mode.string("threadId"))
    assertEquals("auto-accept-edits", mode.string("runtimeMode"))
    assertTrue(mode.string("commandId").isNotBlank())
    assertEquals("thread.model-selection.set", model.string("type"))
    assertEquals("t", model.string("threadId"))
    assertEquals("codex", model.obj("modelSelection").string("instanceId"))
    assertEquals("gpt-5", model.obj("modelSelection").string("model"))
    assertTrue(model.string("commandId").isNotBlank())
    try { f.client.setModel(ModelOption("codex", "not-offered")); fail("Unknown model must fail") } catch (_: IllegalStateException) { }
    assertEquals(2, f.payloads("orchestration.dispatchCommand").size)
  }

  private val legacyOptionsThread = """{"thread":{"id":"legacy","runtimeMode":"full-access","modelSelection":{"instanceId":"codex","model":"gpt-5","options":{"reasoningEffort":"low","fastMode":false,"custom":"keep"}}},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
  private val canonicalOptionsThread = """{"thread":{"id":"canonical","runtimeMode":"full-access","modelSelection":{"instanceId":"codex","model":"gpt-5","options":[{"id":"reasoningEffort","value":"high"},{"id":"fastMode","value":true}]}},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""
  private suspend fun T3Client.open(threadId: String): ClientState {
    selectThread(threadId); return withTimeout(30_000) { state.first { it.canWrite && it.selectedThreadId == threadId && it.selectedModel != null } }
  }

  @Test fun configParsesModelOptionDescriptors() = withServer { f ->
    val models = f.client.state.value.models
    val gpt5 = models.first { it.model == "gpt-5" }
    assertEquals(listOf("reasoningEffort", "fastMode"), gpt5.descriptors.map { it.id })
    assertEquals(listOf("low", "medium", "high"), gpt5.reasoning?.selectableChoices?.map { it.id })
    assertEquals("fastMode", gpt5.fastMode?.id)
    assertEquals("medium", gpt5.resolvedOptionValue(gpt5.reasoning!!, emptyMap()))
    assertTrue(models.first { it.model == "gpt-5-mini" }.descriptors.isEmpty())
    assertTrue(models.first { it.model == "sonnet" }.descriptors.isEmpty())
  }

  @Test fun projectionReadsSelectedModelOptionsInBothWireForms() = withServer(projections = mapOf("legacy" to legacyOptionsThread, "canonical" to canonicalOptionsThread)) { f ->
    assertEquals(mapOf("reasoningEffort" to "low", "fastMode" to false, "custom" to "keep"), f.client.open("legacy").selectedModelOptions)
    val canonical = f.client.open("canonical")
    assertEquals(mapOf("reasoningEffort" to "high", "fastMode" to true), canonical.selectedModelOptions)
    assertEquals("GPT-5", canonical.selectedModel?.label)
    assertEquals("high", canonical.selectedModel!!.resolvedOptionValue(canonical.selectedModel!!.reasoning!!, canonical.selectedModelOptions))
  }

  @Test fun setModelOptionSendsCanonicalArrayKeepingOtherOptions() = withServer(projections = mapOf("legacy" to legacyOptionsThread)) { f ->
    f.client.open("legacy")
    f.client.setModelOption("reasoningEffort", "high")
    withTimeout(30_000) { f.client.state.first { it.canWrite } }
    f.client.setModelOption("fastMode", true)
    val (effort, fast) = f.payloads("orchestration.dispatchCommand")
    assertEquals("thread.model-selection.set", effort.string("type"))
    assertEquals("legacy", effort.string("threadId"))
    val selection = effort.obj("modelSelection")
    assertEquals("codex", selection.string("instanceId"))
    assertEquals("gpt-5", selection.string("model"))
    assertTrue("Options are sent in the canonical array form", selection["options"] is JsonArray)
    assertEquals("Options the catalog no longer offers are dropped", mapOf("reasoningEffort" to "high", "fastMode" to false), modelOptionValues(selection["options"]))
    assertEquals(JsonPrimitive(true), (fast.obj("modelSelection")["options"] as JsonArray).map { it.jsonObject }.first { it.string("id") == "fastMode" }["value"])
  }

  /** Regression: overlapping changes each built on the stale projection, so the second dropped the first. */
  @Test fun overlappingModelOptionChangesKeepEachOther() = withServer(projections = mapOf("legacy" to legacyOptionsThread)) { f ->
    f.client.open("legacy")
    listOf(async { f.client.setModelOption("reasoningEffort", "high") }, async { f.client.setModelOption("fastMode", true) }).awaitAll()
    val sent = f.payloads("orchestration.dispatchCommand").map { modelOptionValues(it.obj("modelSelection")["options"]) }
    assertEquals(2, sent.size)
    assertEquals("The second change carries the first", mapOf("reasoningEffort" to "high", "fastMode" to true), sent.last())
    // A model change on the same model keeps the pending options too.
    f.client.setModel(ModelOption("codex", "gpt-5"))
    assertEquals(mapOf("reasoningEffort" to "high", "fastMode" to true), modelOptionValues(f.payloads("orchestration.dispatchCommand").last().obj("modelSelection")["options"]))
  }

  @Test fun pendingModelOptionsAreDroppedOnThreadSwitchAndRejection() {
    val reject = java.util.concurrent.atomic.AtomicBoolean(false)
    withServer(projections = mapOf("legacy" to legacyOptionsThread), custom = { ws, id, tag, _ ->
      if (tag == "orchestration.dispatchCommand" && reject.get()) { ws.send(typedFailure(id)); true } else false
    }) { f ->
      f.client.open("legacy")
      f.client.setModelOption("reasoningEffort", "high")
      f.client.open("t"); f.client.open("legacy")
      f.client.setModelOption("fastMode", true)
      assertEquals("A thread switch starts again from the projection", mapOf("reasoningEffort" to "low", "fastMode" to true),
        modelOptionValues(f.payloads("orchestration.dispatchCommand").last().obj("modelSelection")["options"]))
      reject.set(true)
      try { f.client.setModelOption("reasoningEffort", "medium"); fail("Rejected change must fail") } catch (_: IllegalStateException) { }
      reject.set(false)
      f.client.setModelOption("reasoningEffort", "high")
      assertEquals("A rejection starts again from the projection", mapOf("reasoningEffort" to "high", "fastMode" to false),
        modelOptionValues(f.payloads("orchestration.dispatchCommand").last().obj("modelSelection")["options"]))
    }
  }

  @Test fun setModelOptionMovesTheOptionThePickCannotRunWith() {
    val capped = config.replace("""{"id":"high","label":"High"}]""", """{"id":"high","label":"High","conflictsWith":[{"id":"fastMode","value":false}]}]""")
    withServer(projections = mapOf("legacy" to legacyOptionsThread), custom = { ws, id, tag, _ ->
      when (tag) {
        "server.getConfig" -> ws.send(success(id, capped))
        "subscribeServerConfig" -> ws.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":$capped}]}""")
        else -> false
      }
    }) { f ->
      f.client.open("legacy")
      f.client.setModelOption("reasoningEffort", "high")
      assertEquals(mapOf("reasoningEffort" to "high", "fastMode" to true),
        modelOptionValues(f.payloads("orchestration.dispatchCommand").single().obj("modelSelection")["options"]))
    }
  }

  @Test fun setModelOptionRefusesValuesTheModelDoesNotOffer() = withServer(projections = mapOf("legacy" to legacyOptionsThread)) { f ->
    f.client.open("legacy")
    for ((id, value) in listOf<Pair<String, Any>>("reasoningEffort" to "extreme", "reasoningEffort" to true, "fastMode" to "on", "unknown" to "x")) {
      try { f.client.setModelOption(id, value); fail("$id=$value must be refused") }
      catch (e: IllegalArgumentException) { assertTrue(e.message.orEmpty().isNotBlank()) }
    }
    f.client.open("t")
    try { f.client.setModelOption("reasoningEffort", "high"); fail("A model without descriptors offers no options") } catch (_: IllegalArgumentException) { }
    assertTrue("Local refusal sends nothing", f.payloads("orchestration.dispatchCommand").isEmpty())
    assertTrue(f.client.state.value.canWrite)
    assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
  }

  @Test fun launchThreadCarriesDraftModelOptions() = withServer { f ->
    val options = mapOf<String, Any>("reasoningEffort" to "high", "fastMode" to true, "dropped" to "x")
    f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), RuntimeMode.FullAccess, threadId = "t-opts", modelOptions = options), "hello")
    f.client.launchThread(ThreadDraft("p", ModelOption("codex", "gpt-5"), RuntimeMode.FullAccess, threadId = "t-plain"), "hello")
    val (withOptions, plain) = f.payloads("orchestration.launchThread").map { it.obj("modelSelection") }
    assertEquals(Json.parseToJsonElement("""[{"id":"reasoningEffort","value":"high"},{"id":"fastMode","value":true}]"""), withOptions["options"])
    assertNull("No options key without draft options", plain["options"])
  }

  private fun startedThread(handoff: Boolean) = """{"thread":{"id":"started","runtimeMode":"full-access","activeProviderThreadId":"pt","modelSelection":{"instanceId":"codex","model":"gpt-5","options":{"reasoningEffort":"high"}}},
    "messages":[],"runs":[{"id":"r1","status":"completed","providerThreadId":"pt"}],"turnItems":[],"runtimeRequests":[],
    "providerThreads":[{"id":"pt","providerInstanceId":"codex","providerSessionId":"s1","appThreadId":"started","nativeThreadRef":null}],
    "providerSessions":[{"id":"s1","status":"ready","capabilities":{"sessions":{"supportsProviderSwitchingViaHandoff":$handoff}}}]}""".replace("\n", "")

  @Test fun titleSeedFollowsT3() {
    assertEquals("New thread", threadTitleSeed("  \n "))
    assertEquals("Short", threadTitleSeed(" Short "))
    val long = "a".repeat(60)
    assertEquals("a".repeat(50) + "...", threadTitleSeed(long))
    val emoji = "😀".repeat(51)
    assertEquals("😀".repeat(50) + "...", threadTitleSeed(emoji))
  }

  @Test fun cancelledConnectionAttemptExplainsTheDisconnect() = runBlocking {
    val server = MockWebServer(); server.start()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val client = T3Client(scope)
    val requested = CompletableDeferred<Unit>()
    server.enqueue(json(descriptor))
    server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}"""))
    server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
      override fun onMessage(webSocket: WebSocket, text: String) { if (text.contains("subscribeServerConfig")) requested.complete(Unit) }
      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
    }))
    try {
      val attempt = launch { client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "fixture-token")) }
      withTimeout(30_000) { requested.await() }
      attempt.cancelAndJoin()
      assertEquals(ConnectionStatus.Disconnected, client.state.value.connection)
      assertTrue(client.state.value.error.orEmpty().contains("cancelled"))
    } finally { client.close(); scope.cancel(); server.shutdown() }
  }
}
