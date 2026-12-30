# kmet design record: open seams, limits, declined options

This is the record of what did not ship and why. The current architecture is
[`docs/architecture.md`](../../../../docs/architecture.md), the kernel
[`srce.md`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md)
and the extension contract [`extension.md`](extension.md).

## Prior art: DSH

DeepSeek Harness (MIT) informed five app decisions: the `:agents`/`:sessions`
split (live handles vs append-only log), the loop-as-driver that provides
`:agentLoop` so modes wait for it, `--dump-config` composing the row tree with
the boot's patch algorithm, `setup(child-ctx, agent)` composing an agent's
scoped world before publication, and the **profile/bundle/patch** composition
model with vars and extension ids in place of npm package names. Not taken:
web-first, npm as the plugin boundary (kmet's isolated SCI contexts with a
per-extension `deps.edn` are stronger), and dsh's `plugin_manager`-style live
recomposition (open below).

## Decisions that still constrain a change

- **`:per-agent true` is declined, not deferred.** A preset composes a
  per-agent world, `setup` shadows a service, `isolate` names a realm; a row
  flag nobody reads is what the kernel refuses to ship for `:inject`.
- **The compaction queue records at submit and folds at flush.** A durable
  `:record?` submission accepted during compaction appends its enqueue fact
  immediately; the compaction stage flushes after `:compaction-end` and
  appends one delivery fact after the whole queue is delivered, and a session
  or branch move (or editor restore) appends a drop. The engine owns the flush,
  so headless modes flush too; a crash during compaction leaves the inbox's
  normal pending entry.
- **The code tools are opt-in.** pi ships every built-in on; kmet marks
  `codemode` and `eval` `:default-enabled? false`. Both stay mounted rows
  (`/config` and `/tools` enable them live), but an unset or modifier-only
  `:resources` list never turns them on — only a plain or `+name` entry does.
  They execute model-written code in the agent's context and kmet has no
  project-trust gate, so the baseline cannot depend on the settings source.
  `:default-tools` and `:enabled-tools` are retired.
- **`resume!`'s record is the session header.** The log is the durable record;
  an agent store would be a second one.
- **The hub owns the session world.** A connection brings `:cwd` and
  explicit run overrides, not a loaded config (`:auth :config` is refused). The
  hub derives each session's config and resources from the session cwd —
  defaults < global settings < `<cwd>/.kmet/settings.edn`, project
  skills/prompts/context files and selection from that cwd, layered over the
  process's extension registrations. Derived config is never persisted: the
  header keeps explicit creation overrides, model/thinking changes are session
  entries, and reusable settings/resources persist in hub settings files.
  `--session-dir` is a hub process setting resolved at startup on the
  `:world`/hub defaults (the CLI flag wins over settings); the in-process and
  server transports use the same root, no connection can send it in auth,
  create-opts or `set-config`, and no client creates or scans a session
  directory. User-scope skills/prompts load once at hub startup through
  `:bundle/minimal`'s hub-local `:global-resources` row (deferred like
  `:world`), not by a mode or the TUI layout; `/reload` keeps the reload path.
- **The protocol handshake is exact-build.** `:hello`/`:ready` carry
  `:kmet-version` (`kmet.app.version/kmet-version`) and `:auth` must repeat it;
  a missing or mismatched version is refused and closes the connection, with no
  cross-version compatibility shim. Interaction kinds and answer shapes match
  that exact build: unknown kinds are refused, descriptors are plain EDN (no
  Hiccup, functions or TUI-only keys), and `:respond` carries an EDN answer map.
- **The hub owns the protocol trust boundary.** A socket connection may send
  run overrides and a cwd under `:allowed-roots` (default home, process cwd
  and the session root), never `:config`, `:presets`, `:session-dir` or
  hub-owned `set-config` keys; session-file commands stay under the session
  root, and a unix socket is owner-only. Session-file/path preflights run on
  the hub too: `read-session-header` reports `:missing-cwd`,
  `plan-session-import` returns the hub's plan and missing-cwd answer,
  `fork-from` copies and switches on the hub, `folder-completions` walks only
  allowed roots, `list-sessions` filters its `:cwd` scope canonically there,
  and the session view carries `:persisted?`; a client opens no local session
  file or session directory, the resume selector has no local scan, and
  `:session-dir` is refused from every connection (not only untrusted ones). Ask-all is a hub/session setting
  (`:permissions {:policy :ask-all}`) provisioned per agent, not a profile;
  `:bundle/gated` remains the reusable composition bundle. The same boundary
  covers hub-owned reads and writes: `edit-preview` reads only under
  `:allowed-roots`, and `save-setting` persists only the client-writable
  settings allowlist (hub-owned keys such as `:permissions`, `:allowed-roots`
  and `:session-dir` are refused).
