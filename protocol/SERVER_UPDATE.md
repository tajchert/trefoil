# Server self-update

Trefoil can check for a newer T3 Code on the connected machine and ask that server to update itself, like T3 mobile.
All of it is optional and newer than older servers; without the capabilities below nothing is sent. Code:
`core/model/.../ServerUpdate.kt` (versions, manual command), `core/session/.../ServerRelease.kt` (wire parsing, GitHub
lookup) and `T3Client.checkServerRelease`, `updateServer`, `serverLifecycleReady`.

## Facts from the config

`TrefoilClient.serverMaintenance` is read from each config snapshot (`server.getConfig` or the
`subscribeServerConfig` snapshot) and the auth session, and cleared on disconnect, failure and stale routes:

- `environment.serverVersion`; without it there are no facts.
- `environment.capabilities.serverSelfUpdate`: `boot-service` or `respawn` can self-update; `desktop-managed` (and
  `desktopAppUpdate: true`) means the desktop app owns updates; unknown values read as absent.
- `serverSelfUpdateProgress: true` selects the streaming RPC; `npmReleaseLookup: true` lets the server check its registry.
- `serverInstallation {kind: npx|pnpm-dlx|bunx|npm-global|t3-launcher, prefix?, launcher?, baseDir?}` builds the manual
  command shown when self-update is not possible; unknown kinds are ignored.
- `managedPolicy.limits.updates.mode == "off"`: "<organization> manages T3 Code updates." and nothing is checked or sent.
- `environment:maintain` (T3 `sessionGrantsScope`): an explicit `permissions` list decides alone; else `scopes`; else, when
  `auth.serverUpdateScope` is absent (older servers), `orchestration:operate`.

Fixture: `fixtures/server-config-self-update.json`.

## Release check (read-only)

The track is the version's channel (`X.Y.Z-nightly.YYYYMMDD.N`, `-preview.…`, else stable). A release is offered only
when it is an exact version on the same track and newer by semver (T3 `semver.ts`); a migration number rides along.

- With `npmReleaseLookup`: `server.getNpmRelease {spec: "latest"|"nightly"}` → `{version, databaseMigration?}` or
  `null` (preview has no dist-tag and uses GitHub). `ServerNpmReleaseError {reason}` is shown as the registry's reason.
  Fixture: `fixtures/server-npm-release.json`.
- Otherwise GitHub, HTTPS only, no credentials, 20 s, nothing logged: stable reads
  `https://github.com/pingdotgg/t3code/releases/latest` with `Accept: application/json` (`tag_name`); nightly and preview
  read `releases.atom` entry ids `tag:github.com,2008:Repository/<id>/<tag>`; when neither yields the track, the API
  `releases?per_page=100&page=N` is paged (drafts skipped, at most 10 pages). Fixtures: `fixtures/github-release-latest.json`,
  `fixtures/github-releases.atom`.

## Update (a mutation, sent once)

Sent only for the current environment while connected, shell-live and not stale, with `canSelfUpdate`, the maintain
grant, no managed policy, an exact target version, and no switch between stable and nightly. Payload
`{targetVersion, targetDatabaseMigration?}`.

- `server.updateServerWithProgress` streams `{type: "progress", stage: "downloading"|"installing"}` and
  `{type: "complete", result: {targetVersion, method, updateId?}}`. Accepted: a `complete` followed by success or by the
  connection going away; or, after any progress, the connection going away (the service restarting). A success without
  `complete` is a failure. Loss before any progress is an unknown outcome (`UncertainOutcomeException`).
- `server.updateServer` (no progress capability) replies `{targetVersion, method, updateId?}`; an interrupt or lost
  connection after sending is accepted, as the server restarts.
- A typed failure (`ServerSelfUpdateError {reason}`, `EnvironmentAuthorizationError {message}`) is a refusal that keeps
  the session; a request that never left is "not sent". Nothing is resent, also not after reconnect.

Fixture: `fixtures/server-update-progress.json`.

## After the restart

`subscribeServerLifecycle {}` replays the last `ready` event `{at, environment {serverVersion, …},
updateOutcome? {id, fromVersion, targetVersion, status: committed|rolled-back|failed, reason?}}`; the client reads the
first `ready` and interrupts the stream. Its end never fails the session. Fixture: `fixtures/server-lifecycle-ready.json`.

## Agent (provider) updates

Agents such as Codex or Claude are updated by the server, like in T3 Code (`ProviderUpdatesAction`). Code:
`core/model/.../ProviderUpdate.kt`, `core/session/.../ProviderUpdate.kt` and `T3Client.updateProvider`.

- Each `ServerProvider` (config snapshot, `providerStatuses`, `providerStatusDeltas`, `server.refreshProviders`) may carry
  `versionAdvisory {status: unknown|current|behind_latest, currentVersion, latestVersion, updateCommand, canUpdate
  (missing = false), canInstallVersion?, checkedAt, message}` and `updateState {status: idle|queued|running|succeeded|
  failed|unchanged, startedAt, finishedAt, message, output (≤ 10 000 chars)}`. Both are optional; an unknown status or
  shape reads as absent. They become `ProviderInstance.versionAdvisory` / `updateState`. `output` is install output:
  shown on request, never logged. Fixture: `fixtures/server-providers-advisory.json`.
- `server.updateProvider {provider: <driver>, instanceId, targetVersion?}` is authorized by `providers:manage` (T3
  `RpcAuthorization`; legacy sessions without `permissions` get it from `orchestration:operate`), not
  `environment:maintain`. Sent once, for the current environment while connected, shell-live and not stale, for a known
  instance with no update queued or running.
- The server queues the install per installation, mirrors `updateState` (`queued`, `running`, then the result) to every
  enabled instance sharing that installation through the provider status stream, runs it to the end without a timeout,
  and only then replies `{providers}` (the whole list). As in T3 `getProviderUpdateRunOutcome`, the update succeeded only
  when that instance's `updateState.status` is `succeeded`; otherwise its `message` (or "Provider update did not
  finish.") is the failure. The reply is not applied directly: the config stream already carries the same providers.
- `ServerProviderUpdateError {provider, reason}` (e.g. "This provider does not support one-click updates.", "An update
  is already running for this provider.") and `EnvironmentAuthorizationError {message}` are refusals that keep the
  session. A request that never left is "not sent"; a sent request without a reply (timeout, lost socket) has an unknown
  outcome and is never resent, also not after reconnect: the provider's `updateState` shows how it ended. The client stops
  waiting without an Interrupt (it would only stop the wait; the install keeps running).
- T3 candidates (`ProviderUpdateLaunchNotification.logic.ts`): an enabled provider whose advisory is `behind_latest` with a
  `latestVersion` (and whose `compatibilityAdvisory.latestVersionStatus` is not `broken`/`unsupported`), one per driver
  (the default instance `instanceId == driver` wins, else the latest `checkedAt`). One-click only when it has no active
  update, `canUpdate` is true and every candidate of that driver is `canUpdate` with one shared `updateCommand`;
  otherwise the `updateCommand` is shown to run by hand. "Update all" sends one request per one-click candidate at once
  (`Promise.all`); the server serializes installs that share a lock.

Fixture: `fixtures/server-provider-update.json`.
