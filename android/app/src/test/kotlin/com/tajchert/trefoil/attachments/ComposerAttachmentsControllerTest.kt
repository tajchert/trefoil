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
        override val state = MutableStateFlow(online("env"))
        /** Runs when an upload is released by [gate], before it answers: breaks the connection under it. */
        var duringUpload: () -> Unit = {}
        val uploads = mutableListOf<String>()
        val released = mutableListOf<String>()
        var gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var failure: Exception? = null
        override suspend fun uploadAttachment(environmentId: String, source: AttachmentSource, onProgress: (Long, Long) -> Unit): UploadedAttachment {
            uploads += source.name
            check(state.value.canWriteThreads) { "Wait for a fresh connection before writing" }
            onProgress(source.sizeBytes / 2, source.sizeBytes)
            gate.await()
            duringUpload()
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

    private companion object {
        fun online(environmentId: String) = ClientState(
            environment = SavedEnvironment(environmentId, "Fixture", "https://example.test", "fixture"),
            connection = ConnectionStatus.Connected, canWriteThreads = true, shellLive = true, attachmentUploads = AttachmentUploadSupport(null))
        fun offline(environmentId: String) = online(environmentId).copy(connection = ConnectionStatus.Error, canWriteThreads = false, shellLive = false)
    }

    private fun Fake.breakNextUpload() {
        duringUpload = { duringUpload = {}; state.value = offline("env"); throw IllegalStateException("Connection changed; upload cancelled") }
    }

    private suspend fun settleCoroutines() = repeat(10) { yield() }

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

    @Test fun movedAttachmentsKeepTheirPicksAndUploadAgainOnRetry() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        val target = ComposerDraftKey.Reply("env-b", "t2")
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        fake.gate = CompletableDeferred()
        controller.add(key, listOf(pick("b.png"))); yield()
        assertTrue(controller.move(key, target)); yield()
        assertNull(controller.state.value[key])
        val moved = controller.state.value.getValue(target)
        assertEquals(listOf("a.png", "b.png"), moved.map { it.name })
        assertTrue(moved.all { it.uploaded == null && it.error == ATTACHMENT_MOVED })
        assertNull("The send holds instead of going out without them", controller.ready(target))
        assertEquals("The copy on the old machine goes", listOf("id-a.png"), fake.released)
        assertTrue("The picks stay", discarded.isEmpty())
        fake.gate.complete(Unit); yield(); yield()
        assertEquals("A cancelled upload reports nowhere", moved, controller.state.value.getValue(target))
        moved.forEach { controller.retry(target, it.id) }
        settleCoroutines()
        assertNull("Nothing uploads until the target machine is the connected one", controller.ready(target))
        fake.state.value = online("env-b")
        settleCoroutines()
        assertEquals(listOf("id-a.png", "id-b.png"), controller.ready(target)!!.map { it.id })
    }

    @Test fun attachmentsStayWhileTheyCannotMove() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        val target = ComposerDraftKey.Reply("env-b", "t2")
        controller.add(key, listOf(pick("a.png"))); yield(); yield()
        val files = controller.ready(key)!!
        controller.begin(key, files)
        assertFalse("In a message being sent", controller.move(key, target))
        controller.settle(key, files, accepted = false)
        val reserved = controller.reserve(key, 1)
        assertFalse("Still being picked", controller.move(key, target))
        controller.drop(key, reserved)
        val other = controller.reserve(target, 1)
        assertFalse("The target has its own", controller.move(key, target))
        controller.drop(target, other)
        assertEquals(files, controller.ready(key))
        assertTrue(controller.move(key, target))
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

    @Test fun anUploadBrokenByALostConnectionRestartsOnReconnect() = runBlocking {
        val fake = Fake(); fake.breakNextUpload()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        val waiting = controller.state.value.getValue(key).single()
        assertNull("No failure while the connection is down", waiting.error)
        assertTrue(waiting.pending)
        assertEquals(1, fake.uploads.size)
        fake.state.value = online("env"); settleCoroutines()
        assertEquals(2, fake.uploads.size)
        assertEquals(listOf("id-a.png"), controller.ready(key)!!.map { it.id })
    }

    @Test fun aBrokenUploadNeverRestartsOnAnotherMachine() = runBlocking {
        val fake = Fake(); fake.breakNextUpload()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        fake.state.value = online("other"); settleCoroutines()
        assertEquals(1, fake.uploads.size)
        fake.state.value = online("env"); settleCoroutines()
        assertEquals(2, fake.uploads.size)
    }

    @Test fun aRemovedAttachmentStaysRemovedAfterReconnect() = runBlocking {
        val fake = Fake(); fake.breakNextUpload()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        controller.remove(key, controller.state.value.getValue(key).single().id)
        fake.state.value = online("env"); settleCoroutines()
        assertEquals(1, fake.uploads.size)
        assertNull(controller.state.value[key])
    }

    @Test fun restartsAreBounded() = runBlocking {
        val fake = Fake()
        val controller = ComposerAttachmentsController(this, fake)
        fun breaking(): Unit { fake.state.value = offline("env"); throw IllegalStateException("Upload failed") }
        fake.duringUpload = ::breaking
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        repeat(5) { fake.state.value = online("env"); settleCoroutines() }
        assertEquals(1 + ComposerAttachmentsController.MAX_RESTARTS, fake.uploads.size)
        assertEquals("Upload failed", controller.state.value.getValue(key).single().error)
    }

    @Test fun aRefusalOnALiveConnectionIsNotRestarted() = runBlocking {
        val fake = Fake(); fake.failure = IllegalStateException("This connection accepts files up to 50 MB")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        fake.state.value = offline("env"); settleCoroutines()
        fake.state.value = online("env"); settleCoroutines()
        assertEquals(1, fake.uploads.size)
    }

    @Test fun aReconnectWaitsForTheShellBeforeUploading() = runBlocking {
        val fake = Fake(); fake.breakNextUpload()
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        fake.state.value = online("env").copy(canWriteThreads = false, shellLive = false); settleCoroutines()
        assertEquals("Not before the shell has synced", 1, fake.uploads.size)
        assertNull(controller.state.value.getValue(key).single().error)
        fake.state.value = online("env"); settleCoroutines()
        assertEquals(2, fake.uploads.size)
        assertNotNull(controller.ready(key)!!.single())
    }

    @Test fun anUploadAddedWhileDisconnectedWaitsAndKeepsItsRestarts() = runBlocking {
        val fake = Fake(); fake.state.value = offline("env")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        assertEquals(0, fake.uploads.size)
        fun breaking(): Unit { fake.state.value = offline("env"); throw IllegalStateException("Upload failed") }
        fake.duringUpload = ::breaking
        repeat(6) { fake.state.value = online("env"); settleCoroutines() }
        assertEquals(1 + ComposerAttachmentsController.MAX_RESTARTS, fake.uploads.size)
    }

    @Test fun uploadsWaitingForAnotherMachineDoNotBlockThisOne() = runBlocking {
        val fake = Fake(); fake.state.value = online("other")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"), pick("b.png"))); settleCoroutines()
        controller.add(ComposerDraftKey.Reply("other", "t"), listOf(pick("c.png"))); settleCoroutines()
        assertEquals(listOf("c.png"), fake.uploads)
        coroutineContext.cancelChildren()
    }

    @Test fun aLiveMachineThatRefusesUploadsFailsTheChipWithTheReason() = runBlocking {
        for ((refusing, reason) in listOf(
            online("env").copy(canWriteThreads = false, shellLive = true) to "This connection cannot change threads.",
            online("env").copy(attachmentUploads = null, shellLive = true) to "This server does not accept attachments",
        )) {
            val fake = Fake(); fake.state.value = offline("env")
            val controller = ComposerAttachmentsController(this, fake)
            controller.add(key, listOf(pick("a.png"))); settleCoroutines()
            fake.state.value = refusing; settleCoroutines()
            val item = controller.state.value.getValue(key).single()
            coroutineContext.cancelChildren()
            assertEquals(reason, item.error)
            assertEquals(0, fake.uploads.size)
        }
    }

    @Test fun forgettingAMachineDropsItsWaitingUploads() = runBlocking {
        val fake = Fake(); fake.state.value = offline("env")
        val controller = ComposerAttachmentsController(this, fake)
        controller.add(key, listOf(pick("a.png"))); settleCoroutines()
        controller.forget("env"); settleCoroutines()
        val left = controller.state.value[key]
        fake.state.value = online("env"); settleCoroutines()
        coroutineContext.cancelChildren()
        assertNull(left)
        assertTrue(fake.uploads.isEmpty())
        assertEquals(listOf("a.png:true"), discarded)
    }
}
