# Subagent display

**Why:** a subagent does not show which model runs it, and its operations are unreadable raw shell commands. App-only change.

**Facts:** the server sends `modelSelection` (with effort in `options`) on nearly all subagents and on their child threads. Only about 14% of commands from provider-native subagents carry a `description`; about 67% start with `cd` and 23% with `VAR=`. Provider-native items have `runId: null`.

## Design

1. **Parent row:** second line is `Sonnet 5.6 · Medium · <activity>`. The status words Running and Completed go (dot and timer show them); Failed and Stopped stay as words. No known model: today's line. No effort: model only. Accessibility labels keep the status.
2. **Inside the subagent:** provider mark before "Subagent of <parent>" in the header. The read-only bar shows the provider avatar, `Sonnet 5.6 · Medium`, then `<status> · Runs on its own`. Children with a composer keep it.
3. **Operation labels, in all threads:** the item's `description` when present; else a label derived from the command (`Read droidsim`, `Searched “chzip” in launch.csv`, `Ran sips and python3`), skipping `cd`, variables and shell wrappers. Unclear commands become `Ran <program>`; unparseable ones keep the raw command. Never claim an action the command may not have done. The expanded row still shows the full command.
4. **Grouping:** consecutive steps of a provider-native subagent group under one summary, as in normal threads.

## Approaches

- Descriptions only: simplest, leaves about 86% of those rows raw.
- **Descriptions plus labels derived in the app (chosen by the user, for all threads):** covers every row, works with current servers. Departs from T3 Code, which shows the raw command.
- Labels from the T3 server: helps every client but needs an upstream change.

Non-goals: server changes, changing the Agents sheet layout, changing the home list.
