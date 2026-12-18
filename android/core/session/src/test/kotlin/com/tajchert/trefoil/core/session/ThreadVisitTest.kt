package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

private object Actions {
  val None = ThreadVisitTracker.Action.None
  fun Send(opened: Boolean) = ThreadVisitTracker.Action.Send(opened)
  fun Wait(millis: Long) = ThreadVisitTracker.Action.Wait(millis)
}

class ThreadVisitTrackerTest {
  private val a = Actions
  @Test fun opensOnceThenThrottlesActivityVisits() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    assertEquals(a.None, t.evaluate("t1", eligible = false, revision = 1, nowMillis = 0))
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 0))
    assertEquals("no new activity", a.None, t.evaluate("t1", true, 1, 50_000))
    assertEquals(a.Wait(7_000), t.evaluate("t1", true, 2, 3_000))
    assertEquals(a.Send(false), t.evaluate("t1", true, 2, 10_000))
    assertEquals(a.None, t.evaluate("t1", true, 2, 30_000))
  }
  @Test fun otherThreadsAndResetsAreHandled() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    assertEquals(a.None, t.evaluate("t2", true, 1, 0))
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 0))
    t.reset("t1")
    assertEquals("a new subscription opens again", a.Send(true), t.evaluate("t1", true, 1, 1))
    t.reset(null)
    assertEquals(a.None, t.evaluate(null, true, 1, 2))
  }
  @Test fun markUnreadStaysUntilNewActivityOrAReturn() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 0, "u1"))
    t.markUnread("t1", "u1")
    assertEquals("its own update is not a visit", a.None, t.evaluate("t1", true, 2, 60_000, "u1"))
    assertEquals("new activity is", a.Send(false), t.evaluate("t1", true, 3, 70_000, "u2"))
    t.markUnread("t1", "u2")
    t.returned()
    assertEquals("coming back reads it", a.Send(true), t.evaluate("t1", true, 3, 71_000, "u2"))
    t.returned()
    assertEquals("a plain return adds nothing", a.None, t.evaluate("t1", true, 3, 90_000, "u2"))
    t.markUnread("t2", "u9")
    assertEquals(a.Send(false), t.evaluate("t1", true, 4, 100_000, "u3"))
  }
  @Test fun aCompletionNoVisitCoversSkipsTheThrottle() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    val done = "2026-11-12T10:00:03Z"
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 0, "2026-11-12T10:00:00Z"))
    assertEquals(a.Send(false), t.evaluate("t1", true, 2, 3_000, done, unseenCompletion = done))
    // The row still reads unseen until the echo lands: the sent visit covers it, so activity is throttled again.
    assertEquals(a.Wait(9_000), t.evaluate("t1", true, 3, 4_000, "2026-11-12T10:00:04Z", unseenCompletion = done))
  }
  @Test fun aRefusedMarkUnreadGivesThePendingOpenBack() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    val undo = t.markUnread("t1", "u1")!!
    assertEquals(a.None, t.evaluate("t1", true, 1, 0, "u1"))
    undo()
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 1, "u1"))
    val late = t.markUnread("t1", "u1")!!
    t.reset("t1")
    assertEquals(a.Send(true), t.evaluate("t1", true, 1, 2, "u1"))
    late()
    assertEquals("an undo after a reset does nothing", a.None, t.evaluate("t1", true, 1, 50_000, "u1"))
    assertNull(t.markUnread("t2", "u1"))
  }
  @Test fun markUnreadOnARepaintTakesTheFirstLiveWatermark() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    // Marked while a cached repaint (older `updatedAt`) shows: not eligible, not live.
    t.markUnread("t1", "u-cached", live = false)
    assertEquals(a.None, t.evaluate("t1", false, 1, 0, "u-cached", live = false))
    assertEquals("the live snapshot re-arms the mark, it is not new activity", a.None, t.evaluate("t1", true, 2, 1_000, "u-live", live = true))
    assertEquals(a.None, t.evaluate("t1", true, 3, 60_000, "u-live"))
    assertEquals("activity after it is", a.Send(false), t.evaluate("t1", true, 4, 70_000, "u-next"))
    // A mark on the live projection is taken as is.
    t.markUnread("t1", "u-next")
    assertEquals(a.Send(false), t.evaluate("t1", true, 5, 90_000, "u-later"))
  }
  @Test fun markUnreadBeforeTheOpenCancelsIt() {
    val t = ThreadVisitTracker(10_000); t.reset("t1")
    t.markUnread("t1", "u1")
    assertEquals(a.None, t.evaluate("t1", true, 1, 0, "u1"))
  }
  @Test fun commandUsesThreadUpdatedAtAndOmitsOpenedWhenFalse() {
    val projection = Json.parseToJsonElement("""{"thread":{"updatedAt":"2026-11-12T10:00:00.000Z"}}""").jsonObject
    val open = ThreadVisitTracker.command("t1", projection, true)!!
    assertEquals(setOf("type", "commandId", "threadId", "visitedAt", "opened"), open.keys)
    assertEquals("2026-11-12T10:00:00.000Z", open.string("visitedAt"))
    val activity = ThreadVisitTracker.command("t1", projection, false)!!
    assertEquals(setOf("type", "commandId", "threadId", "visitedAt"), activity.keys)
    assertNull("no updatedAt, no visit", ThreadVisitTracker.command("t1", JsonObject(emptyMap()), false))
    assertNull(ThreadVisitTracker.command("t1", Json.parseToJsonElement("""{"thread":{"updatedAt":"soon"}}""").jsonObject, true))
  }
}

