package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Bedrock native Converse API support for the models whose prompt cache only works through `converse`.
 *
 * On Bedrock's OpenAI-compatible endpoint these models return 0 cached tokens, while `/model/{id}/converse` with a
 * `cachePoint` block gets real cache reads. Only [CONVERSE_MODELS] take this path; every other binding keeps the
 * OpenAI-compatible chat-completions call.
 *
 * The runner keeps its OpenAI-shaped message list. [buildRequestBody] maps it to Converse, [ConverseStream] reads the
 * answer while it is written, and [toOpenAiShape] maps the whole one back to a chat-completions body, so the existing response parser, usage accounting and tool
 * call handling run unchanged.
 */
object BedrockConverseClient {
    const val ERGO_MODEL: String = "us.amazon.ergo-1.0"

    /** The same model without a fixed region. AWS charges 10% less for it than for [ERGO_MODEL]. */
    const val ERGO_GLOBAL_MODEL: String = "global.amazon.ergo-1.0"
    const val NOVA_2_LITE_MODEL: String = "us.amazon.nova-2-lite-v1:0"
    const val BEDROCK_PROVIDER: String = "aws_bedrock"

    /** Models served through Converse, exact match on the trimmed, lowercased id. */
    val CONVERSE_MODELS: List<String> = listOf(ERGO_MODEL, ERGO_GLOBAL_MODEL, NOVA_2_LITE_MODEL)

    /**
     * Stands after the results of tools, where Ergo takes no cachePoint. It used to be a dot, which Ergo now and then took
     * for a message of the user ("Nokta mesajınızı … bir işaret olarak alıyorum").
     */
    internal const val AFTER_RESULTS = "[harness] End of the tool results."

    /** Models that reject the `temperature` field. It is never sent to them. */
    private val NO_TEMPERATURE_MODELS: Set<String> = setOf(ERGO_MODEL, ERGO_GLOBAL_MODEL)

    /** An API key may be allowed to ask a model without being allowed to have the answer streamed. */
    fun isStreamRefused(status: Int, body: String): Boolean = status == 403 && body.contains("ResponseStream", ignoreCase = true)

    private const val SUFFIX_OPENAI_V1 = "/openai/v1"

    fun isConverseModel(model: String): Boolean = model.trim().lowercase(Locale.ROOT) in CONVERSE_MODELS

    /**
     * True for a Converse model on Bedrock. Bedrock is recognised by the provider name the runner uses
     * (`aws_bedrock`), the one the MCP bridge sends (`bedrock`), or a `bedrock-runtime.` base URL, because a job's
     * default binding may carry no provider at all.
     */
    fun isConverseBinding(
        provider: String,
        model: String,
        baseUrl: String = "",
    ): Boolean {
        val p = provider.trim().lowercase(Locale.ROOT)
        val onBedrock =
            p == BEDROCK_PROVIDER || p == "bedrock" || baseUrl.trim().lowercase(Locale.ROOT).contains("bedrock-runtime.")
        return onBedrock && isConverseModel(model)
    }

    /**
     * Converse endpoint: `{runtimeBase}/model/{modelId}/converse-stream`, where runtimeBase drops a trailing `/openai/v1`.
     * [wholeAnswerUrl] is the one that sends nothing before the answer is complete.
     */
    fun converseUrl(baseUrl: String, model: String): String = "${wholeAnswerUrl(baseUrl, model)}-stream"

    fun wholeAnswerUrl(baseUrl: String, model: String): String {
        val runtimeBase = baseUrl.trim().trimEnd('/').removeSuffix(SUFFIX_OPENAI_V1).trimEnd('/')
        val encodedModel = URLEncoder.encode(model.trim(), "UTF-8")
        return "$runtimeBase/model/$encodedModel/converse"
    }

