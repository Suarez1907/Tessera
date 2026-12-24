# Tessera

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Build APK](https://github.com/Suarez1907/Tessera/actions/workflows/build.yml/badge.svg)](https://github.com/Suarez1907/Tessera/actions/workflows/build.yml)
[![Platform: Android / JVM](https://img.shields.io/badge/Platform-Android%20%7C%20Kotlin%20JVM-3DDC84.svg)](https://tesseracode.dev)
[![Website](https://img.shields.io/badge/Website-tesseracode.dev-6D28D9.svg)](https://tesseracode.dev)

**Mobile-first autonomous AI coding agent for Android.** Bring your own API keys across 9 LLM providers, index repositories offline on-device with EmbeddingGemma 2, and offload multi-file builds, tests, and GitHub pull requests to your own persistent VPS runner.

[Website](https://tesseracode.dev) · [Production Benchmarks](docs/BENCHMARKS.md) · [Security Policy](SECURITY.md) · [Contributing](CONTRIBUTING.md)

## Why Tessera?

- **Built for the phone, survives screen lock:** Start a coding task by text, voice, or screenshot from Android and hand execution to your own persistent Kotlin/JVM VPS runner over HTTPS SSE.
- **Bring Your Own Keys (no subscription lock-in):** Route architect, coding, and review roles independently across **Gemini, Claude, AWS Bedrock, Azure AI Foundry, Qwen, NVIDIA NIM, DeepSeek, and OpenRouter**.
- **On-device offline semantic search:** Local `EmbeddingGemma 2` (ONNX) embedding index runs on Android without sending indexing traffic to external APIs.
- **Isolated worktrees & parallel swarm:** Executes inside isolated git worktrees with warm Gradle caches. Multi-module tasks can be split across non-overlapping file scopes in parallel worktrees and merged cleanly before opening a PR.
- **KV-cache-first economics:** An immutable job-start system prefix keeps provider KV-cache hit rates high (81.94% mean across 30 real self-development jobs).
- **Guardrailed GitHub delivery:** `blockMain = true` prevents direct pushes to `main`. Changes open as GitHub pull requests (Draft by default); opt-in CI-gated auto-merge is disabled by default and permanently forbidden (`allowAutoMerge = false`) for `Gardener` and `ResearcherBot`.

## Screenshots

Tessera Spatial UI captures (390×844dp, anonymous demo data), rendered on the JVM via Roborazzi + Robolectric:

<table>
  <tr>
    <td align="center"><b>Chat</b></td>
    <td align="center"><b>On-Device NPU</b></td>
    <td align="center"><b>Cockpit · FinOps</b></td>
    <td align="center"><b>Role Routing</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/chat_wheel.png" width="210" alt="Chat — a question gets an answer, a task becomes a pull request" /></td>
    <td><img src="docs/screenshots/npu_core.png" width="210" alt="On-device NPU — EmbeddingGemma 2" /></td>
    <td><img src="docs/screenshots/cockpit.png" width="210" alt="Cockpit — FinOps telemetry" /></td>
    <td><img src="docs/screenshots/settings_routing.png" width="210" alt="Settings — role-based routing" /></td>
  </tr>
</table>

## Real Production Benchmarks

Measured across **30 consecutive live `FULL_STACK_DAG_NPU` self-development jobs** on `Suarez1907/Tessera` (Dec 9–10, 2026), including all 6 failed runs in totals. Full raw 30-job ledger and metric definitions are in [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md).

| Metric | All 30 Jobs | `PR_OPENED` Only (24 Jobs) |
| --- | --- | --- |
| **PR Opened Rate** | `24 / 30` (`80.0%`) | — |
| **Mean KV-Cache Hit Rate** | `81.94%` (peak `94.70%`) | `80.55%` (median `80.23%`) |
| **Mean KV-Cache Cost Savings** | `71.54%` (peak `85.90%`) | — |
| **Estimated Uncached Savings** | `$321.17` saved (`~4.5×` lower vs `~$413.58`) | — |
| **Cost per Job (Median / Mean)** | `$2.95` / `$3.08` (total `$92.48`) | `$2.95` / `$2.91` (total `$69.74`) |
| **Duration (Median / Fastest)** | `33.0 min` / `9.5 min` | — |
| **Steps (Median)** | `56.5` | `55.5` (vs `131.5` on failed runs) |

## Architecture

```mermaid
flowchart LR
    phone["Android Client (:app)<br/>Jetpack Compose · Voice · Screenshots<br/>On-device EmbeddingGemma 2 (ONNX)<br/>Cockpit FinOps & Gardener Reports"]
    proxy["HTTPS Reverse Proxy<br/>Caddy TLS (/v2/*)<br/>Bearer Auth"]
    vps["Persistent VPS Runner (:vps-runner on :core)<br/>Isolated Git Worktrees · Parallel Swarm<br/>Warm Gradle · 34-tool PATH discovery<br/>Overnight Repo Gardener & Red-Team<br/>CI Autopilot & Self-Healing"]
    router["Multi-Provider LLM Router<br/>Gemini · Claude · AWS Bedrock<br/>Azure AI Foundry · Qwen · NVIDIA NIM<br/>DeepSeek · OpenRouter"]
    pr["GitHub Pull Requests<br/>blockMain = true<br/>Draft PRs by default"]

    phone <-->|HTTPS SSE| proxy --> vps
    vps <--> router
    vps --> pr
```

### Core Capabilities

- **Parallel Multi-Worktree Swarm:** Decomposes multi-module requests into disjoint file scopes across isolated git worktrees, validates each scope, and merges them into a single PR branch.
- **Overnight Repo Gardener & Red-Team Scanner (`/v2/gardener/*`):** Runs scheduled or on-demand static security & hygiene audits in isolated worktrees and surfaces a Morning Brief in the Cockpit (`allowAutoMerge = false`, Draft PRs only).
- **CI Autopilot & Self-Healing:** Watches GitHub Actions runs, auto-rebases stale branches, and diagnoses CI failures against isolated worktrees.
- **One Conversation:** Every message goes to the same chat, and the agent decides whether it needs an answer or a change. Follow-ups land in the same pull request, messages sent during a job reach it, and going back to an earlier message takes the code and the pull request back too.
- **Knows Where to Start:** A request that names no file is put into the words of the code and looked up in the files, their meaning and the messages of past commits before the first turn, so the agent opens the right file instead of searching for it.
- **Finds Old Chats by Meaning:** EmbeddingGemma 2 on the phone finds a chat again in other words than those that were written. Nothing leaves the phone.
- **Multimodal & Voice Input:** Dictate prompts hands-free or attach UI screenshots.
- **Web UI Verification:** Headless Playwright verification (`verify_web_ui`) restricted to loopback targets.

## Modules

| Module | Role |
| --- | --- |
| `:core` | Shared Kotlin/JVM wheel engine, watchdog, secret scanner, proof gates, multi-provider LLM clients, and benchmark ledger. |
| `:app` | Android Jetpack Compose client supporting Zero-VPS, Hybrid, and VPS Persistent modes, on-device NPU indexing, Cockpit, and Bots UI. |
| `:vps-runner` | Persistent JDK 17 HTTP/SSE server (`/v2/*`) built on `:core` with isolated git worktrees, warm Gradle builds, Swarm execution, and Repo Gardener. |

## Quick Start

Requires **JDK 17**. Building `:app` also requires the **Android SDK**.

```bash
# Run unit tests for core, VPS runner, and Android app
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest

# Build Release APK (output: app/build/outputs/apk/release/)
./gradlew :app:assembleRelease
```

### Self-Hosted VPS Runner (JDK 17, no Android SDK required)

```bash
./gradlew :vps-runner:installDist

VPS_RUNNER_HOST=127.0.0.1 \
VPS_RUNNER_PORT=8788 \
SANDBOX_TOKEN='<strong-random-token>' \
  ./vps-runner/build/install/vps-runner/bin/vps-runner
```

`VPS_RUNNER_HOST` defaults to `127.0.0.1`. Front `:vps-runner` behind an HTTPS reverse proxy (such as Caddy with TLS routing `/v2/*` to `127.0.0.1:8788`, see `runner/boot_caddy_sync.sh`) and never expose the port over plain HTTP. `SANDBOX_TOKEN` is required: the runner refuses to start without a token of at least 32 characters (generate one with `openssl rand -hex 32`). The phone's VPS Persistent mode points at the `https://` proxy address. The runner refuses jobs whose base or head branch is `main`, opens draft PRs only, and wipes tokens from memory when a job finishes.

## Security & Status

- `blockMain = true` prevents direct pushes to `main`.
- `Gardener` and `ResearcherBot` strictly enforce `allowAutoMerge = false` and Draft PRs only.
- Tokens are wiped from job memory when execution completes, and outbound logs pass through `SecretScanner`.
- Tessera is under active pre-Play-Store security hardening; see [SECURITY.md](SECURITY.md) and [CONTRIBUTING.md](CONTRIBUTING.md) before deploying in production or exposing a runner to untrusted repositories.

## License

[Apache License, Version 2.0](LICENSE). Copyright 2026 Suarez1907 / Tessera.
