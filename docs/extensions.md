# Writing extensions

An extension customises kmet with slash commands, tools, event handlers,
hooks, CLI flags, custom message/entry renderers, UI contributions, and more.
It is an ordinary Clojure namespace with an explicit contract: it depends on
`kmet.extension` — plus the kernel's public `kmet.srce.core` when it names its
plugin var — and is loaded, reloaded and unloaded while kmet runs. Access is
trusted: every loaded `kmet.*` namespace is reachable by reference (see
[Trusted access](#trusted-access)).

This guide covers authoring, packaging and testing an extension. The
[contract reference](../modules/app/src/kmet/extension.md) owns the API
surface — function inputs and returns, the `api`/context keys, allowed
namespaces and lifecycle guarantees. This guide owns layouts, loaders, recipes
and examples, and links instead of restating contract details. Change the
document that owns the behavior.

Related: [customization](customization.md) (user-facing setup and discovery),
[`extensions/README.md`](../extensions/README.md) (the shipped catalog and the
repo layout it uses), and [rpc.md](rpc.md) (extension UI over RPC).

## Hello, extension

```clojure
(ns my.hello-ext
  (:require [kmet.extension :as ext]
            [kmet.srce.core :as srce]))

(srce/defplugin plugin
  {:name  :ext/hello
   :apply (fn [_ctx api]
            (ext/register-command! api
              {:name        "hello"
               :description "Say hello"
               :handler     (fn [ctx args] (str "Hello, " args "!"))})
            nil)})

(defn shutdown [api]
  ;; optional teardown — deregistration is automatic
  nil)
```

A `shutdown` that has work to finish asynchronously returns an undelivered
promise instead of blocking the owner thread: the extension's registrations and
record still go immediately, and its namespaces and jars are released once the
promise settles (`kmet.host.concurrent/after` chains on it).

An extension **is** a plugin: the loader mounts the `plugin` var, `:apply`
receives the extension's ctx and capability map, and everything registered
through `api` is disposed on unload. The contract reference's
[§ The contract](../modules/app/src/kmet/extension.md#the-contract) covers
`:inject`, `{:srce/setup p}`, effect checking, ownership and name conflicts.

The example above is also the **single-file** form; a directory or jar
extension names the same var in `extension.edn` (see
[Directory extensions](#directory-extensions-multi-file-extensionedn)).

Tool interception is one around hook, `ext/on-tool`, shaped
`(fn [op next] → result)`: do not call `next` to settle the call (veto it, or
answer it without executing), call `(next op)` to run the tool — after
rewriting `:args` if the call needs it — and transform the returned map to
rewrite the result. A hook runs on the call's own thread — its own worker in a
parallel batch, the loop's in a sequential one — so it may block (ask the host,
read a file) without holding up its siblings; the chain sits outside the app's
permission policy, which still judges the arguments a hook settled on. The
contract reference's [Hooks](../modules/app/src/kmet/extension.md#hooks) has
the details, and `extensions/clojure/` and `extensions/tree-sitter/` are the
in-repo consumers.

## Trusted access

Extensions are trusted code. Every loaded `kmet.*` namespace is reachable by
reference on both loader backends — `kmet.app.*` internals and `kmet.loader.*`
included — so vars, protocols, records and atoms keep their identity. There is
no allow-list or deny-list. The documented shared layers (`kmet.tui.*`,
`kmet.app.libs.*`, `kmet.host.*`, `kmet.net.*`, `kmet.mcp.*`, `kmet.reakt.*`,
`kmet.hikap.*`, `kmet.srce.core`) and the bundled libraries are loaded from
the extension's own ns forms before its context is built, then shared by
reference. A `kmet.*` namespace that is not loaded on the host fails like any
other missing namespace; declare external libraries in the extension's
`deps.edn`. Unload releases the extension's own namespaces and jars, never
host vars it shared.

The contract reference owns the full policy:
[§ Allowed namespaces and isolation](../modules/app/src/kmet/extension.md#allowed-namespaces-and-isolation).

## Rows an extension mounts

An extension that grows past one body can structure itself as rows: `:rows` in
the plugin map lists composition-shaped rows, and the loader mounts them inside
the extension's own ctx right after `:apply`:

```clojure
(srce/defplugin plugin
  {:name  :ext/review
   :apply (fn [_ctx api] (ext/register-command! api review-command))
   :rows  [{:id :review/store :plugin 'my.review.store/plugin
            :config {:dir "reviews"}}]})
```

The rows are children of the extension, so unloading disposes them; `:plugin`
names a var in the extension's own namespace or on the host classpath. A row
may not name another `:ext/…` source, carry `:mode`, omit a keyword `:id`, or
use a key outside `{:id :plugin :config}`. The contract reference's
[Rows the extension mounts](../modules/app/src/kmet/extension.md#rows-the-extension-mounts)
has the lifecycle and service-visibility rules.

## Where extensions live and what loads them

Extensions are plugins. A run loads exactly the ones its **composition**
names as `:ext/<id>` rows; nothing else loads an extension. The installed set
is discovery: the fixed auto roots — `~/.kmet/agent/extensions` plus
`.kmet/extensions` project-local (pi: `join(agentDir, type)` +
`join(cwd, CONFIG_DIR_NAME, type)`), top-level `:extensions` entries in
`settings.edn`, packages, and the bundled artifacts. The agent dir honors the
`--agent-dir` flag or `KMET_CODING_AGENT_DIR` env override (pi:
`ENV_AGENT_DIR`). Top-level
`:extensions` entries are files or directories resolved against the settings
scope root; they widen the discovered set. Signed and glob entries are
ignored there — the composition decides what loads. Discovery feeds
`kmet plugins` and the `:ext/<id>` resolver; it does not load.

Per-type package filters (`:extensions [...]`) still shape the discovered
list, but they no longer decide whether an extension loads: compose or
remove its row. (Skills, prompts and an eval source's verbs use `/config`'s
`:resources` selection; themes use their own setting; top-level paths are
discovery only.)

An extension that was enabled only through settings after an upgrade is not
migrated automatically: `kmet plugins` lists it unchecked, so compose it once.

Compose an extension in the global or project layer, or through
`kmet plugins` (space toggles the selected row; Tab switches scope; a
disable is a remove patch, so the row's config survives):

```edn
;; ~/.kmet/agent/patch.edn — global composition
{:rows [{:id :ext/clojure :plugin :ext/clojure}]}

;; .kmet/patch.edn — project scope: disable the global row, or compose one
{:patch [{:id :ext/clojure :remove true}
         {:id :ext/grep-tool :plugin :ext/grep-tool}]}
```

The id is the manifest `:name`, or a single file's basename without `.clj`;
the first copy in pi precedence wins. The row's `:config` reaches the
extension as `(:config api)`, and disposing the row unloads it. `/reload`
unloads and loads each mounted row's extension again with the same config; it
does not re-read the composition, so changing which rows are mounted needs a
restart. See [Profiles and composition](profiles.md#extensions-as-rows).

## Built-in extensions (`extensions/`)

The repo ships a set of opt-in extensions in `extensions/` — nothing there is
loaded by default. They are **bundled with the application**: every run mode
(`bb start`, `jolt start`, and the built binaries) offers the whole set in
`kmet plugins` under “Bundled with kmet”, and composing a row enables it in any
scope:

```edn
;; ~/.kmet/agent/patch.edn
{:rows [{:id :ext/clojure :plugin :ext/clojure}]}
```

The retired `:bundled-extensions` settings key is no longer read; a settings
file that still has it needs the row composed instead (or re-toggle the row
in `kmet plugins`).

Bundled extensions are not packages: `kmet install`/`remove`/`list` cannot
see or affect them, and they are never extracted to disk. The artifact root
is the same path in every mode — `extensions/<name>/src` for directory
artifacts, `extensions/<file>.clj` for single files; in a checkout they load
from the real files (directory artifacts natively on Jolt), and in a built
artifact through the bundled resource tree. On Jolt with embedded loader
roots, directory artifacts use the native loader over `embed:<prefix>`, and
single-file resources map their namespace directly to the exact embedded key
(for example `kmet.extensions.deepseek-peak` to
`extensions/deepseek-peak.clj`). Older Jolt releases fall back to SCI.

The shipped set is enumerated in `modules/app/src/kmet/bundled-extensions.edn`;
`bb check-bundled-extensions` validates it (every artifact under
`extensions/` is listed or excluded, a directory manifest names a qualified
`:plugin` var its namespace defines and a `:loader` that includes `:sci`, a
single file defines `plugin`, strict ns-path layout, `deps.edn` with only
`:deps` and no `:local/root`).

The bundled `tools` extension was replaced by the builtin `/tools` session
selector and removed from the manifest. A stale `:ext/tools` row in an ambient
layer (`~/.kmet/agent/patch.edn` or `.kmet/patch.edn`) is removed when a run
starts, with a warning, and the file is saved without it — a remove or config
patch that only targeted the row goes with it. An explicit `--patch` file
still fails the composition, so a layer kmet does not own is never edited.

To develop against an edited copy, symlink (or copy) an extension into the
global or project extensions dir:

```bash
ln -s "$PWD/extensions/grep-tool.clj" ~/.kmet/agent/extensions/grep-tool.clj
```

That only changes which artifact a row resolves to; it does not load by
itself. A bundled extension's row usually exists already (`:ext/grep-tool` in the
global patch layer), and a new extension needs its row composed — `kmet
config`, or `{:id :ext/my-ext :plugin :ext/my-ext}` in a patch layer (see
[Where extensions live and what loads them](#where-extensions-live-and-what-loads-them)).

Built-in extension namespaces follow the layout: a single file is
`kmet.extensions.<name>` (the file's stem); a manifest dir namespaces its
code `kmet.extensions.<name>.*` with the manifest `:plugin` naming a var in
`kmet.extensions.<name>.core`.

Single-file extensions ship without tests (they must stay small and
self-contained); directory-based extensions are separate projects with
their own tests. See [`extensions/README.md`](../extensions/README.md) for the
shipped layout (`src/` is the artifact root) and the catalog.

## Single-file extensions

A `.clj` file in the extensions directory — no manifest, so the plugin var is
found by name:

```
~/.kmet/agent/extensions/
└── hello_ext.clj        ; (ns ...) and (def plugin {:name … :apply …})
```

## Directory extensions (multi-file, `extension.edn`)

A directory containing an `extension.edn` manifest supports extensions with
their own source files. The directory root is a classpath root: namespace
`my-ext.main` lives at `my_ext/main.clj` (strict ns-path layout — dashes →
underscores, dots → slashes; `.clj` → `.cljc` → `.bb` fallback):

```
~/.kmet/agent/extensions/
└── my-ext/
    ├── extension.edn
    ├── deps.edn          # optional: external library dependencies
    ├── my_ext/
    │   ├── main.clj
    │   └── helper.clj
    └── skills/           # optional bundled resources (exact-name access)
        └── my-skill/SKILL.md
```

```clojure
;; extension.edn
{:name   "my-ext"
 :plugin my-ext.main/plugin
 :loader [:jolt :sci]}
```

```clojure
;; deps.edn (optional)
{:deps {cheshire/cheshire {:mvn/version "11.5.3"}}} ;; or just use kmet.net.json
```

The manifest names the extension's **plugin** — `:plugin`, a qualified var
symbol holding a `srce` plugin map (`kmet.srce.core/defplugin`) — and the
loader backends the extension supports — `:loader` (see
[Loader compatibility](#loader-compatibility-loader)). There is no separate
init function: the plugin map's `:apply` **is** the extension body, and its
`:inject` declares the app services it waits for. The manifest may not carry
`:inject` or `:entry` (the retired form) — the map is the one declaration, and
either key fails the load with the replacement spelled out.

`:meta` is optional and opaque to the loader: it is carried through
resolution verbatim and never validated. Nothing reads it at HEAD; other keys
under `:meta` are ignored, and `:meta` may also be absent (a single-file
extension has no manifest).

```clojure
;; my_ext/main.clj
(ns my-ext.main
  (:require [kmet.extension :as ext]
            [kmet.srce.core :as srce]))

(srce/defplugin plugin
  {:name   :ext/my-ext
   :inject {:tools nil :commands nil}   ; or {:ui :optional}
   :apply  (fn [_ctx api]               ; the extension ctx, and its api map
             (ext/register-command! api {...})
             nil)})
```

The kernel mounts the plugin, so the extension stays **pending** while a
declared service is absent and `:apply` runs the moment the last one appears,
and unloading disposes what it registered. A name is a service keyword the
composition provides at the root — for the built-in profiles `:logger`,
`:events`, `:tools`, `:commands`, `:prompts`, `:skills`, `:system-prompt`,
`:sessionPersistence`, `:sessions`, `:projections`, `:agents`, `:agentLoop`,
`:approvals` and `:ui` (`:permissions` in a gated composition or under the
`:permissions {:policy :ask-all}` setting) — or one an app
defines itself; `:optional` entries do not hold the mount, and a name nothing
provides keeps the extension pending, so declare only what you need. Per-agent
services (`:shell`, `:sandbox`) mount under an agent's ctx, not the root, so an
extension cannot wait for them. In an interactive session `/units` shows each
mounted fiber — a pending one names its `waiting-for`, a failed one its error —
and `kmet.app.extensions.core/get-loaded-extensions` reports the same as
`:fiber-state`/`:error`. Everything else is required from there:
internal namespaces resolve by strict ns-path lookup under the extension
root, and declared library dependencies resolve to the jars in `deps.edn`
(see [External library dependencies](#external-library-dependencies-depsedn)).
Internal dependencies are declared in each file's `ns` form:

```clojure
;; my_ext/helper.clj
(ns my-ext.helper)

(defn tool-name [] "my-ext-tool")
```

```clojure
;; my_ext/main.clj
(ns my-ext.main
  (:require [my-ext.helper :as helper]   ; internal dependency
            [kmet.extension :as ext]     ; kmet core, resolved normally
            [kmet.srce.core :as srce]))

(srce/defplugin plugin
  {:name  :ext/my-ext
   :apply (fn [_ctx api]
            (ext/register-tool! api {:name (helper/tool-name)
                                     :description "..."})
            nil)})
```

Requires that don't resolve to a file under the extension root are left
to the loader: declared libraries and built-ins follow the deps/classpath
path, and loaded `kmet.*` namespaces are shared by reference from the host.

An extension's **own** namespaces always resolve internally — regardless of
their prefix. A manifest-dir extension named `tree-sitter` may therefore
have its entry require `kmet.extensions.tree-sitter.tools`: the loader
probes the ns path under the extension root and resolves those requires
before host sharing or a classpath lookup.
The extension name defaults to the directory name (`:name` in the manifest
overrides it).

## Jar/zip extensions (no expansion)

A `.jar` (or `.zip` — same bytes, either suffix) with the directory layout
above at its root loads exactly like the directory: `extension.edn` (+
optional `deps.edn`) on top, code at ns paths, resources by exact name.
The archive is **never expanded on either host** — code and manifests are
served from the zip (babashka probes entries per call through `ZipFile`; on
Jolt the archive is the loader's source root, read through its central
directory), and resources resolve through the archive (babashka:
an artifact-scoped `io/resource`; Jolt: the loader's own resource
resolution, a `jar:file:…!/entry` URL). Nothing is written outside
`~/.m2`/`~/.gitlibs`.
Discovery picks up top-level `*.jar`/`*.zip` files
alongside `*.clj` files and manifest dirs. Pack one with
`bb pack-extension <src-dir> [out.jar]` (verify-then-zip: the `:plugin`
namespace resolves, every `.clj` ns matches its path, `deps.edn` carries only
`:deps`).

## Loader compatibility (`:loader`)

The manifest declares which loader backends the extension supports:

```clojure
{:name   "my-ext"
 :plugin my-ext.main/plugin
 :loader [:jolt :sci]}      ; both backends — see the table below
```

- `:jolt` — Jolt's native loader (real Jolt namespaces; Jolt's default).
- `:sci` — the SCI backend (babashka's and the JVM's only backend; Jolt can
  run it as a fallback).

The host picks from the declared set by its own preference — **the order in
the manifest is not a ranking**:

| host | prefers | selected |
|---|---|---|
| babashka / JVM | `:sci` | `:sci`, when declared |
| Jolt | `:jolt`, then `:sci` | `:jolt` when declared, else `:sci` |

An extension declaring none of the host's backends is **skipped**, not
failed: it is discovered but not loaded, with a note (and a line in the
`/reload` summary). One artifact directory therefore stays portable across
hosts — declare what you support and each host uses its best backend.

A manifest without `:loader` (a legacy extension) is treated as
`[:sci :jolt]` with a warning — exactly the backend it used before the key
existed. A single-file `.clj` extension has no manifest and implicitly
supports both. `bb pack-extension` requires `:loader` for new artifacts.

What the two backends mean in practice is in
[Host support (Jolt)](#host-support-jolt) below.

### Host support (Jolt)

Jolt prefers its own loader: an extension's context there is a set of real
Jolt namespaces, read by the native reader from the extension's own sources
plus its declared deps, shared host layers coming back by reference, and
teardown unmapping what it loaded (`kmet.loader.jolt-loader` adapts the
runtime's loader to the same protocol the bb/JVM SCI backend implements).
An extension declaring `:sci` without `:jolt` instead runs through the SCI
backend on Jolt — the same one babashka uses — as a fallback for extensions
written against the SCI environment. Host differences are implementation,
not author-visible:

- **Classes.** Classes resolve through the compiler, against the runtime's
  class graph — there is no lazily-registered class map (the SCI backend
  builds one: `{:classes {:allow :all}}` delegates instance calls,
  `bb-imports` covers statics/ctors/hints). A class Jolt's graph does not
  supply (e.g. some JDK classes reachable only through a type hint) fails
  the load.
- **SCI.** Jolt's *fallback* backend: an extension whose manifest declares
  `:sci` without `:jolt` evaluates through the same SCI context as on
  babashka. `jolt/deps.edn` and `modules/app/deps.edn` pin the
  `host-protocols-via-metadata` SCI branch for jolt#1031: a SCI defrecord,
  deftype or reify implementing a host protocol copied with
  `sci/copy-var*` stores the method fns in its metadata, so the protocol must
  set `:extend-via-metadata true` for host dispatch to reach it
  (extension-facing `kmet.tui` protocols opt in). Reader features follow the
  host (`:jolt` on Jolt, so `#?(:bb … :jolt …)` selects what the host selects
  natively), and SCI's `*out*`/`*err*` are bound around evaluation and
  registered callbacks.
- **Deps.** bb resolves the closure to jars and serves them with `ZipFile`;
  Jolt uses `jolt.deps/resolve-deps`, which returns the dependency jars
  unexpanded (Maven/git) or `:local/root` paths — both are read in place
  (`extension-jars` returns jars on both hosts).
- **Jars.** Neither host expands an extension archive: babashka probes
  entries per call with `ZipFile`; Jolt passes the archive to the native
  loader as a source root, so a `require` reads the central directory and
  resources answer `jar:file:…!/entry` URLs.
- **Bundled libraries.** The fixed bundled set (see the contract reference's
  § Bundled extension libraries) is shared on both hosts: bb's ports serve
  the namespaces there, Jolt compiles kmet's pinned Maven deps into the
  binary and the host view shares them. `clojure.data.xml` is not in the set
  and is not shared on either host: an extension needing it declares a Maven
  dep, served by Jolt's native loader (its Maven copy uses `definline`,
  which SCI rejects).

## External library dependencies (`deps.edn`)

An extension directory may declare its own library dependencies in a
`deps.edn`; the extension's `ns` form can then require them normally
(`[clojure.data.json :as json]` or simply `[kmet.net.json :as json]`). kmet
resolves the declared dependencies — the complete transitive closure — and
serves them **only to that extension's evaluation context**. The isolation
rules, the shared namespaces and the host-FFI carve-out are in the contract
reference's
[§ Allowed namespaces and isolation](../modules/app/src/kmet/extension.md#allowed-namespaces-and-isolation).

A `jolt dist` binary carries `jolt.deps` through the root `deps.edn`
`:jolt/build :include`, so an extension with a `deps.edn` resolves in dev Jolt,
bb and packaged Jolt binaries alike.

Dep resolution happens **in-process** (via `clojure.tools.deps`, bundled
with babashka — no extra dependency, no JVM) — no subprocess, and nothing
is written outside the normal Maven/Git caches (`~/.m2`, `~/.gitlibs`). A
library an extension requires without declaring it in `deps.edn` fails with
a clear error unless it is part of the fixed bundled set below.

### The fixed bundled set

kmet bundles some libraries in both artifacts and shares them by reference,
so requiring a set member needs **no `deps.edn`** and no host-conditional
code. The set, its portability guarantee and the script-context bindings are
in the contract reference's
[§ Bundled extension libraries](../modules/app/src/kmet/extension.md#bundled-extension-libraries-fixed-set).

### Limits (inherent to Babashka)

- Babashka only runs libraries it supports: pure-Clojure code using classes
  it exposes. Libraries needing `definterface`, `deftype` with non-protocol
  interfaces, or unexposed Java classes fail to load — in plain bb too.
- The fixed bundled set (see the contract reference's § Bundled extension
  libraries) is injected by reference: omit those libs from `deps.edn` (a
  declared copy is ignored).
- Libraries babashka implements natively (cheshire, clj-yaml, http-kit,
  selmer, ...) usually cannot be replaced by their raw Maven versions — the
  Java classes are missing or not registered for reflection — and are not
  in the set; kmet warns when an extension pins one. Use `kmet.net.json`,
  `kmet.net.http` or `kmet.tui.markdown` instead; for YAML, the app-internal
  `kmet.app.yaml` subset parser is reachable by reference (no flow
  collections). The `clojure.data.xml` family is not provided either: an
  extension needing it declares a Maven dep, served by Jolt's native
  loader (its Maven copy uses `definline`, which SCI rejects).
- Single-file extensions (plain `.clj` files, no directory) cannot carry a
  `deps.edn` — they can use the bundled set, the documented shared layers and
  every loaded host namespace, but no external library.

## Outbound HTTP (`kmet.net.http`)

All outbound HTTP from an extension goes through `kmet.net.http` — the
single proxy-aware boundary shared by reference with the host. It is the
portable choice: `babashka.http-client` is not part of the portable shared
surface, so a direct use resolves to the host's copy where present and
otherwise needs its own `deps.edn` entry.

```clojure
(ns my-ext.main
  (:require [kmet.net.http :as http]))

(http/get "https://api.example.com/status" {:timeout-ms 5000})
;; => {:status 200 :headers {...} :body "..."}
```

- `request` / `get` / `post` / `request-json` with `:as` (:string/:bytes/
  :stream), `:timeout-ms`, `:throw?` (default true — HTTP >= 400 throws
  `{:type :http-error :status :headers :body}`), `:follow-redirects`,
  `:signal` (cancel atom, curl transport) and `:proxy` (:env by default —
  HTTPS_PROXY/HTTP_PROXY/SOCKS_PROXY/ALL_PROXY/NO_PROXY are honored
  automatically, curl semantics; `:proxy :none` forces a direct
  connection). Stream responses (`:as :stream`) must be finished with
  `http/close!`.
- Transport failures throw `{:type :transport-error}`; errors carry stable
  retryable message tokens ("network error" for connect/DNS/timeout/RST).

## Background work (`kmet.host.concurrent/spawn`)

Under the SCI host contexts (bb and the JVM, and a `:sci`-only extension on
Jolt) extension code runs without `future`/`pmap`/`pcalls` — SCI is a pure
interpreter with no bundled `Executor`, while `babashka` injects `future`
only at the host level (`sci/init {:namespaces {'clojure.core {'future …}}}`).
`kmet` deliberately does **not** forward it; use the shared helper
`kmet.host.concurrent/spawn` (the same daemon-`Thread` helper the shipped
adapters already copied):

```clojure
(ns my-ext.main
  (:require [kmet.host.concurrent :as concurrent]))

(concurrent/spawn (fn [] (try (do-work) (catch Throwable _ nil))))
;; => Thread (started, daemon=true); exceptions swallowed, interrupt/join via the returned Thread
```

- Whitelisting `future` would pull in an implicit global pool, let extension
  work survive `unload-extension!` or `/reload` and keep `kmet`
  alive past shutdown, enable unbounded submission with no backpressure, and
  need the rest of the family (`future-call`/`future-cancel`/`pmap`/`pcalls`)
  for consistency. An explicit daemon `Thread` keeps the lifecycle obvious
  and keeps unload/reload clean. On Jolt's native loader there is no
  interpreter in the way — the extension runs in the runtime — so this is a
  convention there rather than an enforced absence (a `:sci` fallback
  context on Jolt has the same absence as bb); the lifecycle reasoning is the
  same, because `unload` still cannot stop work you started. Keep `Thread`
  use through `kmet.host.concurrent/spawn` — don't construct `Thread.`
  directly in extensions.

## Building UI

Extensions that contribute interactive components (`ui/custom`) build them
with `kmet.tui.*` — the same pi-tui-derived component library the kmet UI
itself is built on. The namespaces are shared **by reference**: extension
components are the same `IComponent` records the host renders, so keys,
focus, theming and caching behave identically, and there is nothing to
reimplement.

```clojure
(ns my.dialog
  (:require [kmet.hikap.component :refer [track!]]
            [kmet.tui.macros :refer [defcomponent]]
            [kmet.tui.theme :as theme]
            [kmet.tui.utils :as u]))

(defcomponent MyDialog [message-atom]
  (render [this width]
    (track! this width)
    [(theme/fg (theme/get-current-theme) :text
               (u/truncate-to-width @message-atom width))]))
```

A `track!` body's `@atom` rewrite is lexical: a plain deref inside a helper
fn called from the body is untracked. Use `kmet.reakt.core/tracked-deref` at
the helper's read site (or pass the value in); reserve `track-deps` for
value-less dependencies.

What is available: the core protocol records (`container`, `box`, `text`,
`spacer`, `markdown`, `input`, `editor`, `editing`, `select-list`,
`settings-list`, `filter-panel` (the filterable list panel the simple
selectors share — the caller supplies rows, filtering and chrome), `stack`,
`v-stack`, `h-stack`, `expandable-text`, `image`,
`spinner`, ...), `kmet.tui.theme` (styling — including
`theme/get-settings-list-theme` for the selector look),
`kmet.hikap.component` (`track!`/`track-deps` reactive caching,
`with-let`), `kmet.tui.macros` (`defcomponent`), `kmet.tui.keybindings`, `kmet.tui.keys`,
`kmet.tui.fuzzy` and `kmet.tui.autocomplete`. Extension components must follow
the duck-typed `{:render :handle-input :invalidate}` contract accepted by
`ui/custom` (returning a real record is also fine). Extension components are
weakly watched: the `track!` and reaction registries hold them weakly, so a
component nothing references is reclaimed by the render loop's sweep even
when a drop site forgets `dispose`. That backstop is not a contract —
`ui-set-widget` replacement, dialog close and `/reload` dispose
deterministically, and anything GC cannot release (timers, subprocesses,
listeners, `with-let` cleanups) still requires `dispose`. Access is trusted:
a loaded `kmet.tui.*`, `kmet.app.*`, `kmet.srce.*` or `kmet.loader.*`
namespace resolves by reference; a name that is not loaded on the host fails
like any other missing namespace.

Transient notifications use `ui-notify`: `(ext/ui-notify api "Done" :info)`
flashes a message in the TUI, and an optional opts map —
`(ext/ui-notify api "Done" :info {:duration-ms 5000})`, or `nil` TYPE to set
only the duration — overrides the flash duration. RPC accepts and ignores the
opts, as do other front ends without duration support.

Mount the component with `ui-custom` (the pattern and its options are in the
contract reference's § UI, and
[`extensions/README.md`](../extensions/README.md#building-ui) documents it
from the shipped extensions' side).

## Eval sources

An extension can add live values and `/eval` verbs to the persistent eval
environment. The source is read when an eval environment is built and on later
calls, so it can expose current state instead of a snapshot:

```clojure
(ext/register-eval-source! api :license
  (fn [{:keys [cwd verbs]}]
    (let [{:keys [edit]} verbs]
      {:doc "Add the SPDX header to a source file."
       :ns {'ext.license {'add! (with-meta
                              (fn [path]
                                (edit (str (fs/path cwd path))
                                      "(ns "
                                      ";; SPDX-License-Identifier: MIT
(ns ")))
                              {:doc "Add the SPDX header to a source file."
                               :arglists '([path])
                               :source "(fn [path] (edit (str (fs/path cwd path)) \"(ns \" \";; ...\"))"})}}
       :macros {}
       :commands {:license-lint
                  {:description "List files without an SPDX header"
                   :run (fn [{:keys [args]}] ...)}}})))
(ext/unregister-eval-source! api :license)
```

The optional third argument is registration metadata:
`{:description "License helpers: license/add!." :verb-names ["ext.license/add!"]}`.
The eval manifest never invokes the source; it lists each mounted source's
bounded verb names from `:verb-names` (a collection, or a 0-arg fn for a
dynamic catalog), with arglists and docs behind `(help :source-id)`. The source
id is the public call alias (`license/add!`); put verbs meant as `<id>/verb`
under `ext.<id>`, and keep the source fast — it runs synchronously and is read
on every eval call. The model discovers the source with `(help)` and its
catalog with `(help :license)`.

The full shape, the `:verbs`/context keys, metadata fields, `/config`
selection, reserved names and failure rules are in the contract reference's
[Eval sources](../modules/app/src/kmet/extension.md#eval-sources-register-eval-source)
section.

## Testing an extension

Use `create-nullable-api` to call `:apply` against a captured state atom
without a kmet runtime; the contract reference's
[§ Testing extensions](../modules/app/src/kmet/extension.md#testing-extensions)
defines the state shape and the deregistration contract.

The fixture in a directory-based extension's own test tree:

```clojure
(ns my.hello-ext-test
  (:require [clojure.test :refer [deftest is]]
            [kmet.extension :as ext]
            [my.hello-ext :as sut]))

(deftest the-plugin-registers-hello-command
  (let [{:keys [api state]} (ext/create-nullable-api)]
    ((:apply sut/plugin) nil api)
    (is (contains? (:commands @state) "hello"))))
```

Run those tests from inside the extension directory against its own deps
(`bb test`), or from the repo root — extension test trees are part of the
`bb test` manifest. For runtime integration tests, `load-extension!` +
`unload-extension!` against the real registries (see
`modules/app/test/kmet/app/extensions/`).

Single-file extensions have no test tree of their own: validate changes by
loading the file through `load-extension!` or against
`kmet.extension/create-nullable-api`.

## Worked example

A complete extension showing the common pieces:

```clojure
(ns my.ext
  "Example: command + tool + event handler + status."
  (:require [clojure.string :as str]
            [kmet.extension :as ext]
            [kmet.srce.core :as srce]))

(srce/defplugin plugin
  {:name  :ext/my-ext
   :inject {:tools nil}          ; wait for the tool registry
   :apply (fn [_ctx api]
  (ext/ui-set-status api "my-ext" "loaded")

  (ext/register-command! api
    {:name "uppercase"
     :description "Uppercase a string"
     :handler (fn [ctx args] (str/upper-case args))})

  (ext/register-tool! api
    {:name "my-echo"
     :description "Echo the text argument"
     :params {:text {:type :string :description "Text to echo"}}
     :execute (fn [args] {:content (str "echo: " (:text args))})})

  (ext/on-event api :agent-end
    (fn [ev ctx] (ext/ui-notify api "Turn finished" :info)))

  (ext/on-input api
    (fn [{:keys [text]}]
      (when (str/starts-with? text "!magic")
        {:action :transform :text (str "The magic word is " text)})))
  nil)})

(defn shutdown [api]
  (ext/ui-set-status api "my-ext" nil))
```

More complete extensions to read: `extensions/clojure/` (a directory extension
with tools, a skill, and custom renderers) and `extensions/mcp-adapter/` (tool
sources and an overlay panel).

Builtin names in `kmet.app.commands/reserved-command-names` (currently
`/tools` and `/config`) cannot be registered by an extension: the
registration throws
`:kmet.app.commands/reserved-command-name`, and the builtin claims the name.

Tool availability has two layers. `ext/set-active-tools` changes the runtime
selection for the current agent and is not persisted. The persistent
selection — global and project lists of enabled tools — belongs to the host's
resource service (`kmet.app.resources`); the extension
API deliberately exposes no settings writer. An extension that contributes a
tool makes it available; whether it is selected is the user's choice.

`codemode` and `eval` are mounted but opt-in (`:default-enabled? false`; see
[Resource selection](configuration.md#resource-selection)). While no script
tool is on, `:sandbox` tool sources stay registered — their tools are simply absent from the model's script
surface until the persisted `:resources` selection or the `/tools` session
selector enables one
of them. A disabled `tool_search` likewise leaves `:deferred` sources registered but
unpromotable (the run warns about the orphaned sources; see
[Tools](configuration.md#tools)).
