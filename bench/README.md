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

**The answer is on GitHub too.** This repository is public, and two measured runs found the fix commit there and
copied it. In evaluation mode the agent's commands therefore reach package registries only (npm, PyPI, crates.io,
pub.dev, RubyGems). Go's module proxy stays closed because it serves any public repository; `TESSERA_EVAL_NETWORK=1` on
the runner opens everything, for tasks that cannot be built otherwise. Local agents keep the network: search their logs
for `github.com` before you count a pass.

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

## Results: twelve tasks, December 2026

One run per task and row: Kiro's on Dec 19, all others on Dec 22 and 23. Every agent got the same prompt and was judged by the
same hidden tests, on one VPS with 4 cores that also runs the live service. The time is the agent's own work, without the hidden
tests. Costs are list prices, recomputed from the token counts; Kiro reports none.

| Agent | Model | Solved | Time | Cost |
| --- | --- | --- | --- | --- |
| **All twelve tasks** | | | | |
| Kiro | Claude Sonnet 5.5 | 8/12 | 4,874 s | - |
| Tessera, core loop | Amazon Ergo | 8/12 | 6,667 s | $6.90 |
| Tessera, core loop | Qwen4-35B-A3B | 8/12 | 8,779 s | $0.09 |
| Tessera, `minimal` loop | Amazon Ergo | 8/12 | 11,102 s | $9.00 |
| Tessera, core loop | DeepSeek-V4.1-Flash | 7/12 | 18,691 s | $0.78 |
| **The six tasks that every agent ran** | | | | |
| Kiro | Claude Sonnet 5.5 | 6/6 | 669 s | - |
| Tessera, core loop | Amazon Ergo | 6/6 | 1,702 s | $1.89 |
| Tessera, core loop | Qwen4-35B-A3B | 6/6 | 2,586 s | $0.02 |
| Tessera, `wheel` loop (the former default) | Amazon Ergo | 5/6 | 3,159 s | $3.78 |
| Tessera, core loop | DeepSeek-V4.1-Flash | 6/6 | 4,249 s | $0.20 |
| Tessera, `minimal` loop | DeepSeek-V4.1-Flash | 6/6 | 4,602 s | $0.18 |
| Tessera, `minimal` loop | Amazon Ergo | 6/6 | 5,852 s | $3.61 |
| Claude Code | Amazon Ergo | 6/6 | 7,574 s | $4.26 |

A second run of two rows on these six tasks came out close to the first: the core loop on Ergo took 1,685 s and $1.66, the
`minimal` loop 5,566 s and $3.26, both with 6 of 6.

Seconds per task, with an F where the hidden tests failed:

| Task | Kiro | Core, Ergo | Core, Qwen4 | Core, DeepSeek | `minimal`, Ergo | Claude Code, Ergo |
| --- | --- | --- | --- | --- | --- | --- |
| core-31109f50f8 | F 1,072 | F 1,844 | F 2,038 | F 3,058 | F 686 | |
| core-3412690193 | 63 | 109 | 194 | 382 | 840 | 728 |
| core-452e7bc8dd | 334 | 472 | 418 | 727 | 1,023 | 724 |
| core-6d6faae611 | F 335 | F 388 | F 413 | F 1,094 | F 1,660 | |
| core-976fe4158f | 43 | 189 | 408 | 393 | 893 | 2,043 |
| core-aa40a9a0a1 | F 306 | F 394 | F 640 | F 2,140 | F 464 | |
| vps-runner-1f7bdf55dc | 60 | 225 | 279 | 332 | 482 | 342 |
| vps-runner-2168a903a6 | 588 | 1,247 | 1,588 | 2,775 | 972 | 1,544 |
| vps-runner-73ee32d873 | 104 | 522 | 941 | 1,502 | 1,119 | 1,971 |
| vps-runner-a9cfac4f14 | 1,415 | 525 | 949 | F 3,600 | 755 | 510 |
| vps-runner-aa3bef3d52 | F 489 | F 567 | F 565 | F 1,775 | F 713 | |
| vps-runner-c7b39ffc75 | 65 | 185 | 346 | 913 | 1,495 | 1,766 |

What these numbers do not say:

- **Who solves more.** 8 of 12 means 39-86% with 95% confidence, and a second run of the same agent changes one or two tasks:
  the core on Ergo lost vps-runner-a9cfac4f14 in one of two runs, the `minimal` loop solved core-aa40a9a0a1 in one of two. The core
  is faster and cheaper than the other loops; a better success rate is not shown.
- **What Claude Code does with Claude.** It is made for Claude models. Here it ran on Ergo through a proxy that translates the API.
- **How fast DeepSeek and Qwen4 can be.** Both ran on AMD Token Lab, which was often busy.
- **The four tasks that nearly every run failed.** core-31109f50f8, core-6d6faae611, core-aa40a9a0a1 and vps-runner-aa3bef3d52 hinge on details that the
  prompt does not give.

One pass of the `minimal` loop on core-aa40a9a0a1 counts as failed: it had copied the fix from GitHub, which evaluation jobs cannot
reach any more.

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
- **Core set, three times each:** `python3 bench/run.py --agents claude-code --set bench/sets/core30.txt --repeat 3 --out /tmp/r.jsonl` (each line carries `run_index`, 1..N). Check that every task's prompt carries the literals its hidden tests assert: `python3 bench/mine_tasks.py --check-prompt-gaps`.

Each run spends real API money: about tasks × agents × the agent's cost per task.

### Rust (Cargo) tasks from another repository

The 68 tasks above are all Kotlin/Gradle. Tessera also works on Rust repositories, so `mine_tasks.py --lang rust` mines
tasks from a Cargo workspace the same way: a commit that changed `<crate>/src/**/*.rs` and integration tests in
`<crate>/tests/*.rs` becomes a task, the hidden tests are those test files, the verify command is
`cargo test --manifest-path <crate>/Cargo.toml --test <name> -q`, and a task is kept only if the hidden tests fail on
the parent and pass on the commit. The prompt lists the `#[test]` functions that must pass and the new `pub` items the
tests call (signatures and public fields only, bodies omitted). Tests inside `#[cfg(test)]` modules of source files
cannot be hidden from the agent, so those commits are skipped.

```bash
# Mine (a shared target dir makes validation much faster)
CARGO_TARGET_DIR=/tmp/rust-target python3 bench/mine_tasks.py --lang rust --repo ../my-rust-repo \
    --repo-name owner/my-rust-repo --module backend/crates/my-crate --max 10 --out ~/bench-private/my-rust-repo
# Harness check, then real agents; --repo must point at a clone of the task repository
python3 bench/run.py --repo ../my-rust-repo --tasks ~/bench-private/my-rust-repo --agents noop,oracle --out /tmp/rust.jsonl
python3 bench/report.py /tmp/rust.jsonl
```

Tasks mined from a **private** repository contain its commit messages, test names and signatures. Keep them outside
this public repository (as `--out` above does) and never commit them here. Checked on a private Rust workspace:
3 tasks mined and validated, `noop` 0/3 and `oracle` 3/3.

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
