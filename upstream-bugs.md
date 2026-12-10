# upstream-bugs — reported upstream issues

Upstream issues tracked by kmet: open, or fixed upstream with a workaround or
compatibility note still in place.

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

### [jolt#2224](https://github.com/jolt-lang/jolt/issues/2224) — `jolt build --dynamic` crashes with optional natives

Reproduced on Windows amd64 with Jolt `v0.8.34-254-g38b3ea2a8`: the native
encoder passes `false` to the optional static-link check, which calls
`first` on it. kmet's [`dynamic-build-deps`](tasks/kmet/tasks/build_jolt.clj)
uses a build-only `-Sdeps` overlay to disable OpenSSL archive links instead
of forwarding `--dynamic`, keeping the runtime libraries optional.

Once kmet's minimum supported Jolt includes the fix, remove the overlay and
forward `--dynamic` to `jolt build` again.
