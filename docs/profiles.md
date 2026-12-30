# Profiles and composition

A profile is the set of services a kmet run mounts. `--profile` picks one; the
default is `tui`.

```sh
kmet                                   # the TUI (--profile tui)
kmet --profile print "list the files"  # one prompt, then exit
kmet --profile rpc                     # EDN command stream on stdin/stdout
kmet --profile server --port 7777      # the session protocol on a socket
kmet --port 7777 --token …             # the TUI attached to that server
```

`--mode` is the older spelling of the same switch: `--mode rpc` runs the rpc
profile, and `--mode text` / `--mode edn` run the print profile and choose its
output — `-p`/`--print` is `--mode text`.

## What a run mounts

Every profile composes the same kind of thing: **rows**. A row is one service —
the extension host, the event bus, the tool registry, the session log, the
agent factory, the system-prompt builder, the mode that runs the whole thing —
and the row list is what a boot mounts, in order.

A row may declare `:when :local` or `:when :remote`, selecting the
composition role from the invocation: a run with no `--port`/`--socket` hosts
the session hub and mounts the `:local` rows (`:session-registry`, `:hub-ui`,
`:approvals`, and the in-process `:client`), while a server target mounts the
socket client, leaves the hub rows out, and selects `:remote`. The `server`
profile hosts the hub even when `--port` names its listener, so it stays
`:local`. A row without `:when` mounts in both roles (extension rows are the
local-only exception below).

In `:bundle/minimal` every hub/runtime row — the extension host, event bus,
tools and tool rows, commands/prompts/skills/resources, the deferred
`:global-resources` user-scope resource loader, system prompt, session log,
agents, loop, compaction, and approvals — is `:when :local`; only `:logger`
and the deferred `:world` mount in both roles. A diagnostic mount (`--dump-state`)
leaves `:world` and `:global-resources` deferred, so it reads no machine
settings or resource files. `:ext/…` extension
rows are local-only too: an explicit `:when :remote` on one is refused, and the
`:remote` role skips them. An attached client therefore mounts no hub runtime
and no local extension runtime; its rows are the shared world/logger, the
deferred socket client and the mode. Front-end
extension reads in the TUI degrade to the empty defaults (no local markdown
transformers, renderers or extension host registrations); session-affecting
extensions live on the hub.

The single `tui` profile uses this to run the same terminal front end and
protocol path over either transport: no target mounts the in-process client,
and `--port`/`--socket` mounts the socket client. An in-process run's hub
routes dialogs and approvals through the session registry, and the TUI answers
their records with `:respond`; an attached client mounts no local UI/approval
provider.

The built-in composition — every bundle and profile, row by row, with what each
row injects and provides and the tools the model is offered — is the generated
[`composition.md`](composition.md). Do not edit it: it is what the build ships,
and `bb check-catalog` fails when it falls behind.

For your own machine, `--dump-config` prints the same list with your layers
applied, without booting anything:

```sh
kmet --dump-config
```

Each line names the row id, the namespace that provides it, what the row
injects from other rows, what it provides, and its config. The dump prints
every composed row, including rows whose `:when` role is the other one, and
does not annotate `:when` or `:defer` — the generated catalog's flags column
shows those markers. `--dump-state` answers the other question — what a boot
actually built: it boots the same rows and prints the ctx tree, with each
fiber's state, what it provides and what it is waiting for, then notes the
deferred and role-skipped rows. A row that declares `:defer` (`:world`, the process
world the entry mounts for a run) is not mounted by a dump — a dump must not
read your settings — so the tree is a row shorter, and a trailing
`deferred: …` line names what was held back.

## Patching a composition

A **layer** is plain EDN — the same shape the built-in profiles use. Two files
(below) apply a layer to every profile, and `--patch FILE` adds one to a
single run:

```clojure
{:rows  [{:id     :my-service
          :plugin my.extension/service-row}]   ; a row to insert
 :patch [{:id :tools :remove true}             ; and edits to existing ones
         {:id :agentLoop :config {:max-steps 8}}]}
```

