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
(`kmet.tasks.modules`). The loader, reakt, hikap, srce, tui, host, net, mcp,
ai and sklop are the exceptions: `kmet.loader.*`, `kmet.reakt.*`, `kmet.hikap.*`,
`kmet.srce.*`, `kmet.tui.*`, `kmet.host.*`, `kmet.net.*`, `kmet.mcp.*`,
`kmet.ai.*` and `kmet.sklop.*` are separate projects, pinned in `deps.edn`
(host, net, ai and sklop through the app dependency; mcp as a root edge) and
checked out as `../loader`, `../reakt`, `../hikap`, `../srce`, `../tui`,
`../host`, `../net`, `../mcp`, `../ai` and `../sklop` in dev.

`app` is the one module with two prefixes: its business tree is `kmet.app.*`,
and `kmet.ui.*` is the TUI front end that merged into it (it was the `ui`
module). The external projects own one prefix each (`kmet.host.*`, `kmet.net.*`,
`kmet.mcp.*`, `kmet.ai.*`, `kmet.sklop.*`).

Ranks are the manifest's layering guard (`kmet.test-module-deps`): `app`
is the only workspace module (rank 4), and a namespace may require only a
strictly lower-ranked module. The external libraries are pinned below it; a
leaf both the app and its components read lives in `host` (or `net` for a
wire/auth boundary). The exception is `kmet.app.libs.*`, app-ranked helpers
extensions may require (§ Layer boundaries). Themes belong to `kmet.tui.theme`;
app business code no longer reaches them.

