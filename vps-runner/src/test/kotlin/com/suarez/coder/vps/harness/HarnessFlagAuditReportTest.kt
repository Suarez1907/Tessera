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
    fun `unset env enables only the default-on tool output budget`() {
        val snap = HarnessFlagAuditReport.snapshot(allOff)
        assertEquals(listOf("TESSERA_TOOL_OUTPUT_BUDGET"), snap.enabledFlags)
        assertEquals(HarnessFlagAuditReport.FLAGS.drop(1), snap.disabledFlags)
        assertEquals(12, snap.fingerprint.length)
        assertNotEquals("000000000000", snap.fingerprint)
    }

    @Test
    fun `explicit off disables the default-on flag and blank or unknown values keep it on`() {
        val explicitOff = HarnessFlagAuditReport.snapshot { if (it == "TESSERA_TOOL_OUTPUT_BUDGET") "off" else null }
        assertTrue(explicitOff.enabledFlags.isEmpty())
        assertEquals(HarnessFlagAuditReport.FLAGS, explicitOff.disabledFlags)
        assertEquals("000000000000", explicitOff.fingerprint)

        val blank = HarnessFlagAuditReport.snapshot { if (it == "TESSERA_TOOL_OUTPUT_BUDGET") "" else null }
        assertEquals(listOf("TESSERA_TOOL_OUTPUT_BUDGET"), blank.enabledFlags)
    }

    @Test
    fun `blank and unknown values count as disabled for opt-in flags`() {
        val env =
            mapOf(
                "TESSERA_TOOL_OUTPUT_BUDGET" to "off",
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
    fun `summary without explicit enables lists only the default-on flag`() {
        val line = HarnessFlagAuditReport.summary(allOff)
        val fp = HarnessFlagAuditReport.snapshot(allOff).fingerprint
        assertEquals("flagAudit on=1/8 fp=$fp enabled=TESSERA_TOOL_OUTPUT_BUDGET", line)
        assertEquals("flagAudit on=0/8 fp=000000000000", HarnessFlagAuditReport.summary { "off" })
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
