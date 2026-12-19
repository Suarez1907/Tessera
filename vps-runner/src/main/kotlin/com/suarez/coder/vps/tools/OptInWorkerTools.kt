package com.suarez.coder.vps.tools

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Worker tool schemas and dispatch for the opt-in tools. Each tool is offered to the model only when its own feature flag
 * is truthy. While a flag is off, the tool is absent from the schema, so the prompt does not grow.
 *
 * P28 tools: `repomix_pack`, `markitdown_convert`, `difftastic_diff`.
 * P29 tools: `osv_scan`, `compress_context`, `tokei_stats`, `structured_query`.
 *
 * Every call fails open. A disabled tool, a rejected argument or a CLI error returns a short text message for the
 * model. Nothing here throws into the worker loop.
 *
 * @param workspaceRoot worktree root. Each tool resolves its paths inside this directory.
 * @param envProvider reads the feature flags. Replaceable in tests.
 * @param repomixRunner runs `repomix`. Replaceable in tests.
 * @param markItDownRunner runs `markitdown`. Replaceable in tests.
 * @param difftasticRunner runs `difft`. Replaceable in tests.
 * @param osvScannerRunner runs `osv-scanner`. Replaceable in tests.
 * @param promptCompressorRunner runs the external prompt compressor CLI. Replaceable in tests.
 * @param tokeiRunner runs `tokei`. Replaceable in tests.
 * @param structuredQueryRunner runs `jq` and `yq`. Replaceable in tests.
 */
