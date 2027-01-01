# upstream-bugs — reported upstream issues

Upstream issues tracked by kmet: open.

The latest tagged release is
[Jolt v0.8.37](https://github.com/jolt-lang/jolt/releases/tag/v0.8.37)
(2026-12-25): `jolt.gpu` kernels on Metal/Vulkan, full compilation of hot
functions under `jolt script`, and faster built-in protocol calls, JSON, CSV
and `core.match`; v0.8.36 (2026-12-24) compiled `jolt run`/REPL code on first
load. The `:jolt/min-version` floor in [`deps.edn`](deps.edn) and
[`jolt/deps.edn`](jolt/deps.edn) is `0.8.35` (v0.8.35 added `jolt script` with
its on-demand analyzer, `ProcessHandle`, `HexFormat`, `Cleaner`,
`PriorityBlockingQueue` and `ThreadLocalRandom`; unix-domain sockets and NIO
socket channels arrived in v0.8.32, #1911), so
`kmet.app.modes.server-unix/available?` passes on every supported Jolt and
`open` binds a socket. The capability probe still covers babashka/JVM hosts.

kmet pins `jolt-lang/http-client` at the
[v0.1.14 release](https://github.com/jolt-lang/http-client/releases/tag/v0.1.14)
(`20b5d25`, 2026-12-18). v0.1.12 (`d3572c3`) moved to jolt-crypto 0.5.0;
v0.1.13 (`4763b46`) moved to crypto 0.6.0 (the zlib deflate fallback, so the
native candidates are OpenSSL 3-only); v0.1.14 retries a request on a fresh
connection only when its method is idempotent and cascades crypto 0.7.0
(`DigestOutputStream`/`DigestInputStream`). There are no open tickets.

## Live issues

### [jolt#2596](https://github.com/jolt-lang/jolt/issues/2596) — Add `clojure.lang.PersistentArrayMap` constructors

Open upstream, in review: [PR #2601](https://github.com/jolt-lang/jolt/pull/2601)
adds the constructors. Jolt does not resolve the public JVM constructors
`PersistentArrayMap(Object[])` and `PersistentArrayMap(IPersistentMap, Object[])`,
while `PersistentArrayMap/createWithCheck` already works. SCI commit `158cb4f8`
(*Keyword maps*, #1178) compiles non-constant keyword-keyed map literals to
`(clojure.lang.PersistentArrayMap. kvs)`, so on Jolt with kmet's SCI pin
(`0cb3100`, which includes it) ordinary eval code such as `(let [x 1] {:x x})`
fails with `IllegalArgumentException: No matching ctor found for class
clojure.lang.PersistentArrayMap`; constant maps and non-keyword keys take other
paths and work. Jolt's vendored SCI `32d62a5` predates this SCI change. The
ticket requests registering both constructors for `PersistentArrayMap` and
`clojure.lang.PersistentArrayMap`; an upstream SCI fix can also use
`createWithCheck`, and avoiding non-constant keyword-keyed map literals is the
eval-sandbox workaround.

### [jolt#1031](https://github.com/jolt-lang/jolt/issues/1031) — SCI host protocols on Jolt (`IVar/getRawRoot`)

Still open upstream: [babashka/sci#1093](https://github.com/babashka/sci/pull/1093)
was the bridged approach and was declined (its `satisfies?` false positives
cannot be contained with one SCI record class).
[babashka/sci#1092](https://github.com/babashka/sci/issues/1092) is the open
issue; the chosen path is the `:extend-via-metadata` branch
(`host-protocols-via-metadata`), with borkdude finishing it after the proof of
concept. Jolt v0.8.37, the installed build and upstream `main` all vendor SCI
at `32d62a5`.

On the installed Jolt, a SCI `defrecord` implementing a copied host
protocol still fails with `IVar/getRawRoot` when run against `32d62a5`.
With kmet's SCI pin (`0cb3100`, the `host-protocols-via-metadata` test
branch), the same record loads and host-side protocol dispatch works through
record metadata for protocols that set `:extend-via-metadata true`
(extension-facing `kmet.tui` protocols do; records only for now). Keep the
pin in `jolt/deps.edn` and `modules/app/deps.edn` until upstream fixes and
releases it. This affects the `:sci` loader fallback; shipped extensions declare
`:jolt` and use the native loader on Jolt.

### [jolt#2590](https://github.com/jolt-lang/jolt/issues/2590) — Large AOT apps pay seconds of startup replaying unused namespaces

Open upstream, in review: [PR #2591](https://github.com/jolt-lang/jolt/pull/2591)
covers lazy AOT and binary startup, faster replay and per-class `java.time`
providers; its companion
[jolt-lang/time#52](https://github.com/jolt-lang/time/pull/52) merged
2027-01-01. `jolt start --version` loads ~231 namespaces (~3.4–3.7 s warm),
`--dump-state` ~448 (~507 with real extensions) and ~90 MB of AOT `.so`
artifacts. `JOLT_PROFILE=sample` puts most CPU in string hashing / var-table
replay (~1 s GC); built binaries eagerly replay all closure and `:include`
namespaces. The ticket requests lazy AOT namespace loading (run cache and
built binaries), lazy `jolt.time` provider loading (one top-level `java.time`
reference loads all 22 namespaces, ~0.35 s), and cheaper cache validation /
replay. kmet's app-level mitigations are deferring top-level `java.time`
references and flag-only namespaces such as `kmet.app.maintenance`; `:include`
cannot be used for lazy loading (`:embed` source is the only on-demand path).
