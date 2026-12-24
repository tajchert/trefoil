# Subagent Display Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: superpowers:subagent-driven-development. Tasks 2 and 3 run in parallel after Task 1.

**Goal:** Show provider, model and effort on subagents, and readable operation rows in all threads.

**Architecture:** Two wire fields already sent are parsed (Task 1). Labels are pure functions in a new file used by the existing work rows (Task 2). The subagent row, header and bar reuse `ProviderMark` and catalog labels (Task 3).

**Tech Stack:** Kotlin, Jetpack Compose, JUnit, Compose screenshot tests.

**Spec:** `docs/superpowers/specs/2026-12-24-subagent-display-design.md`

## Global Constraints

- Paths: UI = `android/app/src/main/kotlin/com/tajchert/trefoil/ui`, UI tests = `android/app/src/test/kotlin/com/tajchert/trefoil/ui`.
- Minimal copy, existing components and theme colours. No new dependencies.
- Never log commands or conversation content. Test fixtures are invented, never real user commands.
- Conventional Commits. Run `git diff --check`. No formatter exists; follow neighbouring style.
- The expanded row still shows, and copies, the full command.

## Review Focus

- A command that both reads and writes (`cat > f`, `sed -i`, `find -delete`, `cat a | sh`) must not be labelled as a read or search (Task 2).
- Quotes, heredocs, `$(…)`, loops and unbalanced quotes must not crash or yield garbage such as `Ran done` (Task 2).
- Items with `runId: null` from different turns, or in ordinary threads, must not merge (Task 2).
- A model missing from the catalog, or an effort belonging to another model, must not mislead (Task 3).
- Long titles, model names and large font sizes must ellipsize without pushing out the time or button (Task 3).

---

### Task 1: Wire fields

**Files:** `android/core/model/.../Client.kt`, `android/core/session/.../PresentationProjection.kt`, `PresentationProjectionTest.kt`

**Produces:** `ToolActivity.description: String?` (command items only, trimmed, blank is null); `ThreadSummary.modelOptions: Map<String, String>` (from `modelSelection.options`, same parsing as `Subagent.selectionOptions`).

- [x] Test, implement, run `:core:session:test`, commit.

### Task 2: Operation labels and grouping

**Files:**
- Create: UI `CommandLabel.kt`, UI test `CommandLabelTest.kt`
- Modify: UI `WorkLogPresentation.kt`, `ConversationTimeline.kt`, `ConversationParts.kt`, and only the `WorkGroup(… live = …)` call in `ConversationUi.kt` (about line 751)
- Test: `WorkLogPresentationTest.kt`, `ConversationTimelineTest.kt`, `WorkGroup_*` screenshots

**Consumes:** `ToolActivity.description`, and the existing `shellSegments`, `shellTokens`, `withoutShellWrapper`.

**Produces:** `internal enum class CommandAction { Read, Search, Run }`, `internal data class CommandLabel(val text: String, val action: CommandAction)`, `internal fun commandLabel(command: String): CommandLabel?` (null = unparseable, caller falls back to `commandDisplayText`).

- [ ] **Step 1: Failing tests** for `commandLabel`:

| Command | Text | Action |
|---|---|---|
| `cat ~/.local/bin/droidsim` | `Read droidsim` | Read |
| `cd /x && sed -n 90,200p a/B.kt` | `Read B.kt` | Read |
| `cat a.txt b.txt` | `Read a.txt and b.txt` | Read |
| `cat a b c d` | `Read 4 files` | Read |
| `cat a.log \| tail -5` | `Read a.log` | Read |
| `S=/tmp/q; cd $S/out; grep -E 'chzip' launch.csv` | `Searched “chzip” in launch.csv` | Search |
| `rg -n foo src test` | `Searched “foo”` | Search |
| `./gradlew :app:assembleDebug --quiet` | `Ran gradlew :app:assembleDebug` | Run |
| `git -C /x diff --stat` | `Ran git diff` | Run |
| `sips -Z 700 a.png; python3 -c "x"` | `Ran sips and python3` | Run |
| `a; b; c; d` | `Ran a, b and 2 more` | Run |
| `cat a > b`, `cat a \| sh`, `sed -i s/a/b/ f`, `find . -delete` | never Read or Search | Run |
| `for a in x y; do sips $a; done` | `Ran sips` | Run |
| `zsh -lc 'ls -la'` | `Ran ls` | Run |
| `cd /x`, unbalanced quote | null | |

  All segments Read, or all Search, keep that action; a mix is Run and names programs. `echo`, `true`, `sleep`, `mkdir`, `head`/`tail`/`wc`/`sort` in a pipe are noise unless they are the only program. A second word is shown only for a subcommand or task (`git`, `gradlew`, `npm`, `pnpm`, `gh`, `docker`, `adb`, `cargo`, `swift`, `xcodebuild`), never an option or a value that may be secret.
