package com.suarez.coder.handoff

import com.suarez.coder.mesh.HandoffPacket
import com.suarez.coder.mesh.MicroConsultChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MicroConsultChannelTest {
    private val packet = HandoffPacket(taskId = "job", goalSummary = "fix")

    @Test fun consultationFailureReturnsUnresolved() = runBlocking {
        val channel = MicroConsultChannel { _, _ -> error("unavailable") }
        val result = channel.requestSurgicalGuidance("architect", packet, emptyMap())
        assertFalse(result.resolved)
        assertTrue(result.guidance.contains("unavailable"))
    }

    @Test fun consultationCancellationPropagates() = runBlocking {
        val channel = MicroConsultChannel { _, _ -> throw CancellationException("cancelled") }
        try {
            channel.requestSurgicalGuidance("architect", packet, emptyMap())
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
        }
    }
}
