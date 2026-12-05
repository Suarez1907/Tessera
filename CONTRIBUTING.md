# Contributing to Tessera

The active integration branch is `ccr-cb1cf617-73w6ci`. Open pull requests against that branch. Do not target, push, or force-push `main` or `master`.

## Develop

```bash
git fetch origin ccr-cb1cf617-73w6ci
git checkout -b your-topic origin/ccr-cb1cf617-73w6ci
```

JDK 17. Before you open a PR, run:

```bash
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest
```

## Pull request checklist

- Base branch is `ccr-cb1cf617-73w6ci`. Auto-merge stays off. `allowAutoMerge = false` is not flipped anywhere.
- Existing behavior and `@Ignore` tests stay. A change that deletes a feature or a test needs a separate, explicit reason in the PR.
- `applicationId` stays `com.suarez.coder`. Do not replace or reformat `app/coder.keystore`.
- Secrets are not logged, committed, or pasted into the PR. Redaction stays `***REDACTED***`. The VPS push gate still runs Gitleaks (`--redact`) when the binary is on `PATH`.
- ResearcherBot stays read-only (`readOnly = true`). Locked `architectModel` bindings are not overwritten by a fallback model.
- Injected prompt notes stay deterministic: the same inputs produce the same text. The VPS toolkit summary is cached once per process for that reason.
- Draft PRs only. The runner and the app do not call merge.

## Reporting issues

Security reports go to [SECURITY.md](SECURITY.md). Everything else can be a GitHub issue on this repository.
