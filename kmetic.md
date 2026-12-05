# kmetic — architecture change record

**Status:** codename for a set of architecture changes to kmet. It is not a
product, repository, namespace or fork. Everything lands in this repository;
there is no `kmetic.*` namespace and no second app. The name is retired once
the changes land.

**Supersedes:** the earlier fork proposal in this file — a second, smaller
agent with one eval tool, no loader, a copied engine and a new repository.
That proposal is rejected. This file now records the evolution of kmet.

## 1. Position

The changes are:

- keep the existing tools and their model-facing schemas;
- keep the loader and the extension install protocol;
- give extensions full access to app Clojure namespaces;
- make `kmet.extension` the recommended authoring ABI, not an enforced boundary;
- make the session the durable unit and the agent the live unit;
- let many clients attach to one session;
- decouple the UI at the protocol level, in process first and remotely later;
- make the agent loop's turn and attempt dispatch explicit and owned by one row;
- keep one mount and lifecycle model: everything is a plugin.

| | current | target |
|---|---|---|
| Product | one kmet app | one kmet app; kmetic is a codename |
| Front end | TUI first, in process | engine and session server first; TUI is a client, in process initially |
| Model surface | tool rows | unchanged: tool rows |
| Extensions | loader contexts with an allowed-namespace gate | loader contexts with full app access; recommended `kmet.extension` |
| Composition | profiles, bundles, patches, catalog | unchanged |
| Client boundary | direct service calls | EDN protocol; in-process transport first |

The one-line version: **kmet grows a session-owned server and a
protocol-decoupled client, keeps its tools and extension install protocol, and
treats extensions as trusted plugins with a recommended ABI.**

## 2. Fixed points

- The srce kernel: one ctx tree, services by key, `inject`, fibers, effects and
  declared event modes.
- `host`, `net`, `ai`, `mcp`, `tui`, `tk`, `loader` and `sklop` remain whole
  projects. No copies, no subdirectory coordinates, no second implementation.
- Tools, profiles, bundles, patches, the generated catalog and the extension
  install, discovery and hot-reload path remain.
- The model-code eval sandbox remains. Extension trust is a separate decision;
  do not weaken the sandbox because extensions are trusted.
- One app and one entry. The architecture changes land in `kmet.app.*`,
  `kmet.ui.*` and the existing modules.

## 3. Loader and extension access

**Decision:** the loader remains the artifact, dependency and hot-reload layer.
It is not a security boundary. Extensions have full access to app Clojure
namespaces.

- Every `kmet.*` namespace is reachable by reference from an extension. The
  extension host does not install an allow-list or a deny-list.
- The install protocol stays: manifests, artifact discovery, per-extension
  `deps.edn`, loader selection, `:ext/<id>` rows and hot reload. Only the
  access policy changes.
- The host resolves a `kmet.*` require on demand through a dynamic delegate that
  shares the host namespace's vars by reference, so vars, protocols and records
  keep their identity. Do not pre-enumerate app namespaces: a fixed share list
  is a whitelist under another name.
- Share namespace interns, not only public vars. Clojure privacy is not a
  security boundary; `defn-` is not a gate.
- The scope is app Clojure namespaces. Java classes, third-party libraries and
  host interop stay on the loader's existing path. This is not native host
  equivalence.
- Each extension still gets its own loader context: its namespaces, `deps.edn`
  artifacts and jars are extension-owned and released on unload. Host
  namespaces are shared, not copied and not released.
- The policy is the same on the SCI and Jolt backends. One trusted-access test
  requires an app internal and calls it on every supported backend.
- The loader project keeps `allow` and `deny` for other consumers. The kmet
  extension host uses neither.

Consequences:

- An extension may require `kmet.app.*`, `kmet.ui.*`, the extension host and any
  other app namespace.
- The dependency direction is one-way: app code does not require extension
  namespaces.
- There is no source guard, namespace blacklist or capability map. Installing
  an extension is trusting it.

## 4. Recommended ABI: `kmet.extension`

**Decision:** `kmet.extension` is the recommended authoring surface. It is not
enforced, not a stability gate and not a second extension mechanism.

**Naming:** the facade stays `kmet.extension`. `kmet.srce.core` already owns
the plugin vocabulary (`defplugin`, `plugin!`, `:inject`, `:provide`); a
separate `kmet.plugin` namespace would suggest a second plugin mechanism.
Plugin maps stay plain data (or `srce/defplugin`); the facade adds the missing
service helper.

