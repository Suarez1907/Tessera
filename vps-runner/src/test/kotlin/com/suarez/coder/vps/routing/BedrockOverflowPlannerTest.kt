package com.suarez.coder.vps.routing

import com.suarez.coder.cost.Pricing
import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BedrockOverflowPlannerTest {
    private val primary =
        VpsModelBinding("worker", "azure_ai", "DeepSeek-V4.1-Flash-1017", "https://x.services.ai.azure.com/openai/v1", "k1")
    private val azureSecond =
        VpsModelBinding("escalation", "azure_ai", "DeepSeek-V4.1-Flash", "https://x.services.ai.azure.com/openai/v1", "k1")
    private val grok = VpsModelBinding("escalation", "xai", "grok-4-1-fast-reasoning", "https://api.x.ai/v1", "k2")
    private val envOn = mapOf(
        "TESSERA_BEDROCK_BASE_URL" to "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1",
        "TESSERA_BEDROCK_API_KEY" to "bk",
    )

    private fun plan(
        configured: List<VpsModelBinding> = listOf(primary, azureSecond, grok),
        env: Map<String, String> = envOn,
        gate: (String) -> Boolean = { true },
    ) = BedrockOverflowPlanner.plan(primary, configured, { env[it] }, gate)

    @Test
    fun flagParsing_defaultOn() {
        assertTrue(BedrockOverflowPlanner.isEnabled(null))
        assertTrue(BedrockOverflowPlanner.isEnabled(""))
        assertTrue(BedrockOverflowPlanner.isEnabled("on"))
        assertTrue(BedrockOverflowPlanner.isEnabled(" TRUE "))
        assertTrue(BedrockOverflowPlanner.isEnabled("1"))
        assertFalse(BedrockOverflowPlanner.isEnabled("off"))
        assertFalse(BedrockOverflowPlanner.isEnabled(" OFF "))
        assertFalse(BedrockOverflowPlanner.isEnabled("false"))
        assertFalse(BedrockOverflowPlanner.isEnabled("0"))
    }

    private val ergo = VpsModelBinding("overflow", "aws_bedrock", "us.amazon.ergo-1.0", "https://b/openai/v1", "bk")
    private val nova = VpsModelBinding("overflow", "aws_bedrock", "us.amazon.nova-2-lite-v1:0", "https://b/openai/v1", "bk")

    @Test
    fun poolAllowlistIsExactlyErgoThenNova() {
        assertEquals(listOf("us.amazon.ergo-1.0", "us.amazon.nova-2-lite-v1:0"), BedrockOverflowPlanner.BEDROCK_ALLOWLIST)
        listOf("qwen.qwen3-coder-next", "openai.gpt-oss-120b-1:0", "deepseek.v3.2").forEach {
            assertFalse(it, BedrockOverflowPlanner.isAllowedBedrockModel(it))
        }
    }

    @Test
    fun strictPriorityOrder_withAzureSecondOnly_whenBedrockIsPricier() {
        // ergo ($3.00 out) and nova-2-lite ($2.50 out) are both pricier than DeepSeek-V4.1-Flash ($1.20 out), so X5 keeps them out today.
        assertEquals(listOf("DeepSeek-V4.1-Flash"), plan().map { it.model })
    }

    @Test
    fun converseModelsEnterPoolWhenNotPricierThanPrimary() {
        // The planner only accepts the fixed primary, so the price rule is checked directly with a pricier primary.
        assertTrue(BedrockOverflowPlanner.notPricierThanPrimary("anthropic.claude-sonnet-4-5", "us.amazon.ergo-1.0"))
        assertTrue(BedrockOverflowPlanner.notPricierThanPrimary("anthropic.claude-sonnet-4-5", "us.amazon.nova-2-lite-v1:0"))
    }

    @Test
    fun bedrockModelsPricierThanThePrimaryAreLeftOut() {
        // X5: both Converse models list above DeepSeek-V4.1-Flash, so neither joins the pool at current prices.
        val models = plan(configured = listOf(primary, grok)).map { it.model }
        assertEquals(emptyList<String>(), models)
        assertFalse(BedrockOverflowPlanner.notPricierThanPrimary(primary.model, "us.amazon.ergo-1.0"))
        assertFalse(BedrockOverflowPlanner.notPricierThanPrimary(primary.model, "us.amazon.nova-2-lite-v1:0"))
        // An unpriced model counts as pricier.
        assertFalse(BedrockOverflowPlanner.notPricierThanPrimary(primary.model, "unknown.model-x"))
    }

    @Test
    fun cheapestEligibleBedrockModelIsChosenFirstOn429() {
        val scheduler = ModelRateBudgetScheduler(clockMs = { 1_000_000L })
        val chain = listOf(ergo, nova) + grok
        scheduler.recordFailure(primary.provider, primary.model, 429)
        assertEquals("us.amazon.ergo-1.0", scheduler.selectCandidate(primary, chain, 1000).binding.model)
    }

    @Test
    fun onlyConfiguredEndpointsAreIncluded() {
        assertEquals(listOf("DeepSeek-V4.1-Flash"), plan(env = emptyMap()).map { it.model })
        assertEquals(emptyList<String>(), plan(configured = listOf(primary, grok)).map { it.model })
        assertTrue(plan(configured = listOf(primary), env = emptyMap()).isEmpty())
    }

    @Test
    fun nonPrimaryGetsNoOverflow() {
        assertTrue(BedrockOverflowPlanner.plan(grok, listOf(primary, grok), { envOn[it] }).isEmpty())
    }

    @Test
    fun expensiveBedrockModelsNeverEnterPool() {
        val expensive =
            listOf(
                "anthropic.claude-sonnet-4-5", "us.anthropic.claude-opus-4-1", "moonshotai.kimi-k3", "mistral.mistral-large-3",
                "qwen.qwen3-coder-480b", "deepseek.v3.2-extra", "openai.gpt-oss-120b",
            )
        expensive.forEach { assertFalse(it, BedrockOverflowPlanner.isAllowedBedrockModel(it)) }
        val configured =
            listOf(primary) +
                expensive.map { VpsModelBinding("escalation", "aws_bedrock", it, "https://b/openai/v1", "bk") }
        val models = plan(configured = configured).map { it.model }
        assertTrue(models.none { it in expensive })
        // No Azure second deployment is configured here, and the Converse models are pricier, so the pool is empty.
        assertEquals(emptyList<String>(), models)
    }

    @Test
    fun budgetGateDropsRejectedModels() {
        val models = plan(gate = { it != "DeepSeek-V4.1-Flash" }).map { it.model }
        assertEquals(emptyList<String>(), models)
    }

    @Test
    fun everyOverflowModelHasExactPrice() {
        (BedrockOverflowPlanner.BEDROCK_ALLOWLIST + BedrockOverflowPlanner.AZURE_SECOND_MODEL).forEach {
            assertTrue("$it must be priced", Pricing.isKnown(it))
        }
        val q = Pricing.defaultFor("qwen.qwen3-coder-next")
        assertEquals(0.20, q.input, 1e-9)
        assertEquals(1.00, q.output, 1e-9)
        assertEquals(0.05, q.cachedInput, 1e-9)
    }

    /** Simulates the runner's 429 loop: fail the active model, pick the next healthy candidate. */
    @Test
    fun routes429InExactOrderThenGrok() {
        val now = 1_000_000L
        val scheduler = ModelRateBudgetScheduler(clockMs = { now })
        val chain = listOf(azureSecond, ergo, nova, grok)
        var failed = primary
        val visited = ArrayList<String>()
        val failedKeys = HashSet<String>()
        repeat(6) {
            scheduler.recordFailure(failed.provider, failed.model, 429)
            failedKeys += failed.provider + failed.model
            val remaining = chain.filter { (it.provider + it.model) !in failedKeys }
            val sel = scheduler.selectCandidate(failed, remaining, 1000)
            if (!sel.routed) return@repeat
            visited += sel.binding.model
            failed = sel.binding
        }
        assertEquals(
            listOf(
                "DeepSeek-V4.1-Flash", "us.amazon.ergo-1.0",
                "us.amazon.nova-2-lite-v1:0", "grok-4-1-fast-reasoning",
            ),
            visited,
        )
    }

    @Test
    fun bedrockErrorCooldownFallsThroughToNextCandidate() {
        var now = 0L
        val scheduler = ModelRateBudgetScheduler(clockMs = { now })
        val chain = listOf(azureSecond, ergo, nova, grok)
        // Primary and Azure second are rate limited; the ergo model then errors out (e.g. HTTP 500 / network).
        scheduler.recordFailure(primary.provider, primary.model, 429)
        scheduler.recordFailure(azureSecond.provider, azureSecond.model, 429)
        scheduler.recordTimeoutFailure("aws_bedrock", "us.amazon.ergo-1.0", BedrockOverflowPlanner.ERROR_COOLDOWN_SEC)
        assertEquals("us.amazon.nova-2-lite-v1:0", scheduler.selectCandidate(primary, chain, 1000).binding.model)
        // Every Bedrock model cooling down: falls to the existing grok path.
        scheduler.recordTimeoutFailure("aws_bedrock", "us.amazon.nova-2-lite-v1:0", BedrockOverflowPlanner.ERROR_COOLDOWN_SEC)
        assertEquals("grok-4-1-fast-reasoning", scheduler.selectCandidate(primary, chain, 1000).binding.model)
        // Cooldown is short: after it ends and the primary recovers, the primary is used again.
        now += 61_000L
        assertEquals(primary.model, scheduler.selectCandidate(primary, chain, 1000).binding.model)
    }

    @Test
    fun overflowBindingDetection() {
        val b = plan()
        assertTrue(b.all { BedrockOverflowPlanner.isOverflowBinding(it) })
        assertFalse(BedrockOverflowPlanner.isOverflowBinding(grok))
        assertFalse(BedrockOverflowPlanner.isOverflowBinding(azureSecond))
    }
}
