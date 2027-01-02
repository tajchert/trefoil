# Android releases

Release `0.47.0` (`versionCode = 72`) follows T3 Code nightly `0389597052` and opens a thread's saved copy at once from a
notification, read-only until the live server confirms the thread. Connecting waits less for a silent LAN and reuses the
descriptor the host check just read; the timings against local fixtures are in `IMPLEMENTATION_STATUS.md`, with the full list
of changes. Captain threads show only the conversation with the user, and a failed or stopped worktree setup can be retried.
The sparse settings digest is `282d7a8c54dbe5a0`; other servers send full settings. The shell cache format is now 18, so the
cached thread list is rebuilt once. Checked with unit tests, lint, screenshot tests, an apksim launch and the signed build
installed over 0.46.0 on an emulator (launch, cold restart), not against a live T3 server; check opening a thread from a
notification on a device.

Release `0.46.0` (`versionCode = 71`) follows T3 Code nightly `7a93e6fa8d66` and recovers a lost connection faster. Against
local fixtures (`ReconnectTimingTest`), recovery after a network change with a dead socket took 171 ms instead of 1527 ms, and
after a dropped stable connection 215 ms instead of 2026 ms. In the foreground the app now keeps retrying, every 30 s growing to
5 min, instead of stopping after three attempts. The rest is fixes, listed in `IMPLEMENTATION_STATUS.md`. A
changed SSH host key ends the automatic reconnecting. Checked with unit tests, lint, screenshot tests, an apksim launch
and the signed build installed over 0.45.0 on an emulator (launch, network off and on, cold restart), not against a live
T3 server; try a Wi-Fi to mobile data switch with a connected machine on a device.

Release `0.45.0` (`versionCode = 70`) follows T3 Code nightly `fbe592ace0a7` and connects in fewer round trips, counted in
`ConnectRoundTripTest` and not timed: a resumed thread list needs 6 instead of 9 over HTTPS and 7 instead of 10 over the T3
Connect tunnel. Messages an agent sends mid-turn show as its own words, messages from other agents and automations name their
sender, questions respect a maximum number of choices, and a queued skill can be restarted. The full list is in
`IMPLEMENTATION_STATUS.md`. The sparse settings digest is `673d42e4fcbe5f3d`; other servers send full settings. The shell
cache format is now 16, so the cached thread list is rebuilt once. Checked with unit tests, lint, screenshot tests,
instrumented tests, an apksim launch and an upgrade from 0.44.0 to the signed build on an emulator, not against a live T3
server; check connecting and reconnecting on a device.

Release `0.44.0` (`versionCode = 69`) follows T3 Code nightly `33d3f5594d16` and adds two searches. The thread list also
searches message text (`orchestration.searchThreads`), and a result opens the conversation at that message. Find in thread
(`orchestration.searchThread`, servers with `threadFind`) counts, highlights and steps through matches. The catch-up itself is
listed in `IMPLEMENTATION_STATUS.md`: among others, runs that ended on blocked tool calls ask for the user, moved threads are
listed once, thread links open in the app, and timers follow the host's clock. Checked
with unit tests, lint, screenshot tests, an apksim launch and a launch of the signed build on an emulator, not against a live
T3 server; check both searches on a device.

Release `0.43.0` (`versionCode = 68`) starts a thread without a project. Where the server has a scratch folder
(`scratchWorkspaceRoot`) and the session may operate it, the project picker in New thread offers "No project", also on a
machine with no projects yet. Picking it opens the server's one scratch project through `projects.ensureScratch`, which
creates it on first use. Such threads always run in the scratch folder itself, never in a worktree, so the workspace choice is
hidden. Older servers do not show the entry. Checked with unit tests, lint, screenshot tests and a launch of the signed build
on an emulator, not against a live T3 server; check a "No project" thread on a device.

Release `0.42.0` (`versionCode = 67`) follows T3 Code nightly `1cb8aa630f83`. An expanded running command shows its live output
on servers with `commandOutputStreaming`, truncated output offers its log path, and provider retries show their progress.
GitHub Copilot is a known provider. A thread the server cannot read fails alone with a Retry instead of dropping the
connection, a silent remote socket is given up by the link's own round trip, and a machine that answers with an error is no
longer called unreachable. Imported replies all show their actions, messages show Steer, Cancelled and Not sent, and PR
comment drafts and the diff position survive leaving the screen. The sparse settings digest is `59f5bf0070abf919`; other
servers send full settings. The shell cache format is now 14, so the cached thread list is rebuilt once. Checked with unit
tests, lint, screenshot tests, an apksim launch and a launch of the signed build on an emulator, not against a live T3
server; check live command output on a device.

Release `0.41.0` (`versionCode = 66`) makes subagents easier to follow. A subagent's row in the parent thread shows its
model, effort and current activity, with the icon of the provider its model runs on, and the read-only bar inside a subagent
and in the tablet side panel shows the same model and effort. In every thread a command shows the agent's own description, or
a label derived on the phone from the command ("Read a.txt", "Wrote b.py and ran uv"), instead of the raw text; the expanded
row keeps the full command, and a command the parser does not understand stays raw. Consecutive steps of a provider's own
subagents fold into one group. The shell cache format is now 13, so the cached thread list is rebuilt once. Checked with unit
tests, lint, screenshot tests and an apksim launch, not against a live T3 server; check a running subagent on a device.

