package com.suarez.coder.vps

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * D12: what made the planner fall back. The fallback itself is unchanged: the job still runs, directly from the prompt.
 * This record keeps the error type and a short message, so a skipped planner is no longer silent.
 */
data class PlannerFailureTrace(
    val errorType: String,
    val message: String,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("errorType", errorType.ifBlank { "unknown" })
            .put("message", message.take(MAX_MESSAGE_CHARS))

    companion object {
        const val MAX_MESSAGE_CHARS = 300

        /** The trace for a thrown [error]: its class name and its message. */
        fun from(error: Throwable): PlannerFailureTrace =
            PlannerFailureTrace(
                errorType = error.javaClass.simpleName.ifBlank { error.javaClass.name },
                message = error.message.orEmpty(),
            )
    }
}

/**
 * D12: runs [block] and, when it throws, records the trace through [onFailure] and rethrows. A cancellation is not a
 * planner failure. It is rethrown without being recorded, so a user stop never shows up as a planner error.
 */
internal suspend fun <T> recordPlannerFailure(
    onFailure: (PlannerFailureTrace) -> Unit,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        onFailure(PlannerFailureTrace.from(t))
        throw t
    }