- **A reload reports a removed provider; it never waits.** `/reload` reloads
  the mounted extension rows, catalogs, settings and session worlds and
  publishes `:session-start :reload`, but never recomposes rows. A dependent
  left `:pending` after a provider disappears is reported in the reload result
  as `:restart-required true` with `:pending`; composition edits remain
  restart-required.
- **The hub owns hub commands; front-end view commands stay local.** The
  hub command catalog (`get-commands`, filtered by `:frontend`) carries
  extension commands, portable builtins and the session-affecting
  interactive builtins (`/new`, `/resume`, `/fork`, `/clone`, `/tree`,
  `/import`, `/share`, `/session`, `/settings`, `/model`, `/thinking`,
  `/scoped-models`, `/tools`, `/config`, `/followup`, `/reload`, `/login`,
  `/logout`), which run on the hub over the one-shot interaction flows.
  Remote slash-command input checks and executes them through the hub command
  check/executor. Pure view commands (`/help`, `/hotkeys`, `/quit`, `/copy`,
  `/theme`) stay in the client that renders them; `/help` and autocomplete
  merge the hub catalog with those local view commands, and `/units` renders
  the hub's process root.
- **Interactions are scope-delivered and use the pending-request path.**
  The protocol `:dialog` command publishes a `:ui-request` interaction
  descriptor on the attached session (`:kind` confirm, select, input, editor,
  form or wait; `:source :hub|:extension`; optional items/fields/actions/
  default/timeout/scope), waits for its `:respond` answer map
  (`:request-resolved` carries the outcome), and defaults to `:initiator`
  delivery: only the requesting connection receives and replays the record,
  answers it and sees the resolution; detaching or a session move cancels it,
  and only its origin can answer. An explicit `:scope :session` broadcasts to
  every subscriber (first answer wins, late replay, last detach dismisses);
  the socket client's `:request!` uses this path with no local fallback.
  Hub-run and extension prompts (`:ui-request`, approvals) default to
  `:session` broadcast; a descriptor may override scope, but an initiator-scoped
  prompt needs an originating connection. A secret descriptor (`:secret? true`,
  top-level or field) always forces `:initiator` and is never broadcast so
  credentials cannot leak to other clients. Multi-step flows are hub state too:
  `:sessionRegistry` owns each flow's record, per-flow cancel signal and
  one-shot pending steps; hub commands receive a small `:interaction` helper
  that runs flow work on hub worker tasks with the session context bound.
  A flow step opened with `:open!` exposes its answer handle and can be
  dismissed programmatically (`:request-resolved :resolved`) when hub work
  completes, without cancelling the flow.
  Client-command flows default to `:initiator` steps and hub-run flows to
  `:session` steps, with a per-step `:scope` override and secret forcing
  `:initiator`. Clients keep only view state and may call read-only hub APIs
  during an interaction; stale/out-of-order answers are refused and a hub
  action is computed from validated steps, never from a client-assembled final
  state. Timeout, disconnect, session move and entry dispose cancel and clean
  up the flow. Initiator-scoped records and resolutions are visible only to
  their origin; session-scoped ones replay to late subscribers, and the last
  subscriber leaving or a session move resolves pending questions `:detached`.
  A dropped-record stream gap is followed by `get-ui-state` to resync stateful
  output.
- **Approvals wait; extension dialogs time out.** An `:ask` has no deadline by
  design: it waits for the first `:respond`, the run's cancel signal, or the
  last subscriber detaching (a deny with `:request-resolved :detached`). An
  extension dialog has a hub deadline (`:request-timeout-ms`, five minutes by
  default) and takes the ABI default for its kind (`:confirm` false, the rest
  nil) on timeout or cancellation, publishing the resolution in its delivery
  scope (every attached client for a session-scoped prompt).
