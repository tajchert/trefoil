package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

/** Steer/queue follow-ups, queued-run commands and thread Stop over the fixture socket; never real threads. */
class FollowUpQueueTest {
  private val descriptor = """{"environmentId":"env-1","label":"Test","orchestrationProtocolVersion":2,"capabilities":{}}"""
  private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

  private fun session(steering: Boolean) = """
    "thread":{"id":"parent","activeProviderThreadId":"pt-1"},
    "providerThreads":[{"id":"pt-1","appThreadId":"parent","providerSessionId":"ps-1"}],
    "providerSessions":[{"id":"ps-1","status":"running","capabilities":{"turns":{"supportsActiveSteering":$steering,"supportsSteeringByInterruptRestart":false}}}]"""
  private fun messages(activeText: String = "go") = """"messages":[{"id":"m-1","role":"user","text":"$activeText","attachments":[]},{"id":"m-q","role":"user","text":"later please"}]"""
  private val messages = messages()
  /** [freshContext] marks the queued message as starting a new session; [items] are the visible turn items. */
  private fun busy(steering: Boolean = true, freshContext: Boolean = false, activeText: String = "go", items: String = "[]") = """{${session(steering)},${messages(activeText)},
    "runs":[{"id":"run-1","status":"running","ordinal":1,"userMessageId":"m-1","activeAttemptId":"att-1"},
            {"id":"q-1","status":"queued","ordinal":2,"userMessageId":"m-q","freshContext":$freshContext}],
    "providerTurns":[{"id":"turn-1","runAttemptId":"att-1","status":"running","ordinal":1}],
    "turnItems":[],"visibleTurnItems":$items,"runtimeRequests":[],"subagents":[]}"""
  /** An unheld queued run is about to start, so T3 reports no background work behind it: [queued] false omits it. */
  private fun idle(held: Boolean = false, queued: Boolean = true, extra: String = """"turnItems":[],"subagents":[]""") = """{${session(true)},$messages,
    "runs":[{"id":"run-1","status":"completed","ordinal":1,"userMessageId":"m-1"}${if (queued) """,
            {"id":"q-1","status":"queued","ordinal":2,"userMessageId":"m-q","queueHeld":$held}""" else ""}],
    "providerTurns":[],"runtimeRequests":[],$extra}"""
  private val activeSubagents = """[
    {"id":"native","threadId":"parent","runId":"run-1","origin":"provider_native","driver":"claudeAgent","childThreadId":"child-native",
     "nativeTaskRef":{"driver":"claudeAgent","nativeId":"toolu_1","strength":"strong"},"prompt":"p","status":"running"},
    {"id":"task","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child","nativeTaskRef":null,"prompt":"p","status":"running"},
    {"id":"done","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child-done","nativeTaskRef":null,"prompt":"p","status":"completed"}]"""
  /** Parent run finished; only its subagents still work (the user's gap). */
  private val subagentsOnly = idle(queued = false, extra = """"turnItems":[],"subagents":$activeSubagents""")
  private val backgroundOnly = idle(queued = false, extra = """"turnItems":[{"id":"cmd-1","type":"command_execution","status":"running","runId":"run-1","title":"npm test"}],"subagents":[]""")
  private val unstoppableSubagent = idle(queued = false, extra = """"turnItems":[],"subagents":[{"id":"codex-native","threadId":"parent","runId":"run-1","origin":"provider_native","driver":"codex","prompt":"p","status":"running"}]""")
  private val childProjection = """{"thread":{"id":"child"},"runs":[{"id":"child-run-1","status":"completed"},{"id":"child-run-2","status":"running"}]}"""
  /** Two app-owned tasks driving the same child thread. */
  private val sharedChild = idle(queued = false, extra = """"turnItems":[],"subagents":[
    {"id":"task-a","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child","nativeTaskRef":null,"prompt":"p","status":"running"},
    {"id":"task-b","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child","nativeTaskRef":null,"prompt":"p","status":"running"}]""")
  private val oneChildTask = idle(queued = false, extra = """"turnItems":[],"subagents":[
    {"id":"task","threadId":"parent","runId":"run-1","origin":"app_owned","driver":"codex","childThreadId":"child","nativeTaskRef":null,"prompt":"p","status":"running"}]""")