It documents and wraps the stable authoring path:

- the plugin and bundle shape, including `:rows` and their ownership;
- service keys and protocols, including `provide!` with an ancestor scope;
- the public event vocabulary and subscription helpers;
- tool, command, skill, prompt and hook registration;
- eval sources and verbs;
- UI data records, not widget code.

Rules:

- Internals are available; the ABI is the stable path, not the only path.
- In-repo extensions may use the `kmet.extension` facade; a bundled extension
  may use internals. It does not get an enforcement exemption because there is
  no enforcement.
- A demo or conformance extension uses only `kmet.extension` to prove the surface
  exists. It is not a gate for third-party extensions.
- `kmet.extension` is the one documented extension-authoring namespace. The
  facade is extended in place with `provide!`, while the kernel's
  `kmet.srce.core` keeps the plugin vocabulary; the runtime namespaces under
  `kmet.app.extensions.*` remain implementation.
- Pre-1.0, the recommended ABI may break. In-repo consumers move in the same
  change. Internals may break without notice.

## 5. Trust and lifecycle

Installing or shipping an extension is executing trusted code.

- There is no extension sandbox. An extension can block the writer thread,
  mutate globals, leak threads or kill the process.
- Recommended author rules, not enforced checks: do not call `System/exit`; do
  not block the server writer; use `kmet.host.concurrent/spawn` for background
  work; bind `*out*` and `*err*` away from a protocol stream around plugin load
  and mount; put diagnostics on stderr.
- Unload unwinds everything registered through the extension's fiber and
  effects: rows, services, registrations, listeners and resources. It cannot
  undo arbitrary host mutations, unmanaged threads, `alter-var-root`, values
  placed in global atoms, or rows mounted outside the extension's effects.
- A `shutdown` and reload are best-effort for such extensions. A restart is the
  reliable reset.
- A provider disposer records a service change and the kernel re-evaluates its
  dependents. Decide and test what a permanent unload does to a required
  dependent: leave it pending for a reload, or report that a restart is
  required. Do not leave an unbounded wait.

## 6. Composition and plugins

**Decision:** the existing composition model stays. There is no second
registry, no second loader and no builtin-only table.

- A row names a plugin source and config. Built-ins are rows. An installed
  extension is an `:ext/<id>` row whose plugin owns the extension's lifetime.
- An extension remains one lifecycle row. Its plugin may mount child rows or
  register capabilities through effects. Do not expand an extension into
  per-capability root rows in v1; that would require bootless catalog metadata
  and a new ownership model. If a capability needs independent patchability,
  promote it to a row in a later change.
- The default bundle and extension rows mount through the same mount and
  lifecycle. There is no `:builtin?` flag.
- An extension row may provide an app-wide service from its own subtree with
  `provide!` and an ancestor target. The provider effect stays on the
  extension's fiber; siblings see the service. A second provider of the same
  name is refused; replacement is a composition patch, not a shadow.
- `everything is a plugin` means one mount and lifecycle model, not that every
  registration must be a separate row. The extension lifecycle row is a
  plugin, and its internals use rows, services and effects or the recommended
  ABI.

## 7. Session, agent and server

**Decision:** a session is the durable unit; an agent is the live run. The
engine and its session registry are the server. The TUI is a client even when
it runs in the same process.

- One session has one durable log and at most one live agent. Many clients may
  attach to the same session.
- The server serves many sessions concurrently. Sessions may live in different
  directories; the server is not tied to its startup cwd.
- Three scopes stay distinct: process (plugins, providers, credentials, session
  index), session (cwd, settings overlay, model, log, eval environment, jobs,
  agent) and connection (client id, attachments, UI state).
- An agent is created lazily by the first prompt or steer. `attach` replays the
  log and goes live; it does not create an agent. Idle reaping disposes an idle
  agent and keeps the log. A run in flight is never reaped. A run continues
  when every client detaches; the log is authoritative.
- Every session command names its session and every record for a session
  carries it. A connection may attach to N sessions. `list-sessions` spans workspaces;
  `create-session` names a cwd and refuses a directory that does not exist;
  `detach` drops the subscription without touching the agent.
- Prompts for one session are serialized; different sessions run concurrently.
  One agent per session also means one writer: events are emitted from the
  engine, never from a client.
