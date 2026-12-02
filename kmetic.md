# kmetic — design record

**Status:** design record for a second, smaller, opinionated agent built on the
same kernel as kmet. Not implemented. This file records the decisions made so
far and the questions still open; it is not a task list for this repository.

The one-line version: **a server-first agent whose only model-facing tool is
`eval`, whose extensions are trusted plugin rows, and whose engine is a fork of
kmet's, not a dependency on kmet's app.**

## 1. Position

| | kmet | kmetic |
|---|---|---|
| Front end | TUI first, in process | server first; TUI, web and GUI are clients |
| Model surface | many tool rows | one tool: `eval` |
| Extensions | SCI-isolated extension host, ABI, manifests | plain plugins (srce rows), no sandbox |
| Composition | profiles/bundles/patches, generated catalog | one row vector + bundle vectors |
| Theming | theme registry | none; fixed styling |
| Process model | TUI process, RPC/server are modes | one daemon; every front end attaches; many sessions across directories |

kmetic is not a kmet profile. The ownership model, the protocol and the tool
surface differ enough that a profile would fight the app.

## 2. Shape

- **The server is the engine and a multi-workspace daemon.** One process owns a
  session registry, agents, jobs and plugins. Sessions live in different
  directories; the server is not tied to its startup cwd. Clients (TUI, web,
  GUI) speak one wire protocol and may attach to several sessions at once.
- **A session is the durable log; an agent is the live run.** One agent per
  session, **N attached clients**. The server serves many sessions concurrently;
  a session carries an agent only while it is live, and agents are created
  lazily. This is the deliberate departure from kmet's one-agent-per-connection
  server.
- **Three scopes, never confused:**
  - *process* — plugins, providers and credentials (one principal), the session
    index, process-wide defaults;
  - *session* — cwd, settings overlay, model, log, eval environment, jobs,
    subagents, approvals and the agent;
  - *connection* — the client id, its subscription set and UI state.
- **One model-facing tool: `eval`.** The verb table, not a tool schema, is the
  model's API.
- **Everything above the kernel is a plugin row.** The process entry, the
  plugin resolver/composer, the srce kernel and the shared whole-project
  libraries are the fixed point; the session store, agents, loop, eval, MCP,
  verbs, modes and transports are rows. The
  built-ins are the **default bundle**: the same row shape, resolver, mount,
  lifecycle, config and guard as a third-party bundle, with no `:builtin?` flag
  or separate table.
- **MCP is a bundled plugin**, not a special extension: a row providing the
  `:mcp` service, with its tools exposed as eval sources/verbs.
- **Subagents and background tasks are eval verb families**, not tools.

## 3. Non-goals

- No extension host, per-extension SCI context, capability map, `extension.edn`,
  allowed-namespace ABI, or `kmet.loader` dependency. Extensions are plugin
  bundles.
- No theme system. No keybinding-manager abstraction beyond the TUI's needs.
- No kmet profiles/bundles/patches or generated catalog in v1. A plugin bundle
  is a vector of rows; composition is that vector.
- No remote bind before process-level isolation. Loopback plus a token first.
- No multi-user principals in v1.
- No second registry beside srce services. No row flag or service key without a
  reader.
- No copying of `kmet.host.*` / `kmet.net.*`, `kmet.mcp.*`, `kmet.ai.*`,
  `kmet.srce.*`, `kmet.tui.*` or `kmet.tk.*`; depend on the whole projects.
- No reuse of `kmet.ui.*`; its TUI is bound to in-process app services.

## 4. Dependency posture

