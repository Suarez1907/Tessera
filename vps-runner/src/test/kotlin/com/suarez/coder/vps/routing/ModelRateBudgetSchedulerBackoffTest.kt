package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRateBudgetSchedulerBackoffTest {
    private var nowMs = 1_000_000L

    private fun scheduler(jitterSample: Double = 0.0) =
        ModelRateBudgetScheduler(clockMs = { nowMs }, jitter = { jitterSample })

    private fun binding(
        provider: String,
        model: String,
        baseUrl: String = "https://$provider.test/v1",
    ): VpsModelBinding = VpsModelBinding(role = "worker", provider = provider, model = model, baseUrl = baseUrl, apiKey = "k")

    // --- exponential backoff on consecutive 429/5xx ---

    @Test
    fun first_failure_keeps_the_base_cooldown() {
        val s = scheduler()
        s.recordFailure("openai", "m", httpStatus = 503)
        assertEquals(20_000L, s.cooldownRemainingMs("openai", "m"))
    }

    @Test
    fun consecutive_5xx_failures_double_the_cooldown() {
        val s = scheduler(jitterSample = 0.0)
        val expected = listOf(20_000L, 40_000L, 80_000L, 160_000L)
        for (want in expected) {
            s.recordFailure("openai", "m", httpStatus = 503)
            assertEquals(want, s.cooldownRemainingMs("openai", "m"))
            nowMs += s.cooldownRemainingMs("openai", "m")
        }
    }

    @Test
    fun backoff_is_capped_at_five_minutes() {
        val s = scheduler(jitterSample = 0.0)
        repeat(12) {
            s.recordFailure("openai", "m", httpStatus = 429)
            nowMs += s.cooldownRemainingMs("openai", "m")
        }
        s.recordFailure("openai", "m", httpStatus = 429)
        assertTrue(s.cooldownRemainingMs("openai", "m") <= 300_000L)
        assertEquals(300_000L, s.cooldownRemainingMs("openai", "m"))
    }

    @Test
    fun server_retry_after_is_honored_as_sent_on_repeated_429() {
        val s = scheduler(jitterSample = 0.0)
        s.recordFailure("p", "m", httpStatus = 429, retryAfterSec = 10)
        nowMs += s.cooldownRemainingMs("p", "m")
        s.recordFailure("p", "m", httpStatus = 429, retryAfterSec = 10)
        assertEquals(10_000L, s.cooldownRemainingMs("p", "m"))
    }

    @Test
    fun jitter_trims_at_most_twenty_percent_of_the_backoff() {
        val full = scheduler(jitterSample = 0.0)
        val trimmed = scheduler(jitterSample = 1.0)
        full.recordFailure("p", "m", httpStatus = 503)
        trimmed.recordFailure("p", "m", httpStatus = 503)
        full.recordFailure("p", "m", httpStatus = 503)
        trimmed.recordFailure("p", "m", httpStatus = 503)

        val fullMs = full.cooldownRemainingMs("p", "m")
        val trimmedMs = trimmed.cooldownRemainingMs("p", "m")
        assertEquals(40_000L, fullMs)
        assertTrue(trimmedMs < fullMs)
        assertTrue(trimmedMs >= 32_000L)
    }

    @Test
    fun backoffSec_stays_within_bounds_for_any_jitter() {
        for (j in listOf(0.0, 0.25, 0.5, 0.99, 1.0, 5.0, -3.0)) {
            for (n in 1..20) {
                val v = scheduler().backoffSec(20L, n, j)
                assertTrue("n=$n j=$j v=$v", v in 1L..300L)
            }
        }
    }

    @Test
    fun successful_usage_resets_the_failure_streak() {
        val s = scheduler(jitterSample = 0.0)
        s.recordFailure("p", "m", httpStatus = 503)
        s.recordFailure("p", "m", httpStatus = 503)
        s.recordFailure("p", "m", httpStatus = 503)
        nowMs += 200_000L
        s.recordUsage("p", "m", inputTokens = 10, outputTokens = 10)
        s.recordFailure("p", "m", httpStatus = 503)
        assertEquals(20_000L, s.cooldownRemainingMs("p", "m"))
    }

    @Test
    fun timeouts_and_missing_models_do_not_grow_the_backoff() {
        val s = scheduler(jitterSample = 0.0)
        s.recordFailure("p", "m", httpStatus = 408)
        s.recordFailure("p", "m", httpStatus = 408)
        assertEquals(30_000L, s.cooldownRemainingMs("p", "m"))
    }

    // --- realistic defaults for active worker and overflow models ---

    @Test
    fun deepseek_flash_has_a_million_token_ceiling() {
        val s = scheduler()
        val b = binding("deepseek", "deepseek-v4.1-flash")
        s.recordUsage(b.provider, b.model, inputTokens = 800_000, outputTokens = 0)
        // 900K ceiling (90% of 1M): 800K used + 50K estimate fits.
        assertEquals(0L, s.waitMsBeforeCall(b, estimatedTokens = 50_000))
        assertTrue(s.waitMsBeforeCall(b, estimatedTokens = 150_000) > 0L)
    }

    @Test
    fun qwen_coder_next_is_paced_by_its_own_tpm_limit() {
        val s = scheduler()
        val b = binding("qwen", "qwen3-coder-next")
        s.recordUsage(b.provider, b.model, inputTokens = 280_000, outputTokens = 0)
        // 300K TPM -> 270K ceiling; 280K already used, so the next call must wait for the window to age out.
        assertTrue(s.waitMsBeforeCall(b, estimatedTokens = 30_000) > 0L)
    }

    @Test
    fun gpt_oss_120b_is_paced_by_its_own_rpm_limit() {
        val s = scheduler()
        val b = binding("openai", "openai.gpt-oss-120b-1:0")
        repeat(300) {
            s.recordUsage(b.provider, b.model, inputTokens = 1, outputTokens = 0)
            nowMs += 1L
        }
        assertTrue(s.waitMsBeforeCall(b, estimatedTokens = 1) > 0L)
    }

    @Test
    fun deepseek_v32_uses_its_own_limits_not_the_unknown_default() {
        val s = scheduler()
        val b = binding("deepseek", "deepseek.v3.2")
        s.recordUsage(b.provider, b.model, inputTokens = 480_000, outputTokens = 0)
        // 500K TPM -> 450K ceiling; the 100M unknown-model default would not pace this at all.
        assertTrue(s.waitMsBeforeCall(b, estimatedTokens = 30_000) > 0L)
    }

    // --- hasPromptCache (P34: false for every Bedrock-served binding) ---

    @Test
    fun hasPromptCache_is_false_for_bedrock_providers_and_endpoints() {
        val s = scheduler()
        assertFalse(s.hasPromptCache(binding("aws_bedrock", "qwen.qwen3-coder-next")))
        assertFalse(s.hasPromptCache(binding("bedrock", "deepseek.v3.2")))
        assertFalse(
            s.hasPromptCache(
                binding("custom", "openai.gpt-oss-120b-1:0", baseUrl = "https://bedrock-runtime.us-east-1.amazonaws.com/v1"),
            ),
        )
    }

    @Test
    fun hasPromptCache_is_true_for_non_bedrock_endpoints() {
        val s = scheduler()
        assertTrue(s.hasPromptCache(binding("deepseek", "deepseek-v4.1-flash")))
        assertTrue(s.hasPromptCache(binding("openrouter", "qwen/qwen3-coder-next")))
    }
}
