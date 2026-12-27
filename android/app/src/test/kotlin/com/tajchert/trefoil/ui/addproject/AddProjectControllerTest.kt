package com.tajchert.trefoil.ui.addproject

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class AddProjectControllerTest {
    private val demo = Project("p-demo", "Demo", "/w/demo", repositoryKey = "github.com/octo/demo")

    private class Fake(projects: List<Project>) : TrefoilClient {
        override val state = MutableStateFlow(ClientState(environment = SavedEnvironment("env", "Here", "https://here.example", "unused"),
            connection = ConnectionStatus.Connected, canWriteThreads = true, canWriteSourceControl = true, shellLive = true,
            addProjectConfig = AddProjectConfig(newProjectsRoot = null, baseDirectory = "", ghqCloneLayout = false, offeredProviders = emptyMap(),
                windowsHost = false, cloneSupported = true),
            projects = projects))
        val clones = Collections.synchronizedList(mutableListOf<String>())
        val awaits = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        var cloneAnswer: suspend () -> CreatedProject = { CreatedProject("p-new", "/w/new") }
        var folderAnswer: suspend () -> CreatedProject = { CreatedProject("p-new", "/w/new") }
        var lookupAnswer: suspend () -> RepositoryInfo = { error("no lookup") }
        var cancelAnswer: suspend () -> Boolean = { true }
        /** Completes an awaited project; by default it never arrives. */
        val arrival = CompletableDeferred<Boolean>()
        override suspend fun discoverSourceControl(environmentId: String): List<SourceControlProvider> = emptyList()
        override suspend fun lookupRepository(environmentId: String, provider: String, repository: String): RepositoryInfo = lookupAnswer()
        override suspend fun startProjectClone(environmentId: String, remoteUrl: String, destinationPath: String, title: String, repository: RepositoryInfo?): CreatedProject {
            clones += remoteUrl
            return cloneAnswer()
        }
        val scratchCalls = java.util.concurrent.atomic.AtomicInteger()
        var scratchAnswer: suspend () -> String = { "p-scratch" }
        fun offerScratch() = state.update { it.copy(addProjectConfig = it.addProjectConfig!!.copy(scratchSupported = true)) }
        override suspend fun ensureScratchProject(environmentId: String): String { scratchCalls.incrementAndGet(); return scratchAnswer() }
        override suspend fun addLocalProject(environmentId: String, path: String): CreatedProject = folderAnswer()
        override suspend fun cancelProjectClone(environmentId: String, projectId: String): Boolean = cancelAnswer()
        override suspend fun awaitProject(environmentId: String, projectId: String, timeoutMillis: Long): Boolean {
            awaits += projectId to timeoutMillis
            return arrival.await()
        }
        override suspend fun refreshThreads() {}
        override suspend fun pair(pairingUrl: String, name: String, allowInsecureHttp: Boolean): SavedEnvironment = error("unused")
        override suspend fun connect(environment: SavedEnvironment) {}
        override suspend fun disconnect() {}
        override suspend fun selectThread(threadId: String) {}
        override suspend fun sendMessage(text: String) {}
        override suspend fun respond(requestId: String, decision: String, answers: Map<String, List<String>>) {}
        override suspend fun reconnect() {}
        override fun close() {}
    }

    private fun run(projects: List<Project> = listOf(demo), block: suspend CoroutineScope.(Fake, AddProjectController, MutableList<String>) -> Unit) = runBlocking {
        val fake = Fake(projects)
        val notices = Collections.synchronizedList(mutableListOf<String>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { withTimeout(30_000) { block(fake, AddProjectController(scope, fake, notify = { notices += it }, newFlowId = { "f" }), notices) } }
        finally { scope.cancel() }
    }

    private suspend fun AddProjectController.until(check: (AddProjectState) -> Boolean): AddProjectState = state.first(check)

    /** Opens the sheet and moves to the Destination step for [url]. */
    private fun AddProjectController.toDestination(url: String) {
        open(); chooseClone("f", null); lookup("f", url)
    }

    @Test fun gitUrlOfAnAlreadyAddedRepositoryIsNotCloned() = run { fake, c, _ ->
        c.open(); c.chooseClone("f", null)
        c.lookup("f", "git@github.com:Octo/Demo.git")
        val flow = c.state.value.flow!!
        assertEquals(AddProjectStep.Repository, flow.step)
        assertEquals(AlreadyAddedProject("p-demo", "Demo"), flow.alreadyAdded)
        // Opening it shows the existing project and sends nothing.
        c.openAlreadyAdded("f")
        assertEquals(AddedProject("env", "p-demo"), c.state.value.added)
        assertNull(c.state.value.flow)
        assertTrue(fake.clones.isEmpty())
    }

    @Test fun providerLookupOfAnAlreadyAddedRepositoryStaysOnTheRepositoryStep() = run { fake, c, _ ->
        fake.lookupAnswer = { RepositoryInfo("github", "octo/demo", "https://github.com/octo/demo.git", "git@github.com:octo/demo.git") }
        c.open(); c.chooseClone("f", "github")
        c.lookup("f", "octo/demo")
        val flow = c.until { it.flow?.lookingUp == false && it.flow.alreadyAdded != null }.flow!!
        assertEquals(AddProjectStep.Repository, flow.step)
        c.editRepository("f")
        assertNull(c.state.value.flow!!.alreadyAdded)
    }

    @Test fun aDuplicateThatArrivesBeforeCloneIsOpenedInstead() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        c.toDestination("https://github.com/octo/demo")
        assertEquals(AddProjectStep.Destination, c.state.value.flow!!.step)
        fake.state.update { it.copy(projects = listOf(demo)) }
        c.clone("f", "/w/demo2")
        val flow = c.state.value.flow!!
        assertEquals(AddProjectStep.Repository, flow.step)
        assertEquals("p-demo", flow.alreadyAdded?.projectId)
        assertTrue(fake.clones.isEmpty())
    }

    @Test fun cloneAnywayGoesOnToTheDestinationAndClonesDespiteTheDuplicate() = run { fake, c, _ ->
        c.toDestination("git@github.com:Octo/Demo.git")
        c.cloneAnyway("f")
        val flow = c.state.value.flow!!
        assertEquals(AddProjectStep.Destination, flow.step)
        assertEquals("git@github.com:Octo/Demo.git", flow.remoteUrl)
        assertNull(flow.alreadyAdded)
        fake.arrival.complete(true)
        c.clone("f", "/w/demo2")
        c.until { it.added != null }
        assertEquals(listOf("git@github.com:Octo/Demo.git"), fake.clones.toList())
    }

    @Test fun cloneAnywayAfterAProviderLookupKeepsTheRepositoryAndANewLookupAsksAgain() = run { fake, c, _ ->
        val info = RepositoryInfo("github", "octo/demo", "https://github.com/octo/demo.git", "git@github.com:octo/demo.git")
        fake.lookupAnswer = { info }
        c.open(); c.chooseClone("f", "github")
        c.lookup("f", "octo/demo")
        c.until { it.flow?.alreadyAdded != null }
        c.cloneAnyway("f")
        val flow = c.state.value.flow!!
        assertEquals(AddProjectStep.Destination, flow.step)
        assertEquals(info, flow.repository)
        assertEquals(info.url, flow.remoteUrl)
        c.back("f")
        c.lookup("f", "octo/demo")
        assertEquals("p-demo", c.until { it.flow?.alreadyAdded != null }.flow!!.alreadyAdded?.projectId)
    }

    @Test fun cloneAnywayWorksForADuplicateThatArrivedBeforeClone() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        c.toDestination("https://github.com/octo/demo")
        fake.state.update { it.copy(projects = listOf(demo)) }
        c.clone("f", "/w/demo2")
        c.cloneAnyway("f")
        assertEquals(AddProjectStep.Destination, c.state.value.flow!!.step)
        fake.arrival.complete(true)
        c.clone("f", "/w/demo2")
        c.until { it.added != null }
        assertEquals(listOf("https://github.com/octo/demo"), fake.clones.toList())
    }

    @Test fun choosingAnotherSourceDropsTheDuplicate() = run { _, c, _ ->
        c.toDestination("git@github.com:Octo/Demo.git")
        c.back("f")
        c.chooseClone("f", "github")
        assertNull("the duplicate belongs to the other source's input", c.state.value.flow!!.alreadyAdded)
    }

    @Test fun resubmittingTheShownRepositoryAfterBackKeepsTheCredentials() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        listOf("https://user:secret@example.com/org/repo.git?token=t", "ssh://user:pass@example.com/org/repo.git").forEach { pasted ->
            c.toDestination(pasted)
            c.back("f")
            c.lookup("f", c.state.value.flow!!.repositoryInput)
            val flow = c.state.value.flow!!
            assertFalse(flow.repositoryInput, "secret" in flow.repositoryInput || "pass" in flow.repositoryInput)
            assertEquals(pasted, flow.remoteUrl)
        }
        c.back("f")
        c.lookup("f", "https://example.com/org/other.git")
        assertEquals("another URL replaces it", "https://example.com/org/other.git", c.state.value.flow!!.remoteUrl)
    }

    @Test fun credentialsStayOutOfTheShownRepositoryButReachTheClone() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        c.toDestination("https://user:secret@example.com/org/repo.git")
        val flow = c.state.value.flow!!
        assertFalse(flow.repositoryInput, flow.repositoryInput.contains("secret"))
        assertEquals("https://example.com/org/repo.git", flow.repositoryInput)
        fake.arrival.complete(true)
        c.clone("f", "/w/repo")
        c.until { it.added != null }
        assertEquals(listOf("https://user:secret@example.com/org/repo.git"), fake.clones)
    }

    @Test fun uncertainCloneWithAnIdReconcilesReadOnlyAndOpensTheDraft() = run { fake, c, notices ->
        fake.state.update { it.copy(projects = emptyList()) }
        fake.cloneAnswer = { throw ProjectCreationUncertain("p-new", "lost") }
        c.toDestination("https://github.com/octo/new")
        c.clone("f", "/w/new")
        val settled = c.until { it.flow?.settled == true }.flow!!
        assertEquals(ADD_PROJECT_UNKNOWN, settled.error)
        fake.arrival.complete(true)
        assertEquals(AddedProject("env", "p-new"), c.until { it.added != null }.added)
        assertEquals("watched once, long, by the id it sent", listOf("p-new" to ADD_PROJECT_RECONCILE_MILLIS), fake.awaits.toList())
        assertEquals("never resent", 1, fake.clones.size)
        assertTrue(notices.isEmpty())
    }

    @Test fun uncertainCloneWithoutAnIdOnlySettles() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        fake.cloneAnswer = { throw ProjectCreationUncertain(null, "lost") }
        c.toDestination("https://github.com/octo/new")
        c.clone("f", "/w/new")
        assertEquals(ADD_PROJECT_UNKNOWN, c.until { it.flow?.settled == true }.flow!!.error)
        c.until { it.writing.isEmpty() }
        assertTrue(fake.awaits.isEmpty())
    }

    @Test fun notSentCanBeRetriedButOtherFailuresAreUnknown() = run { fake, c, _ ->
        fake.state.update { it.copy(projects = emptyList()) }
        fake.cloneAnswer = { throw ProjectCreationNotSent() }
        c.toDestination("https://github.com/octo/new")
        c.clone("f", "/w/new")
        val notSent = c.until { it.writing.isEmpty() && it.flow?.error != null }.flow!!
        assertEquals(ADD_PROJECT_NOT_SENT, notSent.error)
        assertFalse("nothing was sent: the step stays usable", notSent.settled)
        fake.cloneAnswer = { throw java.io.IOException("socket closed") }
        c.clone("f", "/w/new")
        val unknown = c.until { it.writing.isEmpty() && it.flow?.settled == true }.flow!!
        assertEquals(ADD_PROJECT_UNKNOWN, unknown.error)
    }

    @Test fun anAlreadyAddedFolderOpensTheExistingProject() = run { fake, c, notices ->
        fake.folderAnswer = { CreatedProject("p-demo", "/w/demo", existing = true) }
        c.open(); c.chooseLocalFolder("f")
        c.addFolder("f", "/w/demo/")
        assertEquals(AddedProject("env", "p-demo"), c.until { it.added != null }.added)
        assertEquals(listOf("Project already exists"), notices.toList())
        assertTrue("no wait for a project already in the list", fake.awaits.isEmpty())
    }

    @Test fun cloneActionsMapNotSentAndUnknownOutcomes() = run { fake, c, _ ->
        val key = cloneActionKey("env", "p-demo")
        fake.cancelAnswer = { throw ProjectCreationNotSent() }
        c.cancelClone("env", "p-demo")
        assertEquals(ADD_PROJECT_NOT_SENT, c.until { it.clones[key]?.error != null }.clones[key]?.error)
        fake.cancelAnswer = { throw IllegalStateException("closed") }
        c.cancelClone("env", "p-demo")
        assertEquals(CLONE_ACTION_UNKNOWN, c.until { it.clones[key]?.error == CLONE_ACTION_UNKNOWN }.clones[key]?.error)
        fake.cancelAnswer = { false }
        c.cancelClone("env", "p-demo")
        assertEquals(CLONE_ACTION_IGNORED, c.until { it.clones[key]?.error == CLONE_ACTION_IGNORED }.clones[key]?.error)
    }

    @Test fun cloneActionsNeedCloneSupport() = run { fake, c, _ ->
        fake.state.update { it.copy(canWriteSourceControl = false) }
        var called = false
        fake.cancelAnswer = { called = true; true }
        c.cancelClone("env", "p-demo")
        assertTrue(c.state.value.clones.isEmpty())
        assertFalse(called)
    }

    @Test fun openScratchIsSentOnceAndHandsOutTheListedProject() = run { fake, c, _ ->
        fake.offerScratch()
        val answer = CompletableDeferred<String>()
        fake.scratchAnswer = { answer.await() }
        c.openScratch(); c.openScratch()
        assertEquals(ScratchOpenState(), c.state.value.scratch["env"])
        answer.complete("p-scratch")
        c.until { it.scratch["env"]?.projectId == "p-scratch" }
        fake.arrival.complete(true)
        assertEquals(ScratchOpenState(busy = false, projectId = "p-scratch"), c.until { it.scratch["env"]?.busy == false && it.writing.isEmpty() }.scratch["env"])
        assertEquals(1, fake.scratchCalls.get())
        assertNull("The sheet selects it; a closed sheet is not reopened", c.state.value.added)
    }

    @Test fun openScratchSaysWhyItFailedAndCanBeTappedAgain() = run { fake, c, _ ->
        fake.offerScratch()
        fake.scratchAnswer = { throw ProjectCreationRefused("No folder") }
        c.openScratch()
        assertEquals("No folder", c.until { it.scratch["env"]?.busy == false && it.writing.isEmpty() }.scratch["env"]?.error)
        fake.scratchAnswer = { throw ProjectCreationUncertain(null, "?") }
        c.openScratch()
        assertEquals(SCRATCH_UNKNOWN, c.until { it.scratch["env"]?.error == SCRATCH_UNKNOWN && it.writing.isEmpty() }.scratch["env"]?.error)
        assertEquals(2, fake.scratchCalls.get())
        fake.state.update { it.copy(canWriteThreads = false) }
        c.openScratch()
        assertEquals(ADD_PROJECT_NOT_SENT, c.state.value.scratch["env"]?.error)
        assertEquals(2, fake.scratchCalls.get())
    }

    @Test fun openScratchKeepsMachinesApart() = run { fake, c, _ ->
        fake.offerScratch()
        val first = CompletableDeferred<String>()
        fake.scratchAnswer = { first.await() }
        c.openScratch()
        while (fake.scratchCalls.get() == 0) yield()
        fake.scratchAnswer = { throw ProjectCreationRefused("No folder") }
        fake.state.update { it.copy(environment = it.environment!!.copy(id = "other")) }
        c.openScratch()
        c.until { it.scratch["other"]?.error == "No folder" }
        assertEquals("The first machine is still opening", true, c.state.value.scratch["env"]?.busy)
        fake.arrival.complete(true); first.complete("p-scratch")
        assertEquals("p-scratch", c.until { it.scratch["env"]?.busy == false }.scratch["env"]?.projectId)
        assertEquals("No folder", c.state.value.scratch["other"]?.error)
    }
}
