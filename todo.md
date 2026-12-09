# Todo

- [ ] Add a service-key conformance guard: check literal `:inject`/`:provide`/`srce/get` keys against the documented service catalog; report the offending key and file.
- [ ] Break the loop↔compaction edge: move `kmet.app.loop.message/bash-entry-text` to a lower pure namespace shared by `loop.message` and `compaction.core`; keep behavior and tests unchanged.
