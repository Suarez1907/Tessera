# Security policy

Report a vulnerability to **founder@tesseracode.dev**. Please include the affected module, a reproduction that does not contain live credentials, and the impact you expect. Do not open a public issue for an unfixed secret leak or authentication bypass.

## Secret redaction

`SecretScanner` in `:core` masks API keys, tokens, and private-key headers to `***REDACTED***` before they are written into files, chat, or logs. The VPS runner wipes job tokens from memory when a job ends, including on failure.

Before a push, `:vps-runner` runs a Gitleaks gate (`gitleaks detect --no-git --redact`) over the branch diff. A finding blocks the push. Actionlint runs when GitHub Actions workflow files changed. If `gitleaks` or `actionlint` is not on `PATH`, that check is skipped and the skip is recorded in the gate checklist; it is not treated as a pass that you should rely on in production. Install both on the runner host.

## Merge policy

`allowAutoMerge = false` everywhere. Tessera opens GitHub **draft** pull requests and does not merge them. A human merges. Jobs cannot target `main`. Force-push to `main`, `master`, or the integration branch `ccr-cb1cf617-73w6ci` is refused.

Do not commit real tokens, keystores other than the published debug/release keystore already in the tree, or environment dumps.