The guard checks `deps.edn` in both directions: every dependency is required by
`src` and every required library is declared, through one `lib-namespaces`
table so repeated pins cannot drift. Host-provided `org.babashka/ffi` and
`org.babashka/sci` are exempt; test-only libraries live in the root `:dev`
alias, since tools.deps does not apply a dependency's aliases. Both hosts'
reader branches count.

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
│                         clj-edit, clj-edit-delimiters, clj-eval, edit-diff,
│                         host, nrepl, path, ranking, text); the shared set is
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
├── commands/           — the slash-command registry, portable builtins and
│                         the hub auth commands (`auth.clj`)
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
├── front_end.clj       — per-session extension front-end surfaces (mode, UI port, sinks)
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
├── tui.clj             — the TUI mode row
├── headless.clj        — the `:ui/headless` provider (the ABI's own answers)
├── client.clj          — the TUI's protocol-only client seam: the only UI
│                         namespace that speaks to `:client`; it connects,
│                         attaches the session and subscribes to its records.
│                         Stable state uses the client's `get-state` view;
│                         live state, session reads and mutations are
│                         commands. Server-runtime and concrete transport
│                         namespaces stay out, and the in-process extension
│                         host stays local-only
├── shared.clj          — the helpers the front ends share
└── tui/
    ├── interactive/    — the interactive cluster: layout, turn, session admin,
    │                     builtins, state (CoreState), status, resources,
    │                     the UI registry (ExtensionUIContext)
    ├── chat-history.clj, tool-execution.clj, bash-execution.clj — the
    │                     transcript and the tool/bash render paths
    ├── *_selector.clj, *_dialog.clj — model/session/tree/fork/… pickers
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

The app is assembled from EDN data: `kmet/app/profiles.edn` holds the built-in
**bundles** and **profiles**, `kmet.sklop.core` owns the row language and mount
primitives (data only — it never loads a plugin or reads a process value),
`kmet.app.profiles` reads the table, `kmet.app.catalog` describes rows for
`--dump-config`, and `kmet.app.runtime` / `kmet.app.core` boot and tear down.
[`profiles.md`](profiles.md) owns the layer and patch rules;
[`composition.md`](composition.md) is the generated catalog of what the shipped
profiles mount (`bb generate-catalog` / `bb check-catalog`, also run by
`bb test-changed`).

In brief: a **row** names a plugin var or `:ext/<id>` plus `:config`; a **patch**
merges config, removes a row, or inserts a row by `:id`. Layers apply built-in
< `~/.kmet/agent/patch.edn` < `.kmet/patch.edn` < `--patch FILE`; the ambient
layers compose leniently and heal retired extension rows, while explicit
`--patch` files stay strict. Five non-composition row keys are read by the
entry and the runtime: `:mode`, `:prompt`, `:session-lifecycle`, `:defer` and
`:when` — the composition role: `:local` hosts the session hub, `:remote`
attaches to a server. Extension rows are local-only and refused with another
role; `:bundle/minimal` gates every hub/runtime row to `:local`, leaving only
`:logger` and the deferred `:world` shared. A **preset** mounts a bundle under
one agent's child ctx via the `:agents` factory's `:setup` seam.
Extensions are composition-only: only `:ext/<id>` rows load, `/reload` remounts
them with the same config, and an extension's own `:rows` provide only into its
fiber.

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
| `:resources` | `{:catalog :unavailable :stored :paths :available? :global-selected? :project-state :selected? :selected-names :enabled? :enabled-names :set-global! :set-project!}` — selection over the three registries plus the eval sandbox's externally supplied verbs (`:verbs`), read through the scoped `:resources` settings; `:unavailable` reports stored entries no provider offers, `:stored`/`:paths` expose the raw stored selection and hub settings files, and `:set-global!` accepts `:inherit` to forget one | `kmet.app.resources/plugin` |
| `:events` | the event vocabulary registry | `kmet.app.events/plugin` |
| `:logger` | a logger fn `(fn [level & args])`; absent means silent | `kmet.app.debug/plugin` |
| `:system-prompt` | ordered sections assembled over `:skills`, filtered by the `:resources` selection | `kmet.app.system-prompt/plugin` |
| `:sessionPersistence` | `{:create! :load :paths :append! :entries :delete! :header}` | `kmet.app.session.backend/plugin` (EDNL files) |
| `:sessions` | the log over the backend, plus the id index | `kmet.app.sessions/plugin` |
| `:projections` | derived state over the log: inbox, boundaries, token meter | `kmet.app.projections/plugin` |
| `:agents` | live handles, the factory seam, the send/control surface | `kmet.app.agents/plugin` |
| `:client` | EDN protocol client: create/load/attach/detach, prompt/steer/follow-up/abort, state and entries, tools/resources/commands, model/thinking/run-option settings, prompt rebuilds, reload ops, session moves and imports, approvals, extension UI records and dialog request/respond | `kmet.app.client/plugin` (in-process); `kmet.app.client.socket/plugin` (`:client-socket`, remote) |
| `:sessionRegistry` | session-keyed runtime: create/load/list, attach/detach, lazy agent creation, `:seq` replay, per-session approvals and extension UI request/respond, idle reaping | `kmet.app.session.registry/plugin` |
| `:agentLoop` | the driver; registers the `:agents` factory | `kmet.app.loop.driver/plugin` |
| `:retry-policy` `:loop-guard` | the loop's stages | `kmet.app.loop.stages/{retry-policy-row,loop-guard-row}` |
| `:compactor/llm` `:compactor/vcc` | compaction strategies (`{:prepare :summarize :supports-custom-instructions?}` plus optional `:available?`/`:continue-after-threshold-compact?`); the LLM one summarizes with the model, the VCC one deterministically | `kmet.app.compaction.llm/plugin`; `:compactor/vcc` is provided app-wide by the bundled VCC extension |
| `:compaction` | the compaction stage's operations over the injected compactors; selects `:compactor/vcc` when mounted and available, otherwise `:compactor/llm` | `kmet.app.compaction/plugin` |
| `:permissions` | `{:policy :remember!}` — the tool-call decision | `kmet.app.permissions/permissions`, per agent |
| `:approvals` | `{:ask!}` — the one `:ask` delivery seam | `kmet.app.permissions/approvals` at the root; `kmet.app.hub/approvals` routes to the session registry in an in-process `:tui` run and the server profile; an attached client mounts no local approval provider |
| `:shell` `:sandbox` | the agent's shell options; the realm names a script's tool calls are blocked from | provided per agent by the agents factory; a preset row that mounts first wins |
| `:eval` | `{:eval! :ensure! :drop! :move! :reload! :library :live :active? :help :index-text :index :describe :manifest :sources :source-commands :verbs :refresh-verbs! :failures :dispose!}` — the agent's persistent script environment over the global and cwd eval libraries, one per session; `:manifest` is the prompt listing that never builds an environment | provided per agent by the agents factory (`kmet.app.eval/value`); a preset row that mounts first wins |
| `:ui` | the capability service (`kmet.app.ui`) | `kmet.ui.headless/plugin`; `kmet.app.hub/ui` routes dialogs and extension output through the session registry and supplies each hub session's extension front-end port; an attached client mounts no local UI provider |
| `:extensions` | no service: the row binds the host's services (registry handle, ctx, resource ops, owner sweep) and publishes `process-handle`; `:when :local` (an attached client mounts no extension host) | `kmet.app.extensions/plugin` |

The `:global-resources` row is a hub-local `:when :local` row in
`:bundle/minimal` (deferred like `:world`): its plugin calls
`packages/load-global-resources!` once at hub startup, so the print/rpc/server
modes and the TUI layout start no user-scope resource load of their own, and
`/reload` keeps the reload path. The `:llm` value stays one operation:
`kmet.app.llm/send-message` attaches the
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

The **server** is this runtime over a socket (`kmet.app.modes.server`): a connection becomes a protocol client over `:sessionRegistry`, with `kmet.app.protocol/client-commands` as its command table. Each connection serves commands on three lanes — serial, session controls, and cancellation/response — so a long command does not block session moves, aborts or replies. Connection rules — token, world, lane/gap, approvals, interactions, limits — live in [`serve.md`](serve.md). The handshake requires the exact `kmet.app.version/kmet-version` on both sides (`:hello`/`:ready`/`:auth`); missing or mismatched versions are refused and close the connection with no cross-version compatibility shim. Interaction descriptors are plain EDN (`:kind` confirm/select/input/editor/form/wait, `:source :hub|:extension`, optional items/fields/actions/default/timeout/scope/secret?; no Hiccup, functions or TUI-only keys), unknown kinds are refused, and `:respond` carries an EDN `:answer` map. Delivery is scoped: a client-command flow or client-originated `:dialog` defaults to `:initiator` (only the originating connection receives, replays and answers its records; an initiator-scoped question answered from another connection returns `:answered false`; detach or session move cancels), a hub-run/extension prompt and approvals default to `:session` broadcast (first answer wins, late replay, last detach dismisses), an explicit `:scope` overrides the default, and a secret descriptor (`:secret? true`, top-level or field) always forces `:initiator`. The hub owns the command catalog: extension commands, portable builtins and the session-affecting interactive builtins are checked and executed on the hub with the session context bound (`extension-command?`/`execute-extension-command`); front-end-only view commands stay in their client. A client-originated `:dialog` publishes a pending interaction descriptor on its attached session and waits for its `:respond` answer map. Multi-step interaction flows also live in `:sessionRegistry`: a hub command's `:interaction` helper starts a flow on a hub worker task with the session context bound; client-command flows default to `:initiator` steps and hub-run flows to `:session` steps, with per-step `:scope` override and secret forcing `:initiator`. The flow's one-shot `:ask!`/`:open!` steps publish pending `:ui-request` records under fresh ids; an opened step can be awaited or dismissed programmatically (`:request-resolved :resolved`) without cancelling the flow. Interactive bash `!`/`!!` is a hub operation (`bash`/`abort-bash`): it runs on a hub worker with the session cwd, `KMET_*` session env and shell settings, emits `:user-bash`, streams `:bash-start`/`:bash-output`/`:bash-cancel`/`:bash-end` session records, and records the result through the agent's `add-bash-result!` path (queued while a turn streams, flushed on settle or abort). A session move or branch change cancels the command and waits for its result before moving (late results past the deadline are dropped); a disconnect leaves the hub command running. `/login` and `/logout` are hub-owned flows over this path: provider/method selection, secret API-key input, OAuth URL/device-code waits and account aliases in the hub `models.edn`; every credential or alias mutation reloads the hub model config and publishes `:session-state-changed {:field :models}` to every session. Stale or duplicate answers are refused; the client renders view state and may call read-only hub APIs, while the hub flow computes any action from validated step answers. Per-flow cancel signals and records are cleaned up on step timeout, originating-client disconnect, session move and entry dispose.

The **session-keyed runtime** (`:sessionRegistry`) lets a session own its live agent, `:seq` stream, replay ring, pending questions, multi-step interaction flows, its one active interactive bash command and UI output state. Creating or loading a session does not create an agent; the first send/submit/steer does, `attach` subscribes and replays the stream plus pending questions visible to that subscriber (initiator-scoped ones only to their origin) and a stateful UI snapshot, `detach` leaves the run alive, and the reaper disposes an idle unattached agent without touching the log; a persisted session released from memory is reloaded on the next access, and its projection cache is dropped. A move onto an already-registered id merges entries and disposes the previous agent, so one session keeps at most one live agent; an in-process `:tui` run and the server profile mount this runtime.

Each session's world is hub-derived (`kmet.app.session.world`): config from defaults < global settings < the session cwd's `.kmet/settings.edn`, project skills/prompt templates/context files and resource selection from that cwd, layered over the process's extension and programmatic registrations. The connection brings `:cwd`, explicit run overrides and `:create-opts`, not a loaded config (`:auth :config` is refused); `--session-dir` is a hub process setting resolved at startup on the `:world`/hub defaults, so the in-process and server transports share one root and no connection can send it. Agents keep the world on the handle (`:session-world`), `switch-session!` re-derives it, and the system prompt, input expansion, `get-commands` and `get-resources` read it; the hub's `:global-resources` row loads user-scope resources once at startup. The header persists explicit creation overrides only; model/thinking changes are session entries and hub settings own reusable settings/resources. The hub also serves the session-time reads a front end used to compute locally: `get-state` carries `:repo-root` and `:git-branch`, `edit-preview` computes the edit diff on the hub filesystem, `get-models` returns the hub catalog (plus resolved scoped ids), `get-resources` carries stored selection/paths/eval verbs, `get-loaded-resources` includes the loaded hub extension list, `get-system-prompt-options` resolves the prompt inputs and project context files on the hub, and `resume-command` returns the complete resume identity (`:session-id`, `:session-file`, `:session-dir`, `:argv`, `:cwd`) plus TTY shell text. `save-setting` persists an allowlisted hub setting, updates live session configs and publishes the config state change; a client writes no settings.edn.

The hub owns the protocol trust boundary (`kmet.app.client.world`): an untrusted socket connection can send run overrides and a cwd under the hub's `:allowed-roots` (default home, process cwd and the session root), but cannot send `:config` or `:presets`; no connection (trusted or untrusted) can send `:session-dir` in auth or creation options or set it through `set-config`; hub-owned policy keys stay refused through `set-config`, and every session-file command stays under the hub session root (load/switch/resolve paths and base dirs, list dir, session-admin base dir, and create/new cwd), while `fork-from` sources, plan/import sources and export targets stay under the allowed roots; folder completion (`folder-completions`) only reads directories under the allowed roots; `edit-preview` reads only under the allowed roots, and `save-setting` accepts only the client-writable settings allowlist (hub-owned keys are refused). A relative folder command resolves against the connection cwd on the hub, and `list-sessions` filters a `:cwd` scope canonically there; the resume selector uses the hub listing/rename/delete operations with no local scan and creates no local session directory. The unix socket is chmod'd owner-only. Ask-all is a hub/session policy too: `:permissions {:policy :ask-all}` in settings mounts the policy on each agent's child ctx when no composition row or preset provides one. `/reload` is a hub command that re-derives every session's world/prompt, publishes `:session-start :reload` to attached clients, and reports `:restart-required true` with the pending rows when a removed provider leaves a dependent `:pending`; composition edits remain restart-required.

The TUI's client carries the session-state projection (`get-state`) and
settings commands; `kmet.ui.client` is protocol-only and keeps no local-engine
fallback. Stable fields are cached on the engine handle and invalidated by the
records that can change them (`:model-select`, `:thinking-level-select`,
`:session-state-changed`, `:session-start`, `:stream-gap`) or by the mutation,
so repeated frame reads cost one request per change; every hub mutation that
changes cached session state publishes `:session-state-changed {:field …}` so
the other attached clients converge too. Remote slash-command input checks and
executes hub commands through the server's check/executor: extension
commands, portable builtins and the session-affecting interactive builtins
(`/new`, `/resume`, `/fork`, `/clone`, `/tree`, `/import`, `/share`,
`/session`, `/settings`, `/model`, `/thinking`, `/scoped-models`, `/tools`,
`/config`, `/followup`, `/reload`, `/login`, `/logout`), which run on the hub
over one-shot interaction flows. Pure view/config commands (`/help`,
`/hotkeys`, `/quit`, `/copy`, `/theme`) stay in the client that renders them;
`/help` and autocomplete merge the hub `get-commands` catalog with those local
view commands, and `/units` runs on the hub's process root. Session creation, resolution, moves, imports,
exports, prompt rebuilds, session-file preflights (`read-session-header`
with its `:missing-cwd` answer, `plan-session-import`, `fork-from`, folder
completions), and live reads/mutations are protocol commands whether the
transport is in-process or a socket; the session view carries the hub's
`:persisted?` flag, the resume selector scopes `list-sessions` on the hub
with the hub's rename/delete operations, has no local scan and creates no
local session directory, and transcript/tree/exports read protocol entries
rather than local files. The
two transports share the connection-world defaults (`kmet.app.client.world`)
and the receive-side contract (records, listeners, replay-on-subscribe, reset
gaps), so session creation and auth options take the same flow and either
transport sits behind `:client`. The connection carries `:cwd` and explicit run overrides, never a
loaded config; the hub derives each session's config and resources from the
session cwd (`kmet.app.session.world`). Every command payload is projected to EDN (`kmet.app.protocol`)
before dispatch and `:ui-request` records are projected before they enter a
session stream, so live control objects such as abort atoms and functions never
cross the protocol. Outbound records are projected too: a non-EDN response
becomes a correlated failure response, a non-EDN stream record is dropped
before it enters the ring or a wire, and an unexpected socket end reaches
listeners as a `:transport-closed` record. `:respond` is scoped to the attached
session and requires an attachment, and an initiator-scoped pending question
only accepts its originating connection; an attachment change or reset gap
clears the receive ring for the next replay.
`kmet.ui.test-client-guard` holds an explicit allowlist of shared namespaces
plus the documented local-only surfaces UI code may require (in-process
extension host for renderers and local UI capabilities, plugins/composition
editor and local themes/keybindings) and keeps server-runtime, hub and
concrete socket-transport namespaces out; session lists, headers, resume
commands, exports, settings, model catalogs, environment, prompt-option and
resource reads cross the client seam. The client seam requires an attached
connection for every read and mutation: no local engine, session-file,
model-catalog or command-registry fallback remains. `kmet.ui.test-client-conformance` runs the same
TUI flow over a fake, in-process and socket connection. The in-process
extension host stays local-only (services and callables, not EDN); attached
clients mount no host and read no process-wide extension surface. Extension
commands, event hooks and hub-owned session events run with the session
context bound, so they read that session's live session, runtime capabilities
and front-end port rather than a mode-wide slot.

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
lets a dialog give up; the gate imposes no deadline). The hub (an in-process
`:tui` run and the server profile) sends an `:ask` as a `:request` record on
the session stream and waits for the client's `:respond`; the TUI event handler
renders the question and answers through the same protocol path over either
transport, headless answers with its configured default, and `:hub-ui`'s
`:request!` is the generic dialog channel.

