# Thread groups

Upstream: T3 Code `53262fd9d93` (MIT, see `licenses/T3-Code-MIT.txt`). Sources:
`packages/contracts/src/orchestrationV2.ts` (`ThreadGroup`, `thread.group.set`),
`apps/server/src/orchestration-v2/Orchestrator.ts`, `packages/client-runtime/src/state/threadGroups.ts`,
`apps/mobile/src/features/threads/threadGroupActions.ts`.

## Model

A group exists only as membership: each thread carries `group` (or `null`). There is no group list and
no group entity on the server.

```ts
ThreadGroup = {
  id: string;                // /^[a-zA-Z0-9_-]+$/, at most 64
  name: string;              // trimmed, 1..80, no control characters
  icon?: ProjectIconOverride // kept as received; Trefoil never edits it
}
```

## Capability

Offered only when the server reports `threadGroups` and the `threadGroupsEnabled` setting is on. The
server rejects the command when the setting is off.

## Command

`orchestration.dispatchCommand`, one command per thread:

```json
{"type":"thread.group.set","commandId":"…","threadId":"…","group":{"id":"…","name":"…"},"expectedGroup":null}
```

- `group: null` removes the thread from its group.
- `expectedGroup` is the group the client saw. The server compares id and name only and rejects a
  mismatch ("The thread group changed. Review its membership and try again.").
- Sending a group without `icon` drops the thread's icon, so renames send each member's own icon back.

## Operations

| Operation | Commands |
| --- | --- |
| Create | set a new id and name on the chosen threads |
| Add to group | a typed name that matches a listed group (ignoring case) joins it |
| Rename | set the new name on every unarchived member, same id |
| Ungroup | set `null` on every unarchived member |
| Remove from group | set `null` on the chosen threads |

Rename and Ungroup reach only the members Trefoil has loaded: older settled threads that are not loaded
keep the old name or stay grouped, and both dialogs say so.

A group is listed while at least one unarchived member is not settled. Upstream has no command that
reorders groups, so Trefoil offers none. Writes are sent once per thread and never replayed; see
`ThreadWrites.kt`.
