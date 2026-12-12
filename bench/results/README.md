# Bench results

`bench/run.py` appends one JSON object per line (JSONL) here, by default to `results.jsonl`. **Results should be
committed** (raw JSONL, plus the `report.py` Markdown if you like), so every claim can be traced to the records behind
it. Use one file per run or campaign, e.g. `2026-12-12-tessera-ablation.jsonl`, via `--out`.

Record fields (schema_version 2; `sort_keys` order, UTF-8):

| Field | Meaning |
| --- | --- |
| `agent`, `config`, `toggles` | agent name; agent + feature toggles, e.g. `tessera[npu=off]`; the toggles as `{name: bool}` |
| `task`, `difficulty`, `prompt_complete` | task id from `bench/tasks`; 1–3; whether the task had a full description |
| `verified` | **the hidden tests passed** after the agent stopped. The only success measure (`passed` is the same value, kept for older readers) |
| `cost_usd`, `input_tokens`, `output_tokens`, `cached_tokens`, `turns`, `seconds` | what the run used |
| `model` | the model: `BENCH_*_MODEL` for CLI agents (null = the CLI's default, not recorded), role/provider/model of `TESSERA_MODEL_BINDINGS` for Tessera (no keys) |
| `isolation` | `one-commit` (base tree only, no history) or `full-history` (Tessera run with `--allow-history-leak`) |
| `toggles_unmapped` | Tessera toggles sent only in the job's `features` object (no dedicated runner field) |
| `error`, `agent_exit`, `log_tail`, `verify_tail`, `job_id`, `harness_commit`, `at` | diagnostics |

Never put hand-made or edited numbers here. The only synthetic records in the repository are the unit-test fixture in
`bench/tests/fixtures/`, marked `"synthetic": true`.
