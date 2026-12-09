# Todo

- [ ] Verify the full nightly CI in `.github/workflows/nightly.yml`: gates plus bb/JVM fast and slow suites, on schedule or manual dispatch.
- [ ] Pin protocol handler coverage: test that every `kmet.app.protocol/client-commands` type has a `kmet.app.client` handler, and every `kmet.app.modes.rpc/command-types` entry has an RPC handler.
- [ ] Add a service-key conformance guard: check literal `:inject`/`:provide`/`srce/get` keys against the documented service catalog; report the offending key and file.
- [ ] Break the loop↔compaction edge: move `kmet.app.loop.message/bash-entry-text` to a lower pure namespace shared by `loop.message` and `compaction.core`; keep behavior and tests unchanged.
