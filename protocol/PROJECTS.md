# Projects: add, create and clone wire contract

This file records the T3 RPCs Trefoil uses to add a project to a connected environment: pick an existing folder,
create a new Git project from a name, or clone a repository from GitHub, GitLab or any Git URL, then start a thread
in it. It was read from the T3 sources at the pin `59b69dff531acd79127c859e0c4268b4a9350bab` (protocol/SPEC.md).
Nothing here is **Observed** on a live server yet; everything is **Read** from source unless it says otherwise.

Upstream paths below are relative to the T3 Code checkout at that pin. Read them with
`git show 59b69dff531acd79127c859e0c4268b4a9350bab:<path>`, not from the working tree, which moves on.

All calls are Effect-RPC requests on the existing WebSocket (see [SPEC](SPEC.md)). Every RPC below can also fail with
`EnvironmentAuthorizationError`, which Trefoil maps to "no permission".

## Capabilities and settings

| Source | Flag or field | Meaning | Trefoil |
|---|---|---|---|
| `environment.capabilities.projectCloneTracking` | optional boolean | the clone RPCs and `subscribeProjectClones` exist | Required for clone rows. Absent or false: hide clone rows. |
| `ServerConfig.newProjectsRoot` | optional, trimmed, non-empty | where new projects are created on the host | Required for "New project". Absent: hide the row. Path preview is `newProjectsRoot/<newProjectFolderName(name)>`. |
| (none) `filesystem.browse`, `server.discoverSourceControl`, `sourceControl.lookupRepository` | no flag | | Treat a method-not-found or unknown-tag error as "feature unavailable": hide the folder browser (typed path only) and the provider rows. |
| `ServerConfig.scratchWorkspaceRoot` | optional string | "No project" on the New thread sheet | Absent hides it, unless a scratch project is already listed. |
| Settings: `addProjectBaseDirectory` | string, default `""` | base for default clone destinations | Empty means `~/`. |
| Settings: `ghqCloneLayout` | bool, default `false` | clone to `base/<host>/<owner>/<repo>` | |
| Settings: `offeredSourceControlProviders` | `Record<string, bool>` | which provider rows to show | Unset host is off, except GitHub, which defaults on. |

The scopes that gate the calls below are `filesystem:read`, `orchestration:operate`, `orchestration:read` and
`source-control:write`.

## RPC table

| RPC | Payload | Success | Errors | Scope | Since |
|---|---|---|---|---|---|
| `projects.mutate` (member `project.create`) | `{type:"project.create", commandId, projectId, title, workspaceRoot, createWorkspaceRootIfMissing?: bool, defaultModelSelection?: ModelSelection\|null, scripts?, trackedFolders?}` | `Project {id, title, workspaceRoot, repositoryIdentity?, …, createdAt, updatedAt, deletedAt}` | `ProjectMutationError {_tag, commandId, message}` | `orchestration:operate` | original |
| `projects.mutate` (member `project.delete`) | `{type:"project.delete", commandId, projectId, force?}` | Project | `ProjectMutationError` | `orchestration:operate` | older |
| `projects.createNew` | `{name: string ≤200}` | `{projectId, workspaceRoot, commitError?: string}` | `OrchestrationDispatchCommandError {_tag, message, bootstrapThreadDisposition?}` | `orchestration:operate` | 148e6deea04 (2026-10-01) |
| `projects.ensureScratch` | `{}` | `{projectId}` | `OrchestrationDispatchCommandError`, `EnvironmentAuthorizationError` | `orchestration:operate` | 6b286ae8a20 (2026-09-30) |
| `filesystem.browse` | `{partialPath: trimmed ≤512, cwd?}` | `{parentPath, entries:[{name, fullPath}]}` (directories only) | `FilesystemBrowseError {_tag, partialPath?, cwd?, failure?, parentPath?, platform?, pathMissing?: bool, message}` | `filesystem:read` | 44afe784a3b (2026-04-15) |
| `server.discoverSourceControl` | `{}` | `{versionControlSystems:[…], sourceControlProviders:[ProviderDiscovery]}` | auth only | `orchestration:read` | d7969264de6 (2026-05-03) |
| `sourceControl.lookupRepository` | `{provider, repository, cwd?}` | `SourceControlRepositoryInfo {provider, nameWithOwner, url, sshUrl}` | `SourceControlRepositoryError {_tag, provider, operation, detail}` | `orchestration:read` | d7969264de6 |
| `projectClone.start` | `{projectId (client UUID), title, createdAt (ISO), provider?, repository?, remoteUrl?, destinationPath, protocol?: "auto"\|"ssh"\|"https"}` | `{projectId, cwd, remoteUrl, repository: Info\|null}` | `SourceControlRepositoryError \| OrchestrationDispatchCommandError` | `source-control:write` (mobile also needs `orchestration:operate`) | 8d7c700c178 (2026-09-14) |
| `projectClone.cancel` | `{projectId}` | `{applied: bool}` | auth | `source-control:write` | 8d7c700c178 |
| `projectClone.retry` | `{projectId}` | `{applied: bool}` | `SourceControlRepositoryError` | `source-control:write` | 8d7c700c178 |
| `subscribeProjectClones` (stream) | `{}` | each event is the full `ProjectCloneSnapshot[]` | auth | `orchestration:read` | 8d7c700c178 |

