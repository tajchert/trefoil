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
import java.io.ByteArrayInputStream
import java.util.Collections

class AttachmentUploadTest {
    private fun config(capabilities: String) = Json.parseToJsonElement("""{"environment":{"capabilities":$capabilities}}""").jsonObject
    private fun source(kind: AttachmentKind = AttachmentKind.Image, bytes: ByteArray = "png-bytes".toByteArray(), size: Long = bytes.size.toLong(), name: String = "shot.png", mime: String = "image/png") =
        AttachmentSource(kind, name, mime, size) { ByteArrayInputStream(bytes) }

    @Test fun supportNeedsLiteralTrueAndCapsFilesAt50Mb() {
        assertNull(attachmentUploadSupport(Json.parseToJsonElement("{}").jsonObject))
        assertNull(attachmentUploadSupport(config("""{}""")))
        assertNull(attachmentUploadSupport(config("""{"attachmentUploads":"true"}""")))
        assertNull(attachmentUploadSupport(config("""{"attachmentUploads":false}""")))
        assertEquals("Images only without a file cap", AttachmentUploadSupport(null), attachmentUploadSupport(config("""{"attachmentUploads":true}""")))
        assertEquals(AttachmentUploadSupport(1024), attachmentUploadSupport(config("""{"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":1024}}""")))
        assertEquals("A direct-route cap is clamped", AttachmentUploadSupport(AttachmentLimits.MAX_FILE_BYTES), attachmentUploadSupport(config("""{"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":2147483648,"tailscalePeer":true}}""")))
        assertEquals(AttachmentUploadSupport(null), attachmentUploadSupport(config("""{"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":"9"}}""")))
        assertEquals(AttachmentUploadSupport(null), attachmentUploadSupport(config("""{"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":0}}""")))
    }

    @Test fun inputOmitsTypeForImagesAndNamesFiles() {
        val image = attachmentUploadInput(source(mime = "image/PNG", name = "/sdcard/shot.png"))
        assertNull(image["type"])
        assertEquals("shot.png", image.string("name")); assertEquals("image/png", image.string("mimeType"))
        assertEquals(9L, image["sizeBytes"]!!.jsonPrimitive.long)
        val file = attachmentUploadInput(source(AttachmentKind.File, name = "notes.txt", mime = "text/plain"))
        assertEquals("file", file.string("type")); assertEquals("text/plain", file.string("mimeType"))
    }

    @Test fun slotIsAnExactSameOriginUploadPath() {
        fun slot(id: String = "pending_1", url: String = "/api/attachments/upload/tok.sig", expires: String = "4102444800000") =
            attachmentUploadSlot(Json.parseToJsonElement("""{"attachmentId":"$id","relativeUrl":"$url","expiresAt":$expires}"""))
        assertEquals(AttachmentUploadSlot("pending_1", "/api/attachments/upload/tok.sig"), slot())
        assertNull(slot(url = "https://evil.example/api/attachments/upload/x"))
        assertNull(slot(url = "//evil.example/api/attachments/upload/x"))
        assertNull(slot(url = "/api/attachments/upload/x?y=1"))
        assertNull(slot(url = "/api/attachments/upload/.."))
        assertNull(slot(url = "/api/assets/x"))
        assertNull(slot(id = "../x"))
        assertNull(slot(id = ""))
        assertEquals("A skewed device clock does not reject the slot; the server enforces expiry", "pending_1", slot(expires = "500")?.attachmentId)
        assertNull(slot(expires = "\"4102444800000\""))
        assertNull(attachmentUploadSlot(JsonPrimitive("x")))
    }

    @Test fun referencesCarryKindIdNameTypeAndSize() {
        val refs = attachmentReferences(listOf(UploadedAttachment(AttachmentKind.Image, "a1", "shot.png", "image/png", 9), UploadedAttachment(AttachmentKind.File, "a2", "n.txt", "text/plain", 3)))
        assertEquals(2, refs.size)
        val image = refs[0].jsonObject
        assertEquals("image", image.string("type")); assertEquals("a1", image.string("id")); assertEquals("shot.png", image.string("name"))
        assertEquals("image/png", image.string("mimeType")); assertEquals(9L, image["sizeBytes"]!!.jsonPrimitive.long)
        assertEquals("file", refs[1].jsonObject.string("type"))
        assertTrue(attachmentReferences(emptyList()).isEmpty())
        assertThrows(IllegalStateException::class.java) { attachmentReferences(listOf(UploadedAttachment(AttachmentKind.File, "bad id", "n", "text/plain", 1))) }
    }

    private fun withUploadServer(vararg responses: MockResponse, block: suspend (MockWebServer, SavedEnvironment) -> Unit) = runBlocking {
        val server = MockWebServer(); responses.forEach(server::enqueue); server.start()
        try { block(server, SavedEnvironment("e", "Fixture", server.url("/").toString(), "secret-token")) } finally { server.shutdown() }
    }

