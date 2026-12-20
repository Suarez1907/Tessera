package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptPrefixPinningGuardTest {
    private val systemPrompt = "You are Tessera. Follow the repo rules."
    private val toolSchemas =
        listOf(
            """{"name":"read_file","description":"Read a file"}""",
            """{"name":"apply_patch","description":"Apply a patch"}""",
        )

    private fun guardWith(vararg flags: Pair<String, String>): PrefixPinningSession = PrefixPinningSession { flags.toMap() }

    private fun enabledGuard(): PrefixPinningSession = guardWith(PromptPrefixPinningGuard.ENV_FLAG to "on")

    // --- env flag ---

    @Test
    fun flag_defaults_off() {
        assertFalse(PromptPrefixPinningGuard.isEnabled(emptyMap()))
        assertFalse(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to "off")))
        assertFalse(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to "true")))
        assertFalse(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to "")))
    }

    @Test
    fun flag_on_is_case_insensitive_and_trimmed() {
        assertTrue(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to "on")))
        assertTrue(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to "ON")))
        assertTrue(PromptPrefixPinningGuard.isEnabled(mapOf(PromptPrefixPinningGuard.ENV_FLAG to " on ")))
    }

    @Test
    fun guard_disabled_returns_noop_reports() {
        val guard = guardWith()
        assertFalse(guard.enabled)
        val first = guard.observe(1, systemPrompt, toolSchemas)
        assertFalse(first.drifted)
        assertNull(first.expectedHash)
        assertNull(first.actualHash)
        assertEquals("flag_off", first.suspectedCause)
        // Even a mutated prefix must not drift while the flag is off.
        val second = guard.observe(2, systemPrompt + " MUTATED", toolSchemas)
        assertFalse(second.drifted)
    }

    // --- fingerprint stability ---

    @Test
    fun fingerprint_is_stable_for_identical_input() {
        val a = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
        val b = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
        assertEquals(a, b)
        assertEquals(64, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
    }

    @Test
    fun fingerprint_ignores_tool_schema_order() {
        val a = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
        val b = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas.reversed())
        assertEquals(a, b)
    }

    @Test
    fun fingerprint_changes_when_system_prompt_changes() {
        val a = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
        val b = PromptPrefixPinningGuard.fingerprint(systemPrompt + " extra rule", toolSchemas)
        assertNotEquals(a, b)
    }

    @Test
    fun fingerprint_changes_when_tool_schema_changes() {
        val a = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
        val b = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas + """{"name":"rg_search"}""")
        assertNotEquals(a, b)
    }

    // --- canonicalizePrefix / volatile stripping ---

    @Test
    fun canonicalize_strips_iso_timestamps() {
        val volatile = "Run at 2024-05-01T12:34:56Z now."
        val stripped = PromptPrefixPinningGuard.stripVolatile(volatile)
        assertFalse(stripped.contains("2024-05-01"))
        assertFalse(stripped.contains("12:34:56"))
    }

    @Test
    fun canonicalize_strips_epoch_timestamps() {
        val stripped = PromptPrefixPinningGuard.stripVolatile("ts=1714560000000 end")
        assertFalse(stripped.contains("1714560000000"))
    }

    @Test
    fun canonicalize_strips_turn_and_step_counters() {
        val stripped = PromptPrefixPinningGuard.stripVolatile("turn 3 of 40, step 7, iteration 9")
        assertFalse(stripped.contains("turn 3"))
        assertFalse(stripped.contains("step 7"))
        assertFalse(stripped.contains("iteration 9"))
    }

    @Test
    fun canonicalize_prefix_keeps_volatile_values_visible_to_the_hash() {
        val base = PromptPrefixPinningGuard.canonicalizePrefix(systemPrompt, toolSchemas)
        val withTimestamp =
            PromptPrefixPinningGuard.canonicalizePrefix(
                "$systemPrompt Run at 2024-05-01T12:34:56Z",
                toolSchemas,
            )
        val withTurn =
            PromptPrefixPinningGuard.canonicalizePrefix(
                "$systemPrompt turn 5",
                toolSchemas,
            )
        assertTrue(withTimestamp.contains("2024-05-01T12:34:56Z"))
        assertTrue(withTurn.contains("turn 5"))
        assertNotEquals(base, withTimestamp)
        assertNotEquals(base, withTurn)
    }

    @Test
    fun containsVolatilePattern_detects_timestamps_and_counters_only() {
        assertTrue(PromptPrefixPinningGuard.containsVolatilePattern("at 2024-05-01T12:34:56Z"))
        assertTrue(PromptPrefixPinningGuard.containsVolatilePattern("turn 3 of 40"))
        assertTrue(PromptPrefixPinningGuard.containsVolatilePattern("step 7"))
        assertFalse(PromptPrefixPinningGuard.containsVolatilePattern(systemPrompt))
    }

    @Test
    fun canonicalize_prefix_moves_dynamic_context_to_tail() {
        val out = PromptPrefixPinningGuard.canonicalizePrefix(systemPrompt, toolSchemas, "turn=3 workspace dirty")
        val marker = out.indexOf("--- dynamic turn context (tail) ---")
        assertTrue(marker > 0)
        assertTrue(out.endsWith("turn=3 workspace dirty"))
        // The dynamic context must not leak into the static part.
        assertTrue(out.substring(0, marker).contains(systemPrompt))
        assertFalse(out.substring(0, marker).contains("workspace dirty"))
    }

    @Test
    fun canonicalize_prefix_blank_dynamic_context_is_ignored() {
        val out = PromptPrefixPinningGuard.canonicalizePrefix(systemPrompt, toolSchemas, "   ")
        assertFalse(out.contains("dynamic turn context"))
    }

    // --- per-job drift detection ---

    @Test
    fun turn_one_pins_fingerprint_and_reports_no_drift() {
        val guard = enabledGuard()
        val report = guard.observe(1, systemPrompt, toolSchemas)
        assertFalse(report.drifted)
        assertEquals(1, report.turn)
        assertEquals(report.expectedHash, report.actualHash)
        assertNull(report.suspectedCause)
    }

    @Test
    fun identical_prefix_on_later_turns_does_not_drift() {
        val guard = enabledGuard()
        guard.observe(1, systemPrompt, toolSchemas)
        val report = guard.observe(2, systemPrompt, toolSchemas.reversed())
        assertFalse(report.drifted)
        assertEquals(2, report.turn)
    }

    @Test
    fun mutated_system_prompt_drifts_with_cause() {
        val guard = enabledGuard()
        guard.observe(1, systemPrompt, toolSchemas)
        val report = guard.observe(3, systemPrompt + " injected rule", toolSchemas)
        assertTrue(report.drifted)
        assertEquals(3, report.turn)
        assertNotEquals(report.expectedHash, report.actualHash)
        assertTrue(report.suspectedCause!!.contains("mutated"))
    }

    @Test
    fun mutated_tool_schema_drifts() {
        val guard = enabledGuard()
        guard.observe(1, systemPrompt, toolSchemas)
        val report = guard.observe(2, systemPrompt, toolSchemas + """{"name":"evil"}""")
        assertTrue(report.drifted)
    }

    @Test
    fun volatile_values_in_static_prefix_drift_and_flag_leak() {
        val guard = enabledGuard()
        guard.observe(1, systemPrompt, toolSchemas)
        val report = guard.observe(2, "$systemPrompt turn 2 at 2024-05-01T13:00:00Z", toolSchemas)
        assertTrue(report.drifted)
        assertTrue(report.volatileLeakDetected)
        assertTrue(report.suspectedCause!!.contains("volatile"))
    }

    @Test
    fun clean_prefix_reports_no_volatile_leak() {
        val guard = enabledGuard()
        val pinned = guard.observe(1, systemPrompt, toolSchemas)
        assertFalse(pinned.volatileLeakDetected)
        val later = guard.observe(2, systemPrompt, toolSchemas)
        assertFalse(later.volatileLeakDetected)
    }

    @Test
    fun turn_one_with_leak_is_flagged_without_drift() {
        val guard = enabledGuard()
        val pinned = guard.observe(1, "$systemPrompt step 1", toolSchemas)
        assertFalse(pinned.drifted)
        assertTrue(pinned.volatileLeakDetected)
    }

    @Test
    fun reset_allows_repinning() {
        val guard = enabledGuard()
        guard.observe(1, systemPrompt, toolSchemas)
        guard.reset()
        val report = guard.observe(1, "brand new prompt", toolSchemas)
        assertFalse(report.drifted)
        assertEquals(report.expectedHash, report.actualHash)
    }

    // --- fail-open fallbacks ---

    @Test
    fun env_provider_throwing_is_fail_open() {
        val guard = PrefixPinningSession { throw IllegalStateException("boom") }
        assertFalse(guard.enabled)
        val report = guard.observe(1, systemPrompt, toolSchemas)
        assertFalse(report.drifted)
        assertEquals("flag_off", report.suspectedCause)
    }

    @Test
    fun observe_with_null_schemas_is_fail_open() {
        val guard = enabledGuard()

        // A null element in the list must not abort the job; the guard catches and returns a no-op.
        @Suppress("UNCHECKED_CAST")
        val schemas = listOf("""{"name":"a"}""", null) as List<String>
        val report = guard.observe(1, systemPrompt, schemas)
        assertFalse(report.drifted)
        assertEquals("guard_error:NullPointerException", report.suspectedCause)
    }

    @Test
    fun no_op_report_defaults_are_safe() {
        val report = PromptPrefixPinningGuard.PrefixDriftReport.noOp()
        assertFalse(report.drifted)
        assertEquals(0, report.turn)
        assertNull(report.expectedHash)
        assertNull(report.actualHash)
    }
}
