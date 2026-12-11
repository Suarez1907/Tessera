# Tessera

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**Kotlin/Android** · **NPU-First** · **VPS Persistent**

[tesseracode.dev](https://tesseracode.dev)

Tessera is a mobile-first autonomous software-engineering agent. The Android app plans and edits repositories on-device, and can hand the same wheel to a persistent JDK 17 runner that keeps working when the phone locks or changes networks. Changes land as GitHub **draft** pull requests. `allowAutoMerge = false` is fixed.

## Architecture

```mermaid
flowchart LR
    phone["Android on-device NPU<br/>EmbeddingGemma 2<br/>Live savings telemetry<br/>Multimodal screenshot to code<br/>Episodic fix memory"]
    vps["Persistent VPS runner<br/>:vps-runner Wheel v3<br/>Isolated git worktrees<br/>run_shell + 34-tool PATH auto-discovery<br/>verify_web_ui Playwright<br/>Gitleaks / Actionlint gate<br/>Auto-rebase + GitHub CI watchdog"]
    router["Multi-provider LLM router<br/>Gemini · AWS Bedrock · Azure AI Foundry<br/>Qwen · NVIDIA NIM<br/>Claude · DeepSeek · OpenRouter"]
    pr["GitHub draft PRs<br/>allowAutoMerge = false"]
    phone --> vps --> router --> pr
```

The phone NPU (`EmbeddingGemma 2`, ONNX) keeps a local embedding index, live savings telemetry (`NpuImpactTelemetry`), screenshot-to-code matching (`NpuVisualCodeMatcher`), and episodic fix memory (CI `FixMemory` plus failure-chord recall on the wheel). The VPS runner (`:vps-runner`) executes Wheel v3 inside an isolated git worktree. Its worker tools include `run_shell` and `verify_web_ui` (headless Playwright, loopback targets only). Before push, the security gate runs Gitleaks when it is on `PATH`, and Actionlint when workflow files changed. Host binaries are discovered once from `PATH` (`VpsToolkitProbe`, 34 names) and injected as a deterministic toolkit note. After a green local check the runner can rebase onto the base branch and watch GitHub Actions; it never merges.

`:core` routes a turn to the provider bound for that role. Implemented providers are Gemini, AWS Bedrock, Azure AI Foundry, Qwen, NVIDIA NIM, Claude, DeepSeek, and OpenRouter.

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
| `:core` | Shared Kotlin/JVM wheel, watchdog, secret scanner, proof gate, Gemini protocol. |
| `:app` | Android Jetpack Compose client. Zero-VPS, Hybrid, or VPS Persistent. |
| `:vps-runner` | JDK 17 SSE server (`/v2/jobs`) on `:core`. Isolated worktrees, warm Gradle, draft PRs. |

## Quick start

Requires JDK 17. The Android app also needs the Android SDK.

```bash
# Unit tests for the shared core, the VPS runner, and the Android app
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest

# Release APK
./gradlew :app:assembleRelease
```

The release APK is written under `app/build/outputs/apk/release/`.

Optional persistent runner (no Android SDK):

```bash
./gradlew :vps-runner:installDist
VPS_RUNNER_PORT=8788 SANDBOX_TOKEN='<set-a-token>' \
  ./vps-runner/build/install/vps-runner/bin/vps-runner
```

`VPS_RUNNER_HOST` defaults to `127.0.0.1`; put it behind the Caddy TLS proxy (`runner/boot_caddy_sync.sh` routes `/v2/*` to 8788) instead of exposing the port. `SANDBOX_TOKEN` is required: the runner refuses to start without a token of at least 32 characters (generate one with `openssl rand -hex 32`). The phone's VPS Persistent mode points at the `https://` proxy address. The runner refuses jobs whose base or head branch is `main`, opens draft PRs only, and wipes tokens from memory when a job finishes.

## Security

`allowAutoMerge = false`. `main` is not a job target. Outbound text is redacted by `SecretScanner` (`***REDACTED***`). See [SECURITY.md](SECURITY.md) and [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License, Version 2.0](LICENSE). Copyright 2026 Suarez1907 / Tessera.
