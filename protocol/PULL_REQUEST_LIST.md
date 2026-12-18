# Pull request list, links, artifacts and merge queue

Pinned from T3 Code `53262fd9d93` (MIT; `packages/contracts/src/pullRequest.ts`, `rpc.ts`). Wire code:
`android/core/session/.../T3ClientPullRequests.kt`; fixtures `protocol/fixtures/pull-request-list.json` and
`pull-request-artifacts.json`. All calls are **reads**: they run only while the session is live, are never retried, and a failure
is scoped to the request (it never changes the connection state). The environment must report `pullRequestsSupported`.
PR titles, bodies and artifact text are repository content and are never logged.

## `pullRequests.list`

Input (`PullRequestListInput`): `state` (`open|closed|merged|all`, required); optional `involvement` (`all|reviewing|authored`),
`filters`, `projectId`, `projectIds` (max 100), `host`, `limit` (1..500), `cursors` (record of strings <= 4096), `query` (<= 200).
Trefoil sends `state`, `involvement`, `limit`, `projectId` when one project is picked, `cursors` when continuing, and the trimmed
`query` when searching.

Result (`PullRequestListResult`): `viewers`, `providers[]` (`host`, `kind`, `searchesOnHost`, `actions?`, `projectCount`,
`projectIds?`, `configured`, `detail`), `entries[]`, `errors[]` (`projectId`, `projectTitle`, `message`, `reason?`), `truncated`,
`nextCursors`. Trefoil reads: entries (identity: `projectId`, `host`, `repository`, `number`; display: `title`, `url`, `author`,
`headBranch`, `baseBranch`, `state`, `isDraft`, `mergeability`, `createdAt`, `updatedAt`, `viewerReviewRequested`, `labels[].name`,
`reviewDecision?`, `checksState?`), `providers[].host/projectIds/configured/detail`, `errors[]`, `truncated`, `nextCursors`.
Unknown fields are ignored; an entry without identity, a positive number, a title or a known `state` is skipped.

- **Paging**: send the previous `nextCursors` back untouched; an empty `nextCursors` is the last page. Rows from later pages are
  appended and the whole list is re-sorted (newest `updatedAt` first, then host, repository, number descending).
- **Per-project errors** are shown beside the rows; the other projects still list. A request-level failure keeps the rows already
  shown.
- **Search**: `query` is sent as typed (trimmed, 200 characters). A pasted pull request link is never sent as a search: it is
  opened (below).

## Opening a pasted link

`parsePullRequestUrl` (core/model) reads GitHub `/o/r/pull/N`, GitLab `/g/.../r/-/merge_requests/N`, Bitbucket
`/w/r/pull-requests/N` and Forgejo `/o/r/pulls/N` links (http/https, optional tab suffix, query and fragment) into
`{host, repository, number}`; the host keeps a non-default port. Azure DevOps links and bare `#N` are not recognised (upstream
resolves those against each project's repository identity, which Trefoil's project model does not carry), and fall through
to a normal search.

The link has no project, so `resolvePullRequestLink` sends `pullRequests.list {state: open, limit: 1}` and takes the first
`providers[].projectIds` entry whose `host` matches (case-insensitive, with or without a port), else the project of any listed entry
on that host. That project lends its credentials (upstream `lendHostProject`). The panel then reads `pullRequests.detail
{projectId, host, repository, number}`; a repository the host cannot read shows the usual "Pull request not found". No match
means no project on the server uses the host.

## `pullRequests.artifacts`

Input: the `PullRequestRef` fields (`projectId`, `host?`, `repository`, `number`) plus `page` (>= 1), `headSha?`, and `html?:
{number, updatedAt}`. Needs the read scope. Shown only when `detail.capabilities.artifacts` is true; a host that does not support
them rejects with `PullRequestOperationError`.

Result: `{items: [{number, name, author|null, commitSha|null, markdown|null, htmlUpdatedAt?}], hasNextPage, html?}`.

- An item with `markdown` expands to its rendered markdown; an item with `htmlUpdatedAt` expands to its HTML **source** (read with
  `html: {number, updatedAt}`, which returns `items: []` and the `html` string for the matching revision, absent when the revision
  changed); any other item opens `<pull request url>/<number>` in the browser.
- Trefoil never renders HTML artifacts in a WebView: source only, no script execution.

## Merge queue

`PullRequestSummary.mergeQueue` and `PullRequestDetail.mergeQueue`: `{state: queued|awaiting-checks|mergeable|unmergeable|locked,
position >= 0}`; a queued pull request also counts as auto-merge. Trefoil reads `detail.mergeQueue` and shows
`Queued (#<position>, <label>)` with labels `locked`, `ready to merge`, `waiting` (queued), `cannot merge` (unmergeable),
`awaiting checks`. An unknown `state` reads as not queued. Trefoil does not send `pullRequests.removeFromMergeQueue`
(`mergeQueueRemoval` is not read): removing from the queue is a write that is not part of this scope.