/** `thread.visit` over the fixture socket; never real threads. */
class ThreadVisitTest {
  private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
  private val descriptor = """{"environmentId":"env-1","label":"Test","orchestrationProtocolVersion":2,"capabilities":{}}"""

  private class Streams { @Volatile var shell: (String) -> Unit = {}; @Volatile var thread: (String) -> Unit = {} }

  private fun session(rejectVisit: Boolean = false, viewing: Boolean = true, streams: Streams = Streams(), shellThreads: String = "",
      block: suspend (T3Client, Channel<JsonObject>) -> Unit) = runBlocking {
    val server = MockWebServer(); server.start()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = T3Client(scope)
    val dispatched = Channel<JsonObject>(Channel.UNLIMITED)
    val projection = """{"thread":{"id":"t1","updatedAt":"2026-11-12T10:00:00.000Z"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[],"subagents":[]}"""
    val listener = object : WebSocketListener() {
      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
      override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
        val id = frame.string("id")
        fun success(value: String) = webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""")
        when (frame.string("tag")) {
          "server.getConfig" -> success("""{"providers":[],"environment":{"capabilities":{}}}""")
          "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":{"providers":[],"environment":{"capabilities":{}}}}]}""")
          "orchestration.subscribeShell" -> {
            streams.shell = { webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[$it]}""") }
            streams.shell("""{"kind":"snapshot","snapshot":{"projects":[],"threads":[$shellThreads]}},{"kind":"synchronized"}""")
          }
          "orchestration.subscribeThread" -> {
            streams.thread = { webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[$it]}""") }
            streams.thread("""{"kind":"snapshot","projection":$projection},{"kind":"synchronized"}""")
          }
          "orchestration.dispatchCommand" -> {
            dispatched.trySend(frame.obj("payload"))
            if (rejectVisit) webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":[{"_tag":"Fail","error":{"_tag":"OrchestrationCommandRejected"}}]}}""")
            else success("""{"sequence":9}""")
          }
        }
      }
    }
    try {
      server.enqueue(json(descriptor)); server.enqueue(json("""{"authenticated":true,"permissions":["orchestration:operate"]}""")); server.enqueue(MockResponse().withWebSocketUpgrade(listener))
      client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "secret"))
      withTimeout(30_000) { client.state.first { it.canWrite } }
      client.setThreadViewing(viewing)
      client.selectThread("t1")
      withTimeout(30_000) { client.state.first { it.canWrite && it.selectedThreadId == "t1" } }
      block(client, dispatched)
    } finally { client.disconnect(); scope.cancel(); runCatching { server.shutdown() } }
  }

  @Test fun openingALoadedThreadSendsOneOpenedVisit() = session { client, dispatched ->
    val visit = withTimeout(30_000) { dispatched.receive() }
    assertEquals("thread.visit", visit.string("type")); assertEquals("t1", visit.string("threadId"))
    assertEquals("2026-11-12T10:00:00.000Z", visit.string("visitedAt")); assertEquals(true, visit["opened"]?.jsonPrimitive?.booleanOrNull)
    delay(300); assertTrue(dispatched.tryReceive().isFailure); assertTrue(client.state.value.canWrite)
  }

  @Test fun aRunFinishingOnTheOpenThreadIsVisitedWithoutWaitingOutTheThrottle() {
    val streams = Streams()
    val row = """{"id":"t1","projectId":"p","title":"T","status":"running","lastVisitedAt":"2026-11-12T10:00:00.000Z"}"""
    session(streams = streams, shellThreads = row) { _, dispatched ->
      withTimeout(5000) { dispatched.receive() }
      val finished = "2026-11-12T10:00:02.000Z"
      streams.thread("""{"kind":"snapshot","projection":{"thread":{"id":"t1","updatedAt":"$finished"},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[],"subagents":[]}}""")
      streams.shell("""{"kind":"thread.patched","location":"active","threadId":"t1","patch":{"status":"completed","latestRunCompletedAt":"$finished"}}""")
      // Well inside the 10 s throttle.
      assertEquals(finished, withTimeout(5000) { dispatched.receive() }.string("visitedAt"))
    }
  }

  @Test fun rejectedVisitStaysSilentAndKeepsWrites() = session(rejectVisit = true) { client, dispatched ->
    withTimeout(30_000) { dispatched.receive() }
    delay(300)
    assertTrue(client.state.value.canWrite); assertNull(client.state.value.error); assertTrue(dispatched.tryReceive().isFailure)
  }

  @Test fun backgroundedAppSendsNoVisit() = session(viewing = false) { client, dispatched ->
    delay(300); assertTrue(dispatched.tryReceive().isFailure)
    client.setThreadViewing(true)
    assertEquals(true, withTimeout(30_000) { dispatched.receive() }["opened"]?.jsonPrimitive?.booleanOrNull)
  }
}
