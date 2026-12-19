package com.suarez.coder

import com.suarez.coder.vps.AgentRoomSseEvent
import com.suarez.coder.vps.VpsChatClient
import com.suarez.coder.vps.VpsChatEvent
import com.suarez.coder.vps.VpsChatException
import com.suarez.coder.vps.VpsChatJson
import com.suarez.coder.vps.VpsChatMessage
import com.suarez.coder.vps.VpsChatSession
import com.suarez.coder.vps.VpsChatTurnResponse
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VpsChatClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: VpsChatClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = VpsChatClient(baseUrl = server.url("/").toString(), token = "tok-123", http = OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- JSON serialization ----

    @Test
    fun createSessionBody_omitsNullAndBlankFields() {
        assertEquals("{}", VpsChatJson.createSessionBody(null, null))
        assertEquals("{}", VpsChatJson.createSessionBody("   ", ""))
    }

    @Test
    fun createSessionBody_trimsAndKeepsSetFields() {
        val json = JSONObject(VpsChatJson.createSessionBody("  Deneme  ", " Suarez1907/Tessera "))
        assertEquals("Deneme", json.getString("title"))
        assertEquals("Suarez1907/Tessera", json.getString("repo"))
    }

    @Test
    fun sendMessageBody_keepsUnicodeNewlinesAndQuotesIntact() {
        val message = "merhaba \"dünya\"\nsatır 2 \\ 🚀"
        assertEquals(message, JSONObject(VpsChatJson.sendMessageBody(message)).getString("message"))
    }

    // ---- JSON parsing ----

    @Test
    fun parseSessionList_acceptsBareArrayAndWrappedObject() {
        val item = """{"id":"s1","title":"T","repo":null,"createdAtMs":10,"updatedAtMs":20}"""
        val bare = VpsChatJson.parseSessionList("[$item]")
        val wrapped = VpsChatJson.parseSessionList("""{"sessions":[$item]}""")
        val expected = VpsChatSession("s1", title = "T", repo = null, createdAtMs = 10L, updatedAtMs = 20L)
        assertEquals(listOf(expected), bare)
        assertEquals(listOf(expected), wrapped)
    }

    @Test
    fun parseSessionDetail_readsSessionAndMessages() {
        val body =
            """
            {"session":{"id":"s9","title":null},
             "messages":[{"id":"m1","role":"user","content":"selam","createdAtMs":5}]}
            """.trimIndent()
        val detail = VpsChatJson.parseSessionDetail(body)
        assertEquals("s9", detail.session.id)
        assertNull(detail.session.title)
        assertEquals(listOf(VpsChatMessage("m1", "user", "selam", 5L)), detail.messages)
    }

    @Test
    fun parseSession_requiresId() {
        val error = assertThrows(VpsChatException::class.java) { VpsChatJson.parseSession(JSONObject("""{"title":"x"}""")) }
        assertTrue(error.message!!.contains("no id"))
    }

    @Test
    fun parseSessionList_malformedJsonIsVpsChatException() {
        assertThrows(VpsChatException::class.java) { VpsChatJson.parseSessionList("<html>502</html>") }
    }

    // ---- SSE event parsing ----

    @Test
    fun parseEvent_mapsEveryContractEvent() {
        fun ev(
            name: String,
            data: String,
        ) = VpsChatJson.parseEvent(AgentRoomSseEvent(event = name, data = data))

        assertEquals(VpsChatEvent.Thinking("düşünüyorum"), ev("thinking", """{"text":"düşünüyorum"}"""))
        assertEquals(
            VpsChatEvent.ToolCall("read_file", """{"path":"a.kt"}"""),
            ev("tool_call", """{"name":"read_file","arguments":{"path":"a.kt"}}"""),
        )
        assertEquals(
            VpsChatEvent.ToolResult("read_file", ok = false, output = "not found"),
            ev("tool_result", """{"name":"read_file","ok":false,"output":"not found"}"""),
        )
        assertEquals(VpsChatEvent.AssistantMessage("Tamam"), ev("assistant_message", """{"text":"Tamam"}"""))
        assertEquals(VpsChatEvent.JobStarted("job-42"), ev("job_started", """{"jobId":"job-42"}"""))
        assertEquals(VpsChatEvent.Error("boom"), ev("error", """{"message":"boom"}"""))
        assertEquals(VpsChatEvent.Done, ev("done", ""))
    }

    @Test
    fun parseEvent_toolResultOkDefaultsToTrue() {
        val event = VpsChatJson.parseEvent(AgentRoomSseEvent("tool_result", """{"name":"x","output":"ok"}"""))
        assertEquals(VpsChatEvent.ToolResult("x", ok = true, output = "ok"), event)
    }

    @Test
    fun parseEvent_unknownNameIsIgnored() {
        assertNull(VpsChatJson.parseEvent(AgentRoomSseEvent("progress", """{"pct":50}""")))
        assertNull(VpsChatJson.parseEvent(AgentRoomSseEvent("message", """{"id":"x"}""")))
    }

    @Test
    fun parseEvent_errorWithPlainTextUsesRawData() {
        assertEquals(VpsChatEvent.Error("rate limited"), VpsChatJson.parseEvent(AgentRoomSseEvent("error", "rate limited")))
    }

    @Test
    fun parseEvent_malformedKnownEventThrows() {
        assertThrows(VpsChatException::class.java) {
            VpsChatJson.parseEvent(AgentRoomSseEvent("thinking", "{not json"))
        }
    }

    @Test
    fun parseEvent_jobStartedWithoutJobIdThrows() {
        assertThrows(VpsChatException::class.java) {
            VpsChatJson.parseEvent(AgentRoomSseEvent("job_started", "{}"))
        }
    }

    // ---- HTTP behavior (local MockWebServer) ----

    @Test
    fun createSession_postsJsonWithBearerAndParsesResponse() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s1","title":"T"}}"""))

        val session = runBlocking { client.createSession(title = "T") }

        assertEquals("s1", session.id)
        assertEquals("T", session.title)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v2/chat/sessions", req.path)
        assertEquals("Bearer tok-123", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("T", body.getString("title"))
        assertEquals(true, body.getBoolean("browserStealth"))
        assertEquals(2, body.length())
    }

    @Test
    fun createSession_sendsBrowserStealthFromSettingAndDefaultsToTrue() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s2"}}"""))
        val stealthOff =
            VpsChatClient(
                baseUrl = server.url("/").toString(),
                token = "tok",
                http = OkHttpClient(),
                browserStealthEnabled = { false },
            )

        runBlocking { stealthOff.createSession(title = "T", repo = "Suarez1907/Tessera") }

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(false, body.getBoolean("browserStealth"))
        assertEquals("T", body.getString("title"))
        assertEquals("Suarez1907/Tessera", body.getString("repo"))
    }

    @Test
    fun createSession_defaultConstructorSendsBrowserStealthTrue() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s3"}}"""))

        runBlocking { client.createSession() }

        assertEquals(true, JSONObject(server.takeRequest().body.readUtf8()).getBoolean("browserStealth"))
    }

    @Test
    fun createSessionBody_withoutBrowserStealth_keepsLegacyShape() {
        assertEquals(setOf("title"), JSONObject(VpsChatJson.createSessionBody("T", null)).keys().asSequence().toSet())
        val withFlag = JSONObject(VpsChatJson.createSessionBody("T", null, false))
        assertEquals(false, withFlag.getBoolean("browserStealth"))
        assertEquals("T", withFlag.getString("title"))
    }

    @Test
    fun listSessions_getsSessionsPath() {
        server.enqueue(MockResponse().setBody("""[{"id":"a"},{"id":"b"}]"""))

        val sessions = runBlocking { client.listSessions() }

        assertEquals(listOf("a", "b"), sessions.map { it.id })
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/v2/chat/sessions", req.path)
    }

    @Test
    fun getSession_percentEncodesIdAsOneSegment() {
        server.enqueue(MockResponse().setBody("""{"session":{"id":"a/b c"},"messages":[]}"""))

        runBlocking { client.getSession("a/b c") }

        assertEquals("/v2/chat/sessions/a%2Fb%20c", server.takeRequest().path)
    }

    @Test
    fun httpError_throwsWithStatusCodeAndTruncatedBody() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("x".repeat(500)))

        val error =
            assertThrows(VpsChatException::class.java) {
                runBlocking { client.listSessions() }
            }

        assertEquals(401, error.httpCode)
        assertTrue(error.message!!.length < 300)
    }

    @Test
    fun sendMessage_streamsEventsInOrderAndReturnsTurn() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    ": keepalive\r\n" +
                        "event: thinking\r\ndata: {\"text\":\"bakıyorum\"}\r\n\r\n" +
                        "event: tool_call\ndata: {\"name\":\"grep\",\"arguments\":{\"q\":\"x\"}}\n\n" +
                        "event: tool_result\ndata: {\"name\":\"grep\",\"ok\":true,\"output\":\"3 eşleşme\"}\n\n" +
                        "event: job_started\ndata: {\"jobId\":\"j-1\"}\n\n" +
                        "event: assistant_message\ndata: {\"text\":\"Bitti\"}\n\n" +
                        "event: done\ndata: {}\n\n",
                ),
        )
        val events = mutableListOf<VpsChatEvent>()

        val turn = runBlocking { client.sendMessage("s1", "hepsini ara") { events += it } }

        assertEquals(
            listOf(
                VpsChatEvent.Thinking("bakıyorum"),
                VpsChatEvent.ToolCall("grep", """{"q":"x"}"""),
                VpsChatEvent.ToolResult("grep", ok = true, output = "3 eşleşme"),
                VpsChatEvent.JobStarted("j-1"),
                VpsChatEvent.AssistantMessage("Bitti"),
                VpsChatEvent.Done,
            ),
            events,
        )
        assertEquals(VpsChatTurnResponse(sessionId = "s1", assistantMessage = "Bitti", jobId = "j-1"), turn)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v2/chat/sessions/s1/messages", req.path)
        assertEquals("text/event-stream", req.getHeader("Accept"))
        assertEquals("Bearer tok-123", req.getHeader("Authorization"))
        assertEquals("hepsini ara", JSONObject(req.body.readUtf8()).getString("message"))
    }

    @Test
    fun sendMessage_errorEventIsDeliveredThenThrown() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: error\ndata: {\"message\":\"model yok\"}\n\n"),
        )
        val events = mutableListOf<VpsChatEvent>()

        val error =
            assertThrows(VpsChatException::class.java) {
                runBlocking { client.sendMessage("s1", "merhaba") { events += it } }
            }

        assertEquals(listOf<VpsChatEvent>(VpsChatEvent.Error("model yok")), events)
        assertTrue(error.message!!.contains("model yok"))
    }

    @Test
    fun sendMessage_streamEndingWithoutDoneThrows() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: assistant_message\ndata: {\"text\":\"yarım\"}\n\n"),
        )
        val events = mutableListOf<VpsChatEvent>()

        assertThrows(VpsChatException::class.java) {
            runBlocking { client.sendMessage("s1", "merhaba") { events += it } }
        }

        assertEquals(listOf<VpsChatEvent>(VpsChatEvent.AssistantMessage("yarım")), events)
    }

    @Test
    fun sendMessage_nonSuccessStatusThrowsBeforeAnyEvent() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("busy"))
        val events = mutableListOf<VpsChatEvent>()

        val error =
            assertThrows(VpsChatException::class.java) {
                runBlocking { client.sendMessage("s1", "merhaba") { events += it } }
            }

        assertEquals(503, error.httpCode)
        assertTrue(events.isEmpty())
    }

    @Test
    fun sendMessage_blankMessageRejectedWithoutRequest() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.sendMessage("s1", "   ") {} }
        }
        assertEquals(0, server.requestCount)
    }
}
