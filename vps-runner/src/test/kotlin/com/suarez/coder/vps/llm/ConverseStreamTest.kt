package com.suarez.coder.vps.llm

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException

class ConverseStreamTest {
    private val thought = "contentBlockDelta" to """{"contentBlockIndex":0,"delta":{"reasoningContent":{"redactedContent":"c25z"}}}"""
    private val answerWithCalls =
        listOf(
            "messageStart" to """{"role":"assistant"}""",
            thought,
            "contentBlockStop" to """{"contentBlockIndex":0}""",
            "contentBlockDelta" to """{"contentBlockIndex":1,"delta":{"text":"Dosyaları "}}""",
            "contentBlockDelta" to """{"contentBlockIndex":1,"delta":{"text":"okuyorum."}}""",
            "contentBlockStart" to """{"contentBlockIndex":2,"start":{"toolUse":{"name":"read_file","toolUseId":"a"}}}""",
            "contentBlockDelta" to """{"contentBlockIndex":2,"delta":{"toolUse":{"input":"{\"path\":"}}}""",
            "contentBlockDelta" to """{"contentBlockIndex":2,"delta":{"toolUse":{"input":"\"a.txt\"}"}}}""",
            "contentBlockStart" to """{"contentBlockIndex":3,"start":{"toolUse":{"name":"finish","toolUseId":"b"}}}""",
            "messageStop" to """{"stopReason":"tool_use"}""",
            "metadata" to """{"usage":{"inputTokens":10,"cacheReadInputTokens":90,"cacheWriteInputTokens":5,"outputTokens":7}}""",
        )

    /** Reads [events] through the real reader and hands every state of the reply to [onPiece]. */
    private fun read(
        events: List<Pair<String, String>>,
        limits: OpenAiSseReader.Limits = OpenAiSseReader.Limits(),
        onPiece: (OpenAiStreamAccumulator) -> Unit = {},
    ): JSONObject =
        MockWebServer().use { server ->
            val frames = Buffer()
            events.forEach { (kind, payload) -> frames.write(AwsEventStreamTest.frame(payload, ":event-type" to kind, ":message-type" to "event")) }
            server.enqueue(MockResponse().setHeader("Content-Type", AwsEventStream.CONTENT_TYPE).setBody(frames))
            val request = Request.Builder().url(server.url("/")).build()
            JSONObject(runBlocking { OpenAiSseReader.read(request, OkHttpClient(), limits, onPiece, ConverseStream()) }.body)
        }

    private fun JSONObject.choice(): JSONObject = getJSONArray("choices").getJSONObject(0)

    @Test
    fun theAnswerGrowsPieceByPiece() {
        val texts = LinkedHashSet<String>()
        val tools = LinkedHashSet<String>()
        read(answerWithCalls) {
            texts += it.text
            tools += it.openCall
        }
        assertEquals(listOf("", "Dosyaları ", "Dosyaları okuyorum."), texts.toList())
        assertEquals(listOf("", "read_file", "finish"), tools.toList())
    }

    @Test
    fun theFinishedAnswerIsTheOneConverseWouldHaveSent() {
        val streamed = read(answerWithCalls)
        val whole =
            """{"output":{"message":{"role":"assistant","content":[{"reasoningContent":{"redactedContent":"c25z"}},{"text":"Dosyaları okuyorum."},""" +
                """{"toolUse":{"name":"read_file","toolUseId":"a","input":{"path":"a.txt"}}},{"toolUse":{"name":"finish","toolUseId":"b","input":{}}}]}},""" +
                """"stopReason":"tool_use","usage":{"inputTokens":10,"cacheReadInputTokens":90,"cacheWriteInputTokens":5,"outputTokens":7}}"""
        assertTrue(JSONObject(BedrockConverseClient.toOpenAiShape(whole)).similar(streamed))
        assertEquals(105, streamed.getJSONObject("usage").getInt("prompt_tokens"))
    }

    @Test
    fun readableThoughtsKeepTheirSignature() {
        val events =
            listOf(
                "contentBlockDelta" to """{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"Önce "}}}""",
                "contentBlockDelta" to """{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"bak"}}}""",
                "contentBlockDelta" to """{"contentBlockIndex":0,"delta":{"reasoningContent":{"signature":"imza"}}}""",
                "contentBlockDelta" to """{"contentBlockIndex":1,"delta":{"text":"Tamam"}}""",
                "messageStop" to """{"stopReason":"end_turn"}""",
            )
        var seen = ""
        val message = read(events) { seen = it.reasoning }.choice().getJSONObject("message")
        assertEquals("Önce bak", seen)
        val block = message.getJSONArray("converse_reasoning_blocks").getJSONObject(0).getJSONObject("reasoningText")
        assertEquals("Önce bak imza", "${block.getString("text")} ${block.getString("signature")}")
    }

    @Test
    fun anAnswerWithoutItsEndIsNoAnswer() {
        assertThrows(EOFException::class.java) { read(answerWithCalls.take(7)) }
    }

    @Test
    fun argumentsCutByTheOutputLimitAreReportedAsCut() {
        val cut = answerWithCalls.take(7) + ("messageStop" to """{"stopReason":"max_tokens"}""")
        assertEquals("length", read(cut).choice().getString("finish_reason"))
    }

    @Test
    fun endlessThoughtsAreCutHereToo() {
        val events = List(5) { "contentBlockDelta" to """{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"0123456789"}}}""" }
        assertEquals("length", read(events, OpenAiSseReader.Limits(maxThinkingChars = 25)).choice().getString("finish_reason"))
    }

    @Test
    fun onlyAMissingRightToStreamAsksForTheWholeAnswer() {
        val refused = """{"Message":"User is not authorized to perform: bedrock:InvokeModelWithResponseStream on resource"}"""
        assertTrue(BedrockConverseClient.isStreamRefused(403, refused))
        assertFalse(BedrockConverseClient.isStreamRefused(403, """{"Message":"no access to this model"}"""))
        assertFalse(BedrockConverseClient.isStreamRefused(400, refused))
    }
}
