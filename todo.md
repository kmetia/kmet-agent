# Architecture follow-ups

Open items remain below; completed items are checked, with details in git
history.

## kmetic migration

From `kmetic.md` §12. Steps 0–6 are landed. Step 7 waits for the session
model to need it.

- [x] 1. Loader policy: dynamic host delegate, no `allow` or `deny` in the
      extension host, trusted-access test on SCI and Jolt. Update
      `extension.md` and the authoring guide.
- [x] 2. `kmet.extension`: recommended facade (`provide!`), demo conformance
      extension, docs. In-repo extensions may use it; third parties are not
      gated.
- [x] 4. Loop dispatch: the attempt outcome table (`attempt-routes`) is
      totality-tested; the turn `:continue`/`:settle` dispatcher is documented
      and covered by queue and cancel tests, as is lifecycle ordering. The full
      agent-lifetime state chart was declined: idle, preparing, claiming, queue
      ownership, streaming and terminal outcomes stay outside the loop.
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
