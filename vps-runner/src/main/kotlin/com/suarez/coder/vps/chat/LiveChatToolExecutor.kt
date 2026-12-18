package com.suarez.coder.vps.chat

import com.suarez.coder.vps.VpsLocalTools
import org.json.JSONObject

/**
 * Runs the chat tools for one turn.
 *
 * - `read_repo_file` and `grep_repo` read the session's repo through [repoTools]. Nothing is written.
 * - `start_coding_job` calls [confirmJob] first. The service blocks there until the user answers `/confirm`, and only
 *   an accepted answer starts a job through [startJob].
 * - `web_search`, `web_fetch` and `browser_open` go to [externalTools]. Hosts that have no implementation for them
 *   get an "unavailable" result, so the model can still answer without them.
 *
 * Model-supplied arguments are untrusted. Every value that leaves this class is passed through [redact].
 */
class LiveChatToolExecutor(
    private val repo: String?,
    private val repoTools: () -> VpsLocalTools?,
    private val codingJobAvailable: Boolean,
    private val newBranch: () -> String,
    private val confirmJob: (prompt: String, branch: String) -> Boolean,
    private val startJob: (prompt: String, branch: String) -> String,
    private val externalTools: Map<String, ChatToolExecutor> = emptyMap(),
    private val redact: (String) -> String = { it },
) : ChatToolExecutor {
    override fun execute(
        call: ChatToolCall,
        request: ChatTurnRequest,
    ): ChatToolResult {
        val args = JSONObject(call.argumentsJson)
        return when (call.name) {
            "read_repo_file" -> readRepoFile(args)
            "grep_repo" -> grepRepo(args)
            "start_coding_job" -> startCodingJob(args)
            else ->
                externalTools[call.name]?.execute(call, request)?.let { result ->
                    result.copy(content = redact(result.content).take(MAX_OUTPUT_CHARS))
                } ?: ChatToolResult("${call.name} is not available on this server.", isError = true)
        }
    }

    private fun readRepoFile(args: JSONObject): ChatToolResult {
        val tools = repoTools() ?: return noRepo()
        val path = requiredString(args, "path", MAX_PATH_CHARS) ?: return badArgument("path")
        val startLine = optionalPositiveInt(args, "startLine")
        val endLine = optionalPositiveInt(args, "endLine")
        return try {
            ChatToolResult(redact(tools.readFile(path, startLine, endLine)).take(MAX_OUTPUT_CHARS))
        } catch (e: Exception) {
            ChatToolResult(redact("Could not read $path: ${e.message ?: e.javaClass.simpleName}").take(MAX_OUTPUT_CHARS), isError = true)
        }
    }

    private fun grepRepo(args: JSONObject): ChatToolResult {
        val tools = repoTools() ?: return noRepo()
        val query = requiredString(args, "query", MAX_QUERY_CHARS) ?: return badArgument("query")
        val subPath = args.optString("path", ".").trim().ifBlank { "." }
        if (subPath.length > MAX_PATH_CHARS) return badArgument("path")
        return try {
            ChatToolResult(redact(tools.rgSearch(query, subPath)).take(MAX_OUTPUT_CHARS))
        } catch (e: Exception) {
            ChatToolResult(redact("Search failed: ${e.message ?: e.javaClass.simpleName}").take(MAX_OUTPUT_CHARS), isError = true)
        }
    }

    private fun startCodingJob(args: JSONObject): ChatToolResult {
        if (repo == null) return ChatToolResult("No repo is set for this session, so a coding job cannot start.", isError = true)
        if (!codingJobAvailable) return ChatToolResult("Coding jobs are not configured on this server.", isError = true)
        val prompt = requiredString(args, "prompt", MAX_PROMPT_CHARS) ?: return badArgument("prompt")
        val branch = newBranch()
        if (!confirmJob(prompt, branch)) {
            return ChatToolResult("The user declined to start a coding job. Do not request one again in this turn.", isError = true)
        }
        return try {
            val jobId = startJob(prompt, branch)
            ChatToolResult("Coding job $jobId started on branch $branch.", jobId = jobId)
        } catch (e: Exception) {
            ChatToolResult(redact("The coding job could not start: ${e.message ?: e.javaClass.simpleName}"), isError = true)
        }
    }

    private fun noRepo() = ChatToolResult("No repo is set for this session.", isError = true)

    private fun badArgument(name: String) = ChatToolResult("Invalid or missing argument: $name", isError = true)

    private fun requiredString(
        args: JSONObject,
        key: String,
        maxChars: Int,
    ): String? {
        val value = (args.opt(key) as? String)?.trim()
        return value?.takeIf { it.isNotEmpty() && it.length <= maxChars }
    }

    private fun optionalPositiveInt(
        args: JSONObject,
        key: String,
    ): Int? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.opt(key) as? Number ?: return null
        return raw.toInt().takeIf { it > 0 }
    }

    companion object {
        const val MAX_OUTPUT_CHARS = 6_000
        const val MAX_PATH_CHARS = 500
        const val MAX_QUERY_CHARS = 300
        const val MAX_PROMPT_CHARS = 8_000
    }
}
