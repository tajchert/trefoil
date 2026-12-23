# Secret and feedback requests

Upstream: T3 Code `9b7e660fe` (MIT, see `licenses/T3-Code-MIT.txt`). Sources:
`packages/contracts/src/{orchestrationV2,secretRequest,agentFeedback}.ts`,
`packages/client-runtime/src/{secretRequest,feedbackRequest}.ts`,
`apps/mobile/src/features/threads/{SecretRequestCard,FeedbackRequestCard}.tsx`.

## Items

Both are turn items, so they arrive in snapshots, history pages and `turn-item.updated` like any other.

- `secret_request`: `label`, `reason`, `url?`, `placeholder?`, `delivery?` (`file`: the agent's commands can read the value for
  24 hours), `fields?` (`{name, label, placeholder?, secret?, optional?}`; `secret` defaults to true) and `secretStatus`
  (`pending`, `saved`, `declined`, `cancelled`). The value never comes back.
- `feedback_request`: `preview` (`kind`, `subject`, `expected`, `actual`, `workaround`, `trace?`), `conversationTrace?` and
  `feedbackStatus` (`pending`, `sent`, `declined`, `cancelled`).

An unknown status, a `delivery` other than `file`, or a secret field that cannot be read, stays a plain activity row. An item inherited by a fork can only be
answered in the thread that asked. A pending secret is also the shell's `pendingRuntimeRequest`
(`user_input`, `userOnly: true`); pending feedback is not.

## Answers

| RPC | Payload | Typed failure |
| --- | --- | --- |
| `secrets.answerRequest` | `{threadId, turnItemId, answer}`; `answer` is `{type:"save", secret}`, `{type:"save", values:{name: value}}` or `{type:"decline"}` | `SecretRequestError {reason, provider?}` |
| `agentFeedback.answerRequest` | `{threadId, turnItemId, answer: "send" \| "decline", includeConversation}` | `AgentFeedbackRequestError {reason}` |

Both need `orchestration:operate` and can also fail with `EnvironmentAuthorizationError {message}`. The request errors carry only
a `reason`, so the client holds T3's sentence for each one.

## Questions that close unanswered

A `runtimeRequests` record whose `status` is not `pending` and that has no `answers` closed without an answer (T3 `5520837a1e`,
`unansweredRequestIds`). The answers typed for it move behind the thread's message draft, once. A request that is only missing
from the projection says nothing.

## Pasted keys

Sources: `packages/client-runtime/src/secretRequest.ts` (`detectPastedSecret` and below) and
`apps/mobile/src/features/threads/useSecurePastedKeys.ts` (T3 #60929).

`secrets.storePasted` `{threadId, value}` returns `{file}`: the path of a private file on the server that the agent's commands
can read for 24 hours. Same permission and typed failures as `secrets.answerRequest`. Offered only when the server config has
`pastedSecretFiles: true`; without it a paste stays text. The message then carries, in place of the key:

``NAME (saved in `<file>`; read it inside commands and never print it)``

`NAME` is the pasted `NAME=` or a name for the key's shape, with `_2`, `_3`... for repeats. Clients show a sent reference as
`NAME` alone. Every call writes a new file, so a repeat after an unknown outcome is harmless, but only the user starts one.
The `reference` payload (a secret provider's reference in place of `value`) is not implemented.

## Rules

- Values are trimmed before sending (the server refuses edge whitespace); an empty optional field is left out, and at least one
  value is needed.
- An answer goes only to the machine and thread its card was drawn for, and only while that thread is open and fresh: rows from
  the cache take no answer.
- An answer is sent once and never replayed. The typed failures above are refusals; a defect, an unknown failure tag, a lost
  connection or a timeout is an unknown outcome, and the item's status settles it.
- Typed values never reach logs, saved state, drafts, the disk cache, exception messages or `toString`.
- `includeConversation` sends `conversationTrace` in place of `preview.trace`, and the card shows whichever would go. A report
  with keys or entries this client does not know cannot be sent from it.
- The secret provider answer (`reference`) is not implemented.
