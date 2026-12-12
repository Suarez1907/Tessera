package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Field report: the Azure AI architect (a reasoning model) failed on every task in half a second with
 * "Unrecognized request argument supplied: reasoning". The streaming path took "unrecognized" as a stream_options
 * problem, stripped that and failed again, so the field was never dropped.
 */
class StreamingRejectedFieldRetryTest {
    private lateinit var server: MockWebServer
    private val bodies = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                bodies += body
                if (body.has("reasoning")) {
                    return MockResponse().setResponseCode(400).setBody(
                        """{"error":{"code":"invalid_request","message":"Unrecognized request argument supplied: reasoning"}}""",
                    )
                }
                val chunk = JSONObject().put(
                    "choices",
                    org.json.JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("content", "plan hazır"))),
                )
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                    .setBody("data: $chunk\n\ndata: [DONE]\n\n")
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun streaming_call_drops_the_field_the_provider_names_and_keeps_stream_options() = runBlocking {
        val client = OpenAiCompatClient(
            name = "Azure AI",
            baseUrl = server.url("/v1").toString(),
            apiKey = "k",
            model = "Kimi-K3.1-Pro",
            reasoning = true,
            backoffMs = emptyList(),
            http = OkHttpClient(),
        )
        val reply = client.complete(
            "S",
            listOf(ChatMessage.User("plan")),
            emptyList(),
            CallOptions(thinkingLevel = "high", onProgress = { }),
        )

        assertEquals("plan hazır", reply.message.text)
        assertTrue("first call carried reasoning", bodies.first().has("reasoning"))
        val last = bodies.last()
        assertFalse(last.has("reasoning"))
        assertTrue("stream_options is not the rejected field", last.has("stream_options"))
    }
}
