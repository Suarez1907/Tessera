package com.suarez.coder.vps.routing

import com.suarez.coder.llm.ModelPresetRegistry
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure helpers that shape the per-request sampling / output / reasoning parameters of the VPS chat-completions call.
 *
 * - B7: output cap keyed by the provider-specific name, plus temperature only where the model accepts it.
 * - B8: reasoning_effort mapped to the provider's valid set, and an invalid-value 400 is told apart from an unknown-param 400.
 */
object LlmRequestParams {
    const val WORKER_MAX_OUTPUT_TOKENS = 8_192
    const val REVIEW_MAX_OUTPUT_TOKENS = 4_096

    private const val TEMPERATURE_WORKER = 0.2
    private const val TEMPERATURE_PLANNER = 0.3

    /** Effort values from highest to lowest. */
    private val EFFORT_LADDER = listOf("xhigh", "high", "medium", "low")
    private val ABOVE_HIGH = setOf("xhigh", "max")

    /**
     * Models verified to accept `reasoning_effort=xhigh`. Empty on purpose: until a model is verified, xhigh is sent as high.
     * Entries are matched against the bare, lowercased model id.
     */
    private val XHIGH_ACCEPTING_PREFIXES: List<String> = emptyList()

    /** Models that reject the `temperature` field (reasoning families). Checked in addition to the preset flag. */
    private val TEMPERATURE_REJECTING_REGEX = Regex("""^(?:grok-4|o[134](?:[-.:]|$)|gpt-5)""")

    /**
     * Open-weight families whose makers publish the sampling a checkpoint was tuned for, near temperature 1. Their servers apply
     * it when a request leaves `temperature` out. At 0.2 these models repeat themselves: Qwen4-35B-A3B sent the same search 30 times.
     */
    private val VENDOR_SAMPLING_REGEX = Regex("""^(?:qwen|qwq|deepseek|kimi|moonshot|glm|minimax|gpt-oss|gemma|nemotron|minicpm|mimo|step-)""")

    /** 400 body markers that mean the VALUE of a parameter is invalid (the parameter itself is accepted). */
    private val INVALID_VALUE_MARKERS =
        listOf("unsupported value", "invalid value", "invalid_value", "not one of", "must be one of", "supported values are", "supported types are")

    private val PARAMS_TO_CHECK = listOf("reasoning_effort", "temperature")

    /** Roles that write code. A job with a single model gives it the role `default`. */
    private val WORKER_ROLES = setOf("worker", "implementer", "agent", "default")

    private fun bareModel(model: String): String =
        model.trim().lowercase(Locale.ROOT).substringAfterLast('/')

    fun maxOutputTokensForRole(role: String): Int =
        if (role.trim().lowercase(Locale.ROOT) in WORKER_ROLES) WORKER_MAX_OUTPUT_TOKENS else REVIEW_MAX_OUTPUT_TOKENS

    /**
     * Writes the output cap under the key the model accepts (`max_tokens` or `max_completion_tokens`).
     * The value is the role cap, never above the preset's own maximum.
     */
    fun putOutputCap(
        payload: JSONObject,
        model: String,
        role: String,
        requested: Int? = null,
    ) {
        payload.put(ModelPresetRegistry.maxOutputParamName(model), outputCapFor(model, role, requested))
    }

    /** The output cap for [model]: [requested], or the cap of [role] without it; never above the preset's own maximum. */
    fun outputCapFor(
        model: String,
        role: String,
        requested: Int? = null,
    ): Int = minOf(requested ?: maxOutputTokensForRole(role), ModelPresetRegistry.resolve(model).maxOutputTokens)

    /** True when the model is known to reject `temperature` (grok-4*, o1/o3/o4, gpt-5*) regardless of the preset. */
    fun rejectsTemperature(model: String): Boolean = TEMPERATURE_REJECTING_REGEX.containsMatchIn(bareModel(model))

    /** True when the model runs best with the sampling its server sets by itself. Bedrock ids carry the maker before a dot. */
    fun usesVendorSampling(model: String): Boolean =
        bareModel(model).let { bare -> VENDOR_SAMPLING_REGEX.containsMatchIn(bare) || VENDOR_SAMPLING_REGEX.containsMatchIn(bare.substringAfter('.')) }

