package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit

/**
 * P29e: runs a jq or yq expression against a workspace JSON or YAML file.
 *
 * `.json` files go to `jq` (MIT). `.yaml` and `.yml` files go to `yq` (MIT, mikefarah). Both CLIs must be installed on
 * the VPS `PATH`.
 *
 * Off unless `TESSERA_STRUCTURED_QUERY_TOOL` is truthy (`1`, `true`, `yes`, `on`). Fail-open: [query] never throws.
 * Every failure returns a [Result] with `ok = false` and a [Result.failureReason].
 *
 * Input rules:
 * - The file path resolves inside the workspace. Any `..` segment is rejected. Symlinks resolve before the containment
 *   check, so a link that points outside the workspace is rejected.
 * - The expression is 1 to [MAX_EXPRESSION_CHARS] chars, may not start with `-`, and may not contain NUL.
 *   A leading dash would be read as a CLI option (for example `-i`, which edits the file in place for `yq`).
 *
 * The CLI runs from an argument list with no shell. Commands are `jq -r -- <expr> <file>` and `yq -r <expr> <file>`.
 * Stdout is capped at [maxOutputChars]. A longer result is cut and [Result.truncated] is set.
 *
 * @param workspaceRoot directory that bounds every readable file.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param maxOutputChars upper bound on returned output, in chars. Values below 1 are raised to 1.
 * @param timeoutMillis time limit for one CLI run.
 * @param jqExecutable jq name or path. Looked up on `PATH` when it has no directory part.
 * @param yqExecutable yq name or path. Looked up on `PATH` when it has no directory part.
 */
