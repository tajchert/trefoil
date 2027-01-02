# Android implementation status

Trefoil is an early native Android client, package `com.tajchert.trefoil`.

Implemented in 0.2.0 (0.1.0 predates SSH): verified SSH password/private-key login, existing-server discovery and automatic pairing over a persistent loopback tunnel, encrypted SSH profiles and host pins, optional saved login credentials; direct HTTPS pairing, encrypted saved access tokens and environment
selection, T3 project/thread browsing, full native message projections, updates
via conflated authoritative refresh, text send/queue, interrupt current run,
basic supported live approvals/user questions, server model selection for new
threads, explicit reconnect, foreground session lifecycle and safe uncertain
mutation behavior. Phone and wide layouts use Compose Material 3.

Verification includes JVM protocol/session tests with MockWebServer, Android
credential-envelope and profile persistence tests, Android lint/debug assembly, emulator launch/pairing
form/error presentation, and an [isolated actual T3 wire/auth check](reference/live-wire-validation.md).
The wire check is independent JavaScript; it does not execute the Kotlin client
against the actual server. Conversation mutation UI has not been exercised
against an actual provider run. No developer threads were modified.

Remaining product work: incremental native event reducers (current full refresh
uses more bandwidth), bounded history pagination, rich Markdown, attachments,
working-tree diffs, terminals, steer, relay sign-in (needs T3's account system), remote push notifications,
access-token renewal and full provider request UX. QR scanning is not supported yet. Unhandled requests
remain visible and direct users to another T3 client. Approval providers without
basic accept/decline options are not handled in this first UI.

Native iOS has not started; protocol fixtures/documentation are platform independent.

SSH scope: existing running production T3 server, protocol V2; no remote installation/service changes. Reconnect recreates the SSH tunnel before using saved T3 tokens. Unsaved logins must be entered again.

SSH validation (2026-11-06): 13 isolated SSH tests cover host trust before auth,
password/encrypted OpenSSH key login, forwarding cleanup and transport loss,
version/protocol/identity checks, shell quoting, pairing without replay, bounded
command timeout and cancellation. One integration test runs the Kotlin T3 client
through real Mina SSH forwarding to fixture OAuth/RPC endpoints.

On the Android 17 emulator, verified fingerprint comparison/acceptance, password
login, automatic pairing, conversation access, unsaved-credential reconnect
prompt, pasted encrypted private-key/passphrase login, picker return preserving
the login form, and forgetting the fixture environment. The test used an ADB
reverse port for emulator-to-host access; no real T3 credentials or threads were
used. Selecting a file in the system picker was not verified; key paste was.

The signed [0.2.0 release](https://github.com/tajchert/trefoil/releases/tag/v0.2.0) uses the original release certificate, supporting in-place upgrades from 0.1.0.

Current source 0.2.1 corrects retained connection forms, public-key-file validation, visible errors/progress, surrounding username whitespace, and private IPv4 LAN HTTP pairing with explicit consent. IPv6 ULA HTTP is not supported; use HTTPS or SSH for IPv6 remote endpoints. Connection setup cancellation/timeout cleanup has regression coverage. The published 0.2.0 predates these corrections.

0.2.1 verification: 42 tests pass (model/policy, protocol/session, SSH, Compose and credential envelope), lintDebug and both APK builds pass. Android emulator checks confirm retained input on connection refusal, visible/revealed validation errors, public-key rejection and the HTTP consent control for app links. HTTP network policy is tested using isolated fixtures and URL guards; no real user pairing token was consumed during testing. Pairing links are short-lived; generate a fresh one when testing a new build.

## T3 Connect routes

Trefoil learns a machine's LAN, Tailscale and T3 Connect tunnel addresses after pairing and tries them in that order. It switches back to a faster route every 60 seconds and when the network changes, only when no send is in progress. Plain-HTTP LAN routes need per-machine consent. The user behaviour is in [T3 Connect routes](T3_CONNECT_TUNNEL.md).

Relay sign-in, remote push notifications and QR scanning are not supported yet. Local agent activity notifications work while connected (see [agent activity notifications](#agent-activity-notifications)). Relay sign-in needs T3's account system. Validation of each route on real networks is still pending; this section describes intended behaviour.

## 0.3.0

Adds T3 mobile-inspired thread shelves, search, status precedence, selection, relative times and collapsed archive/settlement groups. The mixed conversation feed preserves projected inherited/local order and groups consecutive work by run. User prompts use compact right-aligned bubbles; assistant replies use basic Markdown, fenced code and copy controls. Active/failed work stays visible. Draft acknowledgment and disconnected write gates have fixture coverage.

68 tests pass across model, SSH, protocol, session and app. Native Robolectric light/dark renders verify thread and conversation layouts. The signed release uses the original certificate for in-place upgrades and includes the previously unpublished 0.2.1 connection fixes. Full CommonMark, attachments and rich diff rendering remain future work.

0.3.0 release validation: debug/release lint and APK assembly pass. Verified the signing certificate against the original SHA-256 fingerprint, installed the signed APK on a separate Android 17 tablet emulator and confirmed onboarding launches. No live environment was connected.

## 0.3.1

Fixes project-enrichment snapshots being mistaken for authoritative shell resets, which hid all threads except those receiving subsequent updates. All thread shelves now survive enrichment; authoritative empty snapshots still remove stale rows. Collapsing a shelf hides its selected row too.

Retains list search, shelf expansion and scroll state across conversation navigation. Reconnect/foreground refresh keeps the last environment and conversation visible, read-only until synchronization. Recently viewed projections are cached in memory, scoped by environment and thread; forgetting an environment clears its cache. Opened threads are also persisted to disk encrypted (`core/session/ThreadDiskCache.kt`, `app/security/EncryptedThreadDiskStore.kt`): Android Keystore AES-GCM bound to (environment, thread), gzip JSON, in `noBackupFilesDir/thread-cache.v1/`, file names are hashes. LRU of 20 threads and 8 MiB across environments, 4 MiB JSON per thread (a larger thread drops its old copy). Writes are off the main thread and coalesced: after 2 s of quiet (30 s at most during a stream), on leaving the thread, on disconnect and on background; never once per delta. A cold start or offline open paints the persisted window read-only (writes stay disabled) within 400 ms, else it waits for the server; the live snapshot always replaces it. An unknown codec version, a corrupt or undecryptable file is deleted. Only the base window is stored: no paged-in older history and no fetched tool-output bodies. Stray temporary files count toward the budget and are swept on first use; LRU order survives a clock set back across a restart. Forgetting an environment, a new pairing and a credential reset delete its files; a `thread.deleted` event deletes that thread's file, and a complete (non-slim) shell snapshot deletes files of threads it no longer lists. The key is not `setUnlockedDeviceRequired`, matching the token vault, so flushes on background still work while the device locks. Reopening the current thread reuses its subscription.

0.3.1 validation: 76 tests pass, including the 30-thread enrichment reproduction, reconnect freshness/write gating, cache isolation/forgetting and navigation retention. Debug/release lint and APK builds pass. The signed APK upgrades and launches over 0.3.0 on the Android 17 tablet emulator using the original certificate.

## 0.4.0

A deeper source comparison with T3's React Native/Expo Android app adds catalog-based provider marks/account badges/history, run-owned live elapsed timers and exact snooze wake timing. Successful turns fold intermediate commentary/tools while keeping terminal answers, plans/notices/requests and failed or active work visible. Work groups respect run/attempt boundaries. Typed command/file/search/reasoning rows show structured details once; command output and stripped file bodies can be loaded with a read-only RPC. Generation, selection, source-owner and revision guards protect cached content. Unchanged stripped snapshots retain hydrated details; a changed item invalidates them.

See [mobile presentation reference](reference/mobile-presentation.md) for source paths, exact rules and remaining gaps. Remote icon downloads, terminal output streaming, rich diff widgets and full CommonMark remain future work. Thread subagents (unreleased) are listed in an Agents sheet from the thread header chip and overflow menu; stop is available for active app-owned and strongly referenced Claude-native agents while writable. On docked windows (≥ 840 dp) a subagent or side chat opens read-only in a Thread tab of the side panel, with Maximize to open it full screen and reply. Phones and windows that cannot dock keep replace-and-Back-to-parent, now also for side chats. Side chats get a chip row above the composer. `/side <question>` starts one from a main conversation, and the inspector's Add to chat inserts a thread reference into the parent's composer; references render as chips. The inspector is not writable. Linked-environment threads and the `@` thread picker are not implemented. Workflow phase rail, remote-environment child opening, Antigravity native child work, a background-work sheet and workflow stop remain deferred. See [side chats](../protocol/SIDE_CHATS.md).

0.4.0 validation: 109 tests pass, including provider identity/custom accounts, timing null/fallback semantics, work folds, prominent rows, output/file-detail hydration and retained-state regressions. Debug/release lint and builds pass. Light/dark thread, completed-turn and failed-command renders were inspected. Signed upgrade/launch verified on Android 17 with the original release certificate. No real user threads were modified.

## 0.5.0

Adds Screens for existing per-thread browser tabs and attached iOS/Android device sessions, including host identity. Native Compose owns discovery, controls, errors/reconnect and immersive phone fullscreen; pinned trusted T3 mobile viewer scripts decode pixels and map touch/input. Fullscreen retains the viewer; reconnect refreshes catalog/access and read-only clients recover using fresh read readiness independently of write permission.

Credentials remain ephemeral, URL policy applies before the viewer is constructed, and the native document is served only at an exact random local route. Inputs drop when unready/disconnected and are never replayed. Browser ownership is explicit. WebRTC-only hosts, native multitouch, rich file/download dialogs and unsupported HID text paste remain outside this release. See [screen protocol](../protocol/SCREENS.md) and viewer asset provenance.

0.5.0 validation: 136 Gradle tests pass; debug/release lint and APK builds pass. Five stdlib fixture-server tests and the actual bundled JS H.264/SEMU, JPEG/ACK, single-touch, Unicode and control-arbitration fixtures pass. A native Android foldable rendered live fixture JPEG frames and delivered a tap; automated Compose tests verify fullscreen retains the viewer. Manual fullscreen walkthrough stopped after the device driver rejected action references. An exact-bootstrap regression now covers the Android-only main-frame routing issue found during that native run. Signed APK certificate matches prior releases.

## 0.6.0

Adds native file cards for assistant absolute file paths and structured message attachments, signed streaming downloads to Downloads/Trefoil, progress/cancel/explicit retry, local Open/Share and APK Install. Artifact-bearing commentary stays visible outside completed-work folds. A fresh-copy control downloads rebuilt files at the same path. Pending partials are removed on cancellation/failure and recovered after crashes; completed files remain accessible offline. Transfer state is in memory; saved files survive process death in Downloads. Uploading files remains future work. See [file protocol and limits](../protocol/FILES.md).

0.6.0 validation: 167 Gradle tests pass, including signed URL confinement/no bearer/no redirects, bounded/truncated/cancelled transfers, stale origin checks before RPC, environment/thread isolation, MediaStore publication/crash cleanup, explicit fresh copies and installer URI grants. Debug/release lint and APK assembly pass. Native phone-width file-card renders were inspected. An Android 17 foldable saved a local debug APK fixture and opened the per-app install-permission Settings screen; full installer confirmation was not exercised. No real user file or thread was accessed. Signing certificate matches previous releases; signed in-place upgrade and launch succeeded on the isolated Android 17 tablet.

## 0.6.1

Corrects thread list membership: subagents, side chats and deleted rows no longer inflate search results or shelf/header counts; forks stay listed. Settlement is explicitly server-owned and precedes pins/working/attention placement. Snooze wake rules, background-held work, parent approval indicators and send/return/settled sorting use the T3 source rules. Removes retained selected-row decoration without clearing conversation/list caches. The shell explicitly requests all child and older settled rows.

0.6.1 validation: 183 tests pass, plus debug/release lint and APK builds. Fixtures reproduce 3 open, 2 working, 1 snoozed and 25 settled rows alongside 56 hidden children, then retain every row across enrichment/live updates. Selection/back navigation and hidden-child search regressions pass. The signed APK upgraded and launched on the isolated Android 17 tablet with the original certificate. Two independent source reviews informed the changes. No real threads were modified. The coding session's attached server exposes a different live settled count from the reported desktop 25; that exact live discrepancy remains unverified, so no history-loss cause is claimed. Native still lacks T3's two-second working-exit grace.

## 0.6.2

Fixes an SSH shutdown worker leak that could accumulate a saturated worker on each disconnect,
including app backgrounding. SSHJ's accept loop retried a socket Trefoil had already closed;
interruptible cancellation now stops it before socket cleanup. Shutdown is idempotent and guarded
against startup races. Failed screen-access attempts also stop retrying on ordinary thread refreshes;
paused coordinators cannot start new catalog/access work.

188 tests, debug/release lint and builds pass. A baseline isolated test reproduced one-core saturation;
twelve native Android SSH cycles now leave zero forwarding loops, with near-idle sampled background
CPU. Signing and upgrade/launch verified. See [cause and validation limits](reference/background-cpu-validation.md).

## 0.6.3

Stops repeated device decoder recovery before first paint. The native viewer already stopped
device recovery after streaming; it now also recognizes the pinned decoder-restart signal during
startup and closes the attempt immediately. Late callbacks cannot revive it; arbitrary JS error
details stay out of UI/logs. Adds a synthetic H.264/SEMU device fixture and repeated lifecycle tests.

190 Gradle tests, nine Python fixtures, bundle checks, both lint variants and APK builds pass.
Native codec failure and background/screen-off cleanup were exercised: sockets close and app CPU
returns idle. Signed upgrade/launch verified. Successful native H.264 playback endurance and
physical-phone thermals remain unverified; see the CPU validation reference for exact evidence.

## 0.7.0

Fixes sending messages: `message.dispatch` omitted the required `createdBy`/`creationSource`, so T3
rejected sends. New conversations now follow T3 mobile. The dialog has no title and picks project, model
and runtime mode, with full-row targets. It opens a local draft, and the first send calls `launchThread`
with `initialMessage`, `generateTitle` and draft-scoped client thread/command IDs. An uncertain launch
keeps the draft and reconciles by thread ID after reconnect. An explicit resend reuses the IDs, so the
server resumes instead of duplicating. Composer chips switch mode (`thread.runtime-mode.set`) and model
(`thread.model-selection.set`). Modes are filtered by provider support and default to the server's
`defaultRuntimeMode`. Provider switching is locked once a thread has started, and model options are
kept. Definite T3 rejections show an error without dropping the session; uncertain outcomes still
disable writes. Request timeouts and cancelled connects now surface messages instead of a silent
Disconnected state. Sends to preparing threads queue.

244 Gradle tests, the disposable-server wire check, debug/release lint and both APK builds pass. The
signed APK upgraded 0.6.3 in place on the isolated Android 17 tablet with the original certificate. Against
an isolated T3 server (devReplay provider, no real providers or user data), the app created a Supervised
thread from its first message, approved a request, switched mode, reconnected and sent a follow-up,
staying connected throughout. The user's exact "Disconnected without error" banner wasn't reproduced
directly; the likely silent paths are fixed. Plan mode, worktree launch and attachments remain follow-ups.
Composer drafts (new-thread prompts and thread replies) persist locally and encrypted across restarts; they never
sync to the server, as in T3 Code.

## Diffs and pull requests (unreleased)

Turn diffs: the thread overflow's Changes entry opens a full-screen Changes screen when the selected thread has checkpoints. It has a turn picker (newest first, with file counts and +/-), a file list in review order with a device-local hide-tests toggle, and a native Compose diff viewer. Turn 1 reads `orchestration.getFullThreadDiff`; later turns read `orchestration.getTurnDiff`. Replies are parsed off the main thread into flattened rows. Each diff holds at most 60 000 rows. Files over 400 lines or 24 000 characters, and generated files, start collapsed. A banner appears when the server reports truncation or the row cap cuts the view. An oversized reply fails only that request with "Diff too large for mobile". Completed turns are cached in memory per environment and dropped when the environment is forgotten. Diffs have add/delete colouring and word-level spans, but no syntax highlighting. Working-tree and branch-range diffs are not included.

Pull request read path: the PR panel paints at once from the thread link's snapshot, then from the server's last-good detail, and revalidates when the environment's refresh stream ticks and when the panel opens. Checks load only when the environment reports `pullRequestChecks`. Diff files load in cursor pages, each up to 4 MB, on demand through the existing authorized client and URL policy. Caches are memory-only, per environment, bounded, and cleared on forget. Disconnected or stale, the panel shows the cached detail with a "Last updated" label and starts no new reads. The panel has Overview (status, checks, mergeability), Files and Actions tabs.

Pull request actions: merge, update branch, mark ready, mark draft and comment. Each is sent exactly once, with no command id, and is never retried or replayed. Actions need source-control write permission, a live writable session, and the action listed in the PR's reported capabilities. Merge sends `expectedHeadSha` from the last detail, so a changed head fails instead of merging unseen commits. A typed rejection is shown as a definite failure. A timeout, disconnect, oversized reply or interrupt-only exit is an uncertain outcome. It is scoped to that pull request and does not fail the session: the panel shows "Outcome unknown – checking…" and keeps that PR's actions disabled. On the next live session, the app reconciles with `pullRequests.detail` (`allowStale: false`) and `checks`. Only the user can send the action again.

Pull request list and artifacts (unreleased): the shell overflow menu opens a Pull requests dialog (search, Open/Closed/Merged/All, Everyone/Reviewing/Mine, per-project filter, load more) over `pullRequests.list`, where a row, or a pasted GitHub/GitLab/Bitbucket/Forgejo PR link, opens the usual PR panel. The panel shows the merge queue position on Overview and an Artifacts tab (markdown rendered, HTML as source) when the server reports it. Reads only; HTML artifact preview, remove-from-queue and Azure DevOps / bare `#N` links are not implemented.

Deferred after this release: working-tree and branch-range diffs (T12, `review.getDiffPreview`), syntax highlighting, inline review comments and the review composer (including submitting reviews), stack actions, labels and reviewers, the PR list and saved views, and disk caching of diffs or PR data. Verification so far is JVM tests and the Changes and diff screenshot references. Neither the Changes screen nor the PR panel has been exercised on a device against a live T3 server.

## Keep connected in background (0.16.0)

An opt-in "Keep connected in background" toggle in the overflow menu (off by default, stored in `trefoil.ui`
preferences) runs a `specialUse` foreground service while a connection is live or an automatic reconnect is
pending. It starts only while the app is visible, then keeps the process, socket and SSH tunnel alive across app
switches: the 60-second background disconnect is skipped and automatic reconnects and network-change link checks
continue in the background. Route switching, machine probes, screen sessions and SSH prompts stay foreground-only.
The ongoing notification shows only the machine name and has a Disconnect action. Disconnecting, forgetting the
machine, turning the setting off or closing the app stops the service. A refused start behaves as if the setting
were off. On Android 13+ enabling it asks for notification permission; denying it keeps the service running with
the notification hidden. Covered by Robolectric lifecycle and service tests; not yet exercised on a device.
With the setting off, the same service also runs while a dev-server forward opened with "Open in browser" is
active (see `protocol/PORTS.md`), so the page keeps loading while the user is in the browser; it never holds a
reconnect, ends at the latest 30 minutes after the forward was last opened in the browser, and a forward lost after
the hold is explained on return, including when the 30-minute limit was the cause.

## Agent activity notifications

While Trefoil is connected to a machine and the app is in the background, it posts local Android notifications for agents on that machine. There is no relay, account or push service. The notifications come from the app's own live connection.

The setting is **Notify about agent activity** in the overflow menu, under Keep connected in background. It is on by default and stored in `trefoil.ui` preferences. On Android 13+ Trefoil asks for notification permission once, the first time a machine is connected while the setting is on and the permission is missing; turning the setting on, or turning Keep connected in background on, asks again. One action shows at most one permission dialog. Denying the permission changes nothing else.

Alerts use the "Agent alerts" channel, which Android settings can mute. Each thread has one notification, and a newer alert for the same thread replaces it. Alerts fire when:

- **Approval needed:** a thread needs an approval, or one of its subagents does.
- **Waiting for input:** a thread needs an answer, or one of its subagents does. A background task the server marks `needsUserAction` counts too (0.32.0); a later mark on the same task alerts again.
- **Agent finished:** a run completes and stays completed for 5 seconds. A run that starts and ends between two updates from the server counts too. A completion that changes within those 5 seconds sends nothing, except that settling the thread inside that window still alerts once. That one alert is not tracked, so Trefoil does not remove it later; tapping or swiping it does.
- **Agent failed:** a run fails. This alerts at once.

A new request, or a switch between approval and input, while a thread is already waiting alerts again. The same request does not alert twice, also when it becomes the deciding request again after a newer subagent request was answered (unless the notification shown is of the other kind). A finish or failure notification belongs to its run: when a later run finishes while the connection was down, the old notification is removed and the newer finish is not announced.

Nothing is alerted for:

- threads that were already waiting, starting or running when the connection was made. Those count as the starting point.
- subagent, side-chat and workflow-step threads on their own. Their waits alert through the top-level thread.
- archived or settled threads, or a completion that was snoozed.
- a finish or failure whose completion time is more than 2 minutes old.
- anything while the app is in the foreground. The in-app snackbar covers that, and foreground alerts are not saved for later. A completion first seen in the foreground (or with the setting off) stays silent even if the app goes to the background during its 5-second wait.

A notification is cancelled when its thread is answered, starts a new run, is archived or settled, or is open on screen while the app is in the foreground. A dropped connection to the same machine keeps posted alerts until the next fresh snapshot shows whether they still apply. Switching to another machine, disconnecting or forgetting the machine removes them.

Privacy: the notifications are private. When the device hides sensitive notification content on the lock screen, a locked screen shows only "Trefoil" and the status, without the thread title or project name. If the user has chosen to show all notification content on the lock screen, Android shows the titles there too. Trefoil never logs thread titles or ids for these alerts.

Tapping a notification opens its thread. Only taps on Trefoil's own notifications count: each carries a random secret of this installation (kept in app-private storage, never logged), and an open-thread request from another app without it is ignored. If the thread belongs to another saved machine, Trefoil switches to that machine first, and a tap delivered while the app is still in the background waits for the foreground; it then takes precedence over reconnecting the machine used before. The request survives a cold start (it waits for the saved machines to load) and rotation. The thread opens only once that machine is connected and its thread list is synchronized with the server, never from rows kept from an earlier connection; if the synchronized list does not have the thread, the request is dropped. A thread is never opened by id alone. An unknown machine does nothing. The request is dropped when you pick another machine or thread, start a new thread, disconnect, or the connection moves to another machine.

Limits: alerts cover only the machine Trefoil is connected to, and only while the app is in the background with that connection live. With Keep connected in background off, the connection closes after about 60 seconds in the background, so alerts stop too. Remote push is not supported; if the app process or the connection is gone, no alert arrives. Covered by Robolectric and JVM tests; not yet exercised on a device.

The keep-alive notification still shows only the machine name. Agent alerts use their own notifications.

## Issue trackers

Shipped (unreleased): issue chips on the thread header open a links sheet, where each link can be unlinked behind a confirmation. An Issues destination (fifth rail or drawer entry) appears only when the server advertises `capabilities.issues`. It has a list with filters (state, involvement, project, labels, assignee, sort), search, pagination and pull to refresh. Issue detail shows the body, activity (comments and events), older comments, linked PRs and linked threads. From detail, the current thread can be linked or unlinked. "Start thread" opens the New thread sheet with the composer prefilled, and the issue is linked once the thread exists. Issue links in chat open the issue screen when they match a known tracker. Wire contract: [issue trackers](../protocol/ISSUES.md).

Shipped (unreleased): issue lists keep their loaded depth on pull to refresh, and a failed next page is tracked per tracker with its own "Try again". Issue detail asks the server to re-read the tracker on a manual refresh (`issues.detail refresh`, falling back to a plain read), shows a notice when comments are unavailable, and badges internal comments. When the server reports `capabilities.viewedFiles`, the pull request Files tab shows "N of M viewed", a "Hide viewed" switch and a checklist to mark files viewed (host state, sent once). Wire contract: [issue trackers](../protocol/ISSUES.md), [SPEC](../protocol/SPEC.md).

Not included: issue comments and state changes, saved views, and tracker connect or settings. Those are set up in T3 on a computer.

## Catch-up with T3 Code, stream D (unreleased)

- Send now / Steer are not offered into a turn that is already stopping (a pending interrupt request), except for slash commands, as in T3.
- Approval and input text names the characters a screen would not draw (`U+XXXX`, `\r`, `\b`, `\e`) and caps very long text to a head and a tail with a hidden-count note; emoji joiners stay inside emoji.
- Snooze has an "Indefinitely" preset, sent as T3's `9999-12-31T23:59:59.000Z` sentinel; `indefiniteSnoozeLabel` gives the ∞ label, but Trefoil shows no snooze wake time anywhere yet, so nothing displays it.
- An assistant reply has a Share button that opens the system share sheet with its text (capped at 100,000 characters).
- An assistant reply has a Read aloud button (on-device `TextToSpeech`, nothing leaves the phone; markdown and code blocks are stripped for speech; tap again to stop; reading stops when the app leaves the foreground, the thread changes or the conversation closes).
- Trefoil is an Android share target for text, links and images (`ACTION_SEND`/`SEND_MULTIPLE`; `MainActivity` is `singleTask`). A sheet picks machine and project, then appends the text to that project's new-thread draft and attaches images through the normal upload path; nothing is sent automatically. Content URIs only (own authorities and `file://` refused), at most 10 images, 64 MB each, 50,000 characters of text; the pending share lives in memory only. URIs are resolved off the main thread (at most 50 are looked at) and images are re-checked as images when read. `singleTask` means a share closes anything open above `MainActivity` in the task (camera or picker screens) when it arrives; the sheet then asks which machine and project, and switching machine asks for confirmation first.
- Not built: MCP sign-in code-entry. Upstream `4e413bb4839` adds `callbackKind` to the `provider.auth` interaction, not to `provider.mcpSignIn`, which still takes only `callbackUrl`; Trefoil has no `provider.auth` flow.
- Long-press a side chat chip (or use its accessibility action) for Delete side chat, confirmed in a dialog and sent once as `thread.delete`; offered only while the shell is writable.
- While a conversation is open, a server that advertises `htmlPreviewTheme` is told the app's light/dark palette so the pages it renders for the agent use the same colors. Nothing changes on older servers.

## Thread handoff

Shipped (unreleased): a thread moving to another linked machine shows a banner. While a move is pending the composer stays open with "Keep it here". While it is departing or departed, the composer closes, and a departed copy offers "Open on <machine>" when that machine is saved in Trefoil. The agent's `handoff_request` renders as a card: Move picks a linked machine (and a project there when it asks), and Not now declines. The thread menu offers "Continue on another machine…". The move message in the continuation renders as a divider. Departed copies whose continuation is listed are hidden from the thread list. Everything is gated on the server's linked-environment capabilities. Wire contract: [thread handoff](../protocol/SPEC.md#thread-handoff).

## Usage access (unreleased)

Updated T3 servers read agent usage and limits only after the user allows it. The Usage screen then shows a "Show agent usage?" card listing the agents that were never asked, with a switch per agent and Allow / Don't allow. The answer is saved once with `server.updateSettings` (never replayed) and needs `providers:manage`; without it the card is replaced by a note pointing to T3 Code's Settings. The usage and limits widgets show "Allow usage access in Trefoil" instead of a blank. Limits refreshes ask the server for `limitsOnly`. Older servers show no card and behave as before. Details in [protocol/USAGE.md](../protocol/USAGE.md).

## Machine load and live status

Shipped (unreleased): while the connection is Reconnecting, Connecting or Offline, a thread row that was working or waiting says so (with a wifi-off icon) instead of "Working"; approvals and input requests keep their labels and settled threads are unchanged. The server config stream now asks for `omitKeybindings` and `hostPressure`. When the machine reports severe memory, disk, CPU or I/O pressure, a pill at the bottom of the thread list explains it and lists the heaviest agents (tap one to open its thread). It can be hidden until the problem clears (per `severeSince` episode) or for an hour when the server sends no episode time. A warning icon marks the thread whose agent is among the heaviest while memory or CPU is severe. Pressure is live only: never cached, gone on disconnect.

## Catch-up with T3 Code 0.1.16 nightly (0.32.0)

The thread list asks the server for compact shell rows (`compactShell`, `compactIds`) and sparse `thread.patched` deltas (`acceptShellDeltas`); older servers ignore the opt-ins and send full rows. A patch for an unknown thread reloads the whole shell with writes disabled until it resynchronizes. Background tasks that need the user show "Needs input" instead of Working. Thread groups (T3 beta) are shown read-only as connected rows, across machines, only when a machine enables `threadGroupsEnabled`; groups are created and edited on web or desktop. The pull request Files tab remembers "Hide viewed", keeps files changed since viewed visible with a "Changed" label, and counts hidden files. Wire details in [SPEC](../protocol/SPEC.md). Covered by JVM, Robolectric and screenshot tests and the isolated wire validator; not yet exercised on a device against a live T3 server.

## Slash commands and skills (0.33.0)

The composer opens a command menu on `/` and a skills menu on `$` (or another currency sign), matching T3 Code mobile: `/model`, `/side` and `/btw` (only where side chats can start), `/fork` (0.39.0, see below), provider slash commands at the message start, and user-invocable skills anywhere, ranked like upstream. No trigger inside code, inside paths such as `/usr/bin`, or on money amounts. Selection inserts plain text. Per-cwd lists are fetched on demand with `server.refreshProviders` (5-minute TTL, 10 s retry cooldown up to 3 attempts, reset on reconnect or catalog digest change). Wire details in [SPEC](../protocol/SPEC.md). Covered by JVM, Robolectric and screenshot tests; not yet exercised on a device against a live T3 server. The New thread prompt offers the same menu (0.33.1), using the selected project and model, without side-chat rows.

## Live thread deltas (0.34.0)

The selected thread subscribes with `acceptTextDeltas` (T3 #48441) and applies its stream locally, as T3's client-runtime does: `text-delta` items extend the streaming message, turn item or plan, and known `event` items update the projection (records, runs, attempts, turn items and their visibility, partial-timeline rules). Nothing is re-downloaded while they apply. Items are ordered by stream sequence. An item that cannot be applied exactly (unknown event type, thread deletion, a delta whose offset does not match, a missing payload) falls back to the 400 ms throttled bounded refetch. Items that arrive during that read are replayed onto the window by its `snapshotSequence`, and writes stay disabled until it is current. Servers that send no sequence, or no deltas, keep the refetch-per-event behaviour. `acceptDedupedBodies`, `acceptCompactIds`, `acceptCompactTurnItems` and `acceptPrunedOffWindowMessages` are not requested. Covered by JVM tests (`ThreadEventApplyTest`, `ThreadHistorySessionTest`); not yet exercised against a live T3 server.

## Slim shell (0.34.0)

Servers advertising `shellThreadFamilies` and `shellOlderSettled` get a slim `subscribeShell` (`omitIdleSubagents`, `omitOlderSettled`). The Settled shelf counts older threads left on the server and pages them with "Load older threads" (`getOlderSettledThreads`, 25 per page, Retry after a failure); selecting an omitted thread reads its family (`getThreadFamily`) first. On-demand rows stay in memory only, and slim resume cursors are not cached on disk. Other servers keep the complete shell. Logic: `core/session/ShellOlderSettled.kt`, `core/model/OlderSettled.kt`; see protocol/SPEC.md "Current limits".

## Send photos and files (0.34.0)

On servers that advertise `attachmentUploads`, the composer and the New thread prompt get a paperclip menu: Photos (system Photo Picker), Take photo (camera app through a cache `FileProvider` file, no CAMERA permission) and File (Storage Access Framework, only when the server takes files). Photos are resized to a 2000 px longest edge by default ("Resize photos" in the same menu), and HEIC-style photos are converted to JPEG. Each attachment uploads once through `attachments.createUploadUrl` and a credential-free signed POST, shows progress or its error with Retry and Remove, and holds Send until it is ready. Messages and thread launches reference the uploads by id. A failed upload or send keeps the draft and its attachments, nothing is retried after a disconnect, and servers without the capability are unchanged. Attachments are kept in memory, so they do not survive process death. A message still needs text, and files are capped at 50 MB (no direct-route uploads). Wire details in [FILES](../protocol/FILES.md#uploads). Covered by JVM and screenshot tests; not yet exercised on a device against a live T3 server.

## Queue reorder (0.34.0)

Queued messages above the composer have move up and move down buttons, shown when two or more are queued. A move sends `queued-run.reorder {runId, beforeRunId}` as T3 does (`queuedRunMoves`: up inserts before the previous row, down before the row after the next one, or last with `beforeRunId: null`). Both runs must still be in the shown queue, wake deliveries never are, and a run cannot move before itself. The buttons follow the other queue buttons: off while disconnected, stale or while a queue command is in flight, and a move is never replayed.

## Notifications: only when a thread needs me (0.34.0)

The overflow menu has **Only when a thread needs me** under Notify about agent activity, shown while notifications are on and mirroring T3 mobile (#53147, `notificationsOnlyWhenNeeded`). It is off by default, so alerts behave as before. When it is on, finished-turn alerts are consumed without posting (read when they would post, so a completion held before the switch turned on stays quiet and nothing fires late), while approval, input and failure alerts still post. Trefoil has no relay registration, so there is no `notifyOnCompletion` payload to send. The preference is device-local in `trefoil.ui` preferences.

## Limit arcs (0.35.0)

The thread-list header chip draws one concentric ring per provider (up to four, the first is outermost) showing the share left of that provider's tightest account-wide window; Claude's model-scoped weekly windows are skipped and windows already past their reset give way to current ones. Each ring is colored by pace: green on pace, amber when more than 5 points ahead of the elapsed share (in the first tenth of a window, or without a reset time, only at 30% left or less), red when the limit is reached. Since 0.35.1 neither the chip nor the rail shows a number; the tooltip and accessibility description carry the shares. Arcs are recomputed when providers or the order change, on resume and once a minute while visible. The rail draws the same rings as the chip (shared `LimitRings`); the drawer badge shows the tightest shown arc and the Machines tile the tightest arc, both in its pace color. Limits & usage cards can be reordered by drag (handle or long-press) or the Move up / Move down accessibility actions; the order is device-local (`limitArcOrder` in `trefoil.ui` preferences, keyed by provider instance) and also sets the ring order. Logic in `ui/LimitArcs.kt`; covered by JVM tests (`LimitArcsTest`, `LimitChipTest`, `UsageLimitReorderTest`), screenshots, and an instrumented drag test (`UsageLimitDragTest`); not yet exercised on a device against a live T3 server.

## Full-screen thread (0.36.0)

In two-pane Threads the conversation header shows **Full screen** (icon, or a thread-menu item below a 320dp pane; drafts always keep the icon) while the list is visible. It sets the thread list's collapsed flag, so it persists like a collapsed list and resets on a machine switch. On a split fold (separating or half-opened vertical hinge) `resolvePanes` reads that flag as full screen: rail + conversation across the hinge with one banner, unless a side panel is open (then the action is hidden). "Show thread list", Back (`ShellBack.ShowList`) and `ToggleThreadList` restore the list; not offered with `NavChrome.Header`. Covered by `FullScreenShellTest`, `HeaderBudgetFullScreenTest`, `WindowLayoutTest`, and book-posture screenshots; not yet exercised on a device.

## Rejected sign-in (0.36.1)

A definitive rejection by the T3 host (`/api/auth/session` answering `{authenticated:false}`, or a 401 carrying `credentialFailureReason`, including a refused renewal) marks that environment as rejected in memory. Automatic reconnects (backoff, network callback, resume, cold start, probe auto-connect) skip it; user-started connects still run. The shell banner shows the reason with Pair again (and Reconnect when a later attempt failed for another reason). The mark clears on a successful connect, re-pairing, forgetting the machine, or a probe that passes the session check. A plain 401/403 on one route is `ConnectFailure.Denied` and the plan walk continues; DPoP proof refusals and a missing device key keep their own messages and retry normally. Covered by `RouteConnectTest`, `TrefoilViewModelLifecycleTest`, `ColdStartConnectTest`, `ConnectionPlanTest`, `ConnectionNavigationTest` and a banner screenshot; not yet exercised on a device against an expired session.

## Update T3 Code on the server machine (unreleased)

Machines shows a "T3 Code" card for the connected machine (tablet inspector; on a phone the machine menu's "T3 Code version…" opens it in a sheet). Nothing appears in first run, pairing or SSH connect, and nothing is sent without the user's confirmation ("Update {machine}?").

- Check for updates is read-only (`server.getNpmRelease`, else GitHub releases from `core/session`). "Update to X" appears only when `ServerMaintenance.canSelfUpdate` (`boot-service`/`respawn`, `environment:maintain`, managed policy not `off`) and the machine is connected with a live shell. Otherwise the card says "{organization} manages T3 Code updates." (policy off), "Update the desktop app on this machine." (`desktop-managed`; no `commitDesktopUpdate` flow), or "Update and restart T3 Code on this machine." with a copyable command.
- `ServerUpdateController` sends the install once as a counted mutation (never replayed; an unknown outcome ends as a failure that says so), shows Downloading, Installing, then "Restarting and reconnecting…", nudges `reconnect()` every second while the machine is not connected (never over an SSH login prompt or rejected sign-in: the card then says "Reconnect to finish"), and gives up after 32 minutes. It succeeds only on a lifecycle `ready` for the target version (with an update id: that update's `committed` outcome, else its reason).
- Tests: `ServerUpdateControllerTest`; previews `ServerUpdateScreenshots` (card states, light and dark, tablet inspector).

Agent (provider) updates: below it Machines shows an "Agents" card (the phone menu entry becomes "Updates…") for the connected machine's agents (Codex, Claude, ...) that the server reports `behind_latest` (`ProviderInstance.versionAdvisory`), one row per driver (default instance first), with "<Agent> vX -> vY available".
- "Update <Agent> to vY" appears only when the advisory says `canUpdate`, every behind instance of that driver agrees on the command, nothing is running for it, the session has `providers:manage`, and the machine is Connected with a live shell; the `updateCommand` is always shown selectable with Copy ("Or update manually using"). Confirmation first; sent once through `server.updateProvider` as a counted mutation (`ProviderUpdateController`, never replayed; an unknown outcome ends as a failure that says so), failures show the server's reason, `updateState.output` is collapsible and never logged.
- "Update all" shows with 2+ offerable agents and, as on T3 web, covers every one-click agent of the machine; requests go one after the other here. Buttons wait while any update runs. Nothing appears in onboarding.
- Tests: `ProviderUpdateControllerTest`; previews `ProviderUpdateScreenshots` (behind, update all, manual command, running/queued, failed, up to date, stale, no permission; light and dark; tablet inspector).

## Group actions and upload restart (0.39.0)

A group heading's menu pins, settles (reopens) and snoozes (wakes) the threads under it, through the same one-command-per-thread bulk path as multi-select, with its failure report and settle undo. Snoozed and Settled headings offer no Pin; Unpin also reaches pinned members the heading does not show; one thread that cannot snooze keeps the whole group awake. Tests: `ThreadGroupActionsTest`.

An attachment upload that fails because its connection dropped starts over (new upload slot, never a message send) when the same machine takes writes again, at most three times; removed attachments stay removed. An upload waits, without holding an upload slot, until its machine takes uploads; a connected, synced machine that refuses them fails the chip with the reason, and forgetting a machine drops its uploads. Unlike T3 mobile, a disconnect still cancels the running transfer. Tests: `ComposerAttachmentsControllerTest`.

## Chat file links (0.39.0)

A markdown link in a conversation that names a file inside the thread's workspace (relative, absolute under the root, or a local `file:` URL) is tappable. It opens Changes at the latest turn whose checkpoint lists the file, scrolled to it (also as a hidden test file), and otherwise the Files viewer; a bare name is looked up like T3 does. Anything else, including paths that leave the workspace and non-http schemes, stays plain text, and a file link never reaches the platform URI handler. Differences from T3: T3 opens the viewer on tap and offers "Open diff" in the long-press menu; inline code paths and nested-repository diffs are not linked. Tests: `FileLinksTest`, `FileLinksUiTest`.

## Secret and feedback requests (0.39.0)

An agent's `secret_request` and `feedback_request` items are cards in the thread, beside the handoff request. See `protocol/REQUEST_CARDS.md`.

- Secret: the user types one value, or several named ones (optional and non-secret fields), or declines. Secret fields are masked with Show (masked again when the app pauses), never autofilled or autocorrected, and live only in memory (`SecretDrafts`): cleared on submit, decline, an answer from elsewhere, and leaving the thread. A page button appears only for an http(s) address.
- Feedback: the card shows the report and, behind a tap, its outline; "Include the conversation" adds the message text to what is shown and sent. A report with parts Trefoil cannot show can be declined but not sent.
- `RequestCardsController` sends each answer once as a counted mutation. A refusal shows the server's reason, an uncertain outcome is shown as unknown and never replayed. Offline, without `orchestration:operate`, until the open thread is fresh, and in the read-only inspector the cards take no answer. An answer carries the machine and thread its card was drawn for, and `T3Client` refuses any other before sending.
- A pending secret shows as "Needs input" in the thread list and notifications through the existing `pendingRuntimeRequest`; T3 does not list pending feedback, so Trefoil does not either.
- Not supported: answering with a secret provider reference.
- Tests: `RequestCardsTest`, `RequestCardSessionTest`, `RequestCardsControllerTest`, `RequestCardsUiTest`; previews `RequestCardsScreenshots`.

## Resume a stopped run, and fork a thread (0.39.0)

- When the last run was stopped, hit a usage limit or failed because its folder was missing, the empty composer's button is "Resume thread". It continues that run and then releases a held queue; the paused queue's Resume does the same. A paused queue without such a run is only released. Typing brings Send back, held until a Resume in flight is done. Neither Resume is available while a request blocks the run, the folder is missing, the thread is at work or loading, or writes are disabled. Once the run is continued, a failed queue release is not reported as a failed resume; the queue simply stays paused.
- `/fork` (whole message, or chosen in the `/` menu) and "Fork from this response" on the last completed reply create a fork and open it, unless the conversation was left meanwhile. A thread at work cannot be forked, except from a reply whose own run is only waiting. With attachments `/fork` is ordinary text; in a new thread it starts nothing and says it cannot fork.
- Both act on the machine, thread, run and reply they were drawn for; if any of these changed, nothing is sent.
- Both are counted mutations, sent once. An unknown outcome is reported and never resent. Wire details in [SPEC](../protocol/SPEC.md) and [side chats](../protocol/SIDE_CHATS.md).
- Tests: `ThreadResumeForkTest`, `ThreadResumeForkSessionTest`, `ResumeForkUiTest`; previews in `ComposerScreenshots`. Not exercised against a live T3 server.

## Saving pasted keys (0.39.0)

A paste into a thread's composer that holds a known API key shape is kept out of the draft, and a card offers "Save privately", "Paste as text" or "Remove". See "Pasted keys" in `protocol/REQUEST_CARDS.md`.

- Detection is T3's (`PastedSecrets.kt`): whole lines of documented key shapes, alone or as `NAME=value`; names a build tool publishes are left alone. A lone key fills the empty field of this thread's pending secret card instead, if that card is loaded in the list (not behind "Load earlier turns"); the list scrolls to it.
- Needs a connected server with `pastedSecretFiles` and `orchestration:operate`, and the thread open and up to date; otherwise a paste stays text and nothing is offered.
- `PastedKeysController` holds the keys in memory only and stores each once, as a counted mutation. A refusal or an unknown outcome keeps the card; nothing is resent or put in the draft without a tap. Sending, dictation and the `/` and `$` menus wait for the choice. The keys belong to the machine and thread they were pasted in: leaving it stops the keys not yet saved. "Remove" drops them and leaves the draft as it is. If the app's process ends first, the key has to be pasted again; the other words stay.
- As on T3 mobile, not offered in a new thread's first message or in typed answers. Not supported: secret provider references and adding a secret by hand.
- Tests: `PastedSecretsTest`, `PastedSecretSessionTest`, `PastedKeysControllerTest`, `PastedKeysUiTest`; previews `PastedKeysScreenshots`.

## Catch-up with T3 Code 0.1.19 nightly (0.42.0)

Follows T3 Code `1cb8aa630f83` (nightly `0.1.19-nightly.20261226.6820`); the previous pin was `513119bf6`. No RPC was removed or renamed in between, so older servers keep working.

- **Sync and connection:** the thread list resumes only against the event log it came from. A thread the server cannot read fails alone, with the server's reason and Retry, instead of dropping the connection. A silent remote socket is given up after a limit that follows the link's round trip. A machine that answers with an error is no longer called unreachable. A quiet scheduled check keeps an unread report unread.
- **Transcript:** actions on every imported reply; Steer, Cancelled and Not sent labels; turn times that hold with paged history; pending secret cards stay last; structured file reads show text; an HTML render that keeps growing is held.
- **Commands:** an expanded running command shows its live output on servers with `commandOutputStreaming` (the last 16k characters, plain text; tested against fixtures only). Truncated output says so and copies its log path. Provider retries show their attempt and wait.
- **Pull requests and diffs:** comment drafts and the Changes scroll position survive leaving the screen, in memory only. Unresolved threads block a GitLab merge.
- **Notifications:** a finished side chat notifies.
- **Providers and rules:** GitHub Copilot, current changed-file kinds, command wrappers, model versions, overage limits, HEIC with a generic MIME type.

Not ported: pairing links and connected clients, provider management, adding or editing MCP servers, editing model lists, new thread in a group.

## Threads without a project (0.43.0)

New thread offers "No project" on servers that report `scratchWorkspaceRoot`, when the session has `orchestration:operate`. It calls `projects.ensureScratch` and selects the scratch project it returns; see [protocol notes](../protocol/PROJECTS.md). Scratch threads always run locally, without a worktree. The share sheet does not offer it on a machine with no projects.

## Catch-up with T3 Code nightly 6992 (0.44.0)

Follows T3 Code `33d3f5594d16` (nightly `0.1.19-nightly.20261229.6992`); the previous pin was `1cb8aa630f83`. No RPC was removed or renamed in between, and every new field is optional, so older servers keep working.

- **Threads:** a run that ended on blocked tool calls (`latestRunPermissionDenied`) shows "Needs you" and raises an Input alert until the thread is opened. A listed thread hides the copy its `movedFrom` names, on the same machine only. Rename and snooze dialogs survive the row changing section. A new project's first thread starts in its folder unless the project sets its own mode.
- **Sending:** a steer whose reply is late counts as sent once the thread shows it recorded. Nothing is resent.
- **Timers:** elapsed times follow the host's clock (`serverTime`, `server.probe`). Ages and snoozes stay on the device clock.
- **Conversation:** declined or never-run work reads "Tried to …"; a summary names up to three kinds of work. `t3-thread:` and `app.t3.codes` thread links open in the app; self-hosted app origins are not recognised. Read aloud stops when the thread changes or closes.
- **Command output:** tabs and redraws leave no stale text, and older servers' blank lines are dropped.
- **Files and diffs:** changed files are sorted by the newer upstream rules. Markdown previews resolve images and links against the document's folder, inside the workspace. `.m4b` and `.m4r` are unsupported.
- **Projects and composer:** pasted `git clone` and `gh repo clone` commands; folder names ending in a space are refused on hosts other than Windows; prices do not open the skill menu; `/reload-skills` and `/reload-plugins` refresh the menus; search treats curly and straight apostrophes alike; the model pill badges the account.
- **Updates and usage:** a server release the host refused shows the reason (`refusedUpdates`), a failed agent version check says so (`versionAdvisory.checkFailed`), and the limits widget stops asking once access is turned off (`usageAccessDenied`).
- **Search:** the thread list also searches message text (`orchestration.searchThreads`); a match shows who wrote it and opens the conversation at that message. Find in thread (`orchestration.searchThread`) counts, highlights and steps through matches on servers that advertise `threadFind`.

Not ported: guest links (`guestShare.list`), folding background updates, issue status badges (`issues.summaries`), Bitbucket and Forgejo page links as clone URLs, and the new mobile settings screens.

## Catch-up with T3 Code nightly 7111 (0.45.0)

Follows T3 Code `fbe592ace0a7` (nightly `0.1.19-nightly.20270101.7111`); the previous pin was `33d3f5594d16`. No RPC was removed or renamed in between, and every new field is optional, so older servers keep working.

- **Connection speed:** round trips until the thread list is current, counted in `ConnectRoundTripTest` and not timed: bearer over HTTPS 8 to 6 without a cursor and 9 to 6 when resuming; plain HTTP on a LAN 7 to 5 when resuming; DPoP when resuming 10 to 7 over the tunnel and 10 to 6 on direct HTTPS. The socket reuses the verified connection, the thread list resumes alongside the config, direct DPoP sockets authenticate on the upgrade, a cold start resumes the slim list from disk (shell cache format 16), and the settings digest `673d42e4fcbe5f3d` lets current servers send sparse settings again.
- **Connection reliability:** pooled connections idle for over 20 s are not reused, and a descriptor request silent for 2 s gets one second try on a new connection. Nothing else is repeated.
- **Conversation:** `send_to_user` text shows as the agent's own message. Prompts from another agent or an automation are folded under their sender. A pending steer keeps its label, a command is failed only when the server says so, an edit stopped before approval reads "Tried to …", and a running workflow counts its agents.
- **Questions and sending:** `maxSelections` is respected. A queued skill the provider cannot steer offers "Stop turn and send" (`restartForSkillAttemptId`). Stop is ignored for 500 ms after Send.
- **Threads:** a side chat whose folder is gone can continue without a project. Older history pages are placed by ordinal. Cleanup events no longer change the active provider thread.
- **Files and diffs:** "Ignore whitespace" (turn diffs only) and "Start collapsed" are saved. More lock and generated files are recognised. Links with en dash line ranges open. A running download holds the connection in the background, with the keep-alive notification.
- **Projects, PRs and issues:** pasted `git://` and `user@host:path` clones; folder names ending in a space are refused on Windows too; the PR chip reflects all linked PRs; an issue shows its title and state while it loads.
- **Machines** shows the app version and, in release builds, the commit it was built from (the parent of the `chore(release)` commit).

Not ported: hiding tagged threads, keeping unsent attachments across a relaunch, swiping between a group's images, stopping a thread's dev server (`preview.stopLocalServer`), the phone-alert hold switch (`holdPhoneAlertsAtComputer` affects T3's relay pushes, not Trefoil's local alerts), and T3 Connect session renewal.

## Catch-up with T3 Code nightly 7137 (0.46.0)

Follows T3 Code `7a93e6fa8d66` (nightly `0.1.19-nightly.20270101.7137`); the previous pin was `fbe592ace0a7`. No RPC was added, removed or renamed in between, and every new field is optional, so older servers keep working. The sparse settings digest is unchanged.

- **Reconnecting** (from #70499, and older upstream rules Trefoil lacked), timed in `ReconnectTimingTest` against local fixtures, median of 3: network change with a dead socket 1527 to 171 ms; active LAN route gone while another answers 4537 to 667 ms; drop after a stable connection 2026 to 215 ms; silent better address 558 to 120 ms. A network change asks every usable route at once, without credentials, instead of only waiting for a pong. A connection that was up for 30 s retries within 250 ms. In the foreground retries go on after the third failure, 30 s doubling to 300 s. A route that fails at once is asked once more after 250 ms. Contacting a new address no longer drops warm connections.
- **Cold start:** 3 requests before the first live thread list instead of 5 (bearer, counted in `ColdStartConnectTest`): the machine is probed only when its connect fails or takes over 1 s. The widget refresh and cache cleanup wait until the list has been live for 2 s.
- **Better route:** the first ready route is taken, with a 500 ms head start for higher-ranked ones, instead of waiting for the slowest check (`RouteMonitor`).
- **Conversation:** tool results with an empty `structuredContent` or wrapped content blocks show their HTML render or message again. A side chat keeps spinning while its background work runs. Two records of one child agent count once in "Waiting on N subagents".
- **Model options:** `conflictsWith` is read, and options that cannot run together move to the nearest value that can.
- **Files and diffs:** links to folders open the folder. `auto-imports.d.ts`, `*.gr.dart` and Flutter language files count as generated. Spaces around a workspace folder name are kept. Pasted clone commands may quote the address.

Not ported: the session read beside the socket upgrade (it saves one round trip; an attempt was dropped after review because falling back to the serial order left races in rollback and in revoked sign-ins), `knownConfigDigest` (bytes only), the native OkHttp socket of #70523 (Trefoil already uses OkHttp), T3 Connect relay and many-machine launch work, and folder links ending in `/`.

## Catch-up with T3 Code nightly 7146 (0.47.0)

Follows T3 Code `afed833cbc84` (nightly `0.1.19-nightly.20270101.7146`); the previous pin was `7a93e6fa8d66`. No RPC was added, removed or renamed in between, and every new field is optional, so older servers keep working. The sparse settings digest is now `282d7a8c54dbe5a0` (`captainsEnabled`, off by default); servers that do not match it send full settings.

- **Connecting:** the nightly itself has no connection work; these are older upstream rules Trefoil lacked. Timed against local fixtures with simulated delays, median of 3. A silent LAN gets 500 ms from the start of the connect, and only 100 ms more once a farther direct route has answered: 605 to 209 ms when the Tailnet answers, 729 to 324 ms for a public address, 727 to 510 ms for the tunnel. A reconnect after a network change uses the descriptor the host check just read (once, within 1 s, HTTPS or loopback only, never for SSH forwards or after another network change): 378 to 266 ms.
- **Captains** (Labs in T3, #67294, with the later fixes #71104 and #71123): a thread that runs the user's other threads shows only what it says to the user from its promotion on, with its status line while it works. Its queue lists only the user's messages. In the thread list it keeps its place, carries a mark and its status, and is not counted as Working. A question one of its threads left open after its run is raised once the captain can no longer answer it.
- **Conversation:** `message_user` text shows as the agent's own message.

Not ported: making or ending a captain, moving threads to one, and the grouped list of its threads; questions from a captain's threads on a linked environment; token counts on compaction rows (#70686); the T3 Connect relay and many-machine launch work, which is most of what made T3's own apps connect faster.

## Catch-up with T3 Code nightly 7157 (0.47.0)

Follows T3 Code `0389597052` (nightly `0.1.19-nightly.20270102.7157`); the previous pin was `afed833cbc84`. One RPC was added (`captains.moveLinkedThread`, not used here), none removed or renamed. The sparse settings digest is unchanged (`282d7a8c54dbe5a0`).

- **Thread list and alerts:** a thread stays in Working while a side chat of it works. Threads taken over by a captain on another machine alert through that captain's rules. The captain's Agents list comes from its linked threads.
- **New project:** created by name in the server's projects folder when the server offers one.
- **Worktree setup:** a failed or stopped setup can be retried. It is sent once, and waits up to 120 s because the server first removes the stopped checkout; a route switch waits for it. A refused retry or resume shows the server's reason only when the error carries one (`detail`), else the general message.
- **Opening from a notification:** the thread's saved copy opens at once, read-only, while the machine connects. It turns live, or closes with "This thread is no longer available", only on what the live server says. Over SSH on a cold start the copy shows once the tunnel is open; a stalled disk can delay opening by up to 400 ms.
- **Text and questions:** fork quotes, terminal codes, search with `İ`, empty and unclosed links, inline code, optional multi-select questions, project badge initials, and port digits of any script.

Not ported: taking a thread from a captain or giving it back, moving a group to a captain, when a limited thread can resume, `knownConfigDigest`, `omitOlderDelegatedTasks`, hiding untouched Antigravity limits, and switching the model once a worktree is set up.
