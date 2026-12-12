# Tessera Bench

A fair, repeatable comparison of coding agents on real tasks from this repository's own history.

## How a task is made (`mine_tasks.py`)

A commit on `main` that changed production code and tests in one Gradle module becomes a task:

- **Start:** the commit's parent.
- **Prompt:** the commit message (for VPS jobs this is the original request), trailers removed.
- **Hidden tests:** the test files the commit added or changed. They are copied in only after the agent stops,
  overwriting any test the agent edited.
- **Pass:** the verify command (`./gradlew :core:test --tests ...`) exits 0.

A candidate is kept only if the hidden tests **fail on the parent and pass on the commit**. Nobody writes answers by hand.

## How agents run (`run.py`)

| Agent | How | Cost source |
| --- | --- | --- |
| `claude-code` | `claude -p ... --output-format json` in a fresh workspace | `total_cost_usd` from its output |
| `codex` | `codex exec --full-auto --json` in a fresh workspace | tokens from its events (no USD) |
| `tessera` | Tessera VPS runner, evaluation mode (`evalOnly`: no push, no PR, no merge) | runner telemetry `estimatedUsd` |
| `tessera-spin` | Same as `tessera`, with `spinBreakerEnforce: true` (A/B for the spin breaker; failed self-dev jobs ran a median of 131 steps vs 55 for successful ones) | same |
| `noop`, `oracle` | harness checks: do nothing / apply the real fix. Expect 0% and 100%. | — |
| custom | any command template in `bench/agents.json` (`{workdir}`, `{prompt_file}`) | — |

A Tessera variant can also come from `bench/agents.json`: `{"tessera-x": {"kind": "tessera_vps", "spec": {...job spec fields...}}}`. The `spec` fields are merged into the job body, so any runner flag can be A/B tested on the same tasks; `report.py` then gives the paired McNemar p-value.

Every agent gets the same prompt template and time limit. Local agents get the base commit as a **one-commit repo with no
later history**, so the fix cannot be read from git.

Known difference: the Tessera runner clones the repository itself, so its worktree still has the full history. Its
prompt says not to read the answer; treat a Tessera win on a task whose fix is visible in `git log --all` with care.
Antigravity has no headless command line, so it is not run automatically; results can be added by hand as JSONL lines.

**Fair model choice:** to compare harnesses rather than models, bind Tessera's editor/architect to the same model the
other agent uses (for example the same Claude model as `BENCH_CLAUDE_MODEL`). A run with different models measures both.

## Reading the report (`report.py`)

- Pass rate with a **Wilson 95% interval**. With 10–20 tasks the interval is wide; that is the honest answer.
- **Cost per solved task** is the number that matters for "more efficient", not cost per attempt.
- **Paired McNemar test** per pair of agents on shared tasks: `p < 0.05` means the difference is unlikely to be luck.

## Running

- **GitHub:** Actions > Tessera Bench > Run workflow. Secrets: `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`,
  `TESSERA_VPS_URL`, `TESSERA_VPS_TOKEN`, `TESSERA_MODEL_BINDINGS` (JSON array, same shape the app sends:
  `[{"role":"worker","provider":"openrouter","model":"...","baseUrl":"https://openrouter.ai/api/v1","apiKey":"..."},
  {"role":"architect", ...same fields...}]`; roles are `worker` (writes code) and `architect` (plans and unblocks)). Optional variables: `BENCH_CLAUDE_MODEL`,
  `BENCH_CODEX_MODEL`. The summary page shows the table; raw JSONL is an artifact.
- **Local:** `python3 bench/run.py --agents claude-code --limit 3 --out /tmp/r.jsonl && python3 bench/report.py /tmp/r.jsonl`.

Each run spends real API money: about tasks × agents × the agent's cost per task.
