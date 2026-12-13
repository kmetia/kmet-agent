# VCC extension

Deterministic context compaction (VCC) and the `session_recall` tool, kept
out of core as an opt-in bundled extension.

## Enable

Compose the row with `kmet plugins`, or add it to `patch.edn`:

```edn
{:rows [{:id :ext/vcc :plugin :ext/vcc}]}
```

When the extension is mounted, `:compactor/vcc` is available and the app uses
it instead of the LLM compactor. Remove the row to return to LLM summaries.

## Configuration

The row's `:config` holds the VCC settings (all optional):

```edn
{:rows [{:id :ext/vcc :plugin :ext/vcc
         :config {:smart-keep-tail true
                  :continue-after-threshold-compact true
                  :skip-for-providers []
                  :skip-custom-types [:tool-sources :eval-library]
                  :track-commands []
                  :debug false}}]}
```

- `:smart-keep-tail` (default `true`): grow a small default keep:1 tail to the
  largest user-turn tail under 25k tokens; an explicit `keep:N` is respected.
- `:continue-after-threshold-compact` (default `true`): continue the turn after
  a VCC threshold compaction instead of stopping.
- `:skip-for-providers` (default `[]`): provider ids for which VCC defers to
  the LLM compactor; matched case-insensitively.
- `:skip-custom-types` (default `[:tool-sources :eval-library]`):
  `custom_message` types left out of the summary input.
- `:track-commands` (default `[]`): command names/prefixes remembered in
  `[Tracked Commands]`.
- `:debug` (default `false`): write `pi-vcc-debug.json` in the agent dir.

## Contributions

- `session_recall` (deferred tool): search the live session, including entries
  dropped by compaction, and expand the summary's `#N` refs. A compaction
  auto-loads it.
- Eval source `:vcc` with `(vcc/session-recall ...)`: no args (recent), a
  params map, a query string, or a query plus keyword options.
