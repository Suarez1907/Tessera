package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ToolCallLoopGuardPerJobTest {
    @Test
    fun `runner holds no shared ToolCallLoopGuard field`() {
        val shared =
            VpsWheelJobRunner::class.java.declaredFields
                .filter { ToolCallLoopGuard::class.java.isAssignableFrom(it.type) }
        assertEquals("loop guard must be created per job, not stored on the runner", emptyList<Any>(), shared)
    }

    @Test
    fun `two jobs with their own guards do not share loop counts`() {
        val args = JSONObject().put("path", "A.kt")
        val jobA = ToolCallLoopGuard()
        val jobB = ToolCallLoopGuard()

        assertNull(jobA.check("read_file", args))
        assertNull(jobA.check("read_file", args))
        assertEquals(ToolCallLoopGuard.READ_LOOP_BREAKER_WARNING, jobA.check("read_file", args))

        // A second job issuing the same call starts from zero.
        assertNull(jobB.check("read_file", args))
        assertNull(jobB.check("read_file", args))
        assertFalse(jobB.check("read_file", args) == null)
    }
}
