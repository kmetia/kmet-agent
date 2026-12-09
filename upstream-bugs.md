# upstream-bugs — reported upstream issues

Upstream issues tracked by kmet: open, or fixed upstream with a workaround or
compatibility note still in place.

The latest `babashka.process` release is v0.6.26 (tag `cb3db75`, released to
Clojars 2026-11-30); it adds `babashka.process/pid` and `destroy-tree`'s
`{:force true}`. bb 1.13.231 and Jolt v0.8.33+ vendor it; the installed Jolt
`v0.8.34-148-g4468a4989` has both. Last checked on 2026-12-09 with that build
(Linux).

The latest tagged release is
[Jolt v0.8.34](https://github.com/jolt-lang/jolt/releases/tag/v0.8.34)
(2026-12-06). It adds the JSON string fast path and the zip filesystem; the
unix-domain sockets and NIO socket channels arrived in v0.8.32 (#1911). The
`:jolt/min-version` floor in [`deps.edn`](deps.edn) and
[`jolt/deps.edn`](jolt/deps.edn) is `0.8.34`, so
`kmet.app.modes.server-unix/available?` passes on every supported Jolt and
`open` binds a socket. The capability probe still covers babashka/JVM hosts.

kmet pins `jolt-lang/http-client` at the
[v0.1.13 tag](https://github.com/jolt-lang/http-client/releases/tag/v0.1.13)
(`4763b46`, 2026-12-06), ten commits past v0.1.9: SSE (`:as :stream`,
PR #50), the WebSocket UTF-8 split fix (PR #52), and the jolt-crypto bumps
to 0.5.0 (v0.1.12, `d3572c3`) and 0.6.0 (v0.1.13; the zlib deflate fallback,
so the native candidates are OpenSSL 3-only). v0.1.13 is a tag only; v0.1.12
is the latest GitHub release. There are no open tickets.

## Fixed and released, bundled copies lag

### [babashka/process#188](https://github.com/babashka/process/issues/188) — public `pid` accessor

Closed by [PR #191](https://github.com/babashka/process/pull/191) (merged
2026-11-27, master `d75a595`) and released in v0.6.26 as the
`babashka.process/pid` function. Process maps still expose only the
underlying `:proc` object, so `kmet.host.process/process-pid` is the
host-side workaround because `(.pid (:proc p))` is not callable from SCI
extension contexts. The helper remains as the SCI-safe accessor: the latest
hosts have v0.6.26 (bb 1.13.231, Jolt v0.8.33+; the Jolt v0.8.32 release
predates the bump), but kmet's bb floor (1.13.229) does not, and the accessor
is still not SCI-callable.

### [babashka/process#190](https://github.com/babashka/process/issues/190) — `:force` option for `destroy-tree`

Closed by [PR #194](https://github.com/babashka/process/pull/194) (merged
2026-11-27, master `3a33686`) and released in v0.6.26. `destroy-tree` only
sent graceful `.destroy` to the process and its `ProcessHandle` descendants;
`:force` sends a forced kill. Kmet's `kill-process-tree!` keeps the
forced/group-kill path for cancellation — it also catches background jobs
reparented outside the ppid tree — but the upstream `:force` option is now
available on bb 1.13.231 and Jolt v0.8.33+.

## Fixed upstream, workaround dropped

### [jolt#1967](https://github.com/jolt-lang/jolt/issues/1967) — `System/console` is always nil on Windows

Closed as completed on 2026-11-30 by
[PR #1969](https://github.com/jolt-lang/jolt/pull/1969) (merge `921af941`),
which answers the Windows branch through `GetConsoleMode` (`cf4b255b9`).
Jolt's `System/console` has matched the JVM on POSIX since v0.8.28 (commit
`8ea23e22`); the Windows fix shipped in v0.8.33, so every supported Jolt
answers it. Kmet's Jolt/Windows shim was dropped with the fix.

## Live issues

### [jolt#1031](https://github.com/jolt-lang/jolt/issues/1031) — SCI host protocols on Jolt (`IVar/getRawRoot`)

Still blocked on [babashka/sci#1093](https://github.com/babashka/sci/pull/1093);
[yogthos/sci#2](https://github.com/yogthos/sci/pull/2), the CI fix for that PR,
is also open. Jolt v0.8.34, the installed build and upstream `main` all
vendor SCI at `32d62a5`.

On the installed Jolt, a SCI `defrecord` implementing a copied host
protocol still fails with `IVar/getRawRoot` when run against `32d62a5`.
With kmet's SCI pin (`1295142`, the #1093 branch), the same record loads and
host-side protocol dispatch works. Keep the pin in `jolt/deps.edn` and
`modules/app/deps.edn` until Jolt releases the fix. This affects the `:sci`
loader fallback; shipped extensions declare `:jolt` and use the native
loader on Jolt.
