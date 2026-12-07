# TODO — eval verb catalog and discovery

Focus: one contributor-aware verb catalog and one local discovery surface.
This slice trims the original plan: derive help live from existing built-ins
and eval sources; no new registry, no new source metadata, no budget renderer.

## Decisions (this slice)

- **Live derivation, no catalog object.** One private helper over
  `builtin-verb-help`/`eval-verb-help` and the environment's
  already-resolved `:source-values`/`:source-info`. Help and search call it
  per request; no atom, snapshot or cache. Reuse `describe-entry` for one
  definition's resolution and field set.
- **No new extension API.** Extensions keep `register-eval-source!`. Do not
  add `:summary`, `:example`, `:returns` or `:related` value metadata.
  Summaries come from the existing `:doc` (first sentence/line); add a var
  `:summary` only where the doc's first sentence is too long.
- **Edit verbs return status.** Every model-facing edit task (`write`, `edit`,
  `clj/edit-form`, `clj/replace-sexp`, `clj/paren-repair`, `save`, `forget`,
  `move`) returns a non-nil status; no edit verb returns nil just because it
  queued a change line. `sleep`, `emit` and `emit-image` are side-effect-only
  and out of scope.
- **Pull, not push.** Help reads the environment's current source layer; do
  not call `resolve-sources` from help (that would re-run source functions).
  A source catalog change is visible on the next eval call.
- **Keep current source precedence.** Later eval sources still win a shared
  key. No duplicate-detection work in this slice.
- **`/eval` stays separate.** `index`, `describe`, `library` and `sources` are
  removed only as model-facing sandbox verbs. Their service readers stay for
  `/eval index|describe|sources|list` and the manifest.
- **Help strings.** A string resolves an exact call name first, then falls
  back to a ranked query. Symbols ask for one contract. Keywords expand one
  mounted source id; `:surface` is the one built-in keyword (no `(surface)`
  verb).
- **Exact-name help matches both spellings.** Try the canonical key
  (`core/read`, `eval/help`, `ext.mcp/search`) and the displayed call surface
  (`read`, `help`, `mcp/search`) before ranked search; render the display
  name.
- **Search projects fields; ranking stays unchanged.** Give each candidate a
  display `:name` and fold its summary, doc line and arglists into
  `:description`, so `kmet.app.libs.ranking` finds all four. Do not add field
  weights or alter `mcp search` ranking.
- **Named-field help reads the raw entry.** `(help 'name :file|:source)` is a
  projection of `describe-entry`, not `describe-view`, so `:source` and
  `:doc` stay visible. Only `:file` and `:source` are accepted keys.
- **Disabled names stay directed.** Exact-name help for a disabled built-in
  or source verb reports `verb <name> is disabled; enable it in /config`; the
  verb stays omitted from the index and source catalog and is not reported as
  unknown.
- **Manifest ordering is a render concern.** `eval-library-listing` stably
  sorts failed entries first, then drops loaded lines from the end; the
  fingerprint-cached disk manifest keeps its current order.
- **Owner display is the source id.** Use `:mcp` consistently in
  `(help :mcp)`, manifest source lines and diagnostics; do not mix source ids
  with extension ids such as `ext.mcp-adapter`.
- **Keep arglists in the index.** `(help)` lists every built-in with full
  arglists and a one-line summary; `(help 'name)` repeats them with the full
  doc. Arglist text is worth the bytes because it saves a discovery turn. No
  3.5k/3.8k budget renderer: the eval result cap bounds output.
- **Removed verbs are a real break.** Saved user definitions that call them
  fail visibly through the existing first-eval failure report. No
  compatibility shims.
- **Drop `patch` and `edit-form` first.** Redefinition is the only edit path: a
  documented redefinition writes the existing file, keeps its scope and
  repairs a failed file; an undocumented redefinition stays live-only and
  `(save 'name "doc")` writes it. Delete both verbs and `eval.patch`; keep
  `clj/edit-form` (the separate file editor). The `save` refusal becomes a
  redefine direction.
- **Manifest precedence.** Failed definitions render first and are never
  dropped in favor of loaded entries. Loaded entries keep full lines; on
  overflow drop whole loaded lines and point to `(help "query")`. If failures
  alone exceed 4,096 chars, the hard budget wins.
- The `eval` tool description stays static.

## 0. Remove `patch` and `edit-form` (do first)

