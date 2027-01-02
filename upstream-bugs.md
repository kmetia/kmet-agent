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
Upstream `main` (`902601eec`, matched by the installed
`v0.8.37-976-g902601eec` build) has merged
[PR #2601](https://github.com/jolt-lang/jolt/pull/2601)
(`PersistentArrayMap` constructors, #2596) and
[PR #2591](https://github.com/jolt-lang/jolt/pull/2591)
(lazy AOT and binary startup, #2590); neither is in a tagged release yet.

kmet pins `jolt-lang/http-client` at the
[v0.1.15 release](https://github.com/jolt-lang/http-client/releases/tag/v0.1.15)
(`8c87f25`, 2026-12-30). v0.1.12 (`d3572c3`) moved to jolt-crypto 0.5.0;
v0.1.13 (`4763b46`) moved to crypto 0.6.0 (the zlib deflate fallback, so the
native candidates are OpenSSL 3-only); v0.1.14 retries a request on a fresh
connection only when its method is idempotent and cascades crypto 0.7.0
(`DigestOutputStream`/`DigestInputStream`); v0.1.15 releases a connection only
after its last reader leaves (PR #59). There are no open tickets.

## Live issues

### [jolt#1031](https://github.com/jolt-lang/jolt/issues/1031) — SCI host protocols on Jolt (`IVar/getRawRoot`)

Still open upstream: [babashka/sci#1093](https://github.com/babashka/sci/pull/1093)
is the bridged approach and was declined after kmet's testing in
[babashka/sci#1092](https://github.com/babashka/sci/issues/1092) (its
`satisfies?` false positives cannot be contained with one SCI record class).
The chosen path in #1092 is the `:extend-via-metadata` branch
(`host-protocols-via-metadata`): it works across bb, Jolt and JVM and
supports `defrecord`, `deftype` and `reify` implementations. Jolt v0.8.37,
the installed build and upstream `main` all vendor SCI at `32d62a5`.

On the installed Jolt, a SCI `defrecord` implementing a copied host
protocol still fails with `IVar/getRawRoot` when run against `32d62a5`.
With kmet's SCI pin (`7c0a4007`, the `host-protocols-via-metadata` branch),
the same record loads and host-side protocol dispatch works through metadata
for protocols that set `:extend-via-metadata true` (extension-facing
`kmet.tui` protocols do). Jolt has no `clojure.core/find-protocol-method`
([jolt#2614](https://github.com/jolt-lang/jolt/issues/2614)), which the
branch calls in `sci.impl.host-protocols`; `kmet.app.jolt-compat` installs a
`protocol-dispatch`-backed shim before any `sci.core` require. Keep the pin
in `jolt/deps.edn` and `modules/app/deps.edn` until upstream fixes and
releases it. This affects the `:sci` loader fallback; shipped extensions declare `:jolt` and use the native
loader on Jolt.

### [jolt#2613](https://github.com/jolt-lang/jolt/issues/2613) — Document/support an untracked runtime env read (`jolt.host/getenv`)

Open upstream. Jolt's AOT cache records `System/getenv` reads made while a
namespace loads (jolt#2178, PR #2186). That is required for compile-time reads
that can feed macro expansion, but it also invalidates a namespace and its
dependents when a runtime-only top-level read's variable changes.
`kmet.tui.terminal-image` reads terminal capabilities (`TERM`, `TMUX`,
`COLORTERM`) at namespace load and uses the deliberately untracked
`jolt.host/getenv` through `requiring-resolve` on Jolt so switching terminals
does not recompile it and every dependent. The ticket asks to promote or
document an untracked runtime env read (`jolt.host/getenv` or a sibling such
as `jolt.host/getenv-untracked`) as public API. Drop the `getenv` wrapper in
`kmet.tui.terminal-image` once a supported API ships.

### [jolt#2614](https://github.com/jolt-lang/jolt/issues/2614) — clojure.core/find-protocol-method is missing

Open upstream. Jolt does not define `clojure.core/find-protocol-method`,
although it is a public var in Clojure 1.12 and is listed in Jolt's own
`ns-reference-core-public-names`; `find-protocol-impl` is an unsupported stub.
The pinned SCI branch calls it in `sci.impl.host-protocols`, so loading
`sci.core` on Jolt fails with `analyze/unresolved-symbol`. `kmet.app.jolt-compat`
installs a `protocol-dispatch`-backed shim before any `sci.core` require; drop
it once #2614 ships.
