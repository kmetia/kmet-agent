# TODO — eval verb registry and discovery

Focus: one contributor-aware verb registry and one local discovery surface.

## 1. Verb registry

- [ ] Add a descriptor map per eval verb: call name, aliases, group, summary,
  full arglists, doc, example, returns, related verbs. Derive from var or source
  metadata where possible. No `defrecord`, no handler rewrite.
- [ ] Make the registry a service with owner-scoped atomic snapshots:
  `register-owner!`, `replace-owner!`, `unregister-owner!`. The built-in eval
  plugin owns `core`/`clj`/`eval`; extension plugins own their namespaced or
  source descriptors. Unloading an owner removes only its snapshot.
- [ ] Source providers call `replace-owner!` on connect, disconnect, and catalog
  refresh, so help/search never serves stale verbs or collides during reconnect.
- [ ] Support two contribution modes: a direct descriptor, and a source catalog
  derived from source info. Direct extension descriptors must be complete;
  source-derived descriptors require summary and arglists, with example,
  returns, and related verbs optional or defaulted.
- [ ] Expose registration through the extension contract. Extensions must not
  mutate a global registry atom directly.
- [ ] Collision rules: canonical names and aliases share one namespace; built-in
  names stay reserved; another owner's duplicate fails at mount; the same owner
  may replace its snapshot atomically on reload. Keep order deterministic by
  group then name. Help and search read the live snapshot; do not cache.
- [ ] Generate `(help)`, `(help 'verb)`, and `(help "query")` from the registry.
  Keep the `eval` tool description static.
- [ ] Define explicit `:summary` values (<= 60 chars) for built-in and direct
  descriptors; do not derive them from the first sentence of docstrings.
  Source-derived summaries may be truncated/defaulted.
- [ ] Keep command-only `/eval` verbs separate. Do not integrate `/eval`
  help/completion or add option-validation work in this slice.
- [ ] Treat model-verb/topic removal as an ABI break: update the extension API,
  allowed namespaces, in-repo extension sources, docs, and `/eval` command
  references. No compatibility aliases.

## 2. Discovery

- [ ] `(help)` is the only local discovery verb. Built-in verbs are flat with
  full arglists and summaries; each extension/source owner is one line
  `ext.foo (N verbs) — (help :ext.foo)`. Show at most 12 owner lines, then
  `… N more owners`. Target 3.5k chars; hard cap 3.8k.
- [ ] `(help 'verb)` returns the full contract: docstring, options, example,
  returns, related verbs. `(help :ext.foo)` expands an owner catalog. Keyword
  help is only for source/owner expansion, never conceptual topics.
- [ ] `(help 'name :file)` and `(help 'name :source)` inspect a saved
  definition. This replaces `describe`.
- [ ] `(help "query")` ranks built-in verbs, saved/live definitions, and source
  verbs. Reuse `kmet.app.libs.ranking`; return the top 5 callable hits. Do not
  search full source text. Read the live registry/current env; never rebuild for
  help.
- [ ] Unknown help returns only a nearest-name suggestion and one usage line.
  Never append the full index.
- [ ] Remove the topics block and built-in conceptual topics (`:core`,
  `:surface`, `:library`, `:persistence`, `:results`). Host details move to a
  normal `(surface)` verb; persistence to `(help 'save)`/`(help 'forget)` plus
  one tool-description line; results to `(help 'result)`/`(help 'emit)` plus
  one line there. Source ids may still expand a source catalog, e.g.
  `(help :mcp)`.
- [ ] Remove `index`, `describe`, `library`, and `sources` as model-facing
  verbs. Keep the internal library listing for the manifest and `/eval list`.
- [ ] Manifest: list saved and session-only names/arglists within the existing
  4096-char listing budget, plus source entry-point lines only. Failed
  definitions always render; only successfully loaded entries are eligible for
  truncation. On overflow, list names then a count; point to `(help "query")`.
- [ ] Enumeration fallback: `(all-ns)` plus `(ns-interns 'ns)` (not
  `ns-publics`), filtered to live model namespaces. Failed/disk-only files stay
  visible in the manifest.
- [ ] Keep `mcp/search`, `mcp/describe`, and `mcp/call` for the dynamic remote
  MCP catalog. `mcp/describe` is the schema detail.
- [ ] Keep `help` reachable as `eval/help` even if a user definition shadows the
  bare name.

## 3. Implementation order

1. Registry service + built-in `core`/`clj`/`eval` registration.
2. Extension registration + atomic source snapshots and refresh.
3. `(help)` index, `(help 'verb)`, `(help "query")`, unknown-help behavior.
4. Remove duplicate verbs/topics; move persistence/results/surface content.
5. Manifest bounds + enumeration fallback.
6. Extension contract/docs + tests.

## Done when

- [ ] Built-in, extension, and source verbs share one live registry; built-ins
  are flat in `(help)` and extension/source owners are grouped and capped.
- [ ] Register, replace, and unload are reflected in help/search; source refresh
  removes stale verbs; a duplicate name or alias from another owner fails at
  mount.
- [ ] `(help)` stays within 3.8k chars; `help "offset"` finds `read`;
  `help "replace"` finds `edit`; unknown help is short.
- [ ] No conceptual topics remain; keyword help only expands sources/owners;
  the manifest is bounded; failed definitions stay visible;
  `(help 'name :source|:file)` works.
- [ ] `(surface)` is registered; `eval/help` is reachable.
