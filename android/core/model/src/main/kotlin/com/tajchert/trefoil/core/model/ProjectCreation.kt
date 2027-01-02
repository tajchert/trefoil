package com.tajchert.trefoil.core.model

/* Add-project rules adapted from T3 Code `packages/client-runtime/src/operations/projects.ts`,
 * `packages/shared/src/{path.ts,cloneUrl.ts}` and `packages/contracts/src/projectClone.ts` (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */

/** What the connected server offers for adding a project; see [ClientState.addProjectConfig]. */
data class AddProjectConfig(
    /** `ServerConfig.newProjectsRoot`; null hides "New project". */
    val newProjectsRoot: String?,
    /** `settings.addProjectBaseDirectory` ("" = home). */
    val baseDirectory: String,
    /** `settings.ghqCloneLayout`: clones go to `<base>/<host>/<owner>/<repo>`. */
    val ghqCloneLayout: Boolean,
    /** `settings.offeredSourceControlProviders`; an unset kind is off, except GitHub. */
    val offeredProviders: Map<String, Boolean>,
    /** The host runs Windows (`ServerConfig.platform` / `os`); only then do `C:\` paths resolve. */
    val windowsHost: Boolean,
    /** `environment.capabilities.projectCloneTracking`; false hides every clone row. */
    val cloneSupported: Boolean,
    /** `ServerConfig.scratchWorkspaceRoot` is set: threads can start without a project (`projects.ensureScratch`). */
    val scratchSupported: Boolean = false,
    /** `ServerConfig.newProjectDestination`: where a project made by name goes; older servers leave it out and use [newProjectsRoot]. */
    val newProjectDestination: String? = null,
)

enum class ProviderAuth { Authenticated, Unauthenticated, Unknown }

/** One `server.discoverSourceControl` provider, with its add-project readiness ([AddProjectRules.readiness]). */
data class SourceControlProvider(
    val kind: String, val label: String, val available: Boolean, val auth: ProviderAuth,
    val account: String?, val host: String?, val installHint: String?, val detail: String?,
    /** Repository field hint: "owner/repo" (GitHub), "group/project" (GitLab), else "repository". */
    val hint: String,
    val ready: Boolean, val readinessMessage: String?,
)

/** T3 `SourceControlRepositoryInfo`. */
data class RepositoryInfo(val provider: String, val nameWithOwner: String, val url: String, val sshUrl: String)
data class BrowseEntry(val name: String, val fullPath: String)
/** `filesystem.browse` directories under [parentPath]. [pathMissing]: the folder does not exist (a clone creates it). */
data class BrowseResult(val parentPath: String, val entries: List<BrowseEntry>, val pathMissing: Boolean = false)

enum class ClonePhase { Running, Done, Failed, Cancelled }
enum class CloneStage { Connecting, Counting, Receiving, Resolving, Checkout }

/** T3 `ProjectCloneSnapshot` of one tracked clone. */
data class ProjectCloneProgress(
    val projectId: String, val remoteUrl: String, val destinationPath: String, val repository: RepositoryInfo?,
    val phase: ClonePhase, val stage: CloneStage, val percent: Int?, val detail: String?, val stalled: Boolean,
    val error: String?, val sequence: Long,
)

/**
 * A project the server created. [commitError]: `projects.createNew` made it without a first commit (non-blocking).
 * [existing]: the folder was already a project, so nothing was sent and [projectId] is that project.
 */
data class CreatedProject(val projectId: String, val workspaceRoot: String, val commitError: String? = null, val existing: Boolean = false)

/** An add-project write that was never sent (offline, stale or the machine changed): safe to try again. */
class ProjectCreationNotSent(message: String = "Reconnect and try again; nothing was sent") : IllegalStateException(message)

/** Refusals are definite: nothing changed on the server. [message] is the server's reason, safe to show. */
class ProjectCreationRefused(message: String) : IllegalStateException(message)

/**
 * An add-project write was sent but its outcome is unknown (the session failed; nothing is resent). [projectId] is the id the
 * client sent, when it chose one: after a reconnect, [TrefoilClient.awaitProject] tells whether the project exists.
 */
class ProjectCreationUncertain(val projectId: String?, message: String) : UncertainOutcomeException(message)