The policy is hub-owned. Settings may name it (`:permissions {:policy
:ask-all}` or `:allow-all`); the agent driver provides it on each agent's
child ctx when no composition row or preset already provides `:permissions`.
`:bundle/gated` stays the reusable composition bundle (and `:rpc-ask` its RPC
stack); `:tui-ask` was retired in favour of the settings policy, so local,
attached TUI and web clients only render approval requests and answer through
`:respond` (first answer wins).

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
yet with `kmet.app.libs.ranking` — the shared scorer for `/mcp search`, eval
help and the MCP catalog — and loads every match, so the next request declares
them.
The ranker document is the tool's name, server, configured keywords,
description and parameter names/descriptions, read through local `$ref`s into
`$defs` (a definition nothing references is not searchable). Its description
is a constant (registering a source never rewrites a cached schema)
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
  call, `:incomplete` when a tool ignored the abort. Successful file mutations
  (bare verbs or bridged edit/write mutation tool calls) also leave
  `:details :mutations` (`:path`/`:content` for writes, `:path`/`:diff` for
  edits) that the TUI renders in the result body. Inner results never enter
  the transcript, the session or the context, and no tool-execution event is
  emitted for them; the only things the model sees are emitted text and form
  values, the images and the result map.

**`eval`** (`kmet.app.eval.tool`, mounted by the `kmet.app.eval.plugin` row)
is the persistent counterpart: one SCI context per session (built lazily on the
first call), its interrupt holder, per-call namespaces and a call lock, sharing
`kmet.app.tools.script`'s capability surface, capture, deadline/abort and
result assembly but not the tools bridge (there is no `tools` namespace). Its
direct core verbs and source verbs still see the run's cwd, shell, session env
and skill resolver: those live in the per-call script state, not only in the
bridge. Definitions persist across calls in the session; every call starts
in `user`, and a call-local `in-ns` does not carry over. Because a defined
verb makes later calls order-dependent, the loop runs a batch containing a
top-level definition in source order, while definition-free evals keep the
parallel batch (`:serial-group` queues a session's evals; a queued eval's
clock starts when it runs). `/eval` verbs (`list`, `index`, `describe`,
`drop`, `move`, `reload`, `sources`, `help`, plus source-contributed verbs)
and the tool are the row's two effects; their spellings and arguments live in
`kmet.app.eval.command-verbs`. The handler starts the session's environment
through the service's `:ensure!` before dispatch (except for `reload`, which
builds itself), then runs commands against it. `list`, `describe`, `sources`,
`drop` and `move` still fall back to disk with an `Eval inactive` notice when
no environment can be built; an unknown leading name that resolves to a
definition or source verb is a `describe` shorthand. The row mounts no separate eval source for the core
verbs, and there is no `tools` namespace.

