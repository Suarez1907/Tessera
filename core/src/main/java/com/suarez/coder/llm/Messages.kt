package com.suarez.coder.llm

import com.suarez.coder.data.Provider
import org.json.JSONArray
import org.json.JSONObject

data class ToolCall(
    val id: String,
    val name: String,
    val args: JSONObject,
    /** Gemini "thoughtSignature" that must be sent back unchanged. */
    val signature: String? = null,
)

/** Token usage of one API call. [input] includes [cached] and [cacheWrite]; [output] excludes [thoughts]. */
data class Usage(
    val input: Long = 0,
    val output: Long = 0,
    val cached: Long = 0,
    val thoughts: Long = 0,
    /** Provider-reported USD cost (`usage.cost` / `usage.total_cost`), when positive and finite. */
    val actualUsd: Double? = null,
    /** Input tokens the provider stored in its prompt cache for later calls. Some charge more for them. */
    val cacheWrite: Long = 0,
) {
    operator fun plus(o: Usage): Usage {
        val leftUsd = actualUsd?.takeIf { it.isFinite() && it > 0.0 }
        val rightUsd = o.actualUsd?.takeIf { it.isFinite() && it > 0.0 }
        val combinedUsd =
            when {
                leftUsd != null && rightUsd != null -> leftUsd + rightUsd
                leftUsd != null -> leftUsd
                rightUsd != null -> rightUsd
                else -> null
            }
        return Usage(
            input = input + o.input,
            output = output + o.output,
            cached = cached + o.cached,
            thoughts = thoughts + o.thoughts,
            actualUsd = combinedUsd,
            cacheWrite = cacheWrite + o.cacheWrite,
        )
    }

    companion object {
        private val COST_KEYS = listOf("cost", "total_cost")

        /** Parses a positive, finite provider-reported USD cost from `cost` or `total_cost`. */
        fun parseCostUsd(u: JSONObject?): Double? {
            if (u == null) return null
            for (key in COST_KEYS) {
                if (u.has(key) && !u.isNull(key)) {
                    val v = u.optDouble(key, -1.0)
                    if (v.isFinite() && v > 0.0) return v
                }
            }
            return null
        }
    }
}

sealed class ChatMessage {
    /** [images]: paths of prepared JPEG files (resized on the device); sent as inline image parts to vision models.
     *  [isHarnessInternal]: the app (not the user) added this message, e.g. an automatic authority upgrade. */
    data class User(
        val text: String,
        val images: List<String> = emptyList(),
        val isHarnessInternal: Boolean = false,
    ) : ChatMessage()

    data class Assistant(
        val text: String,
        val toolCalls: List<ToolCall> = emptyList(),
        val reasoning: String? = null,
        val textSignature: String? = null,
        val model: String = "",
        /** VPS teslim raporu (yalnızca UI'da gösterilir; modele gönderilmez). */
        val deliveryReport: Any? = null,
        /** What the job behind this answer delivered. Saved with the chat, never sent to the model. */
        val delivery: Delivery? = null,
        /** What Claude wrote, block by block, as JSON. It goes back to Claude like that; every other model gets [text] and [toolCalls]. */
        val claudeBlocks: String? = null,
    ) : ChatMessage()

    data class ToolResult(
        val callId: String,
        val name: String,
        val content: String,
        val isError: Boolean = false,
    ) : ChatMessage()

    /** Shown in the chat only; never sent to the model. [detail] is expandable. */
    data class Notice(
        val text: String,
        val detail: String? = null,
        val isError: Boolean = false,
        /** Machine-readable outcome ([NoticeCode]); logic reads this, never the translatable [text]. */
        val code: String? = null,
        /** Set for a step of a job on the VPS; [detail] then holds its diff or the start of its output. */
        val step: WorkStep? = null,
    ) : ChatMessage()

    /** Cost bookkeeping for one API call (or cache storage); never sent to the model. */
    data class UsageRecord(
        val model: String,
        val role: String,
        val usage: Usage,
        val extraCostUsd: Double = 0.0,
        val label: String = "",
        /** Price multiplier for the token cost, e.g. 0.5 for the Flex tier. */
        val discount: Double = 1.0,
        /** Creation time; also identifies the record in the persistent cost ledger. */
        val at: Long = System.currentTimeMillis(),
        /** Cost reported by the API itself (OpenRouter usage.cost); replaces the price-table estimate. */
        val actualUsd: Double? = null,
        /** How long the work took, on a record that stands for a whole job. */
        val elapsedMs: Long = 0,
    ) : ChatMessage()

    /** Everything model-visible before this marker is sent compacted; everything after it in full (append-only). */
    object CompactMark : ChatMessage()

    /** Extra context for one request (e.g. files picked by Decision 1); sent as part of the preceding user message. */
    data class ContextBlock(
        val text: String,
        val label: String,
    ) : ChatMessage()

