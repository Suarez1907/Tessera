package com.suarez.coder.llm

import com.suarez.coder.wheel.ThinkingEffort
import com.suarez.coder.wheel.WheelGearAndThinkingController
import com.suarez.coder.wheel.WheelNode
import com.suarez.coder.wheel.WheelRing
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Gemini4ClampEdgeCasesTest {

    @Test
    fun modelDetection_handlesPrefixesTagsCaseAndNegativeBoundaryNames() {
        val positiveCarbonVariants = listOf(
            "gemini-4-carbon",
            "  GEMINI-4-CARBON  ",
            "models/gemini-4-carbon",
            "google/gemini-4-carbon:latest",
            "models/google/gemini-4-carbon-exp:v2",
            "gemini-4-carbon-preview",
            "gemini-4-carbon.1",
        )
        for (model in positiveCarbonVariants) {
            assertTrue("Expected isGemini4=true for '$model'", GeminiClient.isGemini4(model))
            assertTrue("Expected isGemini4Carbon=true for '$model'", GeminiClient.isGemini4Carbon(model))
        }

        val nonCarbonGemini4Variants = listOf(
            "gemini-4",
            "gemini-4.0",
            "gemini-4-neon",
            "gemini-4-hydrogen",
            "models/gemini-4-neon:latest",
            // Must not falsely match as carbon because no '-' or '.' boundary after "carbon"
            "gemini-4-carbonated",
        )
        for (model in nonCarbonGemini4Variants) {
            assertTrue("Expected isGemini4=true for '$model'", GeminiClient.isGemini4(model))
            assertFalse("Expected isGemini4Carbon=false for '$model'", GeminiClient.isGemini4Carbon(model))
        }

        val nonGemini4Variants = listOf(
            "gemini-3.8-flash",
            "gemini-2.5-pro",
            "gemini-40-carbon",
            "qwen4-max",
            "",
        )
        for (model in nonGemini4Variants) {
            assertFalse("Expected isGemini4=false for '$model'", GeminiClient.isGemini4(model))
            assertFalse("Expected isGemini4Carbon=false for '$model'", GeminiClient.isGemini4Carbon(model))
        }
    }

    @Test
    fun normalizeGemini4ThinkingLevel_clampsAllXhighAliasesToHighOnlyForCarbon() {
        val xhighAliases = listOf(
            "xhigh",
            " XHIGH ",
            "extra",
            "EXTRA",
            "extra_high",
            "EXTRA_HIGH",
            "extra-high",
            "max",
            "  MAX  ",
        )
        val carbonModels = listOf(
            "gemini-4-carbon",
            "models/gemini-4-carbon",
            "google/gemini-4-carbon-preview:latest",
            "gemini-4-carbon.2",
        )
        for (model in carbonModels) {
            for (raw in xhighAliases) {
                assertEquals(
                    "Model '$model' must clamp '$raw' to 'high'",
                    "high",
                    GeminiClient.normalizeGemini4ThinkingLevel(model, raw),
                )
            }
            // Non-xhigh valid levels remain intact
            assertEquals("low", GeminiClient.normalizeGemini4ThinkingLevel(model, "low"))
            assertEquals("medium", GeminiClient.normalizeGemini4ThinkingLevel(model, "MEDIUM"))
            assertEquals("high", GeminiClient.normalizeGemini4ThinkingLevel(model, "high"))
        }

        // Non-carbon Gemini 4 models preserve xhigh
        for (model in listOf("gemini-4-neon", "gemini-4-hydrogen", "models/gemini-4-neon:latest")) {
            for (raw in xhighAliases) {
                assertEquals(
                    "Model '$model' must keep '$raw' as 'xhigh'",
                    "xhigh",
                    GeminiClient.normalizeGemini4ThinkingLevel(model, raw),
                )
            }
        }
    }

    @Test
    fun normalizeGemini4ThinkingLevel_upgradesMinimalNoneOffAndBlankToLow() {
        val suppressedInputs = listOf("", "   ", "minimal", "MINIMAL", "none", "NONE", "off", "OFF")
        for (model in listOf("gemini-4-carbon", "gemini-4-neon", "gemini-4-hydrogen")) {
            for (raw in suppressedInputs) {
                assertEquals(
                    "Model '$model' must floor '$raw' to 'low'",
                    "low",
                    GeminiClient.normalizeGemini4ThinkingLevel(model, raw),
                )
            }
        }
    }

    @Test
    fun thinkingConfig_carbonEdgeCasesWithMinimalBlankAndNull() {
        val carbon = GeminiClient("test-key", "google/gemini-4-carbon:latest")

        // minimal=true always overrides level (even xhigh) to "low", never "minimal"
        assertEquals("low", carbon.thinkingConfig(level = "xhigh", minimal = true)?.getString("thinkingLevel"))
        assertEquals("low", carbon.thinkingConfig(level = null, minimal = true)?.getString("thinkingLevel"))

        // minimal=false with null or blank returns null
        assertNull(carbon.thinkingConfig(level = null, minimal = false))
        assertNull(carbon.thinkingConfig(level = "   ", minimal = false))

        // minimal=false with xhigh/max clamps to "high"
        assertEquals("high", carbon.thinkingConfig(level = "xhigh", minimal = false)?.getString("thinkingLevel"))
        assertEquals("high", carbon.thinkingConfig(level = "max", minimal = false)?.getString("thinkingLevel"))
    }

    @Test
    fun sanitizeGemini4GenerationConfig_cleansTemperatureBudgetsAndSnakeCaseThinkingLevel() {
        // Case 1: snake_case thinking_level = "max" on carbon -> rewritten to camelCase "high", temperature & budgets removed
        val genSnake = JSONObject()
            .put("temperature", 0.0)
            .put("topP", 0.92)
            .put("maxOutputTokens", 32_768)
            .put("thinkingBudget", 2048)
            .put("thinking_budget", 4096)
            .put(
                "thinkingConfig",
                JSONObject()
                    .put("thinking_level", "max")
                    .put("thinkingBudget", 1024)
                    .put("thinking_budget", 512)
                    .put("includeThoughts", true),
            )

        GeminiClient.sanitizeGemini4GenerationConfig("models/gemini-4-carbon-exp:latest", genSnake)

        assertFalse(genSnake.has("temperature"))
        assertFalse(genSnake.has("thinkingBudget"))
        assertFalse(genSnake.has("thinking_budget"))
        assertEquals(0.92, genSnake.getDouble("topP"), 1e-9)
        assertEquals(32_768, genSnake.getInt("maxOutputTokens"))

        val tc = genSnake.getJSONObject("thinkingConfig")
        assertFalse(tc.has("thinking_level"))
        assertFalse(tc.has("thinkingBudget"))
        assertFalse(tc.has("thinking_budget"))
        assertTrue(tc.getBoolean("includeThoughts"))
        assertEquals("high", tc.getString("thinkingLevel"))

        // Case 2: empty thinkingLevel falls back to thinking_level; neon keeps xhigh
        val genFallback = JSONObject()
            .put("temperature", 1.0)
            .put("thinkingConfig", JSONObject().put("thinkingLevel", "  ").put("thinking_level", "extra-high"))
        GeminiClient.sanitizeGemini4GenerationConfig("gemini-4-neon", genFallback)
        assertFalse(genFallback.has("temperature"))
        assertFalse(genFallback.getJSONObject("thinkingConfig").has("thinking_level"))
        assertEquals("xhigh", genFallback.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        // Case 3: blank thinkingLevel and absent thinking_level leaves thinkingLevel untouched without crashing
        val genEmptyTc = JSONObject()
            .put("temperature", 0.3)
            .put("thinkingConfig", JSONObject().put("includeThoughts", true))
        GeminiClient.sanitizeGemini4GenerationConfig("gemini-4-carbon", genEmptyTc)
        assertFalse(genEmptyTc.has("temperature"))
        assertFalse(genEmptyTc.getJSONObject("thinkingConfig").has("thinkingLevel"))
        assertTrue(genEmptyTc.getJSONObject("thinkingConfig").getBoolean("includeThoughts"))

        // Case 4: legacy Gemini model is untouched by Gemini-4 sanitizer
        val genLegacy = JSONObject()
            .put("temperature", 0.4)
            .put("thinkingBudget", 4096)
            .put("thinkingConfig", JSONObject().put("thinking_level", "minimal").put("thinking_budget", 512))
        GeminiClient.sanitizeGemini4GenerationConfig("gemini-2.5-pro", genLegacy)
        assertEquals(0.4, genLegacy.getDouble("temperature"), 1e-9)
        assertEquals(4096, genLegacy.getInt("thinkingBudget"))
        assertEquals("minimal", genLegacy.getJSONObject("thinkingConfig").getString("thinking_level"))
        assertEquals(512, genLegacy.getJSONObject("thinkingConfig").getInt("thinking_budget"))
    }

    @Test
    fun requestBodyForTest_omitsTemperatureEvenWhenZeroOrWithThinkingDisabledOnCarbon() {
        val carbon = GeminiClient("test-key", "models/gemini-4-carbon:latest")

        // Temperature = 0.0 with thinking disabled and no other gen fields -> generationConfig omitted completely
        val bodyOnlyTemp = carbon.requestBodyForTest(
            system = "SYS",
            history = listOf(ChatMessage.User("ping")),
            options = CallOptions(temperature = 0.0, topP = null, maxOutputTokens = null, thinkingLevel = null),
            withThinking = false,
        )
        assertFalse("generationConfig should be omitted when only temperature was supplied", bodyOnlyTemp.has("generationConfig"))

        // Temperature = 0.8 + xhigh + oversized maxOutputTokens + onProgress
        val bodyFull = carbon.requestBodyForTest(
            system = "SYS",
            history = listOf(ChatMessage.User("refactor")),
            options = CallOptions(
                temperature = 0.8,
                topP = 0.9,
                maxOutputTokens = 128_000,
                thinkingLevel = "extra_high",
                onProgress = {},
            ),
            withThinking = true,
        )
        val gen = bodyFull.getJSONObject("generationConfig")
        assertFalse("temperature must never be emitted for gemini-4-carbon", gen.has("temperature"))
        assertEquals(0.9, gen.getDouble("topP"), 1e-9)
        assertEquals(GeminiClient.MAX_OUTPUT_TOKENS_CEILING, gen.getInt("maxOutputTokens"))
        val tc = gen.getJSONObject("thinkingConfig")
        assertEquals("high", tc.getString("thinkingLevel"))
        assertTrue("includeThoughts should be preserved when onProgress is set", tc.getBoolean("includeThoughts"))
    }

    @Test
    fun wheelController_resolveTurnEffort_clampsCarbonXhighInAutoAndManualModesAndDisallowsTemperature() {
        val controller = WheelGearAndThinkingController()

        // 1. Auto mode recovery (would request xhigh) -> carbon clamps xhigh -> high, allowTemperature = false
        val autoRecoveryCarbon = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "google/gemini-4-carbon:latest",
                manualThinkingOverride = "auto",
                isArchitectRecovery = true,
                repeatedErrorCount = 3,
                wheelNode = WheelNode.PLANNER,
                activeRing = WheelRing.INNER_STRATEGY,
            ),
        )
        assertEquals("high", autoRecoveryCarbon.wireValue)
        assertEquals(ThinkingEffort.HIGH, autoRecoveryCarbon.bucket)
        assertTrue(autoRecoveryCarbon.isDynamicAuto)
        assertTrue(autoRecoveryCarbon.clampedForCarbon)
        assertFalse(autoRecoveryCarbon.clampedMinimalForGemini4)
        assertFalse(autoRecoveryCarbon.allowTemperature)

        // 2. Manual role/thinking override ("max" / "xhigh") -> still clamped to high on carbon
        for (override in listOf("xhigh", "extra", "extra-high", "max")) {
            val manualCarbon = controller.resolveTurnEffort(
                WheelGearAndThinkingController.TurnEffortContext(
                    modelId = "gemini-4-carbon-preview",
                    roleEffortOverride = override,
                ),
            )
            assertEquals("high", manualCarbon.wireValue)
            assertEquals(ThinkingEffort.HIGH, manualCarbon.bucket)
            assertFalse(manualCarbon.isDynamicAuto)
            assertTrue("Expected clampedForCarbon=true for override '$override'", manualCarbon.clampedForCarbon)
            assertFalse(manualCarbon.allowTemperature)
        }

        // 3. Manual "minimal" / "off" on carbon -> clamped to "low", clampedMinimalForGemini4 = true
        val minimalCarbon = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-carbon",
                manualThinkingOverride = "minimal",
            ),
        )
        assertEquals("low", minimalCarbon.wireValue)
        assertEquals(ThinkingEffort.LOW, minimalCarbon.bucket)
        assertTrue(minimalCarbon.clampedMinimalForGemini4)
        assertFalse(minimalCarbon.clampedForCarbon)
        assertFalse(minimalCarbon.allowTemperature)

        // 4. Non-carbon gemini-4-neon keeps xhigh on auto recovery, still disallows temperature
        val autoRecoveryNeon = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-4-neon",
                manualThinkingOverride = "auto",
                repeatedErrorCount = 2,
            ),
        )
        assertEquals("xhigh", autoRecoveryNeon.wireValue)
        assertEquals(ThinkingEffort.XHIGH, autoRecoveryNeon.bucket)
        assertFalse(autoRecoveryNeon.clampedForCarbon)
        assertFalse(autoRecoveryNeon.allowTemperature)

        // 5. Legacy model allows temperature and does not apply Gemini-4 clamps
        val legacy = controller.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = "gemini-2.5-pro",
                manualThinkingOverride = "minimal",
            ),
        )
        assertEquals("minimal", legacy.wireValue)
        assertTrue(legacy.allowTemperature)
        assertFalse(legacy.clampedForCarbon)
        assertFalse(legacy.clampedMinimalForGemini4)
    }
}