  private class Harness(val client: T3Client, val dispatched: Channel<JsonObject>, val reads: Channel<String>, val wire: Wire) {
    fun sent(): List<JsonObject> = generateSequence { dispatched.tryReceive().getOrNull() }.toList()
  }

  /** The live socket: [thread] pushes thread stream items, [frames] holds every client frame, [exit] answers a held dispatch. */
  private class Wire {
    @Volatile var socket: WebSocket? = null
    @Volatile var threadStream = ""
    @Volatile var dispatchId = ""
    val frames = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
    fun thread(item: String) { socket!!.send("""{"_tag":"Chunk","requestId":"$threadStream","values":[$item]}""") }
    fun exit(exit: String) { socket!!.send("""{"_tag":"Exit","requestId":"$dispatchId","exit":$exit}""") }
    fun interrupted() = frames.any { it.string("_tag") == "Interrupt" && it.string("requestId") == dispatchId }
  }

  private fun connected(
    projection: String, threadStop: Boolean? = null, reject: Set<String> = emptySet(), child: String = childProjection,
    childGate: CompletableDeferred<Unit>? = null, receipt: String? = """{"sequence":9}""", serverTime: (() -> String)? = null, replay: String = "", rejectError: String = """{"_tag":"OrchestrationCommandRejected"}""", block: suspend Harness.() -> Unit,
  ) = runBlocking {
    val server = MockWebServer(); server.start()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
    val dispatched = Channel<JsonObject>(Channel.UNLIMITED); val reads = Channel<String>(Channel.UNLIMITED)
    val wire = Wire()
    val capabilities = threadStop?.let { """{"threadStop":$it}""" } ?: "{}"
    val listener = object : WebSocketListener() {
      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
      override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = EffectRpc.decode(text).single(); wire.socket = webSocket; wire.frames += frame
        if (frame.string("_tag") == "Ping") webSocket.send("""{"_tag":"Pong"}""")
        if (frame.string("_tag") != "Request") return
        val id = frame.string("id")
        fun success(value: String) = webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""")
        when (frame.string("tag")) {
          "server.getConfig" -> success("""{"providers":[],"environment":{"capabilities":$capabilities}}""")
          "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{${serverTime?.let { """"serverTime":"${it()}",""" }.orEmpty()}"providers":[],"environment":{"capabilities":$capabilities}}}]}""")
          "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[],"threads":[]}},{"kind":"synchronized"}]}""")
          "server.probe" -> success("""{"serverTime":"${serverTime!!()}"}""")
          "orchestration.subscribeThread" -> { wire.threadStream = id; webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshotSequence":10,"projection":$projection},$replay{"kind":"synchronized"}]}""") }
          "orchestration.getThreadProjection" -> { val threadId = frame.obj("payload").string("threadId"); reads.trySend(threadId); if (threadId == "child") scope.launch { childGate?.await(); success(child) } }
          "orchestration.dispatchCommand" -> {
            val payload = frame.obj("payload"); wire.dispatchId = id; dispatched.trySend(payload)
            if (payload.string("type") in reject) webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":$rejectError}]}}""")
            else if (receipt != null) success(receipt)
          }
        }
      }
    }
    try {
      server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
      client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
      withTimeout(30_000) { client.state.first { it.canWrite } }; client.selectThread("parent")
      withTimeout(30_000) { client.state.first { it.canWrite && it.selectedThreadId == "parent" && it.runs.isNotEmpty() } }
      Harness(client, dispatched, reads, wire).block()
    } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
  }

  private fun JsonObject.flag(key: String) = this[key]?.jsonPrimitive?.booleanOrNull
  private fun assertMessage(payload: JsonObject, dispatchMode: String, deliveryIntent: String?) {
    assertEquals("message.dispatch", payload.string("type")); assertEquals("parent", payload.string("threadId"))
    assertEquals(dispatchMode, payload.obj("dispatchMode").string("type"))
    assertEquals(deliveryIntent, payload["deliveryIntent"]?.jsonPrimitive?.content)
    assertEquals("user", payload.string("createdBy")); assertEquals("mobile", payload.string("creationSource"))
    assertEquals("hi", payload.string("text")); assertTrue(payload.string("messageId").isNotBlank())
  }

  @Test fun busySteerableThreadProjectsQueueSteerAndStop() = connected(busy()) {
    val state = client.state.value
    assertTrue(state.canSteer); assertTrue(state.canStop); assertFalse(state.queueHeld)
    assertEquals(listOf(QueuedMessage("q-1", "m-q", "later please", canSendNow = true)), state.queuedMessages)
  }

  @Test fun steerStartsImmediatelyWithSteerIntent() = connected(busy()) {
    client.sendMessage("hi", FollowUpMode.Steer)
    assertMessage(sent().single(), "start_immediately", "steer")
  }

  private fun steerSnapshot(messageId: String, providerTurnId: String?, status: String) = """{"kind":"snapshot","projection":${busy().replace("\"turnItems\":[]",
    """"turnItems":[{"id":"item-steer","type":"user_message","threadId":"parent","runId":"run-1","messageId":"$messageId","inputIntent":"steer","providerTurnId":${providerTurnId?.let { "\"$it\"" }},"status":"$status"}]""")}}"""

  @Test fun aRecordedSteerSettlesBeforeItsLateReplyAndIsNeverResent() = connected(busy(), receipt = null) {
    val send = CoroutineScope(Dispatchers.Default).async { runCatching { client.sendMessage("hi", FollowUpMode.Steer) } }
    val messageId = withTimeout(10_000) { dispatched.receive() }.string("messageId")
    // None of these prove it: another message, a cancelled item, a restart without a provider turn.
    wire.thread(steerSnapshot("unrelated", "turn-1", "completed")); wire.thread(steerSnapshot(messageId, "turn-1", "cancelled")); wire.thread(steerSnapshot(messageId, null, "pending"))
    assertNull(withTimeoutOrNull(1_500) { send.await() })
    wire.thread(steerSnapshot(messageId, "turn-1", "pending"))
    withTimeout(10_000) { send.await() }.getOrThrow()
    assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    // The abandoned reply changes nothing when it does come.
    wire.exit("""{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationCommandRejected"}}]}""")
    delay(200)
    assertEquals(ConnectionStatus.Connected, client.state.value.connection); assertTrue(sent().isEmpty())
    assertFalse("The host may still be finishing it", wire.interrupted())
  }

  @Test fun aRefusalThatArrivesFirstBeatsTheRecordedSteer() = connected(busy(), receipt = null) {
    val send = CoroutineScope(Dispatchers.Default).async { runCatching { client.sendMessage("hi", FollowUpMode.Steer) } }
    val messageId = withTimeout(10_000) { dispatched.receive() }.string("messageId")
    wire.thread(steerSnapshot(messageId, "turn-1", "completed"))
    wire.exit("""{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationCommandRejected"}}]}""")
    val error = withTimeout(10_000) { send.await() }.exceptionOrNull()
    assertTrue(error?.message.orEmpty().startsWith("T3 rejected the message"))
  }

  @Test fun aQueuedMessageStillWaitsForItsReply() = connected(busy(), receipt = null) {
    val send = CoroutineScope(Dispatchers.Default).async { runCatching { client.sendMessage("hi", FollowUpMode.Queue) } }
    val messageId = withTimeout(10_000) { dispatched.receive() }.string("messageId")
    wire.thread(steerSnapshot(messageId, "turn-1", "completed"))
    assertNull(withTimeoutOrNull(1_500) { send.await() })
    wire.exit("""{"_tag":"Success","value":{"sequence":9}}""")
    withTimeout(10_000) { send.await() }.getOrThrow()
  }

  @Test fun theFirstConfigAndALinkCheckReadTheHostClock() {
    var ahead = 3_600_000L
    fun offset() = HostClock.toHost("env-1", 0L)
    connected(busy(), serverTime = { java.time.Instant.ofEpochMilli(System.currentTimeMillis() + ahead).toString() }) {
      assertTrue("${offset()}", offset() in 3_590_000L..3_600_000L)
      ahead = -3_600_000L
      assertTrue(client.verifyLink(10_000))
      withTimeout(10_000) { while (offset() > 0) delay(10) }
      assertTrue("${offset()}", offset() in -3_600_000L..-3_590_000L)
    }
    connected(busy()) {
      assertEquals("A host that reports no time has no offset", 0L, offset())
      assertTrue(client.verifyLink(10_000)); delay(100)
      assertTrue(wire.frames.none { it.string("tag") == "server.probe" })
    }
  }

  @Test fun onlyLiveThreadUpdatesRaiseTheHostClock() {
    fun offset() = HostClock.toHost("env-1", 0L)
    fun ahead(millis: Long) = java.time.Instant.ofEpochMilli(System.currentTimeMillis() + millis).toString()
    fun event(sequence: Int, occurredAt: String) = """{"kind":"event","sequence":$sequence,"event":{"type":"turn-item.updated","threadId":"parent","occurredAt":"$occurredAt",
      "payload":{"id":"b","type":"assistant_message","threadId":"parent","runId":"run-1","nodeId":null,"messageId":"m-b","text":"Hel","ordinal":2,"status":"running","streaming":true}}}"""
    fun delta(sequence: Int, offset: Int, occurredAt: String) =
      """{"kind":"text-delta","sequence":$sequence,"target":"turn-item","id":"b","offset":$offset,"chunk":"lo","occurredAt":"$occurredAt"}"""
    suspend fun Harness.shows(text: String) = withTimeout(10_000) { client.state.first { state -> state.messages.any { it.id == "m-b" && it.text == text } } }
    connected(busy(), serverTime = { ahead(0) }, replay = event(11, ahead(600_000)) + ",") {
      shows("Hel")
      assertTrue("A replay may predate a correction: ${offset()}", offset() < 1_000)
      wire.thread(delta(12, 3, ahead(60_000))); shows("Hello")
      assertTrue("${offset()}", offset() in 50_000L..60_000L)
      wire.thread(delta(13, 5, ahead(-60_000))); shows("Hellolo")
      assertTrue("${offset()}", offset() in 50_000L..60_000L)
      wire.thread(event(14, ahead(120_000))); shows("Hel")
      assertTrue("${offset()}", offset() in 110_000L..120_000L)
    }
    connected(busy(), replay = event(11, ahead(0)) + ",") {
      wire.thread(delta(12, 3, ahead(60_000))); shows("Hello")
      assertEquals("A host that reports no time keeps no offset", 0L, offset())
    }
  }

  @Test fun queueWaitsBehindTheActiveRunWithoutIntent() = connected(busy()) {
    client.sendMessage("hi", FollowUpMode.Queue)
    assertMessage(sent().single(), "queue_after_active", null)
  }

  @Test fun idleThreadStartsImmediatelyInEitherMode() = connected(idle()) {
    assertFalse(client.state.value.canSteer); assertFalse(client.state.value.canStop)
    client.sendMessage("hi", FollowUpMode.Steer); client.sendMessage("hi", FollowUpMode.Queue)
    sent().also { assertEquals(2, it.size) }.forEach { assertMessage(it, "start_immediately", null) }
  }

  @Test fun steerIsRefusedLocallyWhenTheTurnCannotSteer() = connected(busy(steering = false)) {
    assertFalse(client.state.value.canSteer); assertTrue(client.state.value.canStop)
    assertTrue(runCatching { client.sendMessage("hi", FollowUpMode.Steer) }.exceptionOrNull() is IllegalStateException)
    assertTrue(sent().isEmpty()); assertTrue(client.state.value.canWrite)
    client.sendMessage("hi", FollowUpMode.Queue)
    assertMessage(sent().single(), "queue_after_active", null)
  }

  @Test fun stopWithThreadStopSendsOneThreadStop() = connected(busy(), threadStop = true) {
    client.stopThread()
    val stop = sent().single()
    assertEquals("thread.stop", stop.string("type")); assertEquals("parent", stop.string("threadId"))
    assertEquals(setOf("type", "commandId", "threadId"), stop.keys)
  }

  @Test fun stopWithoutThreadStopInterruptsTheLiveRunHoldingTheQueue() = connected(busy()) {
    client.stopThread()
    val interrupt = sent().single()
    assertEquals("run.interrupt", interrupt.string("type")); assertEquals("run-1", interrupt.string("runId"))
    assertEquals(true, interrupt.flag("holdQueue"))
  }

  @Test fun backgroundWorkOnlyStopInterruptsTheLatestRun() = connected(backgroundOnly) {
    val state = client.state.value
    assertNull(state.activeRunId); assertEquals(listOf("cmd-1"), state.backgroundWork.map { it.taskId }); assertTrue(state.canStop)
    client.stopThread()
    val interrupt = sent().single()
    assertEquals("run.interrupt", interrupt.string("type")); assertEquals("run-1", interrupt.string("runId"))
    assertEquals(true, interrupt.flag("holdQueue"))
  }

  @Test fun subagentsOutlivingTheRunCanBeStopped() = connected(subagentsOnly) {
    val state = client.state.value
    assertNull(state.activeRunId); assertTrue(state.backgroundWork.isEmpty()); assertTrue(state.canStop)
  }

  @Test fun subagentOnlyStopWithThreadStopSendsOneThreadStop() = connected(subagentsOnly, threadStop = true) {
    client.stopThread()
    val stop = sent().single()
    assertEquals("thread.stop", stop.string("type")); assertEquals("parent", stop.string("threadId"))
    assertTrue("thread.stop needs no child read", reads.tryReceive().isFailure)
  }

  @Test fun subagentOnlyStopWithoutThreadStopStopsEachStoppableAgentOnce() = connected(subagentsOnly) {
    client.stopThread()
    val sent = sent()
    assertEquals(listOf("subagent.stop", "subagent.stop", "run.interrupt"), sent.map { it.string("type") })
    assertEquals(listOf("native", "task"), sent.take(2).map { it.string("subagentId") })
    assertTrue(sent.take(2).all { it.string("threadId") == "parent" && it.string("runId") == "run-1" })
    assertEquals("child", sent[2].string("threadId")); assertEquals("child-run-2", sent[2].string("runId")); assertEquals(true, sent[2].flag("holdQueue"))
    assertEquals(3, sent.map { it.string("commandId") }.toSet().size)
  }

  @Test fun rejectedAgentStopStillStopsTheOthersThenReports() = connected(subagentsOnly, reject = setOf("subagent.stop")) {
    assertTrue(runCatching { client.stopThread() }.exceptionOrNull() is IllegalStateException)
    assertEquals(listOf("subagent.stop", "subagent.stop", "run.interrupt"), sent().map { it.string("type") })
    assertTrue(client.state.value.canWrite)
  }

  @Test fun unstoppableSubagentOnlyFailsClearlyAndSendsNothing() = connected(unstoppableSubagent) {
    assertTrue(client.state.value.canStop)
    val error = runCatching { client.stopThread() }.exceptionOrNull()
    assertTrue(error?.message.orEmpty().contains("cannot be stopped"))
    assertTrue(sent().isEmpty())
  }

  @Test fun nothingRunningStopFailsAndSendsNothing() = connected(idle()) {
    assertTrue(runCatching { client.stopThread() }.isFailure)
    assertTrue(sent().isEmpty())
  }

  @Test fun queuedRunCommands() = connected(busy()) {
    client.cancelQueuedMessage("q-1")
    client.steerQueuedMessage("q-1")
    val (cancel, promote) = sent()
    assertEquals("queued-run.cancel", cancel.string("type")); assertEquals("q-1", cancel.string("runId"))
    assertEquals(setOf("type", "commandId", "threadId", "runId"), cancel.keys)
    assertEquals("queued-message.promote-to-steer", promote.string("type"))
    assertEquals("q-1", promote.string("queuedRunId")); assertEquals("run-1", promote.string("targetRunId"))
    assertTrue(runCatching { client.cancelQueuedMessage("missing") }.isFailure)
    assertTrue(runCatching { client.resumeQueue(ThreadTarget(client.state.value.environment!!.id, client.state.value.selectedThreadId!!)) }.isFailure)
    assertTrue(sent().isEmpty())
  }

  private fun threeQueued() = busy().replace("""{"id":"q-1","status":"queued","ordinal":2,"userMessageId":"m-q","freshContext":false}]""",
    """{"id":"q-1","status":"queued","ordinal":2,"userMessageId":"m-q"},{"id":"q-2","status":"queued","ordinal":3,"userMessageId":"m-q"},{"id":"q-3","status":"queued","ordinal":4,"userMessageId":"m-q"}]""")

  @Test fun reorderSendsQueuedRunReorderWithTheDestinationsSuccessor() = connected(threeQueued()) {
    assertEquals(listOf("q-1", "q-2", "q-3"), client.state.value.queuedMessages.map { it.runId })
    client.reorderQueuedMessage("q-3", "q-1")
    client.reorderQueuedMessage("q-1", null)
    val (up, last) = sent()
    assertEquals("queued-run.reorder", up.string("type")); assertEquals("q-3", up.string("runId")); assertEquals("q-1", up.string("beforeRunId"))
    assertEquals(setOf("type", "commandId", "threadId", "runId", "beforeRunId"), up.keys)
    assertEquals(JsonNull, last["beforeRunId"]); assertEquals("q-1", last.string("runId"))
  }

  @Test fun reorderRefusesUnknownRunsAndSelfMovesWithoutSending() = connected(threeQueued()) {
    assertTrue(runCatching { client.reorderQueuedMessage("missing", null) }.isFailure)
    assertTrue(runCatching { client.reorderQueuedMessage("q-1", "missing") }.isFailure)
    assertTrue(runCatching { client.reorderQueuedMessage("q-1", "q-1") }.isFailure)
    assertTrue(sent().isEmpty())
  }

  @Test fun reorderIsRefusedAfterDisconnect() = connected(threeQueued()) {
    client.disconnect()
    assertTrue(runCatching { client.reorderQueuedMessage("q-2", null) }.isFailure)
    assertTrue(sent().isEmpty())
  }

  @Test fun promoteIsRefusedWhenTheTurnCannotSteer() = connected(busy(steering = false)) {
    assertTrue(runCatching { client.steerQueuedMessage("q-1") }.isFailure)
    assertTrue(sent().isEmpty())
  }

  private val skillRefusal = """{"_tag":"OrchestrationV2DispatchCommandError","message":"Skills can't join a running turn.","code":"skill_requires_new_turn"}"""

  @Test fun skillRefusalOffersARestartSentAsANewCommandOnlyOnConfirm() = connected(busy(), reject = setOf("queued-message.promote-to-steer"), rejectError = skillRefusal) {
    val offer = (runCatching { client.steerQueuedMessage("q-1") }.exceptionOrNull() as QueuedSkillNeedsNewTurn).restart
    assertEquals(QueuedSkillRestart("env-1", "parent", "q-1", "run-1", "att-1"), offer)
    val first = sent().single()
    assertFalse("restartForSkillAttemptId" in first)
    assertTrue(client.state.value.canWrite)
    val refused = runCatching { client.restartForQueuedSkill(offer) }.exceptionOrNull()
    assertEquals("Skills can't join a running turn.", (refused as QueuedSkillRestartRefused).message)
    val confirm = sent().single()
    assertEquals("queued-message.promote-to-steer", confirm.string("type"))
    assertEquals("q-1", confirm.string("queuedRunId")); assertEquals("run-1", confirm.string("targetRunId"))
    assertEquals("att-1", confirm.string("restartForSkillAttemptId"))
    assertNotEquals(first.string("commandId"), confirm.string("commandId"))
  }

  @Test fun otherRefusalsOfferNoRestart() = connected(busy(), reject = setOf("queued-message.promote-to-steer")) {
    val error = runCatching { client.steerQueuedMessage("q-1") }.exceptionOrNull()
    assertTrue(error is IllegalStateException && error !is QueuedSkillNeedsNewTurn)
  }

  @Test fun aRunWithoutAnAttemptOffersNoRestart() = connected(busy().replace(""","activeAttemptId":"att-1"""", ""), reject = setOf("queued-message.promote-to-steer"), rejectError = skillRefusal) {
    val error = runCatching { client.steerQueuedMessage("q-1") }.exceptionOrNull()
    assertTrue(error is IllegalStateException && error !is QueuedSkillNeedsNewTurn)
  }

  @Test fun skillRestartForAnotherThreadIsRefusedBeforeSending() = connected(busy()) {
    for (other in listOf(QueuedSkillRestart("env-1", "other", "q-1", "run-1", "att-1"), QueuedSkillRestart("env-2", "parent", "q-1", "run-1", "att-1"))) {
      val error = runCatching { client.restartForQueuedSkill(other) }.exceptionOrNull()
      assertEquals("The thread changed; try again", error?.message)
    }
    assertTrue(sent().isEmpty())
    assertTrue(client.state.value.canWrite)
  }

  @Test fun skillRestartIsNotSentAfterDisconnect() = connected(busy()) {
    client.disconnect()
    assertTrue(runCatching { client.restartForQueuedSkill(QueuedSkillRestart("env-1", "parent", "q-1", "run-1", "att-1")) }.isFailure)
    assertTrue(sent().isEmpty())
  }

  @Test fun idleSendNowStartsTheQueuedRunAndHeldQueueResumes() = connected(idle(held = true)) {
    assertTrue(client.state.value.queueHeld)
    client.steerQueuedMessage("q-1")
    client.resumeQueue(ThreadTarget(client.state.value.environment!!.id, client.state.value.selectedThreadId!!))
    val (start, resume) = sent()
    assertEquals("queued-run.start", start.string("type")); assertEquals("q-1", start.string("runId"))
    assertEquals("queue.resume", resume.string("type")); assertEquals(setOf("type", "commandId", "threadId"), resume.keys)
  }

  @Test fun disconnectClearsSteerStopAndTheQueue() = connected(idle(held = true)) {
    client.disconnect()
    val state = client.state.value
    assertFalse(state.canSteer); assertFalse(state.canStop); assertTrue(state.queuedMessages.isEmpty()); assertFalse(state.queueHeld)
  }

  @Test fun selectionChangeMidStopEndsTheLoopWithoutFailingTheSession() {
    val gate = CompletableDeferred<Unit>()
    connected(subagentsOnly, childGate = gate) {
      val stop = CoroutineScope(Dispatchers.Default).async { runCatching { client.stopThread() }.exceptionOrNull() }
      assertEquals("child", withTimeout(30_000) { reads.receive() })
      client.selectThread("other")
      gate.complete(Unit)
      val error = withTimeout(30_000) { stop.await() }
      assertTrue("a local abort is a normal error: $error", error is IllegalStateException && error !is UncertainOutcomeException)
      assertEquals("nothing is sent after the selection changed", listOf("subagent.stop", "subagent.stop"), sent().map { it.string("type") })
      assertEquals(ConnectionStatus.Connected, client.state.value.connection)
    }
  }

  @Test fun malformedReceiptsAreUncertain() {
    for (receipt in listOf("{}", """{"sequence":-1}""", """{"sequence":"9"}""", """{"sequence":1.5}""", "null")) connected(busy(), receipt = receipt) {
      val error = runCatching { client.sendMessage("hi", FollowUpMode.Queue) }.exceptionOrNull()
      assertTrue("$receipt: $error", error is UncertainOutcomeException)
      assertEquals(1, sent().size)
      assertEquals(ConnectionStatus.Error, client.state.value.connection); assertFalse(client.state.value.canWrite)
    }
  }

  @Test fun childWithOnlyBackgroundWorkInterruptsItsLatestRun() = connected(oneChildTask,
    child = """{"thread":{"id":"child"},"runs":[{"id":"c-1","status":"completed","ordinal":1}],
      "turnItems":[{"id":"cmd","type":"command_execution","status":"running","runId":"c-1"}]}""") {
    client.stopThread()
    val (parent, interrupt) = sent()
    assertEquals("subagent.stop", parent.string("type"))
    assertEquals("run.interrupt", interrupt.string("type")); assertEquals("child", interrupt.string("threadId"))
    assertEquals("c-1", interrupt.string("runId")); assertEquals(true, interrupt.flag("holdQueue"))
  }

  @Test fun childWithOnlyAPullRequestWatchIsUnwatched() = connected(oneChildTask,
    child = """{"thread":{"id":"child","pullRequests":[{"host":"github.com","repository":"o/r","number":5,"watch":{},"snapshot":{"state":"merged"}}]},
      "runs":[{"id":"c-1","status":"completed","ordinal":1}],"turnItems":[]}""") {
    client.stopThread()
    val (_, unwatch) = sent()
    assertEquals("thread.pull-request.watch", unwatch.string("type")); assertEquals("child", unwatch.string("threadId"))
    assertEquals(5, unwatch["number"]?.jsonPrimitive?.int); assertEquals(false, unwatch.flag("watching"))
  }

  @Test fun childWorkNothingCanStopIsAPartialFailure() = connected(oneChildTask,
    child = """{"thread":{"id":"child"},"runs":[{"id":"c-1","status":"completed","ordinal":1}],"turnItems":[],
      "subagents":[{"id":"nested","threadId":"child","runId":"c-1","origin":"provider_native","driver":"codex","prompt":"p","status":"running"}]}""") {
    val error = runCatching { client.stopThread() }.exceptionOrNull()
    assertTrue("$error", error?.message.orEmpty().contains("could not be stopped"))
    assertEquals(listOf("subagent.stop"), sent().map { it.string("type") })
    assertTrue(client.state.value.canWrite)
  }

  @Test fun aChildSharedByTwoTasksIsStoppedOnce() = connected(sharedChild) {
    client.stopThread()
    val sent = sent()
    assertEquals(listOf("subagent.stop", "run.interrupt", "subagent.stop"), sent.map { it.string("type") })
    assertEquals(listOf("task-a", "task-b"), sent.filter { it.string("type") == "subagent.stop" }.map { it.string("subagentId") })
    assertEquals(listOf("child"), generateSequence { reads.tryReceive().getOrNull() }.toList())
  }

  @Test fun sendNowPromotesDuringCompactionThatBlocksTheComposer() = connected(busy(items =
    """[{"position":1,"item":{"id":"c","type":"compaction","status":"running","runId":"run-1"}}]""")) {
    assertFalse(client.state.value.canSteer); assertTrue(client.state.value.queuedMessages.single().canSendNow)
    client.steerQueuedMessage("q-1")
    assertEquals("queued-message.promote-to-steer", sent().single().string("type"))
  }

  @Test fun freshContextMessageCannotBePromoted() = connected(busy(freshContext = true)) {
    assertTrue(client.state.value.canSteer); assertFalse(client.state.value.queuedMessages.single().canSendNow)
    assertTrue(runCatching { client.steerQueuedMessage("q-1") }.isFailure)
    assertTrue(sent().isEmpty()); assertTrue(client.state.value.canWrite)
  }

  @Test fun freshContextMessageMayReplaceACompactTurn() = connected(busy(steering = false, freshContext = true, activeText = "/compact")) {
    assertTrue(client.state.value.queuedMessages.single().canSendNow)
    client.steerQueuedMessage("q-1")
    assertEquals("queued-message.promote-to-steer", sent().single().string("type"))
  }
}
