# ATIF trajectory writer

Opt-in extension that writes a kmet run as an [ATIF](https://github.com/harbor-framework/harbor/blob/main/docs/ATIF.md) `trajectory.json` (schema `ATIF-v1.6`). The Harness Leaderboard's `HFCommunity` adapter collects `<logs>/trajectory.json` when a manifest names `"trajectory": "atif"`.

## Enabling it

Add the row to `~/.kmet/agent/patch.edn` (or `.kmet/patch.edn`):

```edn
{:rows [{:id :ext/atif
         :plugin :ext/atif
         :config {:path "/logs/agent/trajectory.json"
                  :agent-version "0.6.4"}}]}
```

`:path` is the output file; `:agent-version` (optional, default `dev`) lands in the ATIF `agent.version`. When the row is enabled, `--atif <path>` overrides `:path`.

Every event that changes the trajectory publishes the complete document atomically (temp file + rename), so a run cut short still leaves a valid JSON trail of the steps seen so far. The root `extra.partial` is `false`.

## Mapping

| kmet event | ATIF |
|---|---|
| `:message-start` (`:role :user`) | `source: "user"` step; text and image (data URI) content parts |
| `:message-end` (`:role :assistant`) | `source: "agent"` step with `message`, `reasoning_content` from `:thinking`, `tool_calls` from `:tool-calls`, `metrics` from `:usage`, `model_name` and `reasoning_effort` |
| `:tool-execution-end` | `observation.results` entry (`source_call_id`) on the step whose tool call matches `:tool-call-id` |
| all agent steps | `llm_call_count: 1`; `final_metrics` sums prompt/completion/cached tokens and USD cost |

The assistant message's tool calls, thinking, usage and timestamp come from the message map; the reasoning effort comes from the live extension context (`:thinking-level`).