# Contributing to Tessera

Thank you for contributing to Tessera. Every contribution is reviewed by a human before merge (`allowAutoMerge = false`).

## Branching Workflow

The active integration branch is **`ccr-cb1cf617-73w6ci`**.

- Always branch from `origin/ccr-cb1cf617-73w6ci` using a descriptive `feat/` or `fix/` branch name.
- Always open pull requests against **`ccr-cb1cf617-73w6ci`**.
- **Never** commit, push, force-push, or open pull requests targeting `main` or `master`.

```bash
git fetch origin ccr-cb1cf617-73w6ci
git checkout -b feat/your-topic origin/ccr-cb1cf617-73w6ci
```

## Development & Verification

- **Prerequisites**: JDK 17. The Android SDK (API 35) is required for `:app`; `:core` and `:vps-runner` build and test on pure JVM without the Android SDK.
- **Required test command** before opening or updating a pull request:

```bash
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest
```

For fast iteration on pure-JVM changes, you can run:

```bash
./gradlew :core:test :vps-runner:test
```

If your change affects Android packaging or release builds, also verify:

```bash
./gradlew :app:assembleRelease
```

## Pull Request Checklist

Before marking a PR ready for review, verify every item below:

- [ ] **Base branch & merge safety**: Base branch is `ccr-cb1cf617-73w6ci` (not `main` or `master`). Auto-merge stays disabled and `allowAutoMerge = false` is not altered anywhere. Autonomous runners open **Draft** PRs only and never call merge.
- [ ] **Tests pass**: `./gradlew :core:test :vps-runner:test :app:testDebugUnitTest` passes locally.
- [ ] **No silent regressions**: Existing behavior and existing `@Ignore` tests remain intact. Removing a feature or test requires an explicit, separate justification in the PR description.
- [ ] **Android identity & signing preserved**: `applicationId` stays `com.suarez.coder`. Do not replace, delete, or reformat `app/coder.keystore`.
- [ ] **No secrets or credential leaks**: No live API keys, tokens, private keys, or environment dumps appear in diffs, tests, logs, or PR text. `SecretScanner` redaction remains `***REDACTED***`. Keep the `:vps-runner` pre-push Gitleaks (`--redact`) and Actionlint (for `.github/workflows/` changes) gates intact.
- [ ] **Safety invariants preserved**: `ResearcherBot` remains strictly read-only (`readOnly = true`), locked `architectModel` / role bindings are never overwritten by fallback or evolution paths, and `ProofCarryingPatchGate` is not bypassed.
- [ ] **Deterministic prompt prefixes**: Injected prompt notes remain deterministic (identical inputs produce byte-identical text; `VpsToolkitProbe` stays cached once per JVM process for KV-cache stability).
- [ ] **Accurate documentation**: Update `README.md`, `CONTRIBUTING.md`, or `SECURITY.md` if modules, environment variables, or workflows changed. Do not document unimplemented features or fabricated benchmark figures.

## Reporting Bugs & Security Issues

- For security vulnerabilities or secret-handling concerns, follow [SECURITY.md](SECURITY.md) instead of opening a public issue.
- For bugs and feature discussions, open a GitHub issue on this repository.

## License

By contributing to Tessera, you agree that your contributions will be licensed under the [Apache License, Version 2.0](LICENSE).
