# Server mode

`--profile server` serves the **session protocol** over a socket. It is the
same EDN command table the in-process TUI client uses
(`kmet.app.protocol/client-commands`), backed by the process's
`:sessionRegistry`: a connection is a protocol client, not an agent, and it
creates, loads or attaches the sessions it wants.

```sh
kmet --profile server                      # TCP on 127.0.0.1, an OS-chosen port
kmet --profile server --port 7777          # TCP on 127.0.0.1:7777
kmet --profile server --socket /tmp/kmet.sock
```

The server announces what it bound — and the token — on its own stdout before
it accepts anything:

```clojure
{:type :listening :transport :tcp :port 44731 :token "…" :max-sessions 8 :idle-timeout 1800}
{:type :listening :transport :unix :socket "/tmp/kmet.sock" :token "…" :max-sessions 8 :idle-timeout 1800}
```

`--port 0` (the default) asks the OS for a free port. TCP is bound to loopback
only: phase 1 is one host and one principal — many clients, one identity — and
there is no flag that exposes the socket on an interface. `--socket` needs a
host with unix-domain sockets (the babashka and JVM builds have them, and Jolt
from 0.8.32); where there is none (Jolt before 0.8.32) the server says so on
stderr and falls back to TCP loopback. A bound unix socket is chmod'd
owner-only (`rw-------`); connect still requires the protocol token. While the listener is open, a transient
accept failure is logged and retried with bounded backoff instead of ending the
accept loop; a fatal failure logs and closes the server queue and listener,
while closing the listener normally ends the loop quietly.

## Connecting

A fresh connection is greeted before it is asked anything:

```clojure
{:type :hello :auth-required true :transport :tcp :port 44731
 :protocol-version 1 :kmet-version "v0.8.0-56-g63374117"
 :capabilities #{:session-stream :ui-request :ui-output :ui-state
                 :approvals :extension-commands}
 :limits {:max-line-bytes 8388608 :max-record-bytes 8388608
          :max-pending-requests 128 :max-in-flight-commands 256}}
```

The first record a client sends authenticates it and offers its protocol
version and capabilities:

```clojure
{:type :auth :token "…" :protocol-version 1
 :kmet-version "v0.8.0-56-g63374117"
 :capabilities #{:session-stream :ui-request :ui-output :ui-state
                 :approvals}}
```

The answer is the connection's protocol client, with the negotiated
capabilities and the same limits:

```clojure
{:type :ready :client-id "client-7d9070f3-…" :protocol-version 1
 :kmet-version "v0.8.0-56-g63374117"
 :capabilities #{:session-stream :ui-request :ui-output :ui-state
                 :approvals :extension-commands}
 :client-capabilities #{:session-stream :ui-request :ui-output :ui-state
                        :approvals}
 :limits {:max-line-bytes 8388608 :max-record-bytes 8388608
          :max-pending-requests 128 :max-in-flight-commands 256}}
```

The auth record may also carry `:interactive? true`: a human-attended client
the idle reaper never drops (the TUI sends it). It changes no command.

The handshake requires the **exact build version** on both sides: the server
advertises `kmet.app.version/kmet-version` as `:kmet-version` in `:hello` and
`:ready`, and `:auth` must carry that same string. A missing or mismatched
`:kmet-version` is refused with an error and closes the connection; there is no
cross-version compatibility shim and interaction kinds and answer shapes match
that exact build. `:protocol-version` is the wire-schema number (1 is the only
one this server speaks); an auth record with another `:protocol-version` is
refused, and an omitted one means 1. Capabilities are advisory: a client lists
what it understands, the server answers the known subset in
`:client-capabilities`, and unknown capability keywords and unknown record
types are ignored (tolerance) rather than refused. A command with a malformed
envelope (not an EDN map, no keyword `:type`, or over the record bound) is
answered with a failure response; an unknown command type is answered with
`Unknown command`; both leave the connection usable. Known protocol record
shapes are validated on both sides (a response needs boolean `:success` and,
when false, string `:error`; request/UI records need string `:id`; hello/ready
carry version, capability set and limits).

The client starts detached: `create-session`, `load-session`,
`resolve-session` or `attach` binds it to a session. A command before `:auth`
is refused by name (`authenticate first`), a wrong token is refused
(`authentication failed`), and either refusal closes the connection.

The token is generated when `--token` is absent and announced in the
`:listening` record. A token passed with `--token` is not echoed: it is already
the caller's secret, and stdout is a log.

### TUI clients

The default `tui` profile is the single terminal front end: the same code
and protocol path run whether the transport is in-process or a socket. With no
target it opens the process's own session hub and an in-process client; with
`--port` or `--socket` it attaches over the socket to a `server`. There is no
separate remote profile — the target selects the transport. It takes the same
`--port`/`--socket`/`--token` flags as the server:

```sh
# one process serves the sessions
kmet --profile server --port 7777 --token secret

# each process is a TUI client; both attach to the same session id
kmet --port 7777 --token secret
kmet --port 7777 --token secret --session <id>
```

The first client creates a session through `create-session` unless
`--session`/`--continue` names one; `/session` prints its ID, and the second
`--session <id>` resolves it on the server (a live registry entry or a stored
file) and attaches. Both then
see the session's stream, prompts and settings; an approval is answered by the
first client that responds. `q`/the TUI's exit closes the connection and
detaches it — the session and its run stay alive for the other client or a
later reattach.

