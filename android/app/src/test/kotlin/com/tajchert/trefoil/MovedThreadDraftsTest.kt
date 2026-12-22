package com.tajchert.trefoil

import com.tajchert.trefoil.attachments.ATTACHMENT_MOVED
import com.tajchert.trefoil.attachments.AttachmentPick
import com.tajchert.trefoil.attachments.ComposerAttachmentsController
import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.session.ComposerDraftKey
import com.tajchert.trefoil.core.session.ComposerDraftPersistence
import com.tajchert.trefoil.core.session.ComposerDraftStore
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MovedThreadDraftsTest {
    private class Disk(var stored: String? = null, val gate: CompletableDeferred<Unit>? = null) : ComposerDraftPersistence {
        override suspend fun load(): String? { gate?.await(); return stored }
        override suspend fun save(json: String?) { stored = json }
    }
    private class Uploads : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env-a", "A", "https://a.test", "token"), connection = ConnectionStatus.Connected,
            shellLive = true, canWriteThreads = true, attachmentUploads = AttachmentUploadSupport(null)))
        override suspend fun uploadAttachment(environmentId: String, source: AttachmentSource, onProgress: (Long, Long) -> Unit) =
            UploadedAttachment(source.kind, "id-${source.name}", source.name, source.mimeType, source.sizeBytes)
        override suspend fun releaseAttachment(environmentId: String, attachmentId: String) {}
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private val from = ComposerDraftKey.Reply("env-a", "t")
    private val to = ComposerDraftKey.Reply("env-b", "t2")
    private fun shell(handoff: HandoffState?) = ClientState(environment = SavedEnvironment("env-a", "A", "https://a.test", "token"), connection = ConnectionStatus.Connected, shellLive = true,
        threads = listOf(ThreadSummary("t", "p", "T", handoff = handoff?.let { ThreadHandoff(it, "h", "env-b", "B", threadId = if (it == HandoffState.Departed) "t2" else null) }), ThreadSummary("other", "p", "O")))
    private fun pick(name: String) = AttachmentPick(name, true, prepare = { AttachmentSource(AttachmentKind.Image, name, "image/png", 4) { ByteArrayInputStream(ByteArray(4)) } })

    private inner class Setup(val scope: TestScope, disk: ComposerDraftPersistence = Disk(), state: ClientState = shell(HandoffState.Departing)) {
        val store = ComposerDraftStore(disk, scope.backgroundScope)
        val attachments = ComposerAttachmentsController(scope.backgroundScope, Uploads())
        val client = MutableStateFlow(state)
        val machines = MutableStateFlow(setOf("env-a", "env-b"))
        val sends = MutableStateFlow(emptySet<String>())
        init { MovedThreadDrafts(store, attachments, client, machines, sends).start(scope.backgroundScope); scope.runCurrent() }
        fun depart() { client.value = shell(HandoffState.Departed); scope.runCurrent() }
        fun texts() = store.drafts.value.mapValues { it.value.text }
    }

    @Test fun theReplyFollowsTheThreadOnceItDeparted() = runTest {
        val s = Setup(this)
        s.store.update(from, "unsent"); s.store.update(ComposerDraftKey.Reply("env-a", "other"), "stays")
        s.attachments.add(from, listOf(pick("a.png"))); runCurrent()
        assertEquals("Not while the move is still under way", "unsent", s.texts()[from])
        s.depart()
        assertEquals(mapOf(to to "unsent", ComposerDraftKey.Reply("env-a", "other") to "stays"), s.texts())
        assertNull(s.attachments.state.value[from])
        assertEquals(listOf(ATTACHMENT_MOVED), s.attachments.state.value.getValue(to).map { it.error })
    }

    @Test fun aDraftAtTheTargetIsNeverReplaced() = runTest {
        val s = Setup(this)
        s.store.update(from, "unsent"); s.store.update(to, "already there")
        s.attachments.add(from, listOf(pick("a.png"))); runCurrent()
        s.depart()
        assertEquals(mapOf(from to "unsent", to to "already there"), s.texts())
        assertEquals("Its attachments stay with it", 1, s.attachments.ready(from)!!.size)
        // The target's own draft went: now it can move.
        s.store.clear(to); s.store.update(from, "unsent again"); s.client.value = shell(null); runCurrent(); s.depart()
        assertEquals(mapOf(to to "unsent again"), s.texts())
    }

    @Test fun attachmentsAtTheTargetKeepTheTextHereToo() = runTest {
        val s = Setup(this)
        s.store.update(from, "unsent"); s.attachments.add(to, listOf(pick("b.png"))); runCurrent()
        s.depart()
        assertEquals(mapOf(from to "unsent"), s.texts())
        s.attachments.remove(to, s.attachments.state.value.getValue(to).single().id); runCurrent()
        assertEquals(mapOf(to to "unsent"), s.texts())
    }

    @Test fun attachmentsWithoutTextMoveOncePicked() = runTest {
        val s = Setup(this)
        val reserved = s.attachments.reserve(from, 1)
        s.depart()
        assertEquals("Still being picked", 1, s.attachments.state.value.getValue(from).size)
        s.attachments.fill(from, reserved, listOf(pick("a.png"))); runCurrent()
        assertEquals(listOf("a.png"), s.attachments.state.value.getValue(to).map { it.name })
        assertNull(s.attachments.state.value[from])
    }

    @Test fun aReplyLeftBehindByARestartMovesOnceTheDraftsLoaded() = runTest {
        val disk = Disk()
        ComposerDraftStore(disk, backgroundScope).run { awaitLoaded(); update(from, "unsent"); flush() }
        val gate = CompletableDeferred<Unit>()
        val s = Setup(this, Disk(disk.stored, gate), shell(HandoffState.Departed))
        assertTrue(s.texts().isEmpty())
        gate.complete(Unit); runCurrent()
        assertEquals(mapOf(to to "unsent"), s.texts())
    }

    @Test fun nothingMovesWhileTheStoredDraftsCouldNotBeRead() = runTest {
        val disk = Disk()
        ComposerDraftStore(disk, backgroundScope).run { awaitLoaded(); update(to, "already there"); flush() }
        var failures = 1
        val s = Setup(this, object : ComposerDraftPersistence {
            override suspend fun load(): String? { if (failures-- > 0) throw java.io.IOException("keystore busy"); return disk.load() }
            override suspend fun save(json: String?) = disk.save(json)
        })
        assertTrue(s.store.loaded.value)
        s.attachments.add(from, listOf(pick("a.png"))); runCurrent()
        s.depart()
        assertEquals("The target may have a draft that was not read", 1, s.attachments.ready(from)!!.size)
        // The next write reads the storage again: now the target's draft is known, and nothing moves onto it.
        s.store.update(from, "unsent"); s.store.flush(); runCurrent()
        assertEquals(mapOf(from to "unsent", to to "already there"), s.texts())
        assertEquals(1, s.attachments.ready(from)!!.size)
        s.store.clear(to); runCurrent(); s.client.value = shell(null); runCurrent(); s.depart()
        assertEquals(mapOf(to to "unsent"), s.texts())
    }

    @Test fun nothingMovesWhileAMessageIsBeingSentOrTheMachineIsUnknownOrTheShellIsStale() = runTest {
        val s = Setup(this)
        s.store.update(from, "unsent"); s.sends.value = setOf("send"); runCurrent()
        s.depart()
        assertEquals(mapOf(from to "unsent"), s.texts())
        s.machines.value = setOf("env-a"); s.sends.value = emptySet(); runCurrent()
        assertEquals("Not saved here, so nobody could open it", mapOf(from to "unsent"), s.texts())
        s.client.value = s.client.value.copy(shellLive = false); runCurrent()
        s.machines.value = setOf("env-a", "env-b"); runCurrent()
        assertEquals(mapOf(from to "unsent"), s.texts())
        s.depart()
        assertEquals(mapOf(to to "unsent"), s.texts())
    }
}
