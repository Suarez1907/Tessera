# Security Policy

## Reporting a Vulnerability

Please report security vulnerabilities privately to **founder@tesseracode.dev**.

Do **not** open a public GitHub issue for an unpatched vulnerability, secret leak, authentication bypass, or sandbox/worktree escape. When reporting, please include:

- The affected module (`:core`, `:app`, `:vps-runner`, or `.github/workflows/`).
- Minimal reproduction steps that use placeholder values only (never include live credentials or tokens).
- The expected security impact and any suggested remediation.

Please allow reasonable time for triage and a coordinated fix before public disclosure.

## Merge & Branch Protection Policy (`allowAutoMerge = false`)

- **`allowAutoMerge = false` is fixed everywhere** across `:core`, `:app`, and `:vps-runner`.
- Tessera opens GitHub **Draft** pull requests (`draft = true`) and never calls merge; a human reviews and merges every change.
- **`blockMain = true`**: `:vps-runner` refuses jobs whose `baseBranch` or `newBranch` is `main` or `master`, and refuses force-pushing to `main`, `master`, or the active integration branch `ccr-cb1cf617-73w6ci`.
- **Read-only enforcement**: `ResearcherBot` is locked to `readOnly = true` and cannot execute write tools or mutate repositories.

## Secret Scanning & Pre-Push Gitleaks Gate

Tessera applies defense-in-depth checks to prevent credentials from entering git history, logs, or PR descriptions:

1. **Outbound Redaction (`SecretScanner` in `:core`)**: Masks API keys, GitHub/provider tokens, and private-key headers (`***REDACTED***` / `***REDACTED KEY HEADER***`) before content is written to files, chat notices, or logs.
2. **Staged Diff & Invariant Scanning (`SecurityScanner` & `ProofCarryingPatchGate` in `:core`)**: Inspects staged edits for secret patterns, high-entropy assignments, signing/keystore modifications, and risky `AndroidManifest.xml` changes (`android:exported="true"`, `android:usesCleartextTraffic="true"`, new dangerous permissions), and verifies `.coder/invariants.json` rules before push.
3. **Pre-Push Gitleaks & Actionlint Gate (`:vps-runner`)**: Before pushing any branch, `VpsLocalTools.runSecurityLintGate` materializes staged/unstaged diffs and changed files into a temporary directory and runs:

   ```bash
   gitleaks detect --no-git --source <scan-dir> --redact --report-format json --exit-code 1
   ```

   Any finding blocks the push and redacts secret values in the returned feedback. When `.github/workflows/` files changed, `actionlint` also runs and blocks the push on errors. If `gitleaks` or `actionlint` is not installed on `PATH`, the check is explicitly recorded as `skipped (not on PATH)` in the PR checklist — do not rely on a skipped check in production; install both binaries on the VPS runner host.

## Execution Isolation & Token Hygiene

- **Worktree isolation**: Each `:vps-runner` job runs inside an isolated `git worktree` with path-traversal and symlink-escape checks (`VpsLocalTools.resolve`). `run_shell` runs inside the worktree with a blocklist against host-escape and destructive commands. `verify_web_ui` is restricted to worktree `.html`/`.htm` files and loopback (`http://127.0.0.1` / `http://localhost`) URLs only; external URLs are rejected.
- **In-memory secret wiping**: API keys and GitHub tokens supplied to `:vps-runner` are kept in memory only and wiped via `VpsJobSpec.wipeSecrets()` in a `finally` block when a job finishes, cancels, or fails.
- **Runner authentication**: Set `SANDBOX_TOKEN` (Bearer token) whenever `:vps-runner` is reachable outside a trusted local loopback socket.
- **Repository hygiene**: Never commit real API keys, tokens, environment dumps, or private production signing keys. Keep the existing `app/coder.keystore` untouched.
