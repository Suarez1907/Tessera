package com.suarez.coder.vps.core

import com.suarez.coder.vps.abilities.ServiceTools
import com.suarez.coder.vps.colab.ColabTool
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maps the tool and argument names weak models carry over from other agents (`bash`, `str_replace`, `file_path`, ...)
 * to the names of [CoreToolbox]. A call that already uses the right names passes through unchanged.
 */
internal object ToolCallNormalizer {
    private val TOOL_ALIASES =
        mapOf(
            "run_shell" to listOf("bash", "shell", "sh", "execute", "exec", "run_command", "execute_command", "terminal", "run_gradle"),
            "read_file" to listOf("cat", "view", "view_file", "view_image", "open_file", "read", "read_image", "list_dir", "list_files", "ls"),
            "rg_search" to listOf("grep", "rg", "search", "ripgrep", "grep_search", "search_files", "search_code"),
            PlaceSearch.NAME to listOf("semantic_search", "codebase_search", "find_files"),
            "edit_file" to listOf("str_replace", "str_replace_editor", "replace", "edit", "patch_file", "search_replace", "replace_in_file"),
            "write_file" to listOf("create_file", "write", "create", "write_to_file"),
            "finish" to listOf("done", "complete", "submit", "attempt_completion"),
            WebTools.SEARCH to listOf("websearch", "search_web", "google_search", "internet_search"),
            WebTools.FETCH to listOf("webfetch", "fetch", "fetch_url", "open_url", "read_url", "browse"),
            CoreToolbox.VIEW_PAGE to listOf("verify_web_ui", "screenshot", "view_web_page"),
            ServiceTools.NAME to listOf("call_service", "mcp", "mcp_call", "call_tool"),
            ColabTool.NAME to listOf("colab", "colab_run", "google_colab"),
        ).flatMap { (name, aliases) -> aliases.map { it to name } }.toMap()

    private val ARG_ALIASES =
        mapOf(
            "path" to listOf("file_path", "filepath", "file", "filename", "file_name", "target_file", "directory", "dir"),
            "start_line" to listOf("start", "from_line", "line_start", "offset"),
            "end_line" to listOf("end", "to_line", "line_end"),
            "old_string" to listOf("old_str", "old_text", "old_block", "old", "search"),
            "new_string" to listOf("new_str", "new_text", "new_block", "new", "replace", "replacement"),
            "content" to listOf("contents", "text", "file_text", "file_content"),
            "pattern" to listOf("query", "regex", "search_term", "q"),
            "command" to listOf("cmd", "script", "shell_command"),
            "timeout_sec" to listOf("timeout", "timeout_seconds"),
            "summary" to listOf("result", "message", "answer"),
            "edits" to listOf("changes", "replacements"),
            "query" to listOf("q", "search_term", "search", "keywords"),
            "about" to listOf("query", "description", "words", "question", "search"),
            "url" to listOf("uri", "link", "address"),
            "target" to listOf("url", "path", "file", "address"),
            "steps" to listOf("actions"),
            "tool" to listOf("name", "tool_name"),
            "arguments" to listOf("args", "params", "parameters", "input"),
        )

    private val EDIT_ARGS = setOf("path", "old_string", "new_string", "replace_all")

    private val ARGS_BY_TOOL =
        mapOf(
            "read_file" to setOf("path", "start_line", "end_line", "symbol"),
            "rg_search" to setOf("pattern", "path", "glob", "context_lines"),
            PlaceSearch.NAME to setOf("about"),
            "edit_file" to setOf("path", "old_string", "new_string", "replace_all", "edits"),
            "write_file" to setOf("path", "content", "overwrite"),
            "run_shell" to setOf("command", "timeout_sec"),
            "finish" to setOf("summary"),
            WebTools.SEARCH to setOf("query"),
            WebTools.FETCH to setOf("url", "find", "start"),
            CoreToolbox.VIEW_PAGE to setOf("target", "serve", "width", "steps"),
            ServiceTools.NAME to setOf("tool", "arguments"),
            ColabTool.NAME to setOf("command", "machine", "send", "fetch", "minutes", "stop"),
        )

    fun normalize(call: CoreToolCall): CoreToolCall {
        val rawName = call.name.trim()
        val name = if (rawName in ARGS_BY_TOOL) rawName else TOOL_ALIASES[rawName.lowercase().substringAfterLast('.')] ?: rawName
        val wanted = ARGS_BY_TOOL[name] ?: return call
        var args = renamed(call.args, wanted)
        args.optJSONArray("edits")?.takeIf { name == "edit_file" }?.let { edits ->
            val fixed = (0 until edits.length()).map { i -> edits.optJSONObject(i)?.let { renamed(it, EDIT_ARGS) } ?: edits.get(i) }
            if ((0 until edits.length()).any { fixed[it] !== edits.get(it) }) args = JSONObject(args.toString()).put("edits", JSONArray(fixed))
        }
        // Agents that read with `offset` and `limit` mean a number of lines, not the last one.
        if (name == "read_file" && !args.has("end_line") && args.optInt("limit") > 0) {
            args = JSONObject(args.toString()).put("end_line", args.optInt("start_line", 1).coerceAtLeast(1) + args.optInt("limit") - 1)
        }
        // `run_gradle(task = ":core:test")` from the older Tessera tool set.
        if (rawName == "run_gradle" && !args.has("command") && args.has("task")) {
            args = JSONObject(args.toString()).put("command", "./gradlew " + args.optString("task"))
        }
        return if (name == call.name && args === call.args) call else call.copy(name = name, args = args)
    }

    /** [args] with known aliases of the [wanted] keys added under the right name; the same object when there is nothing to add. */
    private fun renamed(
        args: JSONObject,
        wanted: Set<String>,
    ): JSONObject {
        val found = wanted.filterNot { args.has(it) }.mapNotNull { key -> ARG_ALIASES[key]?.firstOrNull { it !in wanted && args.has(it) }?.let { key to it } }
        if (found.isEmpty()) return args
        return JSONObject(args.toString()).also { out -> found.forEach { (key, alias) -> out.put(key, args.get(alias)) } }
    }
}
