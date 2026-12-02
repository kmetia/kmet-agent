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
      and branch summaries are protocol commands too. Session moves (new,
      fork, clone, resume/switch and branch) are protocol commands and replay
      from the client's session view; a move into an already-registered id
      merges into that entry and keeps at most one live agent. Remaining
      local-only: `/import` (it copies the file before switching), extension
      context/runtime and `set-system-prompt!` (its options carry the
      resources service and Tool records). The client carries output
      `:ui-request` records only — dialog request/response
      (`:select`/`:confirm`/`:input`/`:editor`) is not on the in-process
      transport, and `:respond` answers approvals only.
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

## Session runtime after step 6

- Define the reconnect cursor rule when `:seq` resets with the process or a
  session move resets the stream: the in-memory stream is not durable, so the
  session log is authoritative.
- Persist a session's creation options (settings and client overrides) with the
  session instead of only in the runtime entry.
- Unwind a failed TUI layout: if `build-layout` throws after `connect-session!`,
  the attached client and registry agent survive until process exit because
  `cs-ref` is never set and `teardown-mode!` does not run.
