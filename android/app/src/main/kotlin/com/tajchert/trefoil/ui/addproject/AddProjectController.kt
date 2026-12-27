/* Add project flow adapted from T3 Code mobile `AddProjectScreen` and `ProjectCloneBanner` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.ui.addproject

import com.tajchert.trefoil.core.model.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AddProjectStep { Source, Repository, Destination, LocalFolder, NewProject }

/** Providers offered for cloning. [failed]: discovery did not answer, so no provider row is shown. */
data class AddProjectProviders(val loading: Boolean = false, val providers: List<SourceControlProvider> = emptyList(), val failed: Boolean = false)

/** The folder listing of [directory]; a newer request replaces it. */
data class AddProjectBrowse(val directory: String = "", val loading: Boolean = false, val result: BrowseResult? = null, val error: String? = null)

/**
 * One open "Add project" sheet of [environmentId]; [id] is unique per sheet, so an action or result never lands on a later one.
 * [creating] holds while the write is in flight. When [settled] the project may or does exist (unknown outcome, or the shell
 * has not shown it yet): the sheet offers nothing to send again.
 */
data class AddProjectFlow(
    val id: String,
    val environmentId: String,
    val step: AddProjectStep = AddProjectStep.Source,
    val providers: AddProjectProviders = AddProjectProviders(),
    /** Provider kind being cloned from; null for a plain Git URL. */
    val providerKind: String? = null,
    val repositoryInput: String = "",
    val lookingUp: Boolean = false,
    val remoteUrl: String = "",
    val repository: RepositoryInfo? = null,
    val browse: AddProjectBrowse = AddProjectBrowse(),
    val creating: Boolean = false,
    val settled: Boolean = false,
    val error: String? = null,
    /** The repository to clone is already a project of this environment: nothing is cloned, the sheet offers to open it. */
    val alreadyAdded: AlreadyAddedProject? = null,
    /** The user chose to clone despite [alreadyAdded]; the next lookup asks again. */
    val allowDuplicate: Boolean = false,
)

/** An existing project whose `repositoryIdentity.canonicalKey` matches the repository about to be cloned. */
data class AlreadyAddedProject(val projectId: String, val title: String)

/** A project that arrived in the shell and should open in a new-thread draft. */
data class AddedProject(val environmentId: String, val projectId: String)

/** A clone banner action. [error] belongs to the clone while it is still in [phase]. */
data class CloneActionState(val busy: Boolean = false, val error: String? = null, val phase: ClonePhase? = null)

/** Opening the scratch project, for a thread without a project. [projectId] is set once the server returned it. */
data class ScratchOpenState(val busy: Boolean = true, val projectId: String? = null, val error: String? = null)

/** [writing] holds the environments with a project write in flight; a second one is refused until it ends. */
data class AddProjectState(
    val flow: AddProjectFlow? = null,
    val added: AddedProject? = null,
    val clones: Map<String, CloneActionState> = emptyMap(),
    val writing: Set<String> = emptySet(),
    /** By environment id. */
    val scratch: Map<String, ScratchOpenState> = emptyMap(),
)

/** Key of a clone's action state: project ids are only unique within an environment. */
internal fun cloneActionKey(environmentId: String?, projectId: String): String = "$environmentId\u0000$projectId"

/** What the add-project UI can ask for. Defaults do nothing, so screens render standalone. */
interface AddProjectActions {
    fun open() {}
    fun close(flowId: String) {}
    fun back(flowId: String) {}
    fun chooseNewProject(flowId: String) {}
    fun chooseLocalFolder(flowId: String) {}
    /** [providerKind] null clones from a Git URL. */
    fun chooseClone(flowId: String, providerKind: String?) {}
    fun reloadProviders(flowId: String) {}
    /** The repository field changed: a running lookup is dropped. */
    fun editRepository(flowId: String) {}
    fun lookup(flowId: String, input: String) {}
    fun browse(flowId: String, directory: String) {}
    fun clone(flowId: String, destination: String) {}
    /** Opens [AddProjectFlow.alreadyAdded] in a new-thread draft instead of cloning it again. */
    fun openAlreadyAdded(flowId: String) {}
    /** Clones despite [AddProjectFlow.alreadyAdded]: a second checkout, or another repository with the same key. */
    fun cloneAnyway(flowId: String) {}
    fun addFolder(flowId: String, path: String) {}
    fun createProject(flowId: String, name: String) {}
    fun consumeAdded() {}
    /** Finds or creates the scratch project; the new-thread sheet selects it once it is listed ([AddProjectState.scratch]). */
    fun openScratch() {}
    fun cancelClone(environmentId: String, projectId: String) {}
    fun retryClone(environmentId: String, projectId: String) {}
    fun removeProject(environmentId: String, projectId: String) {}
}

