package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

/**
 * Test helper for fake workers. A fake LLM reply that writes a file records the path here. The fake command
 * runner then reports exactly those paths for `git diff` and `git ls-files`, as a real checkout would.
 */
internal object FakeWorkerChanges {
    /** Paths named by `write_file` / `patch_file` actions in a fake LLM reply's `content` JSON. */
    fun writtenPaths(content: String): List<String> {
        val obj = runCatching { JSONObject(content) }.getOrNull() ?: return emptyList()
        val actions: JSONArray = obj.optJSONArray("actions") ?: return emptyList()
        return (0 until actions.length())
            .mapNotNull { actions.optJSONObject(it) }
            .filter { it.optString("tool") in WRITE_TOOLS }
            .map { it.optString("path") }
            .filter { it.isNotBlank() }
    }

    /** Paths named by `write_file` tool calls in a fake chat-completion reply body (native tool-call replies). */
    fun toolCallWritePaths(replyBody: String): List<String> {
        val calls: JSONArray =
            runCatching {
                JSONObject(replyBody).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                    .optJSONArray("tool_calls")
            }.getOrNull() ?: return emptyList()
        return (0 until calls.length())
            .mapNotNull { calls.optJSONObject(it)?.optJSONObject("function") }
            .filter { it.optString("name") in WRITE_TOOLS }
            .mapNotNull { fn -> runCatching { JSONObject(fn.optString("arguments")).optString("path") }.getOrNull() }
            .filter { it.isNotBlank() }
    }

    /** Paths a fake chat-completion reply body changes: `actions` JSON inside its content, or native tool calls. */
    fun writtenPathsInReply(replyBody: String): List<String> {
        val content =
            runCatching {
                JSONObject(replyBody).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            }.getOrDefault("")
        return writtenPaths(content) + toolCallWritePaths(replyBody)
    }

    private val WRITE_TOOLS = setOf("write_file", "patch_file")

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