- Every run event record carries a per-session monotonic `:seq`; entries carry
  stable ids.
  `attach` with a cursor replays then goes live. Reconnect must be boring. A
  session move (rekey or merge) starts a new stream: `:seq` restarts and the
  server emits `:stream-gap` with `:reset? true`; the client drops its cursor
  and resyncs from the log (`get-session`), as it does after a process restart.
- A per-connection queue is bounded. Drop the oldest record and emit
  `:stream-gap`; replay is authoritative, so a gap is recoverable.
- Approvals are broadcast to clients attached to that session. The first answer
  wins and carries the client id. With no attached client the default is deny
  with a recorded reason; never wait unbounded.
- A command failure is a response; a run failure is a settled event with an
  error outcome. Accepted is not completed.
- Stdout is protocol only when a stream is the transport. Diagnostics go to
  stderr. The in-process transport follows the same record discipline.
- Session tree operations are session commands. `attach` replays the active
  branch; a branch move appends a tree entry and invalidates the prior cursor,
  so the client reattaches.
- Keep the append-only EDN session log and the existing session directory
  layout. Add a format version and `:seq`; no migration machinery. No second
  store: jobs, subagents and approvals are events.
- The process cwd is not a session cwd. Files, bash, eval, project settings and
  context files resolve from the session's `:cwd`. Nothing reads `user.dir` or
  calls `fs/cwd` as a fallback.
- Protocol conformance tests drive the server with a fake model and a fake
  client. Every client, including the in-process TUI client, passes them. Do
  not let the TUI define the protocol by accident.

## 8. Agent loop as a state machine

**Decision:** the loop stays one row with two explicit dispatch levels, not a
flat agent-lifetime chart. The `:agent-loop` row owns the run and provides the
`:agentLoop` service. It is the only owner of cancellation, retries, queue drain
and settlement. The phases are states, not plugin rows.

- **Turn level.** `run-turn!` runs one request: drain steering, prepare the
  request, call the provider, and interpret the result as a tool batch or a
  final response. It returns `:continue` (another turn), `:settle` (a final
  response the inner loop settles unless a steer or cancel landed; a follow-up
  is drained by the attempt loop), or a terminal attempt outcome.
- **Attempt level.** `run-attempt!` loops turns until it returns one of
  `:settled`, `:error`, `:aborted`, `:retry` or `:overflow`.
  `attempt-routes` is the transition table: one handler per outcome, which runs
  the effect functions and returns `:again` or `:stop`.
- **Prompt scope.** The machine is prompt-scoped. `:idle`/`:preparing`, run
  claiming, queue ownership and submission live in the driver/runtime;
  `:streaming` is a UI status fed by provider callbacks, not a control state;
  `:aborted` and `:error` are terminal outcomes, not states with outgoing
  transitions.
- `:retry-policy`, `:loop-guard` and `:compaction` remain policy services. The
  loop reads them once when a run starts. A policy may answer a retry, guard or
  compaction question; it does not own a state or add a transition.
- A plugin that needs a different loop replaces the `:agent-loop` row. It does
  not mount a phase beside the existing loop.
- Run-level state is pinned. A reload affects the next run, not the run in
  flight. The machine is internal to the loop row; `kmet.extension` exposes policy
  services and boundary events, not mutable loop state.
- Hooks run at declared boundaries: before request, after response, before
  tool, after tool, before settle. They do not run between arbitrary states.
- In the session model, one run at a time belongs to one session and runs on
  that session's agent. The loop owns the run's queue and settlement. Different
  sessions run concurrently.

The loop's states are phases within one prompt:

```text
:requesting -> :tooling       response with tool calls
:requesting -> :requesting    steer landed while the final response finished
:requesting -> :settling      final response, non-retryable error, or guard
:requesting -> :retry-wait    transient error, retry budget left
:requesting -> :compacting    context overflow
:requesting -> done           cancelled
:tooling    -> :requesting    another turn in the same attempt
:tooling    -> :settling      finish-turn / turn-end settled the attempt
:retry-wait -> :requesting    backoff elapsed
:retry-wait -> done           cancelled during backoff
:compacting -> :requesting    compaction delivered
:compacting -> :settling      compaction failed; surface and run the settle check
:settling   -> :requesting    queued message or boundary continuation
:settling   -> done           pending flushes, settle boundary, :agent-settled
                              (on-done only after a settled outcome)
```

