package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsSpinBreakerTest {
    private fun spec(json: String): VpsJobSpec =
        VpsJobSpec.fromJson(
            JSONObject(json),
            jobId = "job-spin1",
            envProvider = { null },
        )

    @Test
    fun `defaults enforce with clamped threshold`() {
        val s = spec("""{"repo":"o/r","baseBranch":"main","prompt":"x"}""")
        // P1-14: SpinBreaker enforces unless a client turns it off explicitly.
        assertTrue(s.spinBreakerEnforce)
        assertEquals(3, s.clampedSpinBreakerThreshold())
        assertEquals(2, s.clampedSpinBreakerMaxHandoffs())
        assertFalse(s.allowAutoMerge)
    }

    @Test
    fun `enforce flag and clamps parse from json`() {
        val s =
            spec(
                """{"repo":"o/r","baseBranch":"main","prompt":"x",""" +
                    """"spinBreakerEnforce":true,"spinBreakerThreshold":99,"spinBreakerMaxHandoffs":-1}""",
            )
        assertTrue(s.spinBreakerEnforce)
        assertEquals(6, s.clampedSpinBreakerThreshold())
        assertEquals(0, s.clampedSpinBreakerMaxHandoffs())
    }

    @Test
    fun `l1RecentTurns defaults to three and is clamped`() {
        assertEquals(3, spec("""{"repo":"o/r","baseBranch":"main","prompt":"x"}""").l1RecentTurns)
        assertEquals(8, spec("""{"repo":"o/r","baseBranch":"main","prompt":"x","l1RecentTurns":40}""").l1RecentTurns)
        assertEquals(2, spec("""{"repo":"o/r","baseBranch":"main","prompt":"x","l1RecentTurns":0}""").l1RecentTurns)
    }

    @Test
    fun `parseFailingTests extracts failed test names`() {
        val out =
            """
            com.example.FooTest > bar FAILED
            com.example.FooTest > baz FAILED
            10 tests completed, 2 failed
            """.trimIndent()
        assertEquals(
            listOf("com.example.FooTest"),
            VpsWheelJobRunner.parseFailingTests(out),
        )
    }

    @Test
    fun `parseErrorCount reads gradle summary`() {
        assertEquals(2, VpsWheelJobRunner.parseErrorCount("10 tests completed, 2 failed"))
        assertEquals(3, VpsWheelJobRunner.parseErrorCount("3 errors occurred"))
        assertEquals(null, VpsWheelJobRunner.parseErrorCount("all good"))
    }

    @Test
    fun `an explicit false still gives shadow mode`() {
        val s = spec("""{"repo":"o/r","baseBranch":"main","prompt":"x","spinBreakerEnforce":false}""")
        assertFalse(s.spinBreakerEnforce)
    }
}
