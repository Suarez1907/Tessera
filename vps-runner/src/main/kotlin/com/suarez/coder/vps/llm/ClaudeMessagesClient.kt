package com.suarez.coder.vps.llm

import com.suarez.coder.llm.ClaudeHost
import com.suarez.coder.llm.ClaudeModel
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Claude through its own Messages API. Anthropic's OpenAI-compatible address has no prompt cache, and an agent sends its
 * whole conversation with every turn, so there it would pay the full price for all of it each time.
 *
 * The runner keeps its OpenAI-shaped messages. [requestBody] maps them for Claude, and [ClaudeStream] maps the answer back.
 * What the model wrote is also kept as it came, under [BLOCKS], and goes back like that: its thinking is signed together with
 * everything before it, and a changed or missing piece makes the rest invalid.
 */
internal object ClaudeMessagesClient {
    /** The key of a message that holds the blocks Claude wrote. */
    const val BLOCKS = "claude_blocks"

    /** Bedrock takes the whole output limit off the minute's quota when a request starts, so it is not asked for more than this. */
    private const val BEDROCK_MAX_TOKENS = 32_000
    private val DATA_URL = Regex("""data:(image/[a-z+.-]+);base64,(.+)""", RegexOption.DOT_MATCHES_ALL)

    fun serves(
        baseUrl: String,
        model: String,
    ): Boolean = ClaudeHost.of(baseUrl, model) != null

    fun url(
        baseUrl: String,
        model: String,
    ): String {
        val base = baseUrl.trim().trimEnd('/')
        if (ClaudeHost.of(base, model) == ClaudeHost.BEDROCK) {
            val runtime = base.removeSuffix("/openai/v1").removeSuffix("/anthropic")
            return "$runtime/model/${URLEncoder.encode(model.trim(), "UTF-8")}/invoke-with-response-stream"
        }
        return base.removeSuffix("/messages").removeSuffix("/v1") + "/v1/messages"
    }

    fun headers(
        baseUrl: String,
        model: String,
        apiKey: String,
    ): Map<String, String> {
        val host = ClaudeHost.of(baseUrl, model) ?: ClaudeHost.COMPATIBLE
        val claude = ClaudeModel(model)
        return buildMap {
            if (host != ClaudeHost.ANTHROPIC) put("Authorization", "Bearer $apiKey")
            if (host == ClaudeHost.BEDROCK) return@buildMap
            put("x-api-key", apiKey)
            put("anthropic-version", claude.apiVersion(host))
            claude.betas(host).takeIf { it.isNotEmpty() }?.let { put("anthropic-beta", it.joinToString(",")) }
        }
    }

    /**
     * The request for OpenAI-shaped [messages] and [tools]. A conversation with tools goes on, so it is marked for the prompt
     * cache; a single question is not, because writing the cache costs extra.
     */
    fun requestBody(
        baseUrl: String,
        model: String,
        messages: JSONArray,
        tools: JSONArray?,
        maxTokens: Int,
        effort: String,
    ): JSONObject {
        val host = ClaudeHost.of(baseUrl, model) ?: ClaudeHost.COMPATIBLE
        val claude = ClaudeModel(model)
        val body = JSONObject().put("max_tokens", if (host == ClaudeHost.BEDROCK) minOf(maxTokens, BEDROCK_MAX_TOKENS) else maxTokens)
        if (host == ClaudeHost.BEDROCK) {
            body.put("anthropic_version", claude.apiVersion(host))
            claude.betas(host).takeIf { it.isNotEmpty() }?.let { body.put("anthropic_beta", JSONArray(it)) }
        } else {
            body.put("model", if (host == ClaudeHost.ANTHROPIC) claude.firstPartyId else model).put("stream", true)
        }
        claude.configure(body, effort, host)

        val all = (0 until messages.length()).mapNotNull { messages.optJSONObject(it) }
        val system = all.takeWhile { it.optString("role") == "system" }.map(::textOf).filter { it.isNotBlank() }.map(::textBlock)
        val turns = turnsOf(all.dropWhile { it.optString("role") == "system" })
        if (tools != null && tools.length() > 0) {
            body.put("tools", toolsOf(tools, claude.streamsArguments(host)))
            // What the last request wrote to the cache ends at the older of the two user turns, and the next one will read up to the newer.
            val ends = listOfNotNull(system.lastOrNull()) + turns.filter { it.role == "user" }.takeLast(2).map { it.blocks.last() }
            ends.forEach { it.put("cache_control", JSONObject().put("type", "ephemeral")) }
        }
        if (system.isNotEmpty()) body.put("system", JSONArray(system))
        return body.put("messages", JSONArray(turns.map { JSONObject().put("role", it.role).put("content", JSONArray(it.blocks)) }))
    }

