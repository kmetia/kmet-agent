# Clojure Extension

Clojure-aware tools for kmet, ported from [clojure-mcp](https://github.com/bhauman/clojure-mcp)
(the nREPL client follows [clojure-mcp-light](https://github.com/bhauman/clojure-mcp-light)).
The tool schemas follow kmet's parameter convention: the file argument is
`path`, not clojure-mcp's `file_path`.

## Tools

### `clojure_edit`

Structure-aware form editing. Finds Clojure definitions by type and name, then replaces or inserts around them.

The tools here are the model-facing schemas and renderers over
`kmet.app.libs.clj-edit`. The extension's `:clj` eval source contributes the
direct `clj/edit-form`, `clj/replace-sexp` and `clj/paren-repair` verbs, so
they exist in an eval call only while this extension is mounted. When it is
selected, an eval script can also reach the same implementations through
`tools/clojure_edit`, `tools/clojure_edit_replace_sexp` and
`tools/clojure_paren_repair`.

```
clojure_edit:
  path: "src/my_app/core.clj"
  form_type: "defn"
  form_identifier: "my-function"
  content: "(defn my-function [x y] (+ x y))"
  operation: "replace"
```

**Parameters:**
- `path` — path to a .clj/.cljs/.cljc/.cljd/.cljr/.clje/.jank/.jolt/.joke/.lg/.glj/.bb/.edn/.lpy/.cljn file
- `form_type` — `defn`, `defmethod`, `def`, `defmacro`, `deftest`, `ns`, `s/def`, etc.
- `form_identifier` — form name; for defmethod use `"method-name dispatch-value"`
- `content` — replacement Clojure source code; pass `""` with `operation: "replace"` to delete the form (same convention as the edit tool's empty `newText`)
- `operation` — `replace` (default), `insert_before`, `insert_after`

The tools always apply their edits; preview-only and unified-diff modes are not supported.

**Features:**
- defmethod dispatch-value matching (`"shape/area :square"`)
- Unbalanced delimiter rejection (edamame detection — content must be balanced)
- Deletion: an empty `content` with `operation: "replace"` removes the form
- cljfmt formatting — only the forms the edit changed are reformatted;
  untouched forms keep their bytes
- Similar-match suggestions when form not found
- Duplicate-definition guard — an edit that would leave two top-level
  definitions with the same name (or the same `defmethod` dispatch) is
  refused before the file is written; a duplicate that already existed
  elsewhere does not block an unrelated edit

### `clojure_edit_replace_sexp`

S-expression replacement. Changes a specific expression without touching surrounding code.

```
clojure_edit_replace_sexp:
  path: "src/my_app/core.clj"
  match_form: "(+ x 2)"
  new_form: "(+ x 10)"
  operation: "replace"
```

**Parameters:**
- `path` — path to file
- `match_form` — s-expression(s) to find
- `new_form` — replacement s-expression(s); pass `""` with `operation: "replace"` to delete the match (same convention as the edit tool's empty `newText`)
- `replace_all` — replace all occurrences (default false)
- `operation` — `replace`, `insert_before`, `insert_after` (required)

The tools always apply their edits; preview-only and unified-diff modes are not supported.

**Features:**
- Whitespace-normalized matching (ignores formatting differences), but comments
  are significant: a form matching only when comments are ignored is refused
- Unique matching without `replace_all`; multiple matches are refused with their
  line/column positions (insert operations follow the same rule)
- Multi-expression matching (consecutive expressions)
- `replace_all` for renaming symbols across a file; atomic when any occurrence
  matches only when comments are ignored
- Deletion: an empty `new_form` with `operation: "replace"` removes the matched expression(s), including multi-expression matches and with `replace_all`
- cljfmt formatting — only the forms the edit changed are reformatted;
  untouched forms keep their bytes
- Standard edit-style file call, full numbered diff, and colored result rendering

Both tools share the edit pipeline, including its duplicate-definition guard:
an edit that would introduce a second top-level definition of the same name
is refused and the file is left unchanged.

Both tools reuse the host's `render-edit-call` and `render-edit-result` renderers.
Their normal result stores the numbered display diff in `:details :diff`.

### `clojure_paren_repair`

Delimiter repair for Clojure files. Detects unbalanced parens/brackets/braces with
edamame and repairs them delimiter-only (parinferish's tokenizer with
indentation-based closing; existing code is never moved or restructured),
then formats with cljfmt.

```
clojure_paren_repair:
  path: "src/my_app/core.clj"
  format: true
```

**Parameters:**
- `path` — path to a .clj/.cljs/.cljc/.cljd/.cljr/.clje/.jank/.jolt/.joke/.lg/.glj/.bb/.edn/.lpy/.cljn file to repair
- `format` — cljfmt after repair (default true)

**Features:**
- edamame detection of unclosed openers / stray closers
- edamame-based rejection of unbalanced content (content must be balanced)
- cljfmt formatting honoring the project's cljfmt.edn
- Unified diff of the changes

`clojure_edit` and `clojure_edit_replace_sexp` reject unbalanced delimiters
in replacement/match content via the shared `kmet.app.libs.clj-edit` pipeline — pass
complete, balanced forms. Use `clojure_paren_repair` to fix a file whose
delimiters are broken.

### `clojure_eval`

Evaluate Clojure code in a running nREPL server. The server must already be
running: `bb nrepl`, `clj -M:nrepl`, `lein repl`, or the project's REPL.

The evaluation path lives in `kmet.app.libs.clj-eval` over the nREPL client in
`kmet.app.libs.nrepl`, shared with the extension's `clj/nrepl-eval` eval verb
verb. The tool is therefore optional when the eval row is selected.

```
clojure_eval:
  code: "(require '[my.app :as app] :reload)"
  port: 7803          # optional — port files, then the common nREPL ports
  host: "127.0.0.1"   # optional
  ns: "my.app"        # optional target namespace
  timeout: 120000     # optional read timeout in milliseconds
```

**Parameters:**
- `code` — Clojure code to evaluate (required; one or more forms)
- `port` — nREPL port; auto-discovered when omitted
- `host` — nREPL host (default `127.0.0.1`)
- `ns` — target namespace; omitted means the session's current namespace
- `timeout` — read timeout in milliseconds (default 120000)

**Features:**
- Port discovery through `.nrepl-port`, `.shadow-cljs/nrepl.port`,
  `.shadow-cljs/.nrepl-port`, `.cider-nrepl.port` and `nrepl-port`, resolved
  from the session's working directory; when no port file identifies a live
  server, the common nREPL ports (7801, 7802, 7803, 7888, 1667) are probed;
  every candidate is validated with an nREPL `describe` before use
- Persistent sessions per host:port (in memory for the kmet process) — vars
  and loaded namespaces survive across calls
- The target namespace is set through the nREPL `ns` op, with an
  `(in-ns 'ns)` fallback for servers that do not implement it (babashka's
  nREPL answers `unknown-op`)
- Delimiter repair before evaluation (the same delimiter-only repair as
  `clojure_paren_repair`), reported explicitly when it fires instead of
  silently correcting the code
- Output interleaved with values in arrival order (`=> v` lines), including
  stdout/stderr
- Evaluation failures are an explicit `Eval error (class …)` result
- On timeout the tool sends an nREPL `interrupt`; the environment (`:clj`,
  `:bb`, `:shadow`, `:basilisp`) is detected from `describe` and reported in
  `:details`. The connect budget and the read deadline use `Socket.connect`'s
  timeout and `Socket.setSoTimeout`, so a silent server is cut off at the
  deadline (on Jolt's Windows build the read timeout is stored but not
  enforced — blocking sockets; an explicit cancel still closes the connection
  and unblocks it)
- Cancelling the run (abort) closes the connection and returns an
  `Evaluation cancelled (abort requested)` result instead of waiting for the
  timeout

**Why the client is in-tree:** the official `nrepl.core` needs `nrepl.tls`
(`java.security.cert.Certificate`, unavailable in the extension context), and
`nrepl/bencode` — even declared through a `deps.edn` — fails SCI source
evaluation (`definline`, `clojure.lang` imports). The shared library therefore
carries a small pure-Clojure bencode codec and socket client in
`kmet.app.libs.nrepl`. No `deps.edn` means the shipped extension stays loadable in
`jolt dist` builds.

## Skill

### `clojure-edit`

Editing guidelines pulled on demand when working with Clojure files. Covers:
- Choosing between the tools, generic `edit`, and the eval `tools` bridge
- "Smaller edits = higher success rate"
- Parenthesis error handling
- Creating new files workflow
- defmethod dispatch value examples

## When to use which

| Use case | Surface |
|---|---|
| Replace, delete or insert a whole top-level form | `clojure_edit` |
| Change one expression inside a function | `clojure_edit_replace_sexp` |
| Rename a symbol everywhere in a file | `clojure_edit_replace_sexp` with `replace_all` |
| Fix unbalanced delimiters after an errant edit | `clojure_paren_repair` |
| Small text changes or several disjoint hunks | `edit` |
| Scripted or batch edits | `eval` with `clj/edit-form`, `clj/replace-sexp` or `clj/paren-repair` (this extension's `:clj` source), or `tools/clojure_edit*` when the tool bridge is wanted |
| Verify a change in a running nREPL | `clj/nrepl-eval` in an eval call (this extension's `:clj` source), or `clojure_eval` when the tool bridge is wanted |

`clojure_edit_replace_sexp`, `clojure_paren_repair` and `clojure_eval` are
deferred: when they are not declared, load them with `tool_search` first. The
eval bridge shares `kmet.app.libs.clj-edit` and `kmet.app.libs.clj-eval` with the
tools and is reached through the `eval` tool's environment.

## Dependencies

No `deps.edn` — everything is served by kmet's fixed bundled set
(`modules/app/src/kmet/extension.md` § Bundled extension libraries), shared by reference on both
hosts:

- cljfmt 0.16.6 — code formatting (`cljfmt.edn` discovery and its `#re`
  reader live in `kmet.app.libs.clj-edit`, so `cljfmt.config` is only loaded for its
  `default-config` var)
- rewrite-clj 1.3.58 — form parsing/zippers
- edamame — delimiter error detection
- parinferish 0.8.0 — delimiter-repair tokenizer (pure Clojure; parinfer is a JVM lib
  and can't run in SCI contexts)
- clojure.spec.alpha — injected because `cljfmt.config` requires it
  (port on bb, the pinned Maven lib on Jolt)

## Skills

- `clojure-edit` — editing guidelines (when to use which tool, paren handling, small edits, REPL verification with `clojure_eval`)
- Ported from clojure-mcp's `clojure_form_edit.md` system prompt
