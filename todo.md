# Todo

## pi 1.4–1.8 borrowings

- [x] **`--agent-dir`** — CLI form of `KMET_CODING_AGENT_DIR`; flag > env > default, works with package subcommands, and the TUI exit hint names a non-default directory.

- [x] **OSC 7577 program resume** — the TUI reports its resume command to supporting terminals, including `--agent-dir`, and clears it on quit.

- [ ] **Small QoL batch** (audit 12) — fork a session whose source folder is gone; extension update changelogs; `blocked`/`blockedKind` for extension dialogs.
  - TUI fixes in `../tui`: terminal restore on exit, unclosed display math, CJK emphasis, HTML comments, wheel under overlay, Konsole Kitty IDs, GNU screen truecolor, `Input.setValue`, Shift+Backspace, `@-` autocomplete.

## For evaluation

- [ ] **Codemode `api()` / namespace discovery** (audit 9) — **evaluate**, not discarded. kmet's tool names are flat (direct MCP tools encode server/tool in a `mcp__<server>__<tool>` prefix); `tools/list` and `tools/describe` already cover script discovery, and audit 2 covers the `$ref` correctness gap. A TypeScript-signature renderer does not map to SCI. Revisit if MCP tools become individually exposed or codemode gains a namespace/macro model. See `docs/pi-alignment.md` § pi 1.4–1.8 audit.
