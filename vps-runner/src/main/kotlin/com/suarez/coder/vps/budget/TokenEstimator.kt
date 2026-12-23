package com.suarez.coder.vps.budget

import com.suarez.coder.vps.llm.PictureParts
import org.json.JSONArray
import org.json.JSONObject

/**
 * B13: the one input-token estimator. The rate scheduler and every pre-call budget check use it.
 *
 * Rules:
 * - When the previous call has a real `usage.input`, the estimate is that value plus `ceil(newChars / 3.5)`, where
 *   `newChars` covers only the messages added since that call. Tool schemas are already inside that real count.
 * - Without a previous call, the estimate is `ceil((messageChars + toolSchemaChars) / 3.5)`.
 * - Characters are counted on decoded text. A JSON escape such as `\n` or `\"` counts as the character it stands
 *   for, not as its escaped form. Message characters are the string values, which include `tool_calls` arguments.
 *   Tool-schema characters also count the keys and the non-string values, because the model reads them as text.
 */
object TokenEstimator {
    /** Characters per token used for text that has no real usage figure. Matches the rest of the runner. */
    const val CHARS_PER_TOKEN: Double = 3.5

    private const val INT_MAX: Long = Int.MAX_VALUE.toLong()
    private const val MAX_CHARS: Long = 1L shl 40

    /** A previous call's real input size and the message characters it covered. */
    data class Anchor(
        val inputTokens: Long,
        val sentChars: Long,
    )

    /** Decoded string-value characters of a message or any JSON value. Keys are not counted. */
    fun messageChars(value: Any?): Long =
        when (value) {
            null, JSONObject.NULL -> 0L
            is String -> if (PictureParts.isPicture(value)) PictureParts.ESTIMATED_CHARS else value.length.toLong()
            is JSONObject -> value.keys().asSequence().sumOf { messageChars(value.opt(it)) }
            is JSONArray -> (0 until value.length()).sumOf { messageChars(value.opt(it)) }
            else -> 0L
        }

    /** Characters of a message list, as sent in one call. */
    fun messagesChars(messages: List<JSONObject>): Long = messages.sumOf { messageChars(it) }

    /** Characters of a tool schema: keys, string values, and the literal text of numbers and booleans. */
    fun schemaChars(value: Any?): Long =
        when (value) {
            null, JSONObject.NULL -> 0L
            is String -> value.length.toLong()
            is JSONObject -> value.keys().asSequence().sumOf { it.length.toLong() + schemaChars(value.opt(it)) }
            is JSONArray -> (0 until value.length()).sumOf { schemaChars(value.opt(it)) }
            else -> value.toString().length.toLong()
        }

    /** `ceil(chars / 3.5)` in integer arithmetic (`ceil(2c / 7)`), so the result does not depend on the platform. */
    fun tokensFromChars(chars: Long): Long {
        val c = chars.coerceIn(0L, MAX_CHARS)
        return (c * 2L + 6L) / 7L
    }

    /**
     * The input-token estimate for one call. [anchor] is the previous call's real usage, or null when there is none.
     * The result is clamped to the `Int` range.
     */
    fun estimateInputTokens(
        messageChars: Long,
        toolSchemaChars: Long,
        anchor: Anchor?,
    ): Int {
        // Each part is clamped to the Int range first, and the sum is clamped too, as the pre-call guard always did.
        val msg = messageChars.coerceIn(0L, INT_MAX)
        val tools = toolSchemaChars.coerceIn(0L, INT_MAX)
        val total =
            if (anchor == null) {
                tokensFromChars((msg + tools).coerceAtMost(INT_MAX))
            } else {
                val newChars = (msg - anchor.sentChars.coerceAtLeast(0L)).coerceAtLeast(0L)
                anchor.inputTokens.coerceAtLeast(0L) + tokensFromChars(newChars)
            }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Full call estimate: input tokens plus [maxOutputTokens]. Used by the rate scheduler and the pre-call guard.
     */
    fun estimateCallTokens(
        messageChars: Long,
        toolSchemaChars: Long,
        anchor: Anchor?,
        maxOutputTokens: Int,
    ): Int {
        val input = estimateInputTokens(messageChars, toolSchemaChars, anchor).toLong()
        return (input + maxOutputTokens.coerceAtLeast(0).toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}

/**
 * Per-job record of the last call's real usage. The next pre-call estimate is anchored to it, so that real
 * `usage.input` is the base and only the new messages are estimated from characters.
 */
class PromptTokenAnchor {
    private var anchor: TokenEstimator.Anchor? = null
    private var cacheHit: Double = 0.0

    /** The anchor from the last call that reported usage, or null before any such call. */
    @Synchronized
    fun current(): TokenEstimator.Anchor? = anchor

    /**
     * The fraction of the last call's input that was a cache hit, from 0.0 to 1.0. It is 0.0 before any call, so
     * the first pre-call check gets no cache discount.
     */
    @Synchronized
    fun cacheHitRatio(): Double = cacheHit

    /**
     * Records a finished call. [inputTokens] is the provider's `usage.input`, [cachedTokens] its cached part, and
     * [sentChars] the message characters that were sent. A call with no usage figure keeps the previous anchor.
     */
    @Synchronized
    fun record(
        inputTokens: Long,
        cachedTokens: Long,
        sentChars: Long,
    ) {
        if (inputTokens <= 0L) return
        anchor = TokenEstimator.Anchor(inputTokens = inputTokens, sentChars = sentChars.coerceAtLeast(0L))
        val cached = cachedTokens.coerceIn(0L, inputTokens)
        cacheHit = cached.toDouble() / inputTokens.toDouble()
    }
}