class StructuredJsonQueryTool(
    workspaceRoot: File,
    private val processRunner: ProcessRunner = CommandProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val jqExecutable: String = DEFAULT_JQ_EXECUTABLE,
    private val yqExecutable: String = DEFAULT_YQ_EXECUTABLE,
) {
    private val maxOutputChars: Int = maxOutputChars.coerceIn(1, Int.MAX_VALUE - 1)
    private val workspace: File? = runCatching { workspaceRoot.canonicalFile }.getOrNull()

    /** The CLI that handles a query. */
    enum class QueryEngine { JQ, YQ }

    /**
     * Outcome of one query.
     *
     * @property ok true when [output] holds the query result.
     * @property output CLI stdout, at most `maxOutputChars` long. Empty on failure.
     * @property truncated true when stdout was cut to fit `maxOutputChars`.
     * @property engine CLI that ran. Null when the call failed before a CLI was chosen.
     * @property failureReason why the call failed. Null on success.
     */
    data class Result(
        val ok: Boolean,
        val output: String,
        val truncated: Boolean,
        val engine: QueryEngine? = null,
        val failureReason: String? = null,
    )

    /** Captured output of one CLI run. [timedOut] is true when the process was killed at the time limit. */
    data class ProcessResult(
        val exitCode: Int,
        val stdout: String,
        val timedOut: Boolean = false,
    )

    /**
     * Runs an external command without a shell. Throws when the executable cannot be started. [query] treats any
     * exception from the runner as "CLI unavailable".
     */
    fun interface ProcessRunner {
        /** Returns the exit code and at most [maxStdoutChars] chars of stdout. */
        fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessResult
    }

    /**
     * Runs [expression] against the file at [filePath]. A relative path resolves against the workspace root.
     * Never throws.
     */
    fun query(filePath: String, expression: String): Result =
        try {
            if (isEnabled()) queryEnabled(filePath, expression) else failure(REASON_DISABLED)
        } catch (rejection: Rejection) {
            failure(rejection.reason)
        } catch (_: Throwable) {
            failure(REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean = envProvider(FLAG)?.trim()?.lowercase() in TRUTHY

    private fun queryEnabled(filePath: String, expression: String): Result {
        validateExpression(expression)
        val file = resolveInsideWorkspace(filePath)
        val engine = engineFor(file)
        val command = buildCommand(engine, expression, file)
        val output =
            try {
                processRunner.run(command, timeoutMillis, maxOutputChars + 1)
            } catch (_: Exception) {
                return failure(REASON_CLI_UNAVAILABLE, engine)
            }
        if (output.timedOut) return failure(REASON_CLI_TIMEOUT, engine)
        if (output.exitCode != 0) return failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}", engine)
        val (text, truncated) = clip(output.stdout)
        return Result(ok = true, output = text, truncated = truncated, engine = engine)
    }

    /** Throws [Rejection] when the expression is empty, too long, or could be read as a CLI option. */
    private fun validateExpression(expression: String) {
        if (expression.isBlank()) throw Rejection(REASON_EMPTY_EXPRESSION)
        if (expression.length > MAX_EXPRESSION_CHARS) throw Rejection(REASON_EXPRESSION_TOO_LONG)
        if ('\u0000' in expression || expression.trimStart().startsWith('-')) {
            throw Rejection(REASON_INVALID_EXPRESSION)
        }
    }

    /** Resolves [filePath] to a canonical file inside the workspace. Throws [Rejection] when that is not possible. */
    private fun resolveInsideWorkspace(filePath: String): File {
        val root = workspace ?: throw Rejection(REASON_INVALID_WORKSPACE)
        if (filePath.isBlank() || '\u0000' in filePath) throw Rejection(REASON_INVALID_PATH)
        if (filePath.split('/', '\\').any { it == ".." }) throw Rejection(REASON_PATH_TRAVERSAL)
        val requested = File(filePath)
        val candidate = if (requested.isAbsolute) requested else File(root, filePath)
        val resolved =
            try {
                candidate.canonicalFile
            } catch (_: IOException) {
                throw Rejection(REASON_INVALID_PATH)
            }
        if (!resolved.toPath().startsWith(root.toPath())) throw Rejection(REASON_OUTSIDE_WORKSPACE)
        if (!resolved.isFile) throw Rejection(REASON_NOT_FOUND)
        if (!resolved.canRead()) throw Rejection(REASON_NOT_READABLE)
        return resolved
    }

    /** Picks the CLI from the file extension. Throws [Rejection] for any other extension. */
    private fun engineFor(file: File): QueryEngine =
        when (file.extension.lowercase()) {
            "json" -> QueryEngine.JQ
            "yaml", "yml" -> QueryEngine.YQ
            else -> throw Rejection(REASON_UNSUPPORTED_FORMAT)
        }

    /** Builds the argument list. The expression and the canonical file path are separate arguments, never shell text. */
    private fun buildCommand(engine: QueryEngine, expression: String, file: File): List<String> =
        when (engine) {
            QueryEngine.JQ -> listOf(jqExecutable, "-r", "--", expression, file.path)
            QueryEngine.YQ -> listOf(yqExecutable, "-r", expression, file.path)
        }

    /** Cuts [text] to `maxOutputChars`, dropping a trailing high surrogate so no emoji is split in two. */
    private fun clip(text: String): Pair<String, Boolean> {
        if (text.length <= maxOutputChars) return text to false
        var end = maxOutputChars
        if (Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end) to true
    }

    private fun failure(reason: String, engine: QueryEngine? = null): Result =
        Result(ok = false, output = "", truncated = false, engine = engine, failureReason = reason)

    /** Internal control flow for rejected input. [query] maps it to a failed [Result]. */
    private class Rejection(val reason: String) : RuntimeException(reason, null, false, false)

    /** Runs a command through [ProcessBuilder]. Stdout goes to a temp file and stderr is discarded. */
    object CommandProcessRunner : ProcessRunner {
        override fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessResult {
            // A temp file avoids a pipe that must be drained. waitFor enforces the time limit.
            val stdoutFile = File.createTempFile("structured-query-", ".out")
            try {
                val process =
                    ProcessBuilder(command)
                        .redirectOutput(stdoutFile)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                process.outputStream.close()
                if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    return ProcessResult(exitCode = -1, stdout = "", timedOut = true)
                }
                val stdout = stdoutFile.reader(Charsets.UTF_8).use { readBounded(it, maxStdoutChars) }
                return ProcessResult(exitCode = process.exitValue(), stdout = stdout)
            } finally {
                stdoutFile.delete()
            }
        }

        private const val READ_CHUNK = 8192

        /** Reads at most [limit] chars so a huge result never loads whole into memory. */
        private fun readBounded(reader: Reader, limit: Int): String {
            val out = StringBuilder(minOf(limit, READ_CHUNK).coerceAtLeast(0))
            val buffer = CharArray(READ_CHUNK)
            while (out.length < limit) {
                val read = reader.read(buffer, 0, minOf(buffer.size, limit - out.length))
                if (read < 0) break
                out.append(buffer, 0, read)
            }
            return out.toString()
        }
    }

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_STRUCTURED_QUERY_TOOL"

        const val MAX_EXPRESSION_CHARS = 512
        const val DEFAULT_MAX_OUTPUT_CHARS = 20_000
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        const val DEFAULT_JQ_EXECUTABLE = "jq"
        const val DEFAULT_YQ_EXECUTABLE = "yq"

        private val TRUTHY = setOf("1", "true", "yes", "on")

        const val REASON_DISABLED = "disabled"
        const val REASON_EMPTY_EXPRESSION = "empty_expression"
        const val REASON_EXPRESSION_TOO_LONG = "expression_too_long"
        const val REASON_INVALID_EXPRESSION = "invalid_expression"
        const val REASON_INVALID_WORKSPACE = "invalid_workspace"
        const val REASON_INVALID_PATH = "invalid_path"
        const val REASON_PATH_TRAVERSAL = "path_traversal"
        const val REASON_OUTSIDE_WORKSPACE = "path_outside_workspace"
        const val REASON_NOT_FOUND = "not_found"
        const val REASON_NOT_READABLE = "not_readable"
        const val REASON_UNSUPPORTED_FORMAT = "unsupported_format"
        const val REASON_CLI_UNAVAILABLE = "cli_unavailable"
        const val REASON_CLI_TIMEOUT = "cli_timeout"
        const val REASON_CLI_EXIT_PREFIX = "cli_exit_"
        const val REASON_INTERNAL_ERROR = "internal_error"
    }
}