Not used in v1: `sourceControl.cloneRepository` (clone without a project),
`sourceControl.publishRepository`, `sourceControl.appAccess`, `sourceControl.signInStart` / `signInWait` /
`signInCancel` (device flow), and `sourceControl.starred` / `star`.

### Shapes

`ProviderDiscovery` = `{kind, label, executable?, status: "available" | "missing", version: Option<string>, installHint,
detail: Option<string>, auth: {status: "authenticated" | "unauthenticated" | "unknown", account: Option, host: Option,
detail: Option, accounts?}, appSignIn?: bool}`.

`Option` fields: the wire encoding is not yet confirmed by a fixture. Expect either a plain value or absent, or
`{_tag: "Some", value}` / `{_tag: "None"}`. Parse both leniently.

`ProjectCloneSnapshot` = `{projectId, remoteUrl, destinationPath, repository: Info | null, phase: "running" | "done" |
"failed" | "cancelled", stage: "connecting" | "counting" | "receiving" | "resolving" | "checkout", percent: int | null,
detail: string | null (≤200), stalled?: bool, error: string | null (≤1000), startedAt, endedAt | null, sequence}`.

## Errors

Errors are tagged (`_tag`) and arrive through the existing Trefoil RPC error path (ServerRejected).

| `_tag` | Meaning for a write | Trefoil |
|---|---|---|
| `ProjectMutationError` | definite refusal | `ProjectCreationRefused(message)` |
| `OrchestrationDispatchCommandError` | definite refusal | `ProjectCreationRefused(message)` |
| `SourceControlRepositoryError` | definite refusal | `ProjectCreationRefused(message)` |
| `ProjectConflictError` | path owned by another project | `ProjectCreationRefused(message)` |
| `EnvironmentAuthorizationError` | definite refusal | `ProjectCreationRefused(message)` |
| `FilesystemBrowseError` | read only | `failure` / `pathMissing` decide the UI text |

Clone-specific server messages worth matching on the UI side:

- `"Destination path already exists and is not empty."`: a non-empty existing directory.
- `"A clone into this destination is already in progress."`: a second clone into the same destination.
- `filesystem.browse` on a clone destination that does not exist returns `failure: "read_directory_failed"` with
  `pathMissing: true`. Show "This folder does not exist yet. Cloning creates it.", not an error.

## Write semantics

- Writes go through the session's refusable-mutation path: check the environment, connected, not stale, and the
  scopes first. Otherwise nothing is sent (CommandNotSent).
- Each write is sent exactly once. It is never retried or replayed after a disconnect.
- The client generates `projectId` and `commandId` UUIDs before sending `project.create` and `projectClone.start`.
  On an uncertain outcome (timeout or disconnect), reconcile by looking up that `projectId` in the shell after
  reconnect (`awaitProject`). Report "created", or "may not have been created; check the project list". Never
  resend.
- `projects.createNew` has no client id. On an uncertain outcome, say it may have been created and to check the list.
  Do not retry.
- `projects.ensureScratch` finds the scratch project or creates it, so the user may tap again after an uncertain outcome;
  the client itself never resends. The scratch folder is not a Git checkout: its threads always launch with the `root` workspace.
- `projectClone.start` returns once the project row exists. The clone then runs in the background and is reported
  through `subscribeProjectClones`. On `done` the server resolves the repository identity and refreshes git status.
- `projects.createNew` with `commitError` set means the project exists. Show "Created without a first commit" as a
  non-blocking note.
- The clone subscription is scoped per environment. A failure in one environment never touches another. Resubscribe
  on reconnect; full-array events mean no replay problem.
- Never log remote URLs with embedded credentials, tokens or path contents beyond what existing logs already do.
  Strip `user:pass@` before logging or displaying a URL.

## Client rules

These are pure rules ported from the upstream mobile app. They live in Trefoil's `AddProjectRules` (to be added in
`core/model`), with unit tests.

