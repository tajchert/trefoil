# MCP server settings

Pinned to T3 Code `53262fd9d93`. Sources: `packages/contracts/src/{rpc,settings,agentTools,environment}.ts`,
`packages/shared/src/agentTools.ts`, `apps/web/src/components/settings/ToolsSettingsPanel.tsx`.
T3 Code is MIT licensed, Copyright (c) 2026 T3 Tools Inc. (`protocol/T3-LICENSE.txt`).

## Reads

| RPC | Payload | Used fields of the reply |
| --- | --- | --- |
| `server.getSettings` | `{}` | `mcpServers`, `disabledAgentMcpServers`, `projectSettingsOverrides` (redacted `ServerSettings`) |
| `tools.agentMcpServers` | `{}` | `servers[]`: `name`, `transport?`, `unsupported?`, `sources[].agent` |

- `mcpServers` is `name -> {enabled (default true), transport}`. A `stdio` transport has `command` and `args`; an `http`
  transport has `url`. Secrets in `env` and `headers` arrive as `value: ""` with `valueRedacted: true`.
- A row shows a reduced command line or URL, never `env`, `headers` or `oauth`, because arguments and URLs can hold
  secrets too. A command shows its basename; package runners (`npx`, `bunx`, `pnpx`, `uvx`, `pipx`) also show their
  `-y`/`-q` switches and the package name. A URL loses its userinfo, query and fragment, and long path segments are
  replaced by `...`. An address that does not parse is not shown.
- A server whose settings have no `mcpServers` field does not support this screen.
- `tools.agentMcpServers` needs `providers:manage`. Without it only T3's own servers are listed.
- An agent server is off when `disabledAgentMcpServers` has its name and T3 does not give agents a server of that
  name itself (`mcpServers`, or a project override with a `transport`). Names that are off but not found in any
  agent's config are still listed, so they can be turned on again.

## Writes

Both use `server.updateSettings {patch}`, which replies with the whole settings.

| Change | Patch | Scope |
| --- | --- | --- |
| T3 server on/off | `{"mcpServers": {name: config}}` with only `enabled` changed | `providers:manage` |
| Agent server on/off | `{"setAgentMcpServerOff": {name, off}}` | `settings:write` |
| Agent server on/off, older server | `{"disabledAgentMcpServers": [...]}` | `settings:write` |

- A `mcpServers` entry replaces that one server. Read the settings immediately before the write and send the stored
  entry back with `enabled` flipped, so unknown fields and redacted secrets (`valueRedacted`) are kept.
- `setAgentMcpServerOff` needs the `agentMcpServerUpdates` environment capability. Without it, the whole list is
  written from settings read immediately before.
- Writes are disabled while disconnected or stale, sent once and never replayed. An unanswered write is reported as
  uncertain; reading again shows whether it landed.

## Not covered

Adding, editing and removing servers, importing from agents, per-project servers, HTTP sign-in from this screen and
turning a server off from a thread notice.
