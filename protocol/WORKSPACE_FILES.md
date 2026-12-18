# Workspace files browser

Pinned to upstream T3 Code `53262fd9d93` (MIT, Copyright (c) 2026 T3 Tools Inc.; see `licenses/T3-Code-MIT.txt`).
Sources: `packages/contracts/src/project.ts`, `packages/contracts/src/rpc.ts` (`WS_METHODS`), and the mobile Files browser in
`apps/mobile-nitro/src/features/files/` (`FilesScreen.tsx`, `FileScreen.tsx`, `fileTree.logic.ts`, `threadWorkspace.ts`).
Related: `FILES.md` (signed downloads) and `HTML_RENDER.md`.

Trefoil only reads. It never calls `projects.writeFile`, `projects.makeDirectory` or any other mutating project method, and never
uses a shell or SSH to look at files. Failures are scoped to the request: they never fail the session, and nothing is replayed.

## Workspace root

`cwd` is the selected thread's `worktreePath`, else its project's `workspaceRoot` (upstream `threadWorkspace.ts`). A thread with
neither has no files to browse. Paths in every reply are relative to `cwd` and use `/`.

## RPCs

| Tag | Input | Success |
|---|---|---|
| `projects.listEntries` | `{cwd, directoryPath?}`; `""` lists the root, otherwise a workspace-relative directory | `{entries:[{path, kind:"file"\|"directory", ignored?}], truncated}` direct children only |
| `projects.searchEntries` | `{cwd, query (<=256), limit (<=200), kind?, imageOnly?}` | `{entries, truncated}` |
| `projects.readFile` | `{cwd, relativePath (<=4096), allowMissing?}` | `{relativePath, contents, byteLength, truncated, exists?, readOnly?}` |

Trefoil sends `directoryPath` always (`""` for the root), a query cut to 256 characters, a limit clamped to 1..200, and never
`allowMissing`. A row without a usable `path` or with a `kind` this client does not know is skipped (additive upstream kinds);
absent `truncated` is false; `contents` is required; `exists:false` is a missing file.

`projects.readFile` returns at most the first part of a large file: `truncated:true` means `contents` is a prefix (the preview says
so), and `byteLength` is the whole file's size.

## Errors

A typed `Fail` carries `_tag` plus a `failure` literal; the server `message` names host paths and is never shown or logged.

| Failure | Shown as |
|---|---|
| `workspace_path_outside_root`, `resolved_path_outside_root` | outside the workspace |
| `path_not_file` | not a file |
| `binary_file` | "This file contains binary data and cannot be shown as text." |
| `workspace_root_not_found`, `workspace_root_not_directory` | the workspace folder is missing on this machine |
| `operation_failed`, any other typed failure | could not read |
| `EnvironmentAuthorizationError` | "This machine does not allow browsing its files." (`NotAllowed`; no Retry, retrying cannot help) |

Not connected, or the connection changed before the request left: offline, nothing sent. Sent but unanswered (timeout, drop): a
read is safe to repeat, so the screen offers Retry.

A connection drop turns every read still waiting (folder, search, file) into the Offline state at once, instead of leaving a
spinner; the folders, search or file that failed only because of the drop are read again when the connection returns. At most 4
folders are read at once (a refresh of many open folders stays under the rpc pending limit), and a refresh drops the listings of
collapsed folders and forgets open folders the parent no longer lists.

Paths from the server are workspace-relative: a row that is absolute (`/x`, `\x`) or has a `..` segment is skipped rather than trimmed
into the workspace, and such a path is never sent in a request.

## Previews

| Kind | Source |
|---|---|
| Text and source | `projects.readFile`, monospace with line numbers and sideways scrolling in a lazy list; a line over 4,000 characters continues on unnumbered rows; no syntax colouring (the app has none yet) |
| Markdown | `projects.readFile`, rendered like assistant prose; a Source toggle shows the markup. Above 200,000 characters it is shown as source only, with a notice |
| HTML | `projects.readFile` contents in the existing `html_render` WebView, no network subresources (upstream loads a signed asset URL, see commit `eea23ed79f6`); a Source toggle shows the markup; if the renderer fails the page falls back to source |
| Images (png, jpg, gif, webp, heic) | `assets.createUrl` `workspace-file` (`threadId`, absolute path up to 4096; upstream `workspaceFileAssetUrl.ts` uses this kind for workspace files), downloaded into memory by the existing signed-file path (`FILES.md`). The cache belongs to one open browser and a refresh makes the file load again |
| Anything else (SVG, archives, audio, video, PDF) | no inline preview; the file can still be added to the draft |

## Add to draft

Adds the upstream composer's mention text for a workspace-relative path to the open thread's draft, always quoted: `@"path"`
(`\` escapes `"` and `\`), per `composerInlineTokens.ts` `MENTION_TOKEN_REGEX`. The unquoted form is not used: upstream skips
scoped-package-looking tokens (`SCOPED_PACKAGE_REFERENCE_REGEX`, which `@src/main/foo.kt` resembles) and strips trailing `.,!?;:)`.
Copy puts at most 150,000 characters on the clipboard; a larger file shows "Too large to copy". Upstream mobile
attaches a structured `mention` context record; this client writes the plain mention text, which the server and other T3 clients read
the same way. The text goes only into the thread's own draft and only once, never sends anything, and is disabled while the
connection is down.

## Tests

`protocol/fixtures/workspace-list-entries.json`, `workspace-read-file.json` and `workspace-read-file-truncated.json` back
`WorkspaceFilesWireTest` (`:core:session:test`); tree order, file kinds and mention text are in `WorkspaceFilesTest`
(`:core:model:test`). The app side (directory loading, per-directory failures, stale-selection guard, the mention text and the
workspace root) is in `WorkspaceFilesControllerTest` and `FileMentionInsertTest` (`:app:testDebugUnitTest`); the screens are
`FilesScreenshots.kt`.
