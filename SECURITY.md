# Security policy

Report a vulnerability to **founder@tesseracode.dev**. Please include the affected module, a reproduction that does not contain live credentials, and the impact you expect. Do not open a public issue for an unfixed secret leak or authentication bypass.

## Secret redaction

`SecretScanner` in `:core` masks API keys, tokens, and private-key headers to `***REDACTED***` before they are written into files, chat, or logs. The VPS runner wipes job tokens from memory when a job ends, including on failure.

Before a push, `:vps-runner` runs a Gitleaks gate (`gitleaks detect --no-git --redact`) over the branch diff. A finding blocks the push. Actionlint runs when GitHub Actions workflow files changed. If `gitleaks` or `actionlint` is not on `PATH`, that check is skipped and the skip is recorded in the gate checklist; it is not treated as a pass that you should rely on in production. Install both on the runner host.

## Merge policy

`allowAutoMerge = false` everywhere. Tessera opens GitHub **draft** pull requests and does not merge them. A human merges. Jobs cannot target `main`. Force-push to `main`, `master`, or the integration branch `ccr-cb1cf617-73w6ci` is refused.

Do not commit real tokens, keystores or environment dumps.

## Release signing key (action required)

`app/coder.keystore` and its password were public in this repository, so anyone could sign an APK that Android
accepts as an update of Tessera. Treat that key as compromised:

1. Generate a new key: `keytool -genkeypair -v -keystore tessera-release.jks -alias tessera -keyalg RSA -keysize 4096 -validity 10000`.
2. Add four repository secrets: `TESSERA_KEYSTORE_B64` (`base64 -w0 tessera-release.jks`), `TESSERA_KEYSTORE_PASSWORD`,
   `TESSERA_KEY_ALIAS`, `TESSERA_KEY_PASSWORD`. CI then signs with it; the build summary warns while they are missing.
3. Phones with the old build must uninstall once (different signature), then install the new APK.
4. Delete `app/coder.keystore` and remove the `!app/coder.keystore` line from `.gitignore`; for Play, enrol in Play App Signing.
5. Rewriting git history does not un-publish the key (clones and forks keep it); rotating it is what closes the hole.

## Network exposure of the VPS

Both servers bind to `127.0.0.1` and refuse to start without a `SANDBOX_TOKEN` of at least 32 characters
(`openssl rand -hex 32`); an empty token no longer disables authentication. Caddy terminates TLS for every route
(`/v2/*` → Kotlin runner on 8788, the rest → Python sandbox on 8787). Child processes (Gradle, shell, MCP) get an
allow-listed environment without tokens, and git credentials are passed per command, never written to `.git/config`.