**Persistence.** Two durable layers: global `<agent-dir>/eval/<ns>/<name>.clj`
and the session cwd's `<agent-dir>/eval-scopes/<shared-cwd-key>/<ns>/<name>.clj`,
both using the shared injective session-dir encoder. Global loads before cwd;
a name's stack is `[global cwd]` with live shadowing global, and new names
default to cwd. A successful top-level definition with a non-blank docstring is
written immediately (a `defmethod` is written with its loaded multimethod); a
definition without a docstring stays session-only, its result says `live only,
not saved`, the manifest lists it as session-only and `(help 'name)` shows no
docstring. Redefining a saved name with a docstring rewrites its existing file
and keeps its layer; without one, the live redefinition is not written.
`(save 'name "doc")` saves a live-only definition without re-evaluating,
inserting the docstring and writing the record; it refuses an already-saved,
source-provided or extension name, an unsaved multimethod's method, and kinds
without a docstring slot (`declare`, `defonce`). `(move 'name :global|:cwd)`
moves a saved definition without re-evaluating and refuses collisions,
same-scope moves and source or unwritten targets. `drop`/`(forget 'name)` target
the active record by default (scoped drops pick a layer), delete its actual
file, unbind the live name and re-evaluate the next record; dropping a
non-active record deletes only its file. All targets resolve first, partial
multi-address files are refused, and a mounted source shadow is reported as
`restored`.

