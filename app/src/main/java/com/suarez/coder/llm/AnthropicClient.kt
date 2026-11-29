package com.suarez.coder.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Direct client for Anthropic's native Messages API (`/v1/messages`).
 * Supports prompt caching (`cache_control: {"type": "ephemeral"}`),
 * tool use / tool result conversion, extended thinking, SSE streaming,
 * and Retry-After / exponential backoff on 429, 529, and 5xx errors.
 */
class AnthropicClient(
    private val apiKey: String,
    override val model: String = DEFAULT_MODEL,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val http: OkHttpClient = defaultHttp(),
    private val defaultMaxTokens: Int = DEFAULT_MAX_TOKENS,
) : LlmClient {

    private val cleanBaseUrl: String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    override suspend fun complete(
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
        options: CallOptions,
    ): LlmResponse = withContext(Dispatchers.IO) {
        val body = buildRequestBody(system, history, tools, options, stream = true)
        val req = Request.Builder()
            .url("$cleanBaseUrl/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()

        executeWithRetry(req) { responseBody ->
            parseSseStream(responseBody, options.onProgress, options.watchdog)
        }
    }

    override suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$cleanBaseUrl/v1/models")
            .header("x-api-key", apiKey)
            .header("anthropic-version", ANTHROPIC_VERSION)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw LlmException("Anthropic /v1/models HTTP ${resp.code}: ${raw.take(300)}")
            }
            val arr = JSONObject(raw).optJSONArray("data") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                    if (id.isNotBlank()) add(id)
                }
            }
        }
    }

    internal fun buildRequestBody(
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
        options: CallOptions,
        stream: Boolean,
    ): JSONObject {
        val maxTokens = (options.maxOutputTokens ?: defaultMaxTokens).coerceAtLeast(1024)
        val root = JSONObject()
        root.put("model", model)
        root.put("max_tokens", maxTokens)
        root.put("stream", stream)

        val thinkingBudget = resolveThinkingBudget(options, maxTokens)
        if (thinkingBudget > 0 && supportsThinking(model)) {
            root.put(
                "thinking",
                JSONObject()
                    .put("type", "enabled")
                    .put("budget_tokens", thinkingBudget),
            )
        } else {
            options.temperature?.let { root.put("temperature", it) }
            options.topP?.let { root.put("top_p", it) }
        }

        if (system.isNotBlank()) {
            val sysBlocks = JSONArray().put(
                JSONObject()
                    .put("type", "text")
                    .put("text", system)
                    .put("cache_control", JSONObject().put("type", "ephemeral")),
            )
            root.put("system", sysBlocks)
        }

        if (tools.isNotEmpty()) {
            val toolsArr = JSONArray()
            tools.forEachIndexed { idx, spec ->
                val toolObj = JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("input_schema", spec.parameters)
                if (idx == tools.lastIndex) {
                    toolObj.put("cache_control", JSONObject().put("type", "ephemeral"))
                }
                toolsArr.put(toolObj)
            }
            root.put("tools", toolsArr)
        }

        root.put("messages", convertMessages(history))
        return root
    }

    private fun resolveThinkingBudget(options: CallOptions, maxTokens: Int): Int {
        if (options.minimalThinking) return 0
        val explicit = options.reasoningMaxTokens ?: 0
        val requested = when {
            explicit > 0 -> explicit
            options.thinkingLevel.equals("high", ignoreCase = true) -> 8192
            options.thinkingLevel.equals("medium", ignoreCase = true) -> 4096
            options.thinkingLevel.equals("low", ignoreCase = true) -> 1024
            else -> 0
        }
        if (requested <= 0 || maxTokens <= 1024) return 0
        return min(requested, maxTokens - 1024).coerceAtLeast(1024)
    }

    internal fun convertMessages(history: List<ChatMessage>): JSONArray {
        val out = JSONArray()
        var i = 0
        while (i < history.size) {
            when (val msg = history[i]) {
                is ChatMessage.User -> {
                    val blocks = JSONArray()
                    for (path in msg.images) {
                        val file = File(path)
                        if (file.exists() && file.isFile) {
                            val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                            blocks.put(
                                JSONObject()
                                    .put("type", "image")
                                    .put(
                                        "source",
                                        JSONObject()
                                            .put("type", "base64")
                                            .put("media_type", "image/jpeg")
                                            .put("data", b64),
                                    ),
                            )
                        }
                    }
                    if (msg.text.isNotEmpty() || blocks.length() == 0) {
                        blocks.put(JSONObject().put("type", "text").put("text", msg.text))
                    }
                    appendOrMerge(out, "user", blocks)
                    i++
                }
                is ChatMessage.ContextBlock -> {
                    val blocks = JSONArray().put(
                        JSONObject().put("type", "text").put("text", msg.text),
                    )
                    appendOrMerge(out, "user", blocks)
                    i++
                }
                is ChatMessage.Summary -> {
                    val blocks = JSONArray().put(
                        JSONObject().put("type", "text").put("text", "[Özet]\n${msg.text}"),
                    )
                    appendOrMerge(out, "user", blocks)
                    i++
                }
                is ChatMessage.Assistant -> {
                    val blocks = JSONArray()
                    if (msg.text.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", msg.text))
                    }
                    for (tc in msg.toolCalls) {
                        blocks.put(
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.id)
                                .put("name", tc.name)
                                .put("input", tc.args),
                        )
                    }
                    if (blocks.length() > 0) {
                        appendOrMerge(out, "assistant", blocks)
                    }
                    i++
                }
                is ChatMessage.ToolResult -> {
                    val blocks = JSONArray()
                    while (i < history.size && history[i] is ChatMessage.ToolResult) {
                        val tr = history[i] as ChatMessage.ToolResult
                        val trObj = JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", tr.callId)
                            .put("content", tr.content)
                        if (tr.isError) trObj.put("is_error", true)
                        blocks.put(trObj)
                        i++
                    }
                    appendOrMerge(out, "user", blocks)
                }
                is ChatMessage.Notice,
                is ChatMessage.UsageRecord,
                is ChatMessage.CompactMark,
                is ChatMessage.RouteInfo,
                -> {
                    i++
                }
            }
        }

        // Cache the last user message block for multi-turn prompt caching.
        for (idx in out.length() - 1 downTo 0) {
            val m = out.optJSONObject(idx) ?: continue
            if (m.optString("role") == "user") {
                val content = m.optJSONArray("content") ?: break
                val lastBlock = content.optJSONObject(content.length() - 1) ?: break
                lastBlock.put("cache_control", JSONObject().put("type", "ephemeral"))
                break
            }
        }
        return out
    }

    private fun appendOrMerge(out: JSONArray, role: String, blocks: JSONArray) {
        val last = if (out.length() > 0) out.optJSONObject(out.length() - 1) else null
        if (last != null && last.optString("role") == role) {
            val existing = last.optJSONArray("content")
            if (existing != null) {
                for (j in 0 until blocks.length()) existing.put(blocks.get(j))
                return
            }
        }
        out.put(JSONObject().put("role", role).put("content", blocks))
    }

    private suspend fun <T> executeWithRetry(
        request: Request,
        onSuccess: (okhttp3.ResponseBody) -> T,
    ): T {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < MAX_RETRIES) {
            attempt++
            try {
                var retryWaitMs: Long? = null
                var result: T? = null
                http.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body ?: throw LlmException("Empty response body from Anthropic")
                        result = onSuccess(body)
                    } else {
                        val code = resp.code
                        val errText = resp.body?.string().orEmpty()
                        if ((code == 429 || code == 529 || code >= 500) && attempt < MAX_RETRIES) {
                            val retryAfterSec = resp.header("retry-after")?.toLongOrNull()
                            retryWaitMs = if (retryAfterSec != null && retryAfterSec > 0) {
                                min(retryAfterSec * 1000L, MAX_BACKOFF_MS)
                            } else {
                                min(BASE_BACKOFF_MS * (1L shl (attempt - 1)), MAX_BACKOFF_MS)
                            }
                            lastError = LlmException("Anthropic HTTP $code: ${errText.take(400)}")
                        } else {
                            throw LlmException("Anthropic HTTP $code: ${errText.take(400)}")
                        }
                    }
                }
                if (result != null) return result!!
                if (retryWaitMs != null) {
                    delay(retryWaitMs!!)
                    continue
                }
            } catch (e: IOException) {
                lastError = LlmException("Anthropic network error: ${e.message}")
                if (attempt >= MAX_RETRIES) throw lastError!!
                val waitMs = min(BASE_BACKOFF_MS * (1L shl (attempt - 1)), MAX_BACKOFF_MS)
                delay(waitMs)
            }
        }
        throw lastError ?: LlmException("Anthropic request failed after $MAX_RETRIES attempts")
    }

    internal fun parseSseStream(
        body: okhttp3.ResponseBody,
        onProgress: ((StreamProgress) -> Unit)?,
        watchdog: MidStreamWatchdog?,
    ): LlmResponse {
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val toolBlocks = linkedMapOf<Int, ToolBuilder>()
        var inputTokens = 0L
        var outputTokens = 0L
        var cachedTokens = 0L
        var stopReason: String? = null
        var cutByWatchdog = false

        val source = body.source()
        while (!source.exhausted() && !cutByWatchdog) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue

            val event = runCatching { JSONObject(payload) }.getOrNull() ?: continue
            when (event.optString("type")) {
                "message_start" -> {
                    val usage = event.optJSONObject("message")?.optJSONObject("usage")
                    if (usage != null) {
                        val cacheRead = usage.optLong("cache_read_input_tokens", 0L)
                        val cacheCreate = usage.optLong("cache_creation_input_tokens", 0L)
                        val baseInput = usage.optLong("input_tokens", 0L)
                        inputTokens = baseInput + cacheCreate + cacheRead
                        cachedTokens = cacheRead
                    }
                }
                "content_block_start" -> {
                    val idx = event.optInt("index", -1)
                    val block = event.optJSONObject("content_block") ?: continue
                    if (block.optString("type") == "tool_use" && idx >= 0) {
                        toolBlocks[idx] = ToolBuilder(
                            id = block.optString("id"),
                            name = block.optString("name"),
                        )
                    }
                }
                "content_block_delta" -> {
                    val idx = event.optInt("index", -1)
                    val delta = event.optJSONObject("delta") ?: continue
                    when (delta.optString("type")) {
                        "text_delta" -> {
                            val chunk = delta.optString("text")
                            if (chunk.isNotEmpty()) {
                                textBuf.append(chunk)
                                val verdict = watchdog?.observe(chunk, sawToolCall = toolBlocks.isNotEmpty())
                                if (verdict != null && verdict.cut) {
                                    cutByWatchdog = true
                                } else {
                                    onProgress?.invoke(
                                        StreamProgress(
                                            thoughtChars = thoughtBuf.length,
                                            textChars = textBuf.length,
                                            toolCalls = toolBlocks.size,
                                            lastThought = thoughtBuf.takeLast(120).toString(),
                                        ),
                                    )
                                }
                            }
                        }
                        "thinking_delta" -> {
                            val chunk = delta.optString("thinking")
                            if (chunk.isNotEmpty()) {
                                thoughtBuf.append(chunk)
                                onProgress?.invoke(
                                    StreamProgress(
                                        thoughtChars = thoughtBuf.length,
                                        textChars = textBuf.length,
                                        toolCalls = toolBlocks.size,
                                        lastThought = thoughtBuf.takeLast(120).toString(),
                                    ),
                                )
                            }
                        }
                        "input_json_delta" -> {
                            val partial = delta.optString("partial_json")
                            if (partial.isNotEmpty()) {
                                toolBlocks[idx]?.args?.append(partial)
                            }
                        }
                    }
                }
                "message_delta" -> {
                    val delta = event.optJSONObject("delta")
                    if (delta != null && delta.has("stop_reason")) {
                        stopReason = delta.optString("stop_reason")
                    }
                    val usage = event.optJSONObject("usage")
                    if (usage != null) {
                        outputTokens = usage.optLong("output_tokens", outputTokens)
                    }
                }
                "error" -> {
                    val err = event.optJSONObject("error")
                    val msg = err?.optString("message").orEmpty().ifBlank { payload.take(300) }
                    throw LlmException("Anthropic stream error: $msg")
                }
            }
        }

        val calls = toolBlocks.values.map { tb ->
            val argsObj = runCatching {
                val raw = tb.args.toString().trim()
                if (raw.isEmpty()) JSONObject() else JSONObject(raw)
            }.getOrElse { JSONObject() }
            ToolCall(
                id = tb.id.ifBlank { "tool_${tb.name}" },
                name = tb.name,
                args = argsObj,
            )
        }

        val message = ChatMessage.Assistant(
            text = textBuf.toString(),
            toolCalls = calls,
            reasoning = thoughtBuf.toString().ifBlank { null },
            model = model,
        )
        val usage = Usage(
            input = inputTokens,
            output = outputTokens,
            cached = cachedTokens,
        )
        return LlmResponse(
            message = message,
            usage = usage,
            truncated = stopReason == "max_tokens" || cutByWatchdog,
        )
    }

    private class ToolBuilder(
        val id: String,
        val name: String,
        val args: StringBuilder = StringBuilder(),
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://api.anthropic.com"
        const val DEFAULT_MODEL = "claude-sonnet-4-6"
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val DEFAULT_MAX_TOKENS = 8192
        private const val MAX_RETRIES = 4
        private const val BASE_BACKOFF_MS = 1_500L
        private const val MAX_BACKOFF_MS = 30_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun supportsThinking(model: String): Boolean {
            val m = model.lowercase()
            return m.contains("claude-3-7") ||
                m.contains("claude-sonnet-4") ||
                m.contains("claude-opus-4") ||
                m.contains("claude-haiku-4")
        }

        private fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
