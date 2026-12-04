# Tessera

**Mobile-First Autonomous AI Software Engineering Agent** — Android + Unified Kotlin/JVM Core & Persistent VPS Runner.

Tessera reads your GitHub repositories, plans and applies multi-file changes, commits, opens branches and draft PRs, watches CI, and searches the web — all driven from your phone, with no desktop required.

## Screenshots

Clean Tessera Spatial UI captures (390×844dp, fully anonymous demo data — no real keys or personal data), rendered on the JVM via Roborazzi + Robolectric:

<table>
  <tr>
    <td align="center"><b>Chat · Wheel v2</b></td>
    <td align="center"><b>On-Device NPU</b></td>
    <td align="center"><b>Cockpit · FinOps</b></td>
    <td align="center"><b>Role Routing</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/chat_wheel.png" width="210" alt="Chat — autonomous neural flow and Wheel v2 telemetry" /></td>
    <td><img src="docs/screenshots/npu_core.png" width="210" alt="On-device NPU — EmbeddingGemma 2, 768-dim, ONNX NNAPI" /></td>
    <td><img src="docs/screenshots/cockpit.png" width="210" alt="Cockpit — Wheel v2 and FinOps telemetry" /></td>
    <td><img src="docs/screenshots/settings_routing.png" width="210" alt="Settings — role-based BYOK routing" /></td>
  </tr>
</table>

## Why Tessera?

- **Full mobile autonomy, no computer needed.** Unlike remote-control apps that tether you to an awake desktop, Tessera runs the entire engineering loop on-device or on a persistent VPS runner. Lock your screen, switch to 5G or Airplane Mode — the job survives.
- **On-device NPU memory orchestration.** `EmbeddingGemma 2` via ONNX + NNAPI powers a 768-dim semantic vector memory directly on the phone's NPU (e.g. MediaTek Dimensity), keeping context retrieval local, fast, and cheap.
- **BYOK multi-provider FinOps arbitrage.** Bring your own keys and let the wheel route each turn to the cheapest capable provider/model, with per-model token and USD cost accounting.

## Core Architecture — NPU Semantic Wheel Bus v2 (W5)

- **L1/L2 `NpuVirtualMemoryMmu`** — L1 is a deterministic file-lock and state ledger (exact symbol/interface contracts, changed-file registry, Gradle exit codes); L2 is an on-device 768-dim vector memory with fixed-order semantic recall.
- **3-Gear Adaptive Wheel (Gear 1/2/3)** — the orchestrator shifts gears per task complexity, with per-turn dynamic `thinking_level` so cheap turns stay cheap and hard turns get deep reasoning.
- **Concentric Dual-Ring** — an Inner Ring for strategy (router → planner → auditor) and an Outer Ring of parallel workers, built around a stable-prefix KV-cache layout that preserves **87–97% live cache hit rates**.
- **`FailureChord` & Cross-Model Blind Audit** — failures are recorded as structured chords for recovery, and every completed change is verified by a blind auditor running on a *different* model, backed by real Gradle validation.

## One Codebase — Module Map

| Module | Description |
| --- | --- |
| `:core` | Pure Kotlin/JVM shared core: Wheel v2, `ExecutionWatchdog`, `AutoRecovery`, `ProofCarryingPatchGate`, `SecretScanner`, HTTP retry, Gemini 4 protocol compliance. |
| `:app` | Android Jetpack Compose client: Tessera Spatial UI, MediaTek Dimensity NNAPI NPU acceleration, three execution modes — **Zero-VPS / Hybrid / VPS Persistent**. |
| `:vps-runner` | Pure JDK 17 SSE server (`/v2/jobs*`) built on `:core`: isolated `git worktree` tooling and a warm Gradle daemon; survives screen lock and 5G/Airplane Mode transitions. |

## Supported BYOK Providers

- **Google Gemini 4** (`neon` / `hydrogen` / `carbon`)
- **Qwen** (`qwen4-max`)
- **Azure AI Foundry**
- **Amazon Bedrock** (Mantle / Anthropic)
- **NVIDIA NIM**
- **OpenRouter**

Keys are stored encrypted on-device; Tessera never generates or logs secrets.

## Security Red Lines & Quality

- `allowAutoMerge = false` — always; changes land as **draft PRs**, never auto-merged.
- `main` branch protection — the agent works only in isolated branches / `git worktree`s.
- **`ProofCarryingPatchGate`** — patches must carry proof (validation evidence) before they are accepted.
- **`SecretScanner`** — outbound content is scanned so tokens and credentials never leak into commits or logs.
- **3-level `ExecutionWatchdog`** — tiered supervision of every execution step.
- **920+ JVM & Robolectric Compose UI tests** guarding the core and the app.

## Quick Start

```bash
# Shared core tests (pure JVM)
./gradlew :core:test

# Build the persistent VPS runner distribution (JDK 17)
./gradlew :vps-runner:installDist

# Android unit + Robolectric Compose UI tests
./gradlew :app:testDebugUnitTest

# Release APK
./gradlew :app:assembleRelease
```

## License

Licensed under the **Apache License, Version 2.0** — see [LICENSE](LICENSE).

Copyright 2026 Suarez1907 / Tessera

---

## Türkçe Özet

**Tessera**, bilgisayara ihtiyaç duymadan telefondan tam otonom yazılım mühendisliği yapan bir AI ajanıdır: Android uygulaması, ortak Kotlin/JVM çekirdek (`:core`) ve kalıcı VPS koşucusu (`:vps-runner`) tek kod tabanında birleşir. Cihaz içi NPU (`EmbeddingGemma 2` / ONNX NNAPI) üzerinde 768 boyutlu semantik bellek, 3 vitesli uyarlanabilir Wheel v2, iç/dış çift halka mimarisi ve %87–%97 canlı KV-önbellek isabetiyle düşük maliyetli BYOK çoklu sağlayıcı yönlendirme sunar. Güvenlik kırmızı çizgileri: `allowAutoMerge = false`, `main` dalı koruması, `ProofCarryingPatchGate`, `SecretScanner`, 3 seviyeli `ExecutionWatchdog` ve 920+ test. Değişiklikler yalnızca Draft PR olarak açılır; asla otomatik merge edilmez. Lisans: Apache 2.0.