/** The add-project state and actions a screen gets; without [actions] the entry row and clone banner controls stay hidden. */
data class ProjectAddUi(val state: AddProjectState = AddProjectState(), val actions: AddProjectActions? = null)

internal const val ADD_PROJECT_UNKNOWN = "The project may or may not have been created. Check the project list before trying again."
internal const val ADD_PROJECT_NOT_SENT = "Not sent. Reconnect and try again."
internal const val ADD_PROJECT_UNAVAILABLE = "Adding a project is unavailable right now. Reconnect and try again."
internal const val ADD_PROJECT_BUSY = "Another project is still being added."
internal const val ADD_PROJECT_NOT_ARRIVED =
    "The project was created but has not reached this device yet. It will appear in the project list once the connection catches up."
internal const val SCRATCH_UNKNOWN = "Could not confirm this. Try again."
internal const val SCRATCH_FAILED = "Could not start without a project."
internal const val CLONE_ACTION_UNKNOWN = "That may or may not have happened. Check the project before trying again."
internal const val CLONE_ACTION_IGNORED = "Nothing changed. The clone may have already moved on."
/** How long an uncertain create keeps watching (read-only, across reconnects) for the project id it sent. */
internal const val ADD_PROJECT_RECONCILE_MILLIS = 10 * 60_000L

private sealed interface Sent {
    data class Created(val project: CreatedProject) : Sent
}

/** How a write that did not return ended. [mayExist]: it may have happened; [projectId]: the id it sent, to reconcile by. */
private data class Failure(val message: String, val mayExist: Boolean, val projectId: String? = null)

/**
 * Adds a project to the connected environment: an existing folder, a new repository from a name, or a clone. Every write is
 * sent once through [track] (counted as a mutation in flight) and never replayed. A project that arrives while its sheet is
 * still open is handed out as [AddProjectState.added]; results that arrive after the sheet closed go to [notify].
 */
