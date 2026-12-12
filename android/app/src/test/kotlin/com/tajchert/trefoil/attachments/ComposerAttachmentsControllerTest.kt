package com.tajchert.trefoil.attachments

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraftKey
import java.io.ByteArrayInputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class ComposerAttachmentsControllerTest {
    private class Fake : TrefoilClient {
        override val state = MutableStateFlow(ClientState())
        val uploads = mutableListOf<String>()
        val released = mutableListOf<String>()
        var gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var failure: Exception? = null
        override suspend fun uploadAttachment(environmentId: String, source: AttachmentSource, onProgress: (Long, Long) -> Unit): UploadedAttachment {
            uploads += source.name
            onProgress(source.sizeBytes / 2, source.sizeBytes)
            gate.await()
            failure?.let { failure = null; throw it }
            return UploadedAttachment(source.kind, "id-${source.name}", source.name, source.mimeType, source.sizeBytes)
        }
        override suspend fun releaseAttachment(environmentId: String, attachmentId: String) { released += attachmentId }
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private val key = ComposerDraftKey.Reply("env", "t")
    private fun pick(name: String) = AttachmentPick(name, true) { AttachmentSource(AttachmentKind.Image, name, "image/png", 4) { ByteArrayInputStream(ByteArray(4)) } }

    @Test fun uploadsHoldTheSendUntilReadyAndSentDropsOnlyThose() = runBlocking {
        val fake = Fake(); fake.gate = CompletableDeferred()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png")))
        yield()
        assertNull("Uploading holds the send", controller.ready(key))
        assertEquals(0.5f, controller.state.value.getValue(key).single().progress)
        assertEquals("Wait for attachments to finish uploading", attachmentSendHold(controller.state.value.getValue(key)))
        fake.gate.complete(Unit); yield(); yield()
        val ready = controller.ready(key)!!
        assertEquals(listOf("id-a.png"), ready.map { it.id })
        controller.add(key, listOf(pick("b.png"))); yield(); yield()
        controller.sent(key, ready)
        assertEquals(listOf("b.png"), controller.state.value.getValue(key).map { it.name })
        assertTrue("Sent attachments belong to the message, not released", fake.released.isEmpty())
    }

    @Test fun failureKeepsTheChipAndRetryIsExplicit() = runBlocking {
        val fake = Fake(); fake.failure = IllegalStateException("The upload slot expired; try again")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        val failed = controller.state.value.getValue(key).single()
        assertEquals("The upload slot expired; try again", failed.error)
        assertNull(controller.ready(key))
        assertEquals("No automatic retry", 1, fake.uploads.size)
        controller.retry(key, failed.id); yield(); yield()
        assertEquals(2, fake.uploads.size)
        assertNotNull(controller.ready(key))
    }

    @Test fun removingAnUploadedAttachmentReleasesIt() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        controller.remove(key, controller.state.value.getValue(key).single().id); yield()
        assertEquals(listOf("id-a.png"), fake.released)
        assertNull(controller.state.value[key])
        assertEquals("An empty draft sends without attachments", emptyList<UploadedAttachment>(), controller.ready(key))
    }

    @Test fun removingDuringUploadCancelsIt() = runBlocking {
        val fake = Fake(); fake.gate = CompletableDeferred()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); yield()
        controller.remove(key, controller.state.value.getValue(key).single().id)
        fake.gate.complete(Unit); yield(); yield()
        assertNull(controller.state.value[key])
        assertTrue(fake.released.isEmpty())
    }
}