- **Readiness.** A provider missing from discovery is not ready ("Provider status unavailable. Open Source Control
  settings and rescan."). `status != available` is not ready and shows `installHint`. `auth.status == unauthenticated`
  is not ready and shows `auth.detail`, or "<label> is not authenticated…". Everything else is ready, and `unknown`
  auth counts as ready.
- **Provider rows.** Sorted ready-first, then by label. Filtered by `offeredSourceControlProviders`. Not-ready rows are
  disabled and show the readiness hint.
- **Provider definitions.** GitHub: `kind=github`, label "GitHub", CLI `gh`, hint `owner/repo`, public host
  `github.com`, default transport https (use `info.url`). GitLab: `kind=gitlab`, label "GitLab", CLI `glab`, hint
  `group/project`, public host `gitlab.com`, default transport ssh (use `info.sshUrl`). Any other provider the server
  reports is rendered generically with its label and https.
- **Pasted URLs.** `owner/repo` becomes `https://github.com/owner/repo.git`. Browser page URLs
  (`https://github.com/o/r/tree/x`, `https://gitlab.com/g/p/-/tree/x`) become the repository URL. `git@…` and `ssh://`
  are left alone.
- **Input errors.** An incomplete GitHub input (`owner/` or `owner`) reads "Enter the full owner/repository name." A
  provider of "unknown" reads "Choose a source control provider before continuing." An empty path reads "Enter a
  project path." A `C:\` path on a non-Windows host reads "Windows-style paths are only supported on Windows
  environments."
- **Names and destinations.** The clone directory name is the last path segment with `.git` stripped. The default
  base is `~/` when `addProjectBaseDirectory` is empty, and a bare relative `x` becomes `~/x/`. The destination is
  `base/<repoName>`, or `base/<host>/<owner>/<repo>` with `ghqCloneLayout`.
- **Project title.** The last path segment of the workspace root. Send `createWorkspaceRootIfMissing: true` and
  `defaultModelSelection: null`. Project creation never creates a thread.
- **Existing project.** If the resolved path equals an existing project's `workspaceRoot`, skip the RPC and continue
  to a draft for that project. For a clone, do this only when the repository matches.
- **Repository identity (Trefoil dedupe).** Shell projects may carry `repositoryIdentity` (plain or as an Option
  `Some`) with `canonicalKey`, e.g. `github.com/octo/demo`. Absent or blank means no key. Trefoil computes the key of
  a remote with `RepositoryKeys.fromRemote` (port of `repositoryKeyFromRemote`) and, before any clone, opens the
  project of the same environment whose key matches instead of cloning. This is broader than upstream, which compares
  keys only when a project already sits at the destination path. Fixture: `add-project.json`
  `shellProjectWithRepositoryIdentity`.
- **Clone start payload.** Trefoil sends only `remoteUrl` and `destinationPath` (plus ids, title, `createdAt`), never
  `provider` or `repository`, so the server clones exactly the URL shown.
- **Settings before config.** A `settingsUpdated` event that arrives before the server config is kept and merged when
  the config lands; it is never dropped.
- **Clone status.** Until `subscribeProjectClones` has answered on the current connection, Start on the new-thread
  sheet holds, so a thread never starts in a project whose clone may still be running.

## Upstream file paths at the pin

Contracts and RPC definitions:

- `packages/contracts/src/rpc.ts`
- `packages/contracts/src/project.ts`
- `packages/contracts/src/projectClone.ts`
- `packages/contracts/src/sourceControl.ts`
- `packages/contracts/src/filesystem.ts`
- `packages/contracts/src/orchestrationDispatch.ts`
- `packages/contracts/src/server.ts`
- `packages/contracts/src/settings.ts`
- `packages/contracts/src/environment.ts`

Client logic:

- `packages/client-runtime/src/operations/projects.ts`
- `apps/mobile/src/features/projects/AddProjectScreen.tsx`
- `apps/mobile/src/features/projects/AddProjectScreen.logic.ts`
- `apps/mobile/src/features/projects/suggestAppAccess.ts`
- `apps/mobile/src/features/threads/ProjectCloneBanner.tsx`
- `apps/mobile/src/state/sourceControl.ts`
- `apps/mobile/src/state/projectClones.ts`

Server:

- `apps/server/src/sourceControl/SourceControlRepositoryService.ts`
- `apps/server/src/project/ProjectCloneTracker.ts`

Provider definitions:

- `packages/source-control-github/src/shared/definition.ts`
- `packages/source-control-gitlab/src/shared/definition.ts`
- `packages/source-control-definitions/src/registry.ts`

## Not in v1

- Publishing a new project to GitHub or GitLab (`sourceControl.publishRepository`). Follow-up.
- Device-flow sign-in to GitHub or GitLab from the phone. Instead, show the readiness hint: run `gh auth login` or
  `glab auth login` on the host.
- Repository search. Upstream has no RPC for it. Use a typed `owner/repo` or `group/project`, plus lookup.
- Providers beyond GitHub and GitLab are shown only when the server reports and offers them, and rendered generically.
