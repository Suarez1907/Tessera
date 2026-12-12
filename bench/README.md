# Tessera Bench

A fair, repeatable comparison of coding agents on real tasks from this repository's own history.

## How a task is made (`mine_tasks.py`)

A commit on `main` that changed production code and tests in one Gradle module becomes a task:

- **Start:** the commit's parent.
- **Prompt:** the full task description, never a cut subject: the whole commit message with trailer lines
  (`Co-Authored-By:`, `Claude-Session:`, `Signed-off-by:` ...) and tool footers removed, at most 6000 characters, cut
  only at a word boundary with `…`. The VPS runner commits as `feat(vps): ` + the first prompt line cut to 100
  characters, with no body; for such a commit `--github-prs` uses the merged PR's title and body instead, minus the
  runner's report sections (diff stat, gates, self-review), which describe the solution rather than the request.
  If no full description can be found the task gets `prompt_complete: false` and `run.py` skips it unless
  `--include-incomplete-prompts` is given. `--repair bench/tasks` rebuilds the prompts of existing task files from
  local git history (and PRs with `--github-prs`) and leaves every other field unchanged.
- **Hidden tests:** the test files the commit added or changed. They are copied in only after the agent stops,
  overwriting any test the agent edited.
- **Pass:** the verify command (`./gradlew :core:test --tests ...`) exits 0.

A candidate is kept only if the hidden tests **fail on the parent and pass on the commit**. Nobody writes answers by hand.

Current set: 20 tasks, of which 8 (`core-0b0fb6241d`, `-27013a637b`, `-2922fce393`, `-4434bf3e8c`, `-71e378686c`,
`-8f4af91597`, `-aa40a9a0a1`, `-e9c5f78a51`) are VPS-runner commits whose only description was the cut subject. Their
original requests are not in git, and their PR bodies are runner reports, so they are marked `prompt_complete: false`
and skipped by default: 12 tasks run. To bring them back, put the original request text in their `prompt` and set
`prompt_complete: true`.

## How agents run (`run.py`)

| Agent | How | Cost source |
| --- | --- | --- |
| `claude-code` | `claude -p ... --output-format json` in a fresh workspace (needs a Claude model: Anthropic key, or Bedrock with Claude enabled) | `total_cost_usd` from its output |
| `codex` | `codex exec --json` in a fresh workspace; on Amazon Bedrock when `AWS_BEARER_TOKEN_BEDROCK` is set, else on Azure OpenAI when `AZURE_OPENAI_BASE_URL` is set (Codex needs the Responses API, so Gemini/Qwen/NIM cannot drive it) | tokens, priced by `BENCH_CODEX_PRICE` |
| `gemini-cli` | Google's Gemini CLI (`gemini -p ... --yolo -o json`), the scriptable sibling of Antigravity | tokens, priced by `BENCH_GEMINI_PRICE` |
| `tessera` | Tessera VPS runner, evaluation mode (`evalOnly`: no push, no PR, no merge), on the one-commit base pushed to `BENCH_SCRATCH_REPO` | runner telemetry `estimatedUsd` |
| `tessera-spin` | Same as `tessera`, with `spinBreakerEnforce: true` (A/B for the spin breaker; failed self-dev jobs ran a median of 131 steps vs 55 for successful ones) | same |
| `noop`, `oracle` | harness checks: do nothing / apply the real fix. Expect 0% and 100%. | — |
| custom | any command template in `bench/agents.json` (`{workdir}`, `{prompt_file}`) | — |

A Tessera variant can also come from `bench/agents.json`: `{"tessera-x": {"kind": "tessera_vps", "spec": {...job spec fields...}, "toggles": {"npu": false}}}`. The `spec` fields are merged into the job body, so any runner flag can be A/B tested on the same tasks; `report.py` then gives the paired McNemar p-value.

### No access to later history, for every agent

Every agent starts from the task's base tree exported with `git archive` into a new repository with **one commit and
no other objects**: no parent, no later commits, no tags, nothing for `git log --all` or `git cat-file` to find. The
hidden tests are copied in only after the agent stops.

