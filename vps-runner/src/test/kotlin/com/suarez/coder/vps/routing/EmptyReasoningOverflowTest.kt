package com.suarez.coder.vps.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An empty answer that filled the output cap was all reasoning; the retry must go one effort step lower. */
class EmptyReasoningOverflowTest {
    private val model = "DeepSeek-V4.1-Flash"

    @Test
    fun emptyAnswerAtTheCapCountsAsReasoningOverflow() {
        val cap = LlmRequestParams.outputCapFor(model, "architect")
        assertTrue(cap > 0)
        assertTrue(LlmRequestParams.emptyAnswerUsedOutputCap(cap.toLong(), model, "architect"))
        assertTrue(LlmRequestParams.emptyAnswerUsedOutputCap((cap * 9L) / 10L, model, "architect"))
        assertFalse(LlmRequestParams.emptyAnswerUsedOutputCap(cap / 2L, model, "architect"))
        assertFalse(LlmRequestParams.emptyAnswerUsedOutputCap(0L, model, "architect"))
    }

    @Test
    fun effortLadderStepsDownAndStopsAtLow() {
        assertEquals("medium", LlmRequestParams.lowerEffort("high"))
        assertEquals("low", LlmRequestParams.lowerEffort("medium"))
        assertNull(LlmRequestParams.lowerEffort("low"))
    }
}