The `:tui` profile's attached client mounts only the shared `:logger` and
deferred `:world`, the deferred socket client and the mode: every hub runtime
row and the extension host are `:when :local`, and
`:ext/…` rows are local-only, so the server owns every session, agent and
session-affecting extension. It always opens its `:client` connection and
resolves, creates or loads the session through the session protocol: with no
target the in-process client talks to the process's own session registry,
while a server target mounts the socket client and leaves the local hub rows
out. The same commands, session choices and auth record cross either transport;
the connection world (`kmet.app.client.world`) turns the auth record into
creation defaults (`:cwd`, explicit run overrides and `:create-opts`). The
client sends no loaded settings: the hub derives each session's world from the
session cwd — global settings overlaid by `<session-cwd>/.kmet/settings.edn`,
project skills/prompts/context files from that cwd, and the session resource
selection. `--session-dir` is a hub process setting resolved once at startup
on the `:world`/hub defaults (the CLI flag wins over settings); the in-process
and server transports use that one root, no connection can send `:session-dir`
in auth, creation options or `set-config`, and a client creates no session
directory. The hub loads user-scope skills and prompt templates once through
the hub-local `:global-resources` row in `:bundle/minimal` (deferred so a
diagnostic mount loads no process resources). The session header keeps explicit creation overrides only (not the
derived config), so loading it re-derives the current settings. The client
writes settings through the hub (`save-setting`), reads the hub model catalog,
project environment, resources and loaded extensions through protocol
commands, and shares through `share-session`; its own files hold only
front-end-local state (keybindings, theme assets, composition). Credentials
remain the server process's; `/login` and `/logout` are hub-owned interaction
flows over the command executor.

