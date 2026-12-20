package com.suarez.coder.vps.codegraph

import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.VpsToolkitProbe
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional code-graph index for the worker, backed by the CodeGraph CLI (MIT, `codegraph`). The index lives in
 * `<worktree>/.codegraph/codegraph.db`; `.codegraph/` is added to the shared `info/exclude` so it is never committed.
 *
 * - The binary comes from `TESSERA_CODEGRAPH_BIN`, else `codegraph` on PATH. When it is absent every call returns a
 *   one-line fallback that points at `rg_search`. Nothing here throws.
 * - `init` runs once, in the background, when the worktree is ready. Each query first runs a short `sync` so edits
 *   are visible, unless the index is still building.
 * - Telemetry is off (`CODEGRAPH_TELEMETRY=0`). Commands get the same secret-stripped environment as other worktree
 *   commands (see [VpsLocalTools.runWithTimeout]).
 */
class CodeGraphCli internal constructor(
    private val worktree: File,
    private val binary: String?,
    private val indexTimeoutSec: Int = INDEX_TIMEOUT_SEC,
    private val queryTimeoutSec: Int = QUERY_TIMEOUT_SEC,
    private val syncTimeoutSec: Int = SYNC_TIMEOUT_SEC,
    private val maxOutputChars: Int = MAX_OUTPUT_CHARS,
    private val exec: (args: List<String>, timeoutSec: Int, environment: Map<String, String>) -> VpsLocalTools.CommandResult =
        { args, timeoutSec, environment -> VpsLocalTools.runWithTimeout(args, worktree, environment, timeoutSec) },
) {
    private enum class IndexState { NOT_STARTED, BUILDING, READY, FAILED }

    private val state = AtomicReference(IndexState.NOT_STARTED)
    private val initStarted = AtomicBoolean(false)

    /** True when a codegraph binary was found for this worker. */
    val available: Boolean get() = binary != null

    /**
     * Writes the `.codegraph/` exclude entry, then starts `codegraph init` on a daemon thread. Only the first call acts.
     * No-op when the binary is absent. Never throws.
     */
    fun startIndexInBackground() {
        val bin = binary ?: return
        if (!initStarted.compareAndSet(false, true)) return
        runCatching { ensureGitExcluded() }
        state.set(IndexState.BUILDING)
        val thread =
            Thread {
                val next =
                    runCatching {
                        if (exec(listOf(bin, "init", "--yes"), indexTimeoutSec, CODEGRAPH_ENV).exitCode == 0) IndexState.READY else IndexState.FAILED
                    }.getOrDefault(IndexState.FAILED)
                state.set(next)
            }
        thread.name = "codegraph-init"
        thread.isDaemon = true
        thread.start()
    }

    /** Relevant source and call paths for a free-text [query]. */
    fun explore(query: String): String = query("explore", listOf("explore", query))

    /** Callers of [symbol], at most 30. */
    fun callers(symbol: String): String = query("callers", listOf("callers", symbol, "--limit", "30", "--json"))

    /** Symbols affected by changing [symbol], two hops deep. */
    fun impact(symbol: String): String = query("impact", listOf("impact", symbol, "--depth", "2", "--json"))

    private fun query(
        label: String,
        args: List<String>,
    ): String {
        val bin = binary ?: return "codegraph is not installed on this worker; use rg_search instead."
        return runCatching {
            if (!isSafeArg(args[1])) return "codegraph $label: invalid argument; use rg_search instead."
            var note = ""
            when (state.get()) {
                IndexState.NOT_STARTED -> return "codegraph index not started; use rg_search instead."
                IndexState.FAILED -> return "codegraph index failed; use rg_search instead."
                IndexState.BUILDING -> note = "index still building; results may be partial.\n"
                IndexState.READY -> exec(listOf(bin, "sync"), syncTimeoutSec, CODEGRAPH_ENV)
            }
            val result = exec(listOf(bin) + args, queryTimeoutSec, CODEGRAPH_ENV)
            when {
                result.exitCode == TIMEOUT_EXIT -> "codegraph $label timed out; use rg_search instead."
                result.exitCode != 0 -> "codegraph $label failed (exit ${result.exitCode}); use rg_search instead."
                result.output.isBlank() -> "${note}codegraph $label: no results; try rg_search."
                else -> note + capOutput(result.output)
            }
        }.getOrElse { "codegraph $label error (${it.javaClass.simpleName}); use rg_search instead." }
    }

    /** Output cap, like rg_search: longer text is cut and a marker says so. */
    internal fun capOutput(text: String): String =
        if (text.length <= maxOutputChars) {
            text
        } else {
            text.take(maxOutputChars) + "\n$TRUNCATED_MARKER: output capped at $maxOutputChars chars"
        }

    /** Adds `.codegraph/` to the common git dir's `info/exclude` (shared by all worktrees). Idempotent. */
    private fun ensureGitExcluded() {
        val commonDir =
            exec(
                listOf("git", "-C", worktree.absolutePath, "rev-parse", "--path-format=absolute", "--git-common-dir"),
                GIT_TIMEOUT_SEC,
                emptyMap(),
            ).takeIf { it.exitCode == 0 }
                ?.output
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(::File)
                ?: File(worktree, ".git").takeIf { it.isDirectory }
                ?: return
        val exclude = File(commonDir, "info/exclude")
        val existing = if (exclude.isFile) exclude.readText() else ""
        if (existing.lines().any { it.trim() == EXCLUDE_ENTRY || it.trim() == ".codegraph" }) return
        exclude.parentFile?.mkdirs()
        val separator = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
        exclude.appendText("$separator$EXCLUDE_ENTRY\n")
    }

    companion object {
        const val ENV_BIN = "TESSERA_CODEGRAPH_BIN"
        const val INDEX_TIMEOUT_SEC = 300
        const val QUERY_TIMEOUT_SEC = 20
        const val SYNC_TIMEOUT_SEC = 10
        const val MAX_OUTPUT_CHARS = 8_000
        const val TRUNCATED_MARKER = "CODEGRAPH_TRUNCATED"
        const val EXCLUDE_ENTRY = ".codegraph/"
        private const val GIT_TIMEOUT_SEC = 10
        private const val TIMEOUT_EXIT = 124
        private const val MAX_ARG_CHARS = 200
        private val CODEGRAPH_ENV = mapOf("CODEGRAPH_TELEMETRY" to "0")

        /**
         * `TESSERA_CODEGRAPH_BIN` when set (a path must be executable; a bare name must be on PATH), else
         * `codegraph` on PATH, else null. An invalid explicit setting yields null rather than a silent fallback.
         */
        fun resolveBinary(
            env: (String) -> String? = System::getenv,
            onPath: (String) -> Boolean = VpsToolkitProbe::onPath,
        ): String? {
            val configured = env(ENV_BIN)?.trim()?.takeIf { it.isNotEmpty() }
            if (configured != null) {
                return if (configured.contains('/')) {
                    configured.takeIf { path -> File(path).let { it.isFile && it.canExecute() } }
                } else {
                    configured.takeIf { onPath(it) }
                }
            }
            return "codegraph".takeIf { onPath(it) }
        }

        /** Worker factory for one job worktree. */
        fun create(
            worktree: File,
            env: (String) -> String? = System::getenv,
        ): CodeGraphCli = CodeGraphCli(worktree, resolveBinary(env))

        /** Rejects blank, over-long, multi-line or option-like arguments. They go to argv, never to a shell. */
        internal fun isSafeArg(arg: String): Boolean =
            arg.isNotBlank() &&
                arg.length <= MAX_ARG_CHARS &&
                !arg.startsWith("-") &&
                arg.none { it == '\n' || it == '\r' || it == '\u0000' }
    }
}
