package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONException
import org.json.JSONObject

/**
 * P29c: counts lines per language in a workspace directory. The tool runs `tokei -o json <target>` (`tokei` is MIT or
 * Apache-2.0) and reduces its report to the [maxLanguages] languages with the most code lines.
 *
 * When `tokei` cannot run, exits non-zero, times out, or prints output that is not a JSON object, the built-in counter
 * runs instead and the result reports `engine = "builtin_fallback"`. The built-in counter walks the target and counts
 * files with the extensions in [BUILTIN_LANGUAGES] (`.kt`, `.java`, `.rs`, `.py`, `.ts`, `.js`, `.md`, `.json`, `.yml`,
 * `.yaml`). It skips `.git`, `build`, `target`, and `node_modules` at any depth, and it does not follow symlinks. Files
 * over [MAX_BUILTIN_FILE_BYTES] are skipped. Its comment count only recognizes whole-line comments that start with the
 * language's line-comment prefix. Block comments count as code, so treat its numbers as approximate.
 *
 * Off unless `TESSERA_TOKEI_TOOL` is truthy (`1`, `true`, `yes`, `on`). When off, [stats] returns `ok = false` and runs
 * nothing. Fail-open: [stats] never throws.
 *
 * The target must resolve inside the workspace. Paths with `..` segments, absolute paths outside the workspace, and
 * symlinks that point outside are rejected before any counting starts. The CLI runs from an argument list with no shell.
 *
 * @param workspaceRoot directory that bounds the target.
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param timeoutMillis time limit for one `tokei` run.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 * @param maxLanguages upper bound on [Summary.languages]. Values below 0 are raised to 0.
 */
