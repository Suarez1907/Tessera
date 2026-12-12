package com.suarez.coder.ui

import com.suarez.coder.decision.Route
import com.suarez.coder.execution.ExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A queued task restored after an app restart must go to the same backend a fresh send would (VPS in VPS mode),
 * not silently run on the phone.
 */
class RestoredQueuedRunBackendTest {
    @Test fun vpsModeRunsOnVps() {
        assertEquals(RunBackend.VPS_PERSISTENT, runBackendFor(ExecutionMode.VPS_PERSISTENT, false, null))
    }

    @Test fun hybridWithNpuGuidanceRunsHybrid_withoutItOnPhone() {
        assertEquals(RunBackend.HYBRID_NPU_VPS, runBackendFor(ExecutionMode.HYBRID_PHONE_VPS, true, null))
        assertEquals(RunBackend.PHONE, runBackendFor(ExecutionMode.HYBRID_PHONE_VPS, false, null))
    }

    @Test fun explicitRouteAndPhoneModesRunOnPhone() {
        assertEquals(RunBackend.PHONE, runBackendFor(ExecutionMode.VPS_PERSISTENT, false, Route.QUESTION_ONLY))
        assertEquals(RunBackend.PHONE, runBackendFor(ExecutionMode.ZERO_VPS_ACTIONS, false, null))
    }
}
