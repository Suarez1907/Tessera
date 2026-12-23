package com.suarez.coder.vps.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OpenAiSseReaderTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun post(): Request =
        Request.Builder()
            .url(server.url("/v1/chat/completions"))
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()

    private fun event(json: JSONObject): String = "data: $json\n\n"

    @Test
    fun split_tool_call_deltas_reassemble_into_the_same_tool_call() = runBlocking {
        val sse =
            event(JSONObject("""{"choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_9","type":"function","function":{"name":"read_file","arguments":""}}]}}]}""")) +
                event(JSONObject("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"pa"}}]}}]}""")) +
                event(JSONObject("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"th\":\"Pricing.kt\"}"}}]}}]}""")) +
                event(JSONObject("""{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""")) +
                event(JSONObject("""{"choices":[],"usage":{"prompt_tokens":2000,"completion_tokens":50,"prompt_tokens_details":{"cached_tokens":1800}}}""")) +
                "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))

        val beats = AtomicInteger()
        val res = OpenAiSseReader.read(post(), client) { beats.incrementAndGet() }

        assertEquals(200, res.code)
        val message = JSONObject(res.body).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val call = message.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("call_9", call.getString("id"))
        assertEquals("read_file", call.getJSONObject("function").getString("name"))
        assertEquals("{\"path\":\"Pricing.kt\"}", call.getJSONObject("function").getString("arguments"))
        val usage = JSONObject(res.body).getJSONObject("usage")
        assertEquals(2000, usage.getInt("prompt_tokens"))
        assertEquals(1800, usage.getJSONObject("prompt_tokens_details").getInt("cached_tokens"))
        assertTrue("every SSE line is progress", beats.get() >= 5)
    }

    @Test
    fun non_sse_error_body_is_returned_unchanged() = runBlocking {
        val errorBody = """{"error":{"message":"Unrecognized request argument supplied: stream"}}"""
        server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(errorBody))
        val res = OpenAiSseReader.read(post(), client)
        assertEquals(400, res.code)
        assertEquals(errorBody, res.body)
    }

    private fun delta(json: String): String = event(JSONObject("""{"choices":[{"index":0,"delta":$json}]}"""))

    private fun thoughts(count: Int): String = (1..count).joinToString("") { delta("""{"reasoning":"${"x".repeat(100)}"}""") }

    private fun stream(body: String): MockResponse = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

    @Test
    fun an_endless_thought_is_cut_and_what_was_thought_is_kept() = runBlocking {
        server.enqueue(stream(thoughts(80) + delta("""{"content":"too late"}""") + "data: [DONE]\n\n"))
        val body = JSONObject(OpenAiSseReader.read(post(), client, OpenAiSseReader.Limits(maxThinkingChars = 2_000)).body)
        val choice = body.getJSONArray("choices").getJSONObject(0)
        assertEquals("length", choice.getString("finish_reason"))
        assertEquals(2_100, choice.getJSONObject("message").getString("reasoning_content").length)
        assertEquals("", choice.getJSONObject("message").getString("content"))
        assertEquals("the server's count is lost, so the output is estimated", 525, body.getJSONObject("usage").getInt("completion_tokens"))
    }

    @Test
    fun an_answer_that_has_begun_is_never_cut() = runBlocking {
        val call = """{"tool_calls":[{"index":0,"id":"c1","function":{"name":"read_file","arguments":"{}"}}]}"""
        server.enqueue(stream(thoughts(15) + delta(call) + thoughts(15) + "data: [DONE]\n\n"))
        val body = JSONObject(OpenAiSseReader.read(post(), client, OpenAiSseReader.Limits(maxThinkingChars = 2_000)).body)
        val message = body.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals(3_000, message.getString("reasoning_content").length)
        assertEquals(1, message.getJSONArray("tool_calls").length())
    }

    @Test
    fun keep_alive_lines_do_not_hide_a_stuck_request() = runBlocking {
        server.enqueue(stream(thoughts(1) + ": keep-alive\n\n".repeat(200)).throttleBody(140, 100, TimeUnit.MILLISECONDS))
        try {
            OpenAiSseReader.read(post(), client, OpenAiSseReader.Limits(maxSilenceMs = 300))
            fail("a stuck request must not wait for ever")
        } catch (e: SocketTimeoutException) {
            assertTrue(e.message, e.message.orEmpty().contains("keep-alive"))
        }
    }

    @Test
    fun stream_stalled_mid_answer_fails_with_a_timeout_after_progress() = runBlocking {
        // Raw socket: sends one chunk, then goes silent. The read timeout must end the read instead of hanging.
        val socket = ServerSocket(0)
        val serverThread =
            Thread {
                socket.accept().use { s ->
                    val input = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    val first = event(JSONObject("""{"choices":[{"index":0,"delta":{"content":"Başladı"}}]}"""))
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray())
                    val bytes = first.toByteArray()
                    out.write((Integer.toHexString(bytes.size) + "\r\n").toByteArray())
                    out.write(bytes)
                    out.write("\r\n".toByteArray())
                    out.flush()
                    Thread.sleep(3_000)
                }
            }.apply { isDaemon = true; start() }
        val stallClient = OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build()
        val request =
            Request.Builder().url("http://127.0.0.1:${socket.localPort}/v1/chat/completions")
                .post("{}".toRequestBody("application/json".toMediaType())).build()
        val beats = AtomicInteger()
        try {
            OpenAiSseReader.read(request, stallClient) { beats.incrementAndGet() }
            fail("a stalled stream must not return an answer")
        } catch (e: IOException) {
            assertTrue("expected a read timeout, got ${e.javaClass.simpleName}", e is SocketTimeoutException)
        } finally {
            socket.close()
        }
        assertTrue("the first chunk counted as progress before the stall", beats.get() >= 1)
    }

    @Test
    fun an_error_in_a_stream_counts_as_the_answer_the_server_could_not_give() = runBlocking {
        suspend fun status(error: String): Int {
            server.enqueue(stream(delta("""{"content":"Let me"}""") + "data: {\"error\":$error}\n\n"))
            return OpenAiSseReader.read(post(), client).code
        }
        assertEquals(503, status("""{"message":"overloaded","code":503}"""))
        assertEquals(429, status("""{"message":"slow down","type":"rate_limit_error","code":"rate_limit_exceeded"}"""))
        assertEquals(400, status("""{"message":"too long","code":"context_length_exceeded"}"""))
        assertEquals(500, status(""""the server gave up""""))
    }

    @Test
    fun a_stream_without_an_answer_is_a_broken_connection() = runBlocking {
        for (body in listOf("", "data: [DONE]\n\n", thoughts(3))) {
            server.enqueue(stream(body))
            try {
                OpenAiSseReader.read(post(), client)
                fail("nothing came back: '$body'")
            } catch (e: EOFException) {
                assertTrue(e.message, e.message.orEmpty().contains("without an answer"))
            }
        }
        server.enqueue(stream(event(JSONObject("""{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""))))
        assertEquals("a model may have nothing to say", 200, OpenAiSseReader.read(post(), client).code)
    }

    @Test
    fun a_cancelled_call_ends_at_once() = runBlocking {
        server.enqueue(stream(thoughts(200)).throttleBody(150, 200, TimeUnit.MILLISECONDS))
        val call = launch(Dispatchers.Default) { OpenAiSseReader.read(post(), client) }
        delay(500)
        val cancelledAt = System.nanoTime()
        call.cancelAndJoin()
        val ms = (System.nanoTime() - cancelledAt) / 1_000_000
        assertTrue("the stream went on for $ms ms", ms < 2_000)
    }
}
