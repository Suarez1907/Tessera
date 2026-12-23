package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.budget.TokenEstimator
import org.json.JSONObject
import java.util.ArrayDeque
import com.suarez.coder.vps.llm.BedrockConverseClient
import com.suarez.coder.vps.llm.ClaudeMessagesClient
import java.util.Locale
import kotlin.random.Random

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
 * Rate-limit state a provider reported on one response (`x-ratelimit-*` headers). Null fields were absent.
 * [resetMs] is the time until the provider's quota window reopens, taken from the longer of the token and request resets.
 */
data class RateLimitObservation(
    val limitTokens: Long? = null,
    val remainingTokens: Long? = null,
    val limitRequests: Long? = null,
    val remainingRequests: Long? = null,
    val resetMs: Long? = null,
) {
    val isEmpty: Boolean
        get() = limitTokens == null && remainingTokens == null && limitRequests == null && remainingRequests == null && resetMs == null

    companion object {
        /** Reads the headers case-insensitively. [headers] may come straight from an HTTP response. */
        fun fromHeaders(headers: Map<String, String>): RateLimitObservation {
            val lower = headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }
            fun count(name: String): Long? = lower[name]?.toLongOrNull()?.takeIf { it >= 0L }
            val resets =
                listOfNotNull(lower["x-ratelimit-reset-tokens"], lower["x-ratelimit-reset-requests"])
                    .mapNotNull(::parseResetMs)
            return RateLimitObservation(
                limitTokens = count("x-ratelimit-limit-tokens"),
                remainingTokens = count("x-ratelimit-remaining-tokens"),
                limitRequests = count("x-ratelimit-limit-requests"),
                remainingRequests = count("x-ratelimit-remaining-requests"),
                resetMs = resets.maxOrNull(),
            )
        }

        private val RESET_PART_REGEX = Regex("""(\d+(?:\.\d+)?)(ms|h|m|s)""")

        /** Parses reset durations such as `20ms`, `1s`, `6m0s`, `1m30.5s`, or a bare number of seconds. Null when unreadable. */
        fun parseResetMs(raw: String): Long? {
            val text = raw.trim().lowercase(Locale.ROOT)
            if (text.isEmpty()) return null
            text.toDoubleOrNull()?.let { secs ->
                return if (secs.isFinite() && secs >= 0.0) (secs * 1_000.0).toLong() else null
            }
            val parts = RESET_PART_REGEX.findAll(text).toList()
            if (parts.isEmpty() || parts.joinToString("") { it.value } != text) return null
            var totalMs = 0.0
            for (part in parts) {
                val value = part.groupValues[1].toDouble()
                totalMs +=
                    when (part.groupValues[2]) {
                        "ms" -> value
                        "s" -> value * 1_000.0
                        "m" -> value * 60_000.0
                        else -> value * 3_600_000.0
                    }
            }
            return totalMs.toLong()
        }
    }
}

/**
 * Thread-safe, per-provider/model rolling TPM/RPM budget and cooldown tracker.
 * Unknown models deliberately receive very high limits so existing/test bindings keep their behavior.
 */
