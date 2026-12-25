# Plan

Direction: live sessions, agents, tools and session-affecting extensions belong to the session hub. TUI and web are protocol clients: the same front-end code and protocol path run whether the transport is in-process or remote; in-process is only a transport adapter.

## Phase 1 — unified remote-only `:tui`

- [x] Collapse `:tui` and `:tui-remote` into one `:tui` profile/mode. Remove `:tui-remote`. The TUI always talks to the session hub over the protocol: in-process transport by default, with `--port`/`--socket`/`--token` selecting a remote server transport. Decide how the single profile selects hub-backed vs attached transport without a second profile (invocation-conditioned hub rows or a mode-local hub) before editing profiles.
- [x] Make `kmet.ui.client` protocol-only: remove requires of `kmet.app.session.{runtime,lifecycle,submission,tree}` and the local-engine fallback. Every read/write goes through protocol commands on the attached connection. Keep the connection contract transport-neutral (`send!`, `subscribe!`, records, session, `ui!`, `request!`, `close!`); socket/OS I/O stays in transport adapters.
- [x] Remove `remote?` branches from the TUI (`interactive`, `layout`). The TUI always takes the client attach path; it never builds an agent or reads the local session registry/engine. Session creation/resume and auth options use the same protocol flow in both modes.
- [x] Separate front-end and hub rows: the hub owns `:sessionRegistry`, runtime/agents, tools and session-affecting extensions; the TUI owns the terminal, input, rendering and the client connection. Do not let terminal-local `:ui`/`:approvals` bypass the hub for hub sessions: route dialogs through the registry request/respond path (`server-ui` pattern), and approvals through registry `:ask!` (`mode-server-approvals` pattern); the TUI consumes `:ui-request`/approval records and answers with `:respond`. Decide attached-client local `:ui`/extension needs in Phase 2.
- [x] Treat the in-process client and socket client as interchangeable transports behind `:client`. Add/extend guards and tests so TUI namespaces and `kmet.ui.client` stay free of server-runtime requires and host-specific socket code. Add protocol conformance tests that drive the same TUI flows against a fake, in-process and socket connection.
- [ ] Verify baseline multi-client behavior: independent `:since` cursors, broadcast records, `:stream-gap` resync, first answer wins for pending requests, and detach leaves the run alive.
- [ ] Update `docs/serve.md`, `docs/architecture.md`, profile docs and tests for the single `:tui` path.

## Phase 2 — protocol parity gaps

- [ ] Decide and implement extension-host placement: session-affecting extensions and hooks live on the hub; attached protocol clients do not rely on a local in-process extension runtime. Audit which front-end-only extension features remain local.
- [ ] Make extension-contributed message/tool renderers and custom UI protocol data (or explicitly document them as unavailable to remote clients); stop treating extension renderers as client-local code.
- [ ] Add per-session/per-agent extension UI output routing (`notify`, status, widgets, title). Output channels currently lack the run/session context and hit the single process front-end binding (`design.md` §3); route them to attached clients instead.
- [ ] Make `/reload` a hub command (reload extensions/settings/resources) or document it as unavailable to protocol clients and name the restart path.
- [ ] Retire `:tui-ask` (and eventually `:rpc-ask`): make ask-all a hub/session policy or composition choice (settings key or hub-side preset carried in agent creation opts) rather than a profile. The hub mounts `:permissions` policy and `:approvals`; local, attached TUI and web clients only render approval requests and answer via `:respond` (first answer wins). Keep `:bundle/gated` as the reusable policy bundle; until the hub-owned approval path lands, `:tui-ask` stays local-only and refuses `--port`/`--socket`/`--token`.
- [ ] Audit the remote-client subset and close or document remaining gaps: session moves/imports, resource discovery, settings/model operations, extension commands/flags, auth/session creation defaults, export and session tree reads.
- [ ] Test multi-client edge cases: one client cancels/detaches while a request is pending, timeouts take ABI defaults, disconnected clients are reaped, and two clients race responses.
- [ ] Update the contract docs and tests for the resolved extension/UI behavior.

## Phase 3 — web UI (`:ui/web`)

- [ ] Add a web front end over the same protocol as the TUI: browser actions map to protocol commands/`:respond`, session stream records map to rendered HTML patches. TUI and web attach to the same live session as two clients.
- [ ] Add portable HTTP/SSE server primitives to `kmet.net`, plus the web transport/mode (`kmet.ui.web`, `:mode-web`) and `:web` profile. Use token auth, CSRF/origin checks, loopback binding and static asset serving; keep SSE framing and transport in shared layers, with no EDN exposed to the browser.
- [ ] Start with server-rendered HTML fragments and Datastar (pinned/vendored JS runtime) over HTTP/SSE. Write a pure Hiccup-to-HTML serializer with escaping, void elements, boolean/`data-*`/style/class attributes, sanitized markdown and SVG/MathML rules.
- [ ] Do not port glimmer-datastar. Add a `kmet.hikap` HTML backend only when stateful/reactive web components need component state, diffs or keyed reconciliation; render plain Hiccup per event first.
- [ ] Reuse the hub's registry-backed dialogs/approvals so a browser and TUI both receive pending requests and the first answer wins. Preserve reconnect with `:since`, `:stream-gap` full resync and bounded per-client frame lanes; coalesce renders on a tick.
- [ ] Implement the `:ui/web` provider contract as decided (`kmet.ui.web`): browser-owned view with `render-tree` no-op until generic tree rendering exists, protocol-backed `request!`, and only capabilities the UI actually supports. Keep one `:ui` provider per process and route extension requests through the registry.
- [ ] Test HTML fragment rendering, SSE framing/coalescing, reconnect/cursor/gap recovery, shared TUI+web live session, approvals from either client, disconnect/timeout defaults, auth/origin checks and sanitization.
- [ ] Update `modules/app/src/kmet/design.md` (move `:ui/web` out of Not doing and record its capability set), `docs/architecture.md`, generated composition docs and user guides.