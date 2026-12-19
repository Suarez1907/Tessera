package com.suarez.coder.vps.tools

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Worker tool schemas and dispatch for the three opt-in tools: `repomix_pack`, `markitdown_convert` and
 * `difftastic_diff`. Each tool is offered to the model only when its own feature flag is truthy. While a flag is off,
 * the tool is absent from the schema, so the prompt does not grow.
 *
 * Every call fails open. A disabled tool, a rejected argument or a CLI error returns a short text message for the
 * model. Nothing here throws into the worker loop.
 *
 * @param workspaceRoot worktree root. Each tool resolves its paths inside this directory.
 * @param envProvider reads the feature flags. Replaceable in tests.
 * @param repomixRunner runs `repomix`. Replaceable in tests.
 * @param markItDownRunner runs `markitdown`. Replaceable in tests.
 * @param difftasticRunner runs `difft`. Replaceable in tests.
 */
class OptInWorkerTools(
    private val workspaceRoot: File,
    private val envProvider: (String) -> String? = System::getenv,
    private val repomixRunner: RepomixContextTool.ProcessRunner = RepomixContextTool.DefaultProcessRunner(),
    private val markItDownRunner: ProcessRunner = SystemProcessRunner,
    private val difftasticRunner: ProcessRunner = SystemProcessRunner,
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

    companion object {
        const val REPOMIX_TOOL = "repomix_pack"
        const val MARKITDOWN_TOOL = "markitdown_convert"
        const val DIFFTASTIC_TOOL = "difftastic_diff"

        /** Names of all opt-in tools. Each one is advertised only while its flag is on. */
        val TOOL_NAMES: Set<String> = setOf(REPOMIX_TOOL, MARKITDOWN_TOOL, DIFFTASTIC_TOOL)

        /**
         * Tool schemas for the flags that are on, in the same OpenAI function-tool shape as the worker's other tools.
         * An empty list when all three flags are off.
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

        /** Same truthy set as the three tool classes: `1`, `true`, `yes`, `on`, case-insensitive. */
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