Release `0.40.0` (`versionCode = 65`) follows T3 Code nightly `513119bf6`. A typed answer returns to the thread's draft when
its question closes unanswered. Every final answer of a turn stays out of "Worked for", tool output the server deleted says
so instead of offering a load, and the `:::` lines around Codex questions are hidden. Changed-file kinds and the diff file
order match upstream (code, tests, then generated files, no test pairing), and slash search ignores Latin accents.
Double-tap zooms a full-screen image, and long model names wrap. The sparse settings digest is `9c842a490d248ee8`; other
servers send full settings. Checked with unit tests, lint, screenshot tests and a droidsim launch, not against a live T3
server.

Release `0.39.0` (`versionCode = 64`) adds features from T3 Code nightly `9b7e660fe`. An agent's secret and feedback
requests are answered from cards in the thread. A known API key pasted into a thread's composer can be saved privately on
the server machine instead of being sent as text. A stopped or failed run can be resumed, and a thread forked with `/fork`
or from its last reply. A group heading's menu pins, settles and snoozes all its threads. A chat link that names a
workspace file opens its diff, or the file. An attachment upload broken by a lost connection restarts after reconnecting,
never a message send. Each feature needs a server that supports it; none was exercised against a live T3 server.

Release `0.38.2` (`versionCode = 63`) brings small behaviours in line with T3 Code nightly `9b7e660fe`. A typed answer
that a suggested option replaces is kept in the thread's draft, and an unsent reply with its attachments follows a thread
that moves (moved attachments wait for a Retry tap; the draft stays put when the target machine is not saved on the phone).
The agents roster lists each child thread once and hides archived ones once the thread list is known to be complete. Merge
and update-branch follow T3's pull-request gating, a hidden model is never the default for a new thread, a finished thread
that owns its provider thread can switch provider, a pending guest message no longer counts as working, side chats offer no
project change, a repeated `/btw` is stripped, and fuzzy skill matches rank as upstream. Checked with unit tests, lint,
screenshot tests and a droidsim launch, not against a live T3 server; check a moved thread and the pull-request actions on
a device.

Release `0.38.1` (`versionCode = 62`) makes pending updates visible. When the connected machine has a T3 Code update or
an agent whose version advisory is behind, a blue dot shows on the machine pill above the thread list (phones) and on
the rail's machine avatar, and the machine menu offers "Updates available…", which opens the update sheet. Trefoil
checks for a newer T3 Code by itself when it connects, read-only and at most every 6 h per machine (the time and a found
target are kept in the `trefoil.ui` preferences, so the dot survives restarts and machine switches until the server
reports that version); a failed check stays silent. A server update from 0.38.0 was confirmed on a launcher-managed host.

Release `0.38.0` (`versionCode = 61`) adds maintenance from the phone, as T3 Code does. The Machines card of the
connected machine (inspector on tablets, "Updates…" on phones) checks for a newer T3 Code (the server's npm lookup,
else GitHub releases on the same Stable or Nightly track) and, when the host can update itself (`serverSelfUpdate`
`boot-service` or `respawn`) and the session may maintain it, updates it after a confirmation: progress, a silent
reconnect for up to 32 min, and a check that the restarted server reports the new version and a committed outcome.
Hosts that cannot update themselves show the command to run; managed hosts show who manages updates. Agents (Codex,
Claude and others) show the server's version advisory and update through `server.updateProvider` one at a time
("Update all" covers the agents in the dialog), with the server's reason on failure; versions T3 marks broken are not
offered. The new-thread sheet can add a project: an existing folder, a new one by name, or a clone from GitHub, GitLab
or any Git URL, with Start held until the clone finishes. Neither update was run against a live T3 server; check a
server update on a launcher-managed host and an agent update on a device.

Release `0.37.0` (`versionCode = 60`) catches up with T3 Code `53262fd9d93` and its mobile performance work. The
socket now sends the bearer token on the upgrade for non-DPoP machines, sends idle pings and resumes faster after the
app was in the background. Live events are coalesced per frame and screens read narrow state, so fewer parts redraw;
thread windows opt into compact ids, deduplicated bodies and a bounded ETag cache (about 48% fewer bytes), and the
config arrives as a stream with an HTTP shell snapshot fallback. Up to 20 opened threads are cached on the device,
encrypted, within 8 MiB, and reopen read-only from disk until the live thread arrives; threads deleted on the server
are dropped. New: share and read aloud, a Files browser, a pull request list with paste-a-URL, merge queue and
artifacts, multi-select bulk settle and snooze with undo, swipe actions (off by default), group editing, Mark unread,
recent searches, machine rename and pin, and an MCP servers screen. Long-press on a thread now selects it. Tunnel
slots of pages that closed their side are released after 10 s of silence. The baseline profile is regenerated.
Transcript scroll and streaming frames were only measured on an emulator (about 23 ms CPU per frame); check them on a
phone, and check the cached cold open and the PR list against a live T3 server.