- **Interactive bash is a hub operation.** `bash`/`abort-bash` run the
  session's one `!`/`!!` command on a hub worker with the session cwd,
  `KMET_*` env and shell settings. The run emits `:user-bash` for extensions
  with the session context and cancel signal bound, streams `:bash-start`,
  `:bash-output`, `:bash-cancel` and `:bash-end` session records, and records
  the result through the agent's `add-bash-result!` path (queued while a turn
  streams, flushed on settle or abort). Session moves and branch changes cancel
  an active command and wait for its result before moving (late results past
  the deadline are dropped); a disconnect leaves the hub command running and
  recording. Front ends render the records and send `abort-bash`; they run no
  bash process.
- **Every cached session-state mutation broadcasts.** A hub mutation that
  changes config, scoped models, run options, queue modes, image blocking,
  HTTP timeouts, active tools, system prompt or session entries publishes
  `:session-state-changed {:field …}` so every attached client invalidates its
  `get-state` and session caches. A hub `save-setting` write updates live
  session configs for that path and broadcasts the same config field.
- **`:auth` credentials are process-wide by decision** (phase 1 is one
  principal); multi-tenancy later is `token → principal → child ctx`, above
  agents. `/login` and `/logout` are hub-owned one-shot interaction flows over
  the command executor, so in-process and attached clients share them:
  provider/method selection is a `:select`, the API key an initiator-scoped
  secret `:input`, OAuth browser URLs and device codes cancellable `:wait`
  descriptors, and an OAuth wait is dismissed programmatically when sign-in
  completes. Account aliases are written to the hub `models.edn`. Every
  credential or alias mutation reloads the hub model config and publishes
  `:session-state-changed {:field :models}` to every session; clients
  invalidate their cached model catalog and refresh the footer provider count.
  The hub serves the model catalog through `get-models` so aliases declared on
  the hub reach clients. Remaining front-end-only surfaces are extension CLI
  flags, contributed themes/keybindings and the plugin/composition editor.
- **The hub serves session-time environment, resources and settings.**
  `get-state` answers `:repo-root` and `:git-branch` for the session cwd;
  `edit-preview` previews on the hub; `share-session` runs `gh` there;
  `get-resources` carries the stored selection, hub settings paths and eval
  verbs; `get-loaded-resources` carries the hub extension list; `get-models`
  returns the available catalog plus resolved scoped ids, and the footer and
  extension context read the hub's `:model-record`; `get-system-prompt-options`
  resolves the custom/append prompt, runtime cwd and context files on the hub;
  and `resume-command` returns the complete hub resume identity
  (`:session-id`, `:session-file`, `:session-dir`, `:argv`, `:cwd`) plus the
  TTY shell text, so the OSC 7577 reporter works over both transports. Clients
  hold no local registry, model-catalog, session-file or command-registry
  fallback; every read and mutation requires an attached connection.
- **Extension renderers and widgets are not protocol data; a web client
  needs no TUI or Clojure extension host.** Renderer functions (message, entry,
  tool, markdown transformer, `ui-custom`) stay in the hub extension host and
  are unavailable to remote clients; the local front-end capability map
  (`set-local-ui!`: widgets, custom components, custom editor/header/footer,
  shortcuts) is an in-process extension-host surface with a documented web
  parity gap. Clients render EDN entry/tool/dialog data with built-in default
  renderers; renderer filesystem fallbacks (edit preview, repo-root walk) were
  removed where the hub supplies the data, while built-in defaults stay.
  Custom entry `:data` and custom message `:content`/`:details` are projected
  to EDN at append, so session views stay serializable.
- **A teardown and a setup may both hand work back; the kernel never waits.**
  A disposer that cannot finish inline returns an undelivered promise and
  `dispose!` reports `:undoing [{:label :handle}]` for the lifetime owner to
  await: `shutdown!` at exit, the extension host for an async `shutdown` (only
  code release is deferred), and a reload before remount. A body that cannot
  finish inline answers `{:srce/setup p}` and stays `:starting` until the pass
  settles it (`srce.md` §4). Declined are the `:loading`/`:unloading` state
  machine, `fiber.await` and a kernel-owned drain: they need the submission
  queue's resume path (`srce.md` §8, §10).

