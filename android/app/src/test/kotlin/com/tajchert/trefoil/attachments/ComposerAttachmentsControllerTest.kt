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
    private val discarded = mutableListOf<String>()
    private fun pick(name: String) = AttachmentPick(name, true, prepare = { AttachmentSource(AttachmentKind.Image, name, "image/png", 4) { ByteArrayInputStream(ByteArray(4)) } },
        discard = { final -> discarded += "$name:$final" })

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

    @Test fun placeholdersHoldTheSendUntilFilled() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        val ids = controller.reserve(key, 2)
        assertNull("A send right after picking waits for the picks", controller.ready(key))
        controller.fill(key, ids, listOf(pick("a.png"))); yield(); yield()
        assertEquals("An unfilled placeholder goes", listOf("a.png"), controller.state.value.getValue(key).map { it.name })
        assertEquals(listOf("id-a.png"), controller.ready(key)!!.map { it.id })
        val dropped = controller.reserve(key, 1)
        controller.drop(key, dropped)
        assertEquals(1, controller.state.value.getValue(key).size)
    }

    @Test fun aRemovedPlaceholderDiscardsItsPick() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        val ids = controller.reserve(key, 1)
        controller.remove(key, ids.single())
        controller.fill(key, ids, listOf(pick("a.png"))); yield()
        assertNull(controller.state.value[key])
        assertTrue(fake.uploads.isEmpty())
        assertEquals(listOf("a.png:true"), discarded)
    }

    @Test fun removeIsRefusedWhileASendIsInFlight() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        val files = controller.ready(key)!!
        assertTrue(controller.begin(key, files))
        assertFalse("A double tap does not send again", controller.begin(key, files))
        val item = controller.state.value.getValue(key).single()
        assertTrue(item.sending)
        controller.remove(key, item.id); yield()
        assertTrue("Still referenced by the dispatch", fake.released.isEmpty())
        controller.settle(key, files, accepted = false)
        assertFalse(controller.state.value.getValue(key).single().sending)
        assertTrue(controller.begin(key, files))
        controller.settle(key, files, accepted = true)
        assertNull(controller.state.value[key])
        assertTrue(fake.released.isEmpty())
        assertEquals("Local copies go once sent", listOf("a.png:true"), discarded)
    }

    @Test fun retryDiscardsCopiesButKeepsTheSource() = runBlocking {
        val fake = Fake(); fake.failure = IllegalStateException("Upload failed")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        controller.retry(key, controller.state.value.getValue(key).single().id); yield(); yield()
        assertEquals(listOf("a.png:false"), discarded)
        controller.remove(key, controller.state.value.getValue(key).single().id)
        assertEquals(listOf("a.png:false", "a.png:true"), discarded)
    }
}
