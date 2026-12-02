# Architecture follow-ups

Only open items remain; completed work is in git history.

## kmetic migration

From `kmetic.md` §12. Step 0 (protocol skeleton) is landed; the remaining
critical path is `3 -> 5 -> 6`, and steps 1, 2 and 4 can run alongside 3.

- [ ] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [ ] 2. `kmet.plugin`: recommended facade, demo conformance extension, docs.
      Migrate in-repo extensions where useful; do not gate third parties.
- [ ] 3. Session-owned agents: session-keyed runtime, `attach`/`detach`, lazy
      creation, reaping, `:seq` replay, approval routing. Two sessions in two
      directories, replay/reconnect/gap and first-approval-wins tests.
- [ ] 4. Agent loop state machine: transition table and effect executor from
      the turn and attempt branches. Test cancellation, retry, compaction and
      queue drain.
- [ ] 5. In-process transport and TUI client: client row, require guard,
      protocol coverage, extension UI data, client-side tool renderers. TUI
      has no engine requires; all records round-trip as EDN.
- [ ] 6. Socket transport: the same records over a socket; web and tk clients
      follow when the protocol survives a second renderer.
- [ ] 7. Subagents and background tasks if the session model needs them: IDs,
      output rings, kill, session disposal; restart reports `:lost`.