`--session <id|path>` is resolved on the connection, `--continue` loads this
cwd's newest stored session, and `--resume` lists the sessions; the picker's
rename and delete actions go through the protocol. `/export` writes on the
connection's side — the live agent supplies the system prompt and tools, and a
relative path resolves there inside the hub's allowed roots. `/reload` is a hub
command: it re-reads settings, reloads mounted extensions, `models.edn`/provider
catalogs, global resources and every session's world/prompt, and publishes
`:session-start` with `:reason :reload` to every attached client. A reload that
removes a required service leaves its dependent rows `:pending` and answers
`:restart-required true` with the pending rows (`:pending`); composition edits
(`kmet plugins`, patch files) remain restart-required. The same remote subset
from [Remote clients are a subset](#remote-clients-are-a-subset) applies.

## The session commands

The command vocabulary is `kmet.app.protocol/client-commands`; the handlers are
`kmet.app.client`. The transport-neutral facts are:

- a command is one EDN map with `:type` and an optional `:id`; its
  payload is projected to EDN-safe data and a live control object (an atom,
  function or host object) is refused with a failure response;
- its response repeats `:id` and names the session when it has one. Outbound
  records are projected and validated the same way: a non-EDN response becomes
  a correlated failure response and a non-EDN stream record is dropped, so an
  unreadable line never reaches the wire or tears the connection down;
- `respond` requires an attached session and is scoped to it: its `:answer`
  field is an EDN answer map (for approvals, the verdict map), a pending id in
  the attached session is answered, an id pending in another session, an
  initiator-scoped question answered from another connection, or one already
  resolved answers `:answered false`, and a command naming another `:session`
  is refused. A malformed answer — not a map, or a map that does not match the
  pending interaction kind — is refused with a failure response and leaves the
  pending interaction open;
- `dialog` is the client-originated interaction path: it requires an attached
  session, carries a `:request` descriptor with `:kind` from
  `protocol/interaction-kinds` — `:confirm`, `:select`, `:input`, `:editor`,
  `:form`, `:wait` — and `:source :hub|:extension` (a client-originated
  descriptor defaults to `:hub`), publishes a pending `:ui-request` record on
  the session stream, and waits for its `:respond` answer map. Descriptors
  carry optional `:title`, `:message`, `:items`, `:fields`, `:actions`,
  `:default`, `:cancel-value`, `:view` (a selector/progress view hint),
  `:search`, `:timeout`/`:timeout-ms`
  and `:scope` (`:session` or `:initiator`), and are plain EDN data: no
  Hiccup, functions, live objects or
  TUI-only keys. An unknown kind is refused, not tolerated. A client-originated
  dialog defaults to `:initiator` delivery: only the requesting connection
  receives and replays its record, answers it and sees its
  `:request-resolved`; detaching or changing session from that connection
  cancels it, and a session move dismisses it. An explicit `:scope :session`
  overrides that default: the record is broadcast to every subscriber, a late
  subscriber sees the pending request, the first `:respond` wins, and the last
  subscriber leaving or a session move dismisses it `:detached`. A descriptor
  with `:secret? true` (top-level or on any field) is always delivered to its
  initiator and never broadcast. A timeout dismisses it `:timeout`; an explicit
  cancellation (`:answer {:cancelled true}`), a cancelled run, or the
  requesting connection detaching or changing session dismisses it
  `:cancelled`. Each dismissal publishes a `:request-resolved` record in the
  interaction's delivery scope and answers the caller with the interaction
  default. The response carries
  `{:request-id ID :answer ANSWER-MAP :value VALUE}`;
- interaction answers are EDN maps keyed by kind: `:confirm` takes
  `{:value boolean}` (or `{:confirmed boolean}`), `:select` takes
  `{:value chosen}`, `:input`/`:editor` take `{:value string}`, `:form` takes
  `{:values {field value …} :action keyword}` (or a map under `:value`), and
  `:wait` takes any EDN map; any kind may instead carry `{:cancelled true}`.
- multi-step hub flows live in `:sessionRegistry`, not in a client. A hub
  command receives `:interaction` in its command context (`:start!`,
  `:cancel!`, `:cancel-all!`, `:flows`). `:start!` runs the flow's run function
  on a hub worker task with the session context bound; the run receives a
  per-flow `:signal` atom, a blocking one-shot `:ask!` step helper and a
  non-blocking `:open!` helper returning a step handle (`:await` waits for the
  answer, `:dismiss!` closes the pending question programmatically with
  `:request-resolved :resolved` and resolves the wait as `:reason :dismissed`
  without cancelling the flow). Each `:ask!`/`:open!`
  mints a fresh request id, publishes one `:ui-request` and waits for the
  current step's `:respond` answer map; only the current step's pending id and,
  for an initiator-scoped step, its originating connection can answer it, so
  stale, duplicate or out-of-order answers return `:answered false` and never
  advance the flow. A flow started by a client command defaults to
  `:initiator` delivery (only that connection receives, replays and answers
  each step; detaching or moving the session cancels the flow); a hub-run flow
  defaults to `:session` broadcast (first answer wins, late replay, last
  detach dismisses). `:start!` opts or a step descriptor may name
  `:scope :session` or `:scope :initiator` explicitly, and a secret descriptor
  (top-level or field `:secret? true`) always forces `:initiator`; an
  initiator-scoped step with no attached origin is not published. The client
  keeps only view state and may call read-only hub APIs while a step is open;
  a hub action is computed by the hub flow from validated step answers, never
  assembled and submitted by a client. Step timeout, client disconnect (the
  originating connection's detach cancels its flows; the last detach cancels
  all), session move and entry dispose cancel the flow's signal, resolve its
  pending step with `:cancelled`/`:timeout`/`:detached`, publish
  `:request-resolved` in the step's delivery scope, and remove the flow
  record.
- `bash` starts the session's one interactive `!`/`!!` command on a hub worker
  with the session cwd, `KMET_*` session env and shell settings;
  `:exclude-from-context?` selects `!!`. It answers `{:started true :bash-id ID}`
  or `{:started false :reason :busy}` while another command runs. The run emits
  `:user-bash` for extensions with the session context bound and streams
  `:bash-start` (`:command`, `:exclude-from-context?`, `:pending?`, `:cwd`),
  `:bash-output` (`:chunk`) and, on completion, `:bash-end` (`:command`,
  `:exclude-from-context?`, `:result`) session records. `abort-bash` signals the
  running command and publishes `:bash-cancel`; the command still completes and
  its `:bash-end` carries `:cancelled true` (the response's `:value` reports
  whether this call requested the cancellation). The result is recorded through
  the agent's `add-bash-result!` path: queued while a turn streams to preserve
  tool_use/tool_result ordering and flushed on settle or abort. A session move
  or branch change cancels an active command and waits up to one second for its
  result to be recorded before moving; a late result past the deadline is
  dropped. A client disconnect leaves the hub command running and recording.
- `extension-command?` and `execute-extension-command` are the hub command
  check/executor (the names predate hub builtins): they cover extension commands
  and hub-owned builtins, filtered by the command's `:frontend` field, and run
  with the session's context bound. Front-end-only view commands stay in the
  client that renders them;
- a run's events are stream records carrying `:session` and a monotonic
  `:seq`; every hub session mutation that changes cached state (settings,
  config, scoped models, run options, queue/compaction modes, image blocking,
  HTTP timeouts, active tools, system prompt, session entries) publishes
  `:session-state-changed {:field …}` so attached clients invalidate their
  `get-state`/session caches;
- a session move (a rekey or merge) replaces the stream: `:seq` restarts and
  the server sends `:stream-gap` with `:reset? true` and the new `:session` id
  to every attached client. The initiating client also gets the new id in its
  command response; every other client adopts it from the gap. A
  cursor-tracking client drops its cursor and resyncs from the session log
  (`get-session`), then attaches with `:since 0`. The reference socket client
  updates its `:session` from the gap, and the TUI resyncs its transcript. The
  cursor is renderer-owned: the reference client delivers the gap record and
  leaves tracking to its user. The stream is in memory, so a server restart is
  the same case and the log is authoritative;
- `attach` with `:since` replays the session's stream after that cursor and
  then goes live, hiding initiator-scoped records from every connection but
  their origin. A still-pending approval or dialog whose record the cursor has
  not seen is replayed even when the bounded ring evicted it (session-scoped
  pending questions to every subscriber, initiator-scoped ones only to their
  origin), and a late subscriber receives the current `:ui-state` snapshot
  when stateful extension output is set; a late listener can ask the reference
  client to replay its
  record ring (`{:replay? true}`), and the TUI seam does so when the connection
  advertises `:replay-on-subscribe?`. An attachment change or reset
  `:stream-gap` clears the receive ring, so a later replay listener never sees
  the previous session's records;
- `detach` drops the attachment without touching the run.

The session lifecycle commands are `create-session`, `load-session`,
`resolve-session`, `attach` and `detach`; `rename-session` and
`delete-session` edit a stored session under the connection's session root for
the resume selector (an outside path is refused, and a live or attached
session cannot be deleted); prompts and queues are `prompt`,
`steer`, `follow-up`, `abort`, `continue` and `send`; reads include `get-state`,
`get-live-state`, `get-session`, `get-entries`, `get-tree`, `get-tools`,
`get-resources`, `get-commands` and `get-loaded-resources`, plus
`read-session-header` (a stored
session header under the connection's session root), `render-session-html`
(the export HTML as string data for a client-side upload) and
`resume-command` (the complete hub resume identity plus the shell text
for a client-supplied TTY state)
and `reload` (process/session reload);
`export-session` takes `:format`
(`:html`/`:ednl`) and `:path` and writes the file on the server; settings and
session moves are the same commands the TUI's `kmet.ui.client` sends. The hub
owns session lifecycle events as operations — `session-start` (which also runs
resource discovery), `session-shutdown`, `session-before-tree` and `user-bash` —
so extension handlers run with that session's context even before its agent
exists; the old raw `emit-event`/`emit-session-start` commands are retired.
The `bash` operation also emits the session's `user-bash` event before running.
`list-sessions` takes a `:dir` (the hub session root; another directory is
refused) and optional `:cwd`
(scope the listing to that project's cwd-encoded and legacy directories); a
listing whose wire projection would exceed `max-record-bytes` progressively
drops the largest of `:all-messages-text`, `:first-message` and `:name` until
the response fits. `create-session` takes `:dir`, `:cwd` and
`:create-opts`. `:dir` is the hub session root (naming another directory is
refused): the created file lives in its cwd-encoded subdirectory for `:cwd`,
the same layout the engine and resume hint use. `new-session` takes optional
`:cwd` and `:create-opts`: without `:cwd` it starts in the connection's `:cwd`
(the client folder), and `:create-opts` are persisted on the new session's
header. Every session-file command is confined to the hub root and the
allowed roots below: `load-session` and `switch-session` paths, the
`resolve-session` `:path`/`:base-dir`, `list-sessions` `:dir`,
`import-session` source, `export-session` target, the session-admin
`:base-dir`, and `create-session`/`new-session` `:cwd` are refused outside
their policy instead of touching a server path the connection does not own.

The hub answers the session-time environment and resource reads the front end
used to compute locally: `get-state` carries the session cwd's `:repo-root` and
`:git-branch`; `edit-preview` computes the edit call's diff preview on the hub
(`:path`, `:cwd`, `:edits`, under the allowed roots); `get-models` returns the
hub catalog's available models plus requested scoped ids resolved on the hub;
`get-resources` carries `:stored` raw selection by scope/kind, `:paths` to the
hub settings files and the eval-verb catalog; `get-loaded-resources` carries
`:extensions` too; `get-ui-state` returns the current stateful extension UI
snapshot; `share-session` renders the HTML and runs `gh` on the hub. Client
settings writes use `save-setting` (`:path`, `:value`): only the client-writable
allowlist is accepted (session/agent/display preferences, default provider and
model); hub-owned keys such as `:permissions`, `:allowed-roots`, `:session-dir`
and `:resources` are refused. The hub writes its settings file, updates live
session configs and publishes `:session-state-changed {:field :config}`.
The TUI's `/model` argument completions also read the hub model catalog.

## The world a session brings

The hub owns the session world. An `:auth` record brings the connection's
working directory and explicit run overrides, never a loaded settings map:

| Field | Meaning |
|---|---|
| `:cwd` | the directory the session's agent runs in: relative paths, the shell and the tool layer all resolve there; also the default folder for `new-session` when it names none; also selects the session's project settings/resources |
| `:model`, `:provider`, `:thinking`, `:models`, `:tools`, `:no-context-files`, `:system-prompt`, `:append-system-prompt` | the per-run overrides `--model` and friends set for one run (a socket connection may send these) |
| `:create-opts` | explicit creation overrides; a socket connection may send only the run override keys above — the hub owns `:config`, `:presets` and `:session-dir` (unknown keys are refused; `:session-dir` is refused from every connection, including the in-process one, which may still send `:presets`); the command's own fields win |

```clojure
{:type :auth :token "…"
 :cwd "/home/me/project-a"
 :model "deepseek-v4-flash"}
```

`:config` on the auth record is retired and refused by name: a client sends
run overrides, not its loaded settings. A socket connection also cannot supply
`:config`, `:presets` or `:session-dir` inside `:create-opts`, nor set
`:session-dir` (from any connection), `:permissions` or `:allowed-roots`
through `set-config`; those client-supplied options are refused by policy, so the hub owns composition,
policy and the session root. A relative `:cwd` resolves against the server's
working directory; a relative `create-session`/`new-session` folder resolves
against the connection's `:cwd` on the hub, and a `:cwd` that is not an
existing directory or lies outside the hub's `:allowed-roots` (default: the
home directory, the process cwd and the session root) is refused rather than
turned into an agent whose every tool call resolves against a path nobody
meant. The client's own `create-session` and `new-session` `:cwd` wins over
the auth default only when it too is under the allowed roots. Session-file
commands (`load-session`, `switch-session`, `resolve-session`) stay under
the hub session root; `fork-from` sources, `plan-session-import`/
`import-session` sources and `export-session` targets stay under its allowed
roots. All of those paths resolve relative to the hub, as does a loaded or
switched session's existing recorded cwd (which must also be under the
allowed roots); `--continue`'s `list-sessions` `:cwd` scope is filtered
canonically on the hub. Folder
argument completion asks the hub (`folder-completions`) and only walks its
allowed roots.

The hub derives each session's config from the session cwd:
`defaults < global <agent-dir>/settings.edn < <session-cwd>/.kmet/settings.edn <
environment`, then an explicit `:config` override map from `:create-opts` and
the run override keys. Project paths resolve against `<session-cwd>/.kmet`.
Skills and prompt templates resolve per session from that cwd's settings
entries, `.kmet/skills`/`.kmet/prompts` auto dirs and packages, layered over
the process registry's extension and programmatic registrations; project
context files (`AGENTS.md`/`CLAUDE.md`) walk up from the session cwd plus the
agent dir. The hub loads user-scope skills and prompts once at startup
through `:bundle/minimal`'s `:global-resources` row, and project resources
come from each session's world. Session creation, load and
switches re-derive the world; the system prompt, input expansion,
`get-commands` and `get-resources` read it. Policy is hub-owned too: the hub
settings key `:permissions {:policy :ask-all}` (or `:allow-all`) makes the
driver provision the policy on each agent's child ctx when no composition row
or preset already provides `:permissions`; composition may still mount
`:bundle/gated` or a `:permissions` patch. A client cannot derive or replace
that policy.

Where settings persist: the session header stores explicit creation overrides
(`:create-opts`) only — never the derived config, which is re-derived from the
current settings and cwd on load or switch. Model and thinking changes are
session log entries (`:model-change`, `:thinking-level-change`). Resource
selection writes the hub settings files (the global agent dir and the session
cwd's `.kmet/settings.edn`). Client setting changes use the hub's
`save-setting` command (allowlisted paths): it persists the hub settings file,
updates each live session's config for that path and publishes the config
state change; a client writes no settings file. Other live run settings
(scoped models, run options, compaction/steering modes) live on the session's
agent while it is live; composition edits and presets remain hub composition
and restart-required. Front-end-local files hold keybindings, theme assets and
composition edits, which are unavailable to remote clients.

Two connections of one server can run in two worlds, and no process-wide cell
moved to make that true. Credentials are the exception: `:auth` is the
process's, by the phase-1 single-principal decision.

## Limits

| Flag | Default | Meaning |
|---|---|---|
| `--max-sessions <n>` | 8 | connections served at once; `0` is no cap. A connection past the cap is answered with an error and closed. |
| `--queue-depth <n>` | 256 | records buffered per connection; also bounds unexecuted inbound commands (the reader pauses at the limit). |
| `--idle-timeout <s>` | 1800 | a connection silent this long, with no run or compaction in flight, is released; `0` never reaps. |

The handshake advertises the protocol bounds under `:limits`:

- `:max-line-bytes` (8388608): an inbound line over this bound is discarded
  through its newline and answered with a parse failure; the connection stays
  open. The socket client applies the same bound while reading.
- `:max-record-bytes` (8388608): a projected record over this bound is never
  written; a response becomes a correlated failure response naming the bound,
  any other record is dropped. Client `send!` refuses an oversized command
  locally with a failure response.
- `:max-pending-requests` (128 per session): an approval or UI request past
  the pending bound is refused with the policy's no-approver answer (or the UI
  default) instead of growing the pending map without bound.
- `:max-in-flight-commands`: the connection's `--queue-depth`; the reader
  pauses when that many inbound commands are outstanding, and the serial,
  control and cancellation lanes each drain their own bound queue.

Durations are measured on the monotonic clock
(`kmet.host.concurrent/monotonic-ms`), and a run in flight is never reaped:
only a quiet, idle connection is, and an unreadable session state is treated as
busy rather than reaped. A connection whose `:auth` carried `:interactive? true`
(the TUI sets it) is never idle-reaped: a human may leave it silent for longer
than the timeout. Releasing a connection detaches its client;
the registry's reaper then disposes an idle unattached agent without touching
the session log, releases a persisted session's in-memory log and cache (the
next access reloads it from disk), and drops an idle session that never wrote
a log file (an empty created/`--resume` landing session) since there is nothing
to reattach to.