/** Pure add-project rules (T3 mobile `AddProjectScreen` and client-runtime `operations/projects.ts`). */
object AddProjectRules {
    /** T3 default source control host: offered unless switched off. */
    const val DEFAULT_PROVIDER = "github"
    private const val UNAVAILABLE_HINT = "Provider status unavailable. Open Source Control settings and rescan."
    /**
     * The characters JavaScript's `\s` matches, for use inside a class: upstream counts Unicode spaces and NBSP, while `\s`
     * here is ASCII on the JVM and differs on Android's ICU.
     */
    private const val JS_SPACE = "\\t\\n\\u000B\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff"
    private val REPOSITORY_SHORTHAND = Regex("^[A-Za-z0-9](?:[A-Za-z0-9_-]{0,37}[A-Za-z0-9-])?/[A-Za-z0-9._-]+(?:\\.git)?$")
    /** `git clone` or `gh repo clone` in front of a single URL, as copied from a README; anything with arguments stays. */
    private val CLONE_COMMAND = Regex("^(?:git|gh[$JS_SPACE]+repo)[$JS_SPACE]+clone[$JS_SPACE]+(?=(?:https?://|ssh://|git@)[^$JS_SPACE\"'&;|]+$)")
    /** The lone argument of a clone command; used when it is a `git://` or SCP-style address, whoever the user is. */
    private val CLONE_TARGET = Regex("^(?:git|gh[$JS_SPACE]+repo)[$JS_SPACE]+clone[$JS_SPACE]+([^-$JS_SPACE\"'&;|][^$JS_SPACE\"'&;|]*)$")
    /** A clone command whose lone argument is wrapped in matching quotes: the command, the quote, the argument. */
    private val QUOTED_CLONE = Regex("^((?:git|gh[$JS_SPACE]+repo)[$JS_SPACE]+clone[$JS_SPACE]+)([\"'])([^-$JS_SPACE\"'&;|][^$JS_SPACE\"'&;|]*)\\2$")
    private val GH_CLONE_ARGUMENT = Regex("^gh[$JS_SPACE]+repo[$JS_SPACE]+clone[$JS_SPACE]+([^$JS_SPACE]+)$")
    private val CHECKOUT_GIT_FOLDER = Regex("(?:^|[/\\\\:])([^/\\\\:]+)[/\\\\]+\\.git[/\\\\]*$")
    private val INCOMPLETE_GITHUB_OWNER_PATH = Regex("^[A-Za-z0-9](?:[A-Za-z0-9_-]{0,38})/+$")
    private val WINDOWS_DRIVE = Regex("^[a-zA-Z]:([/\\\\]|$)")
    private val SCP_LIKE_URL = Regex("^(?:[^@/$JS_SPACE]+@)?(\\[[^\\]@/$JS_SPACE]+\\]|[^:/$JS_SPACE\\[\\]]+):(?!//)(.+)$")
    private val URL_WITH_HOST = Regex("^(?:ssh|https?|git)://(?:[^/$JS_SPACE]*@)?(\\[[^\\]@/$JS_SPACE]+\\]|[^@:/$JS_SPACE]+)(?::[0-9]+)?/(.+)$", RegexOption.IGNORE_CASE)
    private val PAGE_URL = Regex("^https?://(?:www\\.)?(github\\.com|gitlab\\.com)/([^?#]+?)/?(?:[?#].*)?$", RegexOption.IGNORE_CASE)
    private val WINDOWS_RESERVED_NAME = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])$")
    private val UNSAFE_SEGMENT = Regex("^\\.{1,2}$|[\\\\:*?\"<>|\\p{Cntrl}]|[ .]$")
    internal val LATIN_FOLDS = mapOf('Ŀ' to "L", 'ŀ' to "l", 'ŉ' to "n", 'Đ' to "D", 'đ' to "d", 'Ð' to "D", 'ð' to "d", 'ß' to "ss",
        'ẞ' to "SS", 'Ł' to "L", 'ł' to "l", 'Ø' to "O", 'ø' to "o", 'Æ' to "AE", 'æ' to "ae", 'Œ' to "OE", 'œ' to "oe", 'Þ' to "TH",
        'þ' to "th", 'Ħ' to "H", 'ħ' to "h", 'ı' to "i", 'ĸ' to "q", 'Ŋ' to "N", 'ŋ' to "n", 'Ŧ' to "T", 'ŧ' to "t")

    /** Repository field hint of the T3 provider definitions; other hosts are generic. */
    fun repositoryHint(kind: String): String = when (kind) {
        "github" -> "owner/repo"
        "gitlab" -> "group/project"
        else -> "repository"
    }

    /** T3 `buildAddProjectRemoteSourceReadiness`: ready, or not with the hint to show. `unknown` auth counts as ready. */
    fun readiness(kind: String, label: String, discovered: SourceControlProvider?): Pair<Boolean, String?> = when {
        discovered == null || discovered.kind != kind -> false to UNAVAILABLE_HINT
        !discovered.available -> false to (discovered.installHint?.takeIf { it.isNotBlank() } ?: "$label is not installed on the host.")
        discovered.auth == ProviderAuth.Unauthenticated -> false to (discovered.detail?.takeIf { it.isNotBlank() }
            ?: "$label is not authenticated. Open Source Control settings for setup guidance.")
        else -> true to null
    }

    /** T3 `isSourceControlProviderOffered`: an unset kind is off, except the default provider (GitHub). */
    fun offered(offered: Map<String, Boolean>, kind: String): Boolean = offered[kind] ?: (kind == DEFAULT_PROVIDER)

    /** T3 `sortAddProjectProviderSources`: offered providers, ready first, then by label. */
    fun visibleProviders(all: List<SourceControlProvider>, offered: Map<String, Boolean>): List<SourceControlProvider> =
        all.filter { offered(offered, it.kind) }.sortedWith(compareBy<SourceControlProvider> { !it.ready }.thenBy { it.label })

    /** T3 `normalizePastedCloneUrl`: `owner/repo` becomes its GitHub https URL, a GitHub or GitLab page its repository URL. */
    fun normalizePastedCloneUrl(input: String): String {
        val pasted = input.trim()
        val typed = QUOTED_CLONE.find(pasted)?.let { it.groupValues[1] + it.groupValues[3] } ?: pasted
        val target = CLONE_TARGET.find(typed)?.groupValues?.get(1)?.takeIf {
            it.startsWith("git://") || (!WINDOWS_DRIVE.containsMatchIn(it) && SCP_LIKE_URL.matches(it))
        }
        val trimmed = target ?: typed.replace(CLONE_COMMAND, "")
        val shorthand = GH_CLONE_ARGUMENT.find(trimmed)?.groupValues?.get(1) ?: trimmed
        if (REPOSITORY_SHORTHAND.matches(shorthand)) return "https://github.com/${if (shorthand.endsWith(".git")) shorthand else "$shorthand.git"}"
        // A command that is not a clone address stays as pasted, quotes included.
        return repositoryUrlFromPage(trimmed) ?: trimmed.takeUnless { it == typed } ?: pasted
    }

    /** A browser page below a repository (`/o/r/tree/x`, `/g/p/-/tree/x`) to the repository URL; null for anything else. */
    private fun repositoryUrlFromPage(input: String): String? {
        val match = PAGE_URL.find(input) ?: return null
        val host = match.groupValues[1].lowercase()
        val segments = match.groupValues[2].split('/').filter { it.isNotEmpty() }
        val repository = if (host == "gitlab.com") segments.indexOf("-").let { if (it >= 0) segments.take(it) else return null }
        else segments.take(2).takeIf { segments.size > 2 } ?: return null
        if (repository.size < 2) return null
        return "https://$host/${repository.joinToString("/")}"
    }

    /** Checks before a lookup (T3 `githubIncompleteOwnerRepositoryMessage`); null when the input may be looked up. */
    fun repositoryInputError(provider: String, input: String): String? = when {
        provider.isBlank() || provider == "unknown" -> "Choose a source control provider before continuing."
        input.isBlank() -> "Enter a repository."
        provider == "github" && INCOMPLETE_GITHUB_OWNER_PATH.matches(input.trim()) -> "Enter the full owner/repository name."
        else -> null
    }

    /** T3 `getCloneDirectoryName`: the repository's folder name (last path segment without `.git`), "" when there is none. */
    fun cloneDirectoryName(remoteUrl: String): String {
        val trimmed = remoteUrl.trim()
        val scheme = trimmed.indexOf("://")
        val scp = scheme < 0 && !WINDOWS_DRIVE.containsMatchIn(trimmed) && SCP_LIKE_URL.matches(trimmed)
        val local = scheme < 0 && !scp
        val withoutQuery = when {
            local -> trimmed
            trimmed.startsWith("ssh://", ignoreCase = true) || scp -> trimmed.substringBefore('?')
            else -> trimmed.split('?', '#').first()
        }
        val hasHost = (scheme >= 0 && !withoutQuery.startsWith("file:///", ignoreCase = true)) || scp
        val path = if (scheme >= 0) withoutQuery.substring(scheme + 3) else withoutQuery
        val segments = path.split(Regex("[/\\\\:]+")).filter { it.isNotBlank() }
        // `repo/.git` names the checkout `repo`; a URL's host is never that folder.
        val checkout = CHECKOUT_GIT_FOLDER.find(if (scheme >= 0) path.replaceFirst(Regex("^[^/\\\\]*"), "") else path)?.groupValues?.get(1)
        if (checkout == null && hasHost && segments.size < 2) return ""
        val last = (checkout ?: segments.lastOrNull())?.trim().orEmpty()
        if (checkout == null && hasHost && segments.size == 2 && last.all { it.isDigit() }) return ""
        val name = last.removeSuffix(".git")
        return if (name == "." || name == ".." || checkout == "~") "" else name
    }

    /** T3 `cloneUrlRepositoryPath`: the ghq folders `<host>/<owner>/<repo>`, or null for local paths and unsafe names. */
    fun cloneRepositoryPath(remoteUrl: String): String? {
        val trimmed = remoteUrl.trim()
        if (WINDOWS_DRIVE.containsMatchIn(trimmed)) return null
        val (host, rawPath) = URL_WITH_HOST.find(trimmed)?.let { it.groupValues[1] to it.groupValues[2].split('?', '#').first() }
            ?: SCP_LIKE_URL.find(trimmed)?.let { it.groupValues[1] to it.groupValues[2].substringBefore('?') } ?: return null
        val path = runCatching { java.net.URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
        val segments = (listOf(host) + path.split('/').filter { it.isNotEmpty() }).toMutableList()
        if (segments.size > 1 && segments.last() == ".git" && segments[segments.lastIndex - 1] != "~") segments.removeAt(segments.lastIndex)
        segments[segments.lastIndex] = segments.last().removeSuffix(".git")
        if (segments.size < 2 || segments.any { it.isEmpty() || UNSAFE_SEGMENT.containsMatchIn(it) || WINDOWS_RESERVED_NAME.matches(it.lowercase()) }) return null
        return segments.joinToString("/")
    }

    /** T3 `getAddProjectInitialQuery`: the folder clones and browsing start in; a bare relative setting is under home. */
    fun initialBase(baseDirectory: String): String {
        val trimmed = baseDirectory.trim()
        if (trimmed.isEmpty()) return "~/"
        // `~\dev` as typed on a Windows host.
        if (trimmed.startsWith("~\\")) return directoryPath(trimmed.replace('\\', '/'))
        val anchored = trimmed == "~" || trimmed.startsWith("~/") || isAbsolutePath(trimmed) || isExplicitRelativePath(trimmed)
        return directoryPath(if (anchored) trimmed else "~/$trimmed")
    }

    /** `<base>/<repo>`, or `<base>/<host>/<owner>/<repo>` with the ghq layout (T3 `getCloneDirectoryPath`). */
    fun defaultCloneDestination(base: String, remoteUrl: String, ghq: Boolean): String {
        val folder = (if (ghq) cloneRepositoryPath(remoteUrl) else null) ?: cloneDirectoryName(remoteUrl)
        return childPath(base, folder)
    }

    /** T3 `getDefaultCloneUrl`: GitLab clones over SSH by default, every other host over https. */
    fun defaultCloneUrl(info: RepositoryInfo): String = if (info.provider == "gitlab") info.sshUrl else info.url

    /** T3 `resolveAddProjectPath` errors; null when [input] can be sent. */
    fun resolvePathError(input: String, windowsHost: Boolean): String? {
        val path = input.trim()
        return when {
            path.isEmpty() -> "Enter a project path."
            endsInWhitespace(path, windowsHost) ->
                "This folder's name ends in whitespace, which project paths cannot keep. Rename the folder, then choose it again."
            isWindowsAbsolutePath(path) && !windowsHost -> "Windows-style paths are only supported on Windows environments."
            isExplicitRelativePath(path) -> "Relative paths require an active project in this environment."
            else -> null
        }
    }

    /**
     * Project roots are stored trimmed, so a folder named `demo ` cannot be added without naming its sibling, on Windows too.
     * A separator or a dot segment can follow the name.
     */
    private fun endsInWhitespace(path: String, windowsHost: Boolean): Boolean {
        val names = ArrayDeque<String>()
        (if (windowsHost) path.split('/', '\\') else path.split('/')).forEach { if (it == "..") names.removeLastOrNull() else if (it.isNotEmpty() && it != ".") names.addLast(it) }
        return names.lastOrNull()?.lastOrNull()?.isWhitespace() == true
    }

    /** Whether [folder] sits right inside [root]; Windows paths compare without regard to case or separator. */
    fun isDirectChild(folder: String, root: String): Boolean {
        fun comparable(path: String): String {
            val trimmed = trimTrailingSeparators(path.trim())
            return if (isWindowsAbsolutePath(trimmed)) trimmed.replace('/', '\\').lowercase() else trimmed
        }
        val parent = comparable(root)
        val separator = if (isWindowsAbsolutePath(parent)) "\\" else "/"
        val prefix = if (parent.endsWith(separator)) parent else parent + separator
        val child = comparable(folder)
        return child.startsWith(prefix) && child.length > prefix.length && separator !in child.substring(prefix.length)
    }

    /** T3 `inferProjectTitleFromPath`: the last path segment. */
    fun titleFromPath(path: String): String {
        val normalized = trimTrailingSeparators(path.trim())
        return normalized.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: normalized
    }

    /** T3 `getNewProjectPathPreview`: where `projects.createNew` puts [name]. */
    fun newProjectPathPreview(root: String, name: String): String = childPath(root, newProjectFolderName(name))

    /** T3 `newProjectFolderName`: an ASCII slug of [name], "project" when nothing is left. */
    fun newProjectFolderName(name: String): String {
        val folded = java.text.Normalizer.normalize(name.map { LATIN_FOLDS[it] ?: it.toString() }.joinToString(""), java.text.Normalizer.Form.NFKD)
            .replace(Regex("[\\u0300-\\u036f]"), "")
        // Apostrophes join a word: "Dad's" is "dads", not "dad-s".
        val slug = folded.lowercase().straightApostrophes().replace("'", "").replace(Regex("[^a-z0-9]+"), "-").trimStart('-').take(64).trimEnd('-')
        if (slug.isEmpty()) return "project"
        return if (WINDOWS_RESERVED_NAME.matches(slug)) "$slug-project" else slug
    }

    /** T3 `projectCloneDisplayName`: the repository's `owner/name`, else the destination's last folder. */
    fun cloneDisplayName(p: ProjectCloneProgress): String = p.repository?.nameWithOwner ?: titleFromPath(p.destinationPath)

    /** T3 `projectCloneProgressSummary`: "Receiving objects · 42% · Stalled" (a stall hides git's stale detail). */
    fun cloneSummary(p: ProjectCloneProgress): String {
        val parts = mutableListOf(when (p.stage) {
            CloneStage.Connecting -> "Connecting"
            CloneStage.Counting -> "Counting objects"
            CloneStage.Receiving -> "Receiving objects"
            CloneStage.Resolving -> "Resolving deltas"
            CloneStage.Checkout -> "Checking out files"
        })
        p.percent?.let { parts += "$it%" }
        if (p.stalled) parts += "Stalled" else p.detail?.takeIf { it.isNotEmpty() }?.let { parts += it }
        return parts.joinToString(" · ")
    }

    /**
     * Drops the userinfo of any `scheme://` remote URL, and an http(s) query, before it is shown or logged. T3
     * `withoutRemoteUrlCredentials` covers only http(s); a password can be pasted into any scheme.
     */
    fun withoutCredentials(url: String): String {
        val stripped = url.replace(Regex("^([a-z][a-z0-9+.-]*://)[^/?#]*@", RegexOption.IGNORE_CASE), "$1")
        return if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) stripped.replace(Regex("\\?[^#]*"), "") else stripped
    }

    private fun isWindowsAbsolutePath(value: String) = value.startsWith("\\\\") || WINDOWS_DRIVE.containsMatchIn(value)
    private fun isAbsolutePath(value: String) = value.startsWith("/") || isWindowsAbsolutePath(value)
    private fun isExplicitRelativePath(value: String) = value == "." || value == ".." ||
        listOf("./", "../", ".\\", "..\\").any { value.startsWith(it) }
    private fun separatorOf(path: String) = if (!path.contains('/') && (path.contains('\\') || WINDOWS_DRIVE.containsMatchIn(path))) "\\" else "/"
    private fun directoryPath(path: String): String {
        val trimmed = path.trim()
        return if (trimmed.isEmpty() || trimmed.endsWith("/") || trimmed.endsWith("\\")) trimmed else trimmed + separatorOf(trimmed)
    }
    private fun childPath(base: String, name: String): String {
        val folder = name.trim()
        if (folder.isEmpty()) return base
        val directory = directoryPath(base)
        return directory + if (directory.endsWith("\\")) folder.replace('/', '\\') else folder
    }
    private fun trimTrailingSeparators(value: String): String {
        if (value == "/" || value == "\\" || Regex("^[a-zA-Z]:[/\\\\]$").matches(value)) return value
        return value.trimEnd('/', '\\').ifEmpty { value }
    }
}
