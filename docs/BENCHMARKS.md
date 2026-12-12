# Session Benchmarks

This ledger records real production runs exported from Tessera's **Session Benchmark & Savings Ledger** (Cockpit → **Benchmark & A/B** → **Copy Markdown**). Output is deterministic (fixed column order, `Locale.ROOT`, LF line endings).

## What the 30-job record does and does not show

- **Model:** not recorded. The ledger below has no model column, and this file does not say which model (or models)
  the 30 jobs ran on, although `SessionBenchmarkRecord` has a `primaryModel` field. Treat the costs as tied to an
  unknown model mix; they cannot be compared with another agent's costs on a named model.
- **`PR_OPENED` is not "tests passed".** It means the runner pushed a branch and opened a draft PR. It does not mean
  that hidden tests passed, that the PR was correct or that it was merged. The 80.0% figure below is a PR-opened rate,
  not a success rate.
- These are self-development jobs on different, uncontrolled prompts, with no other agent run on the same tasks, so
  they measure cost and telemetry, not how often Tessera solves a task compared with another harness.

For future records, a solved task is counted only as **verified = hidden tests passed**: the tests the original fix
added, copied in after the agent stopped, pass. `bench/run.py` writes that as the `verified` field of every record (JSON
lines under `bench/results/`), together with the model (`model`), the feature toggles (`config`, `toggles`) and how
the workspace was isolated (`isolation`); `bench/report.py` gives the verified rate with a Wilson 95% interval, cost per
solved task and a paired McNemar test. A ledger row that reports an outcome should add a `Verified` column with that
meaning, and a `Model` column (from `primaryModel`).

## 30-Job Telemetry Summary (Dec 9–10, 2026)

All 30 consecutive `FULL_STACK_DAG_NPU` self-development runs executed against `Suarez1907/Tessera` (including all 6 failed runs in totals):

| Metric | All 30 Jobs | `PR_OPENED` Only (24 Jobs) | `FAILED` Only (6 Jobs) |
| --- | --- | --- | --- |
| **Count / Share** | `30` (`100%`) | `24` (`80.0%`) | `6` (`20.0%`) |
| **Total Cost (USD)** | `$92.48` | `$69.74` | `$22.74` |
| **Mean / Median Cost (USD)** | `$3.08` / `$2.95` | `$2.91` / `$2.95` | `$3.79` / `$2.92` |
| **Mean / Median KV-Cache %** | `81.94%` / `81.63%` | `80.55%` / `80.23%` | `87.48%` / `90.89%` |
| **Peak KV-Cache %** | `94.70%` | `94.70%` | `93.59%` |
| **Mean / Peak Cost Savings %** | `71.54%` / `85.90%` | — | — |
| **Estimated Uncached Savings** | `$321.17` saved (vs `~$413.58` uncached) | — | — |
| **Median / Mean Duration** | `33.0 min` / `32.9 min` | — | — |
| **Fastest / Longest Duration** | `9.5 min` / `72.8 min` | `9.5 min` / `72.8 min` | `15.8 min` / `33.5 min` |
| **Median Steps** | `56.5` | `55.5` | `131.5` |

