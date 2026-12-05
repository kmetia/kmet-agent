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
- **Manifest precedence.** Failed definitions render first and are never
  dropped in favor of loaded entries. Loaded entries keep full lines; on
  overflow drop whole loaded lines and point to `(help "query")`. If failures
  alone exceed 4,096 chars, the hard budget wins.
- The `eval` tool description stays static.

## 1. Discovery

- [ ] `(help)` is the only local discovery verb. Built-ins are flat with full
  arglists and one-line summaries. Each source is one line, for example
  `:mcp (12 verbs) — (help :mcp)`. Keep the library counts line and one
  `(help :surface)` pointer.
- [ ] One private helper derives the help/search entries from
  `builtin-verb-help`/`eval-verb-help` and the environment's
  `:source-values`/`:source-info`; do not add a catalog namespace or data
  model. Source entries keep only the `:doc`/`:arglists` they supplied; do not
  invent arities.
- [ ] Summaries: expose a built-in var's `:summary` through
  `verb-help-entry`/`eval-verb-help` when present, else use the first document
  sentence/line. Add `:summary` only where the first sentence is too long
  (for example `read`, `bash`, `edit`, `fetch`, `grep`, `glob`,
  `session-recall`); do not rewrite every verb.
- [ ] Deterministic order by group (`core`, `clj`, `eval`, source id) then
  canonical name.