A patch entry addresses a row by `:id` and does one of three things:

- **change its config** — `{:id :agentLoop :config {...}}` deep-merges into the
  row's config;
- **replace its source** — `{:id :tools :plugin my.ns/plugin}`, with the card
  keys `:name :inject :provide` if the replacement needs them;
- **remove it** — `{:id :tools :remove true}`.

A row without an `:id` in `:patch` is a **new row**: it takes `:after`/`:before`
to say where it goes (or appends), and must carry a `:plugin`. Its `:id`
defaults to the plugin's name.

### Your own layers

Two files apply to every profile, so a run needs no `--patch` flag to carry
them:

1. `~/.kmet/agent/patch.edn` — global (`KMET_CODING_AGENT_DIR` relocates it);
2. `.kmet/patch.edn` — project-local, resolved against the current directory.

A missing file is not a layer; an existing one is read and validated like a
`--patch` file, so a malformed file fails the composition by name rather than
being ignored. A row or insert patch naming an `:ext/<id>` that no installed
extension answers to is removed when the run resolves the layer, with a
warning, and the file is saved without it — as is a remove or config patch
that only targeted the row. A patch naming, or anchoring on, a row this
composition does not have is dropped the same way, with a warning, but the
file is left alone: the id may be a typo or a row from another kmet version,
and only you can decide which. `kmet plugins` is where you decide: the next
save it makes drops the remove and config patches whose target no built-in row
and no row in either ambient layer names. The two ambient layers are kmet's to
maintain (`kmet plugins` writes them); an explicit `--patch` file stays strict
and fails the composition instead.

The application order is **built-in table, global, project, then each
`--patch` flag in the order given**, so a project layer overrides a global one
and a `--patch` flag overrides both. This is kmet's usual scope order (project
over user), applied to composition; [`architecture.md`](architecture.md) § Composition
records the difference from dsh, whose home-level patch is applied after the
profile's own and no project layer exists.

A project layer is project code: a row names a plugin var or an installed
`:ext/<id>`, so a `.kmet/patch.edn` in a cloned repository can mount code at
boot. kmet has no project-trust prompt (project settings and resources load
unconditionally, as in pi), so review the file like any other project
configuration before running in that directory.

### Extensions as rows

Extensions are plugins: a run loads exactly the ones its composition names,
and nothing else loads an extension. A layer names one by id:

```clojure
{:rows [{:id :ext/grep-tool           ; the row identity a patch targets
         :plugin :ext/grep-tool        ; the installed extension's id
         :config {:roots ["src"]}}]}   ; reaches the extension as (:config api)
```

The id is the manifest `:name`, or a single file's basename without `.clj`
(`grep-tool.clj` is `:ext/grep-tool`); `:id` defaults to the source, so it can
be omitted until another layer needs to patch the row. Resolution reads the
installed set — top-level settings paths, `~/.kmet/agent/extensions` and
`.kmet/extensions`, packages, and the bundled artifacts — without loading
anything, so `--dump-config` names the row. An unknown id in a profile row or
an explicit `--patch` file is a composition error before boot; in the two
ambient layers it is dropped with a warning instead (see *Your own layers*).
The first copy in pi precedence wins, so a user's copy shadows a bundled one.

Settings no longer enable an extension: `:extensions` paths and package
sources are discovery, and the retired `:bundled-extensions` key does not
decide what loads. The row must mount after the `:extensions` host row (the
first row `:bundle/minimal` actually mounts — the deferred `:world` row above
it is the entry's, not the boot's — so an appended layer already follows);
disposing the row unloads the extension, and `/reload` reloads each mounted
row's extension with the same config (a changed composition needs a restart).

`kmet plugins` is the editor for these rows: space composes the selected
extension in `~/.kmet/agent/patch.edn` or disables it with a remove patch
(the row and its `:config` stay, so re-enabling is lossless); the project
scope writes a project row or a remove patch in `.kmet/patch.edn`. A write
re-renders the file's EDN and keeps its leading comments (inline comments
inside the map are not preserved).

