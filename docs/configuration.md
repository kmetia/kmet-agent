# Configuration

Provider and credential details are covered in [Providers and
authentication](providers.md).

## Settings

Settings are loaded from:

1. `~/.kmet/agent/settings.edn` — user-wide settings
2. `.kmet/settings.edn` — project-local overrides
3. Environment variables: `KMET_PROVIDER`, `KMET_MODEL`,
   `KMET_CACHE_RETENTION` (see [Prompt caching](#prompt-caching))

With the default paths, global settings live in
`~/.kmet/agent/settings.edn`, credentials entered with `/login` live in
`~/.kmet/agent/auth.edn`, and session transcripts live in `~/.kmet/sessions/`
unless `:session-dir` changes that location. An attached TUI client writes
settings through the hub's `save-setting` command, so the hub's settings file
is the one that changes; the client's own files hold front-end-local state
(keybindings, theme assets, composition edits). Project settings and resources
can live under `.kmet/`; the global agent directory can be relocated with
`--agent-dir <dir>` or `KMET_CODING_AGENT_DIR`, in that precedence order.

Example `~/.kmet/agent/settings.edn`:

```clojure
{:provider :opencode-go
 :model "deepseek-v4.1-flash"
 :theme "dark"
 :thinking :off
 :thinking-mode :visible        ; thinking blocks: :visible (default), :stream-last (the label above the live
                                ; block's tail while the model thinks, the label alone once it ends), :hidden
 :session-dir "~/.kmet/sessions"
 :http-idle-timeout-ms 120000   ; LLM stream idle timeout in ms; 0 disables idle timeout
 :http-transport :platform      ; :platform (default) = babashka.http-client on both hosts,
                                ; curl for SOCKS/https-scheme proxies; :curl = everything through curl
 :http-total-timeout-ms 0       ; whole-request deadline in ms; 0 disables, nil follows idle
 :steering-mode :all
 :follow-up-mode :one-at-a-time
 :shell-command-prefix nil      ; command prepended to every bash command, e.g. "shopt -s expand_aliases"; cmd.exe joins it with &; nil = none
 :shell-path nil                ; custom shell binary for bash execution (e.g. Cygwin/Git Bash on Windows); a leading ~ expands
 :system-prompt "You are a helpful assistant."   ; replaces the default system prompt
 :append-system-prompt "Follow the project conventions." ; appended after it}
```

Both shell settings are settings the **agent** carries rather than process-wide
switches: each agent's shell comes from the config it was created with, so two
agents in one process (a server's connections) can run two shells, and a
`/reload` re-seats the value for the next run.

A copyable starting point with the current keys is available in
[`examples/settings.edn`](examples/settings.edn); see the
[examples guide](examples/README.md#settings) for installation and notes.

## Composition vs settings

`settings.edn` holds **values** — provider, model, theme, tool selection and
the other per-run knobs. What a run **mounts** (services, modes, extensions,
and the plugin rows a profile stacks) is composition data: the built-in table
plus a global `~/.kmet/agent/patch.edn` and a project `.kmet/patch.edn`. See
[Profiles and composition](profiles.md) for the layer order and the patch
shape.

Extensions are plugins: an extension loads only when a composition row names
it (`:ext/<id>`). Settings still install and discover extensions (top-level
`:extensions` paths, `:packages`, auto dirs) and the retired
`:bundled-extensions` key no longer decides what loads; compose the extension
in a layer or toggle it in `kmet plugins`. Skills, prompts and themes remain
settings-backed resources. Built-in tool rows (`:tool/<name>`) compose the
same way, and `kmet plugins` removes or restores them; their live selection
is `:resources` at runtime. The retired `:default-tools`/`:enabled-tools`
keys below are ignored (`/config` edits the live `:resources` selection).

## Protocol trust boundary

A socket server connection (`--profile server`, or a TUI attaching with
`--port`/`--socket`) is untrusted input even though phase 1 has one token and
one principal. The hub owns what a connection cannot set:

- **Session root.** `:session-dir` (from the hub's settings/launch flags) is
  the root session files are loaded from, listed under and stored in. A
  connection cannot send `:session-dir` in its auth record or creation
  options, cannot redirect `:dir`/`:base-dir`, and `load-session`,
  `switch-session`, `resolve-session`, `list-sessions` and the session-admin
  commands are refused when they name a path outside it; `fork-from` sources,
  `plan-session-import`/`import-session` sources, `export-session` targets and
  `folder-completions` are bounded by the allowed roots below.
- **Allowed roots.** `:allowed-roots ["/srv/projects" "~/work"]` is the
  hub-owned allowlist for a session cwd and for `import-session`/
  `export-session` paths. When the key is absent or empty the defaults are
  the user's home directory and the process cwd, plus the session root.
  Paths are canonicalized before comparison, so a symlinked parent cannot
  escape the allowlist. Set the key in the hub's global settings (not a
  project settings file) to name the project directories a server serves.
- **Policy and composition.** A connection cannot supply `:config` or
  `:presets` in its auth record or any command's `:create-opts`, nor set
  `:session-dir`, `:permissions` or `:allowed-roots` through `set-config`.
  It may send the explicit run overrides (`:model`, `:provider`, `:thinking`,
  `:models`, `:tools`, `:no-context-files`, `:system-prompt`,
  `:append-system-prompt`) and a `:cwd` under the allowed roots.

The in-process client is the same process and remains trusted. The policy is
checked by the hub client for both transports, so the in-process TUI keeps its
existing session-root and config behaviour.

Ask-all is a hub/session policy rather than a profile: put
`:permissions {:policy :ask-all}` (or `:allow-all`) in settings, and the
hub provisions the policy on each agent's child ctx when no composition row or
preset already provides `:permissions`. The hub's `:approvals` seam routes
the question to the session's subscribers; local, attached TUI and web
clients only render the request and answer through `:respond` (first answer
wins). `:bundle/gated` remains the reusable composition bundle for a patch
layer, and `:rpc-ask` remains its RPC stack.

Unix-domain sockets are created owner-only (`rw-------`) after binding; the
protocol token is still required for every connection.

## Provider catalogs

`kmet` reads its provider catalog from the `ai` project's
`src/kmet/ai/model_data/*.edn`
(41 providers: opencode-go, deepseek, anthropic, google, groq, cerebras,
openrouter, nvidia, moonshotai, qwen-token-plan, minimax, fireworks,
vercel-ai-gateway, open-design, zai, together, baseten, kimi-coding,
cloudflare, mistral, google-vertex, amazon-bedrock, ...; generated from
models.dev + live catalogs — `bb generate-models` in the sibling `../ai`
checkout, which the `bb generate-models` task here delegates to).
A user-level cache can be refreshed without touching the repo:
`kmet --generate-models` runs the same generators
into `~/.kmet/agent/models-cache/` for the provider catalogs (one
`<provider>.edn` per provider + `manifest.edn`, same layout as the
built-ins) and `~/.kmet/agent/image-models-cache/` for the image catalog,
and each cache replaces the corresponding built-in data whenever it is
strictly newer — so an upgrade shipping newer bundled data wins over a
stale cache until the next refresh. Reruns with no upstream changes rewrite
nothing. Generation never fails the run: fetch failures and missing or invalid
models are reported as warnings, every provider that can be generated is
written, and a skipped provider keeps its existing or bundled catalog. The
image-model catalog lives in
`src/kmet/ai/image_model_data/image-models.edn` in that project.
Models, base URLs and defaults are registry data; custom providers, API keys
and model overrides go in `~/.kmet/agent/models.edn`. OpenAI-completions
wire compatibility (thinking format, max-tokens field, reasoning
round-trip) auto-detects from the provider id and base URL; explicit
`:compat` entries in models.edn override the detected defaults.

### Custom providers and models

Declare a custom provider under `:providers` in `models.edn`, with its models
in that provider's `:models` vector (there is no top-level `:models` map):

```clojure
;; ~/.kmet/agent/models.edn
{:providers {:myllm {:base-url "https://api.example.com/v1"
                     :api :openai-completions
                     :api-key "$MYLLM_API_KEY"
                     :models [{:id "my-model"
                               :name "My Model"
                               :input [:text]
                               :context-window 128000
                               :max-tokens 16384}]}}}
```

`:api` names the wire protocol (for example `:openai-completions` or
`:anthropic-messages`). The credential can be supplied by `:api-key` (a
literal, `"$ENV_VAR"`, or `"!command"`), by `auth.edn` under the same
provider id (`{:myllm {:key "..."}}`), or by the provider's environment
variable. Unknown top-level keys, including a misplaced `:models` map, are
reported as warnings. See [Providers and authentication](providers.md) for
the stored credential shapes.

### Accounts

`models.edn` can declare account aliases under `:accounts` so a provider is
usable with more than one credential:

```clojure
{:accounts {:github-copilot#work {}          ; base inferred from base#label
            :deepseek#work       {:name "DeepSeek (work)"
                                  :api-key "$DEEPSEEK_WORK_API_KEY"}
            :copilot-enterprise  {:provider :github-copilot}}}
```

An entry mirrors the provider named by `:provider`, or by the part before
`#` in the alias id. Alias ids are plain ASCII provider ids — letters, digits,
`-`, `_` and `.`, with `#` before the label — and never namespaced or
containing `/`, which separates the provider and model in model references.
`:name` overrides the display name (default:
`Base name (label)`), and `:api-key` is the same raw config value a provider
entry accepts (`"literal"`, `"$ENV_VAR"`, or `"!command"`). Credentials
entered with `/login` are stored per alias in `auth.edn`. `/login base#label`
adds a missing account declaration to the global `models.edn`.

The alias inherits the base provider's models, base URL and non-auth headers,
but no credential: base env vars, a base `:api-key`, and credential-carrying
headers (`Authorization`, `*-api-key`, `*-token`, …) stay with the base
account. Ambient auth (`google-vertex` ADC, `amazon-bedrock`'s AWS credential
chain) does not carry over either, so an alias of those needs its own
`:api-key`. A bare model id becomes ambiguous once the base and an alias are
both authenticated; see the
[providers guide](providers.md#multiple-accounts).

## System prompts

The system prompt (pi-compatible) is built from: the default (or `:system-prompt`)
base, `<tools>` with one-line snippets, `<rules>` (the active tools' guidelines,
`:prompt-guidelines`, and the always-on rules), `:append-system-prompt` as
`<addendum>`, the project context (`AGENTS.md`/`CLAUDE.md` from
`~/.kmet/agent` and the cwd's ancestors) as `<project_context>`, the
`<skills>` block, and `<cwd>`. Pi's `<docs>` section is omitted; kmet appends a
`Current date` line after `<cwd>`. Skills are listed when a reader is active —
`read`, `bash`, or `eval` (through its `(read ...)` verb) — and
`disable-model-invocation` skills are excluded.
Pass `-nc`/`--no-context-files` to skip project-context discovery for one run.

Like pi, prompt files are discovered when the config keys are unset:

- `.kmet/SYSTEM.md` or `~/.kmet/agent/SYSTEM.md` — replaces the system prompt
- `.kmet/APPEND_SYSTEM.md` or `~/.kmet/agent/APPEND_SYSTEM.md` — appended to it

Config values win over files; a config value naming an existing file is read as
content. CLI flags `--system-prompt <txt>` and `--append-system-prompt <txt>`
(repeatable) override everything.

## Resource selection

Tools, skills, prompt templates and eval verbs share one persisted selection
under `:resources`; a resource is identified by its type and exact name.
Settings keep one list per type:

```edn
;; ~/.kmet/agent/settings.edn
{:resources {:tools  ["-bash"]
             :skills ["-clojure-edit"]
             :verbs  ["-core/read"]}}

;; .kmet/settings.edn
{:resources {:verbs ["+core/read"]}}
```

The global list selects or modifies the defaults; the project list is a delta
over the effective global selection:

- A missing global type list inherits the defaults; an empty list selects
  nothing.
- A modifier-only global list starts from defaults and applies `+name` and
  `-name` in order.
- A global list with plain names is absolute: only the named resources are
  selected, then modifiers apply. A mixed list uses its plain names as that
  base, then applies the modifiers.
- A plain global `:tools` list is absolute over every available tool, so it
  also excludes extension tools that are not named.
- A project type list accepts only `+name` and `-name`; a missing or empty
  list inherits the global selection. `+name` enables and `-name` disables
  that resource in the project, a resource with no entry inherits, and the
  last entry wins.
- A plain name in a project list is invalid: the whole list for that type is
  ignored with one warning, and the project inherits global.
- Project scope is the `.kmet/settings.edn` of the session's cwd: the launch
  directory for a fresh session, or a resumed/imported session's recorded cwd
  (and a `/new <folder>` target). The hub derives each session's settings and
  resources from that cwd.

Merge order, per type:

```
defaults -> global selection -> project delta -> /tools session override
```

The `/tools` override applies to tools only.

Eval-only mode is a stronger tool-only switch: `:eval-only true` in
`settings.edn` (default `false`) enables the `eval` tool and no other tool,
whatever the persisted `:resources :tools` list, the tool rows or the
extension tools say. Turning it off restores the persisted selection.
`:resources :verbs`, skills and prompts are outside the tool layer and keep
their own selection. If the `:tool/eval` row is not mounted, the mode enables
no tool.

Defaults: skills, prompt templates and verbs are on. A built-in tool is on
unless its row carries `:default-enabled? false` (`codemode` and `eval`);
extension tools are on. A modifier-only or unset selection never turns
`codemode` or `eval` on; a plain name or `+name` does.

Availability is separate from selection. A resource is available when a
provider mounted and active in the current project run registers it (a tool
row, an extension, a package or a discovery path). An eval verb is available
when the sandbox contributes it: every built-in `core`, `clj` and `eval` verb,
and every value a mounted eval source returns for the current cwd. A consumer uses it only
when it is both available and selected. `/config` lists available rows, plus a
dimmed `Stored, unavailable` group for the stored entries no mounted provider
offers (a removed tool row, an uninstalled extension, a package-filtered
resource, a `:sandbox` source). Such a row is inert, but Space forgets its
entry from the scope being edited: a forgotten global entry that empties the
list clears the type key (defaults apply again), while a forgotten project
entry falls back to inheriting global. A stored entry that is not forgotten
applies again when the provider returns. A built-in tool whose composition row
was removed is unavailable until the row is restored with `kmet plugins`. A
package filter shapes availability too: a resource it excludes has no
available row and cannot be selected. `:sandbox` tool sources are not
selectable: their tools stay callable from scripts, including MCP tools.

The three surfaces are:

- `kmet plugins` — static composition editor for `:ext/<id>` and
  `:tool/<name>` rows in the global and project patch layers. It never writes
  `:resources`, never loads extension code, and its changes apply on the next
  start.
- `/config` — live selector for the persisted `:resources` selection over the
  providers available in the current run. Rows are grouped by provider and
  labelled `type/name` (a `:deferred` tool source's tools sit under the
  extension that registered the source). A verb row uses the call surface
  under its extension group — `verb/mcp/call` under `ext/mcp-adapter`,
  `verb/clj/edit-form` under `ext/clojure` for the `:clj` eval source, and
  `verb/read` under `Built-in verbs` — while settings store the canonical key
  (`ext.mcp/call`, `clj/edit-form`, `core/read`) so
  two sources cannot collide. Provider groups start collapsed; each heading
  shows the group's total, enabled and project-override counts, Space/Enter
  expands or collapses it, and a non-blank search expands matching groups.
  It starts in project scope, and Tab switches
  between project and global. Project rows cycle
  inherit/enabled/disabled and name the inherited global state
  (`inherited global (enabled)` or `(disabled)`); global rows toggle
  enabled/disabled. Stored entries whose provider is unavailable this
  run appear dimmed in `Stored, unavailable`; Space forgets them from the
  current scope. A tool write clears the `/tools` session override and
  refreshes the live tool set; a skill write rebuilds the prompt;
  prompt-template lookup reads the selection live; a verb write advances the
  eval sandbox's selection generation, so the next eval call rebuilds its
  environment and the new surface applies. An unchanged write is a no-op, and
  a write does not remount providers or re-run discovery.
- `/tools` — session-only absolute tool set. It never writes settings and
  disappears with the session. `/reload` does not clear the override; a
  `/config` tool write or a session switch does.

The selection applies at startup, on `/reload`, and on a session switch
(`/resume`, `/import`), where the runtime is recreated from settings and the
outgoing session's `/tools` override does not carry over. A tool that is not
active is not executable: a call the model makes for it settles as
`Tool <name> not found`.

`--tools <list>` is the command line's session override (pi's flag of the same
name): a comma-separated list of exact tool names. A plain list is an absolute
allowlist (`--tools read,edit,bash`); a list of only `+name`/`-name` entries
changes the effective persisted selection (`--tools -bash,+eval` keeps the
other selected tools, removes `bash`, and turns on the opt-in `eval`). Mixing
plain names with modifiers is a usage error, as in pi. The override is applied
like `/tools`: it is not written to settings, it survives `/reload`, and a
session switch or a `/config` tool write clears it. `--exclude-tools`,
`--no-tools` and `--no-builtin-tools` have no kmet flag yet.

A disabled skill is left out of the prompt's `<available_skills>` block and
`/skill:name` does not expand it; a disabled prompt template is neither
offered in autocomplete nor expanded. A skill marked
`disable-model-invocation` still expands through `/skill:name` even though the
prompt never lists it.

## Tools

> **Migration note:** `:default-tools` and `:enabled-tools` are retired and
> ignored; selection lives in `:resources` (see [Resource
> selection](#resource-selection)). `kmet plugins` edits composition rows,
> `/config` edits the persistent selection, and `/tools` is the session-only
> tool selector. The retired shapes are recorded under [Retired selection
> shapes](#retired-selection-shapes) for migration reference.

The built-in tools are `read`, `write`, `edit`, `bash`, `tool_search`,
`codemode` and `eval`. All but the last two start enabled; `codemode` and
`eval` are mounted but opt-in (see below).
Each is a composition row — `:tool/read`, `:tool/bash`, … in the built-in
bundle — so a profile or a patch layer can take one out of the run entirely
(`{:id :tool/bash :remove true}`: the tool is not in the model's schema and not
in the `codemode` surface). The retired `:default-tools` key was the selection
on top of that; the runtime now applies the `:resources` selection instead.

A tool row's `:config` changes what the model **reads**, never what the tool
does. Four keys are accepted — `:label`, `:description`, `:prompt-snippet` and
`:prompt-guidelines` — and merge over the tool's own text, so a deployment can
restate a tool for its context without replacing it:

```clojure
{:id :tool/bash
 :config {:description "Run a shell command on this host's bash 5."}}
```

The tool's behavior stays the plugin's: its `:name` (the row id and the model's
spelling of the tool), its parameters and its execution are not configurable. An
unknown key or a wrongly shaped value fails the mount by name rather than
leaving the default in place as if the override had applied.

### Retired selection shapes

The `:default-tools` and `:enabled-tools` keys are ignored. For migration
reference, they used to resolve as follows.

```clojure
:default-tools ["read" "bash"]   ; plain names: only these built-ins
:default-tools ["-bash"]         ; +name/-name modify the built-in set
:default-tools ["read" "+bash"]  ; mixed: plain names form the selection first
```

Plain names replaced the built-in selection; `+name` added a tool and `-name`
removed one, applied in list order. A mixed list used its plain names as the
selection and then applied the modifiers. An empty list disabled every
default-on built-in tool (extension tools stayed available). An unset
`:default-tools` selected `default-tool-names` — every built-in row without
`:default-enabled? false` — so `codemode` and `eval` stayed off. Those two rows
carry that marker: they are mounted, and the retired settings selection could
enable them, while `/config` enables them persistently and `/tools` enables
them for the current session only.

`:enabled-tools` was the absolute selection over **every live tool**, built-in
and extension alike, and it won over `:default-tools`:

```clojure
:enabled-tools ["read" "grep"]       ; only these live tools
:enabled-tools ["-bash" "+my_tool"]  ; the live set, minus bash, plus my_tool
```

A plain list was absolute: a tool that mounted later was not added. A
modifier-only list was re-resolved against the live table, so a tool that
mounted later defaulted on (an extension or MCP catalog that connects after
startup was not silently dropped). An empty list selected no model-facing tools
(a `:sandbox` source's tools stay callable from `codemode`). Project settings
layered over user settings for both keys: a `.kmet/settings.edn` list of only
`+name`/`-name` entries modified the user's list, while a list containing a
plain name replaced it.

An extension tool source may be *deferred*: its tools are callable from
`codemode` but not declared to the model until the built-in `tool_search`
loads one. `tool_search` itself is declared only while the selection can
promote something — a deferred tool or a contributed sandbox tool — so a setup
with no such source pays no schema for it. It is a selection row like any
other: naming it out of the `:resources` `:tools` selection (or removing its
row with `{:id :tool/tool_search :remove true}`) leaves every deferred source
callable from scripts but no longer discoverable by the model. Nothing else
can promote one, so the run warns about the orphaned sources at startup.

The leading system prompt's Available-tools list is not rebuilt when a tool is
promoted; it is rebuilt when the selection changes (`/config`, `/tools`), on `/reload` and
on a session switch. A promoted tool therefore appears in the conversation's
appended source listing and in the request's tool declarations, but not in that
list until one of those happens.

The declared set is recorded in the session (`:tool-change` entries carrying
the declarations by value), so a resumed or forked session sends what it was
sent rather than re-deriving the list from the current registry. Each entry
projects to a wire-only marker at its recorded position. On Anthropic models
that accept mid-conversation tool changes, on Responses models with
`additional_tools`/tool search, and on Kimi completions, the tool array is
declared once at the front of the cached prefix and a later change rides where
it was recorded (`tool_addition`/`tool_removal`, `additional_tools`, or a
tool-bearing system message), so the array itself is never re-sent and the
message list stays a growing prefix. Every other wire drops the markers and
re-sends the current array; that is a fallback, not a regression.

## Eval verbs

`/config` also lists the callable names of the eval sandbox. A built-in verb is
shown under `Built-in verbs` with the name the eval tool uses (`verb/read`,
`verb/save`, `verb/help`); a source verb is shown under the extension that
registered the source, labelled with the eval call surface (`verb/mcp/call`
under `ext/mcp-adapter` for the `:mcp` eval source, and
`verb/clj/edit-form` under `ext/clojure` for the `:clj` source). A
subnamespace keeps its dotted path (`ext.license.internal/add!` shows as
`verb/license.internal/add!`). Settings store the canonical source key
(`core/read`, `clj/edit-form`, `eval/help`, `ext.mcp/call`), so two sources
that contribute the same simple name remain distinct.

Only the built-in verbs and the verbs a registered eval source contributes are
selectable. Saved definitions — the eval library's global, cwd and session-only
entries — are not: they belong to the user's library and are managed with
`save`, `forget` and `move`. `/eval` command words (`list`, `help`,
`sources`, …) and the `tools` namespace are a different vocabulary and are not
part of this selection. A persisted `:resources :verbs` entry naming a removed
verb becomes unavailable and is reported by the existing unavailable-entry
path. The model-facing surface is `(help)` for the index, `(help 'name)` for
one contract, `(help "query")` for a ranked search, `(help :source-id)` for a
mounted source catalog, and `(help :surface)` for the host surface; a
keyword that names no source falls back to the ranked search.

A source resolves per cwd and may fail or contribute nothing; its verbs then
fall under `Stored, unavailable` until the source returns. A disabled built-in
or source verb stays bound in the SCI namespace as an error stub, so existing
preludes and stored definitions still compile; `(help)` and its source
catalog omit it, `(help 'name)` reports that it is disabled, and a call fails
with a directed error. Disabling `core/read`, for example, does not remove the
unqualified `read` refer from the call surface — both spellings hit the same
stub.

## HTTP and reload

`:http-idle-timeout-ms` (default 120000, pi: `httpIdleTimeoutMs`) is the LLM
stream idle deadline: a stream that receives no bytes for this long errors
retryably (undici bodyTimeout semantics). It also bounds the wait for the
response itself (pi: undici headersTimeout = `httpIdleTimeoutMs`), so a
provider that accepts the request but never starts responding fails after the
idle deadline instead of hanging the turn. `0` disables both.

`:http-total-timeout-ms` is the whole-request deadline. The default `0`
disables it; `nil` tracks the idle timeout, and a positive value sets an
independent deadline. Disabling the total deadline does not disable the
per-byte idle timeout or the response-start deadline.

`/reload` is a hub command: it re-reads settings, reloads extensions,
`models.edn`/provider catalogs, global skills/prompts and resources, re-derives
every session's world and prompt, and publishes `:session-start :reload` to
attached clients. It refuses while the requesting session is streaming.
Composition edits (`kmet plugins`, patch files) remain restart-required; a reload
that leaves a required row `:pending` after a provider is removed reports
`:restart-required true` with the pending rows (`:pending`) instead of waiting
for a provider that will not return.

## Prompt caching

Every request asks the provider to cache its prefix, so a repeated
conversation re-reads from the cache instead of re-billing the whole
prompt. What is sent depends on the wire: `anthropic-messages` places
`cache_control` breakpoints on the system block, the last tool and the last
user block (three of Anthropic's four); `openai-responses` sends
`prompt_cache_key`; `openai-completions` sends `prompt_cache_key` on
`api.openai.com` and, for OpenRouter's `anthropic/*` models, the same three
`cache_control` breakpoints in the Anthropic wire format; the retained cache
window is 5 minutes by default.

`KMET_CACHE_RETENTION` changes that host-wide. `long` asks for the longer
retention where the model supports it (`ttl: "1h"` on the Anthropic wires
and OpenRouter's anthropic-format models, `prompt_cache_retention: "24h"` on
`openai-responses` and `openai-completions`; a model whose compat declares
`:supports-explicit-prompt-cache-mode` asks for a 30-minute window in
`prompt_cache_options` instead). An Anthropic 1-hour cache write is priced at
twice the base input rate. `none` turns caching off — no markers, no cache
key, no session-affinity headers (an explicit-mode model still sends its
`{mode "explicit"}` option). Compaction summaries always ask for `none`: they
are read once. Providers that require a session identifier still get it under
`none`: CommandCode requests always carry `CommandCode-Session-Id` from the
session id.

The cache half of the accounting was already there — `cache_read` and
`cache_write` tokens and their cost — so `/cost`, the footer and the
session totals show what the cache actually saved. OpenRouter's streamed
accounting on the completions wire (`cost`, `is_byok`) replaces the catalog
total when valid, so OpenRouter sessions show the gateway's billed charge
(plus the upstream provider cost on BYOK requests) instead of the catalog
list price.

## Context compaction

Compaction (pi-compatible): proactive compaction triggers before a run when
the measured context usage (latest response's reported usage + a chars/4
estimate of newer entries) comes within `:compact-reserve-tokens` (default
16384) of the model's context window. An explicit `:compact-token-threshold`
(estimated tokens) can override it. Context-overflow errors compact once then
retry. The pre-cut conversation is summarized (structured
Goal/Progress/Next-Steps checkpoint, updated on subsequent compactions) and
replaced with a summary entry; `:keep-recent-tokens` (default 20000) sets how
many recent tokens to keep.

Core compaction uses the LLM compactor. The bundled **VCC extension** (`:ext/vcc`,
see [`extensions/vcc/README.md`](../extensions/vcc/README.md)) supplies a
deterministic compactor and the `session_recall` tool; when the extension row
is mounted the app uses VCC by default and falls back to the LLM compactor for
providers in its skip list. Remove the row to return to LLM summaries.

VCC makes no model call. It emits fixed
`[Early Session Requests]`, `[Files And Changes]` (Modified/Created/Read),
`[Commits]`, `[Tracked Commands]` (when `:track-commands` is set),
`[User Messages]`, `[Branch Summary]`, and a brief transcript whose `(#N)`
refs point at the same global index `session_recall` uses. The summary is merged
with the previous one, wrapped to 120 characters, and closed with a
`session_recall` note. Skill blocks collapse to a `[skill: name]` tag, and the
brief is selected by signal under a size-relative budget. User messages and
tool values are clipped, and failed tool calls are marked but never counted
as file changes or commits.

VCC settings live in the extension row's `:config` (all optional):

```edn
{:rows [{:id :ext/vcc :plugin :ext/vcc
         :config {:smart-keep-tail true
                  :continue-after-threshold-compact true
                  :skip-for-providers []
                  :skip-custom-types [:tool-sources :eval-library]
                  :track-commands []
                  :debug false}}]}
```

- `:smart-keep-tail` (default `true`): when the default keep:1 tail is at
  most 5k tokens, grow it to the largest user-turn tail under 25k. An explicit
  `keep:N` is always respected. An oversized default tail is re-cut to the
  25k token budget; a window with no user anchor uses that budget directly.
- `:skip-for-providers` (default `[]`): provider ids for which VCC defers
  to the LLM compactor; matched case-insensitively.
- `:continue-after-threshold-compact` (default `true`): after a VCC
  threshold compaction that would otherwise settle the run, continue the
  turn instead of stopping.
- `:skip-custom-types` (default `[:tool-sources :eval-library]`):
  `custom_message` types left out of the summary input.
- `:track-commands` (default `[]`): command names/prefixes remembered in
  `[Tracked Commands]` (for example `["docker" "gh pr"]`). The 10 most
  recent invocations per name are kept.
- `:debug` (default `false`): write `pi-vcc-debug.json` in the agent dir.

The VCC extension also registers the `session_recall` tool and the `:vcc`
eval source. `session_recall` searches the current
session (including entries dropped by compaction), reads a `#N` range or
expands entries, lists touched files, and drills into a `#N:path` file
operation. Results are capped at 50 KB. The tool is deferred; a compaction
records its promotion, so the summary's recall note names it directly
whenever the selection enables it. Before the first compaction, load it with
`tool_search`. Inside the eval sandbox the extension source exposes
`(vcc/session-recall ...)` with no args (recent), a params map, a query
string, or a query plus keyword options.

`/compact keep:N` overrides the cut for that compaction: the last N user turns
(and everything after the Nth-from-last user message) are kept verbatim and
everything before is summarized. `keep:0` compacts everything and keeps only
the summary. Without `keep:N`, the LLM compactor uses `:keep-recent-tokens`
(and its per-model overrides); VCC uses its smart keep:1 cut described above.
An explicit `keep:N` that would keep a tail larger than the model's context
window falls back to the token cut under the LLM compactor and records
`:keep-fallback :tail-too-large`; VCC respects explicit `keep:N` absolutely.
Free-form `/compact` instructions are applied by the LLM compactor; VCC
rejects them, so use `keep:N` or disable the VCC extension. Branch summaries
remain LLM summaries regardless of the selected compactor. The summary request carries no
output cap of its own: the model's configured output limit applies, with the
session thinking level as the only reasoning control (pi 1.4). The token
budgets can be tuned per model with `:compact-model-overrides`, a map keyed
by the exact `"provider/modelId"` (e.g. `"opencode-go/deepseek-v4.1-flash"`;
internal slashes are part of the key). Each entry takes `:reserve-tokens` and/or
`:keep-recent-tokens` and falls back per field to the ordinary setting and
then the built-in default (pi: `compaction.modelOverrides`) — a 1M-window
model can reserve room for its responses without changing every other
model:

```edn
{:compact-model-overrides
 {"commandcode/deepseek/deepseek-v4.1-flash" {:reserve-tokens 400000}}}
```

`/compact [keep:N] [instructions]` triggers it manually. A `/compact` that arrives
while a turn is running is deferred and starts when the turn settles
(the RPC `compact` command answers `:scheduled true` for it).
Escape aborts an in-progress compaction without cancelling the running turn
(the turn continues on the pre-compaction context, pi: `abortCompaction`).