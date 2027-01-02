package com.tajchert.trefoil.screenshots

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.tajchert.trefoil.core.model.AddProjectConfig
import com.tajchert.trefoil.core.model.AddProjectRules
import com.tajchert.trefoil.core.model.BrowseEntry
import com.tajchert.trefoil.core.model.BrowseResult
import com.tajchert.trefoil.core.model.ClientState
import com.tajchert.trefoil.core.model.ClonePhase
import com.tajchert.trefoil.core.model.CloneStage
import com.tajchert.trefoil.core.model.Project
import com.tajchert.trefoil.core.model.ProjectCloneProgress
import com.tajchert.trefoil.core.model.ProviderAuth
import com.tajchert.trefoil.core.model.RepositoryInfo
import com.tajchert.trefoil.core.model.SourceControlProvider
import com.tajchert.trefoil.ui.NewThreadSheetContent
import com.tajchert.trefoil.ui.Tf
import com.tajchert.trefoil.ui.addproject.AddProjectActions
import com.tajchert.trefoil.ui.addproject.AddProjectBrowse
import com.tajchert.trefoil.ui.addproject.AddProjectContent
import com.tajchert.trefoil.ui.addproject.AddProjectFlow
import com.tajchert.trefoil.ui.addproject.AddProjectNewStep
import com.tajchert.trefoil.ui.addproject.AddProjectProviders
import com.tajchert.trefoil.ui.addproject.AddProjectStep
import com.tajchert.trefoil.ui.addproject.AlreadyAddedProject
import com.tajchert.trefoil.ui.addproject.ProjectAddUi
import com.tajchert.trefoil.ui.addproject.ProjectCloneBanner

/** Add project sheet steps, the clone banner and their entry points on the new-thread sheet. Fake data only. */
private const val DARK = Configuration.UI_MODE_NIGHT_YES

private val actions = object : AddProjectActions {}

private val config = AddProjectConfig(
    newProjectsRoot = "~/projects", baseDirectory = "~/projects", ghqCloneLayout = false,
    offeredProviders = mapOf("github" to true, "gitlab" to true), windowsHost = false, cloneSupported = true,
)

private fun state(config: AddProjectConfig = com.tajchert.trefoil.screenshots.config) = ScreenshotFixtures.connectedState().copy(
    models = ScreenshotFixtures.reasoningModels, addProjectConfig = config, canWriteSourceControl = true, canReadFiles = true,
    projectClonesLoaded = true,
)

private fun provider(kind: String, label: String, available: Boolean = true, auth: ProviderAuth = ProviderAuth.Authenticated, installHint: String? = null, detail: String? = null): SourceControlProvider {
    val found = SourceControlProvider(kind, label, available, auth, account = null, host = null, installHint = installHint, detail = detail,
        hint = AddProjectRules.repositoryHint(kind), ready = false, readinessMessage = null)
    val (ready, message) = AddProjectRules.readiness(kind, label, found)
    return found.copy(ready = ready, readinessMessage = message)
}

private val github = provider("github", "GitHub")
private val gitlabMissing = provider("gitlab", "GitLab", available = false, auth = ProviderAuth.Unknown, installHint = "Install the GitLab CLI (glab) on the host.")
private val gitlabSignedOut = provider("gitlab", "GitLab", auth = ProviderAuth.Unauthenticated, detail = "Run `glab auth login` on the host to sign in.")

private fun flow(step: AddProjectStep, providerKind: String? = null) = AddProjectFlow(
    id = "flow-1", environmentId = ScreenshotFixtures.workstation.id, step = step,
    providers = AddProjectProviders(providers = listOf(github, gitlabMissing)), providerKind = providerKind,
)

private val repository = RepositoryInfo("github", "acme/storefront", "https://github.com/acme/storefront.git", "git@github.com:acme/storefront.git")

private val folders = listOf("api-gateway", "docs-site", "mobile", "playground").map { BrowseEntry(it, "~/projects/$it") }

@Composable
private fun Window(dark: Boolean, content: @Composable () -> Unit) = PinnedTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(Tf.colors.bg)) { content() }
}

/** The sheet body on the sheet's colour, without the bottom-sheet window. */
@Composable
private fun Sheet(flow: AddProjectFlow, state: ClientState = state(), dark: Boolean = false) = Window(dark) {
    Surface(Modifier.fillMaxWidth(), color = Tf.colors.sheet, contentColor = Tf.colors.text) {
        AddProjectContent(state, flow, actions, Modifier.padding(top = 8.dp))
    }
}

// ---- Source list ----

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_Source_GitLabMissing_Light() = Sheet(flow(AddProjectStep.Source))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = DARK)
@Composable fun AddProject_Source_GitLabMissing_Dark() = Sheet(flow(AddProjectStep.Source), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_Source_GitLabSignedOut_Light() =
    Sheet(flow(AddProjectStep.Source).copy(providers = AddProjectProviders(providers = listOf(github, gitlabSignedOut))))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_Source_NoNewProjectsRoot_Light() = Sheet(flow(AddProjectStep.Source), state(config.copy(newProjectsRoot = null)))

// ---- Repository ----

private fun repositoryFlow() = flow(AddProjectStep.Repository, "github").copy(repositoryInput = "acme/storefront")

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_Repository_LookingUp_Light() = Sheet(repositoryFlow().copy(lookingUp = true))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_Repository_Error_Light() = Sheet(repositoryFlow().copy(error = "Could not look up the repository."))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500, uiMode = DARK)
@Composable fun AddProject_Repository_Error_Dark() = Sheet(repositoryFlow().copy(error = "Could not look up the repository."), dark = true)

