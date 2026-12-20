package com.suarez.coder.wheel

import com.suarez.coder.policy.HarnessThresholds
import org.junit.Assert.assertEquals
import org.junit.Test

class SemanticWheelBusThresholdsTest {

    private fun classify(bus: SemanticWheelBus, failures: Int) =
        bus.classifyVerifierDefect(
            findings = listOf("plain compile error"),
            affectedFiles = emptyList(),
            consecutiveLocalFailures = failures,
        )

    @Test
    fun `default chord threshold escalates to the architect at two consecutive local failures`() {
        val bus = SemanticWheelBus()
        assertEquals(SemanticWheelBus.VerifierDefectClass.LOCAL_DEFECT, classify(bus, 1))
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, classify(bus, 2))
    }

    @Test
    fun `a raised chord threshold keeps the defect local until its own count`() {
        val bus = SemanticWheelBus(thresholds = HarnessThresholds.fromJson("""{"semanticChordThreshold":3}"""))
        assertEquals(SemanticWheelBus.VerifierDefectClass.LOCAL_DEFECT, classify(bus, 2))
        assertEquals(SemanticWheelBus.VerifierDefectClass.ARCHITECTURAL_DEFECT, classify(bus, 3))
    }
}
