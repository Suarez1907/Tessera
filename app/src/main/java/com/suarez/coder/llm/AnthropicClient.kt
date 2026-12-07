package com.suarez.coder.llm

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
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
    private val endpointRoot: String = cleanBaseUrl.removeSuffix("/v1")
    private val useBearerAuth: Boolean = isBedrockEndpoint(cleanBaseUrl)

    private fun Request.Builder.withAuth(): Request.Builder = apply {
        if (useBearerAuth) {
            header("Authorization", "Bearer $apiKey")
        } else {
            header("x-api-key", apiKey)
        }
    }

    override suspend fun complete(
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
        options: CallOptions,
    ): LlmResponse = withContext(Dispatchers.IO) {
        val body = buildRequestBody(system, history, tools, options, stream = true)
        val req = Request.Builder()
            .url("$endpointRoot/v1/messages")
            .withAuth()
            .header("anthropic-version", ANTHROPIC_VERSION)
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
            .apply { if (options.freshSocket) header("Connection", "close") }
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()

        val idleMs = options.stallTimeoutMs ?: 60_000L
        val streamHttp = Http.streamClient(idleMs, options.freshSocket, base = http)
        executeWithRetry(req, streamHttp, idleMs) { responseBody, cancel ->
            parseSseStream(responseBody, options.onProgress, options.watchdog, cancel)
        }
    }

    override suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$endpointRoot/v1/models")
            .withAuth()
            .header("anthropic-version", ANTHROPIC_VERSION)
            .get()
            .build()
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(LlmException("Anthropic /v1/models network error: ${e.message}"))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        try {
                            val raw = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resumeWithException(LlmException("Anthropic /v1/models HTTP ${resp.code}: ${raw.take(300)}"))
                                return
                            }
                            val arr = JSONObject(raw).optJSONArray("data") ?: JSONArray()
                            val ids = buildList {
                                for (i in 0 until arr.length()) {
                                    val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                                    if (id.isNotBlank()) add(id)
                                }
                            }
                            if (cont.isActive) cont.resume(ids)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }
                }
            })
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
        // Thinking/reasoning açık isteklerde temperature/top_p ASLA gönderilmez (Anthropic HTTP 400 önlemi);
        // bütçe 0'a kısalsa bile (ör. max_tokens sınırı) istek thinking istiyorsa sampling alanları atlanır.
        val thinkingRequested = !options.minimalThinking &&
            ((options.reasoningMaxTokens ?: 0) > 0 ||
                options.thinkingLevel?.lowercase() in setOf("low", "medium", "high", "xhigh"))
        if (thinkingBudget > 0 && supportsThinking(model)) {
            root.put(
                "thinking",
                JSONObject()
                    .put("type", "enabled")
                    .put("budget_tokens", thinkingBudget),
            )
        } else if (!(thinkingRequested && supportsThinking(model))) {
            options.temperature?.let { root.put("temperature", it) }
            options.topP?.let { root.put("top_p", it) }
        }

        if (system.isNotBlank()) {
            val sysBlocks = JSONArray().put(
                JSONObject()
                    .put("type", "text")
                    .put("text", system)
                    .put("cache_control", cacheControlJson(options.cacheTtl)),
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
                    toolObj.put("cache_control", cacheControlJson(options.cacheTtl))
                }
                toolsArr.put(toolObj)
            }
            root.put("tools", toolsArr)
        }

        root.put("messages", convertMessages(history, options.cacheTtl))
        return root
    }

    private fun cacheControlJson(ttl: String?): JSONObject =
        JSONObject().put("type", "ephemeral").apply {
            if (ttl == "1h") put("ttl", "1h")
        }

    private fun resolveThinkingBudget(options: CallOptions, maxTokens: Int): Int {
        if (options.minimalThinking) return 0
        val explicit = options.reasoningMaxTokens ?: 0
        val requested = when {
            explicit > 0 -> explicit
            options.thinkingLevel.equals("xhigh", ignoreCase = true) -> 16384
            options.thinkingLevel.equals("high", ignoreCase = true) -> 8192
            options.thinkingLevel.equals("medium", ignoreCase = true) -> 4096
            options.thinkingLevel.equals("low", ignoreCase = true) -> 1024
            else -> 0
        }
        if (requested <= 0 || maxTokens <= 1024) return 0
        return min(requested, maxTokens - 1024).coerceAtLeast(1024)
    }

    internal fun convertMessages(history: List<ChatMessage>, cacheTtl: String? = null): JSONArray {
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
                    if (!msg.reasoning.isNullOrBlank() && !msg.textSignature.isNullOrBlank()) {
                        blocks.put(
                            JSONObject()
                                .put("type", "thinking")
                                .put("thinking", msg.reasoning)
                                .put("signature", msg.textSignature),
                        )
                    }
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
                lastBlock.put("cache_control", cacheControlJson(cacheTtl))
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

    private class RetryResponseException(val waitMs: Long, val err: LlmException) : Exception(err.message)

    private suspend fun <T> executeWithRetry(
        request: Request,
        client: OkHttpClient = http,
        idleTimeoutMs: Long = 60_000L,
        onSuccess: (ResponseBody, () -> Unit) -> T,
    ): T {
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < MAX_RETRIES) {
            attempt++
            try {
                return suspendCancellableCoroutine { cont ->
                    val call = client.newCall(request)
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            val mapped = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                                com.suarez.coder.agent.StreamIdleTimeoutException(
                                    "anthropic:$model",
                                    idleTimeoutMs,
                                    "Anthropic akışı ${idleTimeoutMs / 1000L} sn boyunca yeni veri üretmedi (takıldı / timeout).",
                                )
                            } else e
                            if (cont.isActive) cont.resumeWithException(mapped)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            response.use { resp ->
                                try {
                                    if (resp.isSuccessful) {
                                        val body = resp.body ?: throw LlmException("Empty response body from Anthropic")
                                        val out = onSuccess(body) { call.cancel() }
                                        if (cont.isActive) cont.resume(out)
                                    } else {
                                        val code = resp.code
                                        val errText = resp.body?.string().orEmpty()
                                        val err = LlmException("Anthropic HTTP $code: ${errText.take(400)}")
                                        if ((code == 429 || code == 529 || code >= 500) && attempt < MAX_RETRIES) {
                                            val retryAfterSec = resp.header("retry-after")?.toLongOrNull()
                                            val waitMs = if (retryAfterSec != null && retryAfterSec > 0) {
                                                min(retryAfterSec * 1000L, MAX_BACKOFF_MS)
                                            } else {
                                                min(BASE_BACKOFF_MS * (1L shl (attempt - 1)), MAX_BACKOFF_MS)
                                            }
                                            if (cont.isActive) cont.resumeWithException(RetryResponseException(waitMs, err))
                                        } else {
                                            if (cont.isActive) cont.resumeWithException(err)
                                        }
                                    }
                                } catch (e: WatchdogCut) {
                                    if (cont.isActive) cont.resumeWithException(e)
                                } catch (e: IOException) {
                                    val mapped = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                                        com.suarez.coder.agent.StreamIdleTimeoutException(
                                            "anthropic:$model",
                                            idleTimeoutMs,
                                            "Anthropic akışı ${idleTimeoutMs / 1000L} sn boyunca yeni veri üretmedi (takıldı / timeout).",
                                        )
                                    } else e
                                    if (cont.isActive) cont.resumeWithException(mapped)
                                } catch (e: Exception) {
                                    if (cont.isActive) cont.resumeWithException(e)
                                }
                            }
                        }
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: WatchdogCut) {
                throw e
            } catch (e: com.suarez.coder.agent.StreamIdleTimeoutException) {
                throw e
            } catch (e: RetryResponseException) {
                lastError = e.err
                delay(e.waitMs)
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
        body: ResponseBody,
        onProgress: ((StreamProgress) -> Unit)?,
        watchdog: MidStreamWatchdog?,
        onCancel: (() -> Unit)? = null,
    ): LlmResponse {
        val textBuf = StringBuilder()
        val thoughtBuf = StringBuilder()
        val thoughtSigBuf = StringBuilder()
        val toolBlocks = linkedMapOf<Int, ToolBuilder>()
        var inputTokens = 0L
        var outputTokens = 0L
        var cachedTokens = 0L
        var actualUsd: Double? = null
        var stopReason: String? = null
        var cutByWatchdog = false
        var lastProgressAt = 0L
        var lastToolCount = 0

        fun emitProgress(force: Boolean = false) {
            val cb = onProgress ?: return
            val now = System.currentTimeMillis()
            if (!force && now - lastProgressAt < 200L && toolBlocks.size == lastToolCount) return
            lastProgressAt = now
            lastToolCount = toolBlocks.size
            cb.invoke(
                StreamProgress(
                    thoughtChars = thoughtBuf.length,
                    textChars = textBuf.length,
                    toolCalls = toolBlocks.size,
                    lastThought = thoughtBuf.takeLast(120).toString(),
                    previewText = textBuf.takeLast(4_000).toString(),
                ),
            )
        }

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
                        Usage.parseCostUsd(usage)?.let { actualUsd = it }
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
                        emitProgress(force = true)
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
                                    onCancel?.invoke()
                                    throw WatchdogCut(
                                        verdict.reason!!,
                                        verdict.consumedChars,
                                        watchdog.captured().ifBlank { textBuf.toString() },
                                        Usage(input = inputTokens, output = outputTokens, cached = cachedTokens, actualUsd = actualUsd),
                                    )
                                }
                                emitProgress()
                            }
                        }
                        "thinking_delta" -> {
                            val chunk = delta.optString("thinking")
                            if (chunk.isNotEmpty()) {
                                thoughtBuf.append(chunk)
                                emitProgress()
                            }
                        }
                        "signature_delta" -> {
                            val sig = delta.optString("signature")
                            if (sig.isNotEmpty()) thoughtSigBuf.append(sig)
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
                        Usage.parseCostUsd(usage)?.let { actualUsd = it }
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
            textSignature = thoughtSigBuf.toString().ifBlank { null },
            model = model,
        )
        val usage = Usage(
            input = inputTokens,
            output = outputTokens,
            cached = cachedTokens,
            actualUsd = actualUsd,
        )
        return LlmResponse(
            message = message,
            usage = usage,
            truncated = stopReason == "max_tokens" || cutByWatchdog,
            costUsd = actualUsd,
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

        fun isBedrockEndpoint(baseUrl: String): Boolean {
            val u = baseUrl.lowercase()
            return u.contains("bedrock-runtime") || u.contains(".amazonaws.com")
        }

        fun supportsThinking(model: String): Boolean {
            val m = model.lowercase()
            return m.contains("claude-3-7") ||
                m.contains("claude-sonnet-4") ||
                m.contains("claude-opus-4") ||
                m.contains("claude-haiku-4") ||
                m.contains("claude-sonnet-5") ||
                m.contains("claude-opus-5") ||
                m.contains("claude-haiku-5")
        }

        private fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