The Tessera runner clones by itself, so it gets the same one-commit repository through a scratch repo:
`BENCH_SCRATCH_REPO=owner/name` must be a dedicated, otherwise empty GitHub repo that `GITHUB_TOKEN` can push to (the
VPS runner reads it with the same token). For each task `run.py` force-pushes the one-commit base to
`BENCH_SCRATCH_BRANCH` (default `main`), deletes every other branch and tag there, and starts the job on that repo with
`evalBaseSha` = that commit. The job's verify command downloads the hidden tests from the task's source repo at
`fix_sha` (public `codeload.github.com` tarball, so no git objects reach the runner's mirror) only after the agent
finished, then runs the task's verify (shortened to `--tests '*.Class'` or the module's whole test tree at `fix_sha`
when needed to fit the runner's 400-character limit). Without `BENCH_SCRATCH_REPO`, `run.py` refuses to run Tessera;
`--allow-history-leak` runs it on the real repo as before and marks the records `isolation: full-history`, which
`report.py` flags.

Remaining limits, stated plainly: the runner keeps its mirror of the scratch repo between jobs, so objects of earlier
tasks can stay there unreferenced; `run.py` runs tasks oldest base first so those are older states, never later ones.
Agents with network access could still fetch the public repository by themselves; no agent is network-sandboxed here.
Antigravity has no headless command line, so it is not run automatically; results can be added by hand as JSONL lines.

### Feature toggles (ablation)

Measure one system of the architecture on/off on the same tasks:

- `--agents tessera,tessera@npu=off,tessera@mesh=off+wheel=off` (`name=on|off`, `+` between toggles, a bare name means on);
- `--ablate npu,mesh,wheel,swarm,cascade`: for every Tessera agent in `--agents`, the baseline plus one configuration
  per feature turned off (leave-one-out);
- `"toggles": {"npu": false}` in an `agents.json` entry.

How they reach the agent:

| Agent kind | Mechanism |
| --- | --- |
| Tessera VPS | job payload object `features`, e.g. `"features": {"npu": false, "swarm": true}`; plus the runner's existing field for `swarm` → `parallelSwarmEnabled`, `mutation` → `mutationGateEnabled`, `spin` → `spinBreakerEnforce`, `critic` → `enableCriticReview`, `visualproof` → `visualProofEnabled`, `freetier` → `freeTierMode` |
| command agents | environment `TESSERA_FEATURE_<NAME>=1` or `0` (e.g. `TESSERA_FEATURE_NPU=0`) and `BENCH_TOGGLES` (JSON) |

`cascade` (cheap-first model ladder) and `spin` also go into `evolvableConfig` (`router.cheapFirst`,
`tools.spinBreakerEnforce`), which the runner applies. Every Tessera job carries that object with the shipped default,
cascade on, so a plain `tessera` run matches what the app sends; `tessera@cascade=off` measures the ladder's effect.
The cascade only has somewhere to climb when `TESSERA_MODEL_BINDINGS` holds stronger bindings (`escalation`, `frontier`
or `architect` roles with model, baseUrl and apiKey) than the `implementer`.

`npu`, `mesh` and `wheel` have no runner field today: they arrive only in `features` (listed per record in
`toggles_unmapped`) and change nothing until the runner reads that object. Check that before reading an ablation result
as the effect of a system. Each record carries `config` (e.g. `tessera[npu=off]`) and `toggles`.

**Fair model choice:** to compare harnesses rather than models, bind Tessera's `worker` to the same model the other
agent uses: the same Gemini model as `BENCH_GEMINI_MODEL` against `gemini-cli` (Tessera reaches Gemini through its
OpenAI-compatible endpoint), or the same Azure deployment against `codex`. A run with different models measures both.

`*_PRICE` variables are `input,output,cached` USD per 1M tokens, for agents that report tokens but not money.
`BENCH_TESSERA_PRICE` re-prices Tessera's token telemetry with the same list, so both sides of a same-model
comparison are priced alike (the runner's own table may not know every Bedrock or Azure model).

## Results and the report (`report.py`)

`run.py` appends JSON lines to `bench/results/results.jsonl` by default (`--out` for another file); see
`bench/results/README.md` for the fields. Results should be committed. A re-run skips (config, task) pairs already in
the file.

- Rows are configurations (agent + toggle set). **Verified = hidden tests passed**; the verified rate comes with a
  **Wilson 95% interval**. With 10–20 tasks the interval is wide; that is the honest answer.
- **Cost per solved task** = all USD spent on the configuration (failed attempts included) / tasks verified. It is the
  number that matters for "more efficient", not cost per attempt; a row shows `(k/n priced)` when some runs reported
  no cost.
- **Paired McNemar test** (exact) of every configuration against `--baseline` (default `tessera`) on shared tasks;
  `--all-pairs` compares every pair, as does a baseline that is not in the file. `p < 0.05` means the difference is
  unlikely to be luck.
- `--json` prints the same numbers machine-readably.

## Tests

`python3 -I -m unittest discover -s bench/tests` (from the repo root; standard library only, no network, no API keys).
They cover prompt building, the one-commit workspace and scratch push (on temporary git repos), toggle parsing and the
report statistics on `bench/tests/fixtures/synthetic_results.jsonl`, a synthetic fixture that is not a result.

## Running

- **GitHub:** Actions > Tessera Bench > Run workflow. Only the secrets of the agents you pick are needed:
  - `tessera`: `TESSERA_VPS_URL`, `TESSERA_VPS_TOKEN`, `GITHUB_TOKEN` and `BENCH_SCRATCH_REPO` (see above; the
    workflow must pass it to `run.py` or Tessera is refused), `TESSERA_MODEL_BINDINGS` (JSON array, same shape the app sends:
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
- **Local:** `python3 bench/run.py --agents claude-code --limit 3 --out bench/results/try.jsonl && python3 bench/report.py bench/results/try.jsonl`.
- **Harness check without spending money:** `python3 bench/run.py --agents noop,oracle --out /tmp/check.jsonl` (needs
  the Gradle build to work locally): expect 0% and 100%.

Each run spends real API money: about tasks × agents × the agent's cost per task.