## A slow client, and the gap

A session's records are offered to the connection's bounded lane and written by
one writer thread, so a client that stops reading costs its own buffer and
never the run. Command handling runs on three lanes per connection: a serial
command worker, a session-control lane (`create-session`, `load-session`,
`resolve-session`, `attach`, `detach`, session moves) and a cancellation and
response lane (`abort`, `abort-branch-summary`, `abort-compaction`, queue
clears, `respond`). A blocking command therefore holds neither another
connection nor the same connection's controls: `:abort-branch-summary` reaches
a running `:branch-summary`, and a disconnect cancels the client's in-flight
branch summary. Closing the connection drops queued commands and releases the
connection when its lanes finish. When the lane is full the **oldest** record
is dropped and counted; the next record is preceded by a gap:

```clojure
{:type :stream-gap :dropped 1180 :session "1a178f32cc6-34fbe4c1"}
```

A gap means "the stream has a hole, and this many records went into it". The
client resyncs with `get-state` (and `get-entries` or `attach` with its last
`:seq` for the transcript). The TUI invalidates its cached state and rebuilds
its transcript from the session log after a dropped-record gap; during a live
run it waits for the settle (or for compaction end when no run is live) before
replaying so the streaming components are not cleared mid-stream. Nothing is lost silently in
the middle of a message: the newest record — the end of one — is what
survives.

