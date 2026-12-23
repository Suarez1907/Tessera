package com.suarez.coder.vps.routing

import com.suarez.coder.llm.ModelPresetRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmRequestParamsTest {
    // ---- B7: output cap key per model ----

    @Test
    fun reasoningFamiliesGetMaxCompletionTokensAndOthersGetMaxTokens() {
        for (model in listOf("gpt-5", "gpt-5.4", "openai/gpt-5-mini", "o1", "o3-mini", "o4-mini")) {
            val payload = JSONObject()
            LlmRequestParams.putOutputCap(payload, model, "worker")
            assertTrue("$model must send max_completion_tokens", payload.has("max_completion_tokens"))
            assertFalse("$model must not send max_tokens", payload.has("max_tokens"))
        }
        for (model in listOf("deepseek/deepseek-v4.1-flash", "qwen/qwen3-coder-next", "anthropic/claude-sonnet-4.6")) {
            val payload = JSONObject()
            LlmRequestParams.putOutputCap(payload, model, "worker")
            assertTrue("$model must send max_tokens", payload.has("max_tokens"))
            assertFalse("$model must not send max_completion_tokens", payload.has("max_completion_tokens"))
        }
    }

    @Test
    fun rolesThatWriteCodeGet8192AndReviewRolesGet4096() {
        // A preset this large never clamps the role cap.
        val model = "anthropic/claude-opus-4.6"
        assertTrue(ModelPresetRegistry.resolve(model).maxOutputTokens >= 8_192)
        for (role in listOf("worker", "implementer", "agent", "default")) {
            val p = JSONObject().also { LlmRequestParams.putOutputCap(it, model, role) }
            assertEquals(role, 8_192, p.getInt("max_tokens"))
        }
        for (role in listOf("planner", "architect", "critic", "verifier")) {
            val p = JSONObject().also { LlmRequestParams.putOutputCap(it, model, role) }
            assertEquals(role, 4_096, p.getInt("max_tokens"))
        }
    }

    @Test
    fun aRequestedCapReplacesTheRoleCapUpToThePresetMaximum() {
        val model = "anthropic/claude-opus-4.6"
        val limit = ModelPresetRegistry.resolve(model).maxOutputTokens
        assertEquals(minOf(16_384, limit), LlmRequestParams.outputCapFor(model, "critic", requested = 16_384))
        assertEquals(limit, LlmRequestParams.outputCapFor(model, "worker", requested = Int.MAX_VALUE))
    }

    @Test
    fun outputCapNeverExceedsThePresetMaximum() {
        for (model in listOf("gpt-5", "deepseek/deepseek-v4.1-flash", "qwen/qwen3-coder-next", "some-unknown-model-xyz")) {
            val limit = ModelPresetRegistry.resolve(model).maxOutputTokens
            val p = JSONObject().also { LlmRequestParams.putOutputCap(it, model, "worker") }
            val key = ModelPresetRegistry.maxOutputParamName(model)
            assertTrue("$model cap ${p.getInt(key)} > preset $limit", p.getInt(key) <= limit)
            assertTrue(p.getInt(key) > 0)
        }
    }

    // ---- B7: temperature per model and role ----

    @Test
    fun openWeightModelsKeepTheSamplingOfTheirServer() {
        for (model in listOf("Qwen4-35B-A3B", "deepseek/deepseek-v4.1-flash", "DeepSeek-V4.1-Flash-1017", "Kimi-K2.7-Code", "zai.glm-4.7-flash", "openai.gpt-oss-120b-1:0", "qwen.qwen3-coder-next")) {
            assertTrue(model, LlmRequestParams.usesVendorSampling(model))
            assertNull(model, LlmRequestParams.temperatureFor("worker", model))
            assertNull(model, LlmRequestParams.temperatureFor("architect", model))
        }
        assertFalse(LlmRequestParams.usesVendorSampling("us.amazon.ergo-1.0"))
        assertFalse(LlmRequestParams.usesVendorSampling("us.amazon.nova-2-lite-v1:0"))
    }

    @Test
    fun temperatureIsWorker02AndPlannerArchitect03() {
        val model = "mistral-large-4"
        assertEquals(0.2, LlmRequestParams.temperatureFor("worker", model)!!, 0.0)
        assertEquals(0.3, LlmRequestParams.temperatureFor("planner", model)!!, 0.0)
        assertEquals(0.3, LlmRequestParams.temperatureFor("architect", model)!!, 0.0)
    }

    @Test
    fun temperatureIsOmittedForModelsThatRejectIt() {
        for (model in listOf("grok-4", "grok-4-fast", "x-ai/grok-4.1", "o1", "o3", "o4-mini", "gpt-5", "gpt-5.4-mini")) {
            assertTrue("$model must be flagged", LlmRequestParams.rejectsTemperature(model))
            assertNull("$model must not get temperature", LlmRequestParams.temperatureFor("worker", model))
        }
        assertFalse(LlmRequestParams.rejectsTemperature("deepseek/deepseek-v4.1-flash"))
        assertFalse(LlmRequestParams.rejectsTemperature("grok-3"))
    }

    @Test
    fun temperatureFollowsThePresetFlag() {
        // A preset that says supportsTemperature = false must not get a temperature, whatever the role.
        val model = "anthropic/claude-opus-4.6"
        assertFalse(ModelPresetRegistry.resolve(model).supportsTemperature)
        assertNull(LlmRequestParams.temperatureFor("worker", model))
    }

    // ---- B8a: effort mapping ----

    @Test
    fun xhighMapsToHighUnlessTheModelIsKnownToAcceptIt() {
        assertEquals("high", LlmRequestParams.mapEffort("gpt-5", "xhigh"))
        assertEquals("high", LlmRequestParams.mapEffort("deepseek/deepseek-v4.1-flash", "XHIGH"))
        assertFalse(LlmRequestParams.acceptsXhigh("gpt-5"))
    }

    @Test
    fun otherEffortValuesPassThroughNormalized() {
        assertEquals("low", LlmRequestParams.mapEffort("gpt-5", " Low "))
        assertEquals("medium", LlmRequestParams.mapEffort("gpt-5", "medium"))
        assertEquals("high", LlmRequestParams.mapEffort("gpt-5", "high"))
    }

    @Test
    fun lowerEffortWalksTheLadderAndStopsAtLow() {
        assertEquals("high", LlmRequestParams.lowerEffort("xhigh"))
        assertEquals("medium", LlmRequestParams.lowerEffort("high"))
        assertEquals("low", LlmRequestParams.lowerEffort("medium"))
        assertNull(LlmRequestParams.lowerEffort("low"))
        assertNull(LlmRequestParams.lowerEffort("minimal"))
    }

    // ---- B8b: invalid value vs unknown parameter ----

    @Test
    fun unknownParameterIsClassifiedAsUnknown() {
        val d = LlmRequestParams.diagnose400("""{"error":{"message":"Unsupported parameter: 'reasoning_effort' is not supported"}}""")
        assertEquals(listOf("reasoning_effort"), d.unknownParams)
        assertTrue(d.invalidValueParams.isEmpty())
    }

    @Test
    fun rejectedValueIsClassifiedAsInvalidValueNotUnknown() {
        val d =
            LlmRequestParams.diagnose400(
                """{"error":{"message":"Unsupported value: 'xhigh' is not supported for reasoning_effort with this model."}}""",
            )
        assertEquals(listOf("reasoning_effort"), d.invalidValueParams)
        assertTrue("a rejected value must never be cached as unsupported", d.unknownParams.isEmpty())
    }

    @Test
    fun aRejectedEffortIsRecognizedInPlainWordsToo() {
        val d = LlmRequestParams.diagnose400("""{"error":{"message":"Unexpected reasoning effort high. Supported types are xhigh (default), medium, and low."}}""")
        assertEquals(listOf("reasoning_effort"), d.invalidValueParams)
        assertTrue(d.unknownParams.isEmpty())
    }

    @Test
    fun unrelatedBodyClassifiesNothing() {
        val d = LlmRequestParams.diagnose400("""{"error":{"message":"Invalid messages array"}}""")
        assertTrue(d.unknownParams.isEmpty())
        assertTrue(d.invalidValueParams.isEmpty())
    }

    // ---- B5: uncached-turn cap ----

    @Test
    fun twoUncachedTurnsInARowBlockTheThird() {
        val cap = UncachedTurnCap()
        assertFalse(cap.isBlocked("job-1"))
        cap.record("job-1", cached = false)
        assertFalse(cap.isBlocked("job-1"))
        cap.record("job-1", cached = false)
        assertTrue(cap.isBlocked("job-1"))
    }

    @Test
    fun cachedTurnResetsTheStreak() {
        val cap = UncachedTurnCap()
        cap.record("job-1", cached = false)
        cap.record("job-1", cached = false)
        cap.record("job-1", cached = true)
        assertFalse(cap.isBlocked("job-1"))
        assertEquals(0, cap.streak("job-1"))
    }

    @Test
    fun streaksAreIndependentPerJob() {
        val cap = UncachedTurnCap()
        cap.record("job-1", cached = false)
        cap.record("job-1", cached = false)
        assertTrue(cap.isBlocked("job-1"))
        assertFalse(cap.isBlocked("job-2"))
    }

    @Test
    fun waitIsThePrimaryCooldownCappedAt60Seconds() {
        val cap = UncachedTurnCap()
        assertEquals(0L, cap.waitMs(0L))
        assertEquals(12_000L, cap.waitMs(12_000L))
        assertEquals(60_000L, cap.waitMs(300_000L))
        assertEquals(0L, cap.waitMs(-5L))
    }
}
