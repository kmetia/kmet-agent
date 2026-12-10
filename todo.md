# Todo

## Goal

Expose the built-in extension tool implementations as live eval verbs without
duplicating logic. A verb calls the same `:execute` the tool uses, resolves the
eval call's cwd, forwards the cancel signal where the implementation supports
it, and returns the tool's result.

## Current state

- `powershell` registers `ext.powershell/run` and shares the tool's
  `:execute`; the regression test covers tool/verb parity, eval cwd, option
  forwarding and cancel-signal inheritance.
- `tree-sitter` exposes all five tool executes as `tree-sitter/*` eval
  verbs, with cwd-relative paths and result maps unchanged; tests cover
  construction without a grammar download.
- `lsp-adapter` exposes `lsp/request` plus one verb per operation; tests cover
  cwd/signal forwarding, operation injection, and no server spawn.
- `mcp-adapter` already contributes `ext.mcp/*`; use its eval-source tests as
  the pattern.
- `clojure` tools already have built-in `clj/*` evaluator aliases; no work here.

## Surface

| Source id | Namespace | Verbs |
|---|---|---|
| `:powershell` | `ext.powershell` | `run` (existing) |
| `:tree-sitter` | `ext.tree-sitter` | `list_symbols`, `find_definition`, `get_symbol_body`, `find_callers`, `find_callees` |
| `:lsp` | `ext.lsp` | `request`, plus `definition`, `references`, `hover`, `document-symbol`, `workspace-symbol`, `implementation`, `prepare-call-hierarchy`, `incoming-calls`, `outgoing-calls`, `diagnostics` |

Decisions:

- Tree-sitter exposes all five tools, including the deferred ones; deferral only
  controls the model's tool schema, not eval availability.
- Tree-sitter and LSP verbs return the tool result map (`:content`, `:details`,
  `:is-error`) unchanged; callers read `:content`. PowerShell's `run` keeps its
  existing content-or-throw contract.
- Tree-sitter resolves `:path` and `:root` against the eval source's `:cwd` and
  defaults `:root` to it. The tool implementation stays unchanged.
- LSP's `tools/execute` gains an optional cwd (default `(fs/cwd)`); the eval
  source passes the source `:cwd` and the eval `:signal`. The tool path is
  unchanged.
- PowerShell already inherits cwd and cancellation through the eval thread's
  dynamic bindings; verify that behavior with a test instead of adding a second
  execution path.
- No new extension ABI helper: the shared implementation is the tool's
  `:execute`. Extract a common wrapper only if the two builders converge.
- Source construction must stay side-effect free: no grammar download (tree-sitter)
  and no server spawn (LSP) until a verb is actually called.

## Tasks

### 1. powershell

- [x] Confirm `ext.powershell/run` still calls the tool's `:execute`; keep the
  existing content-or-throw contract.
- [x] Add or extend the regression test in
  `test/kmet/extensions/test_powershell.clj` for tool/verb parity and, if the
  harness makes it practical, cwd and cancel-signal inheritance.
- [x] Add `:source` metadata to `run` only if it stays accurate; no surface
  rename or return-shape change. Omitted: the verb is a closure over the tool's
  `:execute`, so it has no standalone source form to keep accurate.
- [x] Keep the `extensions/README.md` powershell line in sync.

### 2. tree-sitter

- [x] Add `eval-source` to
  `extensions/tree-sitter/src/kmet/extensions/tree_sitter/tools.clj`. Build it
  from `tool-defs` (all five), not `direct-tool-defs`, so deferred tools are
  available to eval.
- [x] Each verb: `([] (verb {}))` / `([args] (verb args))`, resolves relative
  `:path` and `:root` against the source `:cwd`, defaults missing `:root` to
  `:cwd`, then calls the tool definition's `:execute` with the resolved args.
- [x] Set each verb's `:doc`, `:arglists`, and optional `:source` metadata from
  the tool definition; return the execute result unchanged. Omitted `:source`:
  the tool definitions carry no source form.
- [x] Register the source in `core.clj` `init` after tool registration:
  `:tree-sitter`, namespace `ext.tree-sitter`, description naming all five
  verbs.
- [x] Tests in `tools_test.clj` (or a new `eval_source_test.clj`):
  - all five verbs present under `ext.tree-sitter`;
  - relative `:path`/`:root` resolve against the source cwd and `:root` defaults
    to it;
  - the verb calls the same tool `:execute` (use `with-redefs` and a sentinel
    result);
  - success and error result maps pass through unchanged;
  - constructing the source does not call `grammars/ensure-grammar!` (no
    download on `(help :tree-sitter)` or environment build).

