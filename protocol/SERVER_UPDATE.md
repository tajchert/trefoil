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