## Approvals

The hub's `:approvals` row (`kmet.app.hub/approvals`, mounted by `--profile
server` and by an in-process `:tui` run) replaces the bundle's deny-by-default
approver with the session registry's question route. When an agent's policy
answers `:ask`, the question travels the session's stream:

```clojure
;; the server asks
;; :call carries the hub-rendered one-line call preview when the tool has one
{:type :request :id "req-…" :method :ask :tool-name "bash" :args {...}
 :call "$ echo hi" :session "1a178f32cc6-34fbe4c1"}

;; the client answers with the verdict answer map
{:type :respond :id "req-…" :answer {:decision :allow}}
```

An approval is a hub-run question, so it defaults to `:session` broadcast:
the question is a stamped session-stream record in the replay ring, and a late
client learns about a pending approval. The run blocks until the answer arrives
— that is what a question means — so a client that cannot ask should keep the
default approver. The same `:respond` scoping applies here: a client answers
only a pending question of the session it is attached to. The first answer wins
and publishes a resolution to every attached client; one client detaching while
another is attached leaves the question open, and when the session's last
subscriber detaches the registry answers its outstanding questions with a deny
and publishes `:request-resolved` with `:reason :detached`. Approvals have
no deadline by design: another client may answer at any time while the run
waits, the run's cancel signal denies the question (`:reason :cancelled`), and
the connection's idle reaper never drops a connection with a live run. Only
extension dialogs use the hub's request deadline (below).

Ask-all is a hub/session policy, not a profile: set
`:permissions {:policy :ask-all}` in the hub's settings, and the agent driver
provisions the policy on each agent's child ctx when no composition row or
preset already provides `:permissions`. Composition can still stack
`:bundle/gated` or patch
`{:id :permissions :plugin kmet.app.permissions/permissions :config {:policy :ask-all}}`.
`:tui-ask` is retired (the plain `:tui` profile works with the setting);
`:rpc-ask` remains the RPC stack for `:bundle/gated`. Every client — the
in-process TUI, an attached TUI and a future web client — only renders the
request and answers through `:respond`; the hub rows are the delivery seam.

## Extension dialogs

A run's extension dialog is a `:ui-request` record on its session stream;
the client answers with `:respond`, exactly as the in-process TUI does:

```clojure
{:type :ui-request :id "ui-…" :kind :confirm :source :extension
 :title "Continue?" :default false :timeout-ms 300000
 :session "1a178f32cc6-34fbe4c1" :seq 42}