    /** Smart-routing decision shown as an info bar; never sent to the model. */
    data class RouteInfo(
        val text: String,
        val detail: String?,
        val route: String,
        val canOverride: Boolean,
        val omniCapability: String? = null,
        val omniConfidence: Double? = null,
        val omniBotId: String? = null,
        val omniReason: String? = null,
        val omniReadOnly: Boolean = false,
        val omniOverrideTag: String? = null,
        val omniFallback: String? = null,
    ) : ChatMessage()

    /** Summary of every model-visible message before it. */
    data class Summary(
        val text: String,
    ) : ChatMessage()
}

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JSONObject,
)

data class CallOptions(
    val thinkingLevel: String? = null,
    /** Hard cap on generated tokens (thinking included on Gemini). */
    val maxOutputTokens: Int? = null,
    /** Ask for the lowest thinking the model supports (classification calls). */
    val minimalThinking: Boolean = false,
    /** Gemini service tier, e.g. "flex" (50% cheaper, slower, best-effort capacity). */
    val serviceTier: String? = null,
    /** Timeout for one request/continuation hop; null = client default. */
    val hopTimeoutMs: Long? = null,
    /** Fail when no data arrives for this long while streaming (the request is stuck rather than slow). */
    val stallTimeoutMs: Long? = 60_000L,
    /** Force a clean/fresh TCP socket on level-1 idle breaker retry. */
    val freshSocket: Boolean = false,
    /** Live progress of a streamed answer (throttled). */
    val onProgress: ((StreamProgress) -> Unit)? = null,
    /** Called when a long answer continues in another hop (Gemini long decode), with the hop number. */
    val onHop: ((Int) -> Unit)? = null,
    /** Ask for a JSON object answer (OpenRouter response_format) where the model supports it. */
    val jsonMode: Boolean = false,
    /** Gemini cachedContents/... name; when set, system prompt and tools come from the cache. */
    val cachedContent: String? = null,
    /** Sampling temperature (several candidates of the same edit differ); null = the model's default. */
    val temperature: Double? = null,
    /** Live cut. Null keeps the existing non-streaming request. */
    val watchdog: MidStreamWatchdog? = null,
    /** OpenRouter: ask the router to prefer the cheaper provider. Ignored when false. */
    val priceSort: Boolean = false,
    /** Nucleus sampling top_p; null = omit (let provider use default). */
    val topP: Double? = null,
    /** Explicit reasoning/thinking token budget for models that accept max_tokens instead of effort. */
    val reasoningMaxTokens: Int? = null,
    /** Whether to allow parallel tool calls on OpenAI-compatible endpoints; null = omit. */
    val parallelToolCalls: Boolean? = null,
    /** Anthropic prompt cache TTL ("5m" or "1h"); null defaults to "5m" ephemeral. */
    val cacheTtl: String? = null,
)

data class LlmResponse(
    val message: ChatMessage.Assistant,
    val usage: Usage,
    val truncated: Boolean = false,
    /** Tier that actually served the request, as reported by the API. */
    val serviceTier: String? = null,
    /** Real USD cost reported by the API (OpenRouter), when available. */
    val costUsd: Double? = null,
)

interface LlmClient {
    val model: String

    /**
     * Identity used to remember permanent failures (missing model, exhausted quota). Must include the provider
     * endpoint, so the same model ID on another provider stays selectable. Defaults to [model] for simple clients.
     */
    val exhaustionKey: String get() = model

    suspend fun complete(
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
        options: CallOptions = CallOptions(),
    ): LlmResponse

    /** Exact input token count when the provider offers it, otherwise null. */
    suspend fun countTokens(
        system: String,
        history: List<ChatMessage>,
        tools: List<ToolSpec>,
    ): Long? = null

    suspend fun listModels(): List<String>
}

open class LlmException(
    message: String,
    val httpCode: Int? = null,
    val retryAfter: String? = null,
) : Exception(message)

/** A cached-content reference was rejected (expired, deleted, wrong model). */
class CacheRejectedException(
    message: String,
) : Exception(message)

/** "provider/model", e.g. gemini/gemini-2.5-pro. */
data class ModelRef(
    val provider: Provider,
    val model: String,
) {
    val key: String get() = "${provider.name.lowercase()}/$model"
    val label: String get() = "${provider.label} · $model"

    companion object {
        fun parse(s: String): ModelRef? {
            val p = s.substringBefore('/', "").uppercase()
            val m = s.substringAfter('/', "").trim()
            val provider = Provider.entries.firstOrNull { it.name == p } ?: return null
            return if (m.isBlank()) null else ModelRef(provider, m)
        }
    }
}

