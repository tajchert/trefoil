package com.tajchert.trefoil.core.model

import com.tajchert.trefoil.core.model.AddProjectRules as R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddProjectRulesTest {
    private fun provider(kind: String, label: String, available: Boolean = true, auth: ProviderAuth = ProviderAuth.Authenticated,
        installHint: String? = "Install the CLI", detail: String? = null): SourceControlProvider {
        val base = SourceControlProvider(kind, label, available, auth, null, null, installHint, detail, R.repositoryHint(kind), false, null)
        val (ready, message) = R.readiness(kind, label, base)
        return base.copy(ready = ready, readinessMessage = message)
    }

    @Test fun readinessFollowsDiscovery() {
        assertEquals(false to "Provider status unavailable. Open Source Control settings and rescan.", R.readiness("github", "GitHub", null))
        assertEquals(false to "Install gh", R.readiness("github", "GitHub", provider("github", "GitHub", available = false, installHint = "Install gh")))
        assertEquals(false to "Run gh auth login", R.readiness("github", "GitHub",
            provider("github", "GitHub", auth = ProviderAuth.Unauthenticated, detail = "Run gh auth login")))
        assertEquals(false to "GitLab is not authenticated. Open Source Control settings for setup guidance.",
            R.readiness("gitlab", "GitLab", provider("gitlab", "GitLab", auth = ProviderAuth.Unauthenticated)))
        assertEquals("Unknown auth counts as ready", true to null, R.readiness("gitlab", "GitLab", provider("gitlab", "GitLab", auth = ProviderAuth.Unknown)))
        assertEquals(true to null, R.readiness("github", "GitHub", provider("github", "GitHub")))
    }

    @Test fun providersAreOfferedReadyFirstThenByLabel() {
        val github = provider("github", "GitHub", auth = ProviderAuth.Unauthenticated)
        val gitlab = provider("gitlab", "GitLab")
        val forgejo = provider("forgejo", "Forgejo")
        assertEquals("Only GitHub is on by default", listOf(github), R.visibleProviders(listOf(gitlab, github, forgejo), emptyMap()))
        assertEquals(listOf(forgejo, gitlab, github), R.visibleProviders(listOf(github, gitlab, forgejo), mapOf("gitlab" to true, "forgejo" to true)))
        assertEquals(listOf(gitlab), R.visibleProviders(listOf(github, gitlab), mapOf("github" to false, "gitlab" to true)))
        assertEquals("group/project", gitlab.hint)
        assertEquals("owner/repo", github.hint)
        assertEquals("repository", forgejo.hint)
    }

    @Test fun pastedUrlsNormalize() {
        assertEquals("https://github.com/owner/repo.git", R.normalizePastedCloneUrl(" owner/repo "))
        assertEquals("https://github.com/owner/repo.git", R.normalizePastedCloneUrl("owner/repo.git"))
        assertEquals("https://github.com/o/r", R.normalizePastedCloneUrl("https://github.com/o/r/tree/main/src"))
        assertEquals("https://gitlab.com/g/sub/p", R.normalizePastedCloneUrl("https://gitlab.com/g/sub/p/-/tree/x"))
        assertEquals("https://github.com/o/r", R.normalizePastedCloneUrl("https://github.com/o/r"))
        assertEquals("git@github.com:o/r.git", R.normalizePastedCloneUrl("git@github.com:o/r.git"))
        assertEquals("ssh://git@host:2222/o/r.git", R.normalizePastedCloneUrl("ssh://git@host:2222/o/r.git"))
    }

    @Test fun pastedCloneCommandsNormalize() {
        val url = "https://github.com/o/r.git"
        assertEquals(url, R.normalizePastedCloneUrl("git clone $url"))
        assertEquals(url, R.normalizePastedCloneUrl("gh repo clone $url"))
        assertEquals("git@github.com:o/r.git", R.normalizePastedCloneUrl("git  clone git@github.com:o/r.git"))
        assertEquals("https://github.com/octocat/Hello-World.git", R.normalizePastedCloneUrl("gh repo clone octocat/Hello-World"))
        assertEquals("https://github.com/octocat_acme/notes.git", R.normalizePastedCloneUrl("gh repo clone octocat_acme/notes"))
        // JavaScript's `\s` counts NBSP and Unicode spaces.
        assertEquals(url, R.normalizePastedCloneUrl("git\u00a0clone\u3000$url"))
        listOf("git clone --depth 1 $url", "gh repo clone $url folder", "git clone demo.git", "gh repo clone _org/repo")
            .forEach { assertEquals(it, R.normalizePastedCloneUrl(it)) }
    }

    @Test fun quotedCloneAddressesNormalize() {
        val url = "https://github.com/o/r.git"
        assertEquals(url, R.normalizePastedCloneUrl("git clone \"$url\""))
        assertEquals(url, R.normalizePastedCloneUrl("gh repo clone '$url'"))
        assertEquals("git@github.com:o/r.git", R.normalizePastedCloneUrl("git clone 'git@github.com:o/r.git'"))
        assertEquals("git://example.com/o/r.git", R.normalizePastedCloneUrl("git clone \"git://example.com/o/r.git\""))
        assertEquals("https://github.com/octocat/Hello-World.git", R.normalizePastedCloneUrl("gh repo clone \"octocat/Hello-World\""))
        listOf("git clone \"$url'", "git clone \"$url", "git clone \"$url\" \"my folder\"", "git clone \"demo.git\"", "gh repo clone 'o/r\"")
            .forEach { assertEquals(it, it, R.normalizePastedCloneUrl(it)) }
    }

    @Test fun gitFoldersNameTheirCheckout() {
        assertEquals("repo", R.cloneDirectoryName("/srv/repo/.git"))
        assertEquals("repo", R.cloneDirectoryName("C:\\code\\repo\\.git\\"))
        assertEquals("repo", R.cloneDirectoryName("https://host/o/repo/.git"))
        assertEquals("", R.cloneDirectoryName("git@host:~/.git"))
        assertEquals("github.com/o/repo", R.cloneRepositoryPath("https://github.com/o/repo/.git"))
    }

    @Test fun repositoryInputChecks() {
        assertEquals("Enter the full owner/repository name.", R.repositoryInputError("github", "owner/"))
        assertNull("A bare repository name is looked up as the user's own", R.repositoryInputError("github", "repo"))
        assertNull(R.repositoryInputError("github", "owner/repo"))
        assertNull(R.repositoryInputError("gitlab", "group/"))
        assertEquals("Choose a source control provider before continuing.", R.repositoryInputError("unknown", "o/r"))
        assertEquals("Enter a repository.", R.repositoryInputError("github", " "))
    }

    @Test fun cloneFolderNames() {
        assertEquals("repo", R.cloneDirectoryName("https://github.com/o/repo.git"))
        assertEquals("repo", R.cloneDirectoryName("git@github.com:o/repo.git"))
        assertEquals("repo", R.cloneDirectoryName("https://github.com/o/repo?x=1#y"))
        assertEquals("p", R.cloneDirectoryName("ssh://git@gitlab.com:2222/g/sub/p.git"))
        assertEquals("", R.cloneDirectoryName("https://github.com"))
        assertEquals("", R.cloneDirectoryName("https://host:8080"))
        assertEquals("local", R.cloneDirectoryName("/srv/git/local.git"))
        assertEquals("github.com/o/repo", R.cloneRepositoryPath("https://github.com/o/repo.git"))
        assertEquals("gitlab.com/g/sub/p", R.cloneRepositoryPath("git@gitlab.com:g/sub/p.git"))
        assertNull(R.cloneRepositoryPath("/srv/git/local.git"))
        assertNull(R.cloneRepositoryPath("https://h/../x"))
    }

    @Test fun cloneDestinations() {
        assertEquals("~/", R.initialBase(""))
        assertEquals("~/Desktop/dev/", R.initialBase(" Desktop/dev "))
        assertEquals("~/code/", R.initialBase("~/code"))
        assertEquals("/srv/", R.initialBase("/srv"))
        assertEquals("C:\\code\\", R.initialBase("C:\\code"))
        assertEquals("~/dev/", R.initialBase("~\\dev"))
        assertEquals("~/repo", R.defaultCloneDestination("~/", "https://github.com/o/repo.git", ghq = false))
        assertEquals("~/code/github.com/o/repo", R.defaultCloneDestination("~/code", "https://github.com/o/repo.git", ghq = true))
        assertEquals("C:\\code\\github.com\\o\\repo", R.defaultCloneDestination("C:\\code\\", "git@github.com:o/repo.git", ghq = true))
        assertEquals("ghq falls back to the folder name", "~/x", R.defaultCloneDestination("~/", "/srv/x.git", ghq = true))
        val gh = RepositoryInfo("github", "o/r", "https://github.com/o/r.git", "git@github.com:o/r.git")
        assertEquals(gh.url, R.defaultCloneUrl(gh))
        assertEquals("git@gitlab.com:g/p.git", R.defaultCloneUrl(RepositoryInfo("gitlab", "g/p", "https://gitlab.com/g/p.git", "git@gitlab.com:g/p.git")))
        assertEquals("https://codeberg.org/o/r.git", R.defaultCloneUrl(RepositoryInfo("forgejo", "o/r", "https://codeberg.org/o/r.git", "git@codeberg.org:o/r.git")))
    }

    @Test fun cloneCommandsWithGitAndScpAddressesNormalize() {
        listOf("git://example.com/o/r.git", "me@example.com:o/r.git", "example.com:o/r.git", "git@host")
            .forEach { assertEquals(it, it, R.normalizePastedCloneUrl("git clone $it")) }
        assertEquals("me@example.com:o/r.git", R.normalizePastedCloneUrl("gh repo clone me@example.com:o/r.git"))
        listOf("git clone C:\\x", "git clone --depth=1", "git clone me@example.com:o/r.git dir", "git clone ./local")
            .forEach { assertEquals(it, it, R.normalizePastedCloneUrl(it)) }
    }

    @Test fun windowsFoldersEndingInWhitespaceAreRefused() {
        val spaced = "This folder's name ends in whitespace, which project paths cannot keep. Rename the folder, then choose it again."
        listOf("C:\\demo \\", "C:/demo /", "C:\\demo \\.", "C:\\demo \\child\\..", "\\\\server\\share\\demo \\")
            .forEach { assertEquals(it, spaced, R.resolvePathError(it, windowsHost = true)) }
        assertNull(R.resolvePathError("C:\\demo \\..\\x", windowsHost = true))
        assertNull(R.resolvePathError("C:\\demo \\child", windowsHost = true))
        assertNull("A typed trailing space is a slip", R.resolvePathError("C:\\demo ", windowsHost = true))
    }

    @Test fun pathsAndTitles() {
        assertEquals("Enter a project path.", R.resolvePathError("  ", windowsHost = false))
        assertEquals("Windows-style paths are only supported on Windows environments.", R.resolvePathError("C:\\code", windowsHost = false))
        assertNull(R.resolvePathError("C:\\code", windowsHost = true))
        assertEquals("Relative paths require an active project in this environment.", R.resolvePathError("./x", windowsHost = false))
        assertNull(R.resolvePathError("~/code/app", windowsHost = false))
        val spaced = "This folder's name ends in whitespace, which project paths cannot keep. Rename the folder, then choose it again."
        listOf("/workspace/demo /", "/workspace/demo /child/..", "demo /.", "./demo /.")
            .forEach { assertEquals(it, spaced, R.resolvePathError(it, windowsHost = false)) }
        assertNull(R.resolvePathError("/srv/demo ", windowsHost = false))
        assertNull(R.resolvePathError("/workspace/demo /child/", windowsHost = false))
        listOf("demo /..", "/workspace/demo /..", "./demo /../").forEach { assertNotEquals(it, spaced, R.resolvePathError(it, windowsHost = false)) }
        assertEquals("app", R.titleFromPath("/home/me/app/"))
        assertEquals("app", R.titleFromPath("C:\\code\\app"))
        assertEquals("/", R.titleFromPath("/"))
        assertEquals("/srv/projects/my-cafe-app", R.newProjectPathPreview("/srv/projects", "My Café App!"))
        assertEquals("zolw-ssacy", R.newProjectFolderName("Żółw ßacy"))
        assertEquals("dads-dont-panic", R.newProjectFolderName("Dad's Don\u2019t Panic"))
        assertEquals("project", R.newProjectFolderName("???"))
        assertEquals("con-project", R.newProjectFolderName("CON"))
        assertEquals(64, R.newProjectFolderName("a".repeat(80)).length)
    }

    @Test fun theFirstThreadOfANewProjectStaysInItsFolder() {
        val state = ClientState(defaultThreadEnvMode = ThreadEnvMode.Worktree, projects = listOf(Project("p", "a", "/data/projects/a")),
            addProjectConfig = AddProjectConfig("/data/projects/", "", false, emptyMap(), windowsHost = false, cloneSupported = false))
        fun mode(value: ClientState) = value.newThreadSettings("p").envMode
        assertEquals(ThreadEnvMode.Local, mode(state))
        assertEquals(ThreadEnvMode.Worktree, mode(state.copy(threads = listOf(ThreadSummary("t", "p", "One")))))
        assertEquals(ThreadEnvMode.Worktree, mode(state.copy(olderSettled = OlderSettledThreads("2026-01-01T00:00:00Z", 0, mapOf("p" to 1)))))
        assertEquals(ThreadEnvMode.Worktree, mode(state.copy(projectDefaults = mapOf("p" to NewThreadDefaults(envMode = ThreadEnvMode.Worktree)))))
        assertEquals(ThreadEnvMode.Worktree, mode(state.copy(addProjectConfig = null)))
        // A project made by name in the user's own projects folder is known by its id alone.
        val named = state.copy(projects = listOf(Project("named-project-1", "a", "/home/me/code/a")), addProjectConfig = null)
        fun namedMode(value: ClientState) = value.newThreadSettings("named-project-1").envMode
        assertEquals(ThreadEnvMode.Local, namedMode(named))
        assertEquals(ThreadEnvMode.Worktree, namedMode(named.copy(threads = listOf(ThreadSummary("t", "named-project-1", "One")))))
        assertEquals(ThreadEnvMode.Worktree, namedMode(named.copy(olderSettled = OlderSettledThreads("2026-01-01T00:00:00Z", 0, mapOf("named-project-1" to 1)))))
        assertEquals(ThreadEnvMode.Worktree, namedMode(named.copy(projectDefaults = mapOf("named-project-1" to NewThreadDefaults(envMode = ThreadEnvMode.Worktree)))))
        assertEquals("A repository the user added there", ThreadEnvMode.Worktree, mode(state.copy(projects = listOf(Project("p", "a", "/home/me/code/a")))))
        listOf("/data/projects", "/data/projects/a/nested", "/data/projects-old/a")
            .forEach { assertFalse(it, R.isDirectChild(it, "/data/projects")) }
        assertTrue(R.isDirectChild("c:/Data/Projects/a/", "C:\\data\\projects"))
    }

    @Test fun cloneSummaryAndCredentials() {
        val p = ProjectCloneProgress("p", "u", "/w/repo", null, ClonePhase.Running, CloneStage.Receiving, 42, "1.2 MiB/s", false, null, 1)
        assertEquals("Receiving objects · 42% · 1.2 MiB/s", R.cloneSummary(p))
        assertEquals("Receiving objects · 42% · Stalled", R.cloneSummary(p.copy(stalled = true)))
        assertEquals("Connecting", R.cloneSummary(p.copy(stage = CloneStage.Connecting, percent = null, detail = null)))
        assertEquals("repo", R.cloneDisplayName(p))
        assertEquals("o/r", R.cloneDisplayName(p.copy(repository = RepositoryInfo("github", "o/r", "u", "s"))))
        assertEquals("https://github.com/o/r.git", R.withoutCredentials("https://user:tok@github.com/o/r.git?x=1"))
        assertEquals("git@github.com:o/r.git", R.withoutCredentials("git@github.com:o/r.git"))
        assertEquals("ssh://host/o/r.git", R.withoutCredentials("ssh://user:pass@host/o/r.git"))
        assertEquals("git://host/o/r.git", R.withoutCredentials("git://tok@host/o/r.git"))
        assertEquals("git+ssh://host/o/r", R.withoutCredentials("git+ssh://user:p@ss@host/o/r"))
        assertEquals("Only an http(s) query carries a login", "ssh://host/o/r?x=1", R.withoutCredentials("ssh://u@host/o/r?x=1"))
        assertEquals("file:///srv/a@b", R.withoutCredentials("file:///srv/a@b"))
    }

    @Test fun createAndCloneGatesFollowTheState() {
        val config = AddProjectConfig(null, "", false, emptyMap(), windowsHost = false, cloneSupported = true)
        assertFalse(ClientState().canCreateProjects)
        val writable = ClientState(canWriteThreads = true)
        assertTrue(writable.canCreateProjects)
        assertFalse(writable.copy(addProjectConfig = config).canCloneProjects)
        assertTrue(writable.copy(addProjectConfig = config, canWriteSourceControl = true).canCloneProjects)
        assertFalse(writable.copy(addProjectConfig = config.copy(cloneSupported = false), canWriteSourceControl = true).canCloneProjects)
    }
}