## Open at HEAD

### 1. The composition tool, and the vocabulary to report it

Composition is edited by humans (`kmet plugins` and patch files) and has no
model-facing surface. What is open is a `:tool/kmet_manage`-shaped row over the
existing writers (`kmet.app.extensions.layers`,
`kmet.app.packages-cli`), returning `:applied` / `:restart-required` with the
reason, permission-classed like dsh's `plugin_manager` (danger-full-access or
an approval per call). It inherits the undecided question of **live
recomposition**: diffing a new row list against mounted fibers and
mounting/disposing the delta is kernel-shaped, worth scoping first to leaf rows
(`:ext/*`, `:tool/*`) whose disposal no dependent re-resolves. Without it the
tool answers `:restart-required` on every enable.

### 2. The tool gate is a call site, not a row

The policy check is the tool point's innermost `next`
(`kmet.app.tools.invoke/tool-point` calling `kmet.app.permissions/check`), not
a hook a row installs, so a profile cannot replace the gate's *shape* as it
replaces `:retry-policy` or `:loop-guard`. The policy and approvals seam are
services; the gate's placement is not yet.

### 3. The script sandbox's evaluator, and process isolation

`codemode` evaluates on SCI on every host. On Jolt, the native loader's
`eval-in` makes a native evaluator constructible — per-call context, require
gate, bridge, capture and engine-timer abort — but adopting it trades the
capability restriction for native fidelity, speed and stronger abort coverage:
class resolution becomes the host's, the require gate is advisory for fully
qualified references, and host var mutation becomes global. SCI stays the
default until that contract decision is taken. The hard-isolation tier is a
separate process (a lean `kmet --script` or RPC-shaped script mode), the only
way to kill a runaway script; it waits on a measured need or a second consumer
(a subagent tool, an editor embedding). A native per-call context would retain
one loader per call until the upstream eviction fix lands.

### 4. Live recomposition of dropped providers

The restart answer is decided: a reload that leaves a required dependent
`:pending` after its provider is permanently gone reports `:restart-required
true` with the pending rows, and composition edits stay restart-required;
the composition tool (§1) inherits that answer until live recomposition
exists. What remains open is that recomposition path itself — mounting and
unmounting the delta of lost rows instead of restarting the process.

## Not doing

- Forking the repo, or rewriting `kmet.host.*` / `kmet.net.*` / `kmet.ai.*` /
  `kmet.tui.*` / `kmet.tk.*` / `kmet.loader.*`.
- Multi-user accounts, quotas or an ACL model in phase 1 (one principal).
- `:ui/web` before a second toolkit provider proves the capability contract;
  `ui-tk` is its own development.
- Binding the server beyond loopback before a process-isolation tier.
- Per-capability extension rows in v1: an extension is one lifecycle row.
- The pi-alignment deferred families: session-format migration, browser
  transport, telemetry.
- Rewriting the TUI as view-model + renderer — the front end's work was file
  moves and two seams, not a restructure.
- A row flag or service key with no reader, and a second registry beside the
  services (`:registries`, `:modes`, a per-process tool table).
- A `:bundle/ptc` / second `:toolExecutor`: the bridge serves 2% of `codemode`
  calls and no batching, so a second presentation mode has no consumer.
- A `reachesTools`-style declaration on the discovery tool: kmet states the
  fact where it keeps one — `:exposure` on the tool definition — and derives
  widening from the selection over the table and contributed catalog, which
  cannot go stale. A promoted tool's calls are policy-checked by name. If a
  second discovery tool ever exists, the port is an internal `:reaches` key.
- The kernel's own exclusions (JS syntax, loader/HMR/console packages, the
  plugin market, async stack splicing) are in
  [`srce.md`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md).
- A second resource-selection surface: `:resources` (global list plus project
  delta) is the only persisted selection, `/tools` is the session override and
  `kmet plugins` is composition. Per-command, whole-eval-source and per-theme
  selection, project-scope absolute lists, live recomposition and a generic
  extension API for persisted selection stay unbuilt; there is no offline
  selection (an unavailable entry can be forgotten, not edited), and MCP tools
  are `:sandbox` sources, not `/config` rows (their eval verbs are).