class AddProjectController(
    private val scope: CoroutineScope,
    private val client: TrefoilClient,
    private val track: suspend (suspend () -> Unit) -> Unit = { it() },
    private val notify: (String) -> Unit = {},
    private val newFlowId: () -> String = { UUID.randomUUID().toString() },
) : AddProjectActions {
    private val _state = MutableStateFlow(AddProjectState())
    val state: StateFlow<AddProjectState> = _state.asStateFlow()
    private var discovery: Job? = null
    private var lookupJob: Job? = null
    private var browseJob: Job? = null

    init {
        scope.launch {
            client.state.collect { current ->
                // Another machine: the open sheet's choices no longer apply. Writes in flight carry on and report through notify.
                val flow = _state.value.flow
                if (flow != null && flow.environmentId != current.environment?.id) { dropReads(); _state.update { if (it.flow?.id == flow.id) it.copy(flow = null) else it } }
            }
        }
    }

    override fun open() {
        val current = client.state.value
        val environmentId = current.environment?.id ?: return
        if (!current.canCreateProjects) return
        dropReads()
        val id = newFlowId()
        _state.update { it.copy(flow = AddProjectFlow(id, environmentId), added = null) }
        reloadProviders(id)
    }

    override fun close(flowId: String) {
        if (_state.value.flow?.id != flowId) return
        dropReads()
        _state.update { if (it.flow?.id == flowId) it.copy(flow = null) else it }
    }

    override fun back(flowId: String) {
        val flow = flow(flowId)?.takeIf { !it.creating && !it.settled } ?: return
        val previous = when (flow.step) {
            AddProjectStep.Source -> return
            AddProjectStep.Destination -> AddProjectStep.Repository
            else -> AddProjectStep.Source
        }
        lookupJob?.cancel(); browseJob?.cancel()
        edit(flowId) { it.copy(step = previous, lookingUp = false, browse = AddProjectBrowse(), error = null) }
    }

    override fun chooseNewProject(flowId: String) {
        if (client.state.value.addProjectConfig?.newProjectsRoot == null) return
        enter(flowId) { it.copy(step = AddProjectStep.NewProject) }
    }

    override fun chooseLocalFolder(flowId: String) = enter(flowId) { it.copy(step = AddProjectStep.LocalFolder) }

    override fun chooseClone(flowId: String, providerKind: String?) {
        if (!client.state.value.canCloneProjects) return
        enter(flowId) {
            val same = it.providerKind == providerKind
            // Another source starts empty: its input and the duplicate found for it belong to the previous one.
            it.copy(step = AddProjectStep.Repository, providerKind = providerKind, repositoryInput = if (same) it.repositoryInput else "",
                alreadyAdded = it.alreadyAdded.takeIf { _ -> same })
        }
    }

    private fun enter(flowId: String, change: (AddProjectFlow) -> AddProjectFlow) {
        if (flow(flowId)?.step != AddProjectStep.Source) return
        edit(flowId) { change(it).copy(browse = AddProjectBrowse(), error = null) }
    }

    override fun reloadProviders(flowId: String) {
        val flow = flow(flowId) ?: return
        val current = client.state.value
        if (current.addProjectConfig?.cloneSupported != true || current.connection != ConnectionStatus.Connected) return
        discovery?.cancel()
        edit(flowId) { it.copy(providers = it.providers.copy(loading = true, failed = false)) }
        discovery = scope.launch {
            val found = try { client.discoverSourceControl(flow.environmentId) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            edit(flowId) { it.copy(providers = AddProjectProviders(providers = found.orEmpty(), failed = found == null)) }
        }
    }

    override fun editRepository(flowId: String) {
        lookupJob?.cancel()
        edit(flowId) { if (it.lookingUp || it.error != null || it.alreadyAdded != null) it.copy(lookingUp = false, error = null, alreadyAdded = null) else it }
    }

    /** The project of [environmentId] that already holds the repository of [remoteUrl] (T3 `repositoryKeyFromRemote`). */
    private fun alreadyAdded(environmentId: String, remoteUrl: String): AlreadyAddedProject? {
        val current = client.state.value.takeIf { it.environment?.id == environmentId } ?: return null
        val key = RepositoryKeys.fromRemote(remoteUrl)
        return current.projects.firstOrNull { !it.isScratch && it.repositoryKey?.trim()?.lowercase() == key }?.let { AlreadyAddedProject(it.id, it.title) }
    }

    override fun cloneAnyway(flowId: String) = edit(flowId) {
        if (it.step != AddProjectStep.Repository || it.alreadyAdded == null) it
        else it.copy(step = AddProjectStep.Destination, alreadyAdded = null, allowDuplicate = true, browse = AddProjectBrowse(), error = null)
    }

    override fun openAlreadyAdded(flowId: String) {
        val flow = flow(flowId)?.takeIf { !it.creating && !it.settled } ?: return
        val existing = flow.alreadyAdded ?: return
        if (client.state.value.projects.none { it.id == existing.projectId }) { edit(flowId) { it.copy(alreadyAdded = null) }; return }
        show(flowId, flow.environmentId, existing.projectId, message = null)
    }

    override fun lookup(flowId: String, input: String) {
        val flow = flow(flowId)?.takeIf { it.step == AddProjectStep.Repository && !it.lookingUp } ?: return
        val value = input.trim()
        if (value.isEmpty()) return
        val kind = flow.providerKind
        // The field keeps no credentials; the URL to clone keeps what the user pasted, also when the field is sent again.
        val shown = AddProjectRules.withoutCredentials(value)
        if (kind == null) {
            val url = flow.remoteUrl.takeIf { it.isNotEmpty() && value == AddProjectRules.withoutCredentials(it) }
                ?: AddProjectRules.normalizePastedCloneUrl(value)
            val existing = alreadyAdded(flow.environmentId, url)
            edit(flowId) {
                val next = it.copy(repositoryInput = shown, remoteUrl = url, repository = null, error = null, alreadyAdded = existing, allowDuplicate = false)
                if (existing != null) next else next.copy(step = AddProjectStep.Destination, browse = AddProjectBrowse())
            }
            return
        }
        AddProjectRules.repositoryInputError(kind, value)?.let { message -> edit(flowId) { it.copy(repositoryInput = shown, error = message) }; return }
        if (!client.state.value.canCloneProjects) { edit(flowId) { it.copy(error = ADD_PROJECT_UNAVAILABLE) }; return }
        lookupJob?.cancel()
        edit(flowId) { it.copy(repositoryInput = shown, lookingUp = true, error = null, alreadyAdded = null, allowDuplicate = false) }
        lookupJob = scope.launch {
            var message: String? = null
            val found = try { client.lookupRepository(flow.environmentId, kind, value) }
            catch (e: CancellationException) { throw e }
            catch (e: ProjectCreationRefused) { message = e.message; null }
            catch (_: Exception) { null }
            val url = found?.let(AddProjectRules::defaultCloneUrl)
            val existing = url?.let { alreadyAdded(flow.environmentId, it) }
            edit(flowId) {
                when {
                    it.step != AddProjectStep.Repository || it.providerKind != kind -> it
                    found == null || url == null -> it.copy(lookingUp = false, error = message ?: "Could not look up the repository.")
                    existing != null -> it.copy(lookingUp = false, repository = found, remoteUrl = url, alreadyAdded = existing)
                    else -> it.copy(step = AddProjectStep.Destination, lookingUp = false, repository = found, remoteUrl = url, browse = AddProjectBrowse())
                }
            }
        }
    }

    override fun browse(flowId: String, directory: String) {
        val flow = flow(flowId) ?: return
        browseJob?.cancel()
        if (directory.isEmpty() || !client.state.value.canReadFiles) { edit(flowId) { it.copy(browse = AddProjectBrowse()) }; return }
        edit(flowId) { it.copy(browse = AddProjectBrowse(directory, loading = true, result = it.browse.result.takeIf { _ -> it.browse.directory == directory })) }
        browseJob = scope.launch {
            var message: String? = null
            val result = try { client.browseDirectories(flow.environmentId, directory) }
            catch (e: CancellationException) { throw e }
            catch (e: ProjectCreationRefused) { message = e.message; null }
            catch (_: Exception) { message = "Could not browse this folder. You can still type the path."; null }
            edit(flowId) { if (it.browse.directory == directory) it.copy(browse = AddProjectBrowse(directory, result = result, error = message)) else it }
        }
    }

    override fun clone(flowId: String, destination: String) {
        val flow = flow(flowId)?.takeIf { it.step == AddProjectStep.Destination } ?: return
        val path = destination.trim()
        if (!validPath(flowId, path)) return
        if (!client.state.value.canCloneProjects) { edit(flowId) { it.copy(error = ADD_PROJECT_UNAVAILABLE) }; return }
        // A project for this repository may have arrived since the lookup: open it rather than clone it twice.
        alreadyAdded(flow.environmentId, flow.remoteUrl)?.takeUnless { flow.allowDuplicate }?.let { existing ->
            lookupJob?.cancel(); browseJob?.cancel()
            edit(flowId) { it.copy(step = AddProjectStep.Repository, alreadyAdded = existing, browse = AddProjectBrowse(), error = null) }
            return
        }
        create(flowId) { environmentId ->
            Sent.Created(client.startProjectClone(environmentId, flow.remoteUrl, path, AddProjectRules.titleFromPath(path), flow.repository))
        }
    }

    override fun addFolder(flowId: String, path: String) {
        val folder = path.trim()
        if (flow(flowId)?.step != AddProjectStep.LocalFolder || !validPath(flowId, folder)) return
        // The session opens an already added folder (`~` and trailing separators normalised) instead of adding it twice.
        create(flowId) { environmentId -> Sent.Created(client.addLocalProject(environmentId, folder)) }
    }

    override fun createProject(flowId: String, name: String) {
        val value = name.trim()
        if (value.isEmpty() || flow(flowId)?.step != AddProjectStep.NewProject) return
        create(flowId) { environmentId -> Sent.Created(client.createNewProject(environmentId, value)) }
    }

    private fun validPath(flowId: String, path: String): Boolean {
        val windows = client.state.value.addProjectConfig?.windowsHost == true
        val message = AddProjectRules.resolvePathError(path, windows) ?: return true
        edit(flowId) { it.copy(error = message) }
        return false
    }

    private fun create(flowId: String, send: suspend (String) -> Sent) {
        val before = _state.value
        val flow = before.flow?.takeIf { it.id == flowId && !it.creating && !it.settled } ?: return
        val environmentId = flow.environmentId
        val snapshot = client.state.value
        val refusal = when {
            environmentId in before.writing -> ADD_PROJECT_BUSY
            snapshot.environment?.id != environmentId || !snapshot.canCreateProjects -> ADD_PROJECT_UNAVAILABLE
            else -> null
        }
        if (refusal != null) { edit(flowId) { it.copy(error = refusal) }; return }
        if (!_state.compareAndSet(before, before.copy(writing = before.writing + environmentId, flow = flow.copy(creating = true, error = null)))) return
        val job = scope.launch {
            var sent: Sent? = null
            val failure: Failure? = try { track { sent = send(environmentId) }; null }
            catch (e: CancellationException) { throw e }
            catch (e: ProjectCreationRefused) { Failure(e.message ?: "Could not add the project.", mayExist = false) }
            catch (_: ProjectCreationNotSent) { Failure(ADD_PROJECT_NOT_SENT, mayExist = false) }
            catch (e: ProjectCreationUncertain) { Failure(ADD_PROJECT_UNKNOWN, mayExist = true, projectId = e.projectId) }
            // Anything else may have failed after the command left: the outcome is unknown.
            catch (_: Exception) { Failure(ADD_PROJECT_UNKNOWN, mayExist = true) }
            when (val result = sent) {
                is Sent.Created if result.project.existing -> { notify("Project already exists"); show(flowId, environmentId, result.project.projectId, message = null) }
                is Sent.Created -> {
                    if (result.project.commitError != null) notify("Created without a first commit")
                    val arrived = try { client.awaitProject(environmentId, result.project.projectId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { false }
                    if (arrived) show(flowId, environmentId, result.project.projectId, message = "Project added") else settle(flowId, ADD_PROJECT_NOT_ARRIVED)
                }
                null -> if (failure != null) {
                    if (failure.mayExist) {
                        settle(flowId, failure.message)
                        failure.projectId?.let { reconcile(flowId, environmentId, it) }
                        // Read-only: brings the project into the list if it was created.
                        try { client.refreshThreads() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    } else if (flow(flowId) != null) edit(flowId) { it.copy(creating = false, error = failure.message) }
                    else notify(failure.message)
                }
            }
        }
        job.invokeOnCompletion { cause ->
            _state.update { s ->
                val open = s.flow?.takeIf { it.id == flowId && cause != null }
                s.copy(writing = s.writing - environmentId, flow = if (open == null) s.flow else open.copy(creating = false, settled = true, error = ADD_PROJECT_UNKNOWN))
            }
        }
    }

    /**
     * Watches (read-only, across reconnects) for the project id an uncertain write sent; nothing is resent. When it appears the
     * still-open sheet opens its draft, otherwise "Project added" is reported. If it never appears the "may not" message stands.
     */
    private fun reconcile(flowId: String, environmentId: String, projectId: String) {
        scope.launch {
            val arrived = try { client.awaitProject(environmentId, projectId, ADD_PROJECT_RECONCILE_MILLIS) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (arrived) show(flowId, environmentId, projectId, message = "Project added")
        }
    }

    /** Opens [projectId] when the sheet [flowId] is still up, otherwise reports [message]: a closed sheet never pulls a draft open. */
    private fun show(flowId: String, environmentId: String, projectId: String, message: String?) {
        var open = false
        _state.update { s ->
            open = s.flow?.id == flowId && client.state.value.environment?.id == environmentId
            if (open) s.copy(flow = null, added = AddedProject(environmentId, projectId)) else s
        }
        if (open) dropReads() else message?.let(notify)
    }

    private fun settle(flowId: String, message: String) {
        if (flow(flowId) == null) notify(message) else edit(flowId) { it.copy(creating = false, settled = true, error = message) }
    }

    override fun consumeAdded() = _state.update { it.copy(added = null) }

    /** Sent once per tap. The server finds the existing scratch project first, so another tap after an unknown outcome adds nothing twice. */
    override fun openScratch() {
        val snapshot = client.state.value
        val environmentId = snapshot.environment?.id ?: return
        var request: ScratchOpenState
        while (true) {
            val before = _state.value
            if (before.scratch[environmentId]?.busy == true) return
            val refusal = when {
                environmentId in before.writing -> ADD_PROJECT_BUSY
                !snapshot.canOpenScratchProject -> ADD_PROJECT_NOT_SENT
                else -> null
            }
            request = ScratchOpenState(busy = refusal == null, error = refusal)
            val writing = if (refusal == null) before.writing + environmentId else before.writing
            // Another action may change the state in between; the tap must not get lost.
            if (_state.compareAndSet(before, before.copy(scratch = before.scratch + (environmentId to request), writing = writing))) break
        }
        if (!request.busy) return
        val sending = request
        fun report(next: ScratchOpenState) = _state.update { it.copy(scratch = it.scratch + (environmentId to next)) }
        val job = scope.launch {
            var projectId: String? = null
            val error = try {
                track { projectId = client.ensureScratchProject(environmentId) }
                val id = projectId!!
                report(sending.copy(projectId = id))
                if (client.awaitProject(environmentId, id)) null else ADD_PROJECT_NOT_ARRIVED
            }
            catch (e: CancellationException) { throw e }
            catch (e: ProjectCreationRefused) { e.message ?: SCRATCH_FAILED }
            catch (_: ProjectCreationNotSent) { ADD_PROJECT_NOT_SENT }
            catch (_: Exception) { if (projectId != null) ADD_PROJECT_NOT_ARRIVED else SCRATCH_UNKNOWN }
            report(sending.copy(busy = false, projectId = projectId, error = error))
        }
        job.invokeOnCompletion { cause ->
            _state.update { it.copy(writing = it.writing - environmentId) }
            if (cause != null) report(sending.copy(busy = false, error = SCRATCH_UNKNOWN))
        }
    }

    override fun cancelClone(environmentId: String, projectId: String) =
        cloneAction(environmentId, projectId, { it.canCloneProjects }) { client.cancelProjectClone(environmentId, projectId) }

    override fun retryClone(environmentId: String, projectId: String) =
        cloneAction(environmentId, projectId, { it.canCloneProjects }) { client.retryProjectClone(environmentId, projectId) }

    override fun removeProject(environmentId: String, projectId: String) =
        cloneAction(environmentId, projectId, { it.canCreateProjects }) { client.removeProject(environmentId, projectId); true }

    /** One banner write per clone at a time; [send] returns whether the server applied it. */
    private fun cloneAction(environmentId: String, projectId: String, allowed: (ClientState) -> Boolean, send: suspend () -> Boolean) {
        val key = cloneActionKey(environmentId, projectId)
        val before = _state.value
        if (before.clones[key]?.busy == true) return
        val snapshot = client.state.value
        if (snapshot.environment?.id != environmentId || !allowed(snapshot)) return
        val phase = snapshot.projectClones[projectId]?.phase
        if (!_state.compareAndSet(before, before.copy(clones = before.clones + (key to CloneActionState(busy = true, phase = phase))))) return
        val job = scope.launch {
            var applied = true
            val error = try { track { applied = send() }; if (applied) null else CLONE_ACTION_IGNORED }
            catch (e: CancellationException) { throw e }
            catch (e: ProjectCreationRefused) { e.message ?: "The server refused that." }
            catch (_: ProjectCreationNotSent) { ADD_PROJECT_NOT_SENT }
            // Anything else may have failed after the command left.
            catch (_: Exception) { CLONE_ACTION_UNKNOWN }
            if (error != null) _state.update { it.copy(clones = it.clones + (key to CloneActionState(error = error, phase = phase))) }
        }
        job.invokeOnCompletion {
            _state.update { s -> if (s.clones[key]?.busy == true) s.copy(clones = s.clones - key) else s }
        }
    }

    private fun dropReads() { discovery?.cancel(); lookupJob?.cancel(); browseJob?.cancel() }

    private fun flow(flowId: String): AddProjectFlow? = _state.value.flow?.takeIf { it.id == flowId }

    private fun edit(flowId: String, change: (AddProjectFlow) -> AddProjectFlow) =
        _state.update { s -> s.flow?.takeIf { it.id == flowId }?.let { s.copy(flow = change(it)) } ?: s }
}
