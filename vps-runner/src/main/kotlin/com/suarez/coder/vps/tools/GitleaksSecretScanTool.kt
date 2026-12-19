package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException

/**
 * Scans a workspace directory for hard-coded secrets with `gitleaks` (MIT). The scan runs in `--no-git` mode, so it
 * reads files on disk and ignores git history.
 *
 * Off unless `TESSERA_GITLEAKS_TOOL` is truthy (`1`, `true`, `yes`, `on`). Fail-open: [scan] never throws. Every
 * failure returns a [Summary] with `ok = false` and a `fallbackReason`, and callers can continue without a scan.
 *
 * The result never contains secret values. Only the rule id, the file and the start line of each finding are read from
 * the report. The CLI also runs with `--redact` so raw values are masked in the report itself.
 *
 * The target must resolve inside the workspace. Paths with `..` segments, absolute paths outside the workspace, and
 * symlinks that point outside are all rejected. The CLI runs from an argument list with no shell.
 *
 * gitleaks exits 0 when it finds no leaks and 1 when it finds some. Both count as a successful scan. Any other exit
 * code fails open.
 *
 * @param workspaceRoot directory that bounds the scan target.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param timeoutMillis time limit for one scan.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 * @param maxFindings upper bound on [Summary.findings]. Values below 0 are raised to 0.
 */
