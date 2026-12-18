# Thread payload opt-ins

Pinned to T3 Code `53262fd9d93`. Sources: `packages/contracts/src/orchestrationV2.ts` (`OrchestrationV2SubscribeThreadInput`,
`OrchestrationV2ThreadBoundedSnapshot`, `OrchestrationV2ThreadHistoryPage`), `packages/contracts/src/orchestrationV2IdTable.ts`,
`packages/contracts/src/environmentHttp.ts` (bounded and history queries), `packages/shared/src/orchestrationV2DedupedBodies.ts`,
`packages/shared/src/orchestrationV2BoundedSnapshot.ts`, `packages/client-runtime/src/state/threadHistoryMerge.ts`, and
`apps/server/src/orchestration-v2/http.ts` / `WireProjection.ts`. Adapted code (`ThreadWire.kt`, `ThreadPayload.kt`,
`ThreadEventApply.kt`) keeps the T3 MIT attribution.

Every opt-in is sent unconditionally. Older servers drop unknown keys (Effect Schema ignores excess properties and query
parameters) and answer the full shape, which carries none of the markers below, so the decoder passes it through unchanged.

## What Trefoil sends

| Where | Sent |
| --- | --- |
| `orchestration.subscribeThread` | `acceptBoundedSnapshot`, `acceptTextDeltas`, `acceptCompactIds`, `acceptCompactTurnItems`, `acceptDedupedBodies`, `acceptPrunedOffWindowMessages` (all `true`) |
| `GET /api/orchestration/threads/{id}/bounded` | `compactTurnItems=1&dedupeBodies=1&compactIds=1&pruneOffWindowMessages=1`, plus `If-None-Match` when a window is cached |
| `GET /api/orchestration/threads/{id}/history` | `cursor`, `dedupeBodies=1&compactIds=1` |

Not sent: `acceptCompactItemBodies`/`compactItemBodies` (settled reasoning, subagent and checkpoint-item bodies become previews
that need `getTurnItem` detail reads Trefoil does not have for them), `acceptDeferredWork`/`deferWork` and
`acceptDeferredTurns`/`deferTurns` (work folded into `deferredWork {cursor, itemCount, lastOrdinal, deferredTurn?}` needs
`view=work` history pages merged into the turn plus an expand row; `deferTurns` also folds completed assistant replies), and
`acceptHistoryGap`/`historyGap` (opening at the last user message needs a gap row and detached page placement).

## Decoding (`ThreadWire`, `:core:protocol`)

Order for a `/bounded` body or a `snapshot` stream item (T3 `boundedSnapshotProjection`): id table, then local visible turn
items, then bodies.

1. **Id table** (`compactIds`, `acceptCompactIds`): the body has `ids: (string|number)[]`; the records sit under `projection`
   (snapshots) or at the top level (history pages). For each record (an array element or object value of the container, and
   recursively each record's `item`), a number under `id` or a key ending in `Id` becomes `ids[n]`, and numeric entries of
   arrays under keys ending in `Ids` are replaced. Nothing else is touched. An index outside the table or a fractional index
   fails the read (bounded: refresh error; stream: falls back to the refetch). `ids` is removed.
2. **Compact turn items** (`compactTurnItems`, `acceptCompactTurnItems`): with `turnItemsOmitLocalVisible: true`, `turnItems`
   leaves out the items of local visible rows (`visibility == "local"` or `sourceThreadId == thread.id`), which lead it; the
   client prepends those rows' `item`s in row order. The marker is removed.
3. **Deduped bodies** (`dedupeBodies`, `acceptDedupedBodies`): a turn item body equal to its record is blanked and marked.
   `user_message`/`assistant_message` `text: ""` + `textOmitted: true` is restored from the message record (`messageId`);
   `checkpoint` `files: []` + `filesOmitted: true` from the checkpoint record (`checkpointId`), keeping `filesOmitted` and
   `filesTotal` when the record's files are fewer than `filesTotal.count` (capped at 200 on the wire), and leaving the item as
   is when the record's files are empty but `filesTotal.count > 0`; `subagent` `prompt: ""` + `promptOmitted` / `result: null`
   + `resultOmitted` from the subagent record (`subagentId`). Snapshots restore all `turnItems` and the local visible rows'
   items from `projection.messages`, `checkpoints` and `subagents`; history pages restore their rows from the page's own
   `messages` and `subagents` (no checkpoints). A body without a matching record stays marked.

Live events (`ThreadEventApply`): with `acceptDedupedBodies` the server also blanks a `turn-item.updated` body and a repeated
`subagent.updated` prompt/result the client already received (from the snapshot, `message.updated`, `checkpoint.captured`,
`subagent.updated` or text deltas). The client restores them from the projection's latest records (T3 `latestBodies`) before
applying. A body that stays blank (a message item with `textOmitted`, a checkpoint item with `filesOmitted` and no files, a
subagent with a blank marked prompt or result) is not applied: the event falls back to the bounded refetch.

**Pruned off-window messages** (`pruneOffWindowMessages`, `acceptPrunedOffWindowMessages`, effective only with the bounded
snapshot): `projection.messages` omits completed assistant messages whose items are outside the window. The client already
falls back to item text when a message record is missing; user messages (used by runs and the queue) are not pruned.

## Bounded ETag

A `/bounded` 200 carries `etag: W/"tbs-<first 32 hex of sha256(response JSON)>"` and `cache-control: private, no-cache`. A
request whose `If-None-Match` matches gets `304` with an empty body. The tag hashes the whole response (sequence included), so
a match means the same window. Trefoil keeps the last 4 decoded windows with their tags in memory (`BoundedEtagCache`, keyed
by environment id and thread id; never persisted) and returns the cached window on a 304. A 304 for a window the client no
longer holds drops the entry and reads again without `If-None-Match`. A 200 without an `etag` (older servers) drops the entry.

## History page fields

`hasEarlierUserMessage: true` (optional) says the page lacks a human user turn and an earlier one exists before `nextCursor`;
`detached: true` says the page does not join the request's cursor (history-gap reads only); `messages` (optional) holds the
records of the page's message items. See [Thread history](SPEC.md#thread-history) for the paging rule.

## Fixtures

`protocol/fixtures/thread-payload-compact.json` holds a synthetic snapshot and history page in full and compact form;
`protocol/fixtures/bounded-snapshot-compact.json` is `bounded-snapshot.json` in compact form. Both were produced by
mirroring the server encoders; `ThreadWireTest` and `ThreadHistorySessionTest` check that decoding them yields the full form.