{:type :respond :id "ui-…" :answer {:value true :cancelled false}}
```

An interaction descriptor carries a kind from `protocol/interaction-kinds`
(`:confirm`, `:select`, `:input`, `:editor`, `:form`, `:wait`), `:source`
(`:hub` or `:extension`), optional `:title`, `:message`, `:items`, `:fields`,
`:actions`, `:default`, `:cancel-value`, `:view`
(`:tree`/`:branch-summary`) and `:timeout`/`:timeout-ms`. It is plain EDN — no
Hiccup, functions, live objects or TUI-only keys — and an unknown kind is
refused. Answers are EDN maps under `:respond`'s `:answer`: `:confirm`
`{:value boolean}` (or `{:confirmed boolean}`), `:select` `{:value chosen}`,
`:input`/`:editor` `{:value string}`, `:form`
`{:values {field value …} :action keyword}`, `:wait` an EDN map, and any kind
may answer `{:cancelled true}`. A malformed or kind-mismatched answer is
refused and leaves the pending request open. The hub stamps `:source :extension`
for an extension request and `:source :hub` for a hub/client-originated one.
Hub-run and extension prompts default to `:session` broadcast; a descriptor may
name `:scope :initiator` explicitly, but an initiator-scoped prompt needs an
originating connection. A descriptor with `:secret? true` (top-level or on any
field) always forces `:initiator` delivery and is never broadcast; an extension
prompt with no originating connection cannot be delivered and takes the ABI
default instead of leaking to subscribers.

UI records are projected to EDN too: `:type`, `:id` and the live `:signal`
control object belong to the registry, not the client, so they are replaced
or dropped before the record enters the stream. Every UI record — a dialog or an
output call (`:notify`, `:set-status`, `:set-widget`, `:set-title`,
`:chat-info`, `:set-editor-text`, `:paste-to-editor`) — enters the replay ring
like any other stream record.

A session-scoped pending dialog is replayed to a late subscriber whose cursor
has not seen it, even when the ring evicted it; an initiator-scoped pending
dialog is replayed only to its originating connection, and other subscribers
never see its request or resolution. When an `:answer` map, a timeout (`:cause
:timeout` on `:respond`) or a cancellation (`:answer {:cancelled true}`) settles
a pending question, the registry publishes the resolution in the question's
delivery scope (every subscriber for `:session`, only the originating connection
for `:initiator`):

```clojure
{:type :request-resolved :id "ui-…" :reason :answered
 :session "1a178f32cc6-34fbe4c1" :seq 43}
```

`:reason` is `:answered`, `:cancelled` (an explicit cancel, a cancelled run,
or the requesting client of a client-originated dialog detaching or changing
session while other subscribers remain), `:timeout`, `:detached` (the last
subscriber left or the session moved) or `:resolved` (a hub flow
programmatically dismissed its own step, e.g. an OAuth wait finishing); the
record also enters the replay ring, so replay shows the question closed.
Stateful output is tracked per session (keyed statuses and widgets, last
write wins; nil clears a key) and a late
subscriber receives one snapshot after the replayed records:

```clojure
{:type :ui-state :session "1a178f32cc6-34fbe4c1"
 :statuses {"build" "ok"}
 :widgets {"cost" {:lines ["$0.02"] :placement :below-editor}}
 :title "kmet"}