private fun alreadyAddedFlow() = repositoryFlow().copy(alreadyAdded = AlreadyAddedProject("project-storefront", "storefront"))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_Repository_AlreadyAdded_Light() = Sheet(alreadyAddedFlow())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500, uiMode = DARK)
@Composable fun AddProject_Repository_AlreadyAdded_Dark() = Sheet(alreadyAddedFlow(), dark = true)

// ---- Clone destination: the resolved repository ----

private fun destinationFlow() = flow(AddProjectStep.Destination, "github").copy(
    repository = repository, remoteUrl = repository.url,
    browse = AddProjectBrowse("~/projects/", result = BrowseResult("~/projects", folders)),
)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_Destination_Browser_Light() = Sheet(destinationFlow())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = DARK)
@Composable fun AddProject_Destination_Browser_Dark() = Sheet(destinationFlow(), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_Destination_FolderMissing_Light() = Sheet(
    destinationFlow().copy(browse = AddProjectBrowse("~/clients/acme/", result = BrowseResult("~/clients/acme", emptyList(), pathMissing = true))),
    state(config.copy(baseDirectory = "~/clients/acme")),
)

// ---- Local folder and new project ----

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_LocalFolder_Light() = Sheet(
    flow(AddProjectStep.LocalFolder).copy(browse = AddProjectBrowse("~/projects/", result = BrowseResult("~/projects", folders))),
)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_NewProject_Light() = Sheet(flow(AddProjectStep.NewProject))

/** The user's projects folder, not the server's own (`newProjectsRoot`). */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 260)
@Composable fun AddProject_NewProjectDestination_Light() = Window(false) {
    Surface(Modifier.fillMaxWidth(), color = Tf.colors.sheet, contentColor = Tf.colors.text) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AddProjectNewStep(state(config.copy(newProjectDestination = "~/code")), flow(AddProjectStep.NewProject), actions, initialName = "Pinball stats")
        }
    }
}

// ---- Clone banner ----

private val running = ProjectCloneProgress(
    projectId = ScreenshotFixtures.website.id, remoteUrl = repository.url, destinationPath = "~/projects/storefront", repository = repository,
    phase = ClonePhase.Running, stage = CloneStage.Receiving, percent = 42, detail = "12.4 MiB | 3.1 MiB/s", stalled = false, error = null, sequence = 1,
)
private val stalled = running.copy(stalled = true)
private val failed = running.copy(phase = ClonePhase.Failed, percent = null, detail = null, error = "fatal: could not read from remote repository.")

@Composable
private fun Banners(state: ClientState = state(), dark: Boolean = false) = Window(dark) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(running, stalled, failed).forEach { clone ->
            ProjectCloneBanner(state, clone, ScreenshotFixtures.website.title, ProjectAddUi(actions = actions))
        }
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_CloneBanner_Light() = Banners()

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500, uiMode = DARK)
@Composable fun AddProject_CloneBanner_Dark() = Banners(dark = true)

/** Without source control only "Remove project" works. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun AddProject_CloneBanner_NoSourceControl_Light() = Banners(state().copy(canWriteSourceControl = false))

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 400)
@Composable fun AddProject_CloneBanner_NoControls_Light() = Banners(state().copy(canWriteThreads = false))

// ---- New thread sheet ----

@Composable
private fun NewThread(state: ClientState, dark: Boolean = false, collapsed: Boolean? = null) = Window(dark) {
    Column(Modifier.fillMaxWidth()) {
        NewThreadSheetContent(state, dismiss = {}, start = { _, _ -> }, initiallyCollapsed = collapsed, projectAdd = ProjectAddUi(actions = actions))
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun AddProject_NewThreadEntry_Light() = NewThread(state())

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = DARK)
@Composable fun AddProject_NewThreadEntry_Dark() = NewThread(state(), dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 600)
@Composable fun AddProject_NewThreadCloneStatusHold_Light() = NewThread(state().copy(projectClonesLoaded = false), collapsed = true)

private val scratchConfig = config.copy(scratchSupported = true)
private val scratchProject = Project("p-scratch", "No project", "/home/dev/.t3/scratch", isScratch = true)

/** "No project" above the projects; the server has no scratch project yet. */
@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun NewThread_NoProjectOffered_Light() = NewThread(state(scratchConfig))

@Composable
private fun NoProjectPicked(dark: Boolean = false, collapsed: Boolean? = null) = Window(dark) {
    val base = state(scratchConfig)
    Column(Modifier.fillMaxWidth()) {
        NewThreadSheetContent(base.copy(projects = base.projects + scratchProject), dismiss = {}, start = { _, _ -> }, initiallyCollapsed = collapsed, openProjectId = scratchProject.id,
            projectAdd = ProjectAddUi(actions = actions))
    }
}

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800)
@Composable fun NewThread_NoProjectPicked_Light() = NoProjectPicked()

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 800, uiMode = DARK)
@Composable fun NewThread_NoProjectPicked_Dark() = NoProjectPicked(dark = true)

@PreviewTest @Preview(showBackground = true, widthDp = 400, heightDp = 500)
@Composable fun NewThread_NoProjectCollapsed_Light() = NoProjectPicked(collapsed = true)