**Loading and lifecycle.** The first eval scans and evaluates both layers; a new
session or restarted process loads them, while an already-built environment
refreshes only on `/eval reload` (which builds a fresh sandbox, replays
session-only definitions, and keeps the old environment on failure). A file
that parses but fails to evaluate stays indexed as a failed record and is
reported on the first eval; redefining one of its names rewrites the file and
clears the failure. Build failures are reported once on the next result and
remain visible in `/eval list`. Files load sorted by path within a layer; a
global definition cannot depend on a cwd one, and interdependent files can load
out of order. A definition file is the defining form only — `(ns …)` requires
are not stored, so the standard aliases and core refers replay and anything
else must be self-contained; a generated `(ns …)` form runs before the
aliases. A timed-out or aborted call is not tracked because its interpreter may
still run; a failed write/delete/unbind is reported and leaves the old file or
live definition until restart. A session environment and its lock are retained
until the agent is disposed; sessions in one home share files, not live state.
A cwd scope is one layer per normalized cwd (worktrees and subdirectories are
separate; the key is normalized, not realpath). Interpreted build code has a
per-file deadline and overall budget; host-blocked top-level code keeps the
sandbox's interrupt-grace limitation, and source functions are synchronous
extension code (not interrupted — keep them fast). Definition report lines go
after the script's output budget.