    /**
     * Temperature for [role], or null when the model must not receive one or its server knows a better one.
     * Worker uses 0.2; planner/architect use 0.3; other roles keep 0.2.
     */
    fun temperatureFor(
        role: String,
        model: String,
    ): Double? {
        val preset = ModelPresetRegistry.resolve(model)
        if (!preset.supportsTemperature || rejectsTemperature(model) || usesVendorSampling(model)) return null
        return when (role.trim().lowercase(Locale.ROOT)) {
            "planner", "architect" -> TEMPERATURE_PLANNER
            else -> TEMPERATURE_WORKER
        }
    }

    fun acceptsXhigh(model: String): Boolean {
        val bare = bareModel(model)
        return XHIGH_ACCEPTING_PREFIXES.any { bare.startsWith(it) }
    }

    /** Maps an effort to the provider's valid set: `xhigh` becomes `high` unless the model is known to accept it. */
    fun mapEffort(
        model: String,
        effort: String,
    ): String {
        val normalized = effort.trim().lowercase(Locale.ROOT)
        return if (normalized in ABOVE_HIGH && !acceptsXhigh(model)) "high" else normalized
    }

    /** The effort a user picked for a role, or an empty text when they left it to the loop. */
    fun chosenEffort(raw: String): String = raw.trim().lowercase(Locale.ROOT).takeIf { it in EFFORT_LADDER || it in ABOVE_HIGH }.orEmpty()

    /**
     * True when an empty answer most likely spent its whole output budget on reasoning: the billed output reached
     * at least 90% of the cap sent for [model] and [role]. Retrying the same request then wastes the same budget again.
     */
    fun emptyAnswerUsedOutputCap(
        billedOutputTokens: Long,
        model: String,
        role: String,
    ): Boolean {
        val cap = outputCapFor(model, role)
        return cap > 0 && billedOutputTokens >= (cap * 9L) / 10L
    }

    /** The next lower effort, or null when [effort] is already the lowest or is not on the ladder. */
    fun lowerEffort(effort: String): String? {
        val idx = EFFORT_LADDER.indexOf(effort.trim().lowercase(Locale.ROOT))
        return if (idx < 0 || idx == EFFORT_LADDER.lastIndex) null else EFFORT_LADDER[idx + 1]
    }

    /**
     * Classification of an HTTP 400 body.
     * - [unknownParams]: the provider says the PARAMETER is unsupported or unknown. Safe to cache per (endpoint, model).
     * - [invalidValueParams]: the parameter is known but its VALUE was rejected. Never cached.
     */
    data class Diagnosis(
        val unknownParams: List<String>,
        val invalidValueParams: List<String>,
    )

    fun diagnose400(body: String): Diagnosis {
        val lower = body.lowercase(Locale.ROOT)
        val unknown = ArrayList<String>(2)
        val invalid = ArrayList<String>(2)
        val valueRejected = INVALID_VALUE_MARKERS.any { lower.contains(it) }
        for (param in PARAMS_TO_CHECK) {
            // "Unexpected reasoning effort high. Supported types are xhigh (default), medium, and low."
            if (!lower.contains(param) && !(valueRejected && lower.contains(param.replace('_', ' ')))) continue
            if (valueRejected) invalid += param else unknown += param
        }
        return Diagnosis(unknownParams = unknown, invalidValueParams = invalid)
    }
}

/**
 * B5: caps consecutive turns on a model without prompt cache, per job scope.
 * After [maxConsecutive] uncached turns in a row, the next call waits for the primary's cooldown (at most [maxWaitMs])
 * instead of taking another uncached turn. Any cached turn resets the streak.
 */
class UncachedTurnCap(
    private val maxConsecutive: Int = MAX_CONSECUTIVE_UNCACHED_TURNS,
    private val maxWaitMs: Long = MAX_UNCACHED_WAIT_MS,
) {
    private val streaks = ConcurrentHashMap<String, Int>()

    fun isBlocked(scope: String): Boolean = (streaks[scope] ?: 0) >= maxConsecutive

    /** Records the binding actually used for a call. [cached] is `hasPromptCache` of that binding. */
    fun record(
        scope: String,
        cached: Boolean,
    ) {
        if (cached) {
            streaks.remove(scope)
        } else {
            streaks.merge(scope, 1) { a, b -> a + b }
        }
    }

    fun streak(scope: String): Int = streaks[scope] ?: 0

    /** Wait before the primary is retried: its remaining cooldown, capped at [maxWaitMs]. */
    fun waitMs(primaryCooldownMs: Long): Long = primaryCooldownMs.coerceIn(0L, maxWaitMs)

    companion object {
        const val MAX_CONSECUTIVE_UNCACHED_TURNS = 2
        const val MAX_UNCACHED_WAIT_MS = 60_000L
    }
}
