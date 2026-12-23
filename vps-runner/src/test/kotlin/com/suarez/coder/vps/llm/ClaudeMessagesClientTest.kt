package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeMessagesClientTest {
    private val anthropic = "https://api.anthropic.com"
    private val bedrock = "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1"
    private val tools = JSONArray("""[{"type":"function","function":{"name":"read_file","description":"Reads a file.","parameters":{"type":"object","properties":{"path":{"type":"string"}}}}}]""")

    private fun message(
        role: String,
        content: Any,
    ) = JSONObject().put("role", role).put("content", content)

    private fun toolCall(id: String) = JSONObject("""{"id":"$id","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"a.txt\"}"}}""")

    private fun result(
        id: String,
        text: String,
    ) = message("tool", text).put("tool_call_id", id).put("name", "read_file")

    private fun body(
        vararg messages: JSONObject,
        model: String = "claude-opus-5-6",
        baseUrl: String = anthropic,
        tools: JSONArray? = this.tools,
        maxTokens: Int = 128_000,
    ) = ClaudeMessagesClient.requestBody(baseUrl, model, JSONArray(messages.toList()), tools, maxTokens, "max")

    private fun JSONObject.turn(index: Int): List<JSONObject> = getJSONArray("messages").getJSONObject(index).getJSONArray("content").let { all -> (0 until all.length()).map { all.getJSONObject(it) } }

    private fun JSONObject.roles(): List<String> = getJSONArray("messages").let { all -> (0 until all.length()).map { all.getJSONObject(it).getString("role") } }

    @Test
    fun aConversationIsMappedAndMarkedForTheCache() {
        val body =
            body(
                message("system", "You write code."),
                message("user", "Fix a.txt"),
                message("assistant", "I look at it.").put("tool_calls", JSONArray().put(toolCall("c1")).put(toolCall("c2"))),
                result("c1", "one"),
                result("c2", "ERROR: a.txt does not exist."),
                message("user", "Hurry up."),
            )

        assertEquals("claude-opus-5-6", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertEquals(128_000, body.getInt("max_tokens"))
        assertEquals("max", body.getJSONObject("output_config").getString("effort"))
        assertEquals("You write code.", body.getJSONArray("system").getJSONObject(0).getString("text"))
        val tool = body.getJSONArray("tools").getJSONObject(0)
        assertEquals("read_file", tool.getString("name"))
        assertEquals("object", tool.getJSONObject("input_schema").getString("type"))
        assertTrue(tool.getBoolean("eager_input_streaming"))

        assertEquals(listOf("user", "assistant", "user"), body.roles())
        val written = body.turn(1)
        assertEquals(listOf("text", "tool_use", "tool_use"), written.map { it.getString("type") })
        assertEquals("a.txt", written[1].getJSONObject("input").getString("path"))
        val results = body.turn(2)
        assertEquals("results come before any text", listOf("tool_result", "tool_result", "text"), results.map { it.getString("type") })
        assertEquals("c1", results[0].getString("tool_use_id"))
        assertFalse(results[0].has("is_error"))
        assertTrue(results[1].getBoolean("is_error"))

        val marked = body.turn(0) + written + results + body.getJSONArray("system").getJSONObject(0)
        assertEquals("the system text and the end of the last two user turns", listOf("Fix a.txt", "Hurry up.", "You write code."), marked.filter { it.has("cache_control") }.map { it.getString("text") })
    }

    @Test
    fun aSingleQuestionPaysNothingForTheCache() {
        val body = body(message("system", "Be brief."), message("user", "Why?"), tools = null)
        assertFalse(body.toString(), body.toString().contains("cache_control"))
        assertFalse(body.has("tools"))
    }

    @Test
    fun whatClaudeWroteGoesBackAsItCame() {
        val own = """[{"type":"thinking","thinking":"","signature":"sig=="},{"type":"text","text":" Look. "},{"type":"tool_use","id":"c1","name":"read_file","input":{"path":"a.txt"}},{"type":"tool_use","id":"lost","name":"read_file","input":{}}]"""
        val turn = message("assistant", "Look.").put("tool_calls", JSONArray().put(toolCall("c1"))).put(ClaudeMessagesClient.BLOCKS, JSONArray(own))
        val written = body(message("user", "Go"), turn, result("c1", "")).also { assertEquals("(no output)", it.turn(2).single().getString("content")) }.turn(1)

        assertEquals("the empty thought stays, a call without a result goes", listOf("thinking", "text", "tool_use"), written.map { it.getString("type") })
        assertEquals("sig==", written[0].getString("signature"))
        assertEquals(" Look. ", written[1].getString("text"))
    }

    @Test
    fun theLastTurnIsAlwaysTheUsers() {
        val body = body(message("user", "Go"), message("assistant", "Working on"))
        assertEquals(listOf("user", "assistant", "user"), body.roles())
        assertEquals("Continue.", body.turn(2).single().getString("text"))
        assertEquals("an empty reply leaves no empty turn", listOf("user"), body(message("user", "Go"), message("assistant", ""), message("user", "Still there?")).roles())
    }

    @Test
    fun imagesAreMapped() {
        val parts = JSONArray("""[{"type":"text","text":"What is this?"},{"type":"image_url","image_url":{"url":"data:image/png;base64,QUJD"}},{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}]""")
        val blocks = body(message("user", parts)).turn(0)
        assertEquals(listOf("text", "image", "image"), blocks.map { it.getString("type") })
        assertEquals("image/png", blocks[1].getJSONObject("source").getString("media_type"))
        assertEquals("QUJD", blocks[1].getJSONObject("source").getString("data"))
        assertEquals("https://example.com/a.png", blocks[2].getJSONObject("source").getString("url"))
    }

    @Test
    fun bedrockTakesModelAndVersionElsewhere() {
        val model = "us.anthropic.claude-opus-5-6"
        val body = body(message("user", "Go"), model = model, baseUrl = bedrock)
        assertFalse(body.has("model") || body.has("stream"))
        assertEquals("2026-10-21", body.getString("anthropic_version"))
        assertEquals(2, body.getJSONArray("anthropic_beta").length())
        assertEquals("the whole limit counts against the quota of the minute", 32_000, body.getInt("max_tokens"))
        assertEquals("https://bedrock-runtime.us-east-1.amazonaws.com/model/us.anthropic.claude-opus-5-6/invoke-with-response-stream", ClaudeMessagesClient.url(bedrock, model))
        assertEquals(mapOf("Authorization" to "Bearer key"), ClaudeMessagesClient.headers(bedrock, model, "key"))
        assertTrue(ClaudeMessagesClient.url(bedrock, "anthropic.claude-haiku-4-5-v1:0").endsWith("/model/anthropic.claude-haiku-4-5-v1%3A0/invoke-with-response-stream"))
    }

    @Test
    fun everyHostGetsItsAddressAndSignIn() {
        for (base in listOf(anthropic, "$anthropic/v1", "$anthropic/v1/messages/")) assertEquals("$anthropic/v1/messages", ClaudeMessagesClient.url(base, "claude-opus-5-6"))
        assertEquals("https://mine.example/anthropic/v1/messages", ClaudeMessagesClient.url("https://mine.example/anthropic", "claude-opus-5-6"))

        val direct = ClaudeMessagesClient.headers(anthropic, "claude-opus-5-6", "key")
        assertEquals("key", direct["x-api-key"])
        assertNull("Anthropic refuses a request that signs in twice", direct["Authorization"])
        assertEquals("2026-10-21", direct["anthropic-version"])
        assertTrue(direct.getValue("anthropic-beta").contains("server-side-fallback"))

        val gateway = ClaudeMessagesClient.headers("https://mine.example/anthropic", "claude-opus-5-6", "key")
        assertEquals("Bearer key", gateway["Authorization"])
        assertFalse(gateway.containsKey("anthropic-beta"))
        assertEquals("a catalogue's spelling", "claude-opus-5-6", body(message("user", "Go"), model = "anthropic/claude-opus-5.6").getString("model"))
    }
}
