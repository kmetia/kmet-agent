# upstream-bugs — reported upstream issues

Upstream issues tracked by kmet: open, or fixed upstream with a workaround still
in place.

The latest `babashka.process` release is v0.6.26 (2026-11-30); the installed
bb 1.13.230 and Jolt v0.8.32 both vendor a build without `pid` or `:force`.
Last checked on 2026-11-30 with the installed Jolt `v0.8.32-21-g1df34413`
(Linux).

The latest tagged release is
[Jolt v0.8.32](https://github.com/jolt-lang/jolt/releases/tag/v0.8.32)
(2026-11-30). It adds unix-domain sockets and NIO socket channels (#1911):
`kmet.app.modes.server-unix/available?` passes on the installed build and
`open` binds a socket. The `:jolt/min-version` floor in [`deps.edn`](deps.edn)
and [`jolt/deps.edn`](jolt/deps.edn) is still `0.8.28`; a Jolt build before
0.8.32 still falls back to TCP loopback for `--socket`.

kmet pins `jolt-lang/http-client` at the
[v0.1.11 tag](https://github.com/jolt-lang/http-client/releases/tag/v0.1.11)
(`abd0919`, 2026-11-27), six commits past v0.1.9: SSE (`:as :stream`,
PR #50) and the WebSocket UTF-8 split fix (PR #52). There are no open
tickets.

## Fixed and released, bundled copies lag

### [babashka/process#188](https://github.com/babashka/process/issues/188) — public `pid` accessor

Closed by [PR #191](https://github.com/babashka/process/pull/191) (merged
2026-11-27, master `d75a595`) and released in v0.6.26. `babashka.process`
process maps exposed only the underlying `:proc` object, so
`kmet.libs.process/process-pid` is the host-side workaround because
`(.pid (:proc p))` is not callable from SCI extension contexts. The helper
stays until bb and Jolt vendor v0.6.26: bb 1.13.230 and Jolt v0.8.32 (process
at `43bdd65`, 2026-04-25) still expose no `:pid`.

### [babashka/process#190](https://github.com/babashka/process/issues/190) — `:force` option for `destroy-tree`

Closed by [PR #194](https://github.com/babashka/process/pull/194) (merged
2026-11-27, master `3a33686`) and released in v0.6.26. `destroy-tree` only
sent graceful `.destroy` to the process and its `ProcessHandle` descendants;
`:force` sends a forced kill. Kmet's `kill-process-tree!` keeps the
forced/group-kill path for cancellation and for the hosts whose bundled
process predates v0.6.26; the common force-tree case can use the upstream
option once bb and Jolt bundle it.

## Live issues

### [jolt#1967](https://github.com/jolt-lang/jolt/issues/1967) — `System/console` is always nil on Windows

Open (Backlog) since 2026-11-30. Jolt's `System/console` matches the JVM on
POSIX from v0.8.28 (commit `8ea23e22`): non-nil only when stdin and stdout are
both terminals. On Windows it still answers nil because `jolt-c-isatty` is
disabled there and `system-console` checks it unconditionally.

`kmet.app.libs.host/stdout-tty?` uses `System/console` on bb, the JVM and Jolt
POSIX, and falls back to the `kmet.app.libs.host-native` shim only for Jolt on
Windows (`GetStdHandle` + `GetConsoleMode`). Delete the shim and its
`host-backend-namespaces` exemption once #1967 is fixed in a released Jolt.

### [jolt#1031](https://github.com/jolt-lang/jolt/issues/1031) — SCI host protocols on Jolt (`IVar/getRawRoot`)

Still blocked on [babashka/sci#1093](https://github.com/babashka/sci/pull/1093);
[yogthos/sci#2](https://github.com/yogthos/sci/pull/2), the CI fix for that PR,
is also open. Jolt v0.8.32, the installed build and upstream `main` all
vendor SCI at `32d62a5`.

On the installed Jolt, a SCI `defrecord` implementing a copied host
protocol still fails with `IVar/getRawRoot` when run against `32d62a5`.
With kmet's SCI pin (`1295142`, the #1093 branch), the same record loads and
host-side protocol dispatch works. Keep the pin in `jolt/deps.edn` and
`modules/app/deps.edn` until Jolt releases the fix. This affects the `:sci`
loader fallback; shipped extensions declare `:jolt` and use the native
loader on Jolt.