> Note: `job-1da92176204d` pushed its branch cleanly before hitting a transient GitHub HTTP 500 during PR creation (later merged as PR #162); it is still counted as `FAILED` above to preserve raw telemetry fidelity.

## Raw 30-Job Ledger

Exported via `BenchmarkMarkdownExporter.renderLedger(...)` (newest first):

| Job | Timestamp (ISO) | Repo | Branch | Mode | Elapsed (ms) | Steps | KV % | Cost (USD) | Savings % | Outcome |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| job-f00a61727d51 | 2026-12-10T18:33:38.342Z | Suarez1907/Tessera | feat/vps-f00a61727d51 | FULL_STACK_DAG_NPU | 2134880 | 43 | 71.44 | 2.320257 | 60.37 | PR_OPENED |
| job-192dcfd45ff7 | 2026-12-10T17:32:17.108Z | Suarez1907/Tessera | feat/vps-192dcfd45ff7 | FULL_STACK_DAG_NPU | 567626 | 58 | 82.69 | 3.614241 | 77.03 | PR_OPENED |
| job-1da92176204d | 2026-12-10T17:07:25.671Z | Suarez1907/Tessera | feat/vps-1da92176204d | FULL_STACK_DAG_NPU | 1122369 | 49 | 78.51 | 1.632508 | 57.40 | FAILED |
| job-0901daa413e5 | 2026-12-10T16:31:59.756Z | Suarez1907/Tessera | feat/vps-0901daa413e5 | FULL_STACK_DAG_NPU | 1440749 | 51 | 69.98 | 3.005497 | 64.94 | PR_OPENED |
| job-4817f7921afb | 2026-12-10T15:59:58.882Z | Suarez1907/Tessera | feat/vps-4817f7921afb | FULL_STACK_DAG_NPU | 2165848 | 55 | 78.74 | 2.456178 | 67.65 | PR_OPENED |
| job-9b10209fe6a3 | 2026-12-10T15:12:52.542Z | Suarez1907/Tessera | feat/vps-9b10209fe6a3 | FULL_STACK_DAG_NPU | 1382999 | 120 | 90.78 | 4.671021 | 83.35 | PR_OPENED |
| job-d1157f504620 | 2026-12-10T14:47:51.641Z | Suarez1907/Tessera | feat/vps-d1157f504620 | FULL_STACK_DAG_NPU | 1946268 | 3 | 78.14 | 1.084560 | 62.62 | FAILED |
| job-f74b682c91d8 | 2026-12-10T14:02:30.345Z | Suarez1907/Tessera | feat/vps-f74b682c91d8 | FULL_STACK_DAG_NPU | 1525975 | 75 | 84.75 | 5.304222 | 77.59 | PR_OPENED |
| job-bdcf2ed9a285 | 2026-12-10T13:27:49.938Z | Suarez1907/Tessera | feat/vps-bdcf2ed9a285 | FULL_STACK_DAG_NPU | 4367802 | 98 | 90.10 | 3.331665 | 81.42 | PR_OPENED |
| job-5c94ff5b8c26 | 2026-12-10T11:22:12.296Z | Suarez1907/Tessera | feat/vps-5c94ff5b8c26 | FULL_STACK_DAG_NPU | 1091128 | 23 | 70.25 | 0.830863 | 57.41 | PR_OPENED |
| job-4b647353843d | 2026-12-10T11:04:30.001Z | Suarez1907/Tessera | feat/vps-4b647353843d | FULL_STACK_DAG_NPU | 2091216 | 34 | 72.77 | 1.324491 | 56.08 | PR_OPENED |
| job-8978a86fc2e4 | 2026-12-10T09:54:37.221Z | Suarez1907/Tessera | feat/vps-8978a86fc2e4 | FULL_STACK_DAG_NPU | 2236712 | 123 | 86.61 | 3.949186 | 78.62 | PR_OPENED |
| job-f0dd4c0a4005 | 2026-12-10T08:52:57.873Z | Suarez1907/Tessera | feat/vps-f0dd4c0a4005 | FULL_STACK_DAG_NPU | 1521906 | 50 | 70.93 | 1.933880 | 61.63 | PR_OPENED |
| job-be5cb777ad2e | 2026-12-10T08:12:51.556Z | Suarez1907/Tessera | feat/vps-be5cb777ad2e | FULL_STACK_DAG_NPU | 2511583 | 52 | 78.68 | 2.734907 | 68.07 | PR_OPENED |
| job-76a8dc4cbc4a | 2026-12-10T07:01:39.699Z | Suarez1907/Tessera | feat/vps-76a8dc4cbc4a | FULL_STACK_DAG_NPU | 2198180 | 37 | 78.13 | 1.644532 | 58.99 | PR_OPENED |
| job-4bf405a23b7c | 2026-12-10T06:09:40.507Z | Suarez1907/Tessera | feat/vps-4bf405a23b7c | FULL_STACK_DAG_NPU | 804196 | 40 | 70.82 | 4.150160 | 63.77 | PR_OPENED |
| job-1a01ea3486b6 | 2026-12-10T04:25:29.468Z | Suarez1907/Tessera | feat/vps-1a01ea3486b6 | FULL_STACK_DAG_NPU | 1796135 | 145 | 90.95 | 7.338155 | 82.61 | FAILED |
| job-0f79412a7a34 | 2026-12-10T03:06:08.580Z | Suarez1907/Tessera | feat/vps-0f79412a7a34 | FULL_STACK_DAG_NPU | 2011449 | 155 | 90.82 | 6.837836 | 82.08 | FAILED |
| job-9b4850d74d8f | 2026-12-10T02:28:53.371Z | Suarez1907/Tessera | feat/vps-9b4850d74d8f | FULL_STACK_DAG_NPU | 947177 | 152 | 92.85 | 3.259854 | 85.90 | FAILED |
| job-fd82f74ae081 | 2026-12-09T19:59:48.507Z | Suarez1907/Tessera | feat/vps-fd82f74ae081 | FULL_STACK_DAG_NPU | 1411093 | 40 | 70.54 | 0.656472 | 58.01 | PR_OPENED |
| job-005750d8e71a | 2026-12-09T18:23:58.327Z | Suarez1907/Tessera | feat/vps-005750d8e71a | FULL_STACK_DAG_NPU | 1930594 | 118 | 93.59 | 2.589328 | 80.87 | FAILED |
| job-8069a7652fda | 2026-12-09T17:01:18.400Z | Suarez1907/Tessera | feat/vps-8069a7652fda | FULL_STACK_DAG_NPU | 2021379 | 57 | 79.88 | 4.800868 | 70.79 | PR_OPENED |
| job-0a6578647e41 | 2026-12-09T16:10:33.873Z | Suarez1907/Tessera | feat/vps-0a6578647e41 | FULL_STACK_DAG_NPU | 2570210 | 56 | 84.45 | 3.972878 | 73.55 | PR_OPENED |
| job-43ad293ad7e1 | 2026-12-09T15:13:56.943Z | Suarez1907/Tessera | feat/vps-43ad293ad7e1 | FULL_STACK_DAG_NPU | 3310605 | 137 | 92.29 | 2.894868 | 83.17 | PR_OPENED |
| job-20a797601b10 | 2026-12-09T12:53:48.656Z | Suarez1907/Tessera | feat/vps-20a797601b10 | FULL_STACK_DAG_NPU | 1794925 | 74 | 80.58 | 2.247296 | 71.76 | PR_OPENED |
| job-c7101a29f7e1 | 2026-12-09T12:03:50.523Z | Suarez1907/Tessera | feat/vps-c7101a29f7e1 | FULL_STACK_DAG_NPU | 1377986 | 46 | 69.93 | 1.741759 | 63.96 | PR_OPENED |
| job-0cd7096ac702 | 2026-12-09T11:17:21.047Z | Suarez1907/Tessera | feat/vps-0cd7096ac702 | FULL_STACK_DAG_NPU | 2525710 | 75 | 87.75 | 3.444343 | 81.17 | PR_OPENED |
| job-f8255732ffe3 | 2026-12-09T10:21:41.509Z | Suarez1907/Tessera | feat/vps-f8255732ffe3 | FULL_STACK_DAG_NPU | 2586385 | 148 | 87.82 | 3.162322 | 81.07 | PR_OPENED |
| job-4e9376827443 | 2026-12-09T03:49:14.461Z | Suarez1907/Tessera | feat/vps-4e9376827443 | FULL_STACK_DAG_NPU | 2759622 | 150 | 88.70 | 5.476642 | 82.84 | PR_OPENED |
| job-00d36c0bcfbc | 2026-12-09T02:57:15.664Z | Suarez1907/Tessera | feat/vps-00d36c0bcfbc | FULL_STACK_DAG_NPU | 3012023 | 49 | 94.70 | 0.073520 | 0.00 | PR_OPENED |

## Recording Contract

At the end of each VPS job (success or `HARD_STOP`), `:vps-runner` emits a `benchmark_summary` SSE event matching `com.suarez.coder.benchmark.SessionBenchmarkRecord`:

`jobId`, `timestampIso`, `repo`, `branch`, `executionMode` (`SINGLE_MODEL` / `FULL_STACK_DAG_NPU` / `COUNCIL`), `npuEnabled`, `dagEnabled`, `architectEnabled`, `primaryModel`, `elapsedMs`, `totalSteps`, `firstGreenTestTurn`, `inputTokens`, `cachedInputTokens`, `outputTokens`, `kvCacheHitPct`, `rtkBytesSaved`, `dedupHits`, `actualCostUsd`, `uncachedBaselineUsd`, `costSavingsPct`, `prUrl`, `outcome` (`PR_OPENED` / `HARD_STOP` / `FAILED`).

- `kvCacheHitPct = cachedInputTokens / inputTokens × 100` (clamped `0..100`).
- `uncachedBaselineUsd`: baseline assuming all input tokens were billed at full uncached rates.
- `costSavingsPct = (uncachedBaselineUsd − actualCostUsd) / uncachedBaselineUsd × 100`.
- `rtkBytesSaved`: real UTF-8 bytes trimmed by RTK output compression before reaching the model.
- `dedupHits`: duplicate read/search calls eliminated by session deduplication.
- The immutable job-start KV-cache system prefix is never mutated; benchmark logging is strictly read-only telemetry.

## A/B Delta Rule

`Δ % = (B − A) / |A| × 100`

- `A = 0, B = 0` → `0.00%`
- `A = 0, B ≠ 0` → `N/A` (never emits `Infinity`/`NaN`)
- Negative delta indicates improvement (shorter duration, fewer tokens, lower cost).

## Single-Run & A/B Exports

- **Single run:** Select 1 record in Cockpit → **Copy Markdown** → `# Session Benchmark — <jobId>`.
- **A/B compare:** Select 2 records (`A` = first selected) → `# Session Benchmark — A vs B` with a 5-metric delta table (`Elapsed (ms)`, `Steps`, `Input tokens`, `Output tokens`, `Cost (USD)`).
- **JSON export:** `BenchmarkMarkdownExporter.toJson(record)` / `toJson(records)` outputs lossless, alphabetically sorted JSON.
