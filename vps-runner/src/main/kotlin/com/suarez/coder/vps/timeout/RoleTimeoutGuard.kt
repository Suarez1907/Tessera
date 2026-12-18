package com.suarez.coder.vps.timeout

import com.suarez.coder.agent.StreamIdleTimeoutException
import com.suarez.coder.llm.GeminiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Hard wall-clock and stream-stall boundary for one-shot Planner/Critic calls.
 *
 * A wall-clock timeout, stream/socket stall, provider rate limit (HTTP 429), overload (5xx), quota exhaustion,
 * or an empty text response never waits for the next worker turn: it emits one structured event and invokes
 * the supplied escalation candidate immediately.
 */
class RoleTimeoutGuard(
    val plannerTimeoutMs: Long = DEFAULT_PLANNER_TIMEOUT_MS,
    val criticTimeoutMs: Long = DEFAULT_CRITIC_TIMEOUT_MS,
) {
    data class TimeoutEvent(
        val role: String,
        val timeoutMs: Long,
        val fallbackModel: String,
        val reason: String,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("message", "$role yanıtı $reason; $fallbackModel modeline anında geçiliyor (${timeoutMs}ms).")
                .put("role", role)
                .put("timeoutMs", timeoutMs)
                .put("fallbackModel", fallbackModel)
                .put("reason", reason)
    }

    fun timeoutFor(role: String): Long = if (role.trim().equals("critic", ignoreCase = true)) criticTimeoutMs else plannerTimeoutMs

    /**
     * [isBlank] lets callers preserve structured response types while treating an empty LLM body as a timeout.
     * Cancellation of the parent job is deliberately not converted into a fallback.
     */
    suspend fun <T> execute(
        role: String,
        fallbackModel: String,
        primary: suspend () -> T,
        fallback: suspend () -> T,
        timeoutMs: Long = timeoutFor(role),
        isBlank: (T) -> Boolean = { value -> value == null || (value is String && value.isBlank()) },
        onTimeout: (TimeoutEvent) -> Unit = {},
    ): T {
        val safeTimeout = timeoutMs.coerceAtLeast(1L)
        var failureReason: String? = null
        val result =
            try {
                withTimeoutOrNull(safeTimeout) { primary() }
            } catch (_: TimeoutCancellationException) {
                null
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!isProviderFailoverFailure(t)) throw t
                failureReason = failoverReasonFor(t)
                null
            }
        val reason =
            when {
                failureReason != null -> failureReason
                result == null -> "zaman aşımına uğradı"
                isBlank(result) -> "boş yanıt verdi"
                else -> return result
            }
        onTimeout(TimeoutEvent(role.trim().ifBlank { "planner" }, safeTimeout, fallbackModel.trim().ifBlank { "escalation" }, reason))
        return fallback()
    }

    companion object {
        const val DEFAULT_PLANNER_TIMEOUT_MS = 180_000L
        const val DEFAULT_CRITIC_TIMEOUT_MS = 150_000L
        internal const val IDLE_STALL_MESSAGE_MARKER = "boyunca yeni token/bayt üretmedi"

        private val PROVIDER_STATUS_REGEX = Regex("""LLM HTTP (404|408|429|5\d\d)\b""")
        private val HTTP_404_REGEX = Regex("""LLM HTTP 404\b""")
        private val MODEL_UNAVAILABLE_REGEX =
            Regex("""\bmodel[ _](?:not[ _](?:found|exist)|does not exist)""", RegexOption.IGNORE_CASE)
        private val QUOTA_OR_RATE_LIMIT_REGEX =
            Regex(
                """insufficient[_ ]quota|quota (?:exceeded|exhausted)|exceeded (?:your )?(?:current )?quota|RateLimitReached|rate[ _-]?limit|too many requests|overloaded""",
                RegexOption.IGNORE_CASE,
            )

        /**
         * True when [text] describes a provider rate limit, overload, or quota exhaustion. Shared by the
         * exception classifier and the HTTP response classifier so both recognize the same provider messages.
         */
        fun isRateLimitOrQuotaText(text: String): Boolean = QUOTA_OR_RATE_LIMIT_REGEX.containsMatchIn(text)

        /** True when [text] says the requested model does not exist (`model_not_found`, "Model not exist", ...). */
        fun isModelUnavailableText(text: String): Boolean = MODEL_UNAVAILABLE_REGEX.containsMatchIn(text)

        /**
         * True when an HTTP error response means the model itself is unavailable: any 404, or a 4xx whose body
         * reports a missing model. Such a model is cooled down and the call moves to the next model at once.
         */
        fun isModelUnavailableResponse(
            httpCode: Int,
            body: String,
        ): Boolean = httpCode == 404 || (httpCode in 400..499 && isModelUnavailableText(body))

        /**
         * Returns true when [t] (or a cause in its chain) represents a stream-idle stall or socket timeout
         * that should trigger provider failover instead of aborting the job.
         * Never classifies non-timeout [CancellationException] as a stall.
         */
        fun isStallOrTimeoutFailure(t: Throwable): Boolean {
            if (t is CancellationException && t !is TimeoutCancellationException) return false
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth++ < 12) {
                if (cur is StreamIdleTimeoutException ||
                    cur is SocketTimeoutException ||
                    cur is GeminiClient.StallException
                ) {
                    return true
                }
                if (cur is InterruptedIOException && cur.message.orEmpty().contains("timeout", ignoreCase = true)) {
                    return true
                }
                if (cur.message.orEmpty().contains(IDLE_STALL_MESSAGE_MARKER, ignoreCase = true)) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        /**
         * Returns true when [t] (or a cause in its chain) is an LLM call that failed with HTTP 408/429/5xx or with
         * a quota/rate-limit message. The runner raises these as `IOException("LLM HTTP <code> ...")` once its own
         * in-call failover and retries are exhausted; Planner/Critic must then move to a fallback model.
         */
        fun isRateLimitOrOverloadFailure(t: Throwable): Boolean {
            if (t is CancellationException) return false
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth++ < 12) {
                if (cur is IOException) {
                    val message = cur.message.orEmpty()
                    if (PROVIDER_STATUS_REGEX.containsMatchIn(message) ||
                        isRateLimitOrQuotaText(message) ||
                        isModelUnavailableText(message)
                    ) {
                        return true
                    }
                }
                cur = cur.cause
            }
            return false
        }

        /** Stall/timeout failures and provider rate-limit/overload failures: both move Planner/Critic to a fallback. */
        fun isProviderFailoverFailure(t: Throwable): Boolean = isStallOrTimeoutFailure(t) || isRateLimitOrOverloadFailure(t)

        internal fun failoverReasonFor(t: Throwable): String =
            when {
                isStallOrTimeoutFailure(t) -> "akış/soket zaman aşımına uğradı"
                isModelUnavailableFailure(t) -> "model bulunamadı (HTTP 404 / model_not_found)"
                else -> "sağlayıcı hız sınırı, aşırı yük veya kota hatası verdi (HTTP 429/5xx/kota)"
            }

        private fun isModelUnavailableFailure(t: Throwable): Boolean {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth++ < 12) {
                if (cur is IOException) {
                    val message = cur.message.orEmpty()
                    if (HTTP_404_REGEX.containsMatchIn(message) || isModelUnavailableText(message)) return true
                }
                cur = cur.cause
            }
            return false
        }
    }
}