- [x] Remove `eval/patch` and `eval/edit-form` from `eval-verb-vars`, the
  prelude refer and reserved aliases. Delete `kmet.app.eval.patch`,
  `patch-definition!`, `edit-form-definition!`, `definition-target!`,
  `patched-record!` and `commit-definition!`; keep `eval-definition!`.
- [x] Change `save`'s "already saved; use patch or edit-form" refusal to the
  redefinition direction, and update the `clj-edit` comments that name
  `eval/edit-form`; `edit-definition-source` still serves redefinition.
- [x] Drop the patch/edit-form sentence from `surface-help`, and any help or
  persistence prose that names them.
- [x] Remove `test-eval-patch` and `test-eval-edit-form`; drop the
  patch/edit-form cases from `test-eval-scope`; update the save-refusal test
  and cover redefinition → optional `(save ...)` as the edit path.
- [x] Update `docs/architecture.md` (prelude list and edit paragraph) and
  `docs/configuration.md` (`verb/edit-form` examples); describe redefinition
  (+ `save`) as the edit path.
- [x] Run `bb test-changed`, `bb lint-changed` and `bb format-check-changed`
  before starting §1.

## 1. Discovery

- [x] `(help)` is the only local discovery verb. Built-ins are flat with full
  arglists and one-line summaries. Each source is one line, for example
  `:mcp (12 verbs) — (help :mcp)`. Keep the library counts line and one
  `(help :surface)` pointer.
- [x] One private helper derives the help/search entries from
  `builtin-verb-help`/`eval-verb-help` and the environment's
  `:source-values`/`:source-info`; do not add a catalog namespace or data
  model. Read source entries from `:source-values` for the `:doc`/`:arglists`
  they supplied (plus the optional `:source` form); `:source-info` supplies
  the id, description and verb count. Do not invent arities or docstrings.
- [x] Summaries: expose a built-in var's `:summary` through
  `verb-help-entry`/`eval-verb-help` when present, else use the first document
  sentence/line. Add `:summary` only where the first sentence is too long
  (for example `read`, `bash`, `edit`, `fetch`, `grep`, `glob`,
  `session-recall`); do not rewrite every verb.
- [x] Deterministic order by group (`core`, `clj`, `eval`, source id) then
  canonical name.