Release `0.36.1` (`versionCode = 59`) handles a rejected sign-in. When the T3 host says a saved machine's session
expired or was revoked (`{authenticated:false}` or a 401 with `credentialFailureReason`), Trefoil shows a persistent
banner with the reason and a Pair again action instead of a flashing "Check the network" error, and stops reconnecting
to that machine on its own until a user-started connect, a new pairing or a passing probe. A plain 401/403 from one
route (a proxy) only fails that route. Pairings made before DPoP (mid-November) expire after 30 days and need pairing
again. Check it against a host whose session has expired.

Release `0.36.0` (`versionCode = 58`) adds a Full screen action to the thread's top bar on foldables and tablets
when the thread sits beside the thread list. It hides the list so the thread fills the window and keeps the top bar;
on a half-opened or separating hinge the thread spans the hinge. "Show thread list", Back and the shortcut bring the
list back. It is not offered on phones or in short landscape windows. Check it on a real foldable, flat and in book
posture.

Release `0.35.1` (`versionCode = 57`) fixes the limit indicator in the navigation rail on foldables and tablets,
which showed "0%" and no rings when a provider outside the first four sat at 0%. The rail now draws the same
concentric provider rings as the thread-list header, and neither shows a percentage any more (screen readers and
tooltips still read the shares). The drawer badge uses the same providers as the rings. Check the rail on a foldable
against a real environment with several providers.

Release `0.35.0` (`versionCode = 56`) replaces the thread-list limit chip with one concentric arc per provider, like
an activity ring. Each arc shows the share left of that provider's tightest window (a 5h window at 10% beats a weekly
one at 40%) in a pace color: green on pace, amber when used too fast, red when the limit is reached. The order of the
cards in Limits & usage, set by drag and drop or Move up / Move down, sets the ring order (top is the outer ring). The
rail, drawer and Machines tile use the same pace colors. Check the rings and a drag reorder against a real
environment with several providers on a device; the drag was only exercised with fixtures on an emulator.

Release `0.34.0` (`versionCode = 55`) catches up with T3 Code nightly `v0.1.16-nightly.20261212` and speeds up
connecting and syncing. The socket asks for split frames (`frameParts`), so the stall check no longer drops a
connection that is still receiving a large shell or thread snapshot, and it batches stream Acks when the server
advertises `wsAckWindow`. The open thread applies live events and text deltas locally instead of re-reading its
window on every event (a throttled re-read remains the fallback). Servers advertising `shellOlderSettled` send a slim
shell: older settled threads load with **Load older threads**, and omitted threads open through their family. The
composer and New thread prompt can attach photos (picker or camera) and files on servers that advertise
`attachmentUploads`. Queued messages can be moved up and down, and **Only when a thread needs me** skips finished-turn
alerts. Moves that fail after acceptance show the failure, and expired or revoked sessions say so. Check connecting
over a relay, attaching a camera photo, loading older threads and reordering the queue against a real environment
on a device; none were exercised on a device against a live T3 server.

Release `0.33.1` (`versionCode = 54`) brings the `/` command and `$` skill menu to the New thread prompt. Commands and
skills come from the project and model picked in the sheet and reload when either changes; `/side` and `/btw` are not
offered there, and `/model` opens the sheet's model selector. The conversation composer and the sheet now share one
menu helper. Check the menu above the keyboard in the New thread sheet on a device; this was not exercised on a
device against a live T3 server.

Release `0.33.0` (`versionCode = 53`) adds composer autocomplete for slash commands and skills, as T3 Code does.
Typing `/` offers `/model` (opens the model picker), `/side` and `/btw` (side chats, at the message start), the
provider's own slash commands (at the message start) and its skills; `$` (or another currency sign) offers skills only.
Picking a row inserts plain text (`/name ` or `$name `), which the server translates per provider. The per-folder
command and skill lists come from `server.refreshProviders`, cached for 5 minutes per provider and folder, and reload
on reconnect or when the server's catalog changes. Check the menu against a real Claude and Codex thread on a device;
this was not exercised on a device against a live T3 server.

Release `0.32.0` (`versionCode = 52`) catches up with T3 Code 0.1.16 nightly. The shell subscription opts into
compact rows, id tables and sparse `thread.patched` deltas, cutting list traffic; older servers keep sending full
rows. Background tasks that need the user show "Needs input" and alert like other input requests. Thread groups
appear read-only in the thread list when a machine enables them. The pull request Files tab remembers "Hide viewed"
and marks files changed since they were viewed. Check a reconnect with grouped threads and a background task waiting
for input against a real environment on a device; this was not exercised on a device against a live T3 server.

Release `0.31.0` (`versionCode = 51`) renders markdown images inside assistant messages, as T3 Code does. An
image written as `![alt](/absolute/host/path.jpg)` (also `<...>` destinations, percent-encoding, `file://`, unescaped
spaces and one level of parentheses in the path) loads in place through the authenticated asset loader, capped at
480dp with the alt text as a caption, and keeps the download button and full-screen zoom. Images drawn inline are
no longer repeated in the trailing file list; that set comes from the same parse the screen draws. Images in links,
lists, quotes, headings and tables, and web, data or relative sources show as a short label; no network image is
ever fetched. Check a thread with inline host images against a real environment on a device; this was not exercised
on a device against a live T3 server.

