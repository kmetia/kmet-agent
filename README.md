<p align="center">
  <img src="logo.png" alt="kmet logo" width="200">
</p>

# kmet

A flexible coding agent built in Clojure, with a terminal user interface,
streaming LLM conversations, and a plugin-based architecture that lets a run
compose its own tools, modes, sessions, and model access.

kmet follows two reference harnesses:

- **[pi](https://pi.dev)** — the functionality: a terminal-first TUI with a
  multi-line editor and differential rendering, streaming conversations, one
  local tool loop, and behavior carried by prompts and tools instead of a
  privileged core.
- **[DeepSeek Harness](https://deepseek-harness.github.io/deepseek-harness/)** —
  the architecture: *everything is a plugin*. The loop, tools, sessions, model
  access, and modes are replaceable rows on one context tree, with services
  found by key, dependencies declared with `inject`, effects that unwind, and
  extensions that mount beside the core instead of patching it.

The gap to pi is tracked in [pi alignment](docs/pi-alignment.md); the plugin
architecture is in the [developer guide](docs/architecture.md).

kmet runs on Linux, macOS, Windows, WSL, and Termux from one source tree on
three hosts: [Babashka](https://babashka.org/) (the primary runtime), native
[Jolt](https://github.com/jolt-lang/jolt) builds, and the JVM (JDK 22+ enables
the native clipboard backend; older JDKs still run the app).

## Run it

Run kmet from a checkout, install it with Homebrew, or download a prebuilt
archive for your host.

### From a checkout

Install [Babashka](https://babashka.org/) 1.13.232 or newer, then:

```sh
git clone https://github.com/kmetia/kmet-agent.git
cd kmet-agent
export OPENCODE_API_KEY='your-api-key'
bb start
```

`bb start` mounts the default TUI profile. Run `bb start --help` for the full
CLI. Useful entry points:

```sh
# Pick a provider/model explicitly
bb start --provider opencode-go --model deepseek-v4.1-flash

# List models (optionally filtered)
bb start --list-models
bb start --list-models deepseek

# One-shot print mode
bb start --print "summarize the project"

# Attach files to the first message
bb start @tasks.md "summarize the tasks"

# Long-lived EDN RPC over stdin/stdout
bb start --profile rpc

# Serve the session protocol on a loopback socket
bb start --profile server --port 7777 --token secret

# Attach a TUI over that socket (another terminal; add --session <id> for a second client)
bb start --profile tui-remote --port 7777 --token secret
```

The default provider is `opencode-go`, which reads `OPENCODE_API_KEY`. Start
kmet and use `/login` (or `/login <provider>`) to store another credential in
`~/.kmet/agent/auth.edn`. The agent config directory can be moved with
`--agent-dir <dir>` or `KMET_CODING_AGENT_DIR`. See
[Providers and authentication](docs/providers.md) for environment variables,
OAuth, and custom models.

On Termux, `bb kmet` also works from a checkout.

### Optional hosts

```sh
jolt start          # native Jolt, needs Jolt v0.8.35 or newer
bb start-jvm        # JVM Clojure, needs the Clojure CLI
```

`bb start-jvm` runs the JVM host with the app's JVM aliases. A JDK 22+ enables
the native clipboard backend; older JDKs still run the app. The JVM host has
the same test and packaging tasks: `bb test-jvm`, `bb test-ext-jvm`, and
`bb dist-jvm`.

### Homebrew

On macOS and Linux (arm64 and x86_64), the community-maintained
[humorless/homebrew-tap](https://github.com/humorless/homebrew-tap) installs
the babashka build (`kmet`) from the latest release:

```sh
brew tap humorless/tap
brew trust --formula humorless/tap/kmet   # Homebrew 7+ requires trusting third-party taps
brew install humorless/tap/kmet
```

Upgrade with `brew upgrade kmet`, then run `kmet` with the same options as
`bb start`.

### Downloads

Prebuilt Babashka, Jolt, and JVM archives, release notes, and the changelog are
on the [GitHub Releases page](https://github.com/kmetia/kmet-agent/releases).
Download the archive for your host and run the executable inside it. To build
artifacts from source, see [Building](docs/building.md).

## Documentation

Start with the [user documentation](docs/README.md):

- [Getting started](docs/getting-started.md) — requirements, setup, and first
  run.
- [Usage](docs/usage.md) — command-line options, slash commands, shortcuts,
  and sessions.
- [Profiles and composition](docs/profiles.md) — profiles, `--patch` layers,
  and the generated [composition catalog](docs/composition.md).
- [RPC](docs/rpc.md) and [server](docs/serve.md) modes — drive a session over
  EDN stdin/stdout or a socket; `--profile tui-remote` attaches a TUI to the
  server.
- [Configuration](docs/configuration.md) — settings, prompts, compaction, and
  resource paths.
- [Providers and authentication](docs/providers.md) — API keys, OAuth, and
  custom models.
- [Customization](docs/customization.md) — themes, skills, prompts, packages,
  and extensions.
- [Writing extensions](docs/extensions.md) — the authoring guide for extension
  packages.
- [Building](docs/building.md) — Babashka, Jolt, and JVM distributions.
- [Examples](docs/examples/README.md) — copyable settings and theme files.

## Third-party extensions

Community extensions are published under the GitHub topic
[`kmet-extension`](https://github.com/topics/kmet-extension); tag your
extension's repository with it to be listed. See
[Customization](docs/customization.md) for installing one and
[Writing extensions](docs/extensions.md) for building it.

## The name

*kmet* (Cyrillic **кмет**) is an old Slavic word with two complementary
meanings: a community leader and a land-bound worker. The name captures the
agent's posture—acting with authority on your behalf while staying responsible
to the code and people who own it. The longer etymology is in
[About kmet](docs/about.md).

## Project layout

```text
modules/app/    — the application module (kmet.app.*, kmet.ui.*)
extensions/     — bundled opt-in extensions and single-file tools
jolt/           — Jolt provider scaffolding
docs/           — user guides and references
test/           — cross-cutting and app-integration tests; module tests sit
                  beside their sources; external projects keep their own trees
tasks/          — development and packaging tasks
scripts/        — repo tooling (git hooks, repros, capture and benchmark helpers)
```

The app is the only workspace module. The loader, reakt, hikap, srce, tui,
host, net, mcp, ai and sklop (`kmet.loader.*`, `kmet.reakt.*`, `kmet.hikap.*`,
`kmet.srce.*`, `kmet.tui.*`, `kmet.host.*`, `kmet.net.*`, `kmet.mcp.*`,
`kmet.ai.*`, `kmet.sklop.*`) are separate projects: `deps.edn` pins their
commits, and development uses the sibling `../loader`, `../reakt`, `../hikap`,
`../srce`, `../tui`, `../host`, `../net`, `../mcp`, `../ai` and `../sklop`
checkouts.

Implementation and development references sit beside the source they describe
— for example, the kernel design notes — and
[`docs/architecture.md`](docs/architecture.md) is the contributor's map; the
extension contract is [`modules/app/src/kmet/extension.md`](modules/app/src/kmet/extension.md).

## License

Copyright © 2026 — present Marko Kocic <marko@euptera.com>

Licensed under the Eclipse Public License 2.0 ([EPL-2.0](LICENSE)).