object MessageJson {
    private fun usageJson(u: Usage) =
        JSONObject()
            .put("i", u.input)
            .put("o", u.output)
            .put("c", u.cached)
            .put("th", u.thoughts)
            .also { j -> u.actualUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { j.put("usd", it) } }

    private fun usageFrom(o: JSONObject?) =
        if (o == null) {
            Usage()
        } else {
            Usage(
                input = o.optLong("i"),
                output = o.optLong("o"),
                cached = o.optLong("c"),
                thoughts = o.optLong("th"),
                actualUsd =
                    if (o.has("usd") && !o.isNull("usd")) {
                        o.optDouble("usd", -1.0).takeIf { it.isFinite() && it > 0.0 }
                    } else {
                        null
                    },
            )
        }

    fun toJson(list: List<ChatMessage>): String = JSONArray().also { arr -> list.forEach { arr.put(encode(it)) } }.toString()

    /** One message as a JSON object (also one line of an append-only chat log). */
    fun encode(m: ChatMessage): JSONObject {
        val o = JSONObject()
        when (m) {
            is ChatMessage.User -> {
                o.put("t", "user").put("text", m.text)
                if (m.images.isNotEmpty()) o.put("imgs", JSONArray(m.images))
                if (m.isHarnessInternal) o.put("hi", true)
            }

            is ChatMessage.Notice -> {
                o.put("t", "notice").put("text", m.text).put("err", m.isError)
                m.detail?.let { o.put("detail", it) }
                m.code?.let { o.put("code", it) }
                m.step?.let { o.put("step", it.toJson()) }
            }

            is ChatMessage.Summary -> {
                o.put("t", "summary").put("text", m.text)
            }

            is ChatMessage.RouteInfo -> {
                o
                    .put("t", "route")
                    .put("text", m.text)
                    .put("route", m.route)
                    .put("ov", m.canOverride)
                m.detail?.let { o.put("detail", it) }
                m.omniCapability?.let { o.put("omniCap", it) }
                m.omniConfidence?.takeIf { it.isFinite() }?.let { o.put("omniConf", it) }
                m.omniBotId?.let { o.put("omniBot", it) }
                m.omniReason?.let { o.put("omniReason", it) }
                if (m.omniReadOnly) o.put("omniRo", true)
                m.omniOverrideTag?.let { o.put("omniTag", it) }
                m.omniFallback?.let { o.put("omniFb", it) }
            }

            is ChatMessage.UsageRecord -> {
                o
                    .put("t", "usage")
                    .put("model", m.model)
                    .put("role", m.role)
                    .put("u", usageJson(m.usage))
                    .put("extra", m.extraCostUsd)
                    .put("label", m.label)
                    .put("disc", m.discount)
                    .put("at", m.at)
                    .also { j -> m.actualUsd?.let { j.put("usd", it) } }
                    .also { j -> if (m.elapsedMs > 0) j.put("ms", m.elapsedMs) }
            }

            is ChatMessage.CompactMark -> {
                o.put("t", "mark")
            }

            is ChatMessage.ContextBlock -> {
                o.put("t", "ctx").put("text", m.text).put("label", m.label)
            }

            is ChatMessage.ToolResult -> {
                o
                    .put("t", "tool")
                    .put("id", m.callId)
                    .put("name", m.name)
                    .put("content", m.content)
                    .put("err", m.isError)
            }

            is ChatMessage.Assistant -> {
                o.put("t", "assistant").put("text", m.text).put("model", m.model)
                m.reasoning?.let { o.put("reasoning", it) }
                m.textSignature?.let { o.put("tsig", it) }
                m.delivery?.let { o.put("delivery", it.toJson()) }
                m.claudeBlocks?.let { o.put("blocks", it) }
                val calls = JSONArray()
                m.toolCalls.forEach { c ->
                    val co = JSONObject().put("id", c.id).put("name", c.name).put("args", c.args)
                    c.signature?.let { co.put("sig", it) }
                    calls.put(co)
                }
                o.put("calls", calls)
            }
        }
        return o
    }

    fun fromJson(s: String): List<ChatMessage> {
        val arr = JSONArray(s)
        return (0 until arr.length()).map { decode(arr.getJSONObject(it)) }
    }

