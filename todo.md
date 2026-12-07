# Todo

## pi 1.4–1.8 borrowings

- [ ] **Summary output limit** (audit 1) — `kmet.app.compaction.stage/summarization-max-tokens` still caps at `0.8 × reserve` and branch summaries at `min(4096, model.max-tokens)`. pi 1.4 (#9512) removed both caps; summary requests use the model's output limit. Update the compaction and branch-summary calls, `docs/pi-alignment.md` §8, and the tests.
- [ ] **Local `$ref` in tool discovery** (audit 2) — `kmet.app.tools.search/schema-text` and the codemode declaration path must follow local `$ref`s (`$defs`), URI-decode segments, JSON-Pointer-unescape (`~1`/`~0`), and treat malformed escapes as unknown. pi 1.8 (#11803).
- [ ] **Bash spill failure** (audit 3) — catch temp-file creation and `spit` failures in `kmet.app.tools.bash-executor/truncate-and-persist!`; surface `:full-output-error` in the result/details and the model-facing footer. pi 1.6.1 (#10585).
- [ ] **`appendUsage` extension API** (audit 5) — let extensions record usage not carried by session messages; the footer and session stats count it. pi 1.8 (#12654).
- [ ] **Reasoning-drop diagnostics and notice** (audit 10, investigate first) — add `:diagnostics` to `kmet.ai` assistant messages; parse OpenAI Responses/Codex and Anthropic `input_transformations` (drop `turn_boundary`); persist on the assistant entry; show a gated notice on `:message-end` (completed messages only) when the count rises over the previous response. Plan and caveats: `docs/pi-alignment.md` § pi 1.4–1.8 audit.
- [ ] **Small QoL batch** (audit 12) — `--agent-dir` (env var exists); fork a session whose source folder is gone; extension update changelogs; `blocked`/`blockedKind` for extension dialogs; OSC 7577 program resume.
  - TUI fixes in `../tui`: terminal restore on exit, unclosed display math, CJK emphasis, HTML comments, wheel under overlay, Konsole Kitty IDs, GNU screen truecolor, `Input.setValue`, Shift+Backspace, `@-` autocomplete.

## For evaluation

- [ ] **Codemode `api()` / namespace discovery** (audit 9) — **evaluate**, not discarded. kmet's tool names are flat (direct MCP tools encode server/tool in a `mcp__<server>__<tool>` prefix); `tools/list` and `tools/describe` already cover script discovery, and audit 2 covers the `$ref` correctness gap. A TypeScript-signature renderer does not map to SCI. Revisit if MCP tools become individually exposed or codemode gains a namespace/macro model. See `docs/pi-alignment.md` § pi 1.4–1.8 audit.
