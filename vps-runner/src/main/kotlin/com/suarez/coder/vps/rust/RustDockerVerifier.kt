package com.suarez.coder.vps.rust

import java.io.File
import java.security.MessageDigest

/**
 * Detects a Rust workspace (`Cargo.toml` at repo root or `backend/Cargo.toml`) and
 * runs fmt/clippy/test inside `rust:1.92-slim-bookworm` with the worktree mounted at `/src`.
 * The fmt and clippy steps add their rustup component first, because the slim image has neither.
 *
 * Build cache: persistent named Docker volumes hold the cargo registry and git checkouts
 * (shared by every project: crates are content-addressed) and the target directory (one volume
 * per repository, so projects never share build output). Each run therefore reuses downloaded
 * crates and incremental build artifacts instead of starting from scratch. When a volume cannot be created
 * (or no repository key is known for the target volume), that mount is left out and the run
 * behaves exactly as it did without the cache.
 *
 * All worktrees of a repository share the target volume. So the runs of one repository wait for each other, and each one
 * starts with files that are newer than the last build, see [KeptCargoBuild.renewTimes].
 */
class RustDockerVerifier(
    private val runner: CommandRunner = CommandRunner { cmd, cwd ->
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (cwd != null) pb.directory(cwd)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        CommandOutcome(code, out, "")
    },
    private val image: String = DEFAULT_IMAGE,
    private val cacheEnabled: Boolean = true,
) {
    fun detectWorkspace(worktree: File): File? = com.suarez.coder.vps.BuildRootDetector.cargoRoot(worktree)

    fun isRustWorkspace(worktree: File): Boolean = detectWorkspace(worktree) != null

    fun dockerVerifyCommands(workspaceAbs: String, cache: CacheVolumes = CacheVolumes.NONE): List<List<String>> {
        val mount = "$workspaceAbs:/src"
        fun cargo(vararg args: String): List<String> =
            listOf(
                "docker", "run", "--rm",
                "-v", mount,
            ) + cache.dockerArgs() + listOf(
                "-w", "/src",
                image,
            ) + args
        // The slim image ships without rustfmt and clippy ("'cargo-fmt' is not installed for the
        // toolchain"), so the step that needs one installs it first inside its own container.
        fun withComponent(component: String, cargoCmd: String): List<String> =
            cargo("sh", "-c", "rustup component add $component >/dev/null 2>&1 || true; exec $cargoCmd")
        return listOf(
            withComponent("rustfmt", "cargo fmt --check"),
            withComponent("clippy", "cargo clippy -- -D warnings"),
            cargo("cargo", "test"),
        )
    }

    /**
     * Runs the checks. [repoKey] (e.g. `owner/repo`) names the per-repository target volume; when
     * null it is taken from the workspace's `origin` remote, and without one the target volume is
     * skipped (the registry volumes are still used).
     */
    fun verify(worktree: File, repoKey: String? = null): RustVerifyResult {
        val ws = detectWorkspace(worktree) ?: return RustVerifyResult(skipped = true, message = "not a rust workspace")
        val logs = StringBuilder()
        val cache = if (cacheEnabled) prepareCache(ws, repoKey, logs) else CacheVolumes.NONE
        val target = cache.target ?: return runChecks(ws, cache, logs)
        return synchronized(LOCKS.getOrPut(target) { Any() }) {
            KeptCargoBuild.renewTimes(ws, except = File(ws, "target"))
            runChecks(ws, cache, logs)
        }
    }

    private fun runChecks(ws: File, cache: CacheVolumes, logs: StringBuilder): RustVerifyResult {
        val cmds = dockerVerifyCommands(ws.absolutePath, cache)
        for (cmd in cmds) {
            val outcome = runner.run(cmd, ws)
            logs.append(cmd.joinToString(" ")).append('\n')
            logs.append(outcome.stdout).append(outcome.stderr)
            if (outcome.exitCode != 0) {
                return RustVerifyResult(
                    skipped = false,
                    ok = false,
                    exitCode = outcome.exitCode,
                    log = logs.toString(),
                )
            }
        }
        return RustVerifyResult(skipped = false, ok = true, exitCode = 0, log = logs.toString())
    }

    /** Creates (idempotently) the cache volumes; any volume that fails is left out. */
    internal fun prepareCache(ws: File, repoKey: String?, logs: StringBuilder): CacheVolumes {
        fun create(name: String): Boolean {
            val outcome = runCatching { runner.run(listOf("docker", "volume", "create", name), ws) }.getOrNull()
            val ok = outcome?.exitCode == 0
            if (!ok) logs.append("rust cache: volume $name unavailable, running without it\n")
            return ok
        }
        val registry = REGISTRY_VOLUME.takeIf { create(it) }
        val git = GIT_VOLUME.takeIf { create(it) }
        val key = repoKey?.takeIf { it.isNotBlank() } ?: originUrl(ws)
        val target = key?.let { targetVolumeName(it) }?.takeIf { create(it) }
        return CacheVolumes(registry = registry, git = git, target = target)
    }

    private fun originUrl(ws: File): String? =
        runCatching {
            runner.run(listOf("git", "-C", ws.absolutePath, "config", "--get", "remote.origin.url"), ws)
        }.getOrNull()
            ?.takeIf { it.exitCode == 0 }
            ?.stdout?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Named volumes to mount; a null entry is not mounted. */
    data class CacheVolumes(
        val registry: String? = null,
        val git: String? = null,
        val target: String? = null,
    ) {
        fun dockerArgs(): List<String> = buildList {
            registry?.let { addAll(listOf("-v", "$it:$CARGO_HOME/registry")) }
            git?.let { addAll(listOf("-v", "$it:$CARGO_HOME/git")) }
            target?.let { addAll(listOf("-v", "$it:$TARGET_DIR", "-e", "CARGO_TARGET_DIR=$TARGET_DIR")) }
        }

        companion object {
            val NONE = CacheVolumes()
        }
    }

    companion object {
        const val DEFAULT_IMAGE = "rust:1.92-slim-bookworm"

        /** `CARGO_HOME` of the official rust images. */
        const val CARGO_HOME = "/usr/local/cargo"
        const val TARGET_DIR = "/cargo-target"
        const val REGISTRY_VOLUME = "tessera-cargo-registry"
        const val GIT_VOLUME = "tessera-cargo-git"
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

        /**
         * Docker-safe, stable target volume name for a repository key or remote URL:
         * `tessera-cargo-target-<host-owner-repo>-<hash8>`. URL forms of the same repository
         * (https/ssh, `.git` suffix, case, credentials) map to the same name.
         */
        fun targetVolumeName(repoKey: String): String {
            val normalized = normalizeRepoKey(repoKey)
            val slug = normalized.replace(Regex("[^a-z0-9_.-]+"), "-").trim('-', '.', '_').take(48).ifEmpty { "repo" }
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(8)
            return "tessera-cargo-target-$slug-$hash"
        }

        /**
         * `https://user:tok@github.com/Owner/Repo.git`, `git@github.com:owner/repo` and
         * `owner/repo` -> `owner/repo` (the host is dropped: a bare `owner/repo` key must match the
         * remote URL of the same repository). Credentials never reach the volume name.
         */
        internal fun normalizeRepoKey(raw: String): String {
            var s = raw.trim().lowercase().removeSuffix("/").removeSuffix(".git")
            s = s.substringAfter("://")
            s = s.substringAfterLast('@')
            s = s.replace(':', '/')
            val parts = s.split('/').filter { it.isNotEmpty() }
            return parts.takeLast(2).joinToString("/")
        }
    }
}

data class RustVerifyResult(
    val skipped: Boolean,
    val ok: Boolean = skipped,
    val exitCode: Int = 0,
    val log: String = "",
    val message: String = "",
)
