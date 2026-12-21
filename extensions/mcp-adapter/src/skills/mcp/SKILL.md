---
name: mcp
description: Access MCP (Model Context Protocol) servers through kmet's mcp gateway tool or the `ext.mcp` eval source. Use when the user asks to work with MCP servers, MCP tools, or when you need tools from servers like filesystem, chrome-devtools, notion, or any other configured MCP server.
---

# MCP access via the `mcp` proxy, `codemode`, or `ext.mcp`

kmet talks to MCP servers through one lazy `mcp` proxy tool (~200 tokens)
instead of registering every server tool in your context. Servers are
configured in `~/.kmet/agent/mcp.edn` (global; the agent dir —
`KMET_CODING_AGENT_DIR` moves it) and `.kmet/mcp.edn`
(project) — see the mcp-adapter README for the full config reference.

## Workflow: discover → call

Never guess tool names. Discover first (reads the local cache, no server
spawn):

1. **Discover (model)** — `tool_search` ranks cached MCP tools by name,
   description, parameters and configured server keywords, and loads every
   match for the next call as a direct tool with its schema.
2. **Discover (eval)** — `(help :mcp)` lists cached `mcp/<name>` verbs,
   `(help "screenshot")` ranks them, and `(help 'mcp/name)` shows the
   description and input parameters.
3. **Status / list** — `mcp({})` shows servers, states and tool counts;
   `mcp({ server: "name" })` lists one server's tools; `/mcp search <q>`
   is the operator search command.
4. **Call** — call the loaded/direct tool directly, or route by name through
   `mcp({ tool: "chrome_devtools_take_screenshot", args: { format: "png" } })`.
   Servers connect lazily on first use — the first call may take a moment
   to spawn the server process. `args` is a JSON object; a JSON string is
   also accepted.

Also: `mcp({ connect: "name" })` connects now (+ refreshes metadata),
`mcp({ disconnect: "name" })` stops a server process.

## Direct tools (opt-in)

Servers with `:direct-tools true` (or a tool name list) in `mcp.edn`
register their tools directly as `server_toolname` — call them like normal
tools without the proxy. They register from cached metadata, so no server
spawns at startup. The `MCP_DIRECT_TOOLS` env var (`server1,server2`, or
`__none__` to disable all) overrides the config for the session.

`includeTools`/`excludeTools` globs on a server (`["server_*"]`) filter
which of its tools register as direct tools; `exposeResources: false`
disables the `read_<resource>` direct tools that are registered for the
server's MCP resources by default. Server `searchKeywords`
(`{"server_*" ["screenshot" "capture"]}`) boost `tool_search`, eval help and `/mcp search` ranking.

## Scripted MCP calls — with the `codemode` tool

MCP tools are contributed to kmet's builtin `codemode` sandbox, so several
MCP calls run in one request — loop, filter, chain, or fan out — and only
the script's output enters the conversation. The sandbox is Clojure with
the tools bridge — on babashka a full babashka surface, on other hosts the
require-able clojure.* vocabulary — and has no `mcpScript` (the old
separate runtime retired into this engine):

```clojure
;; discovery: the cached MCP catalog is in the script's tool surface
(tools/list)                          ;; [{:name :description :parameters} ...]
(tools/describe "chrome_devtools_take_screenshot")
;; → {:name :description :parameters}   (never :execute)

;; call: every tools/call returns a promise — deref it, branch on :is-error
@(tools/call "chrome_devtools_take_screenshot" {:format "png"})
;; → the tool's own result map {:content "..." :is-error false :details ...}

;; fan out: start calls before derefing any of them
(let [a (tools/call "server_a_query" {:q "x"})
      b (tools/call "server_b_query" {:q "y"})]
  (core/emit (:content @a))
  (core/emit (:content @b)))
```

- MCP tools appear by their prefixed names (`server_toolname`) from the
  metadata cache — the first call connects lazily, and failure backoff,
  auth and the output guard match the `mcp` proxy. Servers whose
  resources are URI templates also appear: `read_<name>` with the
  template's `{var}` placeholders as parameters. A server that has
  never been connected has no cache entry yet, so connect it once
  (`mcp({connect: "name"})`) before scripting it.
- Report results with `(core/emit value)`: it prints one compact result and
  returns `nil`. `core/emit` is the curated channel; emitted text and form
  values are interleaved in order, and stdout/stderr are captured but not
  returned.
