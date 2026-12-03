# Architecture follow-ups

Only open items remain; completed work is in git history.

## Remote TUI follow-ups

Fix these before proceeding with the next steps.

- [ ] Multi-client session moves: a rekey/merge (new, fork, clone, switch)
      sends `:stream-gap :reset? true` with the new session id to every
      subscriber, but non-initiating clients keep the old `:session` id. Adopt
      the new id from the gap and resync the attached client.
- [ ] Remote `--resume` selector rename/delete: the picker lists the server's
      sessions, but delete and rename still touch local files and bypass the
      server registry.
- [ ] Remote `/export`: the transcript is read from the server but the file is
      written on the client. Decide whether export is server-side or document
      the loopback-only behavior.
- [ ] Remote `/reload`: currently rejected because it cannot reload the
      server's extensions/settings/resources. Add a server reload command or
      keep the restart instruction as a documented limit.
- [ ] Automated two-TUI integration test: cover two clients creating/attaching
      one session, receiving the same stream, and surviving a session move.
- [ ] Client-config payload: the TUI sends its full loaded config in the auth
      `:config`, which is persisted in the session header. Decide whether to
      send the full config or only the settings keys a remote session needs.

## kmetic migration

From `kmetic.md` §12. Steps 0 (protocol skeleton), 1 (loader policy),
2 (`kmet.extension`), 3 (session-keyed runtime), 5 (in-process transport and TUI
client) and 6 (socket transport) are landed. Step 4 is open; step 7 waits for
the session model to need it.

- [x] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [x] 2. `kmet.extension`: recommended facade (`provide!`), demo conformance
      extension, docs. In-repo extensions may use it; third parties are not
      gated.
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