class OptInWorkerTools(
    private val workspaceRoot: File,
    private val envProvider: (String) -> String? = System::getenv,
    private val repomixRunner: RepomixContextTool.ProcessRunner = RepomixContextTool.DefaultProcessRunner(),
    private val markItDownRunner: ProcessRunner = SystemProcessRunner,
    private val difftasticRunner: ProcessRunner = SystemProcessRunner,
    private val osvScannerRunner: ProcessRunner = SystemProcessRunner,
    private val promptCompressorRunner: ProcessRunner = SystemProcessRunner,
    private val tokeiRunner: ProcessRunner = SystemProcessRunner,
    private val structuredQueryRunner: StructuredJsonQueryTool.ProcessRunner = StructuredJsonQueryTool.CommandProcessRunner,
) {
    /**
     * Runs the tool named [name] with the model's [args].
     *
     * @return the text for the model, or null when [name] is not one of the opt-in tools.
     */
    fun execute(name: String, args: JSONObject): String? =
        when (name) {
            REPOMIX_TOOL -> repomixPack(args)
            MARKITDOWN_TOOL -> markItDownConvert(args)
            DIFFTASTIC_TOOL -> difftasticDiff(args)
            OSV_SCAN_TOOL -> osvScan(args)
            COMPRESS_CONTEXT_TOOL -> compressContext(args)
            TOKEI_STATS_TOOL -> tokeiStats(args)
            STRUCTURED_QUERY_TOOL -> structuredQuery(args)
            else -> null
        }

    private fun repomixPack(args: JSONObject): String {
        if (!flagOn(envProvider, RepomixContextTool.FLAG)) return disabled(REPOMIX_TOOL)
        val path = args.optString("path")
        if (path.isBlank()) return "$REPOMIX_TOOL: 'path' is required."
        val result =
            RepomixContextTool(
                workspaceRoot = workspaceRoot,
                envProvider = envProvider,
                runner = repomixRunner,
            ).run(
                targetSubpath = path,
                compress = args.optBoolean("compress", true),
                includePatterns = stringList(args, "include_patterns"),
            )
        if (!result.ok) return failed(REPOMIX_TOOL, result.fallbackReason)
        return withTruncationNote("$REPOMIX_TOOL output for $path", result.output, result.truncated)
    }

    private fun markItDownConvert(args: JSONObject): String {
        if (!flagOn(envProvider, MarkItDownTool.FLAG)) return disabled(MARKITDOWN_TOOL)
        val path = args.optString("path")
        val result =
            MarkItDownTool(
                workspaceRoot = workspaceRoot,
                processRunner = markItDownRunner,
                envProvider = envProvider,
            ).convert(path)
        if (!result.ok) return failed(MARKITDOWN_TOOL, result.fallbackReason)
        val header =
            if (result.usedFallback) {
                "$MARKITDOWN_TOOL output for $path (markitdown CLI unavailable, read as plain text)"
            } else {
                "$MARKITDOWN_TOOL output for $path"
            }
        return withTruncationNote(header, result.markdown, result.truncated)
    }

    private fun difftasticDiff(args: JSONObject): String {
        if (!flagOn(envProvider, DifftasticTool.FLAG)) return disabled(DIFFTASTIC_TOOL)
        val before = args.optString("before_path")
        val after = args.optString("after_path")
        val tool =
            DifftasticTool(
                workspaceRoot = workspaceRoot,
                processRunner = difftasticRunner,
                envProvider = envProvider,
            )
        if (args.optBoolean("check_only", false)) {
            val check = tool.hasAstChanges(before, after)
            if (!check.ok) return failed(DIFFTASTIC_TOOL, check.fallbackReason)
            return if (check.hasAstChanges) {
                "$DIFFTASTIC_TOOL: syntax trees differ between $before and $after."
            } else {
                "$DIFFTASTIC_TOOL: syntax trees are identical between $before and $after."
            }
        }
        val result = tool.structuralDiff(before, after)
        if (!result.ok) return failed(DIFFTASTIC_TOOL, result.fallbackReason)
        if (result.astIdentical) {
            return "$DIFFTASTIC_TOOL: syntax trees are identical between $before and $after. No structural diff."
        }
        return withTruncationNote("$DIFFTASTIC_TOOL diff of $before and $after", result.diff, result.truncated)
    }

    private fun osvScan(args: JSONObject): String {
        if (!flagOn(envProvider, OsvScannerTool.FLAG)) return disabled(OSV_SCAN_TOOL)
        val path = args.optString("path")
        if (path.isBlank()) return "$OSV_SCAN_TOOL: 'path' is required."
        val summary =
            OsvScannerTool(
                workspaceRoot = workspaceRoot,
                processRunner = osvScannerRunner,
                envProvider = envProvider,
            ).scan(path)
        if (!summary.ok) return failed(OSV_SCAN_TOOL, summary.fallbackReason)
        val lines = mutableListOf(
            "$OSV_SCAN_TOOL results for $path: ${summary.vulnerabilityCount} vulnerabilities, " +
                "${summary.highSeverityCount} high or critical.",
        )
        for (finding in summary.findings) {
            val summaryText = if (finding.summary.isEmpty()) "" else ": ${finding.summary}"
            lines += "- ${finding.id} (${finding.packageName})$summaryText"
        }
        if (summary.truncated) lines += "... more vulnerabilities omitted."
        return lines.joinToString("\n")
    }

    private fun compressContext(args: JSONObject): String {
        if (!flagOn(envProvider, PromptCompressorTool.FLAG)) return disabled(COMPRESS_CONTEXT_TOOL)
        val text = args.optString("text")
        if (text.isBlank()) return "$COMPRESS_CONTEXT_TOOL: 'text' is required."
        val targetChars = args.optInt("target_chars", PromptCompressorTool.DEFAULT_TARGET_CHARS)
        val result =
            PromptCompressorTool(
                processRunner = promptCompressorRunner,
                envProvider = envProvider,
            ).compress(text, targetChars)
        if (!result.ok) {
            return "$COMPRESS_CONTEXT_TOOL failed: ${result.fallbackReason ?: "unknown_error"}. Use the original text."
        }
        return "$COMPRESS_CONTEXT_TOOL output (engine=${result.engine}, ${result.originalChars} -> " +
            "${result.compressedChars} chars, ${result.savingsPct}% saved):\n${result.compressedText}"
    }

    private fun tokeiStats(args: JSONObject): String {
        if (!flagOn(envProvider, TokeiStatsTool.FLAG)) return disabled(TOKEI_STATS_TOOL)
        val path = args.optString("path")
        if (path.isBlank()) return "$TOKEI_STATS_TOOL: 'path' is required."
        val summary =
            TokeiStatsTool(
                workspaceRoot = workspaceRoot,
                processRunner = tokeiRunner,
                envProvider = envProvider,
            ).stats(path)
        if (!summary.ok) return failed(TOKEI_STATS_TOOL, summary.fallbackReason)
        val engine =
            if (summary.engine == TokeiStatsTool.ENGINE_BUILTIN) {
                "builtin_fallback, comment counts approximate"
            } else {
                summary.engine
            }
        val header =
            "$TOKEI_STATS_TOOL for $path (engine=$engine): ${summary.totalFiles} files, " +
                "${summary.totalCodeLines} code, ${summary.totalCommentLines} comment, " +
                "${summary.totalBlankLines} blank lines."
        val lines = mutableListOf(header)
        for (language in summary.languages) {
            lines += "- ${language.language}: ${language.files} files, ${language.codeLines} code, " +
                "${language.commentLines} comment, ${language.blankLines} blank"
        }
        if (summary.truncated) lines += "... more languages omitted."
        return lines.joinToString("\n")
    }

    private fun structuredQuery(args: JSONObject): String {
        if (!flagOn(envProvider, StructuredJsonQueryTool.FLAG)) return disabled(STRUCTURED_QUERY_TOOL)
        val path = args.optString("path")
        if (path.isBlank()) return "$STRUCTURED_QUERY_TOOL: 'path' is required."
        val expr = args.optString("expr")
        if (expr.isBlank()) return "$STRUCTURED_QUERY_TOOL: 'expr' is required."
        val format = args.optString("format").trim().lowercase()
        if (format.isNotEmpty()) {
            val allowedExtensions =
                FORMAT_EXTENSIONS[format] ?: return "$STRUCTURED_QUERY_TOOL: 'format' must be json or yaml."
            if (File(path).extension.lowercase() !in allowedExtensions) {
                return "$STRUCTURED_QUERY_TOOL: format $format does not match the extension of $path."
            }
        }
        val result =
            StructuredJsonQueryTool(
                workspaceRoot = workspaceRoot,
                processRunner = structuredQueryRunner,
                envProvider = envProvider,
            ).query(path, expr)
        if (!result.ok) return failed(STRUCTURED_QUERY_TOOL, result.failureReason)
        val engine = result.engine?.name?.lowercase() ?: "unknown"
        return withTruncationNote("$STRUCTURED_QUERY_TOOL output for $path (engine=$engine)", result.output, result.truncated)
    }

    companion object {
        const val REPOMIX_TOOL = "repomix_pack"
        const val MARKITDOWN_TOOL = "markitdown_convert"
        const val DIFFTASTIC_TOOL = "difftastic_diff"
        const val OSV_SCAN_TOOL = "osv_scan"
        const val COMPRESS_CONTEXT_TOOL = "compress_context"
        const val TOKEI_STATS_TOOL = "tokei_stats"
        const val STRUCTURED_QUERY_TOOL = "structured_query"

        /** Names of all opt-in tools. Each one is advertised only while its flag is on. */
        val TOOL_NAMES: Set<String> =
            setOf(
                REPOMIX_TOOL,
                MARKITDOWN_TOOL,
                DIFFTASTIC_TOOL,
                OSV_SCAN_TOOL,
                COMPRESS_CONTEXT_TOOL,
                TOKEI_STATS_TOOL,
                STRUCTURED_QUERY_TOOL,
            )

        /** File extensions that match each `format` value of `structured_query`. */
        private val FORMAT_EXTENSIONS: Map<String, Set<String>> =
            mapOf("json" to setOf("json"), "yaml" to setOf("yaml", "yml"))

        /**
         * Tool schemas for the flags that are on, in the same OpenAI function-tool shape as the worker's other tools.
         * An empty list when all flags are off.
         */
        fun schemas(envProvider: (String) -> String? = System::getenv): List<JSONObject> =
            buildList {
                if (flagOn(envProvider, RepomixContextTool.FLAG)) {
                    add(
                        schema(
                            name = REPOMIX_TOOL,
                            description =
                                "Packs a folder of the worktree into one LLM-friendly document with repomix. " +
                                    "compress=true keeps only code signatures. Respects .gitignore. Read-only.",
                            properties =
                                JSONObject()
                                    .put("path", JSONObject().put("type", "string"))
                                    .put("compress", JSONObject().put("type", "boolean"))
                                    .put(
                                        "include_patterns",
                                        JSONObject()
                                            .put("type", "array")
                                            .put("items", JSONObject().put("type", "string")),
                                    ),
                            required = listOf("path"),
                        ),
                    )
                }
                if (flagOn(envProvider, MarkItDownTool.FLAG)) {
                    add(
                        schema(
                            name = MARKITDOWN_TOOL,
                            description =
                                "Converts a document in the worktree (PDF, DOCX, XLSX, PPTX, HTML and similar) to " +
                                    "Markdown with markitdown. Read-only.",
                            properties = JSONObject().put("path", JSONObject().put("type", "string")),
                            required = listOf("path"),
                        ),
                    )
                }
                if (flagOn(envProvider, DifftasticTool.FLAG)) {
                    add(
                        schema(
                            name = DIFFTASTIC_TOOL,
                            description =
                                "Structural diff of two worktree files with difftastic. Formatting-only changes " +
                                    "count as identical. check_only=true returns only whether the syntax trees " +
                                    "differ. Read-only.",
                            properties =
                                JSONObject()
                                    .put("before_path", JSONObject().put("type", "string"))
                                    .put("after_path", JSONObject().put("type", "string"))
                                    .put("check_only", JSONObject().put("type", "boolean")),
                            required = listOf("before_path", "after_path"),
                        ),
                    )
                }
                if (flagOn(envProvider, OsvScannerTool.FLAG)) {
                    add(
                        schema(
                            name = OSV_SCAN_TOOL,
                            description =
                                "Scans a worktree directory for known vulnerable dependencies with osv-scanner. " +
                                    "Reads lockfiles and manifests and matches them against the OSV database. " +
                                    "Read-only.",
                            properties = JSONObject().put("path", JSONObject().put("type", "string")),
                            required = listOf("path"),
                        ),
                    )
                }
                if (flagOn(envProvider, PromptCompressorTool.FLAG)) {
                    add(
                        schema(
                            name = COMPRESS_CONTEXT_TOOL,
                            description =
                                "Shrinks long text, such as logs or tool output, to about target_chars characters. " +
                                    "Uses an external prompt compressor when one is installed, otherwise a built-in " +
                                    "deterministic compressor. Does not touch files.",
                            properties =
                                JSONObject()
                                    .put("text", JSONObject().put("type", "string"))
                                    .put("target_chars", JSONObject().put("type", "integer")),
                            required = listOf("text"),
                        ),
                    )
                }
                if (flagOn(envProvider, TokeiStatsTool.FLAG)) {
                    add(
                        schema(
                            name = TOKEI_STATS_TOOL,
                            description =
                                "Counts files and lines per language in a worktree directory with tokei. Returns the " +
                                    "top languages by code lines. Read-only.",
                            properties = JSONObject().put("path", JSONObject().put("type", "string")),
                            required = listOf("path"),
                        ),
                    )
                }
                if (flagOn(envProvider, StructuredJsonQueryTool.FLAG)) {
                    add(
                        schema(
                            name = STRUCTURED_QUERY_TOOL,
                            description =
                                "Runs a jq expression on a worktree .json file, or a yq expression on a .yaml or " +
                                    ".yml file, and returns the result. format, when given, must match the file " +
                                    "extension. Read-only.",
                            properties =
                                JSONObject()
                                    .put("path", JSONObject().put("type", "string"))
                                    .put("expr", JSONObject().put("type", "string"))
                                    .put(
                                        "format",
                                        JSONObject()
                                            .put("type", "string")
                                            .put("enum", JSONArray(listOf("json", "yaml"))),
                                    ),
                            required = listOf("path", "expr"),
                        ),
                    )
                }
            }

        private fun schema(
            name: String,
            description: String,
            properties: JSONObject,
            required: List<String>,
        ): JSONObject =
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", properties)
                                .put("required", JSONArray(required)),
                        ),
                )

        /** Same truthy set as the tool classes: `1`, `true`, `yes`, `on`, case-insensitive. */
        private fun flagOn(envProvider: (String) -> String?, flag: String): Boolean =
            try {
                envProvider(flag)?.trim()?.lowercase() in TRUTHY
            } catch (_: Throwable) {
                false
            }

        private fun disabled(name: String): String =
            "$name is disabled on this worker. Use read_file, rg_search or run_shell instead."

        private fun failed(name: String, reason: String?): String =
            "$name failed: ${reason ?: "unknown_error"}. Use another method."

        private fun withTruncationNote(header: String, body: String, truncated: Boolean): String {
            val note = if (truncated) " (truncated)" else ""
            return "$header$note:\n$body"
        }

        /** Reads `include_patterns` as a JSON array of strings, or as one comma-separated string. */
        private fun stringList(args: JSONObject, key: String): List<String> =
            when (val raw = args.opt(key)) {
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                is String -> raw.split(',')
                else -> emptyList()
            }

        private val TRUTHY = setOf("1", "true", "yes", "on")
    }
}
