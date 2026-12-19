package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.ceil

/** Result of model-aware pre-call routing. */
data class SelectionResult(
    val binding: VpsModelBinding,
    val routed: Boolean = false,
    val reason: String? = null,
    val message: String = "",
) {
    val selected: VpsModelBinding get() = binding
}

/**
 * Thread-safe, per-provider/model rolling TPM/RPM budget and cooldown tracker.
 * Unknown models deliberately receive very high limits so existing/test bindings keep their behavior.
 */
class ModelRateBudgetScheduler(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /**
     * P33a (`TESSERA_CACHE_AWARE_PIN`, default off): a sticky 429 pin only keeps the target's KV-cache warm when the
     * target has a prompt cache. When it is on, a pin to a target without one is dropped as soon as the primary is
     * available again, so the job goes back to the primary's warm cache instead of paying full price per turn.
     */
    private val cacheAwarePin: () -> Boolean = { false },
) {
    private data class UsageEvent(
        val atMs: Long,
        val tokens: Long,
    )

    private class ModelState {
        val usage = ArrayDeque<UsageEvent>()
        var tokens: Long = 0L
        var cooldownUntilMs: Long = 0L
    }

    private data class Limits(
        val tpm: Long,
        val rpm: Long,
    )

    private class FailoverPin(
        val target: VpsModelBinding,
        var untilMs: Long,
        var turnsLeft: Int,
    )

    private val lock = Any()
    private val states = HashMap<String, ModelState>()
    private val pins = HashMap<String, FailoverPin>()

    /**
     * Pins [primary] to [target] after a 429 failover so the next turns stay on the warm KV-cache of [target]
     * instead of retrying [primary] (which 429s again and flips back, dropping the cache on both sides).
     * The pin lasts at least [minTurns] pinned selections and at least [minMs] / the primary's cooldown,
     * whichever is longer. It is dropped as soon as [target] itself becomes unavailable.
     */
    fun pinFailover(
        primary: VpsModelBinding,
        target: VpsModelBinding,
        minTurns: Int = STICKY_MIN_TURNS,
        minMs: Long = STICKY_MIN_MS,
    ) {
        val primaryKey = key(primary.provider, primary.model)
        if (primaryKey == key(target.provider, target.model)) return
        synchronized(lock) {
            val now = clockMs()
            val cooldownEnd = states[primaryKey]?.cooldownUntilMs ?: 0L
            val until = maxOf(now.saturatingAdd(minMs), cooldownEnd)
            pins[primaryKey] = FailoverPin(target, until, minTurns.coerceAtLeast(0))
        }
    }

    /** True while [primary] is pinned to a failover target. */
    fun isPinned(primary: VpsModelBinding): Boolean =
        synchronized(lock) {
            val pin = pins[key(primary.provider, primary.model)] ?: return false
            pin.turnsLeft > 0 || clockMs() < pin.untilMs
        }

    fun estimateTokens(
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int = 2048,
    ): Int {
        val input = ceil((systemPrompt.length + userPrompt.length) / 3.5).toLong()
        return (input + maxOutputTokens.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun recordUsage(
        provider: String,
        model: String,
        inputTokens: Long,
        outputTokens: Long,
    ) {
        val total = inputTokens.coerceAtLeast(0L).saturatingAdd(outputTokens.coerceAtLeast(0L))
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            evict(state, now)
            state.usage.addLast(UsageEvent(now, total))
            state.tokens = state.tokens.saturatingAdd(total)
        }
    }

    fun recordFailure(
        provider: String,
        model: String,
        httpStatus: Int,
        retryAfterSec: Long? = null,
    ) {
        val cooldownSec =
            when (httpStatus) {
                408 -> retryAfterSec?.coerceIn(5L, 180L) ?: DEFAULT_TIMEOUT_COOLDOWN_SEC
                429 -> retryAfterSec?.coerceIn(5L, 180L) ?: 45L
                500, 502, 503, 504 -> 20L
                404 -> MODEL_UNAVAILABLE_COOLDOWN_SEC
                else -> return
            }
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.cooldownUntilMs = maxOf(state.cooldownUntilMs, now.saturatingAdd(cooldownSec * 1_000L))
        }
    }

    /**
     * Marks a model as unavailable (HTTP 404, `model_not_found`, or "Model not exist") for [cooldownSec].
     * Unlike a 429, a missing model does not recover within seconds, so the default cooldown is 15 minutes.
     */
    fun recordModelUnavailable(
        provider: String,
        model: String,
        cooldownSec: Long = MODEL_UNAVAILABLE_COOLDOWN_SEC,
    ) {
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.cooldownUntilMs = maxOf(state.cooldownUntilMs, now.saturatingAdd(cooldownSec.coerceAtLeast(1L) * 1_000L))
        }
    }

    /** Marks a model in short cooldown after a stream-idle stall or socket timeout so failover routes away from it. */
    fun recordTimeoutFailure(
        provider: String,
        model: String,
        cooldownSec: Long = DEFAULT_TIMEOUT_COOLDOWN_SEC,
    ) {
        val boundedSec = cooldownSec.coerceIn(5L, 180L)
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.cooldownUntilMs = maxOf(state.cooldownUntilMs, now.saturatingAdd(boundedSec * 1_000L))
        }
    }

    /** Milliseconds left in [provider]/[model]'s cooldown; 0 when the model is available. */
    fun cooldownRemainingMs(
        provider: String,
        model: String,
    ): Long =
        synchronized(lock) {
            val state = states[key(provider, model)] ?: return 0L
            (state.cooldownUntilMs - clockMs()).coerceAtLeast(0L)
        }

    fun selectCandidate(
        primary: VpsModelBinding,
        candidates: List<VpsModelBinding>,
        estimatedTokens: Int,
    ): SelectionResult {
        val estimate = estimatedTokens.coerceAtLeast(0).toLong()
        synchronized(lock) {
            val now = clockMs()
            val primaryKey0 = key(primary.provider, primary.model)
            pins[primaryKey0]?.let { pin ->
                val targetKey = key(pin.target.provider, pin.target.model)
                val active = pin.turnsLeft > 0 || now < pin.untilMs
                val inCandidates = candidates.any { key(it.provider, it.model) == targetKey }
                val targetOk = unavailableReason(pin.target, states[targetKey], estimate, now) == null
                val primaryBackWithoutCacheGain =
                    runCatching {
                        cacheAwarePin() &&
                            !hasPromptCache(pin.target) &&
                            unavailableReason(primary, states[primaryKey0], estimate, now) == null
                    }.getOrDefault(false)
                if (!active || !targetOk || primaryBackWithoutCacheGain) {
                    pins.remove(primaryKey0)
                    if (primaryBackWithoutCacheGain) {
                        return SelectionResult(
                            binding = primary,
                            routed = false,
                            reason = "cache_aware_return",
                            message =
                                "${pin.target.model} önbelleksiz; ${primary.model} yeniden müsait, sıcak önbelleğe dönüldü.",
                        )
                    }
                } else if (inCandidates) {
                    if (pin.turnsLeft > 0) pin.turnsLeft--
                    return SelectionResult(
                        binding = pin.target,
                        routed = true,
                        reason = "sticky_failover_429",
                        message =
                            "${primary.model} 429 sonrası ${pin.target.model} modeline sabitlendi (KV-cache korunuyor).",
                    )
                }
            }
            val primaryState = states[key(primary.provider, primary.model)]
            val primaryReason = unavailableReason(primary, primaryState, estimate, now)
            if (primaryReason == null) return SelectionResult(primary)

            val primaryKey = key(primary.provider, primary.model)
            for (candidate in candidates) {
                if (key(candidate.provider, candidate.model) == primaryKey) continue
                val state = states[key(candidate.provider, candidate.model)]
                if (unavailableReason(candidate, state, estimate, now) == null) {
                    return SelectionResult(
                        binding = candidate,
                        routed = true,
                        reason = primaryReason,
                        message =
                            "${primary.model} için $primaryReason nedeniyle bütçe uygun değil; " +
                                "${candidate.model} modeline yönlendirildi (tahmini $estimate token).",
                    )
                }
            }
            // Routing is best-effort: an exhausted pool must never make the LLM call fail by itself.
            return SelectionResult(primary)
        }
    }

    /**
     * How long a call to [binding] should wait so it lands inside the model's own TPM/RPM window
     * instead of drawing a 429. Used only when no other candidate could take the call.
     * Returns 0 when the call fits now, when it could never fit (bigger than the whole ceiling),
     * or for models without known limits; the result is capped at [maxWaitMs].
     */
    fun waitMsBeforeCall(
        binding: VpsModelBinding,
        estimatedTokens: Int,
        maxWaitMs: Long = MAX_PACING_WAIT_MS,
    ): Long {
        val estimate = estimatedTokens.coerceAtLeast(0).toLong()
        synchronized(lock) {
            val now = clockMs()
            val state = states[key(binding.provider, binding.model)] ?: return 0L
            evict(state, now)
            var waitUntil = now
            if (state.cooldownUntilMs > now) waitUntil = state.cooldownUntilMs
            val limits = limitsFor(binding.model)
            val ceiling = tpmCeiling(limits.tpm)
            if (estimate <= ceiling && state.tokens + estimate > ceiling) {
                // Walk the window from the oldest call until enough tokens have aged out.
                var remaining = state.tokens
                for (event in state.usage) {
                    remaining -= event.tokens
                    if (remaining + estimate <= ceiling) {
                        waitUntil = maxOf(waitUntil, event.atMs + WINDOW_MS)
                        break
                    }
                }
            }
            if (state.usage.size.toLong() >= limits.rpm) {
                val idx = (state.usage.size.toLong() - limits.rpm).toInt()
                state.usage.elementAtOrNull(idx)?.let { waitUntil = maxOf(waitUntil, it.atMs + WINDOW_MS) }
            }
            return (waitUntil - now).coerceIn(0L, maxWaitMs.coerceAtLeast(0L))
        }
    }

    /**
     * False for Bedrock's OpenAI-compatible runtime models that serve no prompt cache on repeated prefixes (for example
     * `qwen.qwen3-coder-next` and `openai.gpt-oss-120b-1:0`). The exception is `deepseek.v3*` on Bedrock, which gets
     * implicit KV-cache hits (live-verified 99.5% cached input). True for every non-Bedrock endpoint, so unknown
     * providers keep today's sticky behavior.
     */
    fun hasPromptCache(binding: VpsModelBinding): Boolean {
        val provider = binding.provider.trim().lowercase(Locale.ROOT)
        val baseUrl = binding.baseUrl.trim().lowercase(Locale.ROOT)
        val onBedrock = provider == "aws_bedrock" || provider == "bedrock" || baseUrl.contains("bedrock-runtime.")
        if (!onBedrock) return true
        return binding.model.trim().lowercase(Locale.ROOT).startsWith("deepseek.v3")
    }

    private fun unavailableReason(
        binding: VpsModelBinding,
        state: ModelState?,
        estimatedTokens: Long,
        nowMs: Long,
    ): String? {
        if (state != null) {
            evict(state, nowMs)
            if (state.cooldownUntilMs > nowMs) return "cooldown"
        }
        val limits = limitsFor(binding.model)
        val usedTokens = state?.tokens ?: 0L
        val usedRequests = state?.usage?.size?.toLong() ?: 0L
        if (estimatedTokens > tpmCeiling(limits.tpm) - usedTokens) return "tpm_headroom"
        if (usedRequests >= limits.rpm) return "rpm_headroom"
        return null
    }

    private fun evict(
        state: ModelState,
        nowMs: Long,
    ) {
        val cutoff = nowMs - WINDOW_MS
        while (true) {
            val first = state.usage.peekFirst() ?: break
            if (first.atMs > cutoff) break
            state.usage.removeFirst()
            state.tokens = (state.tokens - first.tokens).coerceAtLeast(0L)
        }
    }

    private fun key(
        provider: String,
        model: String,
    ): String = "${provider.trim().lowercase(Locale.ROOT)}:${model.trim().lowercase(Locale.ROOT)}"

    private fun limitsFor(model: String): Limits {
        val normalized = model.trim().lowercase(Locale.ROOT)
        val known =
            when {
                normalized.contains("kimi-k2.7-code") -> {
                    Limits(tpm = 20_000L, rpm = DEFAULT_RPM)
                }

                normalized.contains("grok-4.6") || normalized.contains("grok-4-1-fast-reasoning") -> {
                    Limits(tpm = 50_000L, rpm = DEFAULT_RPM)
                }

                normalized.contains("kimi-k3.1-pro") -> {
                    Limits(tpm = 100_000L, rpm = DEFAULT_RPM)
                }

                normalized.contains("mai-thinking-1") -> {
                    Limits(tpm = 500_000L, rpm = DEFAULT_RPM)
                }

                normalized.contains("deepseek-v4-pro") -> {
                    Limits(tpm = DEFAULT_UNKNOWN_TPM, rpm = 20L)
                }

                else -> {
                    null
                }
            }
        return known ?: Limits(tpm = DEFAULT_UNKNOWN_TPM, rpm = DEFAULT_RPM)
    }

    private fun tpmCeiling(limit: Long): Long = if (limit >= Long.MAX_VALUE / 10L) Long.MAX_VALUE else limit * 9L / 10L

    private fun Long.saturatingAdd(other: Long): Long = if (other > 0L && this > Long.MAX_VALUE - other) Long.MAX_VALUE else this + other

    private companion object {
        const val STICKY_MIN_TURNS = 3
        const val STICKY_MIN_MS = 60_000L
        const val WINDOW_MS = 60_000L
        const val DEFAULT_RPM = 10_000L
        const val DEFAULT_UNKNOWN_TPM = 100_000_000L
        const val MAX_PACING_WAIT_MS = 60_000L
        const val DEFAULT_TIMEOUT_COOLDOWN_SEC = 30L
        const val MODEL_UNAVAILABLE_COOLDOWN_SEC = 15L * 60L
    }
}