**Output, results and help.** Like codemode, eval evaluates top-level forms in
order: earlier non-definition values print one bounded line each, the last in
full, emitted text interleaves, and an error names the failing form and what
already ran. Successful file verbs leave a `:details :mutations` trace
(a write has `:path`/`:content`, an edit `:path`/`:diff`); the
TUI renders each mutation's full edit diff or full syntax-highlighted write in the
eval result body even when collapsed, and compacts those calls in the eval call line to
`(verb path ...)` (dropping string payloads only the elided params read). `(result)` lists a bounded per-session ring of recent call
outputs/errors newest first; `(result :last)` reads the newest, `(result ID)`
the first 6,000 characters and `(result ID :offset N :limit M)` a slice. A call
using `result` is not stored back, outputs keep their tail when truncated, and
an errored result carries its id; `(help 'result)` states the contract.
`(help)` is the one-call discovery path (enabled built-in verbs with arglists
and one-line summaries, mounted source count/entry-point lines, library counts
and failures, and the `(help :surface)` pointer); `(help :source-id)` expands a
source's description and verb catalog; `(help 'name)` reads the exact docstring
(and following `;;` prose), `(help 'name :source)` its defining form and
`:file`; a string ranks names, summaries, doc lines, arglists, parameter schema
text and source keywords and returns the top five. `(help :surface)` renders
the aliases, copied namespaces, bundled roots, class surface, limits and moved
core prose recorded when the environment was built, while `(all-ns)`/
`(ns-interns 'ns)` stay the live authority; a require boundary error names the
same categories. Unknown help
returns the nearest spelling and one usage line.

**Library records and manifest.** Every library record carries `:doc` and
`:arglists` parsed from the defining form without evaluation; `/eval list` and
the prompt manifest show them. The service `:describe` reader resolves a
library definition, a source-provided key or an unwritten live definition as
`{:name :kind :doc :arglists :file :scope :source}`, with optional `:parameters`
and `:keywords` for source entries; `:source` is the stored defining form (no
generated `(ns …)` header) or retained in-memory form, and `:file` is nil for
source and unwritten entries. Source verbs carry the same keys as `:meta` on
their values (`(meta #'license/add!)`), validated by `normalize-source`.
Prompt start appends one hidden `:eval-library` custom message
(`sync-eval-library-listing!`) only when its text changed, while
`eval` is selected: mounted sources list bounded verb names from `:verb-names`
registration metadata (250 chars per source, 2,048 chars for the section;
arglists and docs stay behind `(help :source-id)`), then definitions with one
line each (failed first, then loaded, then session-only; whole lines drop
behind `… N more; (help "query")`, failed lines stay ahead of loaded ones
under a 4,096-char hard budget). The manifest never invokes a source; a
dynamic catalog supplies a 0-arg `:verb-names` fn. `:details :loaded` reports a bounded
preview with `:loaded-count`, `:failures` carries every failure, and a previously
listed set that empties gets one correction; none of it rebuilds the system
prompt.

The sandbox's source helpers live in `kmet.app.eval.{definitions,library,results,persistence,seed,env}`.
`read` accepts `:offset`/`:limit` or `:start`/`:end` (inclusive, 1-indexed),
`:tail`, and `:as :lines` returning
`{:path :start :end :total-lines :lines [{:n :text}] :truncated?}` (verb-only;
the read tool keeps pi's raw-text contract). `glob` lists files and directories
matching a glob (directories end with `/` and appear when they contain a
visible file at any depth); `grep` returns
`{:matches [{:path :line :text}] :skipped :skipped-count :truncated? :files}`.
Both honor git's file list in a work tree, share safe traversal outside it, skip
binary/oversized files, accept `:exclude` globs, and validate relative
`/`-separated patterns as text. `bash` is the plain-output shell verb (`:cwd`,
`:timeout`, `:max-lines`, `:max-bytes`, `:as :map`; a nonzero exit is normal);
namespaced `babashka.process/sh` keeps the process map. `help` and `describe`
are installed in `clojure.core` and shadowable; the alias prelude refers core
verbs unqualified.

The bridge pool is process-wide **by decision** (a bound, not a setting):
per-run state travels in `:bindings`, and the cell is in
`kmet.app.test-process-state`'s ledger.

## Pluggable UI

`:ui` is a capability service, not an inherited widget set. Required of every
provider: `:kind`, `:render-tree`, `:request!`, `:capabilities`; everything else
(`:widget-set`, `:input!`, `:notify`) is optional and must be named in
`:capabilities`, so a consumer asks what the provider it has can do instead of
probing. `kmet.app.ui/check` fails at the mount, naming the provider and the
missing key, and `port` gives the provider's ABI map — the capabilities a
session's extension front-end surface carries.

The providers the tree ships are `:ui/headless` — nothing renders and every
dialog answers the ABI's own default, so it is the base of the print/rpc stack
rather than a stub — and `:hub-ui` (`kmet.app.hub/ui`, an in-process `:tui` run
and the server profile), which turns a run's dialog and extension output into
`:ui-request` records on that session's stream. `:hub-ui` supplies the port on
every hub session's front-end surface (`kmet.app.front-end/surface`, published
on the session handle); there is no process-wide install, so two sessions in
one process keep their own mode, port and sinks. An in-process TUI registers
its front-end-only capability map with the session hub (`:set-local-ui!`), so
extension capabilities such as `ui-custom`, local widgets, custom
editor/header/footer and shortcuts stay available locally while the hub
provider's wire output, dialog requests and approval asks stay authoritative
and travel the session records. Attached clients mount no UI, approval provider
or local extension host: they answer records through `:respond` and render EDN
entry/tool/dialog data with built-in defaults. Renderer functions and
`ui-custom` factories are not protocol data; custom interactive extension
widgets are a documented web parity gap, so a web client never needs the TUI or
Clojure extension host. A `ui-tk` provider and a web provider are separate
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
interactive is `kmet.ui.tui`. The single `:tui` profile runs the same mode in
both cases: an in-process run mounts the hub's `:hub-ui` and `:approvals` rows,
while an attached run mounts neither; a row naming a plugin by var makes that
composition possible (a rank-3 provider costs a rank-2 mode no require). `kmet.test-layer-guard` holds the boundary in both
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
- **A reload never waits for a removed provider.** `/reload` is a hub command:
  it remounts mounted extension rows, reloads provider/model catalogs, settings
  and global resources, re-derives every session's world and prompt, and
  publishes `:session-start :reload` to attached clients. It does not recompose
  rows: composition edits (`kmet plugins`, patch files) remain restart-required,
  and a reload that leaves a dependent `:pending` after a provider disappears
  answers `:restart-required true` with the pending rows (`:pending`) instead
  of waiting.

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
  processes, concurrency, HTTP, JSON, auth). They may require each other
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
alive; the reaper disposes an idle unattached agent without touching the log
and releases a reaped persisted session's in-memory copy for reload.
The server serves the same registry connection by connection. The single `:tui`
profile always opens a `:client` connection and resolves, creates or loads its
session through the protocol. The TUI sends its launch folder as the
connection's `:cwd`, which is also the default for `:new-session`; a `/new`
folder argument overrides it. With no target that client is in-process over the
composition's registry, whose `:hub-ui` and `:approvals` rows send dialogs and
permission asks to the session's subscribers; with a server target the
`:when :remote` rows mount the socket client instead of the local hub, so
several terminal clients can share one server session. Every hub runtime row
and the extension host are `:when :local`; an attached client mounts only the
shared logger/world, the deferred socket client and the mode, with extension
rows skipped by role and no local extension runtime
(front-end extension reads degrade to the empty defaults). The TUI event
handler is the same either way: it consumes `:ui-request` and approval
`:request` records
and answers with `:respond`. The front end builds no agent and reads no
registry or local engine handle; the client's connection is its only session
access.
`--resume` opens on an empty landing session (a new session that writes no
log until its first assistant message) so the layout attaches a real session id before
the picker opens; choosing a stored session switches the attachment to it and
cancelling keeps the fresh session.