class TokeiStatsTool(
    workspaceRoot: File,
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val executable: String = DEFAULT_EXECUTABLE,
    maxLanguages: Int = DEFAULT_MAX_LANGUAGES,
) {
    private val maxLanguages: Int = maxLanguages.coerceAtLeast(0)
    private val workspace: File? = runCatching { workspaceRoot.canonicalFile }.getOrNull()

    /**
     * Line counts for one language.
     *
     * @property language language name as tokei reports it, for example `Kotlin`.
     * @property files number of files in that language.
     * @property codeLines lines that hold code.
     * @property commentLines comment lines. Approximate when [Summary.engine] is [ENGINE_BUILTIN].
     * @property blankLines empty or whitespace-only lines.
     */
    data class LanguageStat(
        val language: String,
        val files: Int,
        val codeLines: Int,
        val commentLines: Int,
        val blankLines: Int,
    )

    /**
     * Compact line-count report, sized for an LLM prompt.
     *
     * @property ok true when a count ran. False when the tool is off, a path was rejected, or counting failed. Totals and
     * [languages] are empty in that case.
     * @property engine [ENGINE_TOKEI], [ENGINE_BUILTIN], or [ENGINE_NONE] when the tool did not count.
     * @property languages the [maxLanguages] languages with the most code lines. Ties are sorted by language name.
     * @property totalFiles files counted across all languages, not only those in [languages].
     * @property totalCodeLines code lines across all languages.
     * @property totalCommentLines comment lines across all languages.
     * @property totalBlankLines blank lines across all languages.
     * @property truncated true when more languages were counted than [languages] returns.
     * @property fallbackReason why the built-in counter ran instead of `tokei`, or why [ok] is false. Null on a `tokei`
     * success.
     */
    data class Summary(
        val ok: Boolean,
        val engine: String = ENGINE_NONE,
        val languages: List<LanguageStat> = emptyList(),
        val totalFiles: Int = 0,
        val totalCodeLines: Int = 0,
        val totalCommentLines: Int = 0,
        val totalBlankLines: Int = 0,
        val truncated: Boolean = false,
        val fallbackReason: String? = null,
    )

    /**
     * Counts lines under [targetSubpath]. A relative path resolves against the workspace root. Never throws.
     */
    fun stats(targetSubpath: String = "."): Summary =
        try {
            if (isEnabled()) statsEnabled(targetSubpath) else failure(REASON_DISABLED)
        } catch (rejection: Rejection) {
            failure(rejection.reason)
        } catch (_: Throwable) {
            failure(REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean =
        try {
            envProvider(FLAG)?.trim()?.lowercase() in TRUTHY
        } catch (_: Throwable) {
            false
        }

    private fun statsEnabled(targetSubpath: String): Summary {
        val target = resolveInsideWorkspace(targetSubpath)
        return when (val attempt = runTokei(target)) {
            is Attempt.Done -> summarize(attempt.languages, ENGINE_TOKEI, reason = null)
            is Attempt.Missed ->
                try {
                    summarize(builtinCount(target), ENGINE_BUILTIN, reason = attempt.reason)
                } catch (_: IOException) {
                    failure(REASON_IO_ERROR)
                }
        }
    }

    /** Outcome of the `tokei` attempt. */
    private sealed interface Attempt {
        data class Done(val languages: List<LanguageStat>) : Attempt

        data class Missed(val reason: String) : Attempt
    }

    private fun runTokei(target: File): Attempt {
        val output =
            try {
                processRunner.run(listOf(executable, "-o", "json", target.path), timeoutMillis, MAX_OUTPUT_CHARS + 1)
            } catch (_: Exception) {
                // The executable could not be started.
                return Attempt.Missed(REASON_CLI_UNAVAILABLE)
            }
        if (output.timedOut) return Attempt.Missed(REASON_CLI_TIMEOUT)
        if (output.exitCode != EXIT_SUCCESS) return Attempt.Missed("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
        if (output.stdout.length > MAX_OUTPUT_CHARS) return Attempt.Missed(REASON_OUTPUT_TOO_LARGE)
        return try {
            Attempt.Done(parseTokei(output.stdout))
        } catch (_: JSONException) {
            Attempt.Missed(REASON_MALFORMED_JSON)
        }
    }

    /**
     * Reads one language per top-level key of `tokei -o json`. The `Total` key is skipped because it repeats the sum of the
     * languages. Throws [JSONException] when the text is not a JSON object.
     */
    private fun parseTokei(raw: String): List<LanguageStat> {
        val root = JSONObject(raw)
        val out = ArrayList<LanguageStat>()
        for (name in root.keys().asSequence()) {
            if (name == TOTAL_KEY) continue
            val entry = root.optJSONObject(name) ?: continue
            out +=
                LanguageStat(
                    language = name,
                    files = fileCount(entry),
                    codeLines = entry.optInt("code").coerceAtLeast(0),
                    commentLines = entry.optInt("comments").coerceAtLeast(0),
                    blankLines = entry.optInt("blanks").coerceAtLeast(0),
                )
        }
        return out
    }

    /** tokei lists one report per file under `reports`. Older output uses `stats`. Missing both means zero files. */
    private fun fileCount(entry: JSONObject): Int =
        entry.optJSONArray("reports")?.length()
            ?: entry.optJSONArray("stats")?.length()
            ?: entry.optInt("files", 0).coerceAtLeast(0)

    /** Sorts by code lines, descending, then by name, and keeps the first [maxLanguages]. */
    private fun summarize(all: List<LanguageStat>, engine: String, reason: String?): Summary {
        val sorted = all.sortedWith(compareByDescending<LanguageStat> { it.codeLines }.thenBy { it.language })
        val top = sorted.take(maxLanguages)
        return Summary(
            ok = true,
            engine = engine,
            languages = top,
            totalFiles = all.sumOf { it.files },
            totalCodeLines = all.sumOf { it.codeLines },
            totalCommentLines = all.sumOf { it.commentLines },
            totalBlankLines = all.sumOf { it.blankLines },
            truncated = sorted.size > top.size,
            fallbackReason = reason,
        )
    }

    /** Built-in counter. Returns one [LanguageStat] per language that has at least one counted file. */
    private fun builtinCount(target: File): List<LanguageStat> {
        val start = target.toPath()
        val counts = LinkedHashMap<String, Counts>()
        Files.walkFileTree(
            start,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (dir != start && dir.fileName?.toString() in SKIPPED_DIRS) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        FileVisitResult.CONTINUE
                    }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // Symlinks are not regular files here, so they are never followed or counted.
                    if (attrs.isRegularFile && attrs.size() <= MAX_BUILTIN_FILE_BYTES) {
                        val extension = file.fileName.toString().substringAfterLast('.', "").lowercase()
                        BUILTIN_LANGUAGES[extension]?.let { lang ->
                            counts.getOrPut(lang.name) { Counts(lang.lineComment) }.addFile(file.toFile())
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return counts.map { (name, c) -> LanguageStat(name, c.files, c.code, c.comments, c.blanks) }
    }

    /** Running totals for one language in the built-in counter. */
    private class Counts(private val lineComment: String?) {
        var files = 0
        var code = 0
        var comments = 0
        var blanks = 0

        fun addFile(file: File) {
            files++
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                reader.forEachLine { line ->
                    val trimmed = line.trim()
                    when {
                        trimmed.isEmpty() -> blanks++
                        lineComment != null && trimmed.startsWith(lineComment) -> comments++
                        else -> code++
                    }
                }
            }
        }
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

    private fun failure(reason: String): Summary = Summary(ok = false, engine = ENGINE_NONE, fallbackReason = reason)

    /** Internal control flow for rejected input. [stats] maps it to a failed [Summary]. */
    private class Rejection(val reason: String) : RuntimeException(reason, null, false, false)

    /** Language for one built-in extension. [lineComment] is null when the format has no line comments. */
    private data class BuiltinLanguage(val name: String, val lineComment: String?)

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_TOKEI_TOOL"

        const val DEFAULT_MAX_LANGUAGES = 10
        const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        const val DEFAULT_EXECUTABLE = "tokei"

        /** Upper bound on the JSON report read from stdout. A larger report falls back instead of being parsed partially. */
        const val MAX_OUTPUT_CHARS = 2_000_000

        /** Built-in counter skips files larger than this. Generated or minified blobs would dominate the counts. */
        const val MAX_BUILTIN_FILE_BYTES = 2_000_000L

        /** Engine name when `tokei` produced the counts. */
        const val ENGINE_TOKEI = "tokei"

        /** Engine name when the built-in counter produced the counts. */
        const val ENGINE_BUILTIN = "builtin_fallback"

        /** Engine name when the tool did not count, because the flag is off or a path was rejected. */
        const val ENGINE_NONE = "none"

        private const val EXIT_SUCCESS = 0
        private const val TOTAL_KEY = "Total"
        private val TRUTHY = setOf("1", "true", "yes", "on")
        private val SKIPPED_DIRS = setOf(".git", "build", "target", "node_modules")

        private val BUILTIN_LANGUAGES: Map<String, BuiltinLanguage> =
            mapOf(
                "kt" to BuiltinLanguage("Kotlin", "//"),
                "java" to BuiltinLanguage("Java", "//"),
                "rs" to BuiltinLanguage("Rust", "//"),
                "py" to BuiltinLanguage("Python", "#"),
                "ts" to BuiltinLanguage("TypeScript", "//"),
                "js" to BuiltinLanguage("JavaScript", "//"),
                "md" to BuiltinLanguage("Markdown", null),
                "json" to BuiltinLanguage("JSON", null),
                "yml" to BuiltinLanguage("YAML", "#"),
                "yaml" to BuiltinLanguage("YAML", "#"),
            )

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "tokei_unavailable"
        const val REASON_CLI_TIMEOUT = "tokei_timeout"
        const val REASON_CLI_EXIT_PREFIX = "tokei_exit_"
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