    /**
     * Converse request body from OpenAI-style [messages] (`system`, `user`, `assistant` with `tool_calls`, `tool`).
     *
     * - System text goes to `system`, followed by one `cachePoint`.
     * - Consecutive turns of the same Converse role are merged, since Converse needs alternating roles.
     * - A `cachePoint` closes the message right before the newest user or tool turn, so the stable history is cached.
     * - [tools] is the OpenAI tool array (`{"type":"function","function":{...}}`); null sends no toolConfig.
     * - [temperature] is dropped for models in [NO_TEMPERATURE_MODELS].
     * - [mustCallTool] takes no answer without a tool call.
     */
    fun buildRequestBody(
        model: String,
        messages: JSONArray,
        tools: JSONArray?,
        maxTokens: Int,
        temperature: Double?,
        mustCallTool: Boolean = false,
    ): JSONObject {
        val system = JSONArray()
        val groups = ArrayList<Group>()
        var newestIdx = -1
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            when (m.optString("role").trim().lowercase(Locale.ROOT)) {
                "system" -> {
                    val text = textOf(m)
                    if (text.isNotBlank()) system.put(JSONObject().put("text", text))
                }
                "user" -> {
                    newestIdx = i
                    userBlocks(m).forEach { groups.addTurn(i, "user", it) }
                }
                "assistant" -> {
                    val reasoningBlocks = m.optJSONArray("converse_reasoning_blocks")
                    if (reasoningBlocks != null) {
                        for (r in 0 until reasoningBlocks.length()) {
                            val rb = reasoningBlocks.optJSONObject(r) ?: continue
                            groups.addTurn(i, "assistant", JSONObject().put("reasoningContent", rb))
                        }
                    }
                    val text = textOf(m)
                    if (text.isNotBlank()) groups.addTurn(i, "assistant", JSONObject().put("text", text))
                    val calls = m.optJSONArray("tool_calls")
                    if (calls != null) {
                        for (c in 0 until calls.length()) {
                            val call = calls.optJSONObject(c) ?: continue
                            val fn = call.optJSONObject("function") ?: continue
                            val name = fn.optString("name").trim()
                            if (name.isBlank()) continue
                            val toolUse =
                                JSONObject()
                                    .put("toolUseId", call.optString("id"))
                                    .put("name", name)
                                    .put("input", argsObject(fn.opt("arguments")))
                            groups.addTurn(i, "assistant", JSONObject().put("toolUse", toolUse))
                        }
                    }
                }
                "tool" -> {
                    newestIdx = i
                    val result =
                        JSONObject()
                            .put("toolUseId", m.optString("tool_call_id"))
                            // Converse rejects empty text blocks, so an empty tool output gets a placeholder.
                            .put("content", JSONArray().put(JSONObject().put("text", textOf(m).ifBlank { "(no output)" })))
                    groups.addTurn(i, "user", JSONObject().put("toolResult", result))
                }
                else -> Unit
            }
        }
        // Rolling KV-cache point (S1b): Ergo answers HTTP 400 to a cachePoint on an assistant message or right
        // after a toolResult block. To keep the prefix byte-identical across turns while sliding the cachePoint
        // forward on every turn, every toolResult-ending user group gets the same short trailing text
        // block and the rolling cachePoint is placed at the end of the newest user group.
        val newestGroup = groups.indexOfLast { g -> g.origIndexes.any { it == newestIdx } }
        val rollingCacheGroup =
            when {
                newestGroup >= 0 && groups[newestGroup].role == "user" -> newestGroup
                else -> groups.indexOfLast { it.role == "user" }
            }
        if (system.length() > 0) system.put(cachePoint())

        val converseMessages = JSONArray()
        groups.forEachIndexed { gi, g ->
            val content = JSONArray(g.blocks)
            if (g.role == "user" && g.blocks.lastOrNull()?.has("text") != true) {
                content.put(JSONObject().put("text", AFTER_RESULTS))
            }
            if (gi == rollingCacheGroup) content.put(cachePoint())
            converseMessages.put(JSONObject().put("role", g.role).put("content", content))
        }

