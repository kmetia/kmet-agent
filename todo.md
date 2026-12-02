# Architecture follow-ups

Only open items remain; completed work is in git history.

## kmetic migration

From `kmetic.md` §12. Steps 0 (protocol skeleton) and 3 (session-keyed
runtime) are landed; the remaining critical path is `5 -> 6`, and steps 1, 2
and 4 can run alongside 5.

- [ ] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [ ] 2. `kmet.plugin`: recommended facade, demo conformance extension, docs.
      Migrate in-repo extensions where useful; do not gate third parties.
- [ ] 4. Agent loop state machine: transition table and effect executor from
      the turn and attempt branches. Test cancellation, retry, compaction and
      queue drain.
- [ ] 5. In-process transport and TUI client: client row, require guard,
      protocol coverage, extension UI data, client-side tool renderers. TUI
      has no engine requires; all records round-trip as EDN. Landed: the
      `kmet.ui.client` seam and guard, the `:client` EDN transport and its
      conformance tests, the command surface (lifecycle, prompts, state,
      tools/resources/commands, settings, session tree, approvals), extension
      UI records through `kmet.app.ui-port`, and the TUI's registry/client
      adoption, record stream, session-move rekey/reattach and extension UI
      publishing. Reads now use the attached client's `get-state` projection
      (cached on the engine and invalidated by state-affecting records), and
      settings, model switching, tool selection and reload operations are
      client commands. Live state, prompt submission, event emission,
      extension-command execution, context/bash appends, resource
      refresh/selection, active-tool prompt data, session reads, entry labels
      and branch summaries are protocol commands too. Remaining local-only:
      session moves (the TUI still calls handle ops and uses a live session for
      rekey/replay); extension context/runtime; and `set-system-prompt!`
      (its options carry the resources service and Tool records). The client
      carries output `:ui-request` records only — dialog
      request/response (`:select`/`:confirm`/`:input`/`:editor`) is not on the
      in-process transport, and `:respond` answers approvals only.
- [ ] 6. Socket transport: the same records over a socket; web and tk clients
      follow when the protocol survives a second renderer.
- [ ] 7. Subagents and background tasks if the session model needs them: IDs,
      output rings, kill, session disposal; restart reports `:lost`.

## Session runtime after step 6

- Define the reconnect cursor rule when `:seq` resets with the process: the
  in-memory stream is not durable, so the session log is authoritative.
- Persist a session's creation options (settings and client overrides) with the
  session instead of only in the runtime entry.
- Define the `:rekey!` collision rule before the socket transport: a session
  move whose target id is already registered currently overwrites the existing
  entry, dropping its live handle and subscribers. Merge (move the moving
  handle into the existing entry) or refuse with a named conflict; one session
  must keep at most one live agent.
- Unwind a failed TUI layout: if `build-layout` throws after `connect-session!`,
  the attached client and registry agent survive until process exit because
  `cs-ref` is never set and `teardown-mode!` does not run.
