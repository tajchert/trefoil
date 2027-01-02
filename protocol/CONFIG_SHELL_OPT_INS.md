# Config stream, PR refresh and shell resume opt-ins

Pinned to T3 Code `53262fd9d93` (scoped PR refreshes since `eb1265b8e58`; sparse settings defaults and digest at `afed833cbc8`). Sources: `packages/contracts/src/server.ts`
(`ServerConfigStreamEvent`, `CompactServerConfig`, `expandCompactServerConfig`, `expandProviderModelCapabilities`,
`applyServerProviderCheckStamps`), `packages/contracts/src/settings.ts` (`hydrateSparseEncodedServerSettings`,
`stripDefaultEncodedServerSettings`, `applyServerSettingsWirePatch`, `SERVER_SETTINGS_DEFAULTS_DIGEST`,
`canonicalJsonDigest`), `packages/contracts/src/pullRequests.ts` and `packages/client-runtime/src/state/pullRequests.ts`
(`PullRequestRefreshEvent`, `pullRequestRefreshMatchesRef`), `packages/contracts/src/orchestrationV2.ts`
(`OrchestrationV2SubscribeShellInput`, `OrchestrationV2ShellHttpSnapshot`), `apps/server/src/orchestration-v2/http.ts` and
`packages/client-runtime/src/state/environmentShells.ts`. Adapted code (`ServerConfigOptIns.kt`, `SparseServerSettings.kt`,
`ServerSettingsDefaults.kt`, `PullRequestRefreshSignal.kt`, `ShellHttpSnapshot.kt`) keeps the T3 MIT attribution
([T3-LICENSE.txt](T3-LICENSE.txt)).

Every opt-in is sent unconditionally. Older servers drop unknown keys and send the full shapes described in
[SPEC.md](SPEC.md), which `ConfigStreamNormalizer` and the decoders pass through unchanged.

## What Trefoil sends

| Where | Sent |
| --- | --- |
| `subscribeServerConfig` | adds `modelCapabilityProfiles`, `sparseSettings`, `checkStampDeltas`, `discoveryDeltas` (all `true`) and `settingsDefaultsDigest: "282d7a8c54dbe5a0"` |
| `pullRequests.subscribeRefreshes` | `{scoped: true}` |
| `orchestration.subscribeShell` resuming held rows (`afterSequence` set) | `httpSnapshotFallback: true`, and the cursor's `eventLogId` when it has one |
| `orchestration.subscribeShell` after an HTTP snapshot | `afterSequence = snapshotSequence`, `knownProjectIdentities` and `eventLogId` from that snapshot, no fallback |
| `GET /api/orchestration/shell` | `compactShell=1&compactIds=1`, plus `omitIdleSubagents=1&omitOlderSettled=1` for a slim shell; header `x-t3-orchestration-protocol: 2` |

## Config stream

`ConfigStreamNormalizer` (one per subscription) turns each new event into the legacy event a server without the opt-ins
would have sent, before the existing config handling sees it, and tracks the stream's config and providers to do so:

- `compactSnapshot {config}` becomes `snapshot {config}`. `sparseSettings` hydrates to full settings; `settings` is used when
  present instead. `modelCapabilityProfiles` puts each model's `optionDescriptors` back (also in `workspaceSnapshots[].models`),
  replacing `capabilities.optionProfileId`; an unknown id is dropped. `keybindingsOverridesOnly` is removed (keybindings are
  never read).
- `providerStatuses` and `providerStatusDeltas` with a `modelCapabilityProfiles` payload field expand the same way.
- `settingsPatched {set, reset?}` becomes `settingsUpdated {settings}`: the held full settings are stripped to sparse, the
  `reset` keys removed, `set` keys replaced whole, then hydrated again.
- `checkStampsUpdated {providers[{instanceId, checkedAt?, usageLimitsCheckedAt?, versionAdvisoryCheckedAt?}]}` becomes
  the client-only event `trefoil.providerCheckStamps` carrying just the restamped providers (nested stamps only where the
  provider has that object). The client swaps them in by `instanceId` and re-reads only their usage limits; the model
  catalog is not rebuilt or compared, since stamps never change it. No event when nothing moved. `usageLimitSources` stamps are ignored (Trefoil does not read usage-limit sources from this stream).
- `discoveryUpdated {availableEditors?, shellRevealInFileManager?, shellRevealInFileManagerKind?, remoteOpenTargets?,
  directEndpoints?}` becomes a `snapshot` of the held config with those fields replaced. A payload with `availableEditors`
  also replaces both reveal fields (absent ones are removed).
- A delta before any snapshot is dropped. Other events pass through.
- A first `compactSnapshot` that cannot be expanded (no settings in either form) ends the wait for the stream's first
  config at once, and the first config is read with `server.getConfig`, as for a server without the stream.

### Sparse settings

The server sends `sparseSettings` only when the request's `settingsDefaultsDigest` equals its own, so the pinned defaults
always match the server that uses them. Any other server sends full `settings`.

- Hydrate: the encoded defaults, with each sparse key on top. The nested keys `agentFeedback`, `cloudSpeechCredentials`,
  `observability`, `sourceControlWritingStyle` and `storageCleanup` merge per sub-key. Then each legacy map
  (`projectAgentBrowserAccessOverrides`, `projectAutoPullOverrides`, `projectScriptOverrides`) absent from the sparse value
  is derived from `projectSettingsOverrides[projectId].{enableAgentBrowserAccess, defaultAutoPull, defaultProjectScripts}`
  when non-empty.
