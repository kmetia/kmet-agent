# Architecture follow-ups

Only open items remain; completed work is in git history.

## kmetic migration

From `kmetic.md` §12. Steps 0 (protocol skeleton), 3 (session-keyed
runtime), 5 (in-process transport and TUI client) and 6 (socket transport)
are landed. Steps 1, 2 and 4 can run alongside each other; step 7 waits for
the session model to need it.

- [ ] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [ ] 2. `kmet.plugin`: recommended facade, demo conformance extension, docs.
      Migrate in-repo extensions where useful; do not gate third parties.
- [ ] 4. Agent loop state machine: transition table and effect executor from
      the turn and attempt branches. Test cancellation, retry, compaction and
      queue drain.
- [x] 6. Socket transport: the same records over a socket; web and tk clients
      follow when the protocol survives a second renderer. Server mode serves the
      session protocol; `kmet.app.client.socket` is the reference client; the
      socket tests create, prompt, attach, detach, answer approvals and recover
      a stream gap.
- [ ] 7. Subagents and background tasks if the session model needs them: IDs,
      output rings, kill, session disposal; restart reports `:lost`.

## Session-move residuals

- The rpc row must serve `:branch-session` before a stdin client can use it;
  the socket row serves `:clone` and `:branch-session` through the client table.

## Protocol residuals

- In-process dialog requests have no timeout: the TUI keeps the dialog open
  until the user answers, and a registered listener that never answers parks
  the caller. The server's extension dialogs have a five-minute deadline and
  take the ABI default; the connected client's own `:request!` stays
  local-only.
- `:sessionRegistry` fan-out still delivers on the publishing thread to an
  in-process subscriber. The socket subscriber offers to its bounded
  per-connection lane, so a slow remote client cannot delay the rest.
- Server extension dialogs route to the run's session with a deadline, but the
  output-only UI channels (`:notify`, `:set-status`, `:set-widget`,
  `:set-title`) still answer the headless defaults: the port's optional
  capabilities carry no ctx. A per-agent front-end binding is the fix.

The in-process extension host (`extension-context`/`extension-runtime`) is not
a residual: it carries services and callables, not EDN, and stays local-only
by design. Remote extension commands run in the engine and return data records.

## Session runtime after step 6

- The TUI still mounts only the in-process `:client`; no profile or flag
  selects `kmet.app.client.socket`. Add a remote client row (session id plus
  `:replay-on-subscribe?`) before a remote renderer can use the transport.
- Persist a session's creation options (settings and client overrides) with the
  session instead of only in the runtime entry.
- `docs/architecture.md` still ends with a truncation marker introduced by
  `f3429f2c`. Restore the missing tail from the prior revision and reconcile
  the later edits; it is a docs defect, not a transport one.
