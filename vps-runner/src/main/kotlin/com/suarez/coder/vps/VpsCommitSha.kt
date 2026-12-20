package com.suarez.coder.vps

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Deployed commit SHA for `/v2/health`. Resolved once per process and never throws.
 *
 * Order: `TESSERA_COMMIT_SHA` env var, then `git rev-parse --short HEAD` in the runner working directory
 * (2 s cap), then [UNKNOWN]. Returned values are 7 to 12 lowercase hex characters, or [UNKNOWN].
 *
 * The git lookup passes the working directory as `safe.directory`. A checkout owned by another OS user (for example
 * a root-owned clone read by the runner service) otherwise fails with "dubious ownership" and reports [UNKNOWN].
 * Only that one directory is trusted, and only for this single read-only command.
 */
object VpsCommitSha {
    const val UNKNOWN = "unknown"
    const val ENV_KEY = "TESSERA_COMMIT_SHA"

    private const val GIT_TIMEOUT_SEC = 2L
    private const val MAX_LEN = 12
    private val SHA_REGEX = Regex("[0-9a-f]{7,40}")

    /** Resolved on first access. [com.suarez.coder.vps.VpsHttpServer.start] touches it so the lookup runs at startup. */
    val value: String by lazy {
        runCatching {
            resolveWith(
                envValue = System.getenv(ENV_KEY),
                gitShortHead = { gitShortHead(File(System.getProperty("user.dir") ?: ".")) },
            )
        }.getOrDefault(UNKNOWN)
    }

    /** Pure resolution step, split out so tests can supply the env value and the git lookup. */
    internal fun resolveWith(
        envValue: String?,
        gitShortHead: () -> String?,
    ): String {
        normalize(envValue)?.let { return it }
        normalize(runCatching { gitShortHead() }.getOrNull())?.let { return it }
        return UNKNOWN
    }

    private fun normalize(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (SHA_REGEX.matches(candidate)) candidate.take(MAX_LEN) else null
    }

    /** Runs `git rev-parse --short HEAD` in [workingDir]. Returns null on any failure, including a missing git binary. */
    internal fun gitShortHead(workingDir: File): String? =
        runCatching {
            val dir = workingDir.absolutePath
            val process =
                ProcessBuilder("git", "-c", "safe.directory=$dir", "-C", dir, "rev-parse", "--short", "HEAD")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            if (!process.waitFor(GIT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return@runCatching null
            }
            if (process.exitValue() != 0) return@runCatching null
            process.inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrNull()
}
