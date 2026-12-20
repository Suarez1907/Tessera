package com.suarez.coder.vps

import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class VpsB3E2FixesTest {
    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(role = role, provider = "test", model = model, baseUrl = "https://example.test/v1", apiKey = "k")

    private fun spec(vararg bindings: VpsModelBinding) =
        VpsJobSpec(
            repo = "r",
            baseBranch = "main",
            newBranch = "feat/x",
            prompt = "p",
            bindings = bindings.toList(),
        )

    private fun runner() = VpsWheelJobRunner(workspacesRoot = Files.createTempDirectory("b3").toFile())

    // ---- B3: planner falls to the worker before the architect

    @Test
    fun unboundPlannerUsesWorkerBeforeArchitectAndVerifier() {
        val roles =
            runner().resolveRoles(
                spec(binding("worker", "cheap-worker"), binding("architect", "grok-4.6"), binding("verifier", "ver")),
            )
        assertEquals("cheap-worker", roles.planner.model)
        assertEquals("cheap-worker", roles.outer.model)
        // The inner ring (verifier / worker fallback) keeps the stronger model.
        assertEquals("grok-4.6", roles.inner.model)
    }

    @Test
    fun boundPlannerStillWinsOverWorker() {
        val roles = runner().resolveRoles(spec(binding("planner", "plan-m"), binding("worker", "cheap-worker")))
        assertEquals("plan-m", roles.planner.model)
    }

    @Test
    fun unboundPlannerWithOnlyArchitectFallsToArchitect() {
        val roles = runner().resolveRoles(spec(binding("architect", "arch-m")))
        assertEquals("arch-m", roles.planner.model)
    }

    @Test
    fun lowTpmGrokModelsAreOrderedLastInFailoverChains() {
        val ordered =
            runner().lowTpmLast(
                listOf(binding("planner", "grok-4.6"), binding("worker", "deepseek-v4.1-flash"), binding("architect", "gpt-oss-120b")),
            )
        assertEquals(listOf("deepseek-v4.1-flash", "gpt-oss-120b", "grok-4.6"), ordered.map { it.model })
    }

    // ---- B2: TESSERA_RATE_LIMIT_<MODEL> override

    @Test
    fun envOverrideReadsTpmAndRpmForNormalisedModelName() {
        val env = mapOf("TESSERA_RATE_LIMIT_GPT_OSS_120B" to "123000:45")
        val scheduler = ModelRateBudgetScheduler(envProvider = { env[it] })
        val limits = scheduler.envLimitsFor("gpt-oss-120b")
        assertEquals(123_000L, limits!!.tpm)
        assertEquals(45L, limits.rpm)
    }

    @Test
    fun envOverrideWithoutRpmKeepsDefaultRpm() {
        val env = mapOf("TESSERA_RATE_LIMIT_ACME_MODEL_V2_X" to "500000")
        val scheduler = ModelRateBudgetScheduler(envProvider = { env[it] })
        val limits = scheduler.envLimitsFor("acme/model.v2:x")
        assertEquals(500_000L, limits!!.tpm)
        assertEquals(10_000L, limits.rpm)
    }

    @Test
    fun envOverrideAbsentOrMalformedReturnsNull() {
        val env = mapOf("TESSERA_RATE_LIMIT_BAD_MODEL" to "abc:10", "TESSERA_RATE_LIMIT_ZERO" to "0:10")
        val scheduler = ModelRateBudgetScheduler(envProvider = { env[it] })
        assertEquals(null, scheduler.envLimitsFor("bad-model"))
        assertEquals(null, scheduler.envLimitsFor("zero"))
        assertEquals(null, scheduler.envLimitsFor("unset-model"))
    }

    @Test
    fun envOverrideBeatsBuiltInTableForKnownModel() {
        // Built-in table: grok-4.6 is 50k TPM. The override raises it to 1M (90% ceiling 900k), so 700k used + 100k estimate fits.
        val env = mapOf("TESSERA_RATE_LIMIT_GROK_4_6" to "1000000:99")
        val scheduler = ModelRateBudgetScheduler(clockMs = { 1_000_000L }, envProvider = { env[it] })
        val primary = VpsModelBinding(role = "w", provider = "p", model = "grok-4.6", baseUrl = "https://x")
        val other = VpsModelBinding(role = "w", provider = "p", model = "other-model", baseUrl = "https://x")
        scheduler.recordUsage("p", "grok-4.6", inputTokens = 700_000L, outputTokens = 0L)
        val result = scheduler.selectCandidate(primary, listOf(other), estimatedTokens = 100_000)
        assertEquals(false, result.routed)
        assertEquals("grok-4.6", result.binding.model)
    }

    @Test
    fun unknownModelDefaultIsTwoMillionTpm() {
        val scheduler = ModelRateBudgetScheduler(clockMs = { 1_000_000L }, envProvider = { null })
        val primary = VpsModelBinding(role = "w", provider = "p", model = "never-seen-model", baseUrl = "https://x")
        val fallback = VpsModelBinding(role = "w", provider = "p", model = "another-unseen", baseUrl = "https://x")
        // 90% of 2M = 1.8M ceiling: 1.9M already used means the primary has no headroom.
        scheduler.recordUsage("p", "never-seen-model", inputTokens = 1_900_000L, outputTokens = 0L)
        val result = scheduler.selectCandidate(primary, listOf(fallback), estimatedTokens = 10_000)
        assertTrue(result.routed)
    }

    // ---- E2: run_gradle keeps errors on failure

    @Test
    fun gradleSuccessKeepsHeadOf2000Chars() {
        val compressed = "ok\n" + "x".repeat(5_000)
        val kept = VpsWheelJobRunner.gradleKeptOutput(0, compressed, "raw e: Foo.kt:1: boom")
        assertEquals(compressed.take(2_000), kept)
    }

    @Test
    fun gradleFailurePutsCompilerErrorsFirstWithinBudget() {
        val raw = "Downloading\ne: file:///src/Main.kt:3:9 Unresolved reference: world\nnoise line\n" + "y".repeat(8_000)
        val compressed = "BUILD FAILED\n" + "z".repeat(8_000)
        val kept = VpsWheelJobRunner.gradleKeptOutput(1, compressed, raw)
        assertTrue(kept.startsWith("e: file:///src/Main.kt:3:9"))
        assertTrue(kept.contains("Unresolved reference: world"))
        assertTrue(kept.contains("BUILD FAILED"))
        assertEquals(4_000, kept.length)
    }

    @Test
    fun gradleFailureKeepsAssertionLinesEvenWhenTailIsLong() {
        val raw = "java.lang.AssertionError: expected 2 but was 1\n" + "z".repeat(10_000)
        val compressed = "tail\n" + "q".repeat(10_000)
        val kept = VpsWheelJobRunner.gradleKeptOutput(1, compressed, raw)
        assertTrue(kept.contains("AssertionError: expected 2 but was 1"))
        assertTrue(kept.length <= 4_000)
    }
}
