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

## Protocol notes

The in-process extension host (`extension-context`/`extension-runtime`) is not
a residual: it carries services and callables, not EDN, and stays local-only
by design. Remote extension commands run in the engine and return data records.

## Session runtime after step 6

- `docs/architecture.md` still ends with a truncation marker introduced by
  `f3429f2c`. Restore the missing tail from the prior revision and reconcile
  the later edits; it is a docs defect, not a transport one.