    fun decode(o: JSONObject): ChatMessage =
        when (o.getString("t")) {
            "user" -> {
                ChatMessage.User(
                    o.getString("text"),
                    o.optJSONArray("imgs")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                    o.optBoolean("hi"),
                )
            }

            "notice" -> {
                ChatMessage.Notice(
                    o.getString("text"),
                    if (o.has("detail")) o.getString("detail") else null,
                    o.optBoolean("err"),
                    o.optString("code").ifBlank { null },
                    o.optJSONObject("step")?.let { WorkStep.from(it) },
                )
            }

            "summary" -> {
                ChatMessage.Summary(o.getString("text"))
            }

            "route" -> {
                ChatMessage.RouteInfo(
                    text = o.getString("text"),
                    detail = if (o.has("detail")) o.getString("detail") else null,
                    route = o.optString("route"),
                    canOverride = o.optBoolean("ov"),
                    omniCapability = o.optString("omniCap").ifBlank { null },
                    omniConfidence = if (o.has("omniConf") && !o.isNull("omniConf")) o.optDouble("omniConf") else null,
                    omniBotId = o.optString("omniBot").ifBlank { null },
                    omniReason = o.optString("omniReason").ifBlank { null },
                    omniReadOnly = o.optBoolean("omniRo", false),
                    omniOverrideTag = o.optString("omniTag").ifBlank { null },
                    omniFallback = o.optString("omniFb").ifBlank { null },
                )
            }

            "usage" -> {
                ChatMessage.UsageRecord(
                    o.optString("model"),
                    o.optString("role"),
                    usageFrom(o.optJSONObject("u")),
                    o.optDouble("extra", 0.0),
                    o.optString("label"),
                    o.optDouble("disc", 1.0),
                    o.optLong("at", 0L),
                    if (o.has("usd")) o.optDouble("usd") else null,
                    o.optLong("ms"),
                )
            }

            "mark" -> {
                ChatMessage.CompactMark
            }

            "ctx" -> {
                ChatMessage.ContextBlock(o.getString("text"), o.optString("label"))
            }

            "tool" -> {
                ChatMessage.ToolResult(o.getString("id"), o.getString("name"), o.getString("content"), o.optBoolean("err"))
            }

            else -> {
                val calls = o.optJSONArray("calls") ?: JSONArray()
                ChatMessage.Assistant(
                    text = o.optString("text"),
                    toolCalls =
                        (0 until calls.length()).map {
                            val c = calls.getJSONObject(it)
                            ToolCall(
                                c.getString("id"),
                                c.getString("name"),
                                c.optJSONObject("args") ?: JSONObject(),
                                if (c.has("sig")) c.getString("sig") else null,
                            )
                        },
                    reasoning = if (o.has("reasoning")) o.getString("reasoning") else null,
                    textSignature = if (o.has("tsig")) o.getString("tsig") else null,
                    model = o.optString("model"),
                    delivery = o.optJSONObject("delivery")?.let { Delivery.from(it) },
                    claudeBlocks = if (o.has("blocks")) o.getString("blocks") else null,
                )
            }
        }
}

/**
 * Stable outcome codes carried by [ChatMessage.Notice.code]. Older saved chats have no code; readers fall back to
 * [NoticeCode.infer], which keeps the legacy text matching in one place.
 */
object NoticeCode {
    const val STOPPED = "stopped"
    const val BUDGET_STOP = "budget_stop"
    const val TIMEOUT = "timeout"
    const val ERROR = "error"
    const val CI_FAILED = "ci_failed"
    const val STEP_LIMIT = "step_limit"
    const val WATCHDOG_L3 = "watchdog_l3"
    const val HARD_STOP = "hard_stop"
    const val FREE_ONLY_BLOCK = "free_only_block"

    /** A step of a job on the VPS, see [WorkStep]. */
    const val VPS_STEP = "vps_step"

    /** The user went back to this place in the chat, and the code goes back with it. */
    const val WENT_BACK = "went_back"

    /** The user went back to this place in the chat, but the code stays as it is. */
    const val WENT_BACK_TALK_ONLY = "went_back_talk_only"

    /** What stands above this place was copied from the chat whose id follows. */
    const val SPLIT_FROM = "split_from:"

    /** The code of [n], or for legacy notices without one, the code its text used to imply. */
    fun of(n: ChatMessage.Notice): String? = n.code ?: infer(n)

    fun infer(n: ChatMessage.Notice): String? {
        val t = n.text
        return when {
            t.contains("Watchdog Seviye 3", ignoreCase = true) -> WATCHDOG_L3
            t.contains("HARD_STOP", ignoreCase = true) -> HARD_STOP
            t.startsWith("Durduruldu") -> STOPPED
            t.startsWith("Bütçe eşiğinde") || (n.isError && t.contains("bütçe", ignoreCase = true)) -> BUDGET_STOP
            n.isError && t.contains("Zaman aşımı", ignoreCase = true) -> TIMEOUT
            n.isError && t.contains("FREE_ONLY", ignoreCase = true) -> FREE_ONLY_BLOCK
            t.contains("Adım sınırına", ignoreCase = true) -> STEP_LIMIT
            n.isError && (t.contains("CI", ignoreCase = true) || t.contains("derleme", ignoreCase = true)) -> CI_FAILED
            t.startsWith("Hata:") -> ERROR
            n.isError && t.contains("hata", ignoreCase = true) -> ERROR
            else -> null
        }
    }
}
