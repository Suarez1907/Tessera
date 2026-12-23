package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeModelTest {
    private fun configured(
        id: String,
        effort: String,
        host: ClaudeHost = ClaudeHost.ANTHROPIC,
    ) = JSONObject().also { ClaudeModel(id).configure(it, effort, host) }

    @Test
    fun theHostIsReadFromAddressAndModel() {
        val opus = "claude-opus-5-6"
        assertEquals(ClaudeHost.ANTHROPIC, ClaudeHost.of("https://api.anthropic.com", opus))
        assertEquals(ClaudeHost.ANTHROPIC, ClaudeHost.of("https://api.anthropic.com/v1/", opus))
        assertEquals(ClaudeHost.COMPATIBLE, ClaudeHost.of("https://mine.services.ai.azure.com/anthropic", opus))
        assertEquals(ClaudeHost.COMPATIBLE, ClaudeHost.of("https://gateway.example/v1/messages", opus))
        val bedrock = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1"
        assertEquals(ClaudeHost.BEDROCK, ClaudeHost.of(bedrock, "global.anthropic.claude-opus-5-6"))
        assertNull(ClaudeHost.of(bedrock, "us.amazon.ergo-1.0"))
        assertNull(ClaudeHost.of("https://openrouter.ai/api/v1", "anthropic/claude-opus-5.6"))
        assertNull("the caller asks for the other protocol", ClaudeHost.of("https://api.anthropic.com/v1/chat/completions", opus))
    }

    @Test
    fun anEffortTheModelDoesNotKnowBecomesTheNextLowerOne() {
        val efforts = { id: String -> listOf("low", "medium", "high", "xhigh", "max").map { ClaudeModel(id).effort(it) } }
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), efforts("claude-opus-5-6"))
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), efforts("us.anthropic.claude-haiku-5-5"))
        assertEquals(listOf("low", "medium", "high", "high", "max"), efforts("claude-sonnet-4-6"))
        assertEquals(listOf("low", "medium", "high", "high", "high"), efforts("claude-opus-4-5-20251101"))
        assertEquals("these refuse a request that names one", List(5) { null }, efforts("us.anthropic.claude-sonnet-4-5-20250929-v1:0"))
        assertEquals(List(5) { null }, efforts("claude-haiku-4-5"))
        assertEquals("low", ClaudeModel("claude-opus-5-6").effort("minimal"))
    }

    @Test
    fun aCurrentModelThinksShowsItsNotesAndHasAFallback() {
        val body = configured("claude-opus-5-6", "max")
        assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
        assertEquals("updates", body.getJSONObject("thinking").getString("display"))
        assertEquals("drop_block", body.getJSONObject("thinking").getJSONObject("block_binding").getString("prefix_mismatch_behavior"))
        assertEquals("max", body.getJSONObject("output_config").getString("effort"))
        assertEquals("default", body.getString("fallbacks"))
        assertEquals(3, ClaudeModel("claude-opus-5-6").betas(ClaudeHost.ANTHROPIC).size)
    }

    @Test
    fun everyHostGetsOnlyWhatItKnows() {
        val bedrock = configured("us.anthropic.claude-opus-5-6", "high", ClaudeHost.BEDROCK)
        assertFalse("only Anthropic's own API passes refused requests on", bedrock.has("fallbacks"))
        assertTrue(bedrock.getJSONObject("thinking").has("block_binding"))
        assertEquals(2, ClaudeModel("us.anthropic.claude-opus-5-6").betas(ClaudeHost.BEDROCK).size)

        val compatible = configured("claude-opus-5-6", "high", ClaudeHost.COMPATIBLE)
        assertEquals("""{"type":"adaptive","display":"summarized"}""".let(::JSONObject).toMap(), compatible.getJSONObject("thinking").toMap())
        assertFalse(compatible.has("fallbacks"))
        assertEquals(emptyList<String>(), ClaudeModel("claude-opus-5-6").betas(ClaudeHost.COMPATIBLE))
    }

    @Test
    fun aModelWithoutTheseSettingsGetsNone() {
        for (id in listOf("claude-haiku-4-5", "claude-sonnet-4-5-20250929", "my-own-claude")) assertEquals(id, 0, configured(id, "max").length())
        assertEquals("summarized", configured("claude-sonnet-4-6", "high").getJSONObject("thinking").getString("display"))
    }

    @Test
    fun theApiVersionFollowsHostAndModel() {
        assertEquals("2026-10-21", ClaudeModel("claude-haiku-4-5").apiVersion(ClaudeHost.ANTHROPIC))
        assertEquals("2026-10-21", ClaudeModel("us.anthropic.claude-opus-4-7").apiVersion(ClaudeHost.BEDROCK))
        assertEquals("bedrock-2023-05-31", ClaudeModel("anthropic.claude-sonnet-4-6").apiVersion(ClaudeHost.BEDROCK))
        assertEquals("2023-06-01", ClaudeModel("claude-opus-5-6").apiVersion(ClaudeHost.COMPATIBLE))
        assertEquals("claude-opus-5-6", ClaudeModel("anthropic/claude-opus-5.6").firstPartyId)
    }

    /** The table, the presets and the rules above describe the same models. */
    @Test
    fun everyCurrentModelHasItsOwnPreset() {
        val million = listOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-haiku-5-5", "claude-fable-5-2", "us.anthropic.claude-opus-5-6", "anthropic/claude-sonnet-4.6")
        for (id in million) {
            val preset = ModelPresetRegistry.resolve(id)
            assertEquals(id, 1_000_000, preset.contextWindow)
            assertEquals(id, 128_000, preset.maxOutputTokens)
            assertFalse(id, preset.supportsTemperature)
        }
        assertEquals("anthropic/claude-opus-5.6", ModelPresetRegistry.resolve("global.anthropic.claude-opus-5-6").id)
        assertEquals("anthropic/claude-opus-5", ModelPresetRegistry.resolve("claude-opus-5").id)
        assertEquals(200_000, ModelPresetRegistry.resolve("claude-haiku-4-5-20251001").contextWindow)
        assertEquals("one that is not listed yet is taken for a current one", 1_000_000, ModelPresetRegistry.resolve("claude-opus-7-1").contextWindow)
    }

    private fun JSONObject.toMap(): Map<String, Any?> = keySet().associateWith { key -> opt(key).let { if (it is JSONArray) it.toList() else it } }
}
