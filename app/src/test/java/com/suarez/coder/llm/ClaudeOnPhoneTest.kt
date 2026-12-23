package com.suarez.coder.llm

import com.suarez.coder.context.HistoryPruner
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The phone talking to today's Claude models on Anthropic's own address. Nothing leaves the machine: [answers] stand in for the server. */
class ClaudeOnPhoneTest {
    private val sent = ArrayList<Request>()
    private val answers = ArrayDeque<String>()
    private val http =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                sent += chain.request()
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(answers.removeFirst().toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }.build()

    private fun client(
        model: String = "claude-opus-5-6",
        baseUrl: String = AnthropicClient.DEFAULT_BASE_URL,
    ) = AnthropicClient("key", model, baseUrl, http)

    private fun bodyOf(request: Request): JSONObject = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())

    private fun stream(vararg events: String): String = events.joinToString("") { "data: $it\n\n" }

    private fun ask(
        client: AnthropicClient,
        history: List<ChatMessage>,
        options: CallOptions = CallOptions(),
    ): LlmResponse = runBlocking { client.complete("Kurallar", history, listOf(ToolSpec("read_file", "Dosya oku", JSONObject().put("type", "object"))), options) }

    private val question = ChatMessage.User("a.kt dosyasını düzelt")

    private val withCall =
        stream(
            """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":900,"cache_creation_input_tokens":90}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"imza"}}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"thinking","thinking":""}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"thinking_delta","thinking":"Önce dosyayı okuyorum."}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"signature_delta","signature":"imza2"}}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"t1","name":"read_file","input":{}}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"path\":"}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"a.kt\"}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":45}}""",
            """{"type":"message_stop"}""",
        )
    private val done =
        stream(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Bitti."}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}""",
            """{"type":"message_stop"}""",
        )

    @Test
    fun `today's Claude gets the chosen effort and nothing it refuses`() {
        answers += done
        ask(client(), listOf(question), CallOptions(thinkingLevel = "max", temperature = 0.2, topP = 0.9, reasoningMaxTokens = 4096, maxOutputTokens = 2048))

        val body = bodyOf(sent.single())
        assertEquals("max", body.getJSONObject("output_config").getString("effort"))
        assertEquals("adaptive", body.getJSONObject("thinking").getString("type"))
        assertFalse(body.getJSONObject("thinking").has("budget_tokens"))
        assertFalse(body.has("temperature") || body.has("top_p"))
        assertTrue("its thoughts count as output too", body.getInt("max_tokens") >= 16_000)
        assertEquals(ClaudeModel.NEWEST_API, sent.single().header("anthropic-version"))
        assertTrue(sent.single().header("anthropic-beta")!!.contains("thinking-binding-controls"))
    }

    @Test
    fun `an answer goes back word for word, also after the chat was saved`() {
        answers += listOf(withCall, done)
        val first = ask(client(), listOf(question))
        assertEquals("Önce dosyayı okuyorum.", first.message.text)
        assertEquals("a.kt", first.message.toolCalls.single().args.getString("path"))
        assertEquals(1000L, first.usage.input)
        assertEquals(900L, first.usage.cached)
        assertEquals(90L, first.usage.cacheWrite)

        val saved = MessageJson.fromJson(MessageJson.toJson(listOf(question, first.message, ChatMessage.ToolResult("t1", "read_file", "fun a() {}"))))
        ask(client(), saved)

        val back = bodyOf(sent.last()).getJSONArray("messages").getJSONObject(1)
        assertEquals("assistant", back.getString("role"))
        val expected =
            JSONArray(
                """[{"type":"thinking","thinking":"","signature":"imza"},""" +
                    """{"type":"thinking","thinking":"Önce dosyayı okuyorum.","signature":"imza2"},""" +
                    """{"type":"tool_use","id":"t1","name":"read_file","input":{"path":"a.kt"}}]""",
            )
        assertTrue(back.toString(), expected.similar(back.getJSONArray("content")))
    }

    @Test
    fun `a shortened answer and a call without its result are not sent as Claude wrote them`() {
        answers += withCall
        val answer = ask(client(), listOf(question)).message

        assertNull((HistoryPruner.compactOld(answer) as ChatMessage.Assistant).claudeBlocks)
        val stopped = client().convertMessages(listOf(question, answer.copy(toolCalls = emptyList()))).getJSONObject(1).getJSONArray("content")
        assertEquals(listOf("thinking", "thinking"), (0 until stopped.length()).map { stopped.getJSONObject(it).getString("type") })
    }

    @Test
    fun `a gateway that cannot drop a thought gets none`() {
        answers += withCall
        val answer = ask(client(), listOf(question)).message
        val content = client(baseUrl = "https://gateway.example/anthropic").convertMessages(listOf(question, answer)).getJSONObject(1).getJSONArray("content")
        assertEquals("tool_use", content.getJSONObject(0).getString("type"))
        assertEquals(1, content.length())
    }

    @Test
    fun `Gemini's signature is not passed off as Claude's`() {
        val answer = ChatMessage.Assistant("Tamam.", reasoning = "düşünce", textSignature = "gemini-imzası", model = "gemini-4-neon")
        val content = client().convertMessages(listOf(question, answer)).getJSONObject(1).getJSONArray("content")
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals(1, content.length())
    }

    @Test
    fun `a refused request is not repeated and says why`() {
        answers += stream("""{"type":"message_delta","delta":{"stop_reason":"refusal","stop_details":{"category":"cyber"}}}""", """{"type":"message_stop"}""")
        try {
            ask(client(), listOf(question))
            fail("a refusal is not an answer")
        } catch (e: LlmException) {
            assertEquals(ModelRefusedException.TEXT + " (cyber)", e.message)
        }
        assertEquals(1, sent.size)
    }

    @Test
    fun `an answer that breaks off is asked for again`() {
        answers += listOf(stream("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Bit"}}"""), done)
        assertEquals("Bitti.", ask(client(), listOf(question)).message.text)
        assertEquals(2, sent.size)
    }
}