class ModelRateBudgetScheduler(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /**
     * P33a (`TESSERA_CACHE_AWARE_PIN`, active by default): a sticky 429 pin only keeps the target's KV-cache warm when the
     * target has a prompt cache. While it is active, a pin to a target without one is dropped once the primary has been
     * quiet for [PRIMARY_RECOVERY_QUIET_MS], so the job goes back to the primary's warm cache instead of paying full
     * price per turn. The runner passes the env flag; the default here is the active setting.
     */
    private val cacheAwarePin: () -> Boolean = { true },
    /** Source of jitter in [0, 1) for backoff after consecutive 429/5xx failures. Tests inject a fixed value. */
    private val jitter: () -> Double = { Random.nextDouble() },
    /**
     * Reads `TESSERA_RATE_LIMIT_<MODEL>=tpm:rpm` overrides (B2). Used before a provider's headers are seen; live headers win.
     */
    private val envProvider: (String) -> String? = System::getenv,
) {
    private data class UsageEvent(
        val atMs: Long,
        val tokens: Long,
    )

    private class ModelState {
        val usage = ArrayDeque<UsageEvent>()
        var tokens: Long = 0L
        var cooldownUntilMs: Long = 0L
        /** Set by 404 / model_not_found. Unlike a rate limit, this does not clear within seconds. */
        var unavailableUntilMs: Long = 0L
        /** Consecutive 429/5xx failures since the last successful call. Drives the exponential backoff. */
        var consecutiveFailures: Int = 0
        /** Time of the latest failure of any kind (429, 5xx, timeout, model unavailable). 0 when none was recorded. */
        var lastFailureAtMs: Long = 0L
        /** Latest rate-limit state the provider reported, and when it was reported. */
        var observed: RateLimitObservation? = null
        var observedAtMs: Long = 0L
        /** Ceilings the provider reported (`x-ratelimit-limit-*`). They replace the static table for this model. */
        var learnedTpm: Long? = null
        var learnedRpm: Long? = null
        /** WO-KVCACHE-01: consecutive sizeable calls that came back with zero cached input tokens. */
        var zeroCacheStreak: Int = 0
    }

    internal data class Limits(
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

    /** Pins are keyed by (job scope, primary key), so one job's pin never redirects another job. */
    private val pins = HashMap<Pair<String, String>, FailoverPin>()

    /**
     * Pins [primary] to [target] after a 429 failover so the next turns stay on the warm KV-cache of [target]
     * instead of retrying [primary] (which 429s again and flips back, dropping the cache on both sides).
     * The pin lasts at least [minTurns] pinned selections and at least [minMs] / the primary's cooldown,
     * whichever is longer. It is dropped as soon as [target] itself is sustainedly down.
     *
     * [scope] is the job that owns the pin. Pins never cross scopes. Provider state (cooldowns, rate windows) stays
     * shared across jobs, because quotas are per account.
     */
    fun pinFailover(
        primary: VpsModelBinding,
        target: VpsModelBinding,
        minTurns: Int = STICKY_MIN_TURNS,
        minMs: Long = STICKY_MIN_MS,
        scope: String = "",
    ) {
        val primaryKey = key(primary.provider, primary.model)
        if (primaryKey == key(target.provider, target.model)) return
        synchronized(lock) {
            val now = clockMs()
            val cooldownEnd = states[primaryKey]?.cooldownUntilMs ?: 0L
            val until = maxOf(now.saturatingAdd(minMs), cooldownEnd)
            // Drop expired pins of every scope so finished jobs do not keep entries forever.
            pins.entries.removeIf { !isActivePin(it.value, now) }
            pins[scope to primaryKey] = FailoverPin(target, until, minTurns.coerceAtLeast(0))
        }
    }

    /** True while [primary] is pinned to a failover target within [scope]. */
    fun isPinned(
        primary: VpsModelBinding,
        scope: String = "",
    ): Boolean =
        synchronized(lock) {
            val pin = pins[scope to key(primary.provider, primary.model)] ?: return false
            isActivePin(pin, clockMs())
        }

    private fun isActivePin(
        pin: FailoverPin,
        nowMs: Long,
    ): Boolean = pin.turnsLeft > 0 || nowMs < pin.untilMs

    /**
     * B13: the same estimator as the pre-call guard ([TokenEstimator]). Counts decoded message text, including
     * `tool_calls` arguments, plus the serialized tool schema when [toolSchemaChars] is given.
     */
    fun estimateTokens(
        messages: List<JSONObject>,
        toolSchemaChars: Long = 0L,
        maxOutputTokens: Int = 2048,
    ): Int = TokenEstimator.estimateCallTokens(
        messageChars = TokenEstimator.messagesChars(messages),
        toolSchemaChars = toolSchemaChars,
        anchor = null,
        maxOutputTokens = maxOutputTokens,
    )

    /**
     * B14: the binding that [selectCandidate] would pick for this call. It does not change pins or turn counters, so
     * the pre-call guard can price the model that will really be sent.
     */
    fun previewCandidate(
        primary: VpsModelBinding,
        candidates: List<VpsModelBinding>,
        estimatedTokens: Int,
        scope: String = "",
    ): VpsModelBinding =
        synchronized(lock) {
            val now = clockMs()
            val estimate = estimatedTokens.coerceAtLeast(0).toLong()
            val primaryKey = key(primary.provider, primary.model)
            pins[scope to primaryKey]?.let { pin ->
                val targetKey = key(pin.target.provider, pin.target.model)
                val active = isActivePin(pin, now)
                val inCandidates = candidates.any { key(it.provider, it.model) == targetKey }
                if (active && inCandidates && !isSustainedlyDown(states[targetKey], now)) return pin.target
            }
            if (unavailableReason(primary, states[primaryKey], estimate, now) == null) return primary
            for (candidate in candidates) {
                if (key(candidate.provider, candidate.model) == primaryKey) continue
                val state = states[key(candidate.provider, candidate.model)]
                if (unavailableReason(candidate, state, estimate, now) == null) return candidate
            }
            primary
        }

    /** [inputTokens] is the whole prompt and [cachedTokens] the part of it the provider read from its cache. */
    fun recordUsage(
        provider: String,
        model: String,
        inputTokens: Long,
        outputTokens: Long,
        cachedTokens: Long = 0L,
    ) {
        val counted = if (countsCacheReads(provider)) inputTokens else inputTokens - cachedTokens.coerceAtLeast(0L)
        val total = counted.coerceAtLeast(0L).saturatingAdd(outputTokens.coerceAtLeast(0L))
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.consecutiveFailures = 0
            evict(state, now)
            state.usage.addLast(UsageEvent(now, total))
            state.tokens = state.tokens.saturatingAdd(total)
        }
    }

    /**
     * Bedrock leaves cache reads out of its tokens-per-minute quota
     * (https://docs.aws.amazon.com/bedrock/latest/userguide/quotas-token-burndown.html). Counted in full, a fast agent
     * loop on a long cached prompt would be slowed down by a limit that does not exist.
     */
    private fun countsCacheReads(provider: String): Boolean = provider.trim().lowercase(Locale.ROOT) !in setOf("bedrock", "aws_bedrock")

    /**
     * Learns the provider's live budget from one response. The remaining counts and reset time apply to later calls
     * until they expire (see [observedHeadroomReason]), and reported ceilings replace the static table for this model.
     * Call this after [recordUsage] for the same response: the provider's remaining counts already include that call.
     */
    fun recordRateLimitHeaders(
        provider: String,
        model: String,
        observation: RateLimitObservation,
    ) {
        if (observation.isEmpty) return
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.observed = observation
            state.observedAtMs = now
            observation.limitTokens?.takeIf { it > 0L }?.let { state.learnedTpm = it }
            observation.limitRequests?.takeIf { it > 0L }?.let { state.learnedRpm = it }
        }
    }

    fun recordFailure(
        provider: String,
        model: String,
        httpStatus: Int,
        retryAfterSec: Long? = null,
    ) {
        val baseSec =
            when (httpStatus) {
                408 -> retryAfterSec?.coerceIn(5L, 180L) ?: DEFAULT_TIMEOUT_COOLDOWN_SEC
                429 -> retryAfterSec?.coerceIn(5L, 180L) ?: 45L
                500, 502, 503, 504 -> 20L
                404 -> MODEL_UNAVAILABLE_COOLDOWN_SEC
                else -> return
            }
        val retriable = httpStatus == 429 || httpStatus in RETRIABLE_BACKOFF_STATUSES
        // A Retry-After from the server is authoritative, so it is used as sent. Backoff grows only the default wait.
        val serverGaveRetryAfter = httpStatus == 429 && retryAfterSec != null
        synchronized(lock) {
            val now = clockMs()
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.lastFailureAtMs = now
            val cooldownSec =
                if (retriable) {
                    state.consecutiveFailures = (state.consecutiveFailures + 1).coerceAtMost(MAX_CONSECUTIVE_FAILURES)
                    if (serverGaveRetryAfter) baseSec else backoffSec(baseSec, state.consecutiveFailures, jitter())
                } else {
                    baseSec
                }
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
            val until = now.saturatingAdd(cooldownSec.coerceAtLeast(1L) * 1_000L)
            state.lastFailureAtMs = now
            state.cooldownUntilMs = maxOf(state.cooldownUntilMs, until)
            state.unavailableUntilMs = maxOf(state.unavailableUntilMs, until)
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
            state.lastFailureAtMs = now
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

    /**
     * WO-KVCACHE-01: records how much of a call's input was served from the provider's prompt cache. A model that
     * returns zero cached tokens on [ZERO_CACHE_STREAK_LIMIT] sizeable calls in a row counts as uncached for overflow
     * routing, whatever [hasPromptCache] says. Any cache hit resets the streak.
     */
    fun recordCacheObservation(
        provider: String,
        model: String,
        inputTokens: Long,
        cachedTokens: Long,
    ) {
        if (inputTokens < MIN_CACHE_OBSERVATION_TOKENS) return
        synchronized(lock) {
            val state = states.getOrPut(key(provider, model)) { ModelState() }
            state.zeroCacheStreak = if (cachedTokens > 0L) 0 else state.zeroCacheStreak + 1
        }
    }

    /** True when [binding] may serve prompt-cache hits: [hasPromptCache] and no observed zero-cache streak. */
    fun servesPromptCache(binding: VpsModelBinding): Boolean =
        synchronized(lock) { servesPromptCacheLocked(binding) }

    private fun servesPromptCacheLocked(binding: VpsModelBinding): Boolean {
        if (!hasPromptCache(binding)) return false
        val streak = states[key(binding.provider, binding.model)]?.zeroCacheStreak ?: 0
        return streak < ZERO_CACHE_STREAK_LIMIT
    }

    fun selectCandidate(
        primary: VpsModelBinding,
        candidates: List<VpsModelBinding>,
        estimatedTokens: Int,
        scope: String = "",
    ): SelectionResult {
        val estimate = estimatedTokens.coerceAtLeast(0).toLong()
        synchronized(lock) {
            val now = clockMs()
            val primaryKey0 = key(primary.provider, primary.model)
            val pinKey = scope to primaryKey0
            pins[pinKey]?.let { pin ->
                val targetKey = key(pin.target.provider, pin.target.model)
                val active = isActivePin(pin, now)
                val inCandidates = candidates.any { key(it.provider, it.model) == targetKey }
                // Hysteresis: one 429 or timeout on the pin target is a blip, and the pin stays. Only sustained
                // failures or a model-unavailable mark release it. Releasing on every blip made the job flap.
                val targetOk = !isSustainedlyDown(states[targetKey], now)
                // Return to a cacheless-pin's primary only after the primary has been quiet for a while. A primary
                // whose cooldown just ended after one blip would otherwise flip back and forth with the target.
                val primaryBackWithoutCacheGain =
                    runCatching {
                        cacheAwarePin() &&
                            !hasPromptCache(pin.target) &&
                            unavailableReason(primary, states[primaryKey0], estimate, now) == null &&
                            primaryQuietSince(states[primaryKey0], now)
                    }.getOrDefault(false)
                if (!active || !targetOk || primaryBackWithoutCacheGain) {
                    pins.remove(pinKey)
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
            // WO-KVCACHE-01: a cached primary that is only short of headroom or briefly cooling down never overflows to
            // an uncached model; the caller paces the primary instead (waitMsBeforeCall). Uncached fallbacks stay
            // allowed only when the primary is marked unavailable, so a job never stalls on a dead model.
            val primaryHardDown = (primaryState?.unavailableUntilMs ?: 0L) > now
            val keepCacheOnly = !primaryHardDown && servesPromptCacheLocked(primary)
            for (candidate in candidates) {
                if (key(candidate.provider, candidate.model) == primaryKey) continue
                if (keepCacheOnly && !servesPromptCacheLocked(candidate)) continue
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
            val limits = limitsOf(binding.model, state)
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
     * P34 rule: returns false for every binding served through Bedrock (provider `aws_bedrock` or `bedrock`, or a base
     * URL containing `bedrock-runtime.`), whatever the model. Returns true for every other endpoint, so unknown providers
     * keep the sticky behavior. The rule is provider-level, so `deepseek.v3*` on Bedrock is also false here, even though
     * it gets implicit KV-cache hits.
     */
    fun hasPromptCache(binding: VpsModelBinding): Boolean {
        val provider = binding.provider.trim().lowercase(Locale.ROOT)
        val baseUrl = binding.baseUrl.trim().lowercase(Locale.ROOT)
        val onBedrock = provider == "aws_bedrock" || provider == "bedrock" || baseUrl.contains("bedrock-runtime.")
        // Converse-served Bedrock models report real cache reads through the native Converse API.
        if (onBedrock && BedrockConverseClient.isConverseModel(binding.model)) return true
        if (ClaudeMessagesClient.serves(binding.baseUrl, binding.model)) return true
        return !onBedrock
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
            observedHeadroomReason(state, estimatedTokens, nowMs)?.let { return it }
        }
        val limits = limitsOf(binding.model, state)
        val usedTokens = state?.tokens ?: 0L
        val usedRequests = state?.usage?.size?.toLong() ?: 0L
        if (estimatedTokens > tpmCeiling(limits.tpm) - usedTokens) return "tpm_headroom"
        if (usedRequests >= limits.rpm) return "rpm_headroom"
        return null
    }

    /** True when no failure was recorded for [state] within [PRIMARY_RECOVERY_QUIET_MS]. */
    private fun primaryQuietSince(
        state: ModelState?,
        nowMs: Long,
    ): Boolean = state == null || nowMs - state.lastFailureAtMs >= PRIMARY_RECOVERY_QUIET_MS

    /** True when [state] failed [PIN_RELEASE_FAILURES] times in a row or was marked unavailable. */
    private fun isSustainedlyDown(
        state: ModelState?,
        nowMs: Long,
    ): Boolean {
        if (state == null) return false
        return state.consecutiveFailures >= PIN_RELEASE_FAILURES || state.unavailableUntilMs > nowMs
    }

    /** Ceilings for [model]: the provider's reported limits when known, else the static table. */
    private fun limitsOf(
        model: String,
        state: ModelState?,
    ): Limits {
        val base = limitsFor(model)
        return Limits(tpm = state?.learnedTpm ?: base.tpm, rpm = state?.learnedRpm ?: base.rpm)
    }

    /**
     * Live headroom from the provider's last `x-ratelimit-*` report. Usage recorded since that report is subtracted.
     * The report stays valid for its reset window, bounded to [WINDOW_MS]..[MAX_OBSERVED_VALIDITY_MS]. After that the
     * scheduler falls back to its own rolling counts. Returns null when the report is fine for [estimatedTokens].
     */
    private fun observedHeadroomReason(
        state: ModelState,
        estimatedTokens: Long,
        nowMs: Long,
    ): String? {
        val observed = state.observed ?: return null
        val validityMs = (observed.resetMs ?: WINDOW_MS).coerceIn(WINDOW_MS, MAX_OBSERVED_VALIDITY_MS)
        if (nowMs >= state.observedAtMs + validityMs) return null
        var tokensSince = 0L
        var callsSince = 0L
        for (event in state.usage) {
            if (event.atMs > state.observedAtMs) {
                tokensSince += event.tokens
                callsSince++
            }
        }
        observed.remainingTokens?.let { remaining ->
            if (estimatedTokens > remaining - tokensSince) return "tpm_headroom"
        }
        observed.remainingRequests?.let { remaining ->
            if (remaining - callsSince <= 0L) return "rpm_headroom"
        }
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

    /**
     * B2: `TESSERA_RATE_LIMIT_<MODEL>=tpm:rpm`, where MODEL is the model id upper-cased with every non-alphanumeric
     * character replaced by `_`. `rpm` is optional and falls back to [DEFAULT_RPM]. Returns null when unset or malformed.
     */
    internal fun envLimitsFor(model: String): Limits? {
        val name = "TESSERA_RATE_LIMIT_" + model.trim().uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "_")
        val parts = envProvider(name)?.trim()?.split(':') ?: return null
        val tpm = parts.getOrNull(0)?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val rpm = parts.getOrNull(1)?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: DEFAULT_RPM
        return Limits(tpm = tpm, rpm = rpm)
    }

    private fun limitsFor(model: String): Limits {
        envLimitsFor(model)?.let { return it }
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

                // Assumed defaults for the active worker and overflow models. Not verified against provider quotas.
                normalized.contains("deepseek-v4.1-flash") -> {
                    Limits(tpm = 1_000_000L, rpm = 600L)
                }

                normalized.contains("deepseek.v3.2") -> {
                    Limits(tpm = 500_000L, rpm = 300L)
                }

                normalized.contains("qwen3-coder-next") -> {
                    Limits(tpm = 300_000L, rpm = 300L)
                }

                normalized.contains("gpt-oss-120b") -> {
                    Limits(tpm = 300_000L, rpm = 300L)
                }

                else -> {
                    null
                }
            }
        return known ?: Limits(tpm = DEFAULT_UNKNOWN_TPM, rpm = DEFAULT_RPM)
    }

    /**
     * Cooldown seconds after [consecutive] 429/5xx failures in a row. The first failure keeps [baseSec]. Later failures
     * double it per step, capped at [MAX_BACKOFF_SEC]. Jitter then trims up to [BACKOFF_JITTER_FRACTION] of the value, so
     * several jobs that failed together do not retry in lockstep. [jitterSample] is in [0, 1).
     */
    internal fun backoffSec(
        baseSec: Long,
        consecutive: Int,
        jitterSample: Double,
    ): Long {
        if (consecutive <= 1) return baseSec
        val doublings = minOf(consecutive - 1, MAX_BACKOFF_DOUBLINGS)
        val raw = minOf(baseSec.coerceAtLeast(1L) shl doublings, MAX_BACKOFF_SEC)
        val trim = (raw * BACKOFF_JITTER_FRACTION * jitterSample.coerceIn(0.0, 1.0)).toLong()
        return raw - trim
    }

    private fun tpmCeiling(limit: Long): Long = if (limit >= Long.MAX_VALUE / 10L) Long.MAX_VALUE else limit * 9L / 10L

    private fun Long.saturatingAdd(other: Long): Long = if (other > 0L && this > Long.MAX_VALUE - other) Long.MAX_VALUE else this + other

    private companion object {
        /** WO-KVCACHE-01: zero-cache calls in a row after which a model counts as uncached. */
        const val ZERO_CACHE_STREAK_LIMIT = 2

        /** Calls smaller than this say little about caching (providers cache only long prefixes). */
        const val MIN_CACHE_OBSERVATION_TOKENS = 4_096L

        const val STICKY_MIN_TURNS = 3
        val STICKY_MIN_MS = com.suarez.coder.policy.HarnessThresholds.DEFAULT.stickyRoutePinMs
        const val WINDOW_MS = 60_000L
        const val DEFAULT_RPM = 10_000L
        const val DEFAULT_UNKNOWN_TPM = 2_000_000L
        const val MAX_PACING_WAIT_MS = 60_000L
        const val DEFAULT_TIMEOUT_COOLDOWN_SEC = 30L
        const val MODEL_UNAVAILABLE_COOLDOWN_SEC = 15L * 60L
        const val MAX_BACKOFF_SEC = 300L
        const val MAX_BACKOFF_DOUBLINGS = 8
        const val MAX_CONSECUTIVE_FAILURES = 64

        /** Consecutive failures on a pinned target before the pin is released. A single blip keeps the pin. */
        const val PIN_RELEASE_FAILURES = 2

        /** How long the primary must stay free of failures before a cacheless pin hands the call back to it. */
        const val PRIMARY_RECOVERY_QUIET_MS = 60_000L

        /** Upper bound on how long one provider rate-limit report governs the pre-call headroom check. */
        const val MAX_OBSERVED_VALIDITY_MS = 180_000L
        const val BACKOFF_JITTER_FRACTION = 0.2
        val RETRIABLE_BACKOFF_STATUSES = setOf(500, 502, 503, 504)
    }
}
