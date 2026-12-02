# Architecture follow-ups

Only open items remain; completed work is in git history.

## Open

- [x] Add a file-budget guard with grandfathering
      (`test/kmet/test_file_budget.clj`): 1,500 source lines / 150 top-level
      defns over app, extension and every sibling dependency `src` tree; per-file
      ceilings for the current offenders (`eval.clj`, `tui/core.clj` and the
      other over-budget files).

## kmetic migration

From `kmetic.md` §12. Critical path: `0 -> 3 -> 5 -> 6`; steps 1, 2 and 4 can
run alongside 3.

- [ ] 0. Protocol skeleton: protocol shape, fake model and fake client. Done
      when a fake client replays a fake run and every command and record is
      EDN.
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
