# Contributing to Tessera

`main` is the release branch: every merge to `main` that passes CI publishes a new APK release (`build-N`). Work happens on a topic branch; open the pull request against `main`. Never push or force-push `main` directly.

## Develop

```bash
git fetch origin main
git checkout -b your-topic origin/main
```

JDK 17. Before you open a PR, run:

```bash
./gradlew :core:test :vps-runner:test :app:testDebugUnitTest
```

## Pull request checklist

- Base branch is `main`, and CI (tests, security gate) is green before merging. Auto-merge stays off. `allowAutoMerge = false` is not flipped anywhere.
- Existing behavior and `@Ignore` tests stay. A change that deletes a feature or a test needs a separate, explicit reason in the PR.
- `applicationId` stays `com.suarez.coder`. Do not replace or reformat `app/coder.keystore`.
- Secrets are not logged, committed, or pasted into the PR. Redaction stays `***REDACTED***`. The VPS push gate still runs Gitleaks (`--redact`) when the binary is on `PATH`.
- ResearcherBot stays read-only (`readOnly = true`). Locked `architectModel` bindings are not overwritten by a fallback model.
- Injected prompt notes stay deterministic: the same inputs produce the same text. The VPS toolkit summary is cached once per process for that reason.
- PRs the app or the VPS runner open are drafts. The app merges only after the user confirms it; self-evolution (`evo/...`) PRs are never merged automatically.

## Reporting issues

Security reports go to [SECURITY.md](SECURITY.md). Everything else can be a GitHub issue on this repository.
