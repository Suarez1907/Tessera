package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

/**
 * Test helper for fake workers. A fake LLM reply that writes a file records the path here. The fake command
 * runner then reports exactly those paths for `git diff` and `git ls-files`, as a real checkout would.
 */
internal object FakeWorkerChanges {
    /** Paths named by `write_file` actions in a fake LLM reply's `content` JSON. */
    fun writtenPaths(content: String): List<String> {
        val obj = runCatching { JSONObject(content) }.getOrNull() ?: return emptyList()
        val actions: JSONArray = obj.optJSONArray("actions") ?: return emptyList()
        return (0 until actions.length())
            .mapNotNull { actions.optJSONObject(it) }
            .filter { it.optString("tool") == "write_file" }
            .map { it.optString("path") }
            .filter { it.isNotBlank() }
    }

    /** Output a fake command runner gives for git commands: the recorded paths, NUL-separated, or nothing. */
    fun commandResult(
        args: List<String>,
        paths: Collection<String>,
    ): VpsLocalTools.CommandResult {
        val listing = args.contains("diff") || args.contains("ls-files")
        if (!listing || args.firstOrNull() != "git") return VpsLocalTools.CommandResult(0, "")
        val unique = paths.distinct()
        return VpsLocalTools.CommandResult(0, unique.joinToString("") { "$it\u0000" })
    }
}
