package com.suarez.coder.vps.harness

import com.suarez.coder.vps.PromptPrefixPinningGuard
import com.suarez.coder.vps.resilience.HypothesisResetTracker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class HarnessWiringTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val compileError = "e: file:///w/B.kt:1:1 Unresolved reference: Ghost"
    private val failingBuild = "exit=1\n$compileError"
    private val notFound = IOException("patch_file: old_block bulunamadı (a.kt)")
    private val noWrite: (String, String) -> Unit = { _, _ -> throw AssertionError("write must not run") }

    private fun env(vararg pairs: Pair<String, String>): (String) -> String? {
        val map = pairs.toMap()
        return { name -> map[name] }
    }

    private val allOff: (String) -> String? = { null }

    // ---- (a) all flags OFF: baseline behavior preserved -------------------------------------------------

    @Test
    fun all_flags_off_leaves_build_output_untouched_and_calls_no_helper() {
        var cardCalls = 0
        var failureTextCalls = 0
        val wiring =
            HarnessWiring(
                envProvider = allOff,
                surgicalCard = { _, _, _ ->
                    cardCalls++
                    "CARD"
                },
            )
        repeat(3) {
            val out =
                wiring.afterBuildOutcome(failingBuild, "gradlew testDebugUnitTest", 1, failingBuild, tmp.root) {
                    failureTextCalls++
                    "FAIL"
                }
            assertEquals(failingBuild, out)
        }
        assertEquals("exit=0 ok", wiring.afterBuildOutcome("exit=0 ok", "gradlew test", 0, "", tmp.root) { "x" })
        assertEquals(0, cardCalls)
        assertEquals(0, failureTextCalls)
    }

    @Test
    fun all_flags_off_skips_fuzzy_matching_and_prefix_pinning() {
        val wiring =
            HarnessWiring(
                envProvider = allOff,
                fuzzyMatch = { _, _, _, _ -> throw AssertionError("fuzzy must not run") },
            )
        val out =
            wiring.fuzzyPatchFallback(
                path = "a.kt",
                oldBlock = "old",
                newBlock = "new",
                failure = notFound,
                read = { throw AssertionError("read must not run") },
                write = noWrite,
            )
        assertNull(out)
        assertNull(wiring.observePrefix(1, msg("SYSTEM")))
        assertNull(wiring.observePrefix(2, msg("SYSTEM CHANGED")))
    }

    @Test
    fun build_command_detection_selects_compiler_and_test_commands_only() {
        assertTrue(HarnessWiring.isBuildOrTestCommand("./gradlew :vps-runner:test"))
        assertTrue(HarnessWiring.isBuildOrTestCommand("cd app && gradle build"))
        assertTrue(HarnessWiring.isBuildOrTestCommand("kotlinc Main.kt"))
        assertTrue(HarnessWiring.isBuildOrTestCommand("javac A.java"))
        assertTrue(HarnessWiring.isBuildOrTestCommand("npm test"))
        assertFalse(HarnessWiring.isBuildOrTestCommand("ls -la"))
        assertFalse(HarnessWiring.isBuildOrTestCommand("cat gradlew.md"))
    }

    // ---- (b) each flag ON invokes its helper cleanly ----------------------------------------------------

    @Test
    fun surgical_flag_on_appends_card_only_for_failing_builds() {
        val rawSeen = mutableListOf<String>()
        val wiring =
            HarnessWiring(
                envProvider = env(SurgicalCompileErrorCard.ENV_FLAG to "on"),
                surgicalCard = { raw, _, _ ->
                    rawSeen += raw
                    "CARD"
                },
            )
        val out = wiring.afterBuildOutcome(failingBuild, "gradlew compileDebugKotlin", 1, failingBuild, tmp.root) { "unused" }
        assertEquals("$failingBuild\n\nCARD", out)
        assertEquals(listOf(failingBuild), rawSeen)

        val passing = wiring.afterBuildOutcome("exit=0 ok", "gradlew compileDebugKotlin", 0, "", tmp.root) { "unused" }
        assertEquals("exit=0 ok", passing)
        assertEquals(1, rawSeen.size)
    }

    @Test
    fun surgical_flag_on_with_real_card_adds_repair_card_for_unresolved_reference() {
        val wiring = HarnessWiring(envProvider = env(SurgicalCompileErrorCard.ENV_FLAG to "on"))
        val out = wiring.afterBuildOutcome(failingBuild, "gradlew compileDebugKotlin", 1, failingBuild, tmp.root) { "unused" }
        assertTrue(out.startsWith(failingBuild))
        assertTrue(out.contains("COMPILE ERROR REPAIR CARD"))
    }

    @Test
    fun hypothesis_flag_on_notes_second_identical_failure_without_aborting() {
        val wiring = HarnessWiring(envProvider = env(HypothesisResetTracker.ENV_FLAG to "on"))
        val first = wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { "FAIL: testFoo" }
        assertEquals(failingBuild, first)

        val second = wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { "FAIL: testFoo" }
        assertTrue(second.startsWith(failingBuild))
        assertTrue(second.contains("HYPOTHESIS RESET"))
    }

    @Test
    fun hypothesis_passing_run_breaks_the_failure_streak() {
        val wiring = HarnessWiring(envProvider = env(HypothesisResetTracker.ENV_FLAG to "on"))
        assertEquals(failingBuild, wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { "F" })
        assertEquals("exit=0", wiring.afterBuildOutcome("exit=0", "gradlew test", 0, "", tmp.root) { "F" })
        assertEquals(failingBuild, wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { "F" })
    }

    @Test
    fun fuzzy_flag_on_applies_unique_match_through_the_writer() {
        val written = mutableListOf<Pair<String, String>>()
        val wiring = HarnessWiring(envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"))
        val original = "fun x() {\n    val a = 1\n}\n"
        val out =
            wiring.fuzzyPatchFallback(
                path = "a.kt",
                oldBlock = "val a = 1",
                newBlock = "val b = 2",
                failure = notFound,
                read = { original },
                write = { p, c -> written += p to c },
            )
        assertEquals("patch_file OK: a.kt (fuzzy tier 1)", out)
        assertEquals(listOf("a.kt" to "fun x() {\n    val b = 2\n}\n"), written)
    }

    @Test
    fun fuzzy_flag_on_never_applies_ambiguous_or_missing_matches() {
        val wiring = HarnessWiring(envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"))
        val ambiguous = IOException("patch_file: old_block 2 kez geçiyor; benzersiz bağlam ekle (a.kt)")
        assertNull(
            wiring.fuzzyPatchFallback("a.kt", "x", "y", ambiguous, read = { throw AssertionError("not reached") }, write = noWrite),
        )

        val noMatch = HarnessWiring(envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"), fuzzyMatch = { _, _, _, _ -> FuzzyPatchMatcher.Result.NoMatch })
        assertNull(noMatch.fuzzyPatchFallback("a.kt", "x", "y", notFound, read = { "z" }, write = noWrite))

        val tie =
            HarnessWiring(
                envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"),
                fuzzyMatch = { _, _, _, _ -> FuzzyPatchMatcher.Result.AmbiguousMatch(2, 3) },
            )
        assertNull(tie.fuzzyPatchFallback("a.kt", "x", "y", notFound, read = { "z" }, write = noWrite))
    }

    @Test
    fun prefix_flag_on_pins_turn_one_and_reports_drift() {
        val wiring = HarnessWiring(envProvider = env(PromptPrefixPinningGuard.ENV_FLAG to "on"))
        val pinned = wiring.observePrefix(1, msg("SYSTEM PROMPT"))!!
        assertFalse(pinned.drifted)
        assertNotNull(pinned.expectedHash)
        assertEquals(pinned.expectedHash, pinned.actualHash)

        assertFalse(wiring.observePrefix(2, msg("SYSTEM PROMPT"))!!.drifted)

        val drift = wiring.observePrefix(3, msg("SYSTEM PROMPT CHANGED"))!!
        assertTrue(drift.drifted)
        assertNotNull(drift.suspectedCause)
    }

    @Test
    fun prefix_serialization_ignores_json_key_order_and_tool_order() {
        val wiring = HarnessWiring(envProvider = env(PromptPrefixPinningGuard.ENV_FLAG to "on"))
        val first =
            wiring.observePrefix(
                1,
                JSONObject().put("role", "system").put("content", "rules"),
                listOf(JSONObject().put("name", "read_file"), JSONObject().put("name", "patch_file")),
            )!!
        // Same content with the keys and tools registered in a different order must hash the same.
        val second =
            wiring.observePrefix(
                2,
                JSONObject().put("content", "rules").put("role", "system"),
                listOf(JSONObject().put("name", "patch_file"), JSONObject().put("name", "read_file")),
            )!!
        assertFalse(second.drifted)
        assertEquals(first.expectedHash, second.actualHash)
        assertFalse(second.volatileLeakDetected)
    }

    @Test
    fun prefix_with_timestamp_reports_volatile_leak() {
        val wiring = HarnessWiring(envProvider = env(PromptPrefixPinningGuard.ENV_FLAG to "on"))
        val pinned = wiring.observePrefix(1, msg("Run at 2024-05-01T12:34:56Z"))!!
        assertTrue(pinned.volatileLeakDetected)
    }

    private fun msg(content: String): JSONObject = JSONObject().put("role", "system").put("content", content)

    // ---- (c) injected exceptions fail open without aborting ---------------------------------------------

    @Test
    fun surgical_helper_exception_returns_original_output() {
        val wiring =
            HarnessWiring(
                envProvider = env(SurgicalCompileErrorCard.ENV_FLAG to "on"),
                surgicalCard = { _, _, _ -> throw IllegalStateException("boom") },
            )
        assertEquals(failingBuild, wiring.afterBuildOutcome(failingBuild, "gradlew compileDebugKotlin", 1, failingBuild, tmp.root) { "u" })
    }

    @Test
    fun failure_text_exception_returns_original_output() {
        val wiring = HarnessWiring(envProvider = env(HypothesisResetTracker.ENV_FLAG to "on"))
        assertEquals(
            failingBuild,
            wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { throw IllegalStateException("boom") },
        )
    }

    @Test
    fun fuzzy_helper_and_io_exceptions_fail_open() {
        val throwingMatcher =
            HarnessWiring(
                envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"),
                fuzzyMatch = { _, _, _, _ -> throw IllegalStateException("boom") },
            )
        assertNull(throwingMatcher.fuzzyPatchFallback("a.kt", "old", "new", notFound, read = { "old" }, write = noWrite))

        val wiring = HarnessWiring(envProvider = env(FuzzyPatchMatcher.ENV_FLAG to "on"))
        assertNull(wiring.fuzzyPatchFallback("a.kt", "old", "new", notFound, read = { throw IOException("read") }, write = noWrite))
        assertNull(
            wiring.fuzzyPatchFallback(
                "a.kt",
                "val a = 1",
                "val b = 2",
                notFound,
                read = { "val a = 1" },
                write = { _, _ -> throw IOException("shrink guard") },
            ),
        )
    }

    @Test
    fun throwing_env_provider_disables_every_helper() {
        val broken: (String) -> String? = { throw IllegalStateException("env") }
        val wiring =
            HarnessWiring(
                envProvider = broken,
                surgicalCard = { _, _, _ -> throw AssertionError("must not run") },
                fuzzyMatch = { _, _, _, _ -> throw AssertionError("must not run") },
            )
        assertEquals(failingBuild, wiring.afterBuildOutcome(failingBuild, "gradlew test", 1, failingBuild, tmp.root) { "F" })
        assertNull(wiring.fuzzyPatchFallback("a.kt", "old", "new", notFound, read = { "old" }, write = noWrite))
        assertNull(wiring.observePrefix(1, msg("SYSTEM")))
    }
}