    /** Reads the answer to a [request] body made by [requestBody]. */
    fun streamOf(request: JSONObject): ClaudeStream = ClaudeStream(showsProgress = request.optJSONObject("thinking")?.optString("display") == "updates")

    private class Turn(
        val role: String,
    ) {
        val blocks = ArrayList<JSONObject>()
    }

    /** Claude wants user and assistant in turns, so neighbours of the same role become one. */
    private fun turnsOf(messages: List<JSONObject>): List<Turn> {
        val turns = ArrayList<Turn>()
        for (message in messages) {
            val role = if (message.optString("role") == "assistant") "assistant" else "user"
            val blocks =
                when (message.optString("role")) {
                    "assistant" -> writtenBlocks(message)
                    "tool" -> listOf(toolResult(message))
                    else -> userBlocks(message)
                }
            if (blocks.isEmpty()) continue
            val turn = turns.lastOrNull()?.takeIf { it.role == role } ?: Turn(role).also { turns += it }
            turn.blocks += blocks
        }
        // An answer cannot be begun for Claude.
        if (turns.lastOrNull()?.role == "assistant") turns += Turn("user").also { it.blocks += textBlock("Continue.") }
        return turns
    }

    private fun userBlocks(message: JSONObject): List<JSONObject> {
        val parts = message.optJSONArray("content") ?: return listOf(textOf(message)).filter { it.isNotBlank() }.map(::textBlock)
        return (0 until parts.length()).mapNotNull { parts.optJSONObject(it) }.mapNotNull { part ->
            val image = part.optJSONObject("image_url")?.optString("url")
            when {
                image != null -> imageBlock(image)
                part.optString("text").isNotBlank() -> textBlock(part.optString("text"))
                else -> null
            }
        }
    }

    private fun imageBlock(url: String): JSONObject {
        val data = DATA_URL.matchEntire(url)?.groupValues
        val source =
            if (data == null) {
                JSONObject().put("type", "url").put("url", url)
            } else {
                JSONObject().put("type", "base64").put("media_type", data[1]).put("data", data[2])
            }
        return JSONObject().put("type", "image").put("source", source)
    }

    private fun toolResult(message: JSONObject): JSONObject {
        val text = textOf(message)
        val result = JSONObject().put("type", "tool_result").put("tool_use_id", message.optString("tool_call_id")).put("content", text.ifBlank { "(no output)" })
        return if (text.startsWith("ERROR") || text.startsWith("BLOCKED")) result.put("is_error", true) else result
    }

    /** What Claude wrote, without the calls that never got a result; or the same made up from the text and calls of another model. */
    private fun writtenBlocks(message: JSONObject): List<JSONObject> {
        val calls = message.optJSONArray("tool_calls")?.let { all -> (0 until all.length()).mapNotNull { all.optJSONObject(it) } }.orEmpty()
        val own = message.optJSONArray(BLOCKS)
        if (own != null) {
            val answered = calls.mapTo(HashSet()) { it.optString("id") }
            return (0 until own.length()).mapNotNull { own.optJSONObject(it) }.filter { it.optString("type") != "tool_use" || it.optString("id") in answered }
        }
        val text = listOf(textOf(message)).filter { it.isNotBlank() }.map(::textBlock)
        return text +
            calls.map { call ->
                val function = call.optJSONObject("function") ?: JSONObject()
                val input = runCatching { JSONObject(function.optString("arguments")) }.getOrElse { JSONObject() }
                JSONObject().put("type", "tool_use").put("id", call.optString("id")).put("name", function.optString("name")).put("input", input)
            }
    }

    private fun toolsOf(
        tools: JSONArray,
        streamArguments: Boolean,
    ): JSONArray =
        JSONArray(
            (0 until tools.length()).mapNotNull { tools.optJSONObject(it) }.map { tool ->
                val function = tool.optJSONObject("function") ?: tool
                val spec =
                    JSONObject()
                        .put("name", function.optString("name"))
                        .put("description", function.optString("description"))
                        .put("input_schema", function.optJSONObject("parameters") ?: JSONObject().put("type", "object"))
                if (streamArguments) spec.put("eager_input_streaming", true) else spec
            },
        )

    private fun textBlock(text: String): JSONObject = JSONObject().put("type", "text").put("text", text)

    private fun textOf(message: JSONObject): String =
        when (val content = message.opt("content")) {
            is String -> content
            is JSONArray -> (0 until content.length()).mapNotNull { content.optJSONObject(it)?.optString("text")?.takeIf { text -> text.isNotBlank() } }.joinToString("\n")
            else -> ""
        }
}