- Strip, the inverse, drops values equal to their default (nested keys per sub-key) and legacy maps equal to their
  derivation.
- Digest: FNV-1a 64 over canonical JSON (sorted keys) of `{defaults, nested: sorted nested keys, legacy: legacy keys}`, fed
  each UTF-16 unit low byte then high byte, as 16 hex digits.

`protocol/fixtures/server-settings-sparse.json` holds `{full, sparse, patch, nextFull}` produced by upstream's own
functions; `ServerConfigOptInsTest` checks hydrate, strip and patch against it.

**When the pin moves**, regenerate the defaults: in a scratch copy of upstream with its dependencies installed, encode
`DEFAULT_SERVER_SETTINGS` with `Schema.encodeSync(Schema.toCodecJson(ServerSettings))`. Then replace
`ENCODED_DEFAULT_SERVER_SETTINGS_JSON` in `ServerSettingsDefaults.kt`, set `SERVER_SETTINGS_DEFAULTS_DIGEST` to upstream's
`SERVER_SETTINGS_DEFAULTS_DIGEST`, and update the nested and legacy key lists. `pinnedDefaultsHashToTheUpstreamDigest`
fails until the three agree. Regenerate the fixture's `full` and `nextFull` from its `sparse` and `patch` with upstream's
`decodeSparseServerSettings` and `applyServerSettingsWirePatch` too, then run the whole `:core:session:test`.

## Scoped PR refreshes

A refresh value is `Union(NonNegativeInt, {revision, streamId?, scope?, reason?})`. The scope is
`{projectId?, projectIds?, repositories?[{host, repository}], reference?}`, where `reference` is a `PullRequestRef`.
Anything else is ignored. A watched PR refetches when the signal matches it (`pullRequestRefreshMatchesRef` with no
resolved serving project; repositories compare case-insensitively, a missing host matches any host, and SSH alias hosts
compare as their web host like upstream `canonicalRepositoryKey`: `altssh.gitlab.com` as `gitlab.com`,
`ssh.bitbucket.org` and `altssh.bitbucket.org` as `bitbucket.org`). It also refetches
when the stream may have skipped signals: the first signal past revision 1, a new `streamId`, a revision that does not
follow the last one, or a reset. Then every watched PR refetches. A signal equal to the last one (a reconnect replay) is
ignored. The last signal is kept across stream restarts (unwatched then watched again, a reconnect) and cleared when the
environment is forgotten, so a resubscribe's replay refetches nothing. Bare integers have no scope, so on older servers every watched PR refetches, as before.

## Shell resume alongside the config

A resume is sent together with `subscribeServerConfig` when the route's descriptor identifies the event log (environment,
`serverVersion`, `databaseMigration`, slim capabilities). Its items are acknowledged but held until the config confirms that
origin; a different origin drops them and loads a full snapshot. Writes stay off until then. A descriptor that lacks those
fields keeps the order config, then shell. The descriptor, session and ticket requests use HTTP/1.1, so the WebSocket reuses
their connection. `ConnectRoundTripTest` counts the round trips.

## Shell resume over HTTP

A resume that asks for `httpSnapshotFallback` may be answered with one `{kind: "snapshot-required"}` instead of a socket
snapshot. Trefoil then ends that stream (Interrupt), disables writes, forgets the resume cursor and reads
`GET /api/orchestration/shell` on the active route. The route base passes the shared URL policy again: HTTPS or loopback,
or a literal RFC1918 IP over HTTP only with saved consent. The read is authenticated like every environment read
(DPoP or bearer).

The body is the shell snapshot at top level plus `compactShell`, `ids` and `projectIdentities`. It is rebuilt as the
socket's `snapshot` item and decoded by `ShellWire`. A new stream subscribes from its `snapshotSequence` with
`knownProjectIdentities` and no fallback, so a second `snapshot-required` loads a socket snapshot instead of looping.
The snapshot applies before any frame of the new stream.

The read has its own timeout, 15 s or the request timeout if shorter, and a 16 MiB body cap. A larger body is refused
before it is buffered.

`eventLogId` names the event log a cursor was read from (a database restored from a backup reuses sequences). It comes with
the snapshot, is replaced by the one on `synchronized` when present, is cached with the cursor and is sent only next to
`afterSequence`. Older servers omit it.

Any failure loads the socket snapshot with `afterSequence = null`: a refused URL, a failed or timed-out read, an oversized
body, `{resumable: true}`, a body without `snapshotSequence`, or a malformed `ids` table. After one failure the rest of
that connection resumes without `httpSnapshotFallback` (a proxy that passes `/ws` but holds `/api` costs one timeout per
connection, not one per resume). A new connection asks again.

A reconnect or environment switch cancels the read. A pull-to-refresh during the read does not wait for it: it cancels the
read and asks the socket for a full snapshot at once. A silent resync joins the pending read. A late answer is dropped. Nothing is replayed: the route is a read. Fixture: `protocol/fixtures/shell-http-snapshot.json`.

## Bytes

Measured by `ConfigOptInPayloadTest` (see [perf-measurement.md](../docs/reference/perf-measurement.md)) on 4 providers ×
12 models and the fixture's non-default settings. The config snapshot drops from 48,054 B to 8,833 B. A stamp-only
provider check drops from 43,899 B to 335 B, a discovery update from 48,102 B to 178 B, and a one-key settings change from
3,908 B to 86 B.
