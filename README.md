# Tessera

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Website](https://img.shields.io/badge/Website-tesseracode.dev-2563EB.svg)](https://tesseracode.dev)

**Kotlin/Android** · **NPU-First** · **VPS Persistent Wheel v3** · **Multi-Model Role Routing**

Website: [https://tesseracode.dev](https://tesseracode.dev)

Tessera is a mobile-first autonomous software-engineering agent built on a unified Kotlin/JVM core. The Android client plans and edits repositories on-device with NPU-assisted context retrieval, and can hand the same orchestration wheel to a persistent JDK 17 VPS runner that keeps executing across phone screen locks and network transitions. Every change lands as a GitHub **Draft** pull request — `allowAutoMerge = false` and `blockMain = true` are fixed invariants.

## Architecture

```mermaid
flowchart TB
    subgraph phone["Android Client (:app) — On-Device NPU-First"]
        npu["EmbeddingGemma 2 (ONNX NNAPI/CPU)<br/>Hybrid BM25 + Vector Index · NpuImpactTelemetry"]
        vis["Screenshot-to-Code Mapping<br/>NpuVisualCodeMatcher"]
        mem["Episodic Error Memory<br/>CI FixMemory + FailureChord L2 Recall"]
        bridge["Turn-0 Context & Hybrid Bridge<br/>NpuSemanticBriefBuilder (npu_semantic_hints)"]
        npu --> bridge
        vis --> bridge
        mem --> bridge
    end

    subgraph vps["VPS Persistent Wheel v3 (:vps-runner on :core)"]
        wheel["Wheel v3 Engine (/v2/jobs HTTP + SSE)<br/>SemanticWheelBus · L1/L2 NpuVirtualMemoryMmu"]
        tools["Isolated git worktree & Local Tools<br/>run_shell · run_gradle · verify_web_ui (Playwright)<br/>34-tool PATH Discovery (VpsToolkitProbe)"]
        gates["Pre-Push Security & Quality Gates<br/>SecretScanner · ProofCarryingPatchGate<br/>Gitleaks · Actionlint · Auto-Rebase"]
        wheel --> tools --> gates
    end

    router["Multi-Model Role Router (:core)<br/>RoleRoutingMatrix · Per-Role Hard Locks<br/>Gemini · AWS Bedrock · Azure AI Foundry · Qwen<br/>NVIDIA NIM · Claude · DeepSeek · OpenRouter"]

    gh["GitHub Draft PR & CI Watchdog<br/>draft = true · allowAutoMerge = false<br/>blockMain = true · VpsGitHubCiWatcher"]

    bridge -->|"POST /v2/jobs + npu_semantic_hints<br/>SSE stream (Last-Event-ID)"| wheel
    bridge <-->|"On-device / Hybrid turns"| router
    wheel <-->|"Inner & Outer ring turns"| router
    gates -->|"Push feat/ branch & open Draft PR"| gh
    gh -.->|"Red CI logs & bounded repair"| wheel
```

### Key Subsystems

- **On-Device NPU-First (`:app` + `:core`)**:
  - **`EmbeddingGemma 2` (ONNX Runtime)**: Downloaded on demand (never bundled inside the APK) alongside optional `all-MiniLM-L6-v2` and `multilingual-e5-small` presets, running on `ONNX NNAPI` → `ONNX CPU (XNNPACK)` → `BM25 / VPS` fallback with 768-dim full or 256-dim Matryoshka vectors.
  - **Live NPU Telemetry (`NpuImpactTelemetry`)**: Records per-run and cumulative turn-0 prefetches, avoided cloud search turns, estimated input tokens saved, episodic failure-chord hits, average NPU latency, and KV-cache hit rate.
  - **Screenshot-to-Code Mapping (`NpuVisualCodeMatcher`)**: Uses the downloadable `EmbeddingGemma 2 Vision Tower` (`vision_encoder_q4.onnx`) to match attached UI screenshots against indexed code chunks in the shared 768-dim embedding space (with UI path boosting for Compose files) and pass matched file/line hints into Turn-0 context.
  - **Episodic Error Memory**: Combines per-repo CI `FixMemory` (`fixes.json`, learned when red CI turns green) with `SemanticWheelBus` `FailureChordPacket` indexing and cosine recall in the `NpuVirtualMemoryMmu` L2 page pool.
  - **NPU-Guided Hybrid Bridge (`NpuSemanticBriefBuilder`)**: Sends top file/line-range hints and a semantic capsule as `npu_semantic_hints` when delegating a job to `:vps-runner`.
- **VPS Persistent Wheel v3 (`:vps-runner` on `:core`)**:
  - Pure JDK 17 HTTP + SSE server (`POST /v2/jobs`, `GET /v2/jobs/{id}/events` with `Last-Event-ID` replay and `: keepalive` heartbeats, `POST /v2/jobs/{id}/control` for `pause`/`resume`/`cancel`, plus `/health` / `/v2/health` / `/v2/jobs/health`).
  - Runs the 3-gear concentric Wheel (`SemanticWheelBus`, L1 deterministic `WheelStateLedger` + file locks, L2 semantic page pool, `ExecutionWatchdog`, `AutoRecoveryPolicy`) inside an isolated `git worktree` per job.
  - Local worker toolset (`VpsLocalTools`): `read_file`, `write_file`, `patch_file`, `apply_patch`, `delete_file`, `rg_search`, `list_files`, `git_inspect`, `run_gradle` (with loop-breaker guard), worktree-scoped `run_shell`, and `verify_web_ui` (headless Chromium via Playwright for local `.html`/`.htm` files or loopback `http://127.0.0.1` / `http://localhost` URLs only, with optional `tesseract` OCR).
  - Deterministic host toolkit discovery (`VpsToolkitProbe`): Probes 34 developer CLI binaries on `PATH` once per JVM process and caches a byte-stable summary so prompt prefixes remain KV-cache friendly.
  - Pre-push security & delivery pipeline: Runs `SecretScanner`, `ProofCarryingPatchGate`, Gitleaks (`--no-git --redact`, when installed on `PATH`), and Actionlint (when `.github/workflows/` changed and installed on `PATH`), optionally rebases onto the base branch, pushes a feature branch, opens a **Draft** PR, and monitors GitHub Actions via `VpsGitHubCiWatcher` for bounded red-CI repair cycles.
- **Multi-Model Role Routing (`:core` + `:app`)**:
  - Independent provider, model, effort override, and hard-lock bindings (`RoleRoutingMatrix` / `RoleBindingResolver`) across roles (`ARCHITECT`, `IMPLEMENTER`, `AGENT`, `PLANNER`, `VERIFIER`, `EVOLUTION`). Locked bindings (including `architectModel`) cannot be overwritten by fallback or evolution logic.
  - Implemented BYOK providers (`Provider.kt`): **Gemini**, **AWS Bedrock** (Mantle OpenAI-compatible & Anthropic runtime + live catalog discovery), **Azure AI Foundry**, **Qwen** (DashScope compatible mode), **NVIDIA NIM**, **Claude (Anthropic)**, **DeepSeek** (or custom OpenAI-compatible base URL), and **OpenRouter**.

## Screenshots

Clean Tessera Spatial UI captures (390×844dp, anonymous demo data), rendered on the JVM via Roborazzi + Robolectric:

<table>
  <tr>
    <td align="center"><b>Chat · Wheel</b></td>
    <td align="center"><b>On-Device NPU</b></td>
    <td align="center"><b>Cockpit · FinOps</b></td>
    <td align="center"><b>Role Routing</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/chat_wheel.png" width="210" alt="Chat — autonomous wheel telemetry" /></td>
    <td><img src="docs/screenshots/npu_core.png" width="210" alt="On-device NPU — EmbeddingGemma 2" /></td>
    <td><img src="docs/screenshots/cockpit.png" width="210" alt="Cockpit — FinOps telemetry" /></td>
    <td><img src="docs/screenshots/settings_routing.png" width="210" alt="Settings — role-based routing" /></td>
  </tr>
</table>

## Modules

| Module | Role |
| --- | --- |
| `:core` | Pure Kotlin/JVM (JDK 17) shared engine: `SemanticWheelBus`, L1/L2 `NpuVirtualMemoryMmu`, `NpuImpactTelemetry`, `ExecutionWatchdog`, `AutoRecoveryPolicy`, `ProofCarryingPatchGate`, `SecretScanner`, `SecurityScanner`, `RoleRoutingMatrix`, `ModelPresetRegistry`, `GeminiClient`, and HTTP retry. |
| `:app` | Android Jetpack Compose client (`com.suarez.coder`): Tessera Spatial UI, on-device ONNX Runtime (`EmbeddingGemma 2` + Vision Tower), `NpuVisualCodeMatcher`, CI `FixMemory`, BYOK multi-provider clients, and Zero-VPS / Hybrid / VPS Persistent modes. |
| `:vps-runner` | Pure Kotlin/JVM (JDK 17, no Android SDK required) persistent HTTP + SSE server (`/v2/jobs`) built on `:core`: isolated `git worktree` execution, local toolset, Gitleaks/Actionlint gate, auto-rebase, Draft PRs, and GitHub Actions CI watchdog. |
| `:macrobenchmark` | Optional Android startup macrobenchmark module (`benchmark` build type only, executed on an emulator by `.github/workflows/coder-perf.yml`; skipped by standard debug/release builds and unit tests). |

## Quick Start

### Prerequisites

- **JDK 17** (required for all modules).
- **Android SDK** (compileSdk 35 / minSdk 26; required for `:app` and `:macrobenchmark`, **not** required for `:core` or `:vps-runner`).

### Clone and Verify Locally

The active integration branch is `ccr-cb1cf617-73w6ci`:

```bash
git clone https://github.com/Suarez1907/Tessera.git
cd Tessera
git checkout ccr-cb1cf617-73w6ci

# Run the full unit test suite (:core, :vps-runner, and :app)
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest

# Build the release APK (output: app/build/outputs/apk/release/)
./gradlew :app:assembleRelease
```

If you are developing on a headless machine without the Android SDK, you can still build and test the pure-JVM modules:

```bash
./gradlew :core:test :vps-runner:test
```

### Run the Optional Persistent VPS Runner (Pure JVM)

Build the distribution and launch `:vps-runner` with environment variables (use your own values — never commit real tokens):

```bash
./gradlew :vps-runner:installDist

export VPS_RUNNER_HOST="0.0.0.0"            # default: 0.0.0.0
export VPS_RUNNER_PORT="8788"               # default: 8788
export SANDBOX_TOKEN="<your-sandbox-token>" # Bearer auth; omit only on a trusted local socket
# Optional fallbacks / tooling:
# export GITHUB_TOKEN="<your-github-token>" # fallback if job payload omits githubToken & for gh CI logs
# export PLAYWRIGHT_BROWSERS_PATH="/path/to/playwright-browsers"

./vps-runner/build/install/vps-runner/bin/vps-runner
```

Point the Android app's **VPS Persistent** setting at `http://<host>:8788` (or your TLS reverse proxy) with the matching `SANDBOX_TOKEN`.

For full pre-push protection and verification on a VPS host, install `gitleaks` and `actionlint` on `PATH` (and optionally `gh`, `ktlint`, `playwright`, `tesseract`, and `rg` — all discovered automatically once per process by `VpsToolkitProbe`).

## Security & Contributing

- **Security policy**: `allowAutoMerge = false`, `blockMain = true`, Draft PRs only, outbound redaction via `SecretScanner` (`***REDACTED***`), in-memory token wiping on job exit, and pre-push Gitleaks/Actionlint gating. See [SECURITY.md](SECURITY.md) for responsible disclosure (`founder@tesseracode.dev`).
- **Contributing**: Branch from `ccr-cb1cf617-73w6ci` and run `./gradlew :core:test :vps-runner:test :app:testDebugUnitTest` before opening a PR. See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Licensed under the [Apache License, Version 2.0](LICENSE). Copyright 2026 Suarez1907 / Tessera.