`attempt-routes` is the executable table for the attempt outcomes; `run-turn!`
is the total turn dispatcher. A handler may run effects; a separate pure
interpreter is not required, because the decisions depend on tool execution,
boundaries, compaction and cancellation. The effects are the existing
operations: `:emit`, `:append`, `:request`, `:execute-tools`, `:compact`,
`:sleep`, `:abort` and the queue drain. Protocol events such as `:turn-start`,
the message and tool events and `:agent-settled` are effects, not states.

Migration is incremental: the two dispatchers exist; the remaining work is to
keep their outcome sets closed and tested, not to flatten them into an
agent-lifetime chart. A new phase that needs to be a row is a replacement of
the `:agent-loop` row, not a fourth dispatcher.

## 9. Protocol-decoupled UI

**Decision:** the UI boundary is the protocol. It is in process now; the same
records go over a socket later.

- Commands and records are EDN maps. The in-process transport is an adapter,
  not a shortcut: no engine objects, atoms, functions or records cross it.
- The TUI mounts a client row. It may require the client API and `kmet.tui.*`;
  it must not require `kmet.app.session.runtime`, `:agents`, `:sessions` or other
  engine internals. Add a require guard.
- Reuse `kmet.tui.*` components and the renderers that are data-in and UI-out.
  Move engine-facing reads and mutations behind protocol commands. Do not
  rewrite the widget library.
- The first protocol covers session lifecycle, prompt, steer, follow-up, abort,
  transcript and entries replay, tools and approvals, model and thinking
  settings, resources and commands, and the session tree. Features that remain
  in process only must be listed explicitly; remote clients are a documented
  subset until the protocol covers them.
- Extension UI is protocol data: notices, status and custom records that a
  client renders generically. Direct `kmet.ui.*` access or widget mounting is
  allowed by full app access but is local-only; it will not work on a remote
  client. `kmet.extension` recommends the data path.
- Built-in tool renderers live on the client. An extension-contributed renderer
  is local-only or becomes data; it cannot be shipped to a remote client.
- Test that every protocol record round-trips as EDN. This is the guard that
  makes the later socket transport a transport swap.

## 10. Tools, MCP, subagents and tasks

- The tool layer stays: one record per tool, the `:tools` registry, exposure,
  permissions and approvals. The engine executes tools; the client renders
  their events. No tool surface is removed or replaced by a single eval tool.
- `eval` remains one tool among the others. The eval sandbox and result ring
  keep their current behavior.
- MCP stays as it is: a client/service plus its tool or eval-source surface. It
  is not a special extension-host rewrite.
- Existing subagent and background-task features remain. If they are moved to
  the session-owned model, they use the same registry and lifecycle shape; an
  agent is an LLM job and a task is a process job. They are not part of the
  first migration unless needed.

## 11. Non-goals

- No second product, repository, app or `kmetic.*` namespace. No copied engine.
- No eval-only model surface. The tools stay.
- No removal of the loader, extension install protocol or hot reload.
- No extension whitelist, blacklist, sandbox or enforced ABI.
- No second registry, second loader or second extension mechanism.
- No remote bind before process isolation. Loopback plus token first.
- No multi-user principals in v1.
- No removal of themes or the existing composition catalog.
- No per-capability extension rows in v1.
- No rewrite of the TUI widget library; only the client boundary and the
  engine-facing reads move.

## 12. Migration order

The critical path is `0 -> 3 -> 5 -> 6`. Steps 1, 2 and 4 can run alongside 3.

| Step | Delivers | Done when |
|---|---|---|
| 0. Protocol skeleton | This record, the protocol shape, a fake model and a fake client | A fake client replays a fake run; every command and record is EDN |
| 1. Loader policy | Dynamic host delegate; no `allow` or `deny` in the extension host; docs updated | An extension requires an app internal, calls it and unloads cleanly on both SCI and Jolt; no fixed app-namespace share list |
| 2. `kmet.extension` | Recommended authoring facade, demo conformance extension, docs | The demo uses only the recommended surface; one documented authoring namespace; third parties are not gated |
| 3. Session-owned agents | Session-keyed runtime, `attach`/`detach`, lazy creation, idle reaping, `:seq` replay, approval routing | Two sessions in two directories run concurrently; attach replays; detach leaves the run alive; reconnect mid-run; gap recovery; first approval wins |
| 4. Loop dispatch | Attempt outcome table and turn dispatcher documented and guarded; prompt-scoped phases, no agent-lifetime chart | Every attempt outcome routes; the turn `:continue`/`:settle` contract is explicit; cancellation, retry, compaction and queue drain match the current loop |
| 5. In-process transport and TUI client | Client row, EDN transport, require guard, protocol coverage, extension UI data, client-side tool renderers | TUI has no engine requires; every protocol record round-trips as EDN; the client passes the conformance suite |
| 6. Socket transport | The same records over a socket; web and tk clients follow | The same conformance suite passes over the socket; remote clients are a documented subset |
| 7. Subagents and background tasks | Session-owned subagents and process jobs, if needed | IDs, output rings, kill and session disposal; a restart reports `:lost`, never fake recovery |