    @Test fun uploaderPostsExactBytesWithoutCredentials() = withUploadServer(MockResponse().setResponseCode(204)) { server, env ->
        val progress = Collections.synchronizedList(mutableListOf<Long>())
        val http = OkHttpClient.Builder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl) = listOf(Cookie.parse(url, "session=leak")!!)
        }).build()
        SignedAttachmentUploader(http).upload(env, "/api/attachments/upload/tok.sig", source(), { sent, _ -> progress += sent }, { true })
        val request = server.takeRequest()
        assertEquals("POST", request.method); assertEquals("/api/attachments/upload/tok.sig", request.path)
        assertEquals("png-bytes", request.body.readUtf8())
        assertEquals("9", request.getHeader("Content-Length")); assertEquals("image/png", request.getHeader("Content-Type"))
        assertNull("The signed path is the authorization", request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
        assertEquals(9L, progress.last())
    }

    @Test fun uploaderMapsFailuresAndNeverFollowsRedirects() {
        withUploadServer(MockResponse().setResponseCode(413)) { _, env ->
            val error = runCatching { SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/t", source(), { _, _ -> }, { true }) }.exceptionOrNull()
            assertEquals("This connection accepts files up to 50 MB", error?.message)
        }
        withUploadServer(MockResponse().setResponseCode(307).setHeader("Location", "/api/attachments/upload/other")) { server, env ->
            val error = runCatching { SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/t", source(), { _, _ -> }, { true }) }.exceptionOrNull()
            assertEquals("Upload failed (HTTP 307)", error?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun uploaderRefusesAFileThatChangedSizeOrAForeignTarget() = withUploadServer(MockResponse().setResponseCode(204)) { _, env ->
        val grown = runCatching { SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/t", source(size = 4), { _, _ -> }, { true }) }.exceptionOrNull()
        assertEquals("The file changed while it was uploading; attach it again", grown?.message)
        val foreign = runCatching { SignedAttachmentUploader(OkHttpClient()).upload(env, "https://evil.example/api/attachments/upload/t", source(), { _, _ -> }, { true }) }.exceptionOrNull()
        assertEquals("Server returned an invalid upload address", foreign?.message)
        val publicHttp = runCatching { SignedAttachmentUploader(OkHttpClient()).upload(env.copy(baseUrl = "http://example.com/"), "/api/attachments/upload/t", source(), { _, _ -> }, { true }) }.exceptionOrNull()
        assertTrue("Public HTTP stays blocked", publicHttp is PairingException)
    }

    // --- T3Client wiring against a fixture server ---

    private val descriptor = """{"environmentId":"env-1","label":"Test","orchestrationProtocolVersion":2,"capabilities":{}}"""
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun success(id: String, value: String) = """{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}"""
    private val thread = """{"thread":{"id":"t","runtimeMode":"full-access","modelSelection":{"instanceId":"codex","model":"gpt-5"}},"messages":[],"runs":[],"turnItems":[],"runtimeRequests":[]}"""

    private class Fixture(val client: T3Client, val requests: MutableList<JsonObject>, val uploads: MutableList<RecordedRequest>) {
        fun payloads(tag: String) = synchronized(requests) { requests.filter { it.string("tag") == tag }.map { it.obj("payload") } }
    }

    private fun withServer(capabilities: String, uploadStatus: Int = 204, block: suspend (Fixture) -> Unit) = runBlocking {
        val config = """{"environment":{"capabilities":$capabilities},"settings":{},"providers":[{"instanceId":"codex","driver":"codex","enabled":true,"models":[{"slug":"gpt-5","name":"GPT-5"}]}]}"""
        val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
        val uploads = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        val listener = object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = EffectRpc.decode(text).single(); if (frame.string("_tag") != "Request") return
                requests.add(frame)
                val id = frame.string("id")
                when (frame.string("tag")) {
                    "server.getConfig" -> webSocket.send(success(id, config))
                    "subscribeServerConfig" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"version":1,"type":"snapshot","config":$config}]}""")
                    "orchestration.subscribeShell" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","snapshot":{"projects":[{"id":"p","title":"Project","workspaceRoot":"/fixture/p"}],"threads":[{"id":"t","projectId":"p","title":"Thread","status":"idle"}],"archivedThreads":[]}},{"kind":"synchronized"}]}""")
                    "orchestration.subscribeThread" -> webSocket.send("""{"_tag":"Chunk","requestId":"$id","values":[{"kind":"snapshot","projection":$thread},{"kind":"synchronized"}]}""")
                    "orchestration.getThreadProjection" -> webSocket.send(success(id, thread))
                    "orchestration.dispatchCommand" -> webSocket.send(success(id, """{"sequence":4}"""))
                    "orchestration.launchThread" -> webSocket.send(success(id, """{"threadId":"t-new","projection":${thread.replace("\"id\":\"t\"", "\"id\":\"t-new\"")},"resumed":false,"sequence":5}"""))
                    "attachments.createUploadUrl" -> webSocket.send(success(id, """{"attachmentId":"pending_abc","relativeUrl":"/api/attachments/upload/tok.sig","expiresAt":4102444800000}"""))
                    "attachments.delete" -> webSocket.send(success(id, "{}"))
                }
            }
        }
        val queue = LinkStateTolerantQueue()
        val server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path.orEmpty().startsWith("/api/attachments/upload/")) { uploads += request; MockResponse().setResponseCode(uploadStatus) }
                else queue.dispatch(request)
        }
        server.start()
        queue.enqueueResponse(json(descriptor))
        queue.enqueueResponse(json("""{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}"""))
        queue.enqueueResponse(json("""{"ticket":"fixture-ticket"}"""))
        queue.enqueueResponse(MockResponse().withWebSocketUpgrade(listener))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, requestTimeoutMillis = 10_000)
        try {
            client.connect(SavedEnvironment("env-1", "Test", server.url("/").toString(), "fixture-token"))
            withTimeout(5_000) { client.state.first { it.canWrite } }
            block(Fixture(client, requests, uploads))
        } finally { client.close(); scope.cancel(); runCatching { server.shutdown() } }
    }

    @Test fun uploadThenSendReferencesTheAttachment() = withServer("""{"attachmentUploads":true,"fileAttachments":{"maxUploadBytes":1048576}}""") { f ->
        assertEquals(AttachmentUploadSupport(1_048_576), f.client.state.value.attachmentUploads)
        val uploaded = f.client.uploadAttachment("env-1", source())
        assertEquals(UploadedAttachment(AttachmentKind.Image, "pending_abc", "shot.png", "image/png", 9), uploaded)
        val minted = f.payloads("attachments.createUploadUrl").single()
        assertNull(minted["type"]); assertEquals("shot.png", minted.string("name"))
        val upload = f.uploads.single()
        assertEquals("png-bytes", upload.body.readUtf8())
        assertNull(upload.getHeader("Authorization"))

        f.client.selectThread("t"); withTimeout(5_000) { f.client.state.first { it.canWrite && it.selectedThreadId == "t" } }
        f.client.sendMessage("look", null, listOf(uploaded))
        val attachments = f.payloads("orchestration.dispatchCommand").single()["attachments"] as JsonArray
        assertEquals("pending_abc", attachments.single().jsonObject.string("id"))
        assertEquals("image", attachments.single().jsonObject.string("type"))

        val draft = ThreadDraft("p", ModelOption("codex", "gpt-5"), RuntimeMode.FullAccess, threadId = "t-new", commandId = "launch-1")
        f.client.launchThread(draft, "start", listOf(uploaded))
        val launched = f.payloads("orchestration.launchThread").single().obj("initialMessage")["attachments"] as JsonArray
        assertEquals("pending_abc", launched.single().jsonObject.string("id"))
        assertTrue("Nothing was released", f.payloads("attachments.delete").isEmpty())
    }

    @Test fun failedTransferReleasesTheSlotOnceAndKeepsTheSession() = withServer("""{"attachmentUploads":true}""", uploadStatus = 507) { f ->
        val error = runCatching { f.client.uploadAttachment("env-1", source()) }.exceptionOrNull()
        assertEquals("The server does not have enough disk space for this file", error?.message)
        withTimeout(5_000) { while (f.payloads("attachments.delete").isEmpty()) delay(20) }
        assertEquals("pending_abc", f.payloads("attachments.delete").single().string("attachmentId"))
        assertEquals("No retry", 1, f.uploads.size)
        assertTrue(f.client.state.value.canWrite)
        val file = runCatching { f.client.uploadAttachment("env-1", source(AttachmentKind.File, name = "a.txt", mime = "text/plain")) }.exceptionOrNull()
        assertEquals("Images-only servers refuse files before any request", "This server does not accept file attachments", file?.message)
        assertEquals(1, f.payloads("attachments.createUploadUrl").size)
    }

    @Test fun serversWithoutTheCapabilityTakeNoUploads() = withServer("""{}""") { f ->
        assertNull(f.client.state.value.attachmentUploads)
        val error = runCatching { f.client.uploadAttachment("env-1", source()) }.exceptionOrNull()
        assertEquals("This server does not accept attachments", error?.message)
        assertTrue(f.payloads("attachments.createUploadUrl").isEmpty())
        val wrongMachine = runCatching { f.client.uploadAttachment("env-2", source()) }.exceptionOrNull()
        assertEquals("Machine changed; attach the file again", wrongMachine?.message)
    }
}
