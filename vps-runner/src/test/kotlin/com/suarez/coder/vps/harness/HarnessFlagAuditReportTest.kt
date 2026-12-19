package com.suarez.coder.vps.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessFlagAuditReportTest {
    private val allOff: (String) -> String? = { null }

    @Test
    fun `flags list is fixed and ordered`() {
        assertEquals(
            listOf(
                "TESSERA_TOOL_OUTPUT_BUDGET",
                "TESSERA_TOOL_ARGS_REPAIR",
                "TESSERA_SURGICAL_COMPILE_CARD",
                "TESSERA_FUZZY_PATCH",
                "TESSERA_HYPOTHESIS_RESET",
                "TESSERA_PREFIX_PINNING",
                "TESSERA_ATOMIC_MICRO_PLAN",
                "TESSERA_BEST_OF_N",
            ),
            HarnessFlagAuditReport.FLAGS,
        )
    }

    @Test
    fun `default all off`() {
        val snap = HarnessFlagAuditReport.snapshot(allOff)
        assertTrue(snap.enabledFlags.isEmpty())
        assertEquals(HarnessFlagAuditReport.FLAGS, snap.disabledFlags)
        assertEquals("000000000000", snap.fingerprint)
        assertEquals(HarnessFlagAuditReport.FlagSnapshot.EMPTY, snap)
    }

    @Test
    fun `blank and unknown values count as disabled`() {
        val env =
            mapOf(
                "TESSERA_TOOL_OUTPUT_BUDGET" to "",
                "TESSERA_TOOL_ARGS_REPAIR" to "   ",
                "TESSERA_SURGICAL_COMPILE_CARD" to "maybe",
                "TESSERA_FUZZY_PATCH" to "0",
                "TESSERA_HYPOTHESIS_RESET" to "off",
            )
        val snap = HarnessFlagAuditReport.snapshot { env[it] }
        assertTrue(snap.enabledFlags.isEmpty())
        assertEquals(HarnessFlagAuditReport.FLAGS, snap.disabledFlags)
    }

    @Test
    fun `selective on with truthy variants`() {
        val env =
            mapOf(
                "TESSERA_TOOL_OUTPUT_BUDGET" to "1",
                "TESSERA_TOOL_ARGS_REPAIR" to "TRUE",
                "TESSERA_SURGICAL_COMPILE_CARD" to " yes ",
                "TESSERA_FUZZY_PATCH" to "On",
            )
        val snap = HarnessFlagAuditReport.snapshot { env[it] }
        assertEquals(
            listOf(
                "TESSERA_TOOL_OUTPUT_BUDGET",
                "TESSERA_TOOL_ARGS_REPAIR",
                "TESSERA_SURGICAL_COMPILE_CARD",
                "TESSERA_FUZZY_PATCH",
            ),
            snap.enabledFlags,
        )
        assertEquals(
            listOf(
                "TESSERA_HYPOTHESIS_RESET",
                "TESSERA_PREFIX_PINNING",
                "TESSERA_ATOMIC_MICRO_PLAN",
                "TESSERA_BEST_OF_N",
            ),
            snap.disabledFlags,
        )
        assertEquals(12, snap.fingerprint.length)
        assertTrue(snap.fingerprint.all { it in "0123456789abcdef" })
    }

    @Test
    fun `fingerprint is stable and order independent of provider call order`() {
        val env =
            mapOf(
                "TESSERA_PREFIX_PINNING" to "true",
                "TESSERA_TOOL_OUTPUT_BUDGET" to "true",
            )
        val first = HarnessFlagAuditReport.snapshot { env[it] }
        val second = HarnessFlagAuditReport.snapshot { env[it] }
        assertEquals(first.fingerprint, second.fingerprint)
        // Enabled list always follows FLAGS order, not provider iteration order.
        assertEquals(
            listOf("TESSERA_TOOL_OUTPUT_BUDGET", "TESSERA_PREFIX_PINNING"),
            first.enabledFlags,
        )
        // Different enabled sets produce different fingerprints.
        val other = HarnessFlagAuditReport.snapshot { env[it] + ("TESSERA_FUZZY_PATCH" to "1") }
        assertNotEquals(first.fingerprint, other.fingerprint)
    }

    @Test
    fun `summary is one line, bounded, and names only flags`() {
        val env =
            mapOf(
                "TESSERA_TOOL_OUTPUT_BUDGET" to "1",
                "TESSERA_FUZZY_PATCH" to "yes",
                "TESSERA_BEST_OF_N" to "on",
            )
        val line = HarnessFlagAuditReport.summary { env[it] }
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))
        assertTrue(line.length <= 300)
        assertEquals(
            "flagAudit on=3/8 fp=${HarnessFlagAuditReport.snapshot {
                env[it]
            }.fingerprint} enabled=TESSERA_TOOL_OUTPUT_BUDGET,TESSERA_FUZZY_PATCH,TESSERA_BEST_OF_N",
            line,
        )
        // Environment values must never leak into the summary.
        assertFalse(line.contains("yes"))
        assertFalse(line.contains("=1"))
    }

    @Test
    fun `summary without enabled flags omits enabled list`() {
        val line = HarnessFlagAuditReport.summary(allOff)
        assertEquals("flagAudit on=0/8 fp=000000000000", line)
        assertFalse(line.contains("enabled="))
    }

    @Test
    fun `fail open when env provider throws`() {
        val snap = HarnessFlagAuditReport.snapshot { _: String -> throw IllegalStateException("boom") }
        assertEquals(HarnessFlagAuditReport.FlagSnapshot.EMPTY, snap)
        val line = HarnessFlagAuditReport.summary { _: String -> throw IllegalStateException("boom") }
        assertEquals("flagAudit on=0/8 fp=000000000000", line)
    }

    @Test
    fun `fail open on error throwable too`() {
        val snap = HarnessFlagAuditReport.snapshot { _: String -> throw AssertionError("fatal-ish") }
        assertEquals(HarnessFlagAuditReport.FlagSnapshot.EMPTY, snap)
    }
}
