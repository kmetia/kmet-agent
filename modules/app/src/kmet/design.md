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
- **`:auth` is process-wide by decision** (phase 1 is one principal). A
  connection brings `:cwd` and its full loaded `:config`, not credentials;
  multi-tenancy later is `token → principal → child ctx`, above agents.
- **Extension renderers are not protocol data.** Renderer functions (message,
  entry, tool, markdown transformer, `ui-custom`) stay in the hub extension
  host and are unavailable to remote clients; clients render EDN entry/tool/
  dialog data with built-in defaults. Custom entry `:data` and custom message
  `:content`/`:details` are projected to EDN at append, so session views stay
  serializable.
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

### 3. Extension UI outside a run still lacks full client output rendering

The hub routes blocking extension dialogs and output records through the
session's front-end surface (`:hub-ui`, carried on the session handle's
front-end map and bound in `*agent-context*`), so output calls from a run, a
hub command handler or an event hook publish `:ui-request` records on that
session's stream. Every hub operation binds the session context; an extension
fiber with no session binding reads the headless defaults rather than another
session. Within a run, question and output records enter the session replay
ring, a late attach replays pending questions and a `:ui-state` snapshot, and
settlement publishes `:request-resolved`. What stays open is client-side output
consumption: the TUI answers dialog and approval records and ignores other
output methods, and its listener blocks while a dialog is open, so answers,
timeouts or gaps from another client wait until the dialog closes.

### 4. The script sandbox's evaluator, and process isolation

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

### 5. A permanent provider removal has no restart vocabulary

A required dependent whose provider is permanently gone goes `:pending` and
stays there, the same state a failed provider leaves. A reload that provides
the name again satisfies it, but a permanent removal (an extension unload that
provided into the app root, or deleting a composition row) has no answer beyond
"restart the process". Decide whether the composition tool (§1) reports
`:restart-required` or leaves the dependent pending, and test both paths; do
not leave an unbounded wait.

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