The event stream is the API. `kmet.app.events` owns the vocabulary and the
owner a registration carries; `on!` registers through the registrant's ctx, so
a listener hears only its own subtree, and `emit!` dispatches by the mode the
event declares. `kmet.app.wire` is the projection a headless consumer reads. A
front end that needs data not on the stream extends the event, not the reader.

The hub loads the user-scope skills and prompt templates once through
`:bundle/minimal`'s `:global-resources` row, before any session is created;
no mode or front end starts that load itself. Extension UI and runtime
capabilities travel with each session's `*agent-context*`: the handle
publishes its front-end surface (`:mode`, `:has-ui`, the UI `:port`, optional
output sinks) and its runtime capability map. A run binds the same context, and the session registry binds the entry's
context around extension commands, event hooks and session lifecycle
operations, so handlers see their session even before an agent exists. There is
no process-wide front-end install; an unattached extension fiber reads the
headless defaults. The hub owns session events (`:session-start`,
`:session-shutdown`, `:session-before-tree`, `:user-bash`, resource discovery);
protocol clients invoke those hub operations instead of synthesising events.
Dialogs ask through the session's request/respond path, and the degraded
headless answers and capability table are in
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

The per-change rules (fs/process/string/io only, the `kmet.net.http` boundary,
`:bb`/`:jolt` reader conditionals, no Java type hints) are in root `AGENTS.md`
§ Portable Clojure. The architecture-specific consequences:

