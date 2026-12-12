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
| `claude-code` | `claude -p ... --output-format json` in a fresh workspace (needs a Claude model: Anthropic key, or Bedrock with Claude enabled) | `total_cost_usd` from its output |
| `codex` | `codex exec --json` in a fresh workspace; on Amazon Bedrock when `AWS_BEARER_TOKEN_BEDROCK` is set, else on Azure OpenAI when `AZURE_OPENAI_BASE_URL` is set (Codex needs the Responses API, so Gemini/Qwen/NIM cannot drive it) | tokens, priced by `BENCH_CODEX_PRICE` |
| `gemini-cli` | Google's Gemini CLI (`gemini -p ... --yolo -o json`), the scriptable sibling of Antigravity | tokens, priced by `BENCH_GEMINI_PRICE` |
| `tessera` | Tessera VPS runner, evaluation mode (`evalOnly`: no push, no PR, no merge) | runner telemetry `estimatedUsd` |
| `tessera-nocritic` | Same as `tessera`, without the adversarial critic review before the result | same |
| `tessera-noarchitect` | Same as `tessera`, with the `architect` binding removed (one model plans and edits) | same |
| `tessera-swarm` | Same as `tessera`, with the parallel swarm DAG on | same |
| `tessera-mutation` | Same as `tessera`, with the mutation-score gate on | same |
| `tessera-spin` | Same as `tessera`, with `spinBreakerEnforce: true` (A/B for the spin breaker; failed self-dev jobs ran a median of 131 steps vs 55 for successful ones) | same |
| `noop`, `oracle` | harness checks: do nothing / apply the real fix. Expect 0% and 100%. | — |
| custom | any command template in `bench/agents.json` (`{workdir}`, `{prompt_file}`) | — |

A Tessera variant can also come from `bench/agents.json`: `{"tessera-x": {"kind": "tessera_vps", "spec": {...job spec fields...}}}`. The `spec` fields are merged into the job body, so any runner flag can be A/B tested on the same tasks; `report.py` then gives the paired McNemar p-value.

Every agent gets the same prompt template and time limit. Local agents get the base commit as a **one-commit repo with no
later history**, so the fix cannot be read from git.

The Tessera runner clones the repository itself; in evaluation mode it turns the worktree into a standalone
one-commit repository before the agent starts, so it sees no later history either. The hidden tests travel with the
job (`evalFiles`) and are written just before the verify command.

**Prompts:** most commits on this repository carry a one-line title (some truncated at 111 characters), not the
original request. Each prompt therefore adds the hidden test names that must pass and the interface the tests call
(signatures only, bodies omitted), as SWE-bench Pro does. `mine_tasks.py --refresh-prompts` rebuilds them.
Antigravity has no headless command line, so it is not run automatically; results can be added by hand as JSONL lines.

**Fair model choice:** to compare harnesses rather than models, bind Tessera's `worker` to the same model the other
agent uses: the same Gemini model as `BENCH_GEMINI_MODEL` against `gemini-cli` (Tessera reaches Gemini through its
OpenAI-compatible endpoint), or the same Azure deployment against `codex`. A run with different models measures both.

`*_PRICE` variables are `input,output,cached` USD per 1M tokens, for agents that report tokens but not money.
`BENCH_TESSERA_PRICE` re-prices Tessera's token telemetry with the same list, so both sides of a same-model
comparison are priced alike (the runner's own table may not know every Bedrock or Azure model).

## Reading the report (`report.py`)

- Pass rate with a **Wilson 95% interval**. The set has 68 validated tasks (28 `core`, 40 `vps-runner`; difficulty 1/2/3: 16/23/29). With a `limit` of 10–20 the interval is wide; that is the honest answer.
- **Cost per solved task** is the number that matters for "more efficient", not cost per attempt.
- **Paired McNemar test** per pair of agents on shared tasks: `p < 0.05` means the difference is unlikely to be luck.

## Running

- **GitHub:** Actions > Tessera Bench > Run workflow. Only the secrets of the agents you pick are needed:
  - `tessera`: `TESSERA_VPS_URL`, `TESSERA_VPS_TOKEN`, `TESSERA_MODEL_BINDINGS` (JSON array, same shape the app sends:
    `[{"role":"worker","provider":"gemini","model":"...","baseUrl":"https://generativelanguage.googleapis.com/v1beta/openai","apiKey":"..."},
    {"role":"architect", ...same fields...}]`; roles are `worker` (writes code) and `architect` (plans and unblocks)).
  - `gemini-cli`: `GEMINI_API_KEY`; variables `BENCH_GEMINI_MODEL`, `BENCH_GEMINI_PRICE`.
  - `codex` on Bedrock: `AWS_BEARER_TOKEN_BEDROCK` (a Bedrock API key); variables `AWS_REGION`,
    `BENCH_CODEX_MODEL` (an `openai.*` model ID), `BENCH_CODEX_PRICE`. Tessera on the same model:
    `"provider":"openai","baseUrl":"https://bedrock-mantle.<region>.api.aws/openai/v1","apiKey":"<Bedrock API key>"`.
  - `codex` on Azure: `AZURE_OPENAI_BASE_URL` (`https://<resource>.openai.azure.com/openai/v1`), `AZURE_OPENAI_API_KEY`;
    variables `BENCH_CODEX_MODEL` (the deployment name), `BENCH_CODEX_PRICE`. Or `OPENAI_API_KEY` without Azure.
  - `claude-code`: `ANTHROPIC_API_KEY`; variable `BENCH_CLAUDE_MODEL`.

  The summary page shows the table; raw JSONL is an artifact.
- **Local:** `python3 bench/run.py --agents claude-code --limit 3 --out /tmp/r.jsonl && python3 bench/report.py /tmp/r.jsonl`.

Each run spends real API money: about tasks × agents × the agent's cost per task.

### Which layers earn their cost

Each `tessera-*` variant differs from `tessera` in one switch. Run it next to `tessera` on the same tasks
(for example `agents=tessera,tessera-nocritic`) and compare solved / total and cost per solved task in the report.
A layer that costs more without solving more is a candidate to switch off by default.

The phone-side NPU hints cannot be measured here: the benchmark talks to the VPS directly, so jobs never carry them.
They need an on-device A/B, which the app's Benchmark & A/B screen records.

### Cascade (cheap model first, stronger model only when needed)

Add `escalation` bindings to `TESSERA_MODEL_BINDINGS`, cheapest first. The worker starts on the `worker` model;
after `cascadeAfterFailures` (default 3) failed verifications in a row, or when the spin breaker would stop the
job, it moves up one tier. Without `escalation` bindings nothing changes.

```json
[{"role":"worker","provider":"openai","model":"CHEAP_MODEL","baseUrl":"...","apiKey":"..."},
 {"role":"escalation","provider":"openai","model":"STRONG_MODEL","baseUrl":"...","apiKey":"..."}]
```

To test the review's main claim, run the cascade (`tessera` with these bindings) against a competitor that uses
only the strong model, and compare solved / total and cost per solved task. In the app, the same tiers come from
Settings > "Yükseltme modeli" (comma separated).
