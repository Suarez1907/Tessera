package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit

/**
 * Converts a workspace document to Markdown with Microsoft's `markitdown` CLI (MIT). The CLI handles PDF, DOCX, XLSX,
 * PPTX, HTML and similar formats.
 *
 * Off unless `TESSERA_MARKITDOWN_TOOL` is truthy (`1`, `true`, `yes`, `on`). Fail-open: [convert] never throws. Every
 * failure returns a [Result] with `ok = false`. When the CLI cannot be started and the file is plain text, the tool reads
 * the file as UTF-8 instead and sets `usedFallback = true`.
 *
 * Paths resolve inside the workspace only. Symlinks resolve before the containment check, so a link that points outside
 * the workspace is rejected. The CLI runs from an argument list with no shell.
 *
 * @param workspaceRoot directory that bounds every readable path.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param maxOutputChars upper bound on returned Markdown, in chars. Values below 1 are raised to 1.
 * @param timeoutMillis time limit for one CLI run.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 */
class MarkItDownTool(
    workspaceRoot: File,
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val executable: String = DEFAULT_EXECUTABLE,
) {
    private val maxOutputChars: Int = maxOutputChars.coerceIn(1, Int.MAX_VALUE - 1)
    private val workspace: File? = runCatching { workspaceRoot.canonicalFile }.getOrNull()

    /**
     * Outcome of one conversion.
     *
     * @property ok true when [markdown] holds usable content.
     * @property markdown Markdown text, at most `maxOutputChars` long. Empty on failure.
     * @property truncated true when the source text was cut to fit `maxOutputChars`.
     * @property usedFallback true when the CLI was unavailable and the plain-text reader supplied [markdown].
     * @property fallbackReason why the fallback ran, or why the call failed. Null on a plain CLI success.
     */
    data class Result(
        val ok: Boolean,
        val markdown: String,
        val truncated: Boolean,
        val usedFallback: Boolean = false,
        val fallbackReason: String? = null,
    )

    /**
     * Converts the file at [path]. A relative path resolves against the workspace root. Never throws.
     */
    fun convert(path: String): Result =
        try {
            if (isEnabled()) convertEnabled(path) else failure(REASON_DISABLED)
        } catch (rejection: Rejection) {
            failure(rejection.reason)
        } catch (_: IOException) {
            failure(REASON_IO_ERROR)
        } catch (_: Throwable) {
            failure(REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean = envProvider(FLAG)?.trim()?.lowercase() in TRUTHY

    private fun convertEnabled(path: String): Result {
        val file = resolveInsideWorkspace(path)
        val plainText = file.extension.lowercase() in PLAIN_TEXT_EXTENSIONS
        val output =
            try {
                processRunner.run(listOf(executable, file.path), timeoutMillis, maxOutputChars + 1)
            } catch (_: Exception) {
                return fallbackOrFailure(file, plainText, REASON_CLI_UNAVAILABLE)
            }
        if (output.timedOut) return failure(REASON_CLI_TIMEOUT)
        if (output.exitCode != 0) return failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        val (text, truncated) = clip(output.stdout)
        return Result(ok = true, markdown = text, truncated = truncated)
    }

    /** Resolves [path] to a canonical file inside the workspace. Throws [Rejection] when that is not possible. */
    private fun resolveInsideWorkspace(path: String): File {
        val root = workspace ?: throw Rejection(REASON_INVALID_WORKSPACE)
        if (path.isBlank() || '\u0000' in path) throw Rejection(REASON_INVALID_PATH)
        if (path.split('/', '\\').any { it == ".." }) throw Rejection(REASON_PATH_TRAVERSAL)
        val requested = File(path)
        val candidate = if (requested.isAbsolute) requested else File(root, path)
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

    private fun fallbackOrFailure(file: File, plainText: Boolean, reason: String): Result {
        if (!plainText) return failure(reason)
        val text = file.reader(Charsets.UTF_8).use { readBounded(it, maxOutputChars + 1) }
        val (clipped, truncated) = clip(text)
        return Result(
            ok = true,
            markdown = clipped,
            truncated = truncated,
            usedFallback = true,
            fallbackReason = reason,
        )
    }

    /** Cuts [text] to `maxOutputChars`, dropping a trailing high surrogate so no emoji is split in two. */
    private fun clip(text: String): Pair<String, Boolean> {
        if (text.length <= maxOutputChars) return text to false
        var end = maxOutputChars
        if (Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end) to true
    }

    private fun failure(reason: String): Result =
        Result(ok = false, markdown = "", truncated = false, fallbackReason = reason)

    /** Internal control flow for rejected input. [convert] maps it to a failed [Result]. */
    private class Rejection(val reason: String) : RuntimeException(reason, null, false, false)

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_MARKITDOWN_TOOL"

        const val DEFAULT_MAX_OUTPUT_CHARS = 40_000
        const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        const val DEFAULT_EXECUTABLE = "markitdown"

        /** Extensions read as UTF-8 when the CLI is unavailable. */
        val PLAIN_TEXT_EXTENSIONS: Set<String> = setOf("md", "txt", "json", "csv", "xml", "yaml", "yml")

        private val TRUTHY = setOf("1", "true", "yes", "on")

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "markitdown_unavailable"
        const val REASON_CLI_TIMEOUT = "markitdown_timeout"
        const val REASON_CLI_EXIT_PREFIX = "markitdown_exit_"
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

/** Runs an external command without a shell. */
fun interface ProcessRunner {
    /**
     * Runs [command] and returns its exit code and at most [maxStdoutChars] characters of stdout.
     *
     * Throws when the executable cannot be started. [MarkItDownTool] treats any exception as "CLI unavailable".
     */
    fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessOutput
}

/**
 * @property exitCode process exit status. Meaningless when [timedOut] is true.
 * @property stdout captured stdout, possibly cut short at the caller's limit.
 * @property timedOut true when the process did not exit within the time limit and was killed.
 */
data class ProcessOutput(
    val exitCode: Int,
    val stdout: String,
    val timedOut: Boolean = false,
)

/** [ProcessRunner] backed by [ProcessBuilder]. Stderr is discarded. */
object SystemProcessRunner : ProcessRunner {
    override fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessOutput {
        // Stdout goes to a temp file. That avoids a pipe that must be drained, and waitFor enforces the timeout.
        val stdoutFile = File.createTempFile("markitdown-", ".out")
        try {
            val process =
                ProcessBuilder(command)
                    .redirectOutput(stdoutFile)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            process.outputStream.close()
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return ProcessOutput(exitCode = -1, stdout = "", timedOut = true)
            }
            val stdout = stdoutFile.reader(Charsets.UTF_8).use { readBounded(it, maxStdoutChars) }
            return ProcessOutput(exitCode = process.exitValue(), stdout = stdout)
        } finally {
            stdoutFile.delete()
        }
    }
}

private const val READ_CHUNK = 8192

/** Reads at most [limit] chars from [reader] so a huge file or stream never loads whole into memory. */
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