- Durations and deadlines use `kmet.host.concurrent/monotonic-ms`, never
  `System/currentTimeMillis`; the wall clock is only for absolute values and
  externally-produced wall-clock data.
- `kmet.app.core/-main` ends with `System/exit`: Jolt waits for non-daemon
  threads before exiting, so the explicit exit covers the agent pool and any
  thread stuck outside it.
- `babashka.fs` and `babashka.process` are built into babashka and vendored by
  Jolt; only the JVM resolves the Maven copies.
- On Termux use `$TMPDIR` or another explicit writable directory rather than
  `/tmp`. Normalize zip entry separators and `fs/relativize` results before
  containment checks or path segment use.
- The shell setting resolves a custom path first, then `/bin/bash`, `which
  bash`, and `sh`; Windows uses Git Bash and WSL uses the WSL shell.

## Development workflow

The task implementation lives in `tasks/kmet/tasks/`; packaging is in
[`docs/building.md`](building.md). `bb tasks` and `bb <task> --help` are
authoritative. Use the changed-file loop (`bb test-changed`,
`bb test-ext-changed`, `bb lint-changed`, `bb format-check-changed`) while
iterating; the full gates (`bb test`, `bb test-ext`, `bb lint`,
`bb format-check`, `bb check`, `bb check-catalog`, `bb check-model-data`,
`bb check-bundled-extensions`) run in the nightly workflow and before release,
with lint requiring zero findings. The nightly workflow also runs the JVM twin
suites after checking out pinned siblings via `scripts/ci/checkout_siblings.clj`;
the only per-push/PR check is attribution. `jolt metrics [dir] [out]` is a
Jolt-only report, not a gate.

The dev host uses the sibling checkouts from § Project structure; default
coordinates stay pinned, so a fresh checkout builds without them. `jolt`
invocations that read `deps.edn` take `-A:dev`.

nREPL: `bb nrepl` (7801, no port file), `bb nrepl-jvm [port]` (7803) and
`jolt -A:dev nrepl-server 7802`; JVM and Jolt share `.nrepl-port`, so pass a
port when both run. Restart after protocol, record or macro redefinitions. The
TUI cannot be driven from a REPL — use print mode or `scripts/capture/`.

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
| `kmet.ui.test-client-guard` | UI sources require only the explicit shared allowlist or documented local-only surfaces (no server runtime, hub or concrete socket transport); the client seam is protocol-only; neither imports host-specific socket classes |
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