```

A client that receives a dropped-record `:stream-gap` pulls `get-ui-state` and
re-applies the current snapshot so stateful output lost in the hole converges;
a reset `:stream-gap` (a session move) clears local output state and the new
stream carries its own snapshot.

A client applies output records (`:notify`, `:set-status`, `:set-widget`,
`:set-title`, `:chat-info`, `:set-editor-text`, `:paste-to-editor`) to its
local surface, applies `:ui-state` as a replacement snapshot, and dismisses an
open dialog on `:request-resolved` (another client's answer, timeout,
cancellation or detach). Dialog mounting, output application and dismissal are
non-blocking on the client listener, so a second client's answer or a gap can
be processed while a dialog is open.

The server waits for the answer with a deadline (five minutes by default,
configurable as the `:hub-ui` row's `:request-timeout-ms`). A timeout or a
cancelled run takes the ABI's default for the dialog kind, so a run is never
parked forever. The hub publishes the `:hub-ui` provider's port on each
session's front-end surface (`kmet.app.front-end`), carried by the session
handle and bound in `*agent-context*`; an extension dialog request or output
call made from a run, a hub command handler or an event hook becomes a
`:ui-request` record on that session's stream. An extension fiber with no
bound session reads the headless defaults rather than another session's port.
An in-process `:tui` run mounts the same `:hub-ui` row; its client consumes the
records and answers with `:respond`, the same path an attached client uses.

## Remote clients are a subset

The socket carries the protocol records, but not every local-only surface:

- `:request!` uses the protocol's client-originated `:dialog` command: the
  requester's attached session publishes a plain-EDN interaction descriptor
  (`:kind`, `:source`, items/fields/actions/default/timeout/scope) as a pending
  `:ui-request` and waits for its `:respond` answer map. It defaults to
  `:initiator` delivery (only the requesting connection receives, replays and
  answers it; an explicit `:scope :session` broadcasts like an extension
  dialog), and replay, timeout and dismissal follow the same delivery rules.
  Unknown kinds and malformed answers are refused. A transport failure answers
  `no-listener`; there is no local dialog fallback.
- The in-process extension host is local-only by design — it carries services
  and functions, not EDN. An attached client's composition mounts no
  `:extensions` row and no `:ext/…` rows; its front-end extension hooks and
  renderers degrade to the empty defaults, while session-affecting extensions
  live on the hub and remote extension commands, hooks and hub-owned session
  events (`session-start`, `session-shutdown`, `user-bash`,
  `session-before-tree`) run with the hub session's context bound and return
  data records.
- Direct extension widget mounting is local-only; extension UI travels as
  `:ui-request` stream records a client renders generically. A client
  publishes one with the `:ui` command and its `:record` payload. Stateful
  output (`:set-status`, `:set-widget`, `:set-title`) is replayed to a late
  subscriber as a `:ui-state` snapshot; `get-ui-state` returns the current
  snapshot so a client that saw a dropped-record `:stream-gap` resyncs its
  statuses, widgets and title.
- Renderer code does not cross the protocol. Extension-contributed
  message/entry/tool renderers, markdown transformers and `ui-custom`
  factories stay in the extension host and are unavailable to remote/web
  clients; clients render built-in/default renderers from the EDN session
  entry, tool-call/result and dialog shapes (`extension.md` § Renderers and
  custom UI data). A web client needs no TUI or Clojure extension host: the
  protocol carries descriptions, not renderer functions or Hiccup.
- Hub-owned environment, resource and model reads cross the protocol.
  `get-state` answers the session cwd's `:repo-root` (the nearest README.md
  directory) and `:git-branch` (read from the hub worktree's HEAD; no client
  git process); `edit-preview` computes the edit call's diff preview on the
  hub (a path outside the connection's allowed roots is refused);
  `share-session` renders the session HTML and runs `gh` in the hub process
  for `/share`. `get-models` returns the hub's available model catalog and
  resolves requested scoped ids against the hub catalog; the footer and
  extension context read the hub's `:model-record`, and `/model` and
  `/scoped-models` read and write through it. `save-setting` persists the hub
  settings file (the allowlist covers session/agent/display preferences;
  hub-owned keys such as `:permissions`, `:allowed-roots` and `:session-dir`
  are refused), updates the live session config and broadcasts
  `:session-state-changed {:field :config}`; a client writes no `settings.edn`.
  `get-resources` carries the stored selection, the hub settings paths and the
  eval-verb catalog, so `/config` reads and writes hub state; the loaded-
  resources panel gets the hub session world's context files, skills, prompts
  and loaded extensions; `get-system-prompt-options` resolves the custom/
  append prompt, session cwd and context files on the hub. Hub state is
  authoritative: the client holds no local model catalog, command-registry or
  environment fallback.
- Front-end-only surfaces remain local: CLI flags (`--ext-*` process argv),
  extension-contributed themes/keybindings/shortcuts, renderer functions, the
  local front-end extension capability map installed by `set-local-ui!`
  (widgets, `ui-custom` components, custom editor/header/footer and
  shortcuts), and composition edits (`kmet plugins`, patch files,
  restart-required). That capability map is an in-process extension-host
  surface: an attached or web client receives only the EDN `:ui-request`
  descriptors and renders built-in defaults, so custom interactive extension
  widgets are a documented web parity gap rather than protocol data.
  Credentials are process-wide hub state, but `/login` and
  `/logout` are hub-owned one-shot interaction flows available over the same
  command executor to in-process and attached interactive clients: provider/
  method selection, secret API-key input, OAuth URL/device-code `:wait` steps
  and account aliases in the hub `models.edn`. Any credential or alias
  mutation reloads the hub model config and publishes
  `:session-state-changed {:field :models}` to every session; clients
  invalidate their cached model catalog and refresh the footer provider count.
  Account aliases declared on the hub appear in the hub model catalog.
  Interactive bash `!`/`!!` is hub-owned for every transport: the `bash`
  command runs with the session cwd/env/shell, streams
  `:bash-start`/`:bash-output`/`:bash-end` records, `abort-bash` cancels it and
  the result is recorded in the session log; agent tool calls also run on the
  hub. The hub command catalog (`get-commands`) carries extension commands,
  portable hub builtins and the session-affecting interactive builtins
  (`/new`, `/resume`, `/fork`, `/clone`, `/tree`, `/import`, `/share`,
  `/session`, `/settings`, `/model`, `/thinking`, `/scoped-models`, `/tools`,
  `/config`, `/followup`, `/reload`), filtered by `:frontend`. Those
  interactive commands run on the hub over one-shot interaction flows, so
  in-process and attached clients share the same actions; pure view/config
  commands (`/help`, `/hotkeys`, `/quit`, `/copy`, `/theme`) stay in the
  client that renders them. Remote slash-command input checks and executes
  hub commands through the server's command check/executor, merging the hub
  catalog with local view commands for `/help` and autocomplete (including
  hub-backed `/new` folder, `/model` catalog and `/thinking` level argument
  completions). Session-affecting extensions, commands and hooks run on the
  hub with the session context bound.
- Session-file and path preflights run on the hub. `read-session-header`
  returns the stored header plus the hub's `:missing-cwd` answer (a recorded
  cwd the hub no longer has); `plan-session-import` resolves and validates the
  source and destination on the hub and returns the plan with `:missing-cwd`;
  `fork-from` copies a stored session into the current runtime cwd and
  switches on the hub (a `:session-before-switch` veto removes the copy);
  `/new <folder>` resolves a relative folder against the connection's cwd and
  is validated on the hub; `folder-completions` lists hub directories under
  the allowed roots. `list-sessions` scopes and canonically filters `:cwd` on
  the hub; the resume selector sends its scope and does not create a local
  session directory for an attached client. A session view carries the hub's
  `:persisted?` flag for the fork/selector checks, and missing-cwd prompts
  read the hub's answer instead of probing the client filesystem.
- Exports and session reads cross the protocol: `/export`/`export-session`
  writes on the hub; `render-session-html` returns the HTML string for a
  client-side upload; transcript and session-tree reads use `get-session`
  entries (and `get-tree` for a summary tree); `resume-command` returns the
  hub's complete resume identity (`:session-id`, `:session-file`,
  `:session-dir`, `:argv`, `:cwd`) and, for a TTY client, the formatted shell
  text. The OSC 7577 program-resume reporter runs in both the in-process and
  attached TUI: the hub supplies the complete resume identity/argv/cwd/
  session-dir, the client appends its startup restriction flags when the
  session shares its cwd, and the terminal token gates reporting."
- `/reload` is a hub command (settings, extensions, `models.edn`/provider
  catalogs, global resources and each session's world/prompt;
  `:session-start :reload` published to every attached client). Composition
  edits (`kmet plugins`, patch files) remain restart-required; a provider
  removal left `:pending` answers `:restart-required true` with the pending
  rows. Clients re-apply their local keybindings, theme paths and display
  settings when the published `:session-start :reload` record arrives.

`kmet.app.client.socket/connect!` is the reference client for this subset.
The receive side (`kmet.app.client.stream`) is shared with the in-process
client, so both transports keep the same connection shape and advertise
`:replay-on-subscribe?`.

The single built-in `tui` profile selects `kmet.app.client.socket/plugin` as
`:client-socket` when a server target is given (config `:host`/`:port` or
`:socket`, plus `:token`, `:auth`, optional `:session-id`/`:since`); with no
target it mounts the in-process `:client` instead. A composition can also
replace its `:client` row with that plugin.

## Lifecycle

Closing a connection detaches its client; it does not dispose the session.
The session and its live agent stay alive until the registry reaps an idle
unattached agent. A reaped persisted session is released from memory and
reloaded on the next access. The session log is EDN on disk, so a client that
wants a session to outlive its socket keeps the session id and reattaches
later. An unexpected socket end delivers one `{:type :transport-closed :error
"the connection to the server closed"}` record to the client's listeners before
the lane closes (the TUI shows it in the transcript and names restart as the
reattach path), and pending commands fail with `:kmet.app/socket-closed`.
There is no transparent reconnect: a new connection attaches with `attach` and
its `:since` cursor (the socket client service accepts `:session-id` and
`:since` at connect time) or resumes from the session log; a reset gap is
handled as above.

The server serves until its stdin closes — how a parent process stops one —
then releases the connections it still holds and exits 0.
`--profile server --dump-state` mounts the composition's rows with the mode row
inert: a diagnostic boot opens no socket and still proves the rows compose.
