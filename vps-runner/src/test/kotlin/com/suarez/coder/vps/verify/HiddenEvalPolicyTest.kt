package com.suarez.coder.vps.verify

import com.suarez.coder.agent.StopException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenEvalPolicyTest {
    private fun timeout(): TimeoutCancellationException =
        runCatching { runBlocking { withTimeout(1) { kotlinx.coroutines.delay(1_000) } } }
            .exceptionOrNull() as TimeoutCancellationException

    @Test
    fun everyFailureButACancelIsScored() {
        assertTrue(HiddenEvalPolicy.scoreOnFailure(StopException("budget", code = "budget_exhausted")))
        assertTrue(HiddenEvalPolicy.scoreOnFailure(timeout()))
        assertTrue(HiddenEvalPolicy.scoreOnFailure(IllegalStateException("boom")))
        assertFalse(HiddenEvalPolicy.scoreOnFailure(CancellationException("user cancel")))
    }

    @Test
    fun stopReasonNamesTheExitPath() {
        assertEquals("completed", HiddenEvalPolicy.stopReason(null))
        assertEquals("timeout", HiddenEvalPolicy.stopReason(timeout()))
        assertEquals("stop:budget_exhausted", HiddenEvalPolicy.stopReason(StopException("x", code = "budget_exhausted")))
        assertEquals("stop:unknown", HiddenEvalPolicy.stopReason(StopException("x")))
        assertEquals("error:IllegalStateException", HiddenEvalPolicy.stopReason(IllegalStateException("x")))
    }
}