- `timeout` (seconds; omit or 0 = no deadline, like bash) bounds the whole
  script; calls still in
  flight appear in `:details :calls` as `incomplete` with their elapsed
  time, and `:details :elapsed-ms` reports the measured total. Progress
  notifications stream into the output while a call runs.
- For discovery use `tool_search`, `/mcp search`, or filter `(tools/list)` locally.
- A name claimed by two servers is absent from the surface (the default
  `:tool-prefix :server` keeps names unique).
- MCP tools are always contributed to codemode for enabled servers;
  disable a server (or don't enable `codemode`) to keep them out of scripts.

## Eval-only MCP — the `ext.mcp` source

When `eval` is the only tool (or you prefer a persistent sandbox), the
adapter registers the cached MCP catalog as verbs, mirroring codemode's
MCP tools:

```clojure
;; every cached tool is a verb, named exactly as in codemode
(mcp/chrome_devtools_take_screenshot {:format "png"})
;; → {:content "..." :is-error false :details ...}; branch on :is-error

;; dynamic/name-based helper and generic discovery
(mcp/call "chrome_devtools_take_screenshot" {:format "png"})
(mcp/call "server_tool" args {:server "name"}) ; disambiguate/lazy-connect
(help :mcp)                                   ; every cached verb
(help "screenshot")                           ; ranked search over verbs
(help 'mcp/chrome_devtools_take_screenshot)   ; description + parameters
```

All cached tools appear as `mcp/<assigned-name>` verbs in `(help :mcp)`,
whether or not they are enabled as direct tools; `(help "query")` ranks
them (including configured `searchKeywords`) and `(help 'mcp/name)` shows
their input parameters. Calls lazy-connect on
first use and carry the eval call's cancel signal; lifecycle stays in
`/mcp connect|disconnect` and the background reaper/session shutdown. The
functions are synchronous — no promise and no `@` — unlike `codemode`'s
promise-based `tools/call`.

## Prompts → slash commands

Every prompt a server advertises becomes a `/mcp__<server>__<prompt>`
command (from cached metadata, so they exist before any connect).
Arguments map positionally or by name, bash-style quoting supported:

    /mcp__demo__brief day=today "important tasks"

Missing required arguments produce a usage message; the prompt result is
sent into the conversation as a user message. `/mcp prompts` lists all
prompt commands.

## Commands

- `/mcp` — status; `/mcp search <q>`; `/mcp list [server]`; `/mcp prompts`
- `/mcp connect|disconnect <server>`
- `/mcp enable|disable <server>` — writes `.kmet/mcp.edn`; `/reload` to apply
- `/mcp refresh` — reload the EDN config without restarting
- `/mcp auth <server>` / `/mcp logout <server>` — OAuth login/logout for
  HTTP servers (PKCE loopback or device flow)
- `/mcp setup` — interactive panel: add a known server, add a custom
  server, import host configs, scaffold the project config
- `/mcp import` — headless host-config adoption (Cursor/Claude/Codex/
  opencode/windsurf/vscode mcp.json into `.kmet/mcp.edn`)

## Notes

- Discovery reads the metadata cache only (no server spawn): `tool_search`,
  eval help and `/mcp search`.
- A server that adds or removes tools mid-session sends
  `notifications/tools/list_changed`; the adapter re-lists and resyncs
  on its own — no `/mcp connect` needed.
- After a connect failure, the next use reconnects automatically.
- Servers idle past `:idle-timeout` minutes (settings, default 10; 0
  disables; `:keep-alive` servers never reap) are disconnected by a
  background reaper.
- Large tool results are truncated at 50 KiB / 2000 lines by default and
  the full text is spilled to a temp file; tune with settings
  `:output-guard {:max-bytes .. :max-lines ..}` or disable with
  `:output-guard false` (env kill switch `MCP_OUTPUT_GUARD=0`).
- OAuth tokens are stored in the OS keyring when available (macOS
  `security`, Linux `secret-tool`, Windows Credential Manager), else
  plaintext in the agent dir at `mcp-oauth.edn` (0600). Settings
  `:token-storage :keyring | :file | :auto` (default `:auto`); env
  `MCP_TOKEN_STORAGE` overrides.
- MCP config is **trusted code execution**: stdio servers run whatever
  `:command` you configure.
