package com.suarez.coder.vps.llm

import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.VpsWheelJobRunner
import com.suarez.coder.vps.routing.LlmRequestParams
import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BedrockConverseClientTest {
    private val ergo = BedrockConverseClient.ERGO_MODEL
    private val nova = BedrockConverseClient.NOVA_2_LITE_MODEL
    private val runtimeBase = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1"

    private fun sys(t: String) = JSONObject().put("role", "system").put("content", t)

    private fun user(t: String) = JSONObject().put("role", "user").put("content", t)

    private fun asst(t: String) = JSONObject().put("role", "assistant").put("content", t)

    private fun call(id: String, name: String, args: String) =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args))

    private fun asstCalls(vararg calls: JSONObject) =
        JSONObject().put("role", "assistant").put("content", "").put("tool_calls", JSONArray(calls.toList()))

    private fun toolResult(id: String, out: String) =
        JSONObject().put("role", "tool").put("tool_call_id", id).put("content", out)

    private fun arr(vararg m: JSONObject) = JSONArray(m.toList())

    private fun build(
        model: String,
        messages: JSONArray,
        tools: JSONArray? = null,
        temperature: Double? = 0.2,
    ): JSONObject = BedrockConverseClient.buildRequestBody(model, messages, tools, 8_192, temperature)

    private fun contentOf(body: JSONObject, index: Int): JSONArray =
        body.getJSONArray("messages").getJSONObject(index).getJSONArray("content")

    @Test
    fun aPictureBecomesAnImageBlockAndTheCachePointStaysAtTheEnd() {
        val said = UserMessage("What is wrong here?", listOf(Picture("image/jpeg", "/9j/4AAQ")))
        val content = contentOf(build(nova, arr(sys("SYSTEM RULES"), JSONObject().put("role", "user").put("content", said.content()))), 0)

        assertEquals("What is wrong here?", content.getJSONObject(0).getString("text"))
        val image = content.getJSONObject(1).getJSONObject("image")
        assertEquals("jpeg", image.getString("format"))
        assertEquals("/9j/4AAQ", image.getJSONObject("source").getString("bytes"))
        assertEquals("text", content.getJSONObject(2).keys().next())
        assertEquals("default", content.getJSONObject(3).getJSONObject("cachePoint").getString("type"))
    }

    @Test
    fun systemPromptIsFollowedByCachePoint() {
        val body = build(nova, arr(sys("SYSTEM RULES"), user("hi")))
        val system = body.getJSONArray("system")
        assertEquals("SYSTEM RULES", system.getJSONObject(0).getString("text"))
        assertEquals("default", system.getJSONObject(1).getJSONObject("cachePoint").getString("type"))
    }

    @Test
    fun cachePointRollsOntoTheNewestUserTurn() {
        val body = build(nova, arr(sys("S"), user("u1"), asst("a1"), user("u2 newest")))
        val msgs = body.getJSONArray("messages")
        assertEquals(3, msgs.length())
        // Rolling cachePoint sits at the end of the newest user turn so the full prefix is cached for the next turn.
        assertFalse(contentOf(body, 0).toString().contains("cachePoint"))
        assertFalse(contentOf(body, 1).toString().contains("cachePoint"))
        val newest = contentOf(body, 2)
        assertEquals("u2 newest", newest.getJSONObject(0).getString("text"))
        assertEquals("default", newest.getJSONObject(newest.length() - 1).getJSONObject("cachePoint").getString("type"))
    }

    @Test
    fun noAssistantMessageEverCarriesACachePoint() {
        // Ergo answers HTTP 400 "doesn't support the cachePoint field for assistant messages", and also to a
        // cachePoint placed after a toolResult block.
        val body =
            build(
                ergo,
                arr(
                    sys("S"),
                    user("go"),
                    asstCalls(call("t1", "read_file", "{\"path\":\"a.kt\"}")),
                    toolResult("t1", "A"),
                    asstCalls(call("t2", "read_file", "{\"path\":\"b.kt\"}")),
                    toolResult("t2", "B"),
                ),
            )
        val msgs = body.getJSONArray("messages")
        var cachePoints = 0
        for (i in 0 until msgs.length()) {
            val m = msgs.getJSONObject(i)
            val has = m.getJSONArray("content").toString().contains("cachePoint")
            if (m.getString("role") == "assistant") assertFalse("assistant message $i has a cachePoint", has)
            if (has) cachePoints++
        }
        // Ergo rejects a cachePoint right after toolResult; every toolResult user group gets a deterministic
        // trailing text block and the rolling cachePoint sits at the end of the newest user group after text.
        assertEquals(1, cachePoints)
        val newest = contentOf(body, 4)
        assertEquals(BedrockConverseClient.AFTER_RESULTS, newest.getJSONObject(newest.length() - 2).getString("text"))
        assertEquals("default", newest.getJSONObject(newest.length() - 1).getJSONObject("cachePoint").getString("type"))
        // Prior toolResult group also carries it, so prefix tokens remain byte-identical across turns.
        val prevTool = contentOf(body, 2)
        assertEquals(BedrockConverseClient.AFTER_RESULTS, prevTool.getJSONObject(prevTool.length() - 1).getString("text"))
        assertFalse(prevTool.toString().contains("cachePoint"))
    }

    @Test
    fun consecutiveSameRoleTurnsAreMerged() {
        // Two tool results in a row become one user message, because Converse needs alternating roles.
        val body =
            build(
                nova,
                arr(
                    sys("S"),
                    user("go"),
                    asstCalls(call("t1", "read_file", "{\"path\":\"a.kt\"}"), call("t2", "read_file", "{\"path\":\"b.kt\"}")),
                    toolResult("t1", "A"),
                    toolResult("t2", "B"),
                ),
            )
        val msgs = body.getJSONArray("messages")
        assertEquals(3, msgs.length())
        assertEquals(4, contentOf(body, 2).length()) // 2 toolResult + '.' + rolling cachePoint
    }

    @Test
    fun toolDefinitionsAndCallsRoundTripThroughConverse() {
        val tools =
            JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "read_file")
                            .put("description", "Reads a file")
                            .put(
                                "parameters",
                                JSONObject()
                                    .put("type", "object")
                                    .put("properties", JSONObject().put("path", JSONObject().put("type", "string"))),
                            ),
                    ),
            )
        val body =
            build(
                nova,
                arr(sys("S"), user("go"), asstCalls(call("t1", "read_file", "{\"path\":\"a.kt\"}")), toolResult("t1", "A")),
                tools = tools,
            )
        // Request side: toolSpec with name, description and inputSchema.json.
        val spec = body.getJSONObject("toolConfig").getJSONArray("tools").getJSONObject(0).getJSONObject("toolSpec")
        assertEquals("read_file", spec.getString("name"))
        assertEquals("Reads a file", spec.getString("description"))
        assertEquals("string", spec.getJSONObject("inputSchema").getJSONObject("json").getJSONObject("properties").getJSONObject("path").getString("type"))
        // The earlier tool call becomes a toolUse block, and its result a toolResult block under the same id.
        val toolUse = contentOf(body, 1).getJSONObject(0).getJSONObject("toolUse")
        assertEquals("t1", toolUse.getString("toolUseId"))
        assertEquals("a.kt", toolUse.getJSONObject("input").getString("path"))
        assertEquals("t1", contentOf(body, 2).getJSONObject(0).getJSONObject("toolResult").getString("toolUseId"))

        // Response side: a toolUse answer becomes an OpenAI tool call with the same id and JSON arguments.
        val raw =
            """{"output":{"message":{"role":"assistant","content":[{"text":"ok"},""" +
                """{"toolUse":{"toolUseId":"t2","name":"read_file","input":{"path":"b.kt"}}}]}},""" +
                """"stopReason":"tool_use","usage":{"inputTokens":10,"outputTokens":5,"cacheReadInputTokens":0}}"""
        val msg = JSONObject(BedrockConverseClient.toOpenAiShape(raw)).getJSONArray("choices").getJSONObject(0)
        assertEquals("tool_calls", msg.getString("finish_reason"))
        val message = msg.getJSONObject("message")
        assertEquals("ok", message.getString("content"))
        val tc = message.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("t2", tc.getString("id"))
        assertEquals("read_file", tc.getJSONObject("function").getString("name"))
        assertEquals("b.kt", JSONObject(tc.getJSONObject("function").getString("arguments")).getString("path"))
    }

    @Test
    fun ergoPayloadHasNoTemperatureEvenWhenOneIsPassed() {
        val body = build(ergo, arr(sys("S"), user("hi")), temperature = 0.2)
        assertFalse(body.getJSONObject("inferenceConfig").has("temperature"))
        assertEquals(8_192, body.getJSONObject("inferenceConfig").getInt("maxTokens"))
    }

    @Test
    fun novaPayloadKeepsTemperature() {
        val body = build(nova, arr(sys("S"), user("hi")), temperature = 0.2)
        assertEquals(0.2, body.getJSONObject("inferenceConfig").getDouble("temperature"), 1e-9)
        // The runner's own lookup gives nova a temperature, so it is sent.
        assertEquals(0.2, LlmRequestParams.temperatureFor("worker", nova)!!, 1e-9)
    }

    @Test
    fun noTemperatureWhenTheCallerPassesNone() {
        val body = build(nova, arr(sys("S"), user("hi")), temperature = null)
        assertFalse(body.getJSONObject("inferenceConfig").has("temperature"))
    }

    @Test
    fun usageMapsCacheReadToCachedAndCountsCacheWriteAsInput() {
        val raw =
            """{"output":{"message":{"role":"assistant","content":[{"text":"x"}]}},"stopReason":"end_turn",""" +
                """"usage":{"inputTokens":10,"outputTokens":5,"cacheReadInputTokens":90,"cacheWriteInputTokens":20}}"""
        val usage = VpsWheelJobRunner.parseUsageJson(JSONObject(BedrockConverseClient.toOpenAiShape(raw)).getJSONObject("usage"))
        assertEquals(120L, usage.input)
        assertEquals(90L, usage.cached)
        assertEquals(20L, usage.cacheWrite)
        assertEquals(5L, usage.output)
    }

    @Test
    fun usageWithoutCacheFieldsHasZeroCached() {
        val raw = """{"output":{"message":{"role":"assistant","content":[{"text":"x"}]}},"usage":{"inputTokens":7,"outputTokens":2}}"""
        val usage = VpsWheelJobRunner.parseUsageJson(JSONObject(BedrockConverseClient.toOpenAiShape(raw)).getJSONObject("usage"))
        assertEquals(7L, usage.input)
        assertEquals(0L, usage.cached)
    }

    @Test
    fun nonConverseBodyIsReturnedUnchanged() {
        val openAi = """{"choices":[]}"""
        assertEquals(openAi, BedrockConverseClient.toOpenAiShape(openAi))
    }

    @Test
    fun converseUrlDropsOpenAiSuffixAndEncodesModelId() {
        assertEquals(
            "https://bedrock-runtime.us-east-1.amazonaws.com/model/us.amazon.ergo-1.0/converse-stream",
            BedrockConverseClient.converseUrl(runtimeBase, ergo),
        )
        assertEquals(
            "https://bedrock-runtime.us-east-1.amazonaws.com/model/us.amazon.nova-2-lite-v1%3A0/converse-stream",
            BedrockConverseClient.converseUrl(runtimeBase + "/", nova),
        )
    }

    @Test
    fun converseRoutingOnlyForBedrockProviderAndTheTwoModels() {
        assertTrue(BedrockConverseClient.isConverseBinding("aws_bedrock", ergo))
        assertTrue(BedrockConverseClient.isConverseBinding("aws_bedrock", "global.amazon.ergo-1.0"))
        assertTrue(BedrockConverseClient.isConverseBinding("aws_bedrock", nova))
        assertFalse(BedrockConverseClient.isConverseBinding("aws_bedrock", "qwen.qwen3-coder-next"))
        assertFalse(BedrockConverseClient.isConverseBinding("azure_ai", ergo))
        // The MCP bridge sends "bedrock"; a default binding may carry only the base URL.
        assertTrue(BedrockConverseClient.isConverseBinding("bedrock", ergo))
        assertTrue(BedrockConverseClient.isConverseBinding("", ergo, "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1"))
        assertFalse(BedrockConverseClient.isConverseBinding("", ergo, "https://example.azure.com/openai/v1"))
    }

    @Test
    fun hasPromptCacheIsTrueOnlyForTheConverseModelsOnBedrock() {
        val s = ModelRateBudgetScheduler(clockMs = { 0L })
        fun b(provider: String, model: String) = VpsModelBinding("worker", provider, model, runtimeBase, "k")
        assertTrue(s.hasPromptCache(b("aws_bedrock", ergo)))
        assertTrue(s.hasPromptCache(b("aws_bedrock", nova)))
        assertFalse(s.hasPromptCache(b("aws_bedrock", "qwen.qwen3-coder-next")))
        assertFalse(s.hasPromptCache(b("aws_bedrock", "openai.gpt-oss-120b-1:0")))
        assertFalse(s.hasPromptCache(b("aws_bedrock", "deepseek.v3.2")))
    }

    @Test
    fun reasoningOnlyConverseResponse_preservesReasoningBlockAndRoleAlternation() {
        val converseResp =
            JSONObject()
                .put("stopReason", "end_turn")
                .put(
                    "output",
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put(
                                "content",
                                JSONArray().put(
                                    JSONObject().put(
                                        "reasoningContent",
                                        JSONObject().put("reasoningText", JSONObject().put("text", "step-by-step")),
                                    ),
                                ),
                            ),
                    ),
                )
                .put("usage", JSONObject().put("inputTokens", 100).put("outputTokens", 20))
                .toString()

        val openAi = JSONObject(BedrockConverseClient.toOpenAiShape(converseResp))
        val assistantMsg = openAi.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals("", assistantMsg.optString("content"))
        assertEquals(1, assistantMsg.getJSONArray("converse_reasoning_blocks").length())

        val reqMessages =
            JSONArray()
                .put(JSONObject().put("role", "system").put("content", "sys"))
                .put(JSONObject().put("role", "user").put("content", "Do task"))
                .put(assistantMsg)
                .put(JSONObject().put("role", "user").put("content", "Continue"))

        val reqBody =
            BedrockConverseClient.buildRequestBody(
                model = "us.amazon.ergo-1.0",
                messages = reqMessages,
                tools = null,
                maxTokens = 1024,
                temperature = null,
            )
        val outMsgs = reqBody.getJSONArray("messages")
        assertEquals(3, outMsgs.length())
        assertEquals("user", outMsgs.getJSONObject(0).getString("role"))
        assertEquals("assistant", outMsgs.getJSONObject(1).getString("role"))
        assertTrue(outMsgs.getJSONObject(1).getJSONArray("content").getJSONObject(0).has("reasoningContent"))
        assertEquals("user", outMsgs.getJSONObject(2).getString("role"))
    }
}