Release `0.30.0` (`versionCode = 50`) answers agent questions from the composer and lets new threads start in a
new worktree. While the open thread has a pending question, the composer edits the active question's typed answer
(the message draft is kept and comes back afterwards); **Next** and **Answer** step through the questions and send
one answer with the chosen options and typed text, following T3's custom-answer and minimum-selection rules. The
request card, quick replies and composer share one draft per request, and an answer in flight is sent once and
kept on failure. The new-thread sheet chooses between the current checkout and a new worktree (branched from HEAD
on a `t3/<8 hex>` branch, like T3), defaults to the server's and project's thread env mode, and remembers the
choice. Check answering a multi-question request and starting a thread in a new worktree against a real
environment on a device; neither was exercised on a device against a live T3 server.

Release `0.29.1` (`versionCode = 49`) is a fix release after reviewing T3 Code nightly `v0.1.15-nightly.20261205.5786`,
which needs no protocol changes. The pull request Files tab no longer joins diff pages from two revisions: the
server's diff cursor is only a page number, so after a reconnect the next **Load more** or **Try again** first
reads every loaded page again and starts over from page one when any of them changed. Byte sizes just under the
next unit now read "1 MB" rather than "1024 KB" in host pressure warnings and file download cards. Check loading
more PR files after a reconnect with a push in between on a device; it was not exercised against a live T3 server.

Release `0.29.0` (`versionCode = 48`) adds voice dictation through Cloudflare Workers AI Whisper
large-v3-turbo, using your own Cloudflare account id and an API token with Workers AI access. The reply composer
and the new-thread sheet get a mic: tap to record, tap stop, and the transcript goes in at the cursor, spaced and
capitalised to fit the surrounding text. Recording shows a timer, a level meter and cancel; a failed upload keeps
the clip for **Retry**, and silence hallucinations are dropped. The overflow's **Voice input…** sheet holds the
account id, the token (stored encrypted and excluded from backup), language (Auto, Polski, English), a **Test**
button and the **Use thread context as hints** switch, which sends project, thread and branch names, identifiers
from recent messages and file paths, and the draft so far as Whisper's prompt so code names are spelled right.
Dictation needs only internet, never sends a message, and a transcript whose composer left the screen is saved to
that composer's draft. Check dictation in Polish and English, the microphone permission and the settings sheet on a
device; none were exercised on a device.

Release `0.28.0` (`versionCode = 47`) catches up with T3 Code `59b69dff53`. On servers that support it, the
thread menu's **Change project…** moves a thread to another project or to scratch, and a thread whose
workspace folder is gone shows a card (Check again, Change project, Continue without project) that pauses
sending; a check that cannot run never blocks it. Threads moved over a limited link are taken over
automatically on the next connection to their machine, or with a **Take over** card; each take-over is sent
once, and an unknown outcome waits for a fresh snapshot. An MCP server's sign-in notice opens a sheet that
starts the sign-in in the browser and completes it with the pasted callback address. While in the foreground
the app reports client activity. A stalled socket is replaced within seconds and route failures are ranked
like T3. Delegated threads no longer alert, truncated notification text loads with **Show full text**, the
Changes list puts lockfiles last and pairs tests with their files, and non-thread context links render as
labels. Check a project change, workspace recovery, a take-over and an MCP sign-in against real environments
on a device; none were exercised on a device against a live T3 server.

Release `0.27.0` (`versionCode = 46`) opens long threads on the server's bounded window and pages older
messages from the server. The selected thread subscribes with bounded snapshots and refetches through the
`/bounded` route (falling back to the `getThreadProjection` RPC on older servers); once the 10-turn client
window is exhausted, scrolling near the top loads earlier pages from `/history`, merged by T3's history rules,
with a loading row, an error row with Retry, and the reader's position kept after the prepend. Loading is a
read: it fails at once while disconnected, is never queued or replayed, and a page is dropped if the
connection, selection or cursor changed. Refetches keep loaded pages, and thread routes count as missing only
after two untyped 404s. Check scrolling to the top of a long thread on a newer and an older server against a
real environment on a device; neither was exercised on a device against a live T3 server.

Release `0.26.0` (`versionCode = 45`) catches up with T3 Code. When the server supports thread import, the
thread menu's **Continue on another machine…** moves a thread to another linked machine and project; moved
threads show a "Moving to"/"Moved to" banner instead of the composer, and an agent's move request is a card
with Accept and Decline. Newer servers read no provider usage until it is allowed, so the Usage screen asks
(Allow/Deny, with the manage providers permission) and the widget explains why it is empty; limit refreshes ask
only for limits. The `cursor` driver shows as Grok Build and `grok` as legacy. A pill shows heavy machine load
and marks the culprit thread, and thread rows say Reconnecting or Offline while the machine is not live. Issue
refresh keeps loaded pages, retries per tracker and badges internal comments; the PR Files tab tracks viewed
files when the server keeps them. After Stop, queued messages wait for the run to end; approval cards show
invisible characters as tokens; threads can be snoozed indefinitely, replies shared, side chats deleted, and
`html_render` pages follow the app theme. Check a thread move between two machines, usage access consent,
host pressure and PR viewed files against real environments on a device; none were exercised on a device
against a live T3 server.

