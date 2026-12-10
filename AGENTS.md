# kmet agent guidelines

Cross-cutting decisions only; area rules live beside the code. Read the owning
topic document before changing an area, and update it in the same change.

Functionality follows pi (`~/src/cvstree/pi/`; gaps in
[`docs/pi-alignment.md`](docs/pi-alignment.md)); architecture follows DeepSeek
Harness on Cordis (`~/src/cvstree/deepseek-harness/`): one ctx tree, services by
key, `inject` dependencies, unwinding effects, declared event modes, and
everything is a plugin. **New behavior attaches to a documented seam — a plugin
row, a service, an event, or the extension contract — not to a branch in the
entry or a new global.**

## Topic map

The `kmet.loader.*`, `kmet.reakt.*`, `kmet.hikap.*`, `kmet.srce.*`, `kmet.tk.*`,
`kmet.tui.*`, `kmet.host.*`, `kmet.net.*`, `kmet.mcp.*`, `kmet.ai.*` and
`kmet.sklop.*` libraries are separate projects: `../<name>` checkouts in dev,
pinned commits in `deps.edn` (tk in the `:jvm` alias).

| Area | Owner |
|---|---|
| Layout, composition, services, workflow, guards | [`docs/architecture.md`](docs/architecture.md) |
| Open seams, limits, declined options | [`design.md`](modules/app/src/kmet/design.md) § Open at HEAD |
| Kernel: ctx tree, services, inject, fibers, effects, events | [`srce`](https://github.com/kmetia/srce/blob/master/src/kmet/srce/srce.md) (§5/§10) |
| Composition rows, bundles, profiles, patches, mounting | [`sklop`](https://github.com/kmetia/sklop) |
| Host, net, mcp and ai libraries | [`host`](https://github.com/kmetia/host), [`net`](https://github.com/kmetia/net), [`mcp`](https://github.com/kmetia/mcp), [`ai`](https://github.com/kmetia/ai) |
| TUI, components, Hiccup, reactivity, input, rendering | [`tui`](https://github.com/kmetia/tui) (`tui.md`) |
| Tk backend and widget sample | [`tk`](https://github.com/kmetia/tk) |
| Extension contract and authoring guide | [`extension.md`](modules/app/src/kmet/extension.md); [`docs/extensions.md`](docs/extensions.md) |
| Loader design and backends | [`loader`](https://github.com/kmetia/loader) |
| Jolt provider scaffolding | [`jolt/src/jolt/kmet/README.md`](jolt/src/jolt/kmet/README.md) |
| Platform builds and distribution | [`docs/building.md`](docs/building.md) |
| User guides, examples, settings, themes | [`docs/README.md`](docs/README.md) |
| Agent efficiency benchmark | [`scripts/bench/README.md`](scripts/bench/README.md) |

## Inner loop

- `bb start` runs `kmet.app.core/-main`; `jolt start` is the native-host
  equivalent. `bb tasks` and `bb <task> --help` are authoritative for task
  behavior.
- Iterate with `bb changed`, `bb test-changed`, `bb test-ext-changed`,
  `bb lint-changed` and `bb format-check-changed` (or `bb format-changed`).
  Full gates live in architecture § Development workflow; do not run them in
  the routine loop unless asked.
- nREPL is the inner loop: `bb nrepl` (see architecture § Development workflow
  for the JVM/Jolt variants). Edit, reload the namespace, call the changed
  function (`clojure_eval`, else `clj/nrepl-eval`); a `require` and its aliases
  need separate top-level forms. Restart after protocol, record or macro
  redefinitions. A REPL session does not replace the changed-file gates.
- Cold-start matters (load order, extension/config discovery, repros) need a
  fresh process (`bb -e`, scratch script or test; `scripts/repros/`). The TUI
  cannot be driven from a REPL: use print mode or `scripts/capture/`.
- Never hand-edit generated catalogs: `bb generate-models`/`bb check-model-data`
  delegate to `../ai` (`kmet --generate-models` writes user caches);
  `bb generate-catalog`/`bb check-catalog` cover
  [`docs/composition.md`](docs/composition.md).

## Editing

- Prefer structure-aware Clojure editing: `clojure_edit` /
  `clojure_edit_replace_sexp` (or eval's `clj/edit-form` / `clj/replace-sexp`),
  and `clojure_paren_repair`/`clj/paren-repair`. Replace whole s-expressions,
  never text fragments; use the definition-aware operation for a definition.
- Use ordinary text editing for Markdown, comments and prose. Add a docstring
  only for intent, a contract, side effects or an exception; document public
  vars, protocol methods and record types whose behavior is not obvious. Keep
  edits small; run the changed-file formatter after structural edits.

## Cross-cutting decisions

### Tool scripts

Begin every `eval`, `codemode`, `bash`, `powershell` and `nREPL` tool
execution with a short comment on its first line stating what it does, using
the script language's comment syntax. Keep it short and current.

### Portable Clojure

- Use `babashka.fs`, `babashka.process`, `clojure.string` and
  `clojure.java.io`; no `java.io.*`/`java.nio.file.*` imports or Java type
  hints.
- All outbound HTTP goes through `kmet.net.http`; no other namespace may require
  `babashka.http-client` or spawn `curl`.
- Reader conditionals name the host: `:bb`/`:jolt`, never `:clj`. Use
  `#?(:jolt X :default Y)` for a host carve-out; both lint views stay valid.
- On Termux there is no `/tmp`: use the repo (`target/` or a scratch dir) or
  `$TMPDIR` / `$PREFIX/tmp`. Remaining portability rules: architecture
  § Portable host rules.

### Option maps and arglists

Destructure option-map keys in the arglist — `[pattern {:keys [path max]}]` —
not an anonymous `opts`/`args`; when a factory or wrapper is the real surface,
put the same destructuring in `:arglists`. Keys must be visible in `(help)`,
the eval library manifest and a tool's published parameters; a docstring
alone is not enough.

### Time and durations

Durations and deadlines go through `kmet.host.concurrent/monotonic-ms`; never
mix the two clocks in one deadline. The wall clock is for absolute values and
externally-produced wall-clock data (token/JWT expiry, epoch ids, file mtimes,
persisted cross-process TTLs). The TUI timer registry is the one exception
(`kmet.tui.timers/now-ms`, the same `nanoTime` clock) because it is extracted
as a standalone package.

### Errors and logging

Use `ex-info` with a structured `:cause` or `:type` key; let errors reach the
top-level handler. Lifecycle and handled-error logging belongs to
`kmet.app.debug`: `log` for debug output, `log-error` for unhandled errors.

### Shared layers are extended, not copied

Call a facility where it lives; never re-implement it next to the caller. A
variant means extending the lower layer (or nearest shared namespace); a second
implementation is a bug even when it works. Details: architecture § Layer
boundaries; dispatcher list in
[`tui.md`](https://github.com/kmetia/tui/blob/master/src/kmet/tui/tui.md).

### Pre-1.0: the extension ABI is not frozen

The extension ABI carries **no compatibility promise** before 1.0:
`kmet.extension`, its allowed shared namespaces, `extension.edn` and the
`kmet.app.extensions.context` allow-list may change freely.

- **Fix in-repo consumers in the same change.** Everything under `extensions/`
  is an ABI consumer; update its sources, tests and build files with the host.
- **No compatibility shims.** No alias namespace, second allow-list spelling or
  forwarding `def`. A guard states the new rule, never exempts the old.
- **Say it is a break.** A third-party-visible change names the moved surface in
  the commit body; no changelog file.

### Complexity is a budget, not a scoreboard

`bb slop` measures verbosity (clone/rule-flagged lines over SLOC) and erosion
(`CC × √SLOC` mass of functions with CC > 10); hold both, on demand, not in the
changed-file loop. A function past CC 10 does not gain another branch — extract
the case. Extend the shared helper instead of writing a near-copy
(`bb slop --dups`), and retire the path you replace.

## Testing

- Tests use `clojure.test` and live beside their module
  (`modules/<module>/test/kmet/...`); cross-cutting/task-runner tests are under
  `test/kmet/` (tasks in `test/kmet/tasks/`). An extension declares its `test/`
  tree in `modules.edn` and keeps its own `bb.edn` `test` task.
- Test namespaces are discovered: `kmet.tasks.runner/all-namespaces` derives from
  `kmet.tasks.modules/test-namespaces`, so a new namespace needs only a
  module/extension `test/` tree; `test/kmet/test_test_ns_registration.clj` holds
  the derivation honest.
- Mark tests using real sleeps, network calls, terminal timeouts or subprocesses
  `^:slow`; `bb test` excludes them and `bb test-ext` runs only them. Full gates
  and the zero-findings lint rule: architecture § Development workflow.

## Git and instruction hierarchy

- Commit messages describe the change only: no `Co-authored-by` trailers, AI
  session links, machine addresses or generated-with footers. Enforcement:
  architecture § Guards.
- On conflict: explicit user instructions, global agent instructions
  (`~/.kmet/agent/AGENTS.md`), this file, coding-agent defaults, general best
  practices. Explain the conflict and ask rather than silently overriding it.
