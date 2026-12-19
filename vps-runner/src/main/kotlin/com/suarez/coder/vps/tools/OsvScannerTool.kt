package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Scans a workspace directory for known vulnerabilities with `osv-scanner`, Google's CLI (Apache-2.0). The scanner reads
 * lockfiles and manifests, then matches package versions against the OSV advisory database.
 *
 * Off unless `TESSERA_OSV_SCANNER_TOOL` is truthy (`1`, `true`, `yes`, `on`). Fail-open: [scan] never throws. Every
 * failure returns a [Summary] with `ok = false` and a `fallbackReason`, and callers can continue without a scan.
 *
 * The target directory must resolve inside the workspace. Paths with `..` segments, absolute paths outside the workspace,
 * and symlinks that point outside are all rejected. The CLI runs from an argument list with no shell.
 *
 * osv-scanner exits 0 when it finds no vulnerabilities and 1 when it finds some. Both count as a successful scan. Any
 * other exit code, including 128 (no package sources found), fails open.
 *
 * @param workspaceRoot directory that bounds the scan target.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param timeoutMillis time limit for one scan. Advisory lookups can take a while on large trees.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 * @param maxFindings upper bound on [Summary.findings]. Values below 0 are raised to 0.
 */
class OsvScannerTool(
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
     * Compact scan result, sized for an LLM prompt.
     *
     * @property ok true when the scan ran and its output parsed. False when the tool is off, a path was rejected, or the
     * CLI failed. Counts are zero and [findings] is empty in that case.
     * @property vulnerabilityCount number of distinct (advisory id, package version) pairs. Not capped by [maxFindings].
     * @property highSeverityCount how many of those pairs are HIGH or CRITICAL. An advisory counts as high when its
     * `database_specific.severity` is HIGH or CRITICAL, or when its group score is CVSS 7.0 or higher.
     * @property findings the first [maxFindings] vulnerabilities in scan order.
     * @property truncated true when [vulnerabilityCount] is larger than the number of [findings] returned.
     * @property fallbackReason why [ok] is false. Null on success.
     */
    data class Summary(
        val ok: Boolean,
        val vulnerabilityCount: Int = 0,
        val highSeverityCount: Int = 0,
        val findings: List<Finding> = emptyList(),
        val truncated: Boolean = false,
        val fallbackReason: String? = null,
    )

    /**
     * One vulnerable package version.
     *
     * @property id advisory id, for example `GHSA-...` or `CVE-...`.
     * @property packageName name of the affected package, or `unknown` when the scanner omitted it.
     * @property summary one-line advisory text. Whitespace is collapsed, and the text is cut to 200 chars.
     */
    data class Finding(val id: String, val packageName: String, val summary: String)

    /**
     * Scans [targetSubpath] for known vulnerabilities. A relative path resolves against the workspace root. Never throws.
     */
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
        val command = listOf(executable, "scan", "--format", "json", "-r", target.path)
        val output =
            try {
                processRunner.run(command, timeoutMillis, MAX_OUTPUT_CHARS + 1)
            } catch (_: Exception) {
                return failure(REASON_CLI_UNAVAILABLE)
            }
        if (output.timedOut) return failure(REASON_CLI_TIMEOUT)
        if (output.exitCode !in ACCEPTED_EXIT_CODES) return failure("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        if (output.stdout.length > MAX_OUTPUT_CHARS) return failure(REASON_OUTPUT_TOO_LARGE)
        return parse(output.stdout)
    }

    /** Parses the osv-scanner JSON report. Throws [Rejection] when the text is not a JSON object. */
    private fun parse(raw: String): Summary {
        val root =
            try {
                JSONObject(raw)
            } catch (_: JSONException) {
                throw Rejection(REASON_MALFORMED_JSON)
            }
        val results = root.optJSONArray("results") ?: JSONArray()
        val seen = HashSet<String>()
        val findings = mutableListOf<Finding>()
        var total = 0
        var high = 0
        for (r in 0 until results.length()) {
            val packages = results.optJSONObject(r)?.optJSONArray("packages") ?: continue
            for (p in 0 until packages.length()) {
                val pkg = packages.optJSONObject(p) ?: continue
                val info = pkg.optJSONObject("package")
                val name = info?.optString("name").orEmpty().trim()
                val version = info?.optString("version").orEmpty().trim()
                val ecosystem = info?.optString("ecosystem").orEmpty().trim()
                val vulns = pkg.optJSONArray("vulnerabilities") ?: continue
                for (v in 0 until vulns.length()) {
                    val vuln = vulns.optJSONObject(v) ?: continue
                    val id = vuln.optString("id").trim()
                    if (id.isEmpty()) continue
                    // The same advisory can show up in more than one result, for example when two lockfiles pin one package.
                    if (!seen.add("$id|$ecosystem|$name|$version")) continue
                    total++
                    if (isHighSeverity(id, vuln, pkg)) high++
                    if (findings.size < maxFindings) {
                        findings +=
                            Finding(
                                id = id,
                                packageName = name.ifEmpty { UNKNOWN_PACKAGE },
                                summary = compact(vuln.optString("summary")),
                            )
                    }
                }
            }
        }
        return Summary(
            ok = true,
            vulnerabilityCount = total,
            highSeverityCount = high,
            findings = findings,
            truncated = total > findings.size,
        )
    }

    private fun isHighSeverity(id: String, vuln: JSONObject, pkg: JSONObject): Boolean {
        val label = vuln.optJSONObject("database_specific")?.optString("severity").orEmpty().trim().uppercase()
        if (label in HIGH_SEVERITY_LABELS) return true
        val groups = pkg.optJSONArray("groups") ?: return false
        for (g in 0 until groups.length()) {
            val group = groups.optJSONObject(g) ?: continue
            val ids = group.optJSONArray("ids") ?: continue
            if ((0 until ids.length()).none { ids.optString(it) == id }) continue
            val score = group.optString("max_severity").trim().toDoubleOrNull() ?: continue
            if (score >= CVSS_HIGH_THRESHOLD) return true
        }
        return false
    }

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
        if (!resolved.isDirectory) throw Rejection(REASON_NOT_FOUND)
        return resolved
    }

    /** Collapses whitespace and cuts [text] to [SUMMARY_MAX_CHARS] so one advisory cannot flood the prompt. */
    private fun compact(text: String): String {
        val oneLine = text.replace(WHITESPACE, " ").trim()
        return if (oneLine.length <= SUMMARY_MAX_CHARS) oneLine else oneLine.take(SUMMARY_MAX_CHARS - 3) + "..."
    }

    private fun failure(reason: String): Summary = Summary(ok = false, fallbackReason = reason)

    /** Internal control flow for rejected input and malformed output. [scan] maps it to a failed [Summary]. */
    private class Rejection(val reason: String) : RuntimeException(reason, null, false, false)

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_OSV_SCANNER_TOOL"

        const val DEFAULT_MAX_FINDINGS = 20
        const val DEFAULT_TIMEOUT_MILLIS = 300_000L
        const val DEFAULT_EXECUTABLE = "osv-scanner"

        /** Upper bound on the JSON report read from stdout. A larger report fails open instead of being parsed partially. */
        const val MAX_OUTPUT_CHARS = 2_000_000

        /** 0 means no vulnerabilities. 1 means vulnerabilities were found. Both are successful scans. */
        private val ACCEPTED_EXIT_CODES = setOf(0, 1)

        private const val CVSS_HIGH_THRESHOLD = 7.0
        private const val SUMMARY_MAX_CHARS = 200
        private const val UNKNOWN_PACKAGE = "unknown"
        private val HIGH_SEVERITY_LABELS = setOf("HIGH", "CRITICAL")
        private val TRUTHY = setOf("1", "true", "yes", "on")
        private val WHITESPACE = Regex("\\s+")

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "osv_scanner_unavailable"
        const val REASON_CLI_TIMEOUT = "osv_scanner_timeout"
        const val REASON_CLI_EXIT_PREFIX = "osv_scanner_exit_"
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