Release `0.25.0` (`versionCode = 44`) adds turn diffs, pull requests, issue trackers and side chats. The
thread overflow's Changes entry opens a turn picker, a review-ordered file list and a native diff viewer
(docked on wide windows). A header chip opens the pull request panel (overview, checks, files) with merge,
update branch, ready/draft and comment, each sent once and reconciled when the outcome is unknown. When the
server advertises issues, an Issues destination lists and filters issues; detail shows activity, linked PRs
and threads, links or unlinks the current thread and starts a thread from the issue. Side chats and subagents
open read-only in a Thread tab on docked windows, `/side` starts a side chat, and assistant replies can be
quoted with citations. Revisited threads repaint from memory and the first config comes from the slim
`subscribeServerConfig` snapshot. Check Changes, the PR panel (including a merge), issues and a side chat
against a real environment on a device; none of these were exercised on a device against a live T3 server.

Release `0.24.1` (`versionCode = 43`) stops a thread too large for mobile from breaking the connection. A
thread whose snapshot exceeded the 16 MB frame cap used to fail the whole session with "Invalid server RPC
response", and reconnecting reselected the same thread, so the app looped. Now only that thread closes, with a
"too large to open on mobile" notice; an oversized reply to any other request fails just that request. Check
opening a very large thread and then a normal one against a real environment on a device.

Release `0.24.0` (`versionCode = 42`) adds local agent activity notifications: while connected to a
machine with the app in the background, Trefoil posts Android notifications when a thread or one of its
subagents needs an approval or an answer, when a run finishes (after staying completed for 5 seconds) and when
a run fails. There is no push service; alerts come from the app's own live connection, one per thread, and
tapping one opens the thread once the shell is synchronized. The setting (**Notify about agent activity**, on
by default) sits under Keep connected in background. The empty composer shows T3 prompt suggestions, bare URLs
in thread messages are tappable, and system notices render as T3-style warnings. Check approval, input, finish
and failure alerts and a notification tap against a real environment on a device.

Release `0.23.0` (`versionCode = 41`) lays the app out from its window on tablets and foldables: a
navigation rail from medium width, thread list and conversation in two resizable panes, a docked side panel
(Agents, Screens, dev servers), centred dialogs from 600 dp, nothing laid across a separating hinge, a
tabletop screen viewer, and keyboard shortcuts, tooltips and pointer states. The model picker is rewritten as
a native grouped picker: provider tabs, version families with a version tray, search, favourites synced with
T3 server settings, and a two-pane layout on tablets. New threads can start in Fast mode, and a Fast or effort
pick the model lacks is never stored or restored. Check the picker, favourites and a tablet or foldable
layout against a real environment on a device (the adaptive layouts were checked only in screenshot tests).

Release `0.22.0` (`versionCode = 40`) sorts the New thread project picker by recent thread activity,
preselects the most recent project, shows each project's last activity and path, and searches titles and
workspace paths (five recent projects, then Show all). New threads start from T3's default model selection
(with its options, such as reasoning effort) and per-project model and runtime mode overrides, falling back
to the next scope when a selection is unavailable. Each new-thread draft now gets a fresh composer, so a
second draft in the same project no longer sticks on "Waiting for server confirmation". Check the picker
order, the default model and two drafts in a row against a real environment on a device.

Release `0.21.1` (`versionCode = 39`) adds T3 provider marks for Antigravity, Kiro, Muse, fx, Pi and ACP
Registry, shared by the app and the usage widget; the brand-colored marks (Antigravity, Kiro, Muse) render
untinted in the app, as T3 Code does. The New thread FAB is now a round plus button and slides above a
snackbar instead of being covered by it. Check the new provider marks and the FAB with a snackbar on a device.

Release `0.21.0` (`versionCode = 38`) adds stop, steer and queue to the thread composer: while an agent
works, a follow-up can steer the running turn or wait in a queue strip (Send now, edit, remove), and Stop ends
the turn, following T3's queue eligibility rules. The thread list starts from an encrypted per-machine shell
cache at cold start (rows marked not live until connected), the last-used machine connects before route
probing, routes are preflighted together and reconnects resync from the shell cursor. Token renewal, saved
machine writes and browser forward holds got correctness fixes. Check stop, steer and queue, and a cold start
with cached rows, against a real environment on a device.

Release `0.20.0` (`versionCode = 37`) adds dev servers and port forwarding: the app menu and a thread
header chip open a screen of servers listening on the T3 host, which open in an in-app browser or are
forwarded to a loopback port on the phone (T3 Code v0.1.11+, browser tunnels on, `terminal:operate`; see
`protocol/PORTS.md`). Forwards stop on disconnect, reconnect and machine switch. Composer drafts (new-thread
prompts and replies) persist locally and encrypted across restarts, with a Drafts block in the thread list.
Settling the open thread returns to the thread list. Check a forward over a direct and an SSH connection, and
drafts across a process restart, against a real environment on a device.

Release `0.19.0` (`versionCode = 36`) adds pull to refresh to the thread list, and rows whose turn ended
while subagents still run show a Waiting spinner. Reconnects resume the shell from its cursor, so the server
replays missed deltas and skips the full snapshot. Hosts that advertise access-token renewal get device-bound
DPoP tokens, renewed with the device key. Opening a thread records a `thread.visit`. Long threads load earlier
turns on demand. The baseline profile is regenerated. Check pull to refresh, reconnect and DPoP renewal against
a real environment on a device.

