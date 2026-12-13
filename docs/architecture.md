# kmet developer guide

This file is the contributor's map: the package layout, the composition data,
the service catalog, the layering rules and the workflow.
Implementation-specific references live beside their namespaces rather than in
the user-facing `docs/` directory: see
[`tui.md`](https://github.com/kmetia/tui/blob/master/src/kmet/tui/tui.md),
[`loader.md`](https://github.com/kmetia/loader/blob/master/src/kmet/loader/loader.md),
[`srce.md`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md),
[`modules/app/src/kmet/extension.md`](../modules/app/src/kmet/extension.md), and
[`pi-alignment.md`](pi-alignment.md). The generated composition catalog is
[`composition.md`](composition.md); the app's design record — the open seams,
the limits that shipped and the options declined — is
[`modules/app/src/kmet/design.md`](../modules/app/src/kmet/design.md); this file
is the current map. Temporary analysis notes (`perf.md`, `upstream-bugs.md`,
`tcl.md`) remain at the repository root by convention.

## Project structure

```
modules/
└── app/    — the application + its TUI front end   (kmet.app.*, kmet.ui.*)
```

`modules.edn` is the workspace manifest: it lists the app module and the
extra source roots, and the tasks read it instead of repeating the paths
(`kmet.tasks.modules`). The loader, reakt, hikap, srce, tk, tui, host, net, mcp,
ai and sklop are the exceptions: `kmet.loader.*`, `kmet.reakt.*`, `kmet.hikap.*`,
`kmet.srce.*`, `kmet.tk.*`, `kmet.tui.*`, `kmet.host.*`, `kmet.net.*`,
`kmet.mcp.*`, `kmet.ai.*` and `kmet.sklop.*` are separate projects, pinned in
`deps.edn` (host, net, ai and sklop through the app dependency; mcp as a root
edge; tk in the `:jvm` alias) and checked out as `../loader`, `../reakt`,
`../hikap`, `../srce`, `../tk`, `../tui`, `../host`, `../net`, `../mcp`, `../ai`
and `../sklop` in dev.

`app` is the one module with two prefixes: its business tree is `kmet.app.*`,
and `kmet.ui.*` is the TUI front end that merged into it (it was the `ui`
module). The external projects own one prefix each (`kmet.host.*`, `kmet.net.*`,
`kmet.mcp.*`, `kmet.ai.*`, `kmet.sklop.*`).

Ranks are the manifest's layering guard (`kmet.test-module-deps`):
`app` is the only workspace module (rank 4), and a *namespace* may require only
a file in a strictly lower-ranked module. The external `kmet.loader.*`,
`kmet.reakt.*`, `kmet.hikap.*`, `kmet.srce.*`, `kmet.tk.*`, `kmet.tui.*`,
`kmet.host.*`, `kmet.net.*`, `kmet.mcp.*`, `kmet.ai.*` and `kmet.sklop.*`
libraries are pinned below it. A leaf that both the app's business code and the
components read therefore lives in `host` (or `net` when it is a wire/auth
boundary), never in either of them. The exception is `kmet.app.libs.*`:
app-domain helpers that extensions also need and that stay app-ranked for the
guard (§ Layer boundaries). Extensions load it on demand through their own ns
forms (all loaded `kmet.*` namespaces are reachable by reference; see
`extension.md` § allowed namespaces).
Themes are the TUI's now: `kmet.tui.theme` is loaded by the TUI row and read by
the widgets and extensions, while app business code no longer reaches it.

The guard holds the declaration in both directions: every module its `src`
requires must be in the module's `deps.edn`, and nothing may be there that
`src` does not use — a module's `:deps` is its src edge list, module edges and
third-party libraries alike. A table (`lib-namespaces`) maps each library to
the namespaces it provides, so a library required without a declaration and a
declaration nothing requires both fail; two are host-provided and exempt from
the floor — `org.babashka/ffi` (the JVM's standalone FFI, added by the `:jvm`
alias; babashka and Jolt supply their own) and `org.babashka/sci` (the
loader's caller-supplied backend artifact, loader.md §6.5). A library pinned
in more than one manifest must carry the same coordinate everywhere, which
keeps the repeated pins from drifting. The app's external module edges
(`kmet/host`, `kmet/net`, `kmet/ai`, `kmet/sklop`) are checked in the same
table, so a require without a declaration and a declaration nothing requires
both fail. Test-only libraries belong to the test
project (`deps.edn`'s `:dev` alias; babashka bundles the ones the suites use
and Jolt vendors them): a module `deps.edn` is a `:local/root` dependency, and
tools.deps never applies a dependency's aliases, so a test alias there could
not reach a test classpath. Test trees are still cross-cutting (the app's
tests require `tui` and the external libraries) and often point upward; the
classpath is their union, so they use libraries no module `deps.edn` declares.
The guard reads both hosts' reader branches, so a `#?(:jolt …)` require counts.

The extension contract sits above the app tree, beside it:
`modules/app/src/kmet/extension.clj` (`kmet.extension`) is the contract
namespace; the documented shared layers and the extension's declared host
requires are loaded from its own ns forms and shared by reference; every
loaded `kmet.*` namespace is reachable, and
`kmet.app.extensions` is its runtime.

### The app tree (`modules/app/src/kmet/app`)

One application, the only workspace module (rank 4), holding its front end.
Its parts, coarse to fine:

```
kmet/app/
├── core.clj            — the process entry: parse, compose a profile, boot it,
│                         run the mode row, report the exit code
├── jvm_main.clj        — the JVM artifact's AOT entry point (`:gen-class`)
├── maintenance.clj     — --list-models / --generate-models (the flags whose
│                         order matters), --version's printing
├── invocation.clj      — the invocation surface: patterns resolved against the
│                         catalog, the run flags applied to the loaded config
├── profiles.clj        — the committed table's reader and default profile
├── profiles.edn        — the built-in bundle + profile table
├── catalog.clj         — rows as cards (`--dump-config`)
├── composition_gen.clj — `docs/composition.md`'s generator
├── presets.clj         — a bundle mounted under one agent's child ctx
├── registries.clj      — the registry row plugins and the router (one handle
│                         per tag; `process-handle` is the published one)
├── registry.clj        — the handle itself (tag + name over an atom)
├── agents.clj          — the `:agents` service: the handle factory + ops
├── client.clj          — the in-process EDN client over `:sessionRegistry`;
│                         the TUI attaches through it and receives records
├── client/socket.clj   — the same connection value over a socket; the server
│                         row serves it and `socket_unix.clj` adds unix
├── client/stream.clj   — the receive side both clients share: bounded record
│                         ring, listener lane + gap, replay and reset-gap
│                         adoption
├── extensions/         — the extension host: core (the bound services, the
│                         api, the registry tags), context (per-extension SCI),
│                         libs (the bundled set), bundled.clj (artifact
│                         discovery), rows.clj (an `:ext/<id>` source),
│                         layers.clj (the ambient patch.edn layers), and the UI
│                         request/respond pair
├── libs/               — app-owned helpers shared with extensions (archive,
│                         clj-edit, clj-eval, edit-diff, host, nrepl, path,
│                         ranking, text); the shared set is
│                         self-contained
├── session/            — the log (core, store, listing, context, stats, tree,
│                         schema, export, backend), the runtime
│                         (`runtime.clj`: state, lifecycle, submission chain,
│                         queues, compaction, subscribers), the compaction
│                         queue and summary, the shared lifecycle, the
│                         session-keyed registry (`registry.clj`) and the EDN
│                         projections a client reads (`views.clj`)
├── sessions.clj        — the `:sessions` row (the log over its backend)
├── loop/               — the agent loop: message, state, completion,
│                         tool_exec, the stages, and `driver.clj`/`stages.clj`
├── compaction/         — the compaction row and stage
├── tools/              — tool, util, invoke, registry, bash (+executor,
│                         output), read, write, edit, codemode, eval, config, shell
├── modes/              — the mode rows: print, rpc, server (+ server_unix), out
├── protocol.clj        — the transport-neutral protocol shape: responses,
│                         parsing, UI records and the session stream's `:seq`
│                         contract
├── ui_port.clj         — extension UI capabilities that also write protocol
│                         records (RPC and the in-process TUI share it)
├── packages.clj, packages_cli.clj, git_packages.clj — package/resource
│                         resolution and the install/remove/update/list/config CLI
├── commands/           — the slash-command registry + the portable builtins
├── prompts.clj, skills.clj, skill_block.clj, system_prompt.clj — the resource
│                         registries and the prompt builder
├── events.clj, wire.clj, projections.clj — the event vocabulary, its wire
│                         projection, and the derived session state
├── permissions.clj     — the `:permissions` policy and `:approvals` seam
├── sandbox.clj         — the `:sandbox` realm a script's tool calls run in
├── eval.clj            — the `:eval` persistent script environment
├── llm.clj, ui.clj     — the `:llm` and `:ui` contracts
├── config.clj, config_schema.clj, project_context.clj — settings, their
│                         schema, and the project context
├── world.clj           — the process world: `load!` (catalogs, config,
│                         CLI flags) and the deferred `:world` row that mounts it
├── root.clj            — the one process-root atom and the publish rule
├── front_end.clj       — the front end's published surface
├── inspect.clj         — `/units` and the ctx-tree dump
├── model_resolver.clj  — model patterns → catalog ids
├── keybindings.clj, retry.clj, loop_guard.clj — the keybinding definitions
│                         and manager, and the loop's two stage leaves
└── version.clj         — the version string and the source-run marker
```

Each row names its own file (`sessions.clj`, `extensions.clj`, `agents.clj`,
`world.clj`, …): a row is a `srce` plugin whose `apply` provides its service,
and `registries.clj` is the router behind them. How the rows are composed is
§ Composition below; [`design.md`](../modules/app/src/kmet/design.md) keeps the
design record and the items that did not ship.

### The front end (`modules/app/src/kmet/ui`)

```
kmet/ui/
├── tui.clj             — the TUI provider + mode row (one artifact: the
│                         `:ui` surface and its `:mode` entry)
├── headless.clj        — the `:ui/headless` provider (the ABI's own answers)
├── client.clj          — the TUI's client seam: the only UI namespace that
│                         requires the engine runtime/lifecycle/events; it
│                         connects to `:client`, attaches the session and
│                         subscribes to its records. Stable state uses the
│                         client's `get-state` view; live state, session
│                         reads and mutations are commands. The in-process
│                         extension host stays local-only
├── shared.clj          — the helpers the front ends share
└── tui/
    ├── interactive/    — the interactive cluster: layout, turn, session admin,
    │                     builtins, state (CoreState), status, auth, resources,
    │                     the UI registry (ExtensionUIContext)
    ├── chat-history.clj, tool-execution.clj, bash-execution.clj — the
    │                     transcript and the tool/bash render paths
    ├── *_selector.clj, *_dialog.clj — model/auth/session/tree/fork/… pickers
    └── footer.clj, dock.clj, theme_controller.clj, *_block.clj
```

```
tasks/kmet/tasks/       — every bb-task implementation (a classpath root, not
                          part of the app): packagers (uberjar/dist/pack-extension),
                          the catalog generators, and the dev loop (changed,
                          test runner, clean, lint). Neither artifact carries
                          it — the uberjar walks src/, jolt embeds src/.
test/kmet/tasks/        — their tests
docs/examples/          — copyable, non-auto-loaded settings and complete theme EDN
```

The tree is a working map: update it in the same change that moves a
namespace, and keep detailed behavior in the topic documents listed in the
root `AGENTS.md` topic map.

## Composition

The app is assembled from EDN composition data, not code. `kmet/app/profiles.edn`
is the built-in table of **bundles** (reusable rows plus patches) and
**profiles** (the app entry: bundles stacked in order, then its own rows and
patches); `kmet.sklop.core` owns the row language and the mount primitives —
the language is data only, it never loads a plugin or reads a process value;
`kmet.app.profiles` owns the committed table, `kmet.app.catalog` the app's
source policy for cards, and `kmet.app.runtime` mounts the composed result and
owns boot/teardown; `kmet.app.core` is the entry. The generated catalog of
what the shipped profiles mount, rows and model-facing tool text included, is
[`composition.md`](composition.md) (`bb generate-catalog` / `bb check-catalog`;
`bb test-changed` runs the check, so a stale page cannot pass).

- A **row** names a plugin **source** — a var (`kmet.app.tools.bash/plugin`) for
  a built-in, or `:ext/<name>` for an installed extension, resolved by
  `kmet.app.extensions.rows` before composition — plus its config:
  `{:id :tool/bash :plugin kmet.app.tools.bash/plugin :config {}}`. `:id` is the
  identity a patch targets and `--dump-config` prints; it defaults to the
  plugin's `:name`. A built-in tool is a row, so the model's table is what the
  composition mounted and `{:id :tool/bash :remove true}` is how a profile (or a
  preset) runs without bash.
- A **patch** targets one row: `{:id … :config {…}}` deep-merges the row's
  config, `{:id … :remove true}` drops it, and an unknown `:id` that carries a
  `:plugin` inserts a row (positioned by `:after`/`:before`, else appended). A
  patch that names an unknown row without a plugin is an error, and so is a
  duplicate id across stacked layers — except in the two ambient layers, which
  compose leniently and drop such a patch with a warning. Configuration
  *values* deep-merge; composition does not.
- Layers apply in order: the built-in table < `~/.kmet/agent/patch.edn` <
  `.kmet/patch.edn` < `--patch FILE` (repeatable). `--dump-default-config`
  prints the built-in table alone, and `kmet plugins` edits the two ambient
  layers through `kmet.app.extensions.layers`. Before the composition is
  described, the entry drops from the two ambient layers any row or patch
  insert naming an `:ext/<id>` no installed extension answers to, and the
  remove or config patches that only targeted those rows — with a warning,
  saving the file — so a retired extension's row heals instead of failing the
  boot. A patch naming, or anchoring on, a row the composition does not have is
  dropped for that run with a warning and the file is left alone — the id may
  be a typo or a row from another version — but a `kmet plugins` save drops the
  remove and config patches among them, and a `--patch` file keeps failing,
  since it is not kmet's to edit. A profile still comes only from the
  built-in table: there is no named home
  profile and no project-shipped profile table. (dsh applies its home-level patch *after* the profile's own
  rows and has no project layer; kmet puts both ambient layers before the
  profile's own rows and the `--patch` files, the usual project-over-user
  order.)
- Four row keys are not composition data. `:mode true` marks the row the entry
  runs; `:prompt true` makes the command line's remaining arguments the mode's
  input (an empty one is a usage error); `:session-lifecycle true` says the mode
  resolves `-c`/`-r`/`--session` itself; `:defer true` says a generic boot must
  not mount the row. `:defer` exists for rows only the entry can mount: the
  process world is the one today, so `runtime/boot` returns it in `:deferred`,
  `run-mode` mounts it with the invocation before the mode, and `--dump-state`
  reports `deferred: :world` instead of reading the machine's settings.
- A **preset** mounts a bundle under one agent's child ctx.
  `:agents/create!`'s `:setup` seam is the mount point, a mode row names its
  presets in `:config` (`{:presets [:bundle/gated]}`, `:profile tui-ask`), and
  the rows must be active when the mount settles: a preset that composes but
  does not mount throws before the agent exists and unwinds what did mount.
- Extensions are composition-only: a run loads exactly the `:ext/<id>` rows its
  composition names (`kmet.app.world` loads none from settings), the row's
  config arrives as `(:config api)`, and `/reload` unmounts and remounts each
  mounted row's extension with the same config without re-reading the
  composition. An extension's own `:rows` mount as children of its fiber, so
  they provide into that ctx only; a preset refuses an `:ext/…` row, which is
  why an `:ext/…` row belongs to a root profile rather than an agent preset.

## Service catalog

The application is its services: one key per seam, one implementation per
scope. A plugin writes `inject [:tools]`, never `[:registries]`, so a per-agent
override is per-seam rather than all-or-nothing. A service value is mostly a map
of fns, so a malli schema could only assert `fn?`: the catalog entry plus one
contract test per service is the check that pays (plugin *config* is still
schema-validated at load). `test/kmet/test_service_keys.clj` parses this
table, so a literal `:inject`, `:provide`, `srce/get` or `srce/provide!` key
must appear here.

| Service | Value | Provider |
|---|---|---|
| `:world` | `{:config …}` — catalogs, models layer, settings and extension flags as loaded | `kmet.app.world/plugin` (`:defer`, root only) |
| `:llm` | `{:send-message (fn [opts])}` | `kmet.app.llm/plugin`; builtin `kmet.ai.llm/send-message` |
| `:tools` | a `Registry` handle (tag + name) | `kmet.app.registries/tools`; each tool row registers through it |
| `:commands` `:prompts` `:skills` | a `Registry` handle each | `kmet.app.registries/{commands,prompts,skills}` |
| `:resources` | `{:catalog :unavailable :available? :global-selected? :project-state :selected? :selected-names :enabled? :enabled-names :set-global! :set-project!}` — selection over the three registries plus the eval sandbox's externally supplied verbs (`:verbs`), read through the scoped `:resources` settings; `:unavailable` reports stored entries no provider offers, and `:set-global!` accepts `:inherit` to forget one | `kmet.app.resources/plugin` |
| `:events` | the event vocabulary registry | `kmet.app.events/plugin` |
| `:logger` | a logger fn `(fn [level & args])`; absent means silent | `kmet.app.debug/plugin` |
| `:system-prompt` | ordered sections assembled over `:skills`, filtered by the `:resources` selection | `kmet.app.system-prompt/plugin` |
| `:sessionPersistence` | `{:create! :load :paths :append! :entries :delete! :header}` | `kmet.app.session.backend/plugin` (EDNL files) |
| `:sessions` | the log over the backend, plus the id index | `kmet.app.sessions/plugin` |
| `:projections` | derived state over the log: inbox, boundaries, token meter | `kmet.app.projections/plugin` |
| `:agents` | live handles, the factory seam, the send/control surface | `kmet.app.agents/plugin` |
| `:client` | in-process EDN client: create/load/attach/detach, prompt/steer/follow-up/abort, state and entries, tools/resources/commands, model/thinking/run-option settings, prompt rebuilds, reload ops, session moves and imports, approvals, extension UI records and dialog request/respond | `kmet.app.client/plugin` |
| `:sessionRegistry` | session-keyed runtime: create/load/list, attach/detach, lazy agent creation, `:seq` replay, per-session approvals and extension UI request/respond, idle reaping | `kmet.app.session.registry/plugin` |
| `:agentLoop` | the driver; registers the `:agents` factory | `kmet.app.loop.driver/plugin` |
| `:retry-policy` `:loop-guard` | the loop's stages | `kmet.app.loop.stages/{retry-policy-row,loop-guard-row}` |
| `:compactor/llm` `:compactor/vcc` | compaction strategies (`{:prepare :summarize :supports-custom-instructions?}` plus optional `:available?`/`:continue-after-threshold-compact?`); the LLM one summarizes with the model, the VCC one deterministically | `kmet.app.compaction.llm/plugin`; `:compactor/vcc` is provided app-wide by the bundled VCC extension |
| `:compaction` | the compaction stage's operations over the injected compactors; selects `:compactor/vcc` when mounted and available, otherwise `:compactor/llm` | `kmet.app.compaction/plugin` |
| `:permissions` | `{:policy :remember!}` — the tool-call decision | `kmet.app.permissions/permissions`, per agent |
| `:approvals` | `{:ask!}` — the one `:ask` delivery seam | `kmet.app.permissions/approvals` at the root; the TUI and server rows supply their own |
| `:shell` `:sandbox` | the agent's shell options; the realm names a script's tool calls are blocked from | provided per agent by the agents factory; a preset row that mounts first wins |
| `:eval` | `{:eval! :drop! :move! :library :live :index :describe :manifest :sources :source-commands :failures :dispose!}` — the agent's persistent script environment over the global and cwd eval libraries, one per session; `:manifest` is the prompt listing that never builds an environment | provided per agent by the agents factory (`kmet.app.eval/value`); a preset row that mounts first wins |
| `:ui` | the capability service (`kmet.app.ui`) | `kmet.ui.headless/plugin`, `kmet.ui.tui/provider-plugin` |
| `:extensions` | no service: the row binds the host's services (registry handle, ctx, resource ops, owner sweep) and publishes `process-handle` | `kmet.app.extensions/plugin` |

The `:llm` value stays one operation: `kmet.app.llm/send-message` attaches the
app's convertToLlm (`kmet.app.loop.message/to-llm-messages`) to each request as
`:convert-to-llm`, so the conversion is the app's, `kmet.ai` is handed
provider-neutral messages after the context hook (pi's emitContext →
convertToLlm order), and a replacing row receives the option rather than having
to know the roles.

`:models`, `:config` and `:auth` stay libraries on purpose: the model catalog
is files, credentials are read before a ctx exists, and a provider is registered
with `register-model-provider!` — a registry concern, not the request.
`:workspace`/`:fs` need no service either (`kmet.app.libs.path` resolves against
`(:cwd ctx)` and the run binds `*cwd*`), and `:subprocess` is the tool layer's
own spawn.

The kernel's placement rule decides where a value can mount: a child ctx cannot
shadow a service its ancestor provides, so a per-agent value exists only where
nothing above provides one. `:permissions`, `:shell`, `:sandbox` and `:eval` are
per-agent for that reason, and `:bundle/minimal` deliberately carries no
`:permissions` row — a policy at the root would be every agent's policy
forever. `:approvals` is the mirror case: it belongs in the bundle at the root,
because asking is the front end's job and one process-wide seam, and its default
denies ("nobody can ask" is not "yes").

## Multi-session server mode

**An agent is a child context plus a handle.** The child ctx extends the ctx
`create!` was called with (the app ctx, or another agent's for a subagent),
inherits the root's services, and is the `[:app :agent/<id>]` line
`--dump-state` prints. The handle is the driver's: `:agents` never learns what a
turn, a session or a model is. `create!` is serialized and its `:setup` composes
the agent's world before the handle is published, so nothing observes a
half-built agent; a failing setup (or preset) rolls the child ctx back and
leaves no handle. `dispose!` takes the handle and nothing else — the handle is
the capability — aborts the live turn, drains the loop at the turn boundary and
then releases the ctx, so no caller observes a half-disposed agent.

The handle's ops are the front-end surface, measured from the front ends: the
send surface (`send!`, `steer!`, `follow-up!`, `inject!`, `cancel!`,
`when-idle`, `status`, `inbox`), the settings setters (`set-model!`,
`set-thinking-level!`, the cycles, `set-config!`, the tool/compaction/steering
switches) and the session lifecycle (`new-session!`, `resume-session!`,
`switch-session!`, `fork!`, `branch-session!`, `clone!`, `set-session-name!`,
`export-html!`). Readers stay accessors over the handle (`:agent`, `:config`,
`:cwd`, `:turn-running?`, the queue atoms); every mutator is a registry op, so
a front end never reaches the driver.

The **server** is the session runtime over a socket: accepting a connection
creates a protocol client over `:sessionRegistry`, not an agent. Its commands
are `kmet.app.protocol/client-commands` — the same table the in-process TUI
client uses — and its records are the registry's stamped stream plus
connection-scoped responses, so a remote client speaks one protocol. A
connection authenticates before it gets a client and brings its session
creation defaults (`:cwd`, `:config`, the run's overrides). Its writes are a
bounded per-connection lane that drops the **oldest** record and emits
`{:type :stream-gap :dropped n}`, so a client resyncs with `:get-state` instead
of silently losing a message. Closing a socket detaches the client; the run
stays alive, exactly as the registry's attach/detach rule says. Extension
dialogs route to the run's session with a deadline; output-only extension
channels stay headless. [`serve.md`](serve.md) is the connection rules.

The **session-keyed runtime** (`kmet.app.session.registry`, `:sessionRegistry`)
lets a session own its live agent, its `:seq` event stream, its approval
questions and its extension UI requests. A session move that lands on an
already-registered id merges into that entry and disposes its previous agent,
so one session keeps at most one live agent. Creating or loading a session does
not create an agent; the first send, submit or steer does, and `attach` only
subscribes and replays. Detaching leaves the run alive, and the reaper disposes
an idle unattached agent without touching the log. The runtime mounts in the
TUI and server profiles: the TUI adopts its resolved session through it, and
the server serves the same registry connection by connection. The socket row
serves this session transport; web and tk clients are the next renderers.

The TUI's attached client carries the session-state projection (`get-state`)
and the settings commands. Stable fields are cached on the engine handle and
invalidated by the records that can change them (`:model-select`,
`:thinking-level-select`, `:session-start`, `:stream-gap`) or by the mutation
that changes them, so a frame's repeated reads cost one request per change.
Session moves (new, fork, clone, resume/switch and branch), imports and the
system-prompt rebuild are protocol commands; the session reads that replay a
move are commands too. Extension dialogs use the client's `:ui-request`/
`:respond` pair. The in-process extension host (its context and runtime
functions) stays local-only by design: it is not EDN, and a remote client's
extension commands run in the engine with data records as their output. Live
state, prompt submission, event emission, extension-command execution,
context/bash appends, resource refresh/selection, active-tool prompt data,
session reads and entry labels are protocol commands.

## The event bus

One table. The listener table and the six non-awaiting dispatch modes are the
kernel's ([`srce.md`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md) §5);
`kmet.app.events` owns what a kernel must not know — the vocabulary and the
owner a registration carries — and `kmet.app.wire` the projection a headless
consumer reads. `events/on!` registers through `srce/on` with the registrant's
ctx, so a listener is an effect of the registering fiber and hears only its own
subtree, and `emit!` dispatches by the mode the event declares.

- The vocabulary is a **registry**, like `:commands`: a plugin's `:events` map
  is registered at mount under its owner, so a plugin's own events dispatch by
  their declaration and unloading sweeps them. `emit!` refuses a mode the kernel
  does not implement, and an emission must name a ctx.
- **One event, one dispatch.** `:agent-settled` is emitted once per prompt and
  carries the run's `:outcome`; the boundary modes are the declaration's job,
  not a second dispatcher.
- **Extension-only events are a vocabulary property** (`:public false`): the
  provider bridges and the `:session-before-*` hooks carry request payloads, the
  `Authorization` header and an abort atom, none of it EDN. `on-every` is the
  public stream and skips them.
- Hooks are host registrations, not a service (`:kmet/hook` in the registry
  handle); the extension ABI registers on the host's ctx like any other
  listener. A front end that needs data not on the stream extends the event, not
  the reader.

## Permissions and approvals

Approvals are a policy plus one delivery seam, not two request APIs.
`:permissions` decides, synchronously and per agent; `:approvals/ask!` is the
one place an `:ask` goes, and it owns its timeout and abort (the run's `:signal`
lets a dialog give up; the gate imposes no deadline). The TUI answers with its
dialog, the server answers later over the wire, headless answers with its
configured default, and `:ui/request!` stays the generic dialog channel.

The gate is the tool point's innermost `next` and runs **after** the extension
hooks, so a hook's argument rewrite is judged by the policy instead of slipping
past it — and a hook cannot rewrite what the policy already judged.
`codemode`'s bridge runs the same point with the run's checks, so a script's
inner `tools/call` is gated too, judged on the agent's ctx and not the sandbox
realm's. A policy that throws, or answers something that is not a verdict, is a
deny — the failure mode of an approval gate must never be allow. `:remember!` records an answer at `:once`, `:agent` or
`:workspace` scope in the memory the agent's ctx carries, which is what makes a
remote session usable without a prompt per call.

A tool call's events split at that seam: `:tool-execution-start` fires before
the chain (the call's block exists while the question is up), and
`:tool-execution-prepared` fires once the chain descended past the check, just
before the body runs — a front end starts the tool's elapsed timer there, so a
human's thinking time is not counted as the tool's. The TUI's ask shows the
call's own one-line title (`$ <command>`, the path) in the question, because
the transcript block behind the dialog can be scrolled out of the window,
keeps `app.tools.expand` live while the question waits, and answers a run
cancelled under the dialog with a deny rather than parking the run thread.

## Tools and the script sandbox

The eval sandbox is split by ownership: `core` holds the runtime verbs,
`clj` the structure verbs and `eval` the library API; all three are
system-owned. `codemode` alone mounts the `tools` bridge; `eval` has no
`tools` namespace and cannot call any tool. `user` is model-owned and
persisted; extension sources may contribute only to `ext.<id>`. A definition
in a system namespace is refused, and a definition in `ext.*` is live-only.

The tool layer is `kmet.app.tools.*`: one record per tool, mounted as a row
(`:tool/read`, `:tool/bash`, …) and dispatched through the `:tools` service. Two
things are worth knowing before changing a tool.

**Declared and callable are two derivations.** A tool record carries an
`:exposure` (`kmet.app.tools.tool`): `:direct` (the default) and `:model-only`
are declared while selected; `:deferred` is callable but declared only once
`tool_search` loads it; `:sandbox` (a contributed source's catalog) is callable
and never declared. `kmet.app.loop.state/declared-tools-for` builds the live
candidate set from the resources selection (`kmet.app.resources/enabled-names
:tool`, read live) and the loaded set; the selection is re-resolved on each read,
so a tool that mounts later defaults on under a modifier-only list, while a
plain list is absolute. Eval-only mode (`:eval-only`) wins over both the
persisted selection and the session override and leaves only `eval` enabled;
verbs are outside the tool layer and keep their own selection. `sync-tool-declarations!` records an explicit selection change and
`sync-resumed-declarations!` reconciles the recorded loadout before each
request; both append a `:tool-change` entry and its wire marker to the live
context. The request-time reconcile folds the context's markers, not the whole
branch, so a compaction that dropped them re-declares the current loadout, and
a change raised while a tool batch is executing is recorded at the next request
boundary — never between a call and its result.
`active-tools` returns the branch's recorded fold joined with the live records — name-sorted, because
past array-map size a map's order is hash order and a replay of the recorded
names must reproduce the array. A
`tool_search`-named tool is declared only while the selection can promote
something — a selected `:deferred` tool or any contributed `:sandbox` tool
(`kmet.app.tools.registry/promotable-tools`, the same derivation the search
itself ranks) — so a direct-only setup pays no schema for it and a selection
that excludes every selected deferred tool declares none; sandbox tools are not
selectable and cannot be excluded. The
bundled clojure and tree-sitter extensions are the shipped users of that: each
declares its family's entry point directly (`clojure_edit`,
`list_symbols`/`find_definition`) and contributes its refinements as one
`:deferred` source, so a default composition declares 6 schemas fewer and
announces the two sources instead. The clojure extension's edit-family tool records are
schema/render wrappers over the shared `kmet.app.libs.clj-edit` engine; the
extension's `:clj` eval source contributes the direct `clj/edit-form`,
`clj/replace-sexp` and `clj/paren-repair` verbs, and the same engine is
reachable through the `tools` bridge (`tools/clojure_edit`,
`tools/clojure_edit_replace_sexp`, `tools/clojure_paren_repair`) when the
extension is selected. Its `clojure_eval` tool is likewise a schema/render
wrapper: the evaluation path is `kmet.app.libs.clj-eval` over
`kmet.app.libs.nrepl`, which the `:clj` source exposes as `clj/nrepl-eval`.
The advertised set is a session fact. The selection mutation (`set-active-tools!`)
records the live selection with `sync-tool-declarations!`;
the loop reconciles the recorded loadout before every request with
`sync-resumed-declarations!`; a promotion uses the same resumed reconcile. Both
write the delta by value — name, description, parameters and constrained
sampling, never the runtime record.

`active-tools` folds those entries and joins each declaration with the live
registry for its runtime fields, so a resumed session replays what it was sent
rather than re-deriving it from a registry that may have changed: a recorded
tool the live registry no longer holds stays declared (an MCP server still
connecting), a tool this state watched unmount is removed while it stays gone
(a remount restores it unless the persisted selection excludes it), and an
extension tool registered after the record joins the next request. `:tool-load` entries
remain the promotion log, so disabling a loaded tool hides it without
forgetting the load. The VCC extension records a `session_recall` promotion on
`:session-compact` (a `:tool-load` entry); the selection still decides whether
it is declared, so the summary's recall note names a declared tool rather than
a discovery step. `callable-tool-names` is the other half — the selection
minus the `:model-only` tools.

**A tool change is a transcript message, not a rebuilt array.** Each
`:tool-change` entry projects to a wire-only `:role :tool-change` marker at its
recorded position (`session/context-messages`); the chat replay and export
still skip it (the tree keeps its compact `[tools: …]` line). The first marker
is the initial declaration the
top-level tools array carries; later markers ride in place. Anthropic models
with `:supports-mid-convo-system-messages` and
`:supports-mid-convo-tool-changes` declare the initial tools once, add a
deferred placeholder and the `inline-tools-2026-09-15` beta, hold a marker
until the next assistant message, and send later markers as `tool_addition` /
`tool_removal` blocks. Responses models use `additional_tools` items at the
marker's position (or a synthetic tool-search pair where only additions are
supported), and Kimi completions (`:deferred-tools-mode :kimi` or
`:supports-mid-convo-tool-additions`) emit a tool-bearing system message there.
Every request's message list therefore extends the previous one — the delta
sits where it was recorded, and the cached prefix survives. Every other wire
drops the markers and sends the current declared set top-level
(`kmet.ai.llm/send-message`), which is a fallback, not a regression. The
request-time reconcile folds the markers in the live context, not the whole
branch, so a compaction that drops them re-declares the current loadout. The
history is appended, never rewritten, so a resume or fork keeps what it
recorded.

**`tool_search`** (`kmet.app.tools.search`, the `:tool/tool_search` row) is the
tool that closes the loop: it ranks the searchable tools that are not declared
yet with `kmet.app.libs.ranking` — the same scorer `mcp search` reads the MCP cache
with — and loads every match, so the next request declares them. The ranker
document is the tool's description plus its parameter names and descriptions,
read through local `$ref`s into `$defs` (a definition nothing references is not
searchable). Its description is a constant (registering a source never
rewrites a cached schema)
and it is `:model-only`, because a script that could call it would change what
the model sees mid-script. A deferred source is announced to the model by one
appended `:custom-message` entry — its id and one line, written when the set or
a description changes (`state/sync-tool-sources-listing!`), never on a
promotion and never by rebuilding the leading system prompt (pi's appended
`mcp_servers` section; D7). The sync compares against the projected context,
not the append-only branch: prompt preparation keeps the listing in the context
compaction measures, and a successful compaction calls it again so a listing
the summary dropped (VCC omits generated custom types) is re-announced before
the next request (`state/sync-prompt-listings!`). The text is bounded (`session/context.clj`): a
description elides past 250 characters and the whole text at 4096, where the
descriptions shrink to share the room — every source stays listed, because being
listed is the point — and only the head lines outgrowing the room drops the last
sources into one `… N more sources` line, as pi's section does. A source is
announced only when at least one of its tools is selected, and the intro names
only the discovery paths the selection actually has — `codemode`
(`tools/list`) and/or `tool_search`; with neither, nothing is appended.

**One invocation pipeline.** `kmet.app.tools.invoke` is the only
chain → check → execute path:

- `tool-point` runs the call's around chain — `kmet.app.hooks/around` over the
  registered `:on-tool` hooks, first registered outermost, fail-closed — around
  the body. A hook that does not call `next` settles the call (nothing runs),
  and a `{:block true …}` result becomes the canonical blocked error;
- the permission check is the chain's innermost `next`, so the policy judges
  the arguments every hook settled on;
- `execute-tool-call` executes under the caller's worker bindings and turns a
  throwing tool into an error result.

The loop emits a call's start event sequentially and runs its chain and body on
its own worker, keeping the batch concurrent while every call's clock starts
with its own body; the `codemode` bridge runs the same point inside one worker
task and keeps its own promise and call trace. A scripted call therefore meets
the run's chain exactly as a loop batch does — and the policy judges it too —
while a hook still is not a sandbox (a script can shell out through
`babashka.process`).

**`codemode`** (`kmet.app.tools.codemode`, the `:tool/codemode` row) is
model-written Clojure in a per-call sandbox with the agent's tools bridged in.
*Why it exists*: a tool result is re-sent on every later turn, so its token
cost is paid repeatedly. Measured over the session logs at the time of the
change (689 `codemode` calls): 98% never touch the bridge — 628 `emit`, 342
`slurp`, 327 `sh`, 235 regular-expression, 0 `pmap`, 0 futures — and the 14
that do are all in kmet's own sessions: 8 one web fetch (a tool with no local
twin), 3 redundant `bash` calls, 3 bridge probes. The batch helper had one
probe and no real use, and is gone;
`scripts/bench/codemode_adoption.bb` reproduces the numbers.

- **The boundary is the ctx.** The loop hands every call the run's ctx as
  `:srce-ctx`; `codemode` replaces it with a `srce/isolate` **realm** of that
  ctx blocked for the names the agent's `:sandbox` value names (`:tools`,
  `:shell`, `:workspace` by default — `kmet.app.sandbox`). A tool a script
  calls cannot look the composition's services up from the ctx it was handed;
  what it may use — this call's tool surface, cwd, shell and skills — travels
  in the invocation's `:bindings`. The realm is per call and detached when the
  script returns.
- **Lifecycle.** One fresh SCI context per call, discarded on return. The
  host's `clojure.*`/`babashka.*` namespaces are copied in (public vars
  re-wrapped so macros survive), and the
  fixed bundled-extension set (`kmet.app.extensions.libs`) is shared by value
  the way an extension context gets it. Scripts pre-bind `fs`, `str`, `set`,
  `edn`, `walk`, `json` (`clojure.data.json`) and `p`
  (`babashka.process`), and `fetch` is the HTTP verb; the `kmet.host` and
  `kmet.net` ports stay available to extension contexts but are not
  require-able from a script. `:load-fn` refuses the rest, so requiring any other kmet
  namespace is the named boundary error. Classes are the host's whole table
  on bb, Jolt's modeled classes on Jolt, and an explicit
  `java.lang`/`java.io`/`java.util` subset on the JVM. A `def` in one call is
  invisible to the next (`eval` is the
  persistent-context counterpart below), and redefining an injected var stays
  call-local.
- **Dense text travels beside the code.** Both `eval` and `codemode` accept an
  optional `strings` map of name to exact text; `($ "name")` reads it inside
  the sandbox. Values arrive after JSON decoding and never pass through the
  Clojure reader, so file bodies, edit old/new text and shell scripts carrying
  backslashes, quotes or newlines avoid nested escaping. `$` is a core verb
  (also `core/$`), the map is call-local, and a kept eval definition sees the
  current call's map through the call state. A missing name lists the keys the
  call carries. JSON decoding keywordizes nested object keys, so the call
  boundary restores keyword names to their exact strings before validation;
  any other non-string name, and any non-string value, is refused.
- **Ordering.** The tool declares no execution mode, so its calls use the
  default parallel batch. `codemode` code is not part of eval's definition
  classifier: a script's top-level `def` is call-local, so the batch stays
  parallel. That classifier does not reach the bridge either: a script's own
  `tools/call` fan-out still runs concurrently and has no barrier.
- **The bridge.** `(tools/call name args)` returns a promise that settles with
  the record's verbatim result map (`{:content :is-error :details :truncation
  :images}`). Calls run on a shared process-wide pool (16 daemon workers) with
  no ordering guarantee between themselves, and a script's call to a tool that
  declares `:sequential` is not a barrier — that classifier belongs to the
  loop's own batches. There is no batch helper: a script starts the calls it
  wants and derefs the promises. Three conveniences sit on that same dispatch,
  never beside it: `(tools/call! name args)` is the call derefed, with a failed
  result promoted to a throw (a script that cannot continue stops, and the
  trace still names the call); one var per active tool
  (`@(tools/read {:path "x"})`, for names the reader keeps whole — a name it
  would take apart keeps `call` as its handle); and the result readers
  `tools/ok?`, `tools/text` and `tools/error`. The namespace's own names
  (`call`, `call!`, `list`, `describe`, the readers) are never shadowed by a
  tool var, so a tool that is itself called `text` stays reachable through
  `call`. Discovery (`tools/list`, `tools/describe`) is
  a bridge-local read and never exposes `:execute`; listing carries each tool's
  name, description and parameter schema with local `$ref`s expanded, so a
  script chooses a call without one `describe` per candidate.
- **The callable set** is the loop's `select-tools` result: all tools ∩ the
  agent's enabled set, plus extension-contributed sandbox sources, minus the
  exclusions (`codemode` itself, so a bridge submission cannot nest) and minus
  the `:model-only` tools (declared to the model, never callable from a
  script — `tool_search` is one). A source is registered on the
  `:kmet/tool-source` tag and resolved per call. Its `:exposure` decides where
  its catalog lands: `:sandbox` (the default) stays out of the model's table —
  the mcp-adapter contributes its MCP catalog this way — while `:deferred`
  joins the table undeclared and becomes declared once `tool_search` loads a
  tool (`kmet.app.tools.registry/register-tool-source!`). Listing and dispatch
  therefore cannot drift.
- **Output is emitted text and form values in event order.** `(emit v)`, also
  `(emit v)`, adds curated text: strings print raw, other data `pr-str`, and
  it returns nil. Emitted text and form values are reported in event order: a
  single form reports its value in full (the REPL rule, bounded like emit);
  with several top-level forms, earlier non-definition values are one bounded
  line each and the last value is reported in full; an error names the failing
  form and what ran. stdout and stderr are captured for the budget but never
  reported.
  `(emit-image path-or-block)`
  is the second channel, capped at 4 MiB of base64 per image and 8 images per
  call, accepting exactly what `read` accepts. Capture is bounded at 1 MiB
  (exceeding it aborts with `:output-limit`), printing is bounded
  (`*print-length*`/`*print-level*`), and the result body is truncated to
  16 KiB / 2,000 lines by default (`:max-output-bytes` may raise it to the
  shared 50 KiB tool cap).
- **Deadlines and cancellation are one signal.** Eval runs on a daemon thread
  with SCI's `:interrupt-fn`. `:timeout` is seconds (absent or 0 = no deadline,
  bash's semantics); Escape and the script's own abort (timeout/output-limit)
  both feed the bridge's signal, which is the read-only OR of the run's and the
  script's (`kmet.host.concurrent/or-signal`), so an inner call is cancelled by
  either. The caller polls the signal whether or not a deadline is set, so
  Escape returns the call after the grace rather than after the model's
  timeout. A pool task checks that signal before the call starts and again
  inside the execute step, so a slow hook cannot start a call past the abort.
  Per-tool coverage stays cooperative (bash and the sandbox's
  `sh`/`shell`/`process` kill their process tree; MCP calls have no signal
  plumbing), and other host-blocked script code is abandoned after a 1.5 s
  interrupt grace rather than killed — the in-process sandbox's accepted
  limitation; process isolation stays a recorded open seam in
  [`design.md`](../modules/app/src/kmet/design.md) § Open at HEAD.
- **Result shape.** `:details` carries the effective `:timeout`, the measured
  `:elapsed-ms` (wall clock for the whole call, including the grace and the
  capture drain) and the call trace `{:calls [...]}` — one entry per inner
  call, `:incomplete` when a tool ignored the abort. Inner results never enter
  the transcript, the session or the context, and no tool-execution event is
  emitted for them; the only things the model sees are emitted text and form
  values, the images and the result map.

**`eval`** (`kmet.app.eval.tool`, mounted by the `kmet.app.eval.plugin` row)
is the persistent counterpart. It shares `kmet.app.tools.script` — capability namespaces, capture,
deadline/abort and result assembly — but not the tools bridge, and the state
belongs to the session, not the call: `kmet.app.eval/value` owns one SCI
context per session (built lazily on the first call), its interrupt holder,
per-call namespace and call lock. `seed!` installs the call's namespaces into
that context each time, while definitions stay. The sandbox has no `tools`
namespace, so an eval call cannot invoke a tool.
A definition from one call is visible to the next in the same session. Every
call starts in `user`; a namespace a call enters holds only for that call, so
the next call starts in `user` again. Because a call that defines a verb — persisted or live-only — makes
later calls order-dependent, the loop examines each eval call's code before
execution and runs a batch containing a top-level definition in source order
instead of letting the call futures race for the session's call lock;
definition-free eval calls keep the default parallel batch, where the eval
tool's `:serial-group` queues its own calls in source order. A queued eval is
not prepared until the previous one finished, so its transcript clock does not
run while it waits for the session lock. Eval creates verbs:
a successful top-level definition with a non-blank docstring is written
immediately to one of two durable layers: the global
`<agent-dir>/eval/<ns>/<name>.clj`, or the session cwd's
`<agent-dir>/eval-scopes/<shared-cwd-key>/<ns>/<name>.clj` (one verbatim
source slice per generated definition; a hand-written file can hold several;
`kmet.app.eval.files`). A new definition without a docstring stays live in
the session and is not written; the prompt manifest lists it as
session-only and `(help 'name)` describes it. A written definition's result
line names its name and scope only; `(help 'name :file)` names its file. A `defmethod` is written
with its loaded multimethod, since a method has no docstring slot. Existing
`<agent-dir>/eval` files are the global layer; nothing is moved
automatically. The key is the
shared injective session-dir encoder, pinned when the environment is built: a
later
call's `:cwd` still resolves file verbs and sources, but never moves the
library root. Global loads first, then cwd; a name's stack is `[global cwd]`
and the last record is live, so cwd shadows global. New names default to cwd;
redefining an active name keeps its layer and its file. New names default to
cwd; `(move 'name :global|:cwd)` moves a saved definition between the
layers. The model-facing eval tool has no `:scope` or `:drop` parameters; the
sandbox verbs and `/eval` carry those operations. A session's first eval scans and evaluates both layers; a
new session or a restarted process loads them, while an already-built
environment is a runtime cache that refreshes only on an explicit
`/eval reload`. The reload builds a fresh sandbox, replays the session-only
definitions, and keeps the old environment when a file fails to load. A file
that parses but fails to evaluate is still indexed under its parsed addresses
as a failed record in its layer; its error is reported on the first eval, the
prompt and help show `N saved (L loaded, K failed)`, and redefining one of its
names rewrites that file and clears the failure. Sessions
share the files but not the environment. `(forget 'name)` and `/eval
drop` target the active record by default; a scoped drop targets either layer.
Drop/forget resolve an unqualified name in the namespace the call ends in.
Dropping a record deletes its actual `:file`, unbinds the live name, and
re-evaluates the next record
(restoring a shadowed global); dropping a non-active record deletes only its
file and leaves the live definition. All targets resolve before anything is
deleted, and a file that also defines other addresses must be requested with
all of them (a partial file is refused). A mounted source's shadow is
reported as `restored`, not `forgot`. A rejected drop leaves the call's
definitions live but unwritten, like any other change failure. A code-less
`/eval drop` needs no environment: it reads the disk index and resolves cwd
first, or an explicit scope.
`(move 'name :global|:cwd)` and `/eval move <name> global|cwd` move an
active definition without
re-evaluating; they refuse collisions with a loaded target, same-scope moves,
and source-provided or unwritten targets, replace a failed target, take both
root locks in the fixed global-then-cwd order,
and roll back the target if the source delete fails. The `:tool/eval` row
registers the eval tool and `/eval` (`list`, `index`, `describe`, `drop`,
`move`, `reload`, `sources`, `help`, plus verbs an eval source contributes)
as its two effects, so removing the row removes both. The verb spellings,
arguments and summaries live in one table (`kmet.app.eval.command-verbs`);
dispatch, help, the argument hint, completion and the source reserved-name
guard read it. An unknown `/eval` verb names the nearest spelling before the
unknown-verb hint. The command keeps no
front-end tag and stays engine-portable. `/eval help` and `/eval index` need
a live environment; `list`, `describe`, `sources`, `drop` and `move` also work
from disk and prefix `Eval inactive` to their output. An unknown leading
name that resolves to a definition or source verb is a `describe` shorthand;
an unresolvable one keeps the unknown-verb hint. The system already provides
`read`, `write`, `edit`, `bash`, `glob` and `grep` (also `core/...`); the row
does not mount a separate eval source for the verbs, and there is no `tools`
namespace. The built-in help index is generated from the verb vars' docstrings
and arglists, so `(help)` follows the call surface instead of a separate table.
The bundled VCC extension's `:vcc` eval source contributes
`(vcc/session-recall ...)`, which shares `run-recall` with the `session_recall`
tool. `bash` is the plain-output shell
verb: its result carries the command output and a status footer, and a nonzero
exit is a normal result. Its options add `:cwd`, `:timeout`, `:max-lines`,
`:max-bytes` and `:as :map` (exit code, shown output, truncation and spill
path; failures also return the map). The namespaced `babashka.process/sh`
remains for callers that need the process map (`:out`, `:err`, `:exit`).
Coerce fs paths with `(str ...)` before emitting.
`help` and `describe` are installed in
`clojure.core`, so they resolve unqualified and a model definition can shadow
them. The alias prelude refers the core verbs unqualified, so `(read ...)` and
`(core/read ...)` are one call. `read` accepts `:offset`/`:limit` or
`:start`/`:end` (inclusive, 1-indexed), `:tail`, and `:as :lines`, returning
`{:path :start :end :total-lines :lines [{:n :text}] :truncated?}`; a bounded
read omits the continuation footer by default and `:as :lines` pages at 400.
The options are verb-only — the `read` tool keeps pi's raw-text contract.
`glob` and `grep` are the file-search verbs. `glob` lists files and
directories matching a glob pattern; directory paths end with `/`, and a
directory is listed when it contains a visible file at any depth (empty or
ignored-only directories are omitted). `grep` searches file contents and
returns
`{:matches [{:path :line :text}] :skipped :skipped-count :truncated? :files}`.
Inside a git work tree both use git's file list, so `.gitignore` is
honored (an explicitly named ignored directory is still searched); outside
git they use the shared safe traversal. `grep` skips binary and oversized
files instead of decoding them, and both accept `:exclude` globs. Patterns
and excludes are compiled by `kmet.app.tools.glob`; it matches `/`-separated paths,
with `*` within a segment and `**` across segments. The verbs validate patterns
as text, never as filesystem paths (Windows rejects glob metacharacters in a
path), and normalize native separators before matching; `/` works on every
platform and Windows also accepts `\`. Patterns, `:glob` filters and excludes
must be relative: rooted, drive-qualified, UNC and `~/...` forms belong in
`:path`, not a pattern. Result paths use `/` on every platform.
The same prelude refers the eval verbs (`library`, `sources`, `index`, `save`,
`forget`, `move`, `result`), so the sandbox has one
unqualified call surface. A mounted source whose values live under
`ext.<id>` is called as `<id>/verb` (`mcp/search`) while its values keep their
internal `ext.<id>` home. The clojure extension's tools wrap the shared
`kmet.app.libs.clj-edit` engine, and its `:clj` eval source contributes the
`clj` namespace: `clj/edit-form`, `clj/replace-sexp`, `clj/paren-repair` and
`clj/nrepl-eval` exist in an eval call only while the extension is mounted.
The `clojure_eval` tool shares `kmet.app.libs.clj-eval` with
`clj/nrepl-eval`. The eval tool's description and `(help)` name the shared
script surface (aliases, require-able namespaces and bundled libs) without
depending on `codemode`, since either row can be selected alone. The
host-specific half is
`(help :surface)`: the environment records the base namespace map and the
host's class-table shape when it builds, and that text renders the aliases,
every copied `clojure.*`/`babashka.*` namespace, the bundled roots, the
class surface, the limits and the moved core prose (read ranges, shell
batching, ownership) from that record — so the
manual names what the sandbox actually copied, not what the host claims, and
`(all-ns)`/`(ns-interns 'ns)` stay the live authority. The require boundary error names the same
categories (kmet-owned, not loaded at build, outside the roots), so a failed
`require` is a discovery step. Host-specific sandbox differences stay in the
manual, not in the model-facing text. A mounted eval
source's id is a help keyword — `(help :license)` lists that source's
description and verbs, while `(help)` gives it one count/entry-point line. A
keyword that names no mounted source falls back to the same ranked search, so
`(help :core)` still finds core verbs and `(help :clj)` finds the Clojure
extension's source when mounted.
`/eval list` reads the disk index
across both roots (the built environment's pinned roots when the session has
one, else the command cwd), so it shows the library rather than one session's
cache and marks each entry `(cwd)` or `(global)` and shadowed. `/eval index`
searches the live environment and reports `Eval inactive` when the session has
none; the model-facing search is `(help "query")`. `list` then appends the session's live-only definitions after the saved
entries, in the order global, cwd, live, when that session already has a built
environment. `drop` deletes the files directly
and unbinds the live name only when that session already has an environment,
so a drop never builds one. The environment build
seeds the call vocabulary and the standard aliases and core refers before
evaluating the library, and each definition's per-call primitives (`emit`, `cwd`, the process
wrappers and the tool bridge) read the current call's state rather than the
call that compiled them. Parallel calls serialize on a per-session lock, the
deadline starts after it is taken, and `:dispose!` clears every environment;
the tool's `:prompt-guidelines` therefore steer a multi-step task into one
call — one call per phase, many forms per call. A broken library file is
reported under `:failures` and skipped. The pure parse and address rules
live in `kmet.app.eval.definitions`, the library listing in
`kmet.app.eval.library`, the result ring in `kmet.app.eval.results`, the
write/save path in `kmet.app.eval.persistence`, the source seeding in
`kmet.app.eval.seed`, and the record/scope model in `kmet.app.eval.env`.

Eval keeps each call's output/error body in a bounded per-session ring,
newest first. `(result)` lists the recent ids with status, size and a
clipped head; `(result :last)` reads the newest, `(result ID)`
reads the first 6,000 characters and `(result ID :offset N :limit M)`
reads a slice. A call using `result` is not stored back, so slicing a
large result cannot evict it. The ring holds the script body, not the final
`[eval: …]` change report or error status. A truncated result keeps its tail
and names the read form in its notice; an errored result carries its id
after the error. Like codemode, eval evaluates a call's top-level forms one
at a time, so an error begins `ERROR` (after the values of earlier forms) and,
with several forms, names the failing form and what already ran; a successful
multi-form call interleaves emitted text and values: earlier non-definition
values one line each and the last value in full; an error is reported at its
event. The result ring is eval-specific, since it is read
back with the sandbox's `result` verb.
`(help 'result)` states the emission, cap, truncation and error
contract. `(help)` is the one-call discovery path: every enabled built-in
verb with its arglists and one-line summary, one count/entry-point line per
mounted source, the library counts and failures, and the `(help :surface)`
pointer. A source's full description and verb catalog stay in
`(help :source-id)`, so the first `(help)` stays bounded. A symbol names an
exact contract (`(help 'name)`), whose whole docstring and any `;;` prose
immediately after it are its help text; a string resolves an exact canonical
or displayed name first, then ranks names, summaries, doc lines and arglists
and returns the top five. `(help 'name :source)` reads the defining form and
`:file` names its file. Raw source text is neither searched nor dumped by the
default help view. A keyword that is not `:surface` and not a mounted
source id falls back to the same ranked search, so `(help :core)` still
finds core verbs; the clojure extension's mounted `:clj` source expands with
`(help :clj)`. Unknown help returns the nearest spelling and one usage
line, never the index.

Every library record carries its model-visible interface, parsed from the
defining form without evaluation: `:doc` (the docstring, else an attr-map or
symbol `:doc`) and `:arglists` (for `defn`/`defn-`/`defmacro`, and the
parameter vector of a `defmethod`). `/eval list` and the prompt manifest show
them, so an existing file gains its interface when its source has one. The
service `:describe` reader resolves a library definition, a source-provided
key, or a live definition that was never written (a failed write or an
errored call) and returns `{:name :kind :doc :arglists :file :scope :source}`;
`/eval describe` renders it. `(help 'name)` exposes the same resolution to the
model, including the full docstring and a source inspect hint. `:source` is
the stored defining form for a written definition (no generated `(ns …)`
header) or the retained in-memory form for an unwritten one, and a source
verb's `:source` metadata when the source supplies it. `:file` is nil for
source-provided and unwritten entries; a written definition reports `:scope
:global` or `:cwd`, and a shadowed global record is visible in the disk
listings with `:active false`. Load, write and unbind failures carry `:scope`
too. Source verbs carry the same keys as
metadata on their values (`with-meta`), which `normalize-source` validates and
`source-var` puts on the SCI var, so `(meta #'license/add!)` works; the service
`:sources` reader backs `/eval sources` and includes each verb's doc and
arglists, while the model sees one line per source in `(help)` and the full
catalog in `(help :source-id)`. A non-blank docstring is the save contract: an undocumented new
definition stays live for the session and is not written; its result line
says `live only, not saved`, the prompt manifest lists it as session-only,
and `(help 'name)` shows no docstring. A
redefinition of a saved name without a docstring is not written; the saved
file keeps its documented version. A redefinition of a saved definition with
a docstring is written automatically to the file that defines it, keeping
that file's layer; a failed file is still the file for its names, so
redefining repairs it.
`(save ...)` is only for a live-only definition. A `defmethod` is covered
by its multimethod.
`(save 'name "doc")` saves a live-only definition without
re-evaluating or resending it: it inserts the docstring into the retained
source, writes the record, and the next prompt manifest shows it saved. A
`defmethod` is saved with its already-saved multimethod. It refuses an already
saved name, a source-provided or extension definition, a method whose
multimethod is not saved, and a kind without a docstring slot (`declare` or
`defonce`).

Prompt discovery. Prompt start appends one hidden `:eval-library` custom
message (`kmet.app.session.context/eval-library-listing`,
`kmet.app.loop.state/sync-eval-library-listing!`) only when its text changed
since the branch's last one and only while the `eval` tool is selected. The
message is a bounded, deterministic preview. Mounted source ids share one
compact `Sources: N mounted (:id, …) — (help :source-id) expands one` line;
the sync reads registrations only, never builds an environment or invokes a
source, so announcing the ids costs no source call. The definition section
lists failed saved definitions first, then loaded saved definitions and
session-only definitions, each as
`name [arglists] (scope[, shadowed|failed]) — first doc line` (or
`(no docstring)` for a legacy entry).
Whole definition lines drop from the end behind `… N more; (help "query")`; failed lines stay
first and are never dropped in favor of loaded lines, though the 4,096-char
hard budget wins when failures alone overflow. Never a source dump and
never a system-prompt rebuild, so listing a definition costs no prefix miss.
Loaded is not saved: a session with a built environment lists its loaded
records with scope and active state, while one without lists the disk index
as saved and says it loads on the first eval.
Source verbs stay out of the manifest; `(help :source-id)` and `(help "query")` remain the
detailed discovery paths. The
first call that builds an environment reports a non-empty loaded set and
every load failure in its result: `:details :loaded` is a bounded preview with
the full `:loaded-count`, `:failures` carries every failure, and the result
lines bound long lists, correcting any drift. A library that has always been
empty and has no mounted source appends nothing. When a previously listed set
empties, the next prompt gets one correction.

Limits: a definition file is the defining form only — its `(ns …)` requires are
not stored, so the standard aliases and core refers are replayed and anything
else must be self-contained. A file's generated `(ns …)` form runs before the aliases.
Files load sorted by path within each layer, global before cwd; a `defmethod`
file needs its `defmulti` file, and interdependent files can load out of
order. A global definition cannot depend on a cwd definition (the cwd layer
loads later), a shadowed global still runs its top-level side effects, and
moving a global definition to cwd can break other global files. Dropping a
shadowed `defmulti` re-evaluates the next record for that address, but
methods from the other layer may need a rebuild. A move updates the file and
the record only; it never re-evaluates. Dropping a `defmethod` address
deletes its actual file and removes only that method; the multimethod and its
other methods stay live. A multi-name `declare` writes its whole source under
each name; dropping or moving one is refused unless every address that file
defines is in the request. A hand-written file with several top-level
definitions behaves the same way: dropping or moving one address refuses
until all of them are requested, and a redefinition edits the named form in
place so the siblings survive. Distinct addresses never share a file: a
spelling that the readable sanitizer would collapse (`a?`/`a!`) gains a short
address digest. A source-provided key may be redefined live but is never
written. A definition without a docstring is live-only: it has no library
file, so move refuses it, and drop/forget unbinds it as
unwritten. A
call that ends in a normal error writes nothing; definitions it evaluated
before the error stay live and are forgettable. To edit a saved definition,
redefine it: a documented redefinition (or any redefinition of a defmethod)
re-evaluates the form and writes its existing file, keeping the definition's
layer. An undocumented redefinition stays live-only and leaves the saved
file unchanged; `(save 'name "doc")` then writes the live form. A timed-out
or aborted call is not tracked, because its interpreter
may still be running. A failed write is
reported and the live definition remains until the process ends, with the old
file authoritative for the next build. A failed delete or unbind is reported;
a failed unbind leaves the live definition until a restart. An `/eval reload`
builds a fresh sandbox: file side effects run again, ad-hoc namespace state
(extra requires, aliases, `in-ns`) is lost, and only files plus session-only
definitions carry over (replayed in name order; source-key shadows are not
replayed). A build failure keeps the old sandbox. A session environment and
its lock are retained until the agent is disposed; deleting a session does not
release them, and two sessions in one home share the files but not the live
environment.
A cwd scope is one layer per normalized cwd, shared by sessions with that
cwd; worktrees and subdirectories are separate scopes by design, and
symlinks are separate because the key uses the normalized path, not
`realpath`. `/eval list`
shows every record the current environment loaded, active and shadowed.
Build failures are reported once, on the next result, and then cleared;
`/eval list` still shows them from the disk index.
Interpreted build code is bounded by a per-file deadline and one overall
build budget; host-blocked top-level code still has the sandbox's
interrupt-grace limitation. Source functions are synchronous extension code
and are not interrupted—keep them fast. Definition report lines are appended
after the script's output budget, not counted inside it.

The bridge pool is process-wide **by decision**: it is a bound, not a setting,
and everything per-run travels in the submission's `:bindings`, so two agents
share the pool and still run in their own cwd and shell. The cell is in
`kmet.app.test-process-state`'s ledger with that reason.

## Pluggable UI

`:ui` is a capability service, not an inherited widget set. Required of every
provider: `:kind`, `:render-tree`, `:request!`, `:capabilities`; everything else
(`:widget-set`, `:input!`, `:notify`) is optional and must be named in
`:capabilities`, so a consumer asks what the provider it has can do instead of
probing. `kmet.app.ui/check` fails at the mount, naming the provider and the
missing key, and `port` gives a mode the ABI map it binds
(`kmet.app.front-end/install!`).

The providers the tree ships are `:ui/headless` — nothing renders and every
dialog answers the ABI's own default, so it is the base print/rpc/server stack
rather than a stub — and `:ui/terminal` (`kmet.ui.tui/provider-plugin`, half of
the TUI's two rows). A `ui-tk` provider and a web provider are separate
development.

A consumer declares `{:ui :optional}` so an absent provider does not hold its
fiber pending, and upgrades itself when a richer UI attaches. The upgrade is a
dispose-and-remount, so a UI consumer must be stateless: its state is the
session log, the agent handle and the widget tree, never its `apply` closure.
The one-line division to keep straight: **`kmet.tui` renders components;
`kmet.ui` decides which backend renders.**

## Modes

A mode is a row (`:mode true`) and the profile is the selector — there is no
`:modes` service and no listing registry, because `--dump-config` already prints
the mode rows. The headless modes are `kmet.app.modes/{print,rpc,server}`;
interactive is `kmet.ui.tui`, which is also the terminal `:ui` provider, and it
can be both because a row names a plugin by var (a rank-3 provider costs a
rank-2 mode no require). `kmet.test-layer-guard` holds the boundary in both
directions: a business namespace never requires `kmet.ui.**`, `kmet.tui.**`,
`kmet.tk.**` or a mode row, and a front end reaches the engine through the
session runtime rather than the loop, its stages or the retired session engine.
An extension cannot add a mode — the mode row is scanned before boot — but it
can contribute the commands and tools a mode offers.

## Reload and the turn boundary

The kernel is synchronous (a provider change runs the refresh pass to a fixpoint
before the call returns), so *when* the app allows a reload is the app's rule:
at the turn's closing boundary, never mid-turn.

- The boundary is `:agent-settled`. `kmet.app.loop/settle-boundary!` drains
  `kmet.app.runtime`'s queue **before** the emit, so the event means both "no
  turn in flight" and "no pending refresh": a tool thread's mount is invisible
  to the turn that submitted it and live when the event fires.
- `kmet.app.runtime/boundary!` admits **one** boundary at a time per root: turns
  run on futures, and two drains at once would mount plugin code concurrently
  (the pass flag does not prevent it — a `plugin!` that loses the pass runs its
  `apply` inline).
- A thread that must mount or provide **submits** (`submit!`) instead of
  mutating; `kmet.app.test-submit-guard` holds every structural kernel call site
  to a written owner-side reason and refuses one in the tool layer, the mode
  rows or the UI. The kernel's half is in `srce.md` §3–§4.
- **A request's tool list is one capture**: the wire list, the declared set and
  the dispatch resolve against the snapshot taken when the request was built, so
  a tool unloaded mid-request still runs for the request that offered it and a
  tool added mid-request is not dispatched.
- **Disposal never waits.** A teardown does not block on quiescence — the
  boundary is where quiescence is decided — and a teardown that finds work in
  flight cancels it. A remounted dependent is stateless, for the same reason the
  UI upgrade is: its state lives in a service handle, not in `apply`'s closure.
  A disposer that cannot finish inline hands back an undelivered promise instead
  of blocking: `dispose!` reports it as `:undoing` and the kernel never derefs
  it (`srce.md` §4). Two places wait: **exit** — `shutdown!` derefs the
  subtree's handles against `teardown-timeout-ms` — and the **extension host**,
  where a wholesale unload and a reload before it remounts wait for the outgoing
  code's release (`unload-timeout-ms`). Both expire into a warning: the teardown
  never throws, and nothing else is late for anything.
- **A setup may be asynchronous too, and the mount is what waits.** A row whose
  `apply` returns a promise stays `:starting` (its names invisible, dependent
  rows `:pending`), and `runtime/mount-rows!` awaits the `:setup` handles
  against `startup-timeout-ms` before returning — so `boot`, a deferred row and
  `presets/mount!` all see decided fibers without repeating the wait. A row
  still `:starting` after that is a `:kmet.app/boot-failed` naming the setup
  that did not settle, not a hang. The kernel still awaits nothing — the
  owner's next `settle!` is what advances a delivered setup.

## Inspection

`--dump-config` answers "what is composed" without booting; `--dump-state` and
`/units` answer "what is mounted". One renderer (`kmet.app.inspect/units`), two
entry points, both handed the process root — so a command and a flag cannot
compute two listings that drift. One unit per line, path first, parents before
children, fibers in mount order:

- a **ctx** line is a path and its child count;
- a **fiber** line is its state, its `inject` (an optional dependency marked
  `?`), what it `provides` and its effect labels, plus the two facts a
  registration table could never show: a `:pending` fiber's `waiting-for` and a
  `:failed` one's error.

`--dump-state` boots a **diagnostic** composition (`{:diagnose? true}`), so a row
that stays `:pending` or ends `:failed` is a line in the tree instead of a boot
error — a dump that failed on the very state it exists to explain would be
useless exactly when it is wanted. It mounts every row except the `:defer` ones
and prints them as a trailing `deferred: …` line. Effect labels are the
inspection contract (`srce.md` §4): a catch-all label makes the line useless.

## Architecture and portability

### Layer boundaries

The rank order and the module/deps rule are in § Project structure.

- `kmet.loader.*` is an outer library: third-party deps and itself, no other
  `kmet.*` namespace.
- `kmet.reakt.*` is the reactive engine; `kmet.reakt.weak` is the one namespace
  allowed to touch `java.lang.ref`.
- `kmet.hikap.*` is the toolkit-agnostic UI framework over reakt and the host
  helpers; `kmet.tui.*` and `kmet.tk.*` are backends over it and the engine
  never requires them.
- `kmet.host.*` and `kmet.net.*` are generic, self-contained libraries (files,
  processes, concurrency, HTTP, JSON/YAML, auth). They may require each other
  and standard/third-party code, never app, UI or AI.
- `kmet.mcp.*` is the MCP client above host/net; `kmet.ai.*` is the provider and
  auth library, with `kmet.ai.llm` the transport row.
- `kmet.sklop.*` owns the composition row language and mount primitives; it is
  data-only and never loads a plugin or reads a process value.
- `kmet.app.*` is the application and `kmet.ui.*` its TUI front end. The
  business tree never requires `kmet.ui.**`, `kmet.tui.**`, `kmet.tk.**` or a
  mode row (`kmet.test-layer-guard`). `kmet.app.libs.*` is the app-owned shared
  helper subtree extensions may require; it may require only `kmet.host.*`,
  `kmet.net.*` and its own subtree.
- `kmet.tasks.*` lives under `tasks/kmet/tasks/`, is never required by shipped
  code, and is not packaged.

Facilities are extended at the layer that owns them, never copied into the
caller: upper layers call the `kmet.tui.*` / `kmet.host.*` / `kmet.net.*` API,
and a variant belongs in that lower layer. Prefer `defrecord` over `deftype`,
protocols for extension points, and atoms for mutable state. Prefer explicit
runtime registration tables/maps over compile-time multimethod registries; use
`defn-` and `def-` for implementation details that are not public API.

The registries a front end or extension can reach — commands, tools, skills and
prompt templates — live in the app root **ctx**, one service per registry
(`:tools`, `:commands`, `:prompts`, `:skills`). The process handle
(`kmet.app.registries/process-handle`) routes each tag to its service, and
`kmet.app.registry/current` reads the one the composition published. Adding a
tool or a command is a registry write on that handle, and a plugin that adds one
never re-provides. Hooks, markdown transformers, themes, the UI port, and the
renderers and flags the ABI registers are entries in the same registry
mechanism (`:kmet/hook`, `:kmet/theme`, `:kmet/ui-port`,
`:kmet/entry-renderer`, `:kmet/message-renderer`, `:kmet/flag`) under an owner
path. Unload is one `deregister-owner!` per tag; `/units` prints the unit tree
instead.

### Session runtime and front ends

The session-keyed runtime (`kmet.app.session.registry`, `:sessionRegistry`) is
the one live-agent owner. The first send, submit or steer creates the agent;
`attach` subscribes and replays its `:seq` stream; `detach` leaves the run
alive; the reaper disposes an idle unattached agent without touching the log.
The server serves the same registry connection by connection. The TUI
adopts its resolved session through the in-process client; its `tui-remote`
profile mounts the socket client instead and opens/attaches the session
through it, so several terminal clients can share one server session.

The event stream is the API. `kmet.app.events` owns the vocabulary and the
owner a registration carries; `on!` registers through the registrant's ctx, so
a listener hears only its own subtree, and `emit!` dispatches by the mode the
event declares. `kmet.app.wire` is the projection a headless consumer reads. A
front end that needs data not on the stream extends the event, not the reader.

Extension UI splits into runtime capabilities (the front end installs the
selected agent's map with its surface; a run binds its own over it) and the
front-end UI port (`extensions/install-front-end!`, registered under
`[:app :ui]`). Dialogs ask through `request-ui!`/`respond!`, so an asynchronous
client can answer later; the degraded headless answers and the per-front-end
capability table are in
[`extension.md`](../modules/app/src/kmet/extension.md).

The in-process extension host stays local-only by design: it carries services
and callables, not EDN, and a remote client's extension commands run in the
engine with data records as their output. Front ends use the session runtime's
surface and never require `kmet.app.loop` or its driver
(`kmet.test-layer-guard`); the RPC front end ([`rpc.md`](rpc.md)) is the
headless consumer.

### Session storage façade

`kmet.app.session.core` re-exports the storage API (`store`, `listing`,
`context`, `stats`, `tree`) as `(def name impl/name)` aliases; dependents
require the façade, and `modules/app/test/kmet/app/session/test_facade.clj`
pins its exact public surface. Two consequences for tests and REPL work:

- The aliases capture values at load time — after redefining an
  implementation var, reload `core` (or the whole tree) too.
- A `with-redefs` on a façade alias cannot intercept a call made inside an
  implementation namespace. `context`, `stats` and `tree` call
  `store/get-branch`, `store/get-entry` and `store/append-entry` directly
  (`context/derive-context-settings`, `context/append-context-edit!`,
  `context/build-context`, `stats/get-prompt-history`,
  `stats/get-last-assistant-text`, `tree/common-ancestor-id`,
  `tree/fork-session`), so stubbing `session/get-branch` only affects callers
  that go through the façade — redef the implementation var when the code
  under test runs inside those namespaces.

### Portable host rules

- Prefer `babashka.fs`, `babashka.process`, `clojure.string` and
  `clojure.java.io`; avoid `java.io.*`/`java.nio.file.*` imports and Java type
  hints. All outbound HTTP goes through `kmet.net.http`.
- Durations and deadlines use `kmet.host.concurrent/monotonic-ms` (timeouts,
  sleep slices, backoff, idle reaping, elapsed counters) — never
  `System/currentTimeMillis`, which steps. The wall clock is only for absolute
  values and comparisons with externally-produced wall-clock data (token/JWT
  expiry, epoch ids, file mtimes, persisted cross-process TTLs).
- Host reader features are `:bb` and `:jolt`, never `:clj`. For a portable
  host carve-out use `#?(:jolt X :default Y)`.
- `kmet.app.core/-main` ends with `System/exit` on the entry's exit code: Jolt
  waits for non-daemon threads before exiting, as the JVM does, so the agent
  pool behind `future` would otherwise hold the process open after `/quit`;
  the explicit exit also covers any thread stuck outside that pool. bb exits
  on its own and the call is harmless there.
- `babashka.fs` and `babashka.process` are built into babashka and vendored by
  Jolt, so only the JVM resolves the Maven copies. Dependency and test-classpath
  rules are in § Project structure.
- On Termux use `$TMPDIR` or another explicit writable directory rather than
  `/tmp`; `java.io.tmpdir` is unreliable there. Normalize zip entry
  separators before containment checks and normalize `fs/relativize` results
  with `fs/normalize` before comparing or using them as path segments.
- The shell setting resolves a custom path first, then `/bin/bash`, `which
  bash`, and `sh`; Windows uses Git Bash and WSL uses the WSL shell.

## Development workflow

The task implementation lives in `tasks/kmet/tasks/`; packaging and
cross-host build details are covered in the user-facing
[`docs/building.md`](building.md) guide.

`bb tasks` prints one-line summaries and `bb <task> --help` (the same task works
under `jolt`) prints full usage. Start with `bb start` (or `jolt start`); the
normal iteration loop is the changed-file set: `bb changed` lists changed files;
`bb test-changed` runs the changed test namespaces and the test namespaces paired
with changed source namespaces; `bb test-ext-changed` runs only the slow ones;
`bb lint-changed` follows the require graph to dependents;
`bb format-check-changed` verifies formatting (`bb format-changed` writes the
fix). `jolt metrics [dir] [out] [options]` runs jolt-metrics' code-health
report (complexity, maintainability, coupling, churn, duplicates,
abstractions) over the tree; it is Jolt-only and report-only, not a gate.

The full gates — `bb test` (fast suites, excluding `^:slow`), `bb test-ext`
(only `^:slow`), `bb lint` (0 findings required), `bb format-check`, `bb check`,
`bb check-catalog`, `bb check-model-data` and `bb check-bundled-extensions` —
are slow. Use the changed-file tasks while iterating and run the full gates
when requested or before release. Lint must have zero errors, warnings and informational
findings. The nightly workflow (`.github/workflows/nightly.yml`) runs them,
plus the JVM twin suites, on a schedule and on manual dispatch; it checks out
the pinned siblings from `deps.edn` with `scripts/ci/checkout_siblings.clj`
first. There is no push/PR gate beyond attribution.

The dev host uses the sibling checkouts described in § Project structure; the
default coordinates stay pinned, so a fresh checkout builds without them.
`jolt` invocations that read `deps.edn` take `-A:dev`.

nREPL: `bb nrepl` (7801, no port file), `bb nrepl-jvm [port]` (7803) and
`jolt -A:dev nrepl-server 7802`; JVM and Jolt share `.nrepl-port`, so pass a
port when both run. The running host's nREPL is the inner loop for edits and
reloads; restart after protocol, record or macro redefinitions. The TUI cannot
be driven from a REPL — use print mode or the capture scripts under
`scripts/capture/` for real terminal behavior.

### Guards

The structural rules above are tests, not conventions. The ones that hold this
document are:

| Guard | Holds |
|---|---|
| `kmet.test-module-deps` | ranks stay strictly downward; a module's `deps.edn` is its `src` edge list in both directions |
| `kmet.test-modules-manifest` | `modules.edn`, `bb.edn` `:paths`, `deps.edn`'s embed list and the packagers name the same trees |
| `kmet.test-seam-requires` | a namespace requires no module above its own rank; `kmet.ai` names no `KMET_*` env var (the agent dir arrives as an argument) |
| `kmet.test-layer-guard` | the business tree never requires the front ends (UI, TUI, Tk, a mode row); a front end reaches the runtime, not the loop |
| `kmet.test-front-end-policy` | a front end names the process's resource policy and expansion chain where it wires a run; the TUI reads a handle, not the engine |
| `kmet.test-no-global-node` | the retired process node and store names appear nowhere |
| `kmet.test-retirement` | no namespace carries the retired `kmet.agent.*` prefix |
| `kmet.test-process-exit-guard` | `System/exit` only in `kmet.app.core/-main` and the model generators' `-main`s |
| `kmet.test-self-contained` | the generic libraries require no app, UI, AI or framework namespace |
| `kmet.test-http-boundary` | kmet's own source uses `kmet.net.http`; no other namespace requires `babashka.http-client` or spawns `curl` |
| `kmet.app.test-process-state` | every remaining process cell has a written reason, checked both directions |
| `kmet.app.test-submit-guard` | structural kernel calls only from the owner's side |
| `bb check-catalog` | `docs/composition.md` matches the built-in composition |
| `bb check-bundled-extensions` | every `extensions/` artifact matches its manifest and layout |

The extension host's access policy has its own guards: `test-extension-namespace-isolation`
loads an app internal outside the documented shared layers and requires the
loader namespace, and `test-extension-host-installs-no-access-policy` asserts
the host installs neither `allow` nor `deny` and keeps no validation list.

The kernel's own gates (contract tests, self-containment, the no-`scope` ban)
are in [`srce.md`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md).

The commit-msg hook installed by `sh scripts/install_hooks.sh` refuses
co-author trailers, AI session links, machine addresses and generated-with
footers at commit time; the attribution workflow
(`.github/workflows/attribution.yml`) checks the same rules over a pushed or
PR range. It is the repository's only CI check on every push or PR; the
nightly workflow runs the full gates on a schedule.
