package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException

/**
 * Compares two workspace files with `difft`, the difftastic structural differ (MIT, Wilfred Hughes). Difftastic parses
 * each file and diffs the syntax trees, so formatting-only edits do not show up as changes.
 *
 * Off unless `TESSERA_DIFFTASTIC_TOOL` is truthy (`1`, `true`, `yes`, `on`). Fail-open: no public method throws. When
 * the tool is off, a path is rejected, or the CLI fails, the method returns `ok = false` with a `fallbackReason`. Callers
 * should then run their own text diff.
 *
 * Both paths resolve inside the workspace. Symlinks resolve before the containment check, as in [MarkItDownTool]. The CLI
 * runs from an argument list with no shell and receives canonical absolute paths only.
 *
 * [structuralDiff] runs `difft --check-only --exit-code` first. When the syntax trees match, it returns with
 * `astIdentical = true` and skips the full diff. Files that differ only in formatting or whitespace count as identical.
 *
 * @param workspaceRoot directory that bounds every readable path.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param timeoutMillis time limit for one CLI run.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 */
class DifftasticTool(
    workspaceRoot: File,
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val executable: String = DEFAULT_EXECUTABLE,
) {
    private val workspace: File? = runCatching { workspaceRoot.canonicalFile }.getOrNull()

    /**
     * Outcome of an AST comparison.
     *
     * @property ok true when difft answered. False when the tool is off, a path was rejected, or the CLI failed.
     * @property hasAstChanges true when the syntax trees differ. Also true when [ok] is false, so an unknown result never
     * lets a caller skip its review.
     * @property fallbackReason why [ok] is false. Null on success.
     */
    data class AstCheck(
        val ok: Boolean,
        val hasAstChanges: Boolean,
        val fallbackReason: String? = null,
    )

    /**
     * Outcome of a structural diff.
     *
     * @property ok true when difft answered, including the fast skip for identical syntax trees.
     * @property diff inline structural diff text, at most `maxOutputChars` long. Empty when [astIdentical] or on failure.
     * @property truncated true when the diff text was cut to fit `maxOutputChars`.
     * @property astIdentical true when the syntax trees match, so no diff was computed.
     * @property fallbackReason why [ok] is false. Null on success.
     */
    data class DiffResult(
        val ok: Boolean,
        val diff: String,
        val truncated: Boolean,
        val astIdentical: Boolean,
        val fallbackReason: String? = null,
    )

    /**
     * Reports whether the syntax trees of [beforePath] and [afterPath] differ. Relative paths resolve against the
     * workspace root. Never throws.
     */
    fun hasAstChanges(beforePath: String, afterPath: String): AstCheck =
        try {
            if (isEnabled()) checkEnabled(beforePath, afterPath) else unknownCheck(REASON_DISABLED)
        } catch (failure: Failure) {
            unknownCheck(failure.reason)
        } catch (_: IOException) {
            unknownCheck(REASON_IO_ERROR)
        } catch (_: Throwable) {
            unknownCheck(REASON_INTERNAL_ERROR)
        }

    /**
     * Produces a structural diff of [beforePath] and [afterPath]. Returns an empty diff without running the full diff when
     * the syntax trees match. Relative paths resolve against the workspace root. Never throws.
     *
     * @param maxOutputChars upper bound on the returned diff, in chars. Values below 1 are raised to 1.
     */
    fun structuralDiff(
        beforePath: String,
        afterPath: String,
        maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    ): DiffResult =
        try {
            if (isEnabled()) {
                diffEnabled(beforePath, afterPath, maxOutputChars.coerceIn(1, Int.MAX_VALUE - 1))
            } else {
                failedDiff(REASON_DISABLED)
            }
        } catch (failure: Failure) {
            failedDiff(failure.reason)
        } catch (_: IOException) {
            failedDiff(REASON_IO_ERROR)
        } catch (_: Throwable) {
            failedDiff(REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean = envProvider(FLAG)?.trim()?.lowercase() in TRUTHY

    private fun checkEnabled(beforePath: String, afterPath: String): AstCheck {
        val (before, after) = resolvePair(beforePath, afterPath)
        return AstCheck(ok = true, hasAstChanges = hasChanges(before, after))
    }

    private fun diffEnabled(beforePath: String, afterPath: String, limit: Int): DiffResult {
        val (before, after) = resolvePair(beforePath, afterPath)
        if (!hasChanges(before, after)) {
            return DiffResult(ok = true, diff = "", truncated = false, astIdentical = true)
        }
        val output =
            runCli(
                command = listOf(executable, "--display", "inline", "--color", "never", before.path, after.path),
                maxStdoutChars = limit + 1,
            )
        if (output.exitCode != EXIT_SUCCESS) throw Failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        val (text, truncated) = clip(output.stdout, limit)
        return DiffResult(ok = true, diff = text, truncated = truncated, astIdentical = false)
    }

    /** Runs `difft --check-only`. Returns true when the syntax trees differ. Throws [Failure] on any CLI error. */
    private fun hasChanges(before: File, after: File): Boolean {
        // Check mode prints nothing, so no stdout is needed.
        val output = runCli(listOf(executable, "--check-only", "--exit-code", before.path, after.path), maxStdoutChars = 0)
        return when (output.exitCode) {
            EXIT_SUCCESS -> false
            EXIT_FOUND_CHANGES -> true
            else -> throw Failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        }
    }

    private fun runCli(command: List<String>, maxStdoutChars: Int): ProcessOutput {
        val output =
            try {
                processRunner.run(command, timeoutMillis, maxStdoutChars)
            } catch (_: Exception) {
                throw Failure(REASON_CLI_UNAVAILABLE)
            }
        if (output.timedOut) throw Failure(REASON_CLI_TIMEOUT)
        return output
    }

    private fun resolvePair(beforePath: String, afterPath: String): Pair<File, File> =
        resolveInsideWorkspace(beforePath) to resolveInsideWorkspace(afterPath)

    /** Resolves [path] to a canonical file inside the workspace. Throws [Failure] when that is not possible. */
    private fun resolveInsideWorkspace(path: String): File {
        val root = workspace ?: throw Failure(REASON_INVALID_WORKSPACE)
        if (path.isBlank() || '\u0000' in path) throw Failure(REASON_INVALID_PATH)
        if (path.split('/', '\\').any { it == ".." }) throw Failure(REASON_PATH_TRAVERSAL)
        val requested = File(path)
        val candidate = if (requested.isAbsolute) requested else File(root, path)
        val resolved =
            try {
                candidate.canonicalFile
            } catch (_: IOException) {
                throw Failure(REASON_INVALID_PATH)
            }
        if (!resolved.toPath().startsWith(root.toPath())) throw Failure(REASON_OUTSIDE_WORKSPACE)
        if (!resolved.isFile) throw Failure(REASON_NOT_FOUND)
        if (!resolved.canRead()) throw Failure(REASON_NOT_READABLE)
        return resolved
    }

    /** Cuts [text] to [limit] chars, dropping a trailing high surrogate so no emoji is split in two. */
    private fun clip(text: String, limit: Int): Pair<String, Boolean> {
        if (text.length <= limit) return text to false
        var end = limit
        if (Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end) to true
    }

    private fun unknownCheck(reason: String): AstCheck =
        AstCheck(ok = false, hasAstChanges = true, fallbackReason = reason)

    private fun failedDiff(reason: String): DiffResult =
        DiffResult(ok = false, diff = "", truncated = false, astIdentical = false, fallbackReason = reason)

    /** Internal control flow for rejected input and CLI failures. The public methods map it to a failed result. */
    private class Failure(val reason: String) : RuntimeException(reason, null, false, false)

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_DIFFTASTIC_TOOL"

        const val DEFAULT_MAX_OUTPUT_CHARS = 40_000
        const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        const val DEFAULT_EXECUTABLE = "difft"

        private const val EXIT_SUCCESS = 0
        private const val EXIT_FOUND_CHANGES = 1

        private val TRUTHY = setOf("1", "true", "yes", "on")

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "difft_unavailable"
        const val REASON_CLI_TIMEOUT = "difft_timeout"
        const val REASON_CLI_EXIT_PREFIX = "difft_exit_"
        const val REASON_INVALID_WORKSPACE = "invalid_workspace"
        const val REASON_INVALID_PATH = "invalid_path"
        const val REASON_PATH_TRAVERSAL = "path_traversal"
        const val REASON_OUTSIDE_WORKSPACE = "path_outside_workspace"
        const val REASON_NOT_FOUND = "not_found"
        const val REASON_NOT_READABLE = "not_readable"
        const val REASON_IO_ERROR = "io_error"
        const val REASON_INTERNAL_ERROR = "internal_error"
    }
}