A repository is the unit tools.deps resolves. kmetic can reference **whole
projects only**, never a module inside the kmet repo (a subdirectory coordinate
would couple kmetic to kmet's history; do not use it).

### Depend on (whole projects)

| project | role |
|---|---|
| `kmet/srce` | the ctx kernel: services, inject, fibers, effects, events |
| `kmet/host` | files, processes, EDN store, concurrency |
| `kmet/net` | HTTP, JSON, SSE, JSON-RPC, OAuth, JWT |
| `kmet/ai` | providers, auth, models, message and usage contracts |
| `kmet/mcp` | MCP client, auth and transports, used by the bundled `:mcp` plugin |
| `kmet/tui` | TUI components/renderer, used by the TUI client |
| `kmet/tk` | Tk backend, used by the GUI client |

`kmet/loader` is not a dependency: there are no SCI extension contexts and no
hot-loaded artifacts. Eval uses SCI directly.

### Fork (copy) the engine

The engine is copied from a recorded kmet SHA and renamed to `kmetic.*`. It is a
fork, not a dependency. The engine is packaged as bundled plugins, not as a
privileged core: each copied subsystem becomes a row in the default bundle and
mounts through the same composer as a future extension.

- `events.clj`, `wire.clj`, `agents.clj` — event vocabulary and live handles.
- `session/*` — log, store, listing, context, tree, stats; add `:seq` and a
  format version.
- `loop/*` and `loop.clj` — message, state, completion, driver, stages; collapse
  tool execution to the one eval tool.
- `eval.clj` + `eval/*` and `tools/{script.cljc,bash_executor.clj,bash_output.clj}`
  — the sandbox, verbs and output ring. **Trim the surface**: no full
  sources/libraries/persistence/patch stack in v1.
- `sandbox.clj`, `llm.clj`, `model_resolver.clj`, `retry.clj`, `loop_guard.clj`.
- `system_prompt.clj`/`prompts.clj` — trimmed to the resources kmetic actually
  ships.
- `compaction/*` — keep the queue/stage. Choose `vcc` or a smaller
  summarizer before copying; `vcc.clj` alone is 1.9k.
- `modes/rpc.clj` — reuse the EDN line transport discipline, not the command
  set; the protocol is new.

Do **not** copy `kmet.app.extensions.*` (~4.7k source, ~3.6k tests),
`kmet.extension` (559), profiles/presets/catalog, `config_schema` or the world
loader.

### Extractions (done)

The whole-project extraction has landed in kmet: `kmet.host` and `kmet.net`
are separate projects over the kernel, `kmet.ai` sits on them, and `kmet.mcp`
and `kmet.sklop` moved as well. kmet now pins each of them by revision; only
`kmet/app` remains a module in the kmet repository.

Start kmetic against those revisions; dev uses sibling `../host`, `../net` and
`../ai` checkouts. The extraction updated root `deps.edn` pins and `:dev`
roots, `bb.edn` paths, `modules.edn`, the five extension `bb.edn` files,
`:jolt/build :embed`, and `tasks/kmet/tasks/build.cljc`'s
`external-src-markers` (a missing marker makes `bb dist` ship a binary that
cannot resolve the library). Keep those checks when kmetic pins the projects.

## 5. Composition and plugins

### Rows

Composition is a literal vector mounted by a small `mount!` over srce — not
kmet's profiles/bundles/patches language. A row is:

```clojure
{:id :tool/eval                 ; stable, namespaced, the patch surface
 :plugin kmetic.eval/plugin     ; a var: srce plugin {:name ... :apply ...}
 :config {...}}
```

The default composition is the default bundle plus installed bundles, mounted
by the same composer. The entry may choose the default bundle and the required
row ids; it does not construct feature rows or branch on a row's origin.

`inject` is the dependency system; row order is not. A child ctx can mount its
own rows (per-agent plugins), but a child cannot shadow a service an ancestor
provides — the kernel refuses a second provider on the chain.

### Plugin = row, bundle = distribution

A plugin is the lifecycle unit; a bundle is a plain vector of rows installed
under one name. A built-in feature and a future extension are the same kind:
the former is in the default bundle, the latter in an installed bundle.

```clojure
(ns my.ext
  (:require [my.ext.mcp :as mcp]
            [my.ext.verbs :as verbs]))

(defn plugins
  [{:keys [servers verbs] :as _config}]
  [{:id :my/mcp   :plugin mcp/plugin   :config {:servers servers}}
   {:id :my/verbs :plugin verbs/plugin :config {:enabled verbs}}])
```

- Install names `my.ext/plugins` plus config; the composer expands the bundle.
  The default bundle is installed the same way from the shipped classpath.
- There is no separate built-in table and no `:builtin?` flag. The default
  bundle and a third-party bundle mount through one mount function; only the
  source location differs.
- A bundle of one is normal. Make the bundle the contract from day one.
- Split a bundle when lifetimes differ, config is independently useful, or a
  row is useful alone.
- Keep one plugin when the parts share state and are never useful apart. A
  private back-channel between rows means it was one plugin.
- Install is atomic (unwind mounted rows on failure); composition is granular
  afterward (remove/patch one row, bundled or not); boot is tolerant (an
  inactive row is reported, the server keeps serving). Required rows are boot
  policy declared by the embedding entry, not a plugin flag.
- **Plugins extend the interpreter, not the tool schema.** They contribute eval
  verbs/sources, services, modes, MCP servers and jobs — never a model-facing
  tool.
- Plugin UI is data: `:notice`/`:status`/`:custom` protocol events with a
  generic text/EDN rendering. Clients never load plugin code.

### Trust

There is no plugin sandbox. Shipping or installing a bundle is the trust
boundary for the default bundle and a future extension alike; execution is not.
The eval sandbox protects against model-written code, not plugin authors.

Operational rules:

- Bind `*out*`/`*err*` away from the protocol stream around plugin load/mount.
- Ban `System/exit` in plugin sources (source guard in plugin repos).
- Contain a failing plugin to its row/fiber; report inactive rows.
- Document that plugins must not block the server's writer thread.
- A plugin can still take the process down. That is what privileged code means.

### Plugin API

The stable surface is **`kmetic.plugin`**: the plugin shape, service keys and
protocols, the public event vocabulary, plugin UI data, and eval-source/verb
registration. The default bundle and future extensions share it; there is no
builtin-only require path. It is not the loop, session or config
implementation.

- Bundled plugins are the contract's first consumers. If one needs an app
  internal the contract does not expose, add the seam to `kmetic.plugin`; do not
  grant the bundled plugin an exemption.
- `kmetic.plugin` is a separate source root with no app dependency from v1, so
  extracting it as a whole project for out-of-tree bundles is mechanical. Do
  that extraction before the first external bundle ships; the repo guard
  enforces the contract until then.
- No compatibility shims. Pre-1.0, a break is a break and in-repo consumers move
  in the same change.

### Plugin catalog (proposed v1)

The default bundle is split by lifetime. The entry selects the bundle and the
required row ids; it does not know feature names.

| scope | row | provides |
|---|---|---|
| process | `:logger` | `:logger` |
| process | `:config` | `:config` — trusted settings, credentials, model catalog, session root |
| process | `:events` | `:events` — the public event vocabulary |
| process | `:session-store` | `:sessionPersistence` — append-only EDN storage |
| process | `:sessions` | `:sessions` — log, index and listing |
| process | `:agents` | `:agents` — live handles, one per session |
| process | `:llm` | `:llm` — provider-neutral requests |
| process | `:mcp` | `:mcp` — one client per server config; per-session view still open |
| process | `:protocol` | wire records, commands, replay and gap reporting |
| process | `:server/stdio`, `:server/socket` | transport/mode rows; the entry selects one |
| process | `:auth` | token and connection authentication |
| session | `:session-runtime` | submissions, lifecycle and idle reaping; survives agent recreation |
| session | `:agent-loop` | `:agentLoop` — one run at a time; owns the state machine |
| session | `:compaction` | summary queue/stage; implementation still a choice |
| session | `:prompt` | system prompt and its resources |
| session | `:permissions` | the policy for verb calls |
| session | `:approvals` | approval delivery; the connection owns the ask channel |
| session | `:eval` | the session-lifetime SCI environment; a cache, not durable state |
| session | `:eval/sources` | the source registry plugins contribute verbs to |
| session | `:tool/eval` | the one model-facing tool |
| session | `:tasks` | process job manager and output ring |
| session | `:subagents` | LLM job manager and child-session lifecycle |

Eval sources are separate plugins because their dependencies and lifetimes
differ: `:source/files`, `:source/bash`, `:source/mcp`, `:source/agents`,
`:source/tasks` and `:source/help`. Each contributes a family of verbs with
arglists, help text and an approval class; use one source plugin per family,
not one plugin per verb. A source whose service is absent is inactive and
reported, not fatal.

The scope split is load-bearing: `:eval`, `:permissions`, `:tasks`,
`:subagents` and `:session-runtime` are session rows, not agent rows, so agent
reaping cannot take the eval environment or job ownership with it. The eval
environment is still only a session-lifetime cache: a restart or session
eviction starts fresh and emits `:eval-reset`; there is no automatic replay or
value snapshot.

The fixed point is the entry, resolver/composer, kernel and shared libraries.
MCP servers are external processes, not plugins; clients are not server
plugins. v1 has no generic tool registry — `:tool/eval` is the only tool row,
and everything else model-facing is an eval source.

Deferred or optional: `:resources`/`:skills`, `:ui/bridge`, and additional
`:llm` provider adapters.

### Plugin installer

External bundles are installed **before startup**; the server never resolves
dependencies. A package is a directory or jar with an install descriptor and
its sources or jars:

```text
my-ext/
  plugin.edn
  src/            or lib/*.jar
```

`plugin.edn` is packaging data, not an extension ABI:

```clojure
{:id my.ext
 :version "0.1.0"
 :bundle my.ext/plugins
 :source {:type :local :path "../my-ext"} ; or {:type :git :url "..." :sha "..."}
 :deps {org.clojure/data.json {:mvn/version "2.5.2"}}
 :hosts #{:bb :jvm :jolt}
 :min-kmetic "0.1.0"}
```

The installer resolves `:deps` with the host's tools.deps, writes an atomic
`~/.kmetic/plugins/plugins.lock.edn` with the enabled bundles, their config and
the resolved classpath, and starts the server with that classpath on the next
launch. The CLI is `kmetic plugin install`, `remove`, `list` and `update`; a
source is a local directory, jar or git URL plus SHA. Install, update and
remove require a restart; there is no hot load.

- Resolve all enabled plugins together, against kmetic's own dependency pins.
  One shared classpath means conflicting versions are refused, not silently
  ordered. A plugin needing another version of a core library must shade it or
  be rejected.
- Validate by requiring the `:bundle` var in a short-lived process with the
  resolved classpath. A failed validation leaves the previous install intact.
- Check `:hosts`; a plugin that cannot run on the current host is refused at
  install time, so the lock only contains bundles that can load here.
- `plugin.edn` is not `extension.edn`: it carries no allowed-namespace map, no
  SCI context and no runtime ABI. The bundle is still plain plugin rows.
- Installation is the trust boundary. Dependencies and plugin code run in
  process; there is no sandbox or per-plugin classloader.

The default bundled set is embedded. External bundles are appended to the same
composition as installed bundles; the installer only supplies their classpath
and metadata.

### Agent loop

The `:agent-loop` row owns one explicit state machine. The phases are not
separate plugin rows: cancellation, retries, queue drain and settlement need a
single owner. Policy stages stay plugins.

```text
:idle        -> :preparing      prompt, steer or follow-up accepted
:preparing   -> :requesting     prompt and context ready
:requesting  -> :streaming      response starts streaming
:requesting  -> :tooling        non-streamed response with eval calls
:requesting  -> :settling       non-streamed final response
:requesting  -> :retry-wait     transient error, retry budget left
:requesting  -> :compacting     context overflow
:requesting  -> :error          terminal error
:streaming   -> :tooling        eval calls to execute
:streaming   -> :settling       final response, no calls
:streaming   -> :retry-wait     transient error, retry budget left
:streaming   -> :compacting     context overflow
:streaming   -> :error          terminal error
:tooling     -> :preparing      another turn in the same run
:tooling     -> :settling       no further calls
:settling    -> :idle           settled; follow-up queue empty
:settling    -> :preparing      follow-up queued
:retry-wait  -> :requesting     backoff elapsed
:compacting  -> :requesting     compaction delivered
:compacting  -> :error          compaction failed
any          -> :aborted        cancellation
any          -> :error          terminal error
:aborted     -> :preparing      next prompt after abort
:error       -> :preparing      next prompt after error
```

A transition is a pure function:

```clojure
(defn transition [state event]
  [next-state effects])
```

Effects are executed by the loop plugin: `:emit`, `:append`, `:request`,
`:execute-eval`, `:compact`, `:sleep`, `:abort`. Protocol events
(`:turn-start`, `:message-*`, `:agent-settled`) are effects of transitions, not
states.

The loop reads `:loop-guard`, `:retry-policy` and `:compaction` once when a run
starts. Those policies are plugin services; they may answer retry, guard or
compaction questions, but they do not own states or add transitions. A plugin
that needs a different loop replaces the `:agent-loop` row; it does not
mount a phase.

Run-level state is pinned: a reload affects the next run, not the current one.
The machine is internal to the loop plugin; `kmetic.plugin` exposes the policy
services and boundary events, not mutable loop state. Hooks run at declared
boundaries (before request, after response, before/after eval, before settle),
not between arbitrary states.

Migration is a refactor, not a rewrite: extract the branches of `run-turn!` and
`run-attempt!` into transitions, keep the existing side-effect functions as the
effect executor, and test the transition table plus cancellation, retry and
compaction paths.

## 6. Eval as the only tool

The verb table is the API. Each verb carries arglists, help text and an approval
class in one place (workspace-local vs. network/outside-cwd); `(help)` and the eval manifest are generated from it.
Otherwise the model cannot discover what it can call.

Initial verb families:

- files: read/write/edit/glob/grep (reuse the sandbox file ops; do not rebuild).
- `bash`/`sh`/process control.
- `mcp/*`: search, describe, call, status.
- `agent/*`: spawn, prompt, wait, result, list, kill.
- `task/*`: spawn, output, wait, kill, list.
- `help`.

Rules:

- Do not port the full kmet eval surface (7.3k LOC and its top churn sink).
  Ship the session-lifetime environment, help, result ring, files and bash
  first. No durable eval definitions, automatic replay or value cache in v1.
- Eval state survives idle agent reaping but not session eviction or server
  restart. A fresh environment emits `:eval-reset`; the model re-runs code
  explicitly. The session log is a transcript, not an environment.
- Results stream: `emit` and form values interleave; keep the result ring and
  the output spill. Both are session-lifetime, not durable.
- The SCI context is the model-code boundary. Process isolation is the next
  tier and waits on a measured need or a second consumer.
- `eval` is not a tool with a giant schema; it is an interpreter with verbs.
  Tool discovery moves into `(help)` and the system prompt.

## 7. MCP, bundled

- A bundled `:mcp` plugin providing the service, with one client per server
  config (lazy connect, health, OAuth, status), stdio and Streamable
  HTTP/SSE.
- The model sees MCP through eval verbs (`mcp/search`, `mcp/describe`,
  `mcp/call`), not through per-tool schemas. Discovery stays in the
  interpreter.
- Reuse `kmet.mcp` (client, auth, transports); do not copy the
  mcp-adapter extension.
- MCP servers are external processes, not plugins; a plugin may contribute
  server config, but the client is part of the bundled plugin set.

## 8. Subagents

- `agent/spawn` returns an id immediately; `agent/prompt`, `agent/wait`,
  `agent/result`, `agent/kill`, `agent/list`.
- A child agent runs on a child ctx with its own model, tool/verb subset and
  session file. The child cannot shadow an ancestor service; it can provide
  rows an ancestor does not. A child inherits the session's cwd unless it is
  given an explicit override.
- Only the final result (or a compact card) enters the parent's context by
  default. Child token streams go to clients as `:subagent/*` events.
- Blocking `wait` inside the parent's eval is acceptable v1; an async default
  waits for a measured need.

## 9. Background tasks

- `task/spawn` returns an id; `task/output`, `task/wait`, `task/kill`,
  `task/list`.
- Tasks run in the session's cwd and are owned by the session; disposing the
  session disposes its jobs. Output lives in an in-memory ring; start/exit
  facts go to the session log.
- The session owns disposal. On restart a process is `:lost`; do not fake
  recovery.
- Subagents and tasks share the registry/lifecycle shape, not one
  representation: an agent is an LLM job, a task is a process job.

## 10. Protocol

**Write `PROTOCOL.md` before the first subsystem.** It is the product contract,
and it is what lets three clients exist without three semantics.

Decisions:

1. **Ownership:** a session has one agent and one durable log; clients attach
   to sessions, not to the process. The server owns every run. Prompts for one
   session are serialized; different sessions run concurrently. Steering and
   follow-up queue per session as in kmet.
2. **Multi-session, one connection.** A connection may attach to N sessions
   across N directories. Every command names its `:session`; every record
   carries `:session`. `list-sessions {:cwd?}` returns id, cwd, title (stored or
   derived from the first prompt), model, updated-at and `:running?`;
   `create-session {:cwd, :model?, :config?, :session-dir?}` refuses a directory
   that does not exist; `attach {:session id :since seq}` replays then goes
   live; `detach` drops the subscription without touching the agent.
3. **Lazy agents.** A session exists as a log; the agent is created by the
   first prompt/steer, not by attach. Idle reaping disposes an idle agent and
   keeps the log; a run in flight is never reaped. The next prompt recreates
   the agent from the log and header. A run keeps going when every client
   detaches — the log is authoritative.
4. **Cursor:** every record carries a per-session monotonic `:seq`; entries
   carry stable ids. Replay is per session; reconnect must be boring.
5. **Backpressure:** a bounded per-connection queue; drop oldest and emit
   `:stream-gap`; replay is authoritative, so a gap is recoverable.
6. **Approvals:** broadcast to clients attached to that session; the first
   answer wins; the answer carries the client id. With no attached client the
   default is deny with a recorded reason — never an unbounded wait.
7. **Settlement:** a command failure is a response; a run failure is
   `:agent-settled :outcome :error`. Accepted is not completed.
8. **Stdout is protocol only.** Diagnostics go to stderr. No `println` in the
   engine or plugins.
9. **Session tree:** fork, branch and switch are session commands. `attach`
   replays the active branch; a branch move appends a session-tree entry and
   invalidates the prior cursor, so the client reattaches.
10. **One agent per session also means one writer:** events are emitted from the
    engine, never from a client.

Protocol conformance tests drive the server with a fake model and a fake client;
every client must pass them. Do not let the TUI define the protocol by accident.

## 11. Session storage

- Append-only EDN log per session, one entry per line, as kmet already does.
- One user-level sessions root by default (`~/.kmetic/sessions`). A server may
  set `:session-dir`, and `create-session` may override it per session, to use a
  project-local store. The header records the id and `:cwd`, so listing spans
  workspaces and any client can attach to any session.
- A session's cwd is fixed at creation in v1; moving a session between
  directories is not a supported operation.
- The header carries a **format version from v1** and its `:cwd`; no migration
  machinery.
- Add `:seq` and stable entry ids for client replay.
- No second store. Jobs, subagents and approvals are events.
- Eval definitions are not stored. The environment is a session-lifetime
  cache; a restart or eviction starts fresh and reports `:eval-reset`.
- **The process cwd is not a session cwd.** Every path in the engine resolves
  from the session's `:cwd` — files, bash, eval, project settings, context
  files. Nothing reads `user.dir` or calls `fs/cwd` as a fallback.
- An abrupt exit loses nothing already appended; a crash during a tool call is
  an open attempt, not a phantom delivery.

## 12. Clients

Order matters:

1. **TUI** over the wire — prompt, transcript, cancel, approval, reconnect.
   Reuse `kmet.tui` components; write the renderers and the client fresh. Never
   reuse `kmet.ui.tui`.
2. **Web** — thin client, read + prompt first; only after the event contract
   survives a second renderer. Loopback + token until process isolation.
3. **tk GUI** — same protocol, no engine changes.

A client's state is per attachment: one TUI can show several sessions (tabs)
and one connection can carry several attachments. Do not bind a client process
to one session.

One binary with subcommands is the nicest distribution: `kmetic` serves by
default, `kmetic tui`/`web`/`gui` attach, and a client may auto-spawn a server
when none is listening. On Termux, prefer a host with unix sockets (BB/JVM) for
the server; Jolt supports them from 0.8.32, and older Jolt falls back to TCP
loopback.

## 13. Build order

| step | deliverable | acceptance |
|---|---|---|
| 0 | `PROTOCOL.md` + conformance skeleton | a fake client replays a fake run |
| 1 | `kmet/host` and `kmet/net` extracted and pinned (done) | three hosts green; kmet `bb dist` |
| 2 | `kmet/ai` extracted against the host/net revisions (done) | self-contained guard; catalogs move |
| 3 | kmetic skeleton: `kmetic.plugin`, default bundle, plugin mount, eval, session, stdio | prompt → eval → response headless; the default bundle and a conformance bundle mount through one composer, with no builtin-only branch |
| 4 | server: socket, auth, session registry, lazy agents, multi-attach | two sessions in two directories run concurrently; attach replays each independently; reconnect mid-run; gap recovery |
| 5 | TUI client | real transcript over the wire; approval round-trip |
| 6 | tasks, then subagents | ids, output rings, kill, lost-on-restart |
| 7 | MCP bundled | lazy connect, OAuth, verbs, `/mcp`-style status |
| 8 | web, then tk | same conformance suite |
| 9 | side-by-side benchmark | `scripts/bench` on eval-heavy tasks |

Steps 1–2 are complete at HEAD; the table keeps them as the extraction record.

## 14. Guards and budgets

- **File/CC budget from commit one**: no source file over ~500 LOC, no function
  over CC 10. kmet is paying for this guard at 90k SLOC; it is free at 5k.
- **Require guard**: every `kmet.*` require is a whole-project prefix
  (`kmet.srce.*`, `kmet.host.*` / `kmet.net.*`, `kmet.mcp.*`, `kmet.ai.*`,
  `kmet.tui.*`, `kmet.tk.*`); any `kmet.app.*` or `kmet.ui.*` fails. Bundled
  plugins follow the same rule: `kmetic.plugin` plus shared whole projects,
  never an app internal. Rename the fork to `kmetic.*` so the guard is trivial.
- **Plugin contract test**: a conformance bundle uses only `kmetic.plugin`,
  and the default bundle passes the same test. A guard rejects a `:builtin?`
  flag, a second builtin table, or a feature-name branch in the entry.
- **Protocol conformance test**: a fake client and a fake model, independent of
  the TUI.
- **Generated docs**: protocol reference and row/service map generated; hand
  prose only for invariants and decisions.
- **Cwd guard**: no engine source reads `user.dir`/`fs/cwd`; every path comes
  from the session. A test runs two sessions in different directories and
  asserts each tool call resolves in its own tree.
- **Session format version** checked by a test.
- No warnings: lint and format are gates, not suggestions.

## 15. Size targets

| piece | target |
|---|---|
| server + bundled engine plugins (trimmed) | 12–18k LOC |
| TUI client | 3–5k |
| web client | 2–3k |
| GUI client | 2–3k |

A subsystem that pushes past its budget earns a module or waits for its second
consumer.

## 16. Open questions

1. **`kmetic/plugin` extraction** — the bundled plugins are its first consumers,
   so the facade and guard exist from v1; extract it as a whole project before
   the first out-of-tree bundle ships.
2. **Plugin API contents** — service keys and protocols, event vocabulary,
   eval-source/verb registration and plugin UI data. It must cover what the
   default bundle needs; a missing seam is an API gap, not a builtin exemption.
3. **Compaction** — keep the feature. Copy kmet's queue/stage with `vcc`, or
   write a smaller summarizer; the implementation choice is still open.
4. **Approval routing** — broadcast/first-wins is the default; whether the
   initiating client gets a veto or a timeout is undecided.
5. **Subagent execution** — blocking `wait` in v1; whether spawn should stream
   into the parent transcript or only return on demand.
6. **Web isolation** — the web client is the point where a local tool becomes a
   network service; decide the process-isolation tier before exposing it.
7. **Catalog ownership** — the ai project owns generation and the committed
   catalogs; kmet/kmetic keep only the runtime user-cache path.
8. **Config** — one EDN file + env + flags, parsed in one place; the exact
   schema is v1 work.
9. **Hot reload** — `require :reload` + dispose/reapply is possible without the
   extension host; whether it is a feature or a dev-only trick is open.
10. **MCP sharing** — one client per server config shared across sessions, or a
    client per session; which settings are process-wide vs. per-cwd.
11. **Session directory policy** — global root with `:cwd` in the header is the
    default; whether a project-local `.kmetic/sessions` should win when present.
12. **Plugin renderers** — recommend no: plugins emit data events, clients render
    generically.

## 17. Relationship to kmet

**Keep from kmet:** the srce kernel and the row model; the design-record habit
(including a "Not doing" section); the test gates and changed-file loop; the
append-only session log; the eval sandbox and result ring; `kmet.host`,
`kmet.net`, `kmet.mcp` and `kmet.ai` as whole projects.

**Drop:** the extension host and ABI, the loader dependency, kmet's
profiles/bundles/patches/catalog, themes, the god files, and the assumption that
the front end is the engine.

**Fork hygiene:** record the source SHA in `FORK.md`, list the copied
namespaces, and cherry-pick behavior fixes only. If a subsystem later proves
shared by kmet and kmetic, extract it from the simpler side as a whole project —
after the second consumer exists, not before.

## 18. The one-sentence test

If a proposed feature needs a second registry, an ABI allow-list, a manifest, a
tool schema, or a client that knows engine internals, it is wrong for kmetic:
the answer is a row, an eval verb, or a protocol event.