        val body = JSONObject().put("messages", converseMessages)
        if (system.length() > 0) body.put("system", system)
        val inference = JSONObject().put("maxTokens", maxTokens)
        if (temperature != null && model.trim().lowercase(Locale.ROOT) !in NO_TEMPERATURE_MODELS) {
            inference.put("temperature", temperature)
        }
        body.put("inferenceConfig", inference)
        if (tools != null && tools.length() > 0) {
            val config = JSONObject().put("tools", toolSpecs(tools))
            if (mustCallTool) config.put("toolChoice", JSONObject().put("any", JSONObject()))
            body.put("toolConfig", config)
        }
        return body
    }

    /**
     * Converse answer as an OpenAI chat-completions body: `choices[0].message` with text and `tool_calls`, and `usage`
     * with `prompt_tokens` = inputTokens + cacheRead + cacheWrite (input includes cached) and
     * `prompt_tokens_details.cached_tokens` = cacheRead. A body that is not Converse JSON is returned unchanged.
     */
    fun toOpenAiShape(rawBody: String): String {
        val json = runCatching { JSONObject(rawBody) }.getOrNull() ?: return rawBody
        val message = json.optJSONObject("output")?.optJSONObject("message") ?: return rawBody
        val texts = StringBuilder()
        val toolCalls = JSONArray()
        val reasoningBlocks = JSONArray()
        val content = message.optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            block.optJSONObject("reasoningContent")?.let { reasoningBlocks.put(it) }
            block.optString("text").takeIf { block.has("text") }?.let {
                if (texts.isNotEmpty()) texts.append('\n')
                texts.append(it)
            }
            val toolUse = block.optJSONObject("toolUse") ?: continue
            toolCalls.put(
                JSONObject()
                    .put("id", toolUse.optString("toolUseId"))
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", toolUse.optString("name"))
                            .put("arguments", (toolUse.optJSONObject("input") ?: JSONObject()).toString()),
                    ),
            )
        }
        val msg = JSONObject().put("role", "assistant").put("content", texts.toString())
        if (reasoningBlocks.length() > 0) msg.put("converse_reasoning_blocks", reasoningBlocks)
        if (toolCalls.length() > 0) msg.put("tool_calls", toolCalls)
        val usage = json.optJSONObject("usage") ?: JSONObject()
        val cacheRead = usage.optLong("cacheReadInputTokens", 0L).coerceAtLeast(0L)
        val cacheWrite = usage.optLong("cacheWriteInputTokens", 0L).coerceAtLeast(0L)
        val inputTokens = usage.optLong("inputTokens", 0L).coerceAtLeast(0L)
        val outputTokens = usage.optLong("outputTokens", 0L).coerceAtLeast(0L)
        val promptTokens = inputTokens + cacheRead + cacheWrite
        val openAiUsage =
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", outputTokens)
                .put("total_tokens", promptTokens + outputTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cacheRead).put("cache_write_tokens", cacheWrite))
        val finish =
            when (json.optString("stopReason")) {
                "tool_use" -> "tool_calls"
                "max_tokens" -> "length"
                else -> "stop"
            }
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("index", 0).put("finish_reason", finish).put("message", msg)))
            .put("usage", openAiUsage)
            .toString()
    }

    private class Group(val role: String) {
        val blocks = ArrayList<JSONObject>()
        val origIndexes = ArrayList<Int>()
    }

    private fun ArrayList<Group>.addTurn(origIndex: Int, role: String, block: JSONObject) {
        val last = lastOrNull()
        val group = if (last != null && last.role == role) last else Group(role).also { add(it) }
        group.blocks += block
        group.origIndexes += origIndex
    }

    private fun cachePoint(): JSONObject = JSONObject().put("cachePoint", JSONObject().put("type", "default"))

    private fun textOf(m: JSONObject): String {
        return when (val content = m.opt("content")) {
            is String -> content
            is JSONArray ->
                (0 until content.length())
                    .mapNotNull { content.optJSONObject(it)?.optString("text")?.takeIf { t -> t.isNotBlank() } }
                    .joinToString("\n")
            else -> ""
        }
    }

    private fun userBlocks(m: JSONObject): List<JSONObject> {
        val said = if (PictureParts.isPictured(m)) PictureParts.read(m) else UserMessage(textOf(m))
        return listOf(said.text).filter { it.isNotBlank() }.map { JSONObject().put("text", it) } +
            said.pictures.map { JSONObject().put("image", JSONObject().put("format", it.mime.substringAfter('/')).put("source", JSONObject().put("bytes", it.data))) }
    }

    private fun argsObject(raw: Any?): JSONObject =
        when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            else -> JSONObject()
        }

    private fun toolSpecs(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val tool = tools.optJSONObject(i) ?: continue
            val fn = tool.optJSONObject("function") ?: tool
            val name = fn.optString("name").trim()
            if (name.isBlank()) continue
            val spec =
                JSONObject()
                    .put("name", name)
                    .put("description", fn.optString("description"))
                    .put(
                        "inputSchema",
                        JSONObject().put("json", fn.optJSONObject("parameters") ?: JSONObject().put("type", "object")),
                    )
            out.put(JSONObject().put("toolSpec", spec))
        }
        return out
    }
}