### 3. lsp-adapter

- [x] Extend `tools/execute` in
  `extensions/lsp-adapter/src/kmet/extensions/lsp_adapter/tools.clj` with an
  optional cwd, defaulting to `(str (fs/cwd))`; keep the existing 3-arity call
  site in `core.clj` working.
- [x] Add `eval-source` that captures the LSP state, source cwd, and source
  signal. Expose `request` plus the per-operation convenience verbs from the
  table above; convenience verbs inject the canonical `:operation` string and
  call the same `tools/execute`.
- [x] Register the source in `core.clj` `init` after `register-tool!`, using the
  same `st`; no new shutdown work (the eval source is unregistered on unload).
- [x] Tests in `tools_test.clj`, `core_test.clj`, or a new
  `eval_source_test.clj`:
  - `init` registers the `:lsp` eval source;
  - every verb calls `tools/execute` with the source `:cwd` and `:signal`;
  - each convenience verb injects the correct operation; `request` passes the
    args through;
  - result maps pass through and usage errors still throw;
  - building the source does not spawn a server.
- [x] Update `extensions/lsp-adapter/README.md` under "The lsp tool" with the
  eval surface and one example call.

### 4. Docs

- [x] `extensions/README.md`: update the `tree-sitter/` and `lsp-adapter/`
  catalog rows with their eval verbs; confirm the `powershell.clj` row remains
  accurate.
- [x] `extensions/tree-sitter/README.md`: add an "Eval verbs" section with the
  five verb names, the result-map shape, and a cwd-relative example.
- [x] `extensions/lsp-adapter/README.md`: add the eval verbs and an example.
- [x] No `modules/app/src/kmet/extension.md` change unless a shared ABI helper
  is added; this plan does not add one.

### 5. Verification

- [x] `bb test-changed`
- [x] `bb test-ext-changed` (no `^:slow` tests added)
- [x] `bb lint-changed`
- [x] `bb format-check-changed`
- [x] `bb check-bundled-extensions`
- [x] Targeted runs:
  - `bb test kmet.extensions.test-powershell`
  - `bb test kmet.extensions.tree-sitter.tools-test`
  - `bb test kmet.extensions.lsp-adapter.tools-test`
  - `bb test kmet.extensions.lsp-adapter.core-test`
- [x] Manual smoke with each extension composed:
  - `(help :powershell)` and the unavailable-PowerShell path on Linux (the
    successful `(powershell/run ...)` path still needs Windows);
  - `(help :tree-sitter)` and one real `(tree-sitter/list_symbols ...)` call;
  - `(help :lsp)` and one `(lsp/request ...)` call.

## Acceptance criteria

- `(help :powershell)` still lists `run`, `(help :tree-sitter)` lists all five
  verbs, and `(help :lsp)` lists `request` plus the operation verbs.
- A verb and its tool share one implementation; a test proves the verb reaches
  the tool's execute rather than a copy.
- Eval cwd is honored for relative tree-sitter paths and LSP file paths.
- LSP forwards the eval cancel signal; tree-sitter's lack of cancellation is
  documented as a limitation.
- Building the eval sources performs no network, download, or server spawn.
- Existing model-facing tools and their schemas are unchanged.

## Out of scope

- `find`, `ls`, and `grep` tools: `grep` has a built-in eval verb; `glob`/`bash`
  cover find/ls. No new source is planned here.
- `clojure` tools: already covered by the built-in `clj/edit-form`,
  `clj/replace-sexp`, `clj/paren-repair`, and `clj/nrepl-eval` aliases.
- `mcp-adapter`: already contributes `ext.mcp` and direct-tool verbs.
- `review` and `deepseek-peak`: commands only, no tools.
- Per-operation LSP verbs are convenience wrappers over the same request path;
  they add no new LSP behavior.

## Risks

- The eval source is built per environment/call and runs synchronously; keep
  construction to closure building and static metadata.
- The LSP source captures the state object, so reload/unload must rely on the
  host's automatic eval-source deregistration (it does).
- Tree-sitter subprocess calls do not poll the eval cancel signal; a long parse
  is not aborted mid-call. Add signal support to the tool implementation only if
  this becomes a real problem.
- Returning result maps differs from powershell's string contract; document the
  shape in each source's `:doc` to avoid ambiguity.
