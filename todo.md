# Todo

## pi 1.4–1.8 borrowings

- [x] **`--agent-dir`** — CLI form of `KMET_CODING_AGENT_DIR`; flag > env > default, works with package subcommands, and the TUI exit hint names a non-default directory.

- [x] **OSC 7577 program resume** — the TUI reports its resume command to supporting terminals, including `--agent-dir`, and clears it on quit.

- [x] **Fork a session whose source folder is gone** (audit 12) — resume/import (and startup `--session`) offer Continue/Fork/Cancel when a session's recorded cwd is missing; Fork copies into the current cwd with `fork-from`, leaving the original untouched.

- [x] **TUI fixes** (audit 12, in `../tui`) — HTML comments, GNU screen truecolor, `Input.setValue`, Shift+Backspace.

- [x] **TUI terminal restore on exit** (audit 12, in `../tui`) — `tui-start` installs a process-exit hook that clears color-scheme notifications, progress and the Kitty keyboard protocol, shows the cursor, then restores raw mode and closes the terminal; idempotent with the render loop's normal restore.

## For evaluation

- [ ] **Codemode `api()` / namespace discovery** (audit 9) — **evaluate**, not discarded. kmet's tool names are flat (direct MCP tools encode server/tool in a `mcp__<server>__<tool>` prefix); `tools/list` and `tools/describe` already cover script discovery, and audit 2 covers the `$ref` correctness gap. A TypeScript-signature renderer does not map to SCI. Revisit if MCP tools become individually exposed or codemode gains a namespace/macro model. See `docs/pi-alignment.md` § pi 1.4–1.8 audit.