The built-in tools are rows too (`:tool/read`, `:tool/bash`, … in the built-in
bundle), so the screen lists them under **Built-in tools**: toggling one in
the global scope writes its remove patch (or drops it again), and the project
scope unloads a globally composed row or re-inserts one the global layer
removed. Skills, prompts and themes keep their settings/resource resolution;
their runtime selection is `:resources` in `settings.edn` (the retired
`:default-tools` key is ignored), and only the mounted tools count.

The extension's own plugin still mounts under the host ctx, so an `:ext/…` row
belongs to a root profile, not an agent preset.

A row-mounted extension initializes during boot, before the process world loads
its provider catalogs and `models.edn`; the world then recomposes provider
registrations, so registering one is safe, but reading the catalog at init is
not.

A patch that targets an id an earlier layer *removed* is a no-op (a project
layer disabling a row the global layer already disabled does not fail); an id
that was never present is an error, except in the two ambient layers, where
the patch is dropped with a warning (see *Your own layers*). A `:remove` patch
therefore needs a row to target somewhere earlier in the composition: `kmet
plugins` keeps a disabled extension's row (with its config) and only adds the
remove patch, so if you delete that row by hand, delete its remove patch too.

Every mistake is refused by name before anything boots: an unknown row id (the
two ambient layers drop such a patch with a warning instead), a duplicate id,
a patch that changes nothing, a `:remove` that also sets config, an unknown
patch key, an unknown row role, or a file that is not `{:rows … :patch …}` —
each names the offending entry (`:kmet.sklop/unknown-row`,
`:kmet.sklop/bad-patch`, `:kmet.app/bad-patch-file`,
`:kmet.app/bad-row-role`, …).

## Checking a layer before you run it

`--dump-config` composes and prints without booting, so it is the cheap way to
see what a layer did:

```sh
kmet --dump-config | grep my-service
kmet --dump-config --patch ./layer.edn | grep my-service
kmet --dump-state  --patch ./layer.edn      # …and what the boot made of it
```

`--dump-default-config` prints the shipped table alone — no global or project
layer, no `--patch` — which is what to diff against when you want to see what
your files changed:

```sh
diff <(kmet --dump-default-config) <(kmet --dump-config)
```

`--dump-config`, `--dump-default-config` and `--dump-state` are separate dumps;
passing more than one is a usage error rather than a silent pick.

## Profiles this build ships

| profile | what it does |
|---|---|
| `tui` | the single interactive terminal profile (the default), always on the session protocol. With no target it hosts the session hub and uses the in-process client (`:session-registry`, `:hub-ui`, `:approvals`); with `--port` or `--socket` (and `--token`) it attaches over the socket to a `server`, so several TUI clients can share one session — see [`serve.md`](serve.md) |
| `print` | runs one prompt and exits; `-c`/`--session` resume a stored session; `--mode text` streams the answer, `--mode edn` prints the session header and events as EDN |
| `rpc` | the long-lived EDN protocol on stdin/stdout — see [`rpc.md`](rpc.md) |
| `server` | the session protocol on a socket: connections create or attach sessions; `--port` (0 asks the OS) or `--socket`, a bearer token, `--max-sessions` — see [`serve.md`](serve.md) |

Ask-all is a hub/session policy, not a profile: set `:permissions {:policy
:ask-all}` in settings to make every session's tool calls ask through the
hub's `:approvals` path (the in-process hub, an attached TUI and a future web
client all answer through `:respond`, first answer wins). `:bundle/gated`
remains the reusable policy bundle for a composition layer, and `:rpc-ask`
remains the RPC stack.

A profile whose mode row a layer removed is not an error: the boot mounts the
remaining rows, reports what it mounted, and exits, which is how you inspect a
composition without running an agent (and without loading the process world,
which only a run needs).
