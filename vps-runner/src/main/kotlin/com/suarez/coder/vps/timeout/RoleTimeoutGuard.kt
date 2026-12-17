package com.suarez.coder.vps.timeout

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Hard wall-clock boundary for one-shot Planner/Critic calls.
 *
 * A timeout (or an empty text response) never waits for the next worker turn: it emits one
 * structured event and invokes the supplied escalation candidate immediately.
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

    fun timeoutFor(role: String): Long =
        if (role.trim().equals("critic", ignoreCase = true)) criticTimeoutMs else plannerTimeoutMs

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
        val result =
            try {
                withTimeoutOrNull(safeTimeout) { primary() }
            } catch (_: TimeoutCancellationException) {
                null
            } catch (ce: CancellationException) {
                throw ce
            }
        val reason =
            when {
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
    }
}
