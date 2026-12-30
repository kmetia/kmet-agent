# Customization

Use the package commands in [Usage](usage.md#package-subcommands) to manage
packages, then use the guides below to customize the resources they provide.

## Themes

Create EDN theme files in `~/.kmet/agent/themes/` for global use or
`.kmet/themes/` for a project. The
[examples guide](examples/README.md#themes) documents the schema, color values,
installation, and live reload; complete starting points are in
[`examples/themes/`](examples/themes/).

## Packages

A package is a local directory/file or git repository (`kmet install
./package [-l]`, `kmet install git:github.com/user/repo`; add `//subdir` for a
package inside a repository; update with `kmet update`). `kmet install` records
the source in the settings `:packages` list. A directory loads as a single
extension (`extension.edn`) or scans its `extensions/`, `skills/`, `prompts/`,
`themes/` subdirectories; filter with the object form
`{:source "../pkg" :extensions ["extensions/*.clj" "!legacy.clj"]}`
(`!` excludes, `+path`/`-path` force, `[]` disables a type; `:autoload false`
is a project delta over a global package). Top-level `:extensions`/`:skills`/
`:prompts`/`:themes` entries add discovery paths resolved against the settings
scope root; signed and glob entries are ignored there.

## Skills and prompts

- **Skills**: `name/SKILL.md` directories (or flat `.md` files) with YAML
  frontmatter (`name`, `description`) in `~/.kmet/agent/skills/` or
  `.kmet/skills/` — listed in the system prompt and loadable with
  `/skill:name`. Selection is `/config`'s `:resources` state
  ([Configuration](configuration.md#resource-selection)).
- **Prompt templates**: `.md` files in `~/.kmet/agent/prompts/` or
  `.kmet/prompts/` — `/name args` expands `$1`, `$@`, `${1:-default}`,
  `${@:N}`; unknown `/cmd` falls through to the agent.

## Extensions

Place `.clj` files (or directories with `extension.edn`) in
`~/.kmet/agent/extensions/` or `.kmet/extensions/` (or add top-level
`:extensions` paths; `--agent-dir` / `KMET_CODING_AGENT_DIR` moves the agent
dir). Every extension is a plugin defining a `plugin` var (`defplugin` or a
plain map) whose `:apply` receives the extension ctx and api map, and may
define `shutdown`.

**Discovery is not loading.** A run mounts only the extensions its composition
names as `:ext/<id>` rows; `kmet plugins` edits those rows in the global or
project patch layer ([Profiles and composition](profiles.md)). `/reload`
reloads mounted rows; unloading runs `shutdown` and disposes what the extension
registered. User-scope skills and prompt templates load once at hub startup
through `:bundle/minimal`'s `:global-resources` row; each session's world
layers its cwd's project resources over them, and `/reload` reloads both. See the [authoring guide](extensions.md) and the
[`kmet.extension` contract](../modules/app/src/kmet/extension.md).
