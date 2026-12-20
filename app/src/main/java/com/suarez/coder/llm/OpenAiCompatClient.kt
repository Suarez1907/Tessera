package com.suarez.coder.llm

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Client for DeepSeek, OpenRouter and any other OpenAI-compatible chat/completions API. */
class OpenAiCompatClient(
    private val name: String,
    private val baseUrl: String,
    private val apiKey: String,
    override val model: String,
    /** Send screenshots as image_url parts (only for models that accept images). */
    private val vision: Boolean = false,
    /** Mark the stable prefix with cache_control breakpoints (Anthropic models via OpenRouter). */
    private val cacheControl: Boolean = false,
    private val extraHeaders: Map<String, String> = emptyMap(),
    /** OpenRouter: ask for usage.cost (real USD) in every response. */
    private val openRouter: Boolean = false,
    /** The model accepts reasoning.effort (known from OpenRouter's model list). */
    private val reasoning: Boolean = false,
    /** The model accepts response_format (JSON mode). */
    private val json: Boolean = false,
    /** Waits between retries of temporary errors; visible for tests. */
    private val backoffMs: List<Long> = BACKOFF_MS,
    /** Optional provider + multi-key pool for automatic 429/402 Retry-After key rotation. */
    private val provider: com.suarez.coder.data.Provider? = null,
    private val keyPoolRaw: String? = null,
    private val http: okhttp3.OkHttpClient = Http.client,
) : LlmClient {

    private val cleanBaseUrl: String = baseUrl.trim().trimEnd('/')
    override val exhaustionKey: String get() = "$name|$cleanBaseUrl/$model"
    private val azureEndpoint: Boolean = isAzureEndpoint(cleanBaseUrl) || provider == com.suarez.coder.data.Provider.AZURE_AI
    private val bedrockMantleEndpoint: Boolean = isBedrockMantleEndpoint(cleanBaseUrl) ||
        (provider == com.suarez.coder.data.Provider.AWS_BEDROCK && !AnthropicClient.isBedrockEndpoint(cleanBaseUrl))

    @Volatile
    private var activeKey: String = apiKey

    companion object {
        /**
         * Request fields a provider may reject by name; a streaming call is retried without the named one.
         * temperature is not here: a rejected temperature is handled by the editor's serial fallback (one call
         * without it after the parallel candidates), which a per-call retry would turn into one per candidate.
         */
        private val OPTIONAL_REQUEST_FIELDS =
            listOf("reasoning", "response_format", "parallel_tool_calls", "service_tier", "top_p")

        const val THINKING_MIN_OUTPUT_TOKENS = 8_192
        const val TRUNCATED_RETRY_MIN_TOKENS = 16_384
        /** Temporary upstream/proxy failures: retried, never treated as a model mistake. */
        val TRANSIENT_CODES = setOf(408, 429, 500, 502, 503, 504, 520, 522, 524, 529)
        /** Retry waits; tests shorten them. */
        @Volatile var BACKOFF_MS = listOf(2_000L, 5_000L, 10_000L)
        private const val MAX_RETRY_AFTER_MS = 30_000L

        fun isTransient(code: Int) = code in TRANSIENT_CODES

        fun isAzureEndpoint(baseUrl: String): Boolean {
            val u = baseUrl.lowercase()
            return u.contains("azure.com") || u.contains("services.ai.azure.com")
        }

        fun isBedrockMantleEndpoint(baseUrl: String): Boolean =
            baseUrl.lowercase().contains("bedrock-mantle")

        /** Retry-After (seconds or HTTP-date); capped so a run never stalls for long. */
        fun retryAfterMs(header: String?): Long? = RetryPolicy.retryAfterMs(header, MAX_RETRY_AFTER_MS)
    }

    internal fun endpointUrl(path: String): String {
        val normalizedPath = if (path.startsWith("/")) path else "/$path"
        val qIdx = cleanBaseUrl.indexOf('?')
        val rawBase = if (qIdx >= 0) cleanBaseUrl.substring(0, qIdx).trimEnd('/') else cleanBaseUrl
        val query = if (qIdx >= 0) cleanBaseUrl.substring(qIdx) else ""
        val effectiveBase = if (bedrockMantleEndpoint &&
            !rawBase.endsWith("/v1", ignoreCase = true) &&
            !rawBase.contains("/v1/", ignoreCase = true)
        ) {
            "$rawBase/v1"
        } else {
            rawBase
        }
        return "$effectiveBase$normalizedPath$query"
    }

    private fun tryRotateKey(code: Int, retryAfterHeader: String?): Boolean {
        val prov = provider ?: return false
        if (code !in setOf(402, 429)) return false
        CredentialPoolManager.reportQuotaOrRateLimit(prov, activeKey, code, retryAfterHeader)
        val pool = keyPoolRaw.orEmpty()
        if (CredentialPoolManager.parseKeys(pool).size <= 1) return false
        val next = CredentialPoolManager.pickKey(prov, pool)
        if (next.isNotBlank() && next != activeKey) {
            activeKey = next
            return true
        }
        return false
    }

    /**
     * Sends [req]; 408/429/5xx/529 and dropped connections are retried after 2s → 5s → 10s (or Retry-After).
     * If a multi-key pool is configured, 429/402 rotates to the next healthy key after recording Retry-After cooldown.
     */
    private suspend fun send(req: Request, idleTimeoutMs: Long = 60_000L, freshSocket: Boolean = false): Http.Result {
        var attempt = 0
        var rotations = 0
        val maxRotations = keyPoolRaw?.let { CredentialPoolManager.parseKeys(it).size }?.coerceAtLeast(1) ?: 1
        var curReq = if (freshSocket) req.newBuilder().header("Connection", "close").build() else req
        val client = Http.streamClient(idleTimeoutMs, freshSocket, base = http)
        while (true) {
            val res = try {
                Http.execute(curReq, client)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: java.net.SocketTimeoutException) {
                throw com.suarez.coder.agent.StreamIdleTimeoutException(
                    "openai:$model",
                    idleTimeoutMs,
                    "$name isteği ${idleTimeoutMs / 1000L} sn boyunca yanıt vermedi (takıldı / timeout).",
                )
            } catch (e: java.io.IOException) {
                if (attempt >= backoffMs.size) throw LlmException("$name bağlantı hatası (${backoffMs.size} yeniden denemeden sonra): ${e.message}")
                kotlinx.coroutines.delay(backoffMs[attempt++])
                continue
            }
            if (res.code in setOf(402, 429) && rotations < maxRotations && tryRotateKey(res.code, res.retryAfter)) {
                rotations++
                curReq = curReq.newBuilder().withHeaders().build()
                continue
            }
            if (!isTransient(res.code) || attempt >= backoffMs.size) return res
            kotlinx.coroutines.delay(retryAfterMs(res.retryAfter) ?: backoffMs[attempt])
            attempt++
        }
    }

    private fun Request.Builder.withHeaders(): Request.Builder = apply {
        header("Authorization", "Bearer $activeKey")
        if (azureEndpoint) {
            header("api-key", activeKey)
        }
        extraHeaders.forEach { (k, v) -> header(k, v) }
    }

    private fun isThinkingCapable(options: CallOptions): Boolean =
        reasoning || options.thinkingLevel != null || (options.reasoningMaxTokens ?: 0) > 0 ||
            ModelPresetRegistry.supportsThinking(model)

    internal fun effectiveMaxTokens(requested: Int?, options: CallOptions = CallOptions()): Int? {
        if (requested == null) return null
        return if (isThinkingCapable(options)) {
            maxOf(requested, THINKING_MIN_OUTPUT_TOKENS)
        } else {
            requested.coerceAtLeast(1)
        }
    }

    override suspend fun complete(system: String, history: List<ChatMessage>, tools: List<ToolSpec>, options: CallOptions): LlmResponse {
        val firstMax = effectiveMaxTokens(options.maxOutputTokens, options)
        val firstOpts = options.copy(maxOutputTokens = firstMax)
        val first = completeOnce(system, history, tools, firstOpts)
        if (!first.truncated) return first
        val ceiling = ModelPresetRegistry.resolve(model).maxOutputTokens.coerceAtLeast(TRUNCATED_RETRY_MIN_TOKENS)
        val retryMax = when {
            firstMax == null -> ceiling
            firstMax < ceiling -> maxOf(firstMax * 2, TRUNCATED_RETRY_MIN_TOKENS).coerceAtMost(ceiling)
            else -> return first
        }
        val second = completeOnce(system, history, tools, firstOpts.copy(maxOutputTokens = retryMax))
        val totalCost = listOfNotNull(first.costUsd, second.costUsd).takeIf { it.isNotEmpty() }?.sum()
        return second.copy(usage = first.usage + second.usage, costUsd = totalCost)
    }

    private suspend fun completeOnce(system: String, history: List<ChatMessage>, tools: List<ToolSpec>, options: CallOptions): LlmResponse {
        if (activeKey.isBlank()) throw LlmException("$name API anahtarı girilmemiş. Ayarlar'dan ekleyin.")
        val body = JSONObject()
            .put("model", model)
            .put("messages", buildMessages(system, history))
        val capKey = ModelPresetRegistry.maxOutputParamName(model)
        effectiveMaxTokens(options.maxOutputTokens, options)?.let { body.put(capKey, it) }
        if (!GeminiClient.isGemini4(model)) {
            options.temperature?.let { body.put("temperature", it) }
        }
        options.topP?.let { body.put("top_p", it) }
        if (openRouter) body.put("usage", JSONObject().put("include", true))
        if (json && options.jsonMode && tools.isEmpty()) body.put("response_format", JSONObject().put("type", "json_object"))
        if (reasoning) {
            val effort = OpenRouterCatalog.effortFor(options.thinkingLevel, options.minimalThinking)
            if (effort != null) {
                body.put("reasoning", JSONObject().put("effort", effort))
            } else {
                val reasoningBudget = options.reasoningMaxTokens
                if (reasoningBudget != null && reasoningBudget > 0) {
                    body.put("reasoning", JSONObject().put("max_tokens", reasoningBudget))
                }
            }
        }
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            tools.forEach {
                arr.put(JSONObject().put("type", "function").put("function",
                    JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.parameters)))
            }
            body.put("tools", arr)
            options.parallelToolCalls?.let { body.put("parallel_tool_calls", it) }
        }
        if (options.priceSort && openRouter) body.put("provider", JSONObject().put("sort", "price"))
        if (options.serviceTier == "flex" && !name.equals("DeepSeek", true) && !bedrockMantleEndpoint && !azureEndpoint) {
            body.put("service_tier", "flex")
        }
        val idleMs = options.stallTimeoutMs ?: 60_000L
        if (options.watchdog != null || options.onProgress != null) {
            observe(
                JSONObject(body.toString()),
                options.watchdog,
                options.onProgress,
                idleTimeoutMs = idleMs,
                freshSocket = options.freshSocket,
            )?.let { return it }
        }
        val req = Request.Builder()
            .url(endpointUrl("/chat/completions"))
            .withHeaders()
            .post(body.toString().toRequestBody(Http.JSON))
            .build()
        var res = send(req, idleMs, options.freshSocket)
        if (res.code == 400 && body.has("temperature") && errorMessage(res.body).contains("temperature", ignoreCase = true)) {
            // Reasoning models fix their own temperature.
            body.remove("temperature")
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && options.maxOutputTokens != null && body.has(capKey) && errorMessage(res.body).contains(capKey, ignoreCase = true)) {
            // The model's own output limit is lower than the configured one: let the API use its maximum.
            body.remove(capKey)
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && body.has("reasoning") && errorMessage(res.body).contains("reasoning", ignoreCase = true)) {
            // Listed as supporting reasoning but this provider rejects it: answer without it.
            body.remove("reasoning")
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && body.has("response_format") && errorMessage(res.body).contains("response_format", ignoreCase = true)) {
            body.remove("response_format")
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && body.has("top_p") && errorMessage(res.body).contains("top_p", ignoreCase = true)) {
            body.remove("top_p")
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && body.has("parallel_tool_calls") && errorMessage(res.body).contains("parallel_tool_calls", ignoreCase = true)) {
            body.remove("parallel_tool_calls")
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code == 400 && com.suarez.coder.cost.FinOpsArbitrageEngine.stripUnsupported(body, errorMessage(res.body))) {
            res = send(req.newBuilder().post(body.toString().toRequestBody(Http.JSON)).build(), idleMs, options.freshSocket)
        }
        if (res.code !in 200..299) {
            val retried = if (isTransient(res.code)) " (${backoffMs.size} yeniden denemeden sonra; geçici sağlayıcı hatası)" else ""
            throw LlmException("$name hatası (${res.code})$retried: ${errorMessage(res.body)}", res.code, res.retryAfter)
        }
        val json = JSONObject(res.body)
        val u = json.optJSONObject("usage")
        val cost = Usage.parseCostUsd(u)
        // prompt_tokens includes cache hits; completion_tokens already includes reasoning tokens.
        val usage = if (u == null) Usage() else Usage(
            input = u.optLong("prompt_tokens"),
            output = u.optLong("completion_tokens"),
            cached = u.optLong("prompt_cache_hit_tokens", u.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens") ?: 0L),
            actualUsd = cost,
        )
        val finish = json.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason") ?: ""
        return LlmResponse(parse(json), usage, truncated = finish == "length", costUsd = cost)
    }

    /**
     * SSE when the endpoint streams. A JSON body (tests, or a provider that ignored stream=true) is parsed
     * as a normal completion and still passed through the watchdog. Returns null when streaming itself is rejected,
     * so the caller retries the standard request.
     */
    private fun rejectedOptionalField(
        body: JSONObject,
        code: Int?,
        message: String,
        exclude: String? = null,
    ): String? {
        if (code != 400 && code != 422) return null
        return OPTIONAL_REQUEST_FIELDS.firstOrNull { field ->
            field != exclude && body.has(field) && message.contains(field, ignoreCase = true)
        }
    }

    private class StreamTransientRetry(
        val waitMs: Long,
        val code: Int,
        val msg: String,
        val rotated: Boolean = false,
        val retryAfter: String? = null,
        val stripStreamOptions: Boolean = false,
    ) : Exception(msg)

    private suspend fun observe(
        body: JSONObject,
        dog: MidStreamWatchdog?,
        onProgress: ((StreamProgress) -> Unit)?,
        idleTimeoutMs: Long = 60_000L,
        freshSocket: Boolean = false,
    ): LlmResponse? {
        body.put("stream", true)
        body.put("stream_options", JSONObject().put("include_usage", true))
        var attempt = 0
        var rotations = 0
        val maxRotations = keyPoolRaw?.let { CredentialPoolManager.parseKeys(it).size }?.coerceAtLeast(1) ?: 1
        while (true) {
            val req = Request.Builder().url(endpointUrl("/chat/completions")).withHeaders()
                .header("Accept", "text/event-stream")
                .apply { if (freshSocket) header("Connection", "close") }
                .post(body.toString().toRequestBody(Http.JSON)).build()
            try {
                return observeOnce(req, dog, onProgress, attempt, rotations < maxRotations, idleTimeoutMs, freshSocket, body.has("stream_options"))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: LlmException) {
                // A provider that rejects an optional field by name (Azure AI: "Unrecognized request argument supplied:
                // reasoning") is retried without it, as the non-streaming path already did. Each field once at most.
                val rejected = rejectedOptionalField(body, e.httpCode, e.message.orEmpty()) ?: throw e
                body.remove(rejected)
                continue
            } catch (e: StreamTransientRetry) {
                if (e.stripStreamOptions) {
                    // "unrecognized" alone is not proof that stream_options is the culprit: strip the field the
                    // message actually names, and stream_options only when no other optional field is named.
                    body.remove(rejectedOptionalField(body, e.code, e.msg, exclude = "stream_options") ?: "stream_options")
                    continue
                }
                if (e.rotated) {
                    rotations++
                    continue
                }
                if (attempt >= backoffMs.size) {
                    throw LlmException("$name hatası (${e.code}) (${backoffMs.size} yeniden denemeden sonra; geçici sağlayıcı hatası): ${e.msg}", e.code, e.retryAfter)
                }
                kotlinx.coroutines.delay(e.waitMs)
                attempt++
            }
        }
    }

    private suspend fun observeOnce(
        req: Request,
        dog: MidStreamWatchdog?,
        onProgress: ((StreamProgress) -> Unit)?,
        attempt: Int,
        canRotateKey: Boolean,
        idleTimeoutMs: Long = 60_000L,
        freshSocket: Boolean = false,
        hasStreamOptions: Boolean = false,
    ): LlmResponse? {
        val streamClient = Http.streamClient(idleTimeoutMs, freshSocket, base = http)
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            suspendCancellableCoroutine { cont ->
                val call = streamClient.newCall(req)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        val mapped = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                            com.suarez.coder.agent.StreamIdleTimeoutException(
                                "openai:$model",
                                idleTimeoutMs,
                                "$name sağlayıcısındaki akış ${idleTimeoutMs / 1000L} sn boyunca yeni token üretmedi (takıldı / timeout).",
                            )
                        } else e
                        if (cont.isActive) cont.resumeWithException(mapped)
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        response.use { r ->
                            try {
                                if (!r.isSuccessful) {
                                    val text = r.body?.string().orEmpty()
                                    val errMsg = errorMessage(text)
                                    val retryAfter = r.header("Retry-After")
                                    if (hasStreamOptions && (r.code == 400 || r.code == 422) &&
                                        (errMsg.contains("stream_options", ignoreCase = true) ||
                                            errMsg.contains("unknown", ignoreCase = true) ||
                                            errMsg.contains("unrecognized", ignoreCase = true))
                                    ) {
                                        if (cont.isActive) cont.resumeWithException(StreamTransientRetry(0L, r.code, errMsg, stripStreamOptions = true))
                                    } else if (r.code == 400 && errMsg.contains("stream", ignoreCase = true)) {
                                        if (cont.isActive) cont.resume(null)
                                    } else if (canRotateKey && r.code in setOf(402, 429) && tryRotateKey(r.code, retryAfter)) {
                                        if (cont.isActive) cont.resumeWithException(StreamTransientRetry(0L, r.code, errMsg, rotated = true, retryAfter = retryAfter))
                                    } else if (isTransient(r.code) && attempt < backoffMs.size) {
                                        val wait = retryAfterMs(retryAfter) ?: backoffMs[attempt]
                                        if (cont.isActive) cont.resumeWithException(StreamTransientRetry(wait, r.code, errMsg, retryAfter = retryAfter))
                                    } else if (cont.isActive) {
                                        val retried = if (isTransient(r.code)) " (${backoffMs.size} yeniden denemeden sonra; geçici sağlayıcı hatası)" else ""
                                        cont.resumeWithException(LlmException("$name hatası (${r.code})$retried: $errMsg", r.code, retryAfter))
                                    }
                                    return
                                }
                                val src = r.body?.source()
                                if (src == null || !src.request(1)) {
                                    if (cont.isActive) cont.resume(LlmResponse(ChatMessage.Assistant("(Model boş yanıt döndü)", model = model), Usage()))
                                    return
                                }
                                val prefix = src.peek().readByte()
                                if (prefix == '{'.code.toByte() || prefix == '['.code.toByte()) {
                                    val raw = if (dog != null) {
                                        val watched = JsonBodyWatch.read(src, dog, cancel = { call.cancel() })
                                        if (watched.cut != null) {
                                            throw WatchdogCut(
                                                watched.cut.reason!!,
                                                watched.cut.consumedChars,
                                                dog.captured().ifBlank { watched.text },
                                            )
                                        }
                                        watched.raw
                                    } else {
                                        src.readUtf8()
                                    }
                                    val json = JSONObject(raw)
                                    val message = parse(json)
                                    if (cont.isActive) cont.resume(responseOf(json, message))
                                    return
                                }
                                val acc = StringBuilder()
                                val reasoningAcc = StringBuilder()
                                val calls = java.util.TreeMap<Int, ToolPiece>()
                                var usage = Usage()
                                var costUsd: Double? = null
                                var finishReason = ""
                                var cut: MidStreamWatchdog.Verdict? = null
                                var lastProgressAt = 0L
                                var lastToolCount = 0
                                while (true) {
                                    val line = src.readUtf8Line() ?: break
                                    if (!line.startsWith("data:")) continue
                                    val data = line.removePrefix("data:").trim()
                                    if (data.isEmpty() || data == "[DONE]") continue
                                    val json = JSONObject(data)
                                    json.optJSONObject("usage")?.let { u ->
                                        usage = usageOf(json)
                                        Usage.parseCostUsd(u)?.let { costUsd = it }
                                    }
                                    val choice0 = json.optJSONArray("choices")?.optJSONObject(0) ?: continue
                                    if (!choice0.isNull("finish_reason")) {
                                        choice0.optString("finish_reason").takeIf { it.isNotBlank() }?.let { finishReason = it }
                                    }
                                    val delta = choice0.optJSONObject("delta") ?: continue
                                    val piece = if (delta.isNull("content")) "" else delta.optString("content")
                                    val rPiece = listOf("reasoning_content", "reasoning")
                                        .firstNotNullOfOrNull { k -> if (delta.isNull(k)) null else delta.optString(k).ifBlank { null } }
                                    if (!rPiece.isNullOrEmpty()) reasoningAcc.append(rPiece)
                                    delta.optJSONArray("tool_calls")?.let { arr ->
                                        for (i in 0 until arr.length()) {
                                            val c = arr.optJSONObject(i) ?: continue
                                            val idx = c.optInt("index", i)
                                            val slot = calls.getOrPut(idx) { ToolPiece() }
                                            c.optString("id").takeIf { it.isNotBlank() }?.let { slot.id = it }
                                            c.optJSONObject("function")?.let { fn ->
                                                fn.optString("name").takeIf { it.isNotBlank() }?.let { slot.name = it }
                                                slot.args.append(fn.optString("arguments"))
                                            }
                                        }
                                    }
                                    if (piece.isNotEmpty()) acc.append(piece)
                                    if (dog != null) {
                                        val verdict = dog.observe(piece, calls.isNotEmpty())
                                        if (verdict.cut) {
                                            cut = verdict
                                            call.cancel()
                                            break
                                        }
                                    }
                                    if (onProgress != null && (piece.isNotEmpty() || !rPiece.isNullOrEmpty() || calls.size != lastToolCount)) {
                                        val now = System.currentTimeMillis()
                                        if (now - lastProgressAt >= 200L || calls.size != lastToolCount) {
                                            lastProgressAt = now
                                            lastToolCount = calls.size
                                            onProgress.invoke(
                                                StreamProgress(
                                                    thoughtChars = reasoningAcc.length,
                                                    textChars = acc.length,
                                                    toolCalls = calls.size,
                                                    lastThought = reasoningAcc.takeLast(120).toString(),
                                                    previewText = acc.takeLast(4_000).toString(),
                                                ),
                                            )
                                        }
                                    }
                                }
                                if (cut != null && dog != null) {
                                    throw WatchdogCut(cut.reason!!, cut.consumedChars, dog.captured().ifBlank { acc.toString() }, usage)
                                }
                                val tools = calls.values.filter { it.name.isNotBlank() }.map { slot ->
                                    val raw = slot.args.toString().ifBlank { "{}" }
                                    val args = runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("_raw", raw) }
                                    ToolCall(slot.id.ifBlank { "call_" + UUID.randomUUID().toString().take(8) }, slot.name, args)
                                }
                                val text = acc.toString()
                                val reasoningText = reasoningAcc.toString().ifBlank { null }
                                val message = ChatMessage.Assistant(
                                    text = if (text.isEmpty() && tools.isEmpty()) "(Model boş yanıt döndü)" else text,
                                    toolCalls = tools,
                                    reasoning = reasoningText,
                                    model = model,
                                )
                                if (cont.isActive) cont.resume(LlmResponse(message, usage, truncated = finishReason == "length", costUsd = costUsd))
                            } catch (e: WatchdogCut) {
                                if (cont.isActive) cont.resumeWithException(e)
                            } catch (e: java.io.IOException) {
                                val mapped = if (e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException) {
                                    com.suarez.coder.agent.StreamIdleTimeoutException(
                                        "openai:$model",
                                        idleTimeoutMs,
                                        "$name sağlayıcısındaki akış ${idleTimeoutMs / 1000L} sn boyunca yeni token üretmedi (takıldı / timeout).",
                                    )
                                } else e
                                if (cont.isActive) cont.resumeWithException(mapped)
                            } catch (e: org.json.JSONException) {
                                if (cont.isActive) cont.resumeWithException(LlmException("$name akışı okunamadı: ${e.message}"))
                            }
                        }
                    }
                })
            }
        }
    }

    private fun usageOf(json: JSONObject): Usage {
        val u = json.optJSONObject("usage") ?: return Usage()
        return Usage(
            input = u.optLong("prompt_tokens"),
            output = u.optLong("completion_tokens"),
            cached = u.optLong("prompt_cache_hit_tokens", u.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens") ?: 0L),
            actualUsd = Usage.parseCostUsd(u),
        )
    }

    private fun responseOf(json: JSONObject, message: ChatMessage.Assistant): LlmResponse {
        val usage = usageOf(json)
        val finish = json.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason") ?: ""
        return LlmResponse(message, usage, truncated = finish == "length", costUsd = usage.actualUsd)
    }

    private fun errorMessage(body: String): String =
        runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(body.take(500))

    private fun cachedText(text: String) = JSONArray().put(
        JSONObject().put("type", "text").put("text", text).put("cache_control", JSONObject().put("type", "ephemeral")))

    private fun userContent(m: ChatMessage.User, breakpoint: Boolean): Any {
        if (m.images.isNotEmpty() && vision) {
            val parts = JSONArray()
            val text = JSONObject().put("type", "text").put("text", m.text.ifBlank { "(ekran görüntüsü)" })
            if (breakpoint) text.put("cache_control", JSONObject().put("type", "ephemeral"))
            parts.put(text)
            m.images.forEach { path ->
                val f = java.io.File(path)
                if (!f.isFile) return@forEach
                val mime = if (path.endsWith(".png", true)) "image/png" else "image/jpeg"
                val data = java.util.Base64.getEncoder().encodeToString(f.readBytes())
                parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$mime;base64,$data")))
            }
            return parts
        }
        val text = if (m.images.isEmpty()) m.text
            else m.text + "\n[Not: kullanıcı ${m.images.size} ekran görüntüsü ekledi; bu model görselleri göremiyor.]"
        return if (breakpoint) cachedText(text) else text
    }

    /** Visible for tests. */
    internal fun messagesForTest(system: String, history: List<ChatMessage>) = buildMessages(system, history)

    private fun buildMessages(system: String, history: List<ChatMessage>): JSONArray {
        val out = JSONArray()
        out.put(JSONObject().put("role", "system").put("content", if (cacheControl) cachedText(system) else system))
        val lastUser = history.indexOfLast { it is ChatMessage.User }
        val firstUser = history.indexOfFirst { it is ChatMessage.User }
        history.forEachIndexed { index, m ->
            when (m) {
                // Breakpoints (max 4): system, the stable context (first user turn) and the latest user turn.
                is ChatMessage.User -> out.put(JSONObject().put("role", "user")
                    .put("content", userContent(m, cacheControl && (index == firstUser || index == lastUser))))
                is ChatMessage.Assistant -> {
                    val o = JSONObject().put("role", "assistant").put("content", m.text)
                    // Thinking models need their reasoning back while the current tool-calling turn is in progress.
                    if (index > lastUser && m.reasoning != null && m.toolCalls.isNotEmpty()) o.put("reasoning_content", m.reasoning)
                    if (m.toolCalls.isNotEmpty()) {
                        val calls = JSONArray()
                        m.toolCalls.forEach { c ->
                            calls.put(JSONObject().put("id", c.id).put("type", "function")
                                .put("function", JSONObject().put("name", c.name).put("arguments", c.args.toString())))
                        }
                        o.put("tool_calls", calls)
                    }
                    out.put(o)
                }
                is ChatMessage.ToolResult -> out.put(
                    JSONObject().put("role", "tool").put("tool_call_id", m.callId)
                        .put("content", if (m.isError) "ERROR: ${m.content}" else m.content)
                )
                is ChatMessage.ContextBlock -> appendUserText(out, m.text, cacheControl && index == lastUser)
                is ChatMessage.Summary -> appendUserText(out, "[Özet]\n${m.text}", breakpoint = false)
                else -> Unit
            }
        }
        return out
    }

    private fun appendUserText(out: JSONArray, text: String, breakpoint: Boolean) {
        val last = if (out.length() > 0) out.optJSONObject(out.length() - 1) else null
        if (last != null && last.optString("role") == "user") {
            when (val content = last.opt("content")) {
                is String -> last.put("content", "$content\n\n$text")
                is JSONArray -> content.put(JSONObject().put("type", "text").put("text", text))
            }
            return
        }
        out.put(JSONObject().put("role", "user").put("content", if (breakpoint) cachedText(text) else text))
    }

    private fun parse(json: JSONObject): ChatMessage.Assistant {
        val choices = json.optJSONArray("choices")
        if (choices == null || choices.length() == 0) throw LlmException("$name boş yanıt döndü.")
        val msg = choices.getJSONObject(0).getJSONObject("message")
        val text = if (msg.isNull("content")) "" else msg.optString("content")
        val reasoning = listOf("reasoning_content", "reasoning")
            .firstNotNullOfOrNull { k -> if (msg.isNull(k)) null else msg.optString(k).ifBlank { null } }
        val calls = ArrayList<ToolCall>()
        msg.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                val fn = c.getJSONObject("function")
                val rawArgs = fn.optString("arguments").ifBlank { "{}" }
                val args = runCatching { JSONObject(rawArgs) }.getOrElse { JSONObject().put("_raw", rawArgs) }
                calls += ToolCall(c.optString("id").ifBlank { "call_" + UUID.randomUUID().toString().take(8) }, fn.getString("name"), args)
            }
        }
        return ChatMessage.Assistant(
            text = if (text.isEmpty() && calls.isEmpty()) "(Model boş yanıt döndü)" else text,
            toolCalls = calls,
            reasoning = reasoning,
            model = model,
        )
    }

    /** Raw body of GET /models (OpenRouter puts prices and capabilities in it). */
    suspend fun modelsBody(): String {
        if (activeKey.isBlank()) throw LlmException("Önce $name API anahtarını girin.")
        val req = Request.Builder().url(endpointUrl("/models")).withHeaders().get().build()
        val res = send(req)
        if (res.code !in 200..299) throw LlmException("$name hatası (${res.code}): ${errorMessage(res.body)}", res.code, res.retryAfter)
        return res.body
    }

    private class ToolPiece(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())

    override suspend fun listModels(): List<String> {
        val root = JSONObject(modelsBody())
        val arr = root.optJSONArray("data") ?: root.optJSONArray("models") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            when (val item = arr.opt(i)) {
                is JSONObject -> item.optString("id").ifBlank { item.optString("modelId") }.takeIf { it.isNotBlank() }
                is String -> item.takeIf { it.isNotBlank() }
                else -> null
            }
        }.distinct().sorted()
    }
}