- [ ] `(help 'verb)` returns the full contract: docstring, arglists, file when
  saved, source when present, and the resolved fields; resolve with
  `describe-entry` and render its fields directly, including the docstring
  (the `/eval describe` view's doc omission is not used here). Omit absent
  fields. Inspect hints name `(help 'name :source|:file)`.
- [ ] `(help 'name :file)` and `(help 'name :source)` inspect a saved
  definition. Named fields only; a built-in or source without a file reports
  that clearly.
- [ ] `(help "query")`: exact call name first; otherwise reuse
  `kmet.app.libs.ranking` over built-in verbs, active saved/live definitions
  and source verbs. Search names, summaries, docstrings and arglists — never
  full source text. Return the top 5 callable hits, deduped and ranked; show
  name, arglists and a one-line summary.
- [ ] `(help :owner)` expands one source catalog; keyword help is only source
  expansion plus `:surface`.
- [ ] `(help :surface)` keeps the existing surface text. Move the remaining
  core prose there: shell batching, ownership, read ranges and the
  patch/edit-form docstring rule. Document `(all-ns)` + `(ns-interns 'ns)`;
  remove the `ns-publics` claims. Do not add a `(surface)` verb, prelude refer,
  reserved name or `/config` row.
- [ ] Unknown help returns only a nearest-name suggestion and one usage line;
  never append the full index.
- [ ] Remove the topics block and the `:core`, `:library`, `:persistence` and
  `:results` topics.
- [ ] Remove `index`, `describe`, `library` and `sources` as model-facing
  verbs. Keep the service readers (`:index`, `:describe`, `:sources`,
  `:library`) for `/eval` and the manifest.
- [ ] Persistence: expand `(help 'save)` with the canonical save/write/repair
  contract and `(help 'forget)` with drop/restore rules; add one line to the
  eval tool description. No separate topic.
- [ ] Results: expand `(help 'result)` with the ring/truncation contract and
  `(help 'emit)` with emission/output rules. No separate topic.
- [ ] Keep `help` reachable as `eval/help` even when a user definition shadows
  the bare name.

## 2. Manifest

- [ ] Remove `:help-topics` from the manifest contract and the prompt block.
- [ ] List saved and session-only entries by name/arglists; keep the doc line
  while it fits. Source lines name only the source entry point(s), one short
  line per source id.
- [ ] Failed definitions render first and are never dropped in favor of
  loaded entries. Loaded entries keep full lines; on overflow drop whole
  loaded lines from the end behind `… N more; (help "query")`. No docs →
  names → count ladder.
- [ ] Keep the listing deterministic and cached by the existing file
  fingerprint. Update `kmet.app.loop/state` and
  `kmet.app.session.context` consumers.
- [ ] An eval-selected session with no library and no sources is silent;
  remove the topics-based "always emit a manifest" rule.

## 3. Extension contract and compatibility

- [ ] Keep the `register-eval-source!` shape exactly; no optional value
  metadata fields this slice. Update `kmet/extension.md` to state that
  `:doc`, `:arglists` and `:source` remain the only value metadata.
- [ ] Update the eval prelude, reserved aliases/keys and source alias rules:
  remove `library`, `sources`, `index` and `describe`; do not add `surface`.
  Remove the bare `describe` from the `clojure.core` seeding and the `eval`
  namespace; keep the private describe functions for the service readers.
- [ ] Update `/config`'s verb candidates to the derived verb list. A persisted
  `:resources :verbs` entry naming a removed verb becomes unavailable and is
  reported by the existing unavailable-entry path. `service-verbs` already
  derives from `builtin-verb-help` and source info; do not add a second
  source of names.
- [ ] Update the MCP adapter eval-source docstring from `(sources)` to
  `(help)`.
- [ ] State the ABI break in the commit body: removed model verbs and topics,
  changed help string semantics, manifest shape.
- [ ] No compatibility aliases or hidden forwarding defs.

## 4. Tests

- [ ] Help: built-in arglists present, source lines, deterministic order, no
  source-text dump.
- [ ] Search: `(help "offset")` includes `read`; `(help "replace")` includes
  `edit`; top 5; no source-text search; exact-name precedence.
- [ ] Unknown help is short; keyword misses stay short.
- [ ] `(help 'save)`, `(help 'forget)`, `(help 'result)` and `(help 'emit)`
  carry the moved contracts.
- [ ] `(help 'name :file|:source)` works and downgrades cleanly for built-ins.
- [ ] `(help :surface)` still works; `(surface)` is not defined.
- [ ] Manifest: no topics, failed entries survive truncation, 4,096 cap,
  overflow points to `(help "query")`, empty library + sources is silent.
- [ ] Compatibility: a saved definition calling a removed verb is reported as
  a load failure, not silently dropped.
- [ ] Extension ABI contract test still passes; update `test-eval-interface`,
  `test-eval-manifest`, `test-eval-verbs`, `test-eval`, `test-script`,
  `test-commands`, `test-session-selector`.

## 5. Docs

- [ ] `docs/architecture.md` § eval: commands, help semantics, discovery,
  manifest, source contract.
- [ ] `docs/configuration.md`: `/config` verb selection, unavailable removed
  names, `(help)`/`(help :surface)` examples.
- [ ] `modules/app/src/kmet/extension.md` § Eval sources: pull model, existing
  metadata only, new discovery surface, no `(sources)`/`(index)`/`(describe)`.
- [ ] `docs/extensions.md` § Eval sources and `docs/usage.md` `/eval` table.

## 6. Implementation order

1. Help derivation + `(help)` index, `(help 'verb)`, exact-name/ranked query,
   source expansion, unknown help and tests.
2. `(help :surface)` + persistence/results docstring moves; delete topics.
3. Remove model verbs; update prelude, reserved names, `/config` candidates,
   `/eval` command text and docs.
4. Manifest shape; extension docs; full changed-file gates.

## Done when

- [ ] Help is derived live from built-ins and sources; no new service, catalog
  object, atom or cache; a source catalog change is visible on the next eval
  call.
- [ ] Built-ins are flat with full arglists and one-line summaries; sources are
  listed one line each; no extra budget renderer.
- [ ] Help search: `offset` finds `read`, `replace` finds `edit`; unknown help
  is short.
- [ ] No conceptual topics remain; `:surface` is the sole built-in help
  keyword; `(help 'name :file|:source)` works.
- [ ] `eval/help` is reachable even when bare `help` is shadowed; `(surface)`
  is not added.
- [ ] Manifest has no topics, keeps failed definitions, drops whole loaded
  lines, and points overflow to `(help "query")`.
- [ ] `index`, `describe`, `library` and `sources` remain available only
  through `/eval`/internal service readers.
- [ ] Saved definitions using removed verbs fail visibly; no shims.
- [ ] `bb test-changed`, `bb lint-changed` and `bb format-check-changed` pass.