- [ ] **Step 2: Implement `commandLabel`.** Result passes through `boundedLabel`.
- [ ] **Step 3: Failing tests, then wire up `WorkLogPresentation.kt`.** `workEntryLabel` for commands: `description`, else `commandLabel`, else `commandDisplayText`. `liveWorkLabel`: `description`, else today's "Running gradlew"; failed, declined and stopped keep their verb. `workAction` maps Read and Search to `WorkAction.Read` and `CodeSearch`, so icons and group summaries say "Read 1 file, searched code, ran 3 commands".
- [ ] **Step 4: Failing tests, then grouping in `buildTimeline`.** Items with `runId == null` group when both share a non-null `providerTurnId` and the same `sourceThreadId`; everything else is unchanged. An in-progress last group of a null-run thread shows its live label; a finished one never spins.
- [ ] **Step 5:** The collapsed row's accessibility label matches its text. Update `WorkGroup_*` fixtures so one shows a description and one a derived label; re-record only changed references.
- [ ] **Step 6:** Run `:app:testDebugUnitTest` and `:app:testDebugScreenshotTestDefaultTestSuite --tests '*ConversationScreenshotsKt'`. Commit.

### Task 3: Provider, model and effort on subagents

**Files:**
- Modify: UI `SubagentPresentation.kt`, `ModelCatalog.kt`, `LiveTurnPresentation.kt`, `LiveTurnRows.kt`, `ConversationUi.kt` (header, read-only bar, subagent row call sites), `ConversationParts.kt` only at the `SubagentActivityRows` call, `TrefoilApp.kt` (about line 854), `InspectorThreadPane.kt`
- Test: `SubagentPresentationTest.kt`, `LiveTurnPresentationTest.kt`, `Conversation_LiveSubagent_*`, `ReadOnlySubagentBar_*`, new `Conversation_ReadOnlySubagent_*` screenshots

**Consumes:** `ThreadSummary.modelOptions`, `shortModelLabel`, `ProviderMark`, `REASONING_EFFORT_OPTION_IDS`.

**Produces:** `internal fun shortModelName(slug: String, instanceIds: List<String>, models: List<ModelOption>): String`; `internal fun subagentShortModelLine(subagent, models): String?`; `internal fun threadShortModelLine(thread, models): String?`, both `Model · Effort`.

- [ ] **Step 1: Failing tests.** Catalog hit uses `shortModelLabel`. Miss: `claude-sonnet-5-6` gives `Sonnet 5.6`, `gpt-6.2-sol` gives `GPT-6.2 Sol`, `gemini-4-neon` gives `Gemini 4 Neon`, an unknown slug is unchanged. Effort uses the catalog's choice label when known, else capitalised; omitted when absent or when the selection names another model.
- [ ] **Step 2: Implement** the three functions.
- [ ] **Step 3: Parent row.** `SubagentTimelineRowUi` gains `modelLine: String?`. Second line: model line in a slightly stronger colour, then ` · ` and the activity. Trailing status word only for failed and stopped. Completed with a model shows just the model line. Without a model, today's line. A raw command inside progress text ("Running cd …") is shortened with the existing `commandProgramName`.
- [ ] **Step 4: Inside the subagent.** Header subtitle gets a 13dp `ProviderMark` for subagent threads only (not side chats or forks). The read-only bar gets the avatar without a dot, the model line as title, `<status> · Runs on its own` below; with no model, "Runs on its own" stays the title. The driver resolves from `modelInstanceId`, then `providerInstanceId`. Side panel and inspector match.
- [ ] **Step 5:** Screenshots in light and dark, including a failed row, a row with no effort and a long title. Run the unit tests and `*ConversationScreenshotsKt`. Commit.

### Task 4: Integration

- [ ] Rebase both onto the branch, re-record `ConversationScreenshotsKt` once, independent review, fixes, full chain, launch check, before/after screens to the user.
