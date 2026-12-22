package com.suarez.coder.llm

import org.json.JSONObject
import java.util.Locale

/** Where a Claude model is served. The hosts differ in address, sign-in and the features they know. */
enum class ClaudeHost {
    ANTHROPIC,
    BEDROCK,

    /** Another server that speaks the Messages API, such as Microsoft Foundry or a gateway. */
    COMPATIBLE,
    ;

    companion object {
        private val NATIVE_PATH = Regex("""/(?:anthropic(?:/v1)?|v1/messages)$""")

        /** Null when [model] at [baseUrl] is not called through the Messages API. */
        fun of(
            baseUrl: String,
            model: String,
        ): ClaudeHost? {
            val base = baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
            return when {
                base.endsWith("/chat/completions") -> null
                "bedrock-runtime." in base -> BEDROCK.takeIf { "anthropic.claude" in model.lowercase(Locale.ROOT) }
                "//api.anthropic.com" in base -> ANTHROPIC
                NATIVE_PATH.containsMatchIn(base) -> COMPATIBLE
                else -> null
            }
        }
    }
}

/**
 * What a Claude model accepts, read from its id. Every host writes family and version alike: `claude-opus-5-6`,
 * `us.anthropic.claude-haiku-4-5-20251001-v1:0`. Claude refuses a request with a setting it does not know, so a model
 * whose id says nothing gets none.
 */
class ClaudeModel(
    val id: String,
) {
    private val parts = ID.find(id.lowercase(Locale.ROOT))?.groupValues
    private val family = parts?.get(1).orEmpty()
    private val version = parts?.let { it[2].toInt() * 10 + (it[3].toIntOrNull() ?: 0) } ?: 0

    /** It decides by itself when to think and for how long. */
    val thinksAdaptively: Boolean = since(opus = 46, sonnet = 46, haiku = 55)

    /** Its notes between tool calls come as thinking blocks, and those are empty unless the request asks for their text. */
    val sendsProgress: Boolean = since(opus = 55, sonnet = 55, mythos = 51)

    /** Anthropic's own API can pass a request this model refuses on to another one. */
    val hasFallback: Boolean = family != "mythos" && since(opus = 50, sonnet = 55)

    /** The efforts it knows, lowest first. */
    val efforts: List<String> =
        when {
            isRecent -> LADDER
            since(opus = 46, sonnet = 46) -> LADDER - "xhigh"
            since(opus = 45, sonnet = NEVER) -> LADDER.take(3)
            else -> emptyList()
        }

    /** [wanted], or the next lower effort this model knows. Null when it takes none. */
    fun effort(wanted: String): String? {
        val rank = LADDER.indexOf(wanted.trim().lowercase(Locale.ROOT)).coerceAtLeast(0)
        return efforts.lastOrNull { LADDER.indexOf(it) <= rank }
    }

    /** The id as Anthropic's API writes it, whatever a catalogue made of it (`anthropic/claude-opus-5.6`). */
    val firstPartyId: String get() = id.trim().removePrefix("anthropic/").replace('.', '-')

    /** The API version for requests to [host]. Bedrock knows the newest one from Claude 4.7 on. */
    fun apiVersion(host: ClaudeHost): String =
        when {
            host == ClaudeHost.ANTHROPIC || (host == ClaudeHost.BEDROCK && isRecent) -> NEWEST_API
            host == ClaudeHost.BEDROCK -> "bedrock-2023-05-31"
            else -> "2023-06-01"
        }

    /** True when [host] can send the arguments of a tool call while the model writes them, instead of all at once at the end. */
    fun streamsArguments(host: ClaudeHost): Boolean = host == ClaudeHost.ANTHROPIC || (host == ClaudeHost.BEDROCK && isRecent)

    /** The beta features that [configure] uses on [host]. */
    fun betas(host: ClaudeHost): List<String> =
        buildList {
            if (host == ClaudeHost.COMPATIBLE) return@buildList
            if (sendsProgress) add("thinking-display-updates-2026-08-18")
            if (thinksAdaptively) add("thinking-binding-controls-2026-08-01")
            if (hasFallback && host == ClaudeHost.ANTHROPIC) add("server-side-fallback-2026-07-01")
        }

    /**
     * Puts thinking, [effort] and the fallback into the request [body].
     *
     * A thinking block is valid only behind the messages it was written after. Where those have changed, the block is to be
     * dropped; by default the whole request is refused.
     */
    fun configure(
        body: JSONObject,
        effort: String,
        host: ClaudeHost,
    ) {
        val direct = host != ClaudeHost.COMPATIBLE
        if (thinksAdaptively) {
            val thinking = JSONObject().put("type", "adaptive").put("display", if (sendsProgress && direct) "updates" else "summarized")
            if (direct) thinking.put("block_binding", JSONObject().put("prefix_mismatch_behavior", "drop_block"))
            body.put("thinking", thinking)
        }
        effort(effort)?.let { body.put("output_config", JSONObject().put("effort", it)) }
        if (hasFallback && host == ClaudeHost.ANTHROPIC) body.put("fallbacks", "default")
    }

    private val isRecent: Boolean get() = since(opus = 47, sonnet = 50, haiku = 55)

    private fun since(
        opus: Int,
        sonnet: Int,
        haiku: Int = NEVER,
        mythos: Int = 50,
    ): Boolean =
        version >=
            when (family) {
                "opus" -> opus
                "sonnet" -> sonnet
                "haiku" -> haiku
                "mythos" -> mythos
                "fable" -> 50
                else -> NEVER
            }

    companion object {
        const val NEWEST_API = "2026-10-21"

        /** Good for most work by Anthropic's own advice. The effort of a conversation stays as it began: a change makes the cache useless. */
        const val DEFAULT_EFFORT = "medium"
        private const val NEVER = Int.MAX_VALUE
        private val LADDER = listOf("low", "medium", "high", "xhigh", "max")

        /** A date may follow the version, and is not a part of it. */
        private val ID = Regex("""claude-(opus|sonnet|haiku|fable|mythos)-(\d{1,2})(?!\d)(?:[-.](\d{1,2})(?!\d))?""")
    }
}