Steps 1, 2 and 4 can proceed in parallel with 3. The protocol, the loader policy
and the loop refactor do not depend on each other.

Deliberately not in this plan: an enforced ABI, eval-only tools, extension row
expansion, remote bind before process isolation, a second registry or loader,
and a rewrite of the TUI widget library.

## 13. Guards and tests

- The existing module dependency guard, lint, format and `bb slop` stay.
- A protocol round-trip test: every command and record is EDN.
- A client require guard: the TUI client has no engine requires.
- A cwd guard: two sessions in two directories resolve every path in their own
  tree.
- A session format version test.
- A loop dispatch test: every attempt outcome routes and an unknown outcome
  throws; the turn `:continue`/`:settle` contract, `:agent-end`, `on-done`
  and `:agent-settled` ordering hold; cancellation, retry, compaction and
  queue drain keep the current outcomes.
- A no-phase-rows check: cancellation, retry, compaction and settlement stay
  inside the loop row; policy stages are services.
- A trusted-access test: an extension requires an app internal, calls it, and
  unloads cleanly.
- A no-policy test: the extension host installs neither `allow` nor `deny` and
  has no fixed app-namespace share list.
- A conformance test with a fake model and a fake client for attach, replay,
  reconnect, gap recovery, concurrent sessions and approval routing.
- A no-second-registry review check: any proposal that adds a registry, loader
  or extension mechanism is rejected or folded into the existing service.

There is no LOC target. kmet keeps its complexity budget; this change is not a
smaller rewrite.

## 14. Open questions

1. **Protocol coverage.** Which TUI features remain local-only in the first
   in-process client, and which must be protocol commands before remote is
   useful? The goal is that remote is a documented subset, not a surprise.
2. **Extension UI.** Data-only is the recommendation. Direct widget mounting is
   allowed by full access but local-only. Confirm that third-party extensions
   accept that remote parity is not guaranteed.
3. **Permanent unload of a service provider.** Leave required dependents
   pending for a reload, or report `:restart-required`? Test both the reload and
   the permanent-removal path.
4. **Extension row expansion.** One `:ext/<id>` lifecycle row in v1. Revisit
   per-capability rows only if patchability or catalog needs them.
5. **Remote isolation.** The socket transport is loopback plus token until a
   process-isolation tier exists. The web client is the point where a local
   tool becomes a network service.
6. **Subagents and background tasks.** Whether the existing features move to
   session-owned agents in the first pass or wait for a second consumer.
7. **Loader delegate performance.** Sharing app namespaces lazily by reference
   should be cheap; measure extension load and reload before adding caching
   beyond the loader's memoized links.

## 15. Relationship to the old proposal

The old kmetic design proposed a second, smaller agent: one eval tool, trusted
plugins with no loader, a copied engine, a new repository, profiles and catalog
dropped, and a 12–18k LOC target. That is not this change.

Kept from the old proposal: the server-first ownership model, session-owned
agents, many clients, lazy agents, the explicit agent-loop turn/attempt
dispatch, protocol-decoupled clients, trusted plugins and UI as data.

Rejected: the fork, the new repository and namespace, the eval-only tool
surface, dropping the loader and install protocol, dropping profiles and the
catalog, the size target, and the enforced ABI. kmetic is only the codename for
the architecture changes that remain.

## 16. The one-sentence test

If a change needs a second product, a second registry, a second loader, an
enforced ABI, a per-phase loop plugin, or a client that reads engine internals,
it is wrong for this change. The answer is a row, a service, an effect, a protocol record, or the
recommended `kmet.extension` path.
