package com.suarez.coder.vps.verify

import com.suarez.coder.agent.StopException
import com.suarez.coder.agent.StreamIdleTimeoutException
import com.suarez.coder.agent.WatchdogStagnationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * A1: an eval job is scored on every exit path, not only after a clean delivery. Before this, 32 of 48 bench
 * attempts ended on a budget stop, timeout or error with no eval_result at all, so a partly or fully right change
 * left in the worktree still counted as zero.
 */
object HiddenEvalPolicy {
    /** True when the hidden tests should still run for a job that ends with [t]. A user or bench cancel is not scored. */
    fun scoreOnFailure(t: Throwable): Boolean = !(t is CancellationException && t !is TimeoutCancellationException)

    /** Short reason written into eval_result.stopReason. */
    fun stopReason(t: Throwable?): String =
        when (t) {
            null -> "completed"
            is TimeoutCancellationException -> "timeout"
            is WatchdogStagnationException, is StreamIdleTimeoutException -> "watchdog"
            is StopException -> "stop:" + (t.code?.ifBlank { null } ?: "unknown")
            else -> "error:" + (t.javaClass.simpleName.ifBlank { "Throwable" })
        }
}
