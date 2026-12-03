# Architecture follow-ups

Only open items remain; completed work is in git history.

## kmetic migration

From `kmetic.md` §12. Steps 0 (protocol skeleton), 3 (session-keyed runtime)
and 5 (in-process transport and TUI client) are landed; the remaining
critical path is 6, and steps 1, 2 and 4 can run alongside it.

- [ ] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [ ] 2. `kmet.plugin`: recommended facade, demo conformance extension, docs.
      Migrate in-repo extensions where useful; do not gate third parties.
- [ ] 4. Agent loop state machine: transition table and effect executor from
      the turn and attempt branches. Test cancellation, retry, compaction and
      queue drain.
- [ ] 6. Socket transport: the same records over a socket; web and tk clients
      follow when the protocol survives a second renderer.
- [ ] 7. Subagents and background tasks if the session model needs them: IDs,
      output rings, kill, session disposal; restart reports `:lost`.

## Session-move residuals

- Client-mode `/new` cannot carry `:before-settle`: the TUI cancels its bash
  command before sending the move, but a late bash result can still land in the
  new session. Define a settle/ack handshake or bind the result to the outgoing
  session before the move.
- A merge resets the target subscriber's stream without a `:stream-gap`; a
  `:seq`-tracking client must resync. Fold this into the reconnect cursor rule.
- `merge-entry!` disposes the target agent while holding both entry locks and
  the rekey lock; if agent disposal can block, take it outside the locks or
  make it asynchronous.
- The socket/rpc rows must serve `:clone` and `:branch-session` before a remote
  TUI can use them.

## Protocol residuals

- In-process dialog requests have no timeout: the TUI keeps the dialog open
  until the user answers, and a registered listener that never answers parks
  the caller. The socket transport must add a per-request deadline/cancel
  policy and answer with the request's default when it elapses.
- `:sessionRegistry` request fan-out is synchronous: a blocking subscriber
  delays delivery to the rest. The socket transport should enqueue per
  connection instead of sending on the request thread.

The in-process extension host (`extension-context`/`extension-runtime`) is not
a residual: it carries services and callables, not EDN, and stays local-only
by design. Remote extension commands run in the engine and return data records.

## Session runtime after step 6

- Define the reconnect cursor rule when `:seq` resets with the process or a
  session move resets the stream: the in-memory stream is not durable, so the
  session log is authoritative.
- Persist a session's creation options (settings and client overrides) with the
  session instead of only in the runtime entry.
- Unwind a failed TUI layout: if `build-layout` throws after `connect-session!`,
  the attached client and registry agent survive until process exit because
  `cs-ref` is never set and `teardown-mode!` does not run.