Release `0.18.5` (`versionCode = 35`) shows a "Waiting on N subagents" row in the thread screen when the
parent's turn has ended but subagents or awaited background tasks are still running, following T3's
pending background work rules (including a usage-limited run kept as latest). An ended turn no longer shows
"Thinking". Check a live thread with delegated subagents on a device.

Release `0.18.4` (`versionCode = 34`) ships a baseline profile, installed by `androidx.profileinstaller`, so
ART compiles the cold-start path ahead of time instead of interpreting it on the first launches. The
`:baselineprofile` module generates it from a fresh-install journey (startup, Machines screen, pairing dialog)
and also holds a startup macrobenchmark; see `docs/BASELINE_PROFILE.md`. On an API 36 emulator the benchmark
showed no measurable change, so measure cold start on a physical device before claiming a gain.

Release `0.18.3` (`versionCode = 33`) turns on R8 code and resource shrinking for release builds, cutting
the APK from 63 MB to 11 MB (most of the old size was unused Material icon classes and BouncyCastle).
Keep rules in `android/app/proguard-rules.pro` cover the BouncyCastle JCA provider, sshj and the WebView
bridge. The minified build was smoke-tested against the SSH emulator fixture (host key check, password login,
projects, threads). Check SSH, link pairing and an HTML render against a real environment on a device.

Release `0.18.2` (`versionCode = 32`) keeps the live connection when you tap the machine you are already
connected to on the Machines screen (or rail): a session that answered a ping within 20 s is reused, with no
reconnect and the selected thread kept; a different machine still closes the old connection first. The
Machines working badge now counts only threads that are actively running or starting, ignoring idle threads
with past runs, archived threads, threads awaiting approval or input and unknown statuses. Check returning
to the same machine and the badge against a real environment on a device.

Release `0.18.1` (`versionCode = 31`) makes the effort and permission pills icon-only in the New thread
sheet and the thread composer, using the desktop app's icons: lock (Supervised), pen (Auto-accept edits),
shield check (Auto) and crossed-out shield (Full access); menus show the same icons. In a thread the model
pill no longer spells out the effort; a signal-bars pill next to it shows the level and opens the model sheet.
Check mode switching and effort selection against a real environment on a device.

Release `0.18.0` (`versionCode = 30`) adds a reasoning effort picker: the composer model pill opens a
bottom sheet with models grouped by provider, reasoning choices and a Fast switch, and the pill shows the
effort and Fast state. Model option changes are serialized. The New thread sheet collapses the project
picker to a single pill once a project is picked or the prompt gains focus (tap to change), opens collapsed
with one project and handles projects that arrive late. It also gets a reasoning effort pill (signal-bars icon)
next to the model. Check effort selection and starting a new thread
against a real environment on a device.

Release `0.17.2` (`versionCode = 29`) is a review-fix release. HTML render pages now run sandboxed on a
random origin per session, without WebRTC, WebTransport, Cache Storage, IndexedDB or cookies, and stay
script-free if the lockdown script cannot be injected; their subresource fetches refuse non-public literal,
NAT64 and 6to4 hosts and share a 32 MiB memory budget. The render card offers Retry when offline, keeps its
height while scrolling and stays full screen across rotation. The work log flags stale running entries,
bounds long labels and detects large failed tool results; keep-alive reconnects at once on resume. Known
gap: `<link rel="preconnect">` still opens sockets outside the fetcher (see `docs/THREAD_HTML_RENDERS.md`).
Run `:app:connectedDebugAndroidTest` and check an HTML render against a real environment on a device.

Release `0.17.1` (`versionCode = 28`) shows live turns like T3 Code: a ticking "Working for X" row at the
top of the active turn (it becomes the "Worked for X" fold in place), each subagent as one inline row
(avatar, current activity, status and elapsed time, tap to open), and a single "Thinking" row at the bottom,
replacing the separate "Working…" and subagent summary rows. Check a running thread with a subagent against
a real environment on a device.

Release `0.17.0` (`versionCode = 27`) renders thread work like T3 Code: settled turns fold under a muted
"Worked for X" row (tool failures no longer block the fold; failed or interrupted runs stay open), a run's
tool calls and thinking group into flat summary rows ("Ran 1 command and read 2 files") that expand to
individual calls and then their details, group headers never show a failure mark, and failed calls only
tint their own icon. Check a long thread with failed commands against a real environment on a device.

Release `0.16.1` (`versionCode = 26`) fixes inline HTML renders, which all showed "Unable to load": the
WebView reports the page request with its `#t3-theme=` fragment and the document policy compared the URL
exactly. Covered by the instrumented `HtmlRenderPageTest` (`./gradlew :app:connectedDebugAndroidTest`).
Check an HTML render against a real environment on a device.

Release `0.16.0` (`versionCode = 25`) shows pages that agents publish with T3's `html_render` tool
inline in threads (themed, auto-sized, full screen with pinch zoom; subresources fetched app-side, public
https only, see `docs/THREAD_HTML_RENDERS.md`) and adds an opt-in "Keep connected in background"
foreground service. Check an HTML render and the keep-connected notification against a real environment
on a device.

Release `0.15.1` (`versionCode = 24`) fails over fast when the phone changes network (for example
Wi-Fi to cellular): the live connection is pinged on a default-network change and, if it does not
answer within 4 s, reconnects through the route plan at once, so the route badge no longer shows
"Local network" on a dead link. Check a Wi-Fi to cellular switch against a real environment on a device.