- [x] `(help 'verb)` returns the full contract: docstring, arglists, file when
  saved, source when present, and the resolved fields; resolve with
  `describe-entry` and render its fields directly, including the docstring
  (the `/eval describe` view's doc omission is not used here). Omit absent
  fields. Inspect hints name `(help 'name :source|:file)`. The verb's
  arglists become `([] [what] [what key])` in both the `eval` namespace and
  the `clojure.core` seed.
- [x] `(help 'name :file)` and `(help 'name :source)` inspect a saved
  definition. The only accepted keys are `:file` and `:source`; return the
  raw `describe-entry` field, or one line naming why it is absent (built-in,
  source verb, unwritten definition) — never dump source text. Another key is
  a one-line usage error.
- [x] `(help "query")`: exact canonical key or displayed call surface first;
  otherwise reuse `kmet.app.libs.ranking` over built-in verbs, active
  saved/live definitions and source verbs. Feed each candidate the displayed
  `:name` and fold summary, doc line and arglists into `:description`; do not
  change ranking's field weights or `mcp search`. Search names, summaries,
  docstrings and arglists — never full source text. Return the top 5 callable
  hits, deduped and ranked; show name, arglists and a one-line summary.
- [x] `(help :owner)` expands one source catalog; keyword help is only source
  expansion plus `:surface`.
- [x] `(help :surface)` keeps the existing surface text. Move the remaining
  core prose there: shell batching, ownership and read ranges. Document
  `(all-ns)` + `(ns-interns 'ns)`; remove the `ns-publics` claims. Do not add
  a `(surface)` verb, prelude refer, reserved name or `/config` row.
- [x] Unknown help returns only a nearest-name suggestion and one usage line;
  never append the full index.
- [x] Remove the topics block and the `:core`, `:library`, `:persistence` and
  `:results` topics.
- [x] Remove `index`, `describe`, `library` and `sources` as model-facing
  verbs. Keep the service readers (`:index`, `:describe`, `:sources`,
  `:library`) for `/eval` and the manifest.
- [x] Persistence: expand `(help 'save)` with the canonical save/write/repair
  contract and `(help 'forget)` with drop/restore rules; state that a
  documented redefinition is the edit path, and an undocumented redefinition
  becomes a live-only shadow that `(save ...)` writes. Add one line to the
  eval tool description. No separate topic.
- [x] Results: expand `(help 'result)` with the ring/truncation contract and
  `(help 'emit)` with emission/output rules. No separate topic.
- [x] Keep `help` reachable as `eval/help` even when a user definition shadows
  the bare name.

## 2. Manifest

- [x] Remove `:help-topics` from the manifest contract and the prompt block.
- [x] List saved and session-only entries by name/arglists; keep the doc line
  while it fits. Source lines name only the source entry point(s), one short
  line per source id.
- [x] Failed definitions render first (a stable sort at render time in
  `eval-library-listing`) and are never dropped in favor of loaded entries.
  Loaded entries keep full lines; on overflow drop whole loaded lines from the
  end behind `… N more; (help "query")`. No docs → names → count ladder.
- [x] Keep the listing deterministic and cached by the existing file
  fingerprint; failed-first sorting happens in `eval-library-listing`, so the
  disk manifest cache keeps its current order. Update `kmet.app.loop/state`
  and `kmet.app.session.context` consumers.
- [x] An eval-selected session with no library and no sources appends
  nothing; remove the topics-based "always emit a manifest" rule. Keep the
  clearing message when a previous listing becomes empty (the existing
  `previous` comparison), so the model is not left with a stale listing.

## 3. Extension contract and compatibility

- [x] Keep the `register-eval-source!` shape exactly; no optional value
  metadata fields this slice. Update `kmet/extension.md` to state that
  `:doc`, `:arglists` and `:source` remain the only value metadata.
- [x] Update the eval prelude, reserved aliases/keys and source alias rules:
  remove `library`, `sources`, `index` and `describe`; do not add `surface`.
  Remove the bare `describe` from the `clojure.core` seeding and the `eval`
  namespace; keep the private describe functions for the service readers.
  (`patch` and `edit-form` are already removed in §0.)
- [x] Update `/config`'s verb candidates to the derived verb list. A persisted
  `:resources :verbs` entry naming a removed verb becomes unavailable and is
  reported by the existing unavailable-entry path. `service-verbs` already
  derives from `builtin-verb-help` and source info; do not add a second
  source of names.
- [x] Update the MCP adapter eval-source docstring from `(sources)` to
  `(help)`.
- [x] State the ABI break in the commit body: removed model verbs (`index`,
  `describe`, `library`, `sources`, `patch`, `edit-form`) and topics, changed
  help string semantics (exact canonical/display name, ranked query), the
  `(help 'name key)` arity, and manifest shape.
- [x] No compatibility aliases or hidden forwarding defs.

## 4. Tests

- [x] Help: built-in arglists present, source lines, deterministic order, no
  source-text dump.
- [x] Search: `(help "offset")` includes `read`; `(help "replace")` includes
  `edit`; top 5; no source-text search; exact canonical/display precedence.
- [x] Unknown help is short; keyword misses stay short.
- [x] `(help 'save)`, `(help 'forget)`, `(help 'result)` and `(help 'emit)`
  carry the moved contracts.
- [x] `(help 'name :file|:source)` works and downgrades cleanly for built-ins;
  another key is a one-line usage error.
- [x] `(help :surface)` still works; `(surface)` is not defined.
- [x] Manifest: no topics, failed entries render first and survive
  truncation, 4,096 cap, overflow points to `(help "query")`, a fresh empty
  library with no sources is silent, and a previous listing still clears.
- [x] Compatibility: a saved definition calling a removed verb is reported as
  a load failure, not silently dropped.
- [x] Disabled-verb help reports the `/config` direction, not an unknown
  name.
- [x] Extension ABI contract test still passes; update `test-eval-interface`,
  `test-eval-manifest`, `test-eval-verbs`, `test-eval`, `test-eval-command`,
  `test-eval-library`, `test-eval-scope`, `test-eval-sources`, `test-script`,
  `test-commands`, `test-session-selector`.

## 5. Docs

- [x] `docs/architecture.md` § eval: commands, help semantics, discovery,
  manifest, source contract.
- [x] `docs/configuration.md`: `/config` verb selection, unavailable removed
  names, `(help)`/`(help :surface)` examples.
- [x] `modules/app/src/kmet/extension.md` § Eval sources: pull model, existing
  metadata only, new discovery surface, the disabled-verb direction, and no
  `(sources)`/`(index)`/`(describe)`.
- [x] `docs/extensions.md` § Eval sources, `docs/usage.md` `/eval` table,
  and the MCP adapter's `README.md` + `src/skills/mcp/SKILL.md`, which both
  currently tell the model `(sources)`.

## 6. Edit-task status

Scope: model-facing verbs that change files or definitions — `write`, `edit`,
`clj/edit-form`, `clj/replace-sexp`, `clj/paren-repair`, `save`, `forget` and
`move` (after §0 drops `patch`/`edit-form`). `sleep`, `emit` and `emit-image`
are side-effect-only and out of scope.

- [x] Audit the list; every edit verb returns a non-nil status. `save` and
  `move` currently return nil, and `forget` returns the raw name; give them a
  status (the report line or a map with `:name`/`:scope`/`:action`) and keep
  one source of truth so the return and the call's change report do not print
  the same thing twice.
- [x] Confirm `write`/`edit` (success strings) and the `clj/*` edit verbs
  (result maps) already return status; add regression tests for success and
  refusal.
- [x] Document the return status in the help/surface text; no edit verb
  documents or returns nil.
- [x] Keep non-edit side-effect verbs (`sleep`, `emit`, `emit-image`) as they
  are.

## 7. Implementation order

1. Remove `patch` and `edit-form` (§0) and run its gates before any help
   change.
2. Edit-task status audit (§6), including `save`, `forget` and `move`.
3. Help derivation + `(help)` index, `(help 'verb)`, exact canonical/display
   lookup, ranked query, source expansion, named-field help, unknown help and
   tests.
4. `(help :surface)` + persistence/results docstring moves; delete topics.
5. Remove the remaining model verbs (`index`, `describe`, `library`,
   `sources`); update prelude, reserved names, `/config` candidates, `/eval`
   command text and docs.
6. Manifest shape; extension docs; full changed-file gates.

## Done when

- [x] Help is derived live from built-ins and sources; no new service, catalog
  object, atom or cache; a source catalog change is visible on the next eval
  call.
- [x] Built-ins are flat with full arglists and one-line summaries; sources are
  listed one line each; no extra budget renderer.
- [x] Help search: `offset` finds `read`, `replace` finds `edit`; exact
  canonical and display spellings resolve before ranked search (`core/read`
  and `read` agree); unknown help is short.
- [x] No conceptual topics remain; `:surface` is the sole built-in help
  keyword; `(help 'name :file|:source)` works.
- [x] `eval/help` is reachable even when bare `help` is shadowed; `(surface)`
  is not added.
- [x] Manifest has no topics, keeps failed definitions, drops whole loaded
  lines, and points overflow to `(help "query")`.
- [x] `index`, `describe`, `library` and `sources` remain available only
  through `/eval`/internal service readers; `patch` and `edit-form` are gone,
  and redefinition plus `(save ...)` is the only edit path. `clj/edit-form`
  stays.
- [x] Saved definitions using removed verbs fail visibly; no shims.
- [x] Every edit task returns a non-nil status; `save`, `forget` and `move`
  are covered, and no edit verb returns nil.
- [x] `bb test-changed`, `bb lint-changed` and `bb format-check-changed` pass.

## Next experiment: narrower type-aware renderer

Full renderer (Path/File/byte[], Process/streams, p/sh `:proc`/`:in` stripping)
removed object leaks and improved the fast suite/v1, but tiginim v2 regressed:
v2 10→13.5 turns and 109k→201k tokens vs the tight no-render prompt. Hypothesis:
readable p/sh maps invite extra v2 process inspection. Test a narrower pass that
renders Path/File/byte[] only and leaves p/sh maps untouched.

- [ ] Restrict `printable-value` to Path/File/byte[] (and Throwable if useful);
  remove Process/stream tags and p/sh `:proc`/`:in` stripping.
- [ ] Keep the bash-disabled prompt; measure whether "never emit the process
  map" is enough to keep object leaks near zero.
- [ ] Fast suite (`bb bench-tools`) 3 repeats; tiginim 4+ rounds with outlier
  filtering and Signal after each round.
- [ ] Compare with tight no-render and full renderer; keep only if it preserves
  the leak fix and recovers v2 turns/tokens.
- [ ] If p/sh maps still leak, consider a process-map-only renderer or a
  `p/sh` result helper instead of full eager sanitization.