class GitleaksSecretScanTool(
    workspaceRoot: File,
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val executable: String = DEFAULT_EXECUTABLE,
    maxFindings: Int = DEFAULT_MAX_FINDINGS,
) {
    private val maxFindings: Int = maxFindings.coerceAtLeast(0)
    private val workspace: File? = runCatching { workspaceRoot.canonicalFile }.getOrNull()

    /**
     * Compact, redacted scan result.
     *
     * @property ok true when the scan ran and its output parsed. False when the tool is off, a path was rejected, or the
     * CLI failed. [findingCount] is zero and [findings] is empty in that case.
     * @property findingCount number of leaks reported. Not capped by [maxFindings].
     * @property findings the first [maxFindings] leaks in report order.
     * @property truncated true when [findingCount] is larger than the number of [findings] returned.
     * @property fallbackReason why [ok] is false. Null on success.
     */
    data class Summary(
        val ok: Boolean,
        val findingCount: Int = 0,
        val findings: List<RedactedFinding> = emptyList(),
        val truncated: Boolean = false,
        val fallbackReason: String? = null,
    )

    /**
     * One leak location. It carries no secret value.
     *
     * @property ruleId gitleaks rule id, for example `aws-access-token`.
     * @property file path of the file, relative to the workspace when it lies inside it.
     * @property startLine 1-based line where the match starts, or 0 when the report omitted it.
     */
    data class RedactedFinding(val ruleId: String, val file: String, val startLine: Int)

    /** Scans [targetSubpath]. A relative path resolves against the workspace root. Never throws. */
    fun scan(targetSubpath: String = "."): Summary =
        try {
            if (isEnabled()) scanEnabled(targetSubpath) else failure(REASON_DISABLED)
        } catch (rejection: Rejection) {
            failure(rejection.reason)
        } catch (_: IOException) {
            failure(REASON_IO_ERROR)
        } catch (_: Throwable) {
            failure(REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean = envProvider(FLAG)?.trim()?.lowercase() in TRUTHY

    private fun scanEnabled(targetSubpath: String): Summary {
        val target = resolveInsideWorkspace(targetSubpath)
        val command =
            listOf(
                executable, "detect", "--no-git", "--source", target.path,
                "--report-format", "json", "--report-path", "-", "--redact",
            )
        val output =
            try {
                processRunner.run(command, timeoutMillis, MAX_OUTPUT_CHARS + 1)
            } catch (_: Exception) {
                return failure(REASON_CLI_UNAVAILABLE)
            }
        if (output.timedOut) return failure(REASON_CLI_TIMEOUT)
        if (output.exitCode !in ACCEPTED_EXIT_CODES) return failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        if (output.stdout.length > MAX_OUTPUT_CHARS) return failure(REASON_OUTPUT_TOO_LARGE)
        return parse(output.stdout, output.exitCode)
    }

    /** Parses the gitleaks JSON array. Reads only RuleID, File and StartLine. Throws [Rejection] on bad output. */
    private fun parse(raw: String, exitCode: Int): Summary {
        if (raw.isBlank()) {
            // Exit 0 with no report is a clean scan. Exit 1 promises leaks, so an empty report is a failure.
            return if (exitCode == 0) Summary(ok = true) else throw Rejection(REASON_MALFORMED_JSON)
        }
        val array =
            try {
                JSONArray(raw.trim())
            } catch (_: JSONException) {
                throw Rejection(REASON_MALFORMED_JSON)
            }
        val findings = mutableListOf<RedactedFinding>()
        for (i in 0 until array.length()) {
            if (findings.size >= maxFindings) break
            val item = array.optJSONObject(i) ?: continue
            findings +=
                RedactedFinding(
                    ruleId = clean(item.optString("RuleID")).ifEmpty { UNKNOWN },
                    file = relativize(clean(item.optString("File"))).ifEmpty { UNKNOWN },
                    startLine = item.optInt("StartLine", 0).coerceAtLeast(0),
                )
        }
        return Summary(
            ok = true,
            findingCount = array.length(),
            findings = findings,
            truncated = array.length() > findings.size,
        )
    }

    private fun relativize(file: String): String {
        val root = workspace ?: return file
        val prefix = root.path.trimEnd('/', '\\') + File.separator
        return if (file.startsWith(prefix)) file.removePrefix(prefix) else file
    }

    /** Collapses whitespace and cuts [text] so an odd field cannot flood the prompt. */
    private fun clean(text: String): String = text.replace(WHITESPACE, " ").trim().take(FIELD_MAX_CHARS)

    /** Resolves [path] to a canonical directory inside the workspace. Throws [Rejection] when that is not possible. */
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
        if (!resolved.exists()) throw Rejection(REASON_NOT_FOUND)
        return resolved
    }

    private fun failure(reason: String): Summary = Summary(ok = false, fallbackReason = reason)

    /** Internal control flow for rejected input and malformed output. [scan] maps it to a failed [Summary]. */
    private class Rejection(val reason: String) : RuntimeException(reason, null, false, false)

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_GITLEAKS_TOOL"

        const val DEFAULT_MAX_FINDINGS = 50
        const val DEFAULT_TIMEOUT_MILLIS = 120_000L
        const val DEFAULT_EXECUTABLE = "gitleaks"

        /** Upper bound on the JSON report read from stdout. A larger report fails open instead of being parsed partially. */
        const val MAX_OUTPUT_CHARS = 4_000_000

        /** 0 means no leaks. 1 means leaks were found. Both are successful scans. */
        private val ACCEPTED_EXIT_CODES = setOf(0, 1)

        private const val FIELD_MAX_CHARS = 200
        private const val UNKNOWN = "unknown"
        private val TRUTHY = setOf("1", "true", "yes", "on")
        private val WHITESPACE = Regex("\\s+")

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "gitleaks_unavailable"
        const val REASON_CLI_TIMEOUT = "gitleaks_timeout"
        const val REASON_CLI_EXIT_PREFIX = "gitleaks_exit_"
        const val REASON_OUTPUT_TOO_LARGE = "output_too_large"
        const val REASON_MALFORMED_JSON = "malformed_json"
        const val REASON_INVALID_WORKSPACE = "invalid_workspace"
        const val REASON_INVALID_PATH = "invalid_path"
        const val REASON_PATH_TRAVERSAL = "path_traversal"
        const val REASON_OUTSIDE_WORKSPACE = "path_outside_workspace"
        const val REASON_NOT_FOUND = "not_found"
        const val REASON_IO_ERROR = "io_error"
        const val REASON_INTERNAL_ERROR = "internal_error"
    }
}