Release `0.15.0` (`versionCode = 23`) puts the tightest limit in the thread-list header, renames
the screen to Limits & usage (readable chart, reached-limit state, offline view of last known data)
and drops limits from Machines, restyles all home screen widgets with one chrome and the fixed
Trefoil palette, signals when another thread needs you (back-arrow badge, snackbar, row label), and
adds a Paste button and a `t3code://pair` link handler to pairing. Check the widgets on a launcher
and a `t3code://pair` link from the system camera on a device.

Release `0.14.0` (`versionCode = 22`) adds T3 Connect routes: each machine keeps LAN, Tailscale,
HTTPS, SSH and T3 Connect tunnel addresses learned from the host, connects through them in order
after an identity check, switches to a faster route when one answers, auto-reconnects after an
unexpected drop, and shows routes and LAN HTTP consent per machine. See `docs/T3_CONNECT_TUNNEL.md`.
Check tunnel connect and route switching against a real environment on a device.

Release `0.13.0` (`versionCode = 21`) previews images inside expanded tool rows (local image
reads and structured tool-output images) with full-screen zoom, and keeps hydrated images across
compact snapshots. Check image retrieval against a real environment on a device.

Release `0.12.1` (`versionCode = 20`) adds a distinct launcher picker preview image
for each of the five usage widgets, using illustrative sample data.

Release `0.12.0` (`versionCode = 19`) adds the Usage screen (provider limits, cost and tokens)
and adaptive home screen widgets for limits, cost and tokens, shows working subagents in the
conversation, groups consecutive commands and expands failed ones, and keeps live connections
through a short background grace period. Check widget refresh against a real environment on a device.

Release `0.11.0` (`versionCode = 18`) adds the thread Agents sheet: a header chip and menu item
list this turn's subagents, rows open child threads, back returns to the parent, provider-native
children are read-only, and eligible agents can be stopped. Check the sheet against a real
environment with running subagents on a device.

Release `0.10.0` (`versionCode = 17`) probes saved machines on open and auto-connects to a
reachable one, shows images inline in threads, renders GitHub-flavoured Markdown (tables,
lists, quotes, links), stops write controls flickering while agents work, and tidies thread
rows. Check machine status dots and auto-connect against a real environment on a device.

Release `0.9.1` (`versionCode = 16`) keeps the conversation pinned to the latest message
when the keyboard opens, unless the reader had scrolled up.

Release `0.9.0` (`versionCode = 15`) redesigns the app: new tokens, bundled Inter and
JetBrains Mono (OFL-1.1, see `licenses/`), new adaptive launcher icon and splash, and
adaptive phone, two-pane and rail layouts. Check the launcher icon and onboarding on a device.

Release `0.8.1` (`versionCode = 14`) fixes settlement Undo during conversation
refresh, pin ordering, snooze restoration, stale project filters and date pickers.

GitHub Actions verification is manual (`workflow_dispatch`) while hosted Actions
usage is exhausted. Pushes, tags and pull requests do not launch paid runners.
Run the verification commands below locally before publishing; this is not an
automatic CI pass. Restore push/pull-request triggers when quota is available.

Release `0.8.0` (`versionCode = 13`) adds scoped thread and row actions,
settlement Undo, project filtering and app-level machine navigation.

Version values live in `android/app/build.gradle.kts`. The first release is
`0.1.0` (`versionCode = 1`), application ID `com.tajchert.trefoil`, minimum Android 10.
Increment both version values for subsequent published APKs.

## Signing

The release signing setup follows Flocket. All four values are required; without
them the release task produces an unsigned APK, suitable only for build validation.

Create an ignored `android/keystore.properties`:

```properties
storeFile=/absolute/path/to/trefoil-release.jks
storePassword=<store password>
keyAlias=trefoil
keyPassword=<key password>
```

Values are read from this file first, then matching environment variables or
Gradle properties: `TREFOIL_KEYSTORE_FILE`, `TREFOIL_KEYSTORE_PASSWORD`,
`TREFOIL_KEY_ALIAS`, `TREFOIL_KEY_PASSWORD`.

Signing material must never be committed or attached to a GitHub release.
Back up the keystore and passwords in your password manager: future updates must
use the same key. Local files created for the first release use owner-only permissions.

Certificate subject: `CN=Trefoil Release, O=Tajchert, C=PL`.
Verified certificate SHA-256:

```text
a058e08d99619a222472500a2b7661b59e47e6e36b656dc3990e58e9dc570a02
```

The first keystore is RSA-4096 in JKS format, alias `trefoil`, with separate
store and key passwords. The local keystore is outside the repository at
`~/keystores/trefoil-release.jks`. The generated private password-manager record
is `~/keystores/trefoil-release-credentials.txt`; it is not part of this repository.

## Verify, build and publish

```sh
cd android
./gradlew :core:protocol:test :core:session:test :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
"$ANDROID_HOME/build-tools/36.1.0/apksigner" verify --verbose --print-certs app/build/outputs/apk/release/app-release.apk
```

Install and smoke-test the signed APK on a test device before publishing. A debug
installation uses a different certificate; remove it from the test emulator before
installing the release APK. This clears only that installation's local app data.

Publish a versioned APK and its SHA-256 checksum from the verified commit:

```sh
git push origin main
git tag v0.1.0
git push origin v0.1.0
gh release create v0.1.0 trefoil-0.1.0.apk trefoil-0.1.0.apk.sha256 --repo tajchert/trefoil --verify-tag --title 'Trefoil 0.1.0' --notes-file release-notes.md
```

Adapt the version and asset paths for future releases. Only upload the public APK
and checksum; signing credentials stay outside Git.

### Scripted release

`scripts/release.sh [--check] --notes FILE <x.y.z>` runs the steps above in one go. Before it starts, write the
paragraph for the new version in this file and the release notes file, and commit both: the tree must be clean.
`--notes FILE` is required for a real release (the path is resolved before the script changes directory).

The script checks, in order:

- `android/keystore.properties`, the Android SDK, `apksigner` and `gh` are available.
- A real release runs from `main` with `HEAD == origin/main` (after `git fetch origin main --tags`), and the tag
  `vX.Y.Z` exists neither locally nor on `origin`.
- The new version is strictly greater than the current `versionName`, and both `versionName` and `versionCode`
  (current + 1) land in `android/app/build.gradle.kts`.
- The gate passes: `:core:model:test :core:ssh:test :core:protocol:test :core:session:test :app:testDebugUnitTest :app:lintRelease :app:assembleRelease`.
- `apksigner` verifies the APK and its certificate is not the debug one.

It then commits `chore(release): X.Y.Z`, tags, runs `git push --atomic origin main vX.Y.Z` and
`gh release create` with the APK and its SHA-256 file. If anything fails before the release commit exists, the
version bump is reverted automatically. Set `RELEASE_TRAILER` to replace the release commit's default
`Co-Authored-By` trailer.

`--check` is a dry run: it bumps, runs the gate and the signature check, then reverts. It can run on any branch,
does not require `HEAD == origin/main`, and never commits, tags, pushes or publishes. Run it first.

The script does not run `:app:connectedDebugAndroidTest` (instrumented HTML render tests) or screenshot validation
(`:app:testDebugScreenshotTestDefaultTestSuite`). Run both manually before releasing, and smoke-test the signed
APK on a device as described above.

Recovery after a failed publish:

- If the gate or signature check failed, the bump was reverted; fix the cause and re-run.
- If the push failed, first check what reached the remote: `git ls-remote origin refs/heads/main refs/tags/vX.Y.Z`.
  A dropped connection can report a failure after the push was accepted.
  - Both refs point at the release commit: the push landed. Do not roll back; publish with `gh release create`
    as in the next item.
  - Neither moved (the push is atomic, so it is both or neither): delete the local tag (`git tag -d vX.Y.Z`), undo
    the release commit (`git reset --hard HEAD~1`; it only touches `android/app/build.gradle.kts`), fix the cause
    (for example `git pull --rebase`), and run the script again.
- If only `gh release create` failed, `main` and the tag are already pushed. Re-run the exact `gh release create`
  command the script prints; the APK and checksum are in `android/app/build/outputs/apk/release/`.

The manual flow above remains the fallback if the script cannot be used.

Release `0.2.0` (`versionCode = 2`) adds SSH onboarding. Verify `:core:model:test` and `:core:ssh:test` as well when releasing SSH
changes. Keep the same release keystore for in-place upgrades.

Release `0.3.0` (`versionCode = 4`) adds T3-style thread shelves and a mixed conversation/activity timeline, and includes the retained connection forms and private-LAN pairing fixes from source 0.2.1. Use the same release certificate for upgrades.

Release `0.5.0` (`versionCode = 7`) adds remote Screens and phone fullscreen. Verify the pinned viewer bundle fixtures (`node scripts/verify-screen-bundles.mjs`) and isolated WS fixture tests in addition to Gradle checks. Viewer and Effect licenses/notices ship with the assets.

Release `0.6.0` (`versionCode = 8`) adds file downloads and Android APK installer handoff. Use isolated fixture files; the debug-only `trefoil-file-fixture://download` activity copies its own APK to MediaStore without opening a server or vault. Its entry point is absent from release builds. Verify original signing certificate for upgrades.

Release `0.6.1` (`versionCode = 9`) corrects lineage filtering, shelf grouping/sorting and retained row decoration. Include shell fixtures containing hidden child rows when validating counts.

Release `0.6.2` (`versionCode = 10`) fixes SSH forwarding workers spinning after disconnect.
Run `TunnelShutdownRegressionTest` and use the debug-only SSH shutdown fixture for repeated native
connect/close checks against the isolated service. The activity is absent from release builds.

Release `0.6.3` (`versionCode = 11`) stops decoder restart storms during device-stream startup.
Run the synthetic H.264 device fixture and Python wire tests; debug streaming accepts `mode=device`.
The checked-in H.264 asset is generated test-pattern video; its regeneration command is in the
fixture script. It is never bundled into the release APK.

Release `0.7.0` (`versionCode = 12`) creates new conversations with their first message
(`orchestration.launchThread` + `initialMessage`) and adds runtime mode/model switching. Run
`node scripts/validate-t3-wire.mjs` against the disposable server: it checks client thread/command IDs,
commandId resume and typed rejections. For an emulator smoke test, use an isolated T3 server with no
provider CLIs on `PATH` and its `devReplay` models, reached through `adb reverse` on loopback.
