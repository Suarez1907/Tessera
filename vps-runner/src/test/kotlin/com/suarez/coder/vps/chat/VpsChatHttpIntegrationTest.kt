package com.suarez.coder.vps.chat

import com.suarez.coder.vps.VpsHttpServer
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobEngine
import com.suarez.coder.vps.VpsLocalTools
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs a real [VpsHttpServer] on port 0 and drives the `/v2/chat/sessions` contract end to end: auth, session CRUD,
 * async turns, SSE with `Last-Event-ID` replay, the coding-job confirmation gate, cancel and repo reads.
 */
class VpsChatHttpIntegrationTest {
    private var server: VpsHttpServer? = null
    private val root: File = Files.createTempDirectory("vps-chat-http-").toFile()
    private val client =
        OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
        root.deleteRecursively()
    }

    private data class Sse(val id: Long, val type: String, val data: JSONObject)

    private val idleEngine =
        object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("noop", JSONObject().put("message", "hazır"))
            }
        }

    private fun start(
        llm: ChatLlmClient? = null,
        chatModel: ChatModelConfig? = TEST_MODEL,
        externalTools: Map<String, ChatToolExecutor> = emptyMap(),
        toolFactory: ((String, String, File) -> VpsLocalTools)? = null,
    ): VpsHttpServer {
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = TOKEN,
                engine = idleEngine,
                keepAliveMs = 100L,
                toolWorkspacesRoot = root,
                toolWorktreeFactory = toolFactory,
                chatLlm = llm,
                chatModel = chatModel,
                chatExternalTools = externalTools,
            )
        s.start()
        server = s
        return s
    }

    private fun url(s: VpsHttpServer, path: String) = "http://127.0.0.1:${s.port}$path"

    private fun call(
        s: VpsHttpServer,
        method: String,
        path: String,
        body: String? = null,
        auth: String? = "Bearer $TOKEN",
    ): Pair<Int, JSONObject> {
        val b = Request.Builder().url(url(s, path))
        if (auth != null) b.header("Authorization", auth)
        when (method) {
            "POST" -> b.post((body ?: "").toRequestBody(JSON))
            "DELETE" -> b.delete()
            else -> b.get()
        }
        client.newCall(b.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            return response.code to (if (text.isBlank()) JSONObject() else JSONObject(text))
        }
    }

    private fun createSession(s: VpsHttpServer, body: String = """{"repo":"Suarez1907/coder","baseBranch":"main"}"""): String {
        val (code, json) = call(s, "POST", "/v2/chat/sessions", body)
        assertEquals(201, code)
        return json.getString("sessionId")
    }

    private fun sendMessage(
        s: VpsHttpServer,
        sessionId: String,
        text: String,
        clientMessageId: String,
    ): Pair<Int, JSONObject> =
        call(
            s,
            "POST",
            "/v2/chat/sessions/$sessionId/messages",
            JSONObject().put("text", text).put("clientMessageId", clientMessageId).toString(),
        )

    /** Opens the SSE stream. The caller reads it with [readEvents] and closes the response. */
    private fun openEvents(
        s: VpsHttpServer,
        sessionId: String,
        lastEventId: Long? = null,
    ): Response {
        val b = Request.Builder().url(url(s, "/v2/chat/sessions/$sessionId/events")).header("Authorization", "Bearer $TOKEN")
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId.toString())
        return client.newCall(b.build()).execute()
    }

    /** Reads SSE frames until [stopAfter] returns true for the frames read so far, or the stream ends. */
    private fun readEvents(
        response: Response,
        stopAfter: (List<Sse>) -> Boolean,
    ): List<Sse> {
        val source = response.body!!.source()
        val events = mutableListOf<Sse>()
        var id = 0L
        var type = ""
        var data = ""
        while (true) {
            val line = source.readUtf8Line() ?: break
            when {
                line.isEmpty() -> {
                    if (type.isNotEmpty()) {
                        events += Sse(id, type, JSONObject(data))
                        if (stopAfter(events)) break
                    }
                    id = 0L
                    type = ""
                    data = ""
                }

                line.startsWith("id: ") -> id = line.removePrefix("id: ").toLong()
                line.startsWith("event: ") -> type = line.removePrefix("event: ")
                line.startsWith("data: ") -> data = line.removePrefix("data: ")
                else -> Unit
            }
        }
        return events
    }

    private fun untilTurnDone(events: List<Sse>) = events.any { it.type == "turn_done" }

    private fun List<Sse>.types() = map { it.type }

    @Test
    fun chat_host_offers_and_runs_web_and_browser_tools_by_default() {
        // No chatExternalTools argument: the server's own default must register the live web and browser tools.
        val offered = mutableListOf<Set<String>>()
        var step = 0
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = TOKEN,
                engine = idleEngine,
                keepAliveMs = 100L,
                toolWorkspacesRoot = root,
                chatLlm =
                    ChatLlmClient { _, _, _, available ->
                        offered += available
                        if (step++ == 0) {
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("f1", "web_fetch", """{"url":"http://127.0.0.1/admin"}""")))
                        } else {
                            ChatLlmResponse("I could not read that page.")
                        }
                    },
                chatModel = TEST_MODEL,
            )
        s.start()
        server = s
        val sid = createSession(s, body = """{"baseBranch":"main"}""")
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "Read the admin page", "a1").first)
        val events = stream.use { readEvents(it, ::untilTurnDone) }

        assertTrue(offered.first().containsAll(setOf("web_search", "web_fetch", "browser_open")))
        val result = events.first { it.type == "tool_result" }.data
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.getString("summary").contains("SSRF"))
        assertTrue(events.any { it.type == "message_done" })
    }

    @Test
    fun every_chat_route_requires_the_runner_bearer_token() {
        val s = start(llm = ChatLlmClient { _, _, _, _ -> ChatLlmResponse("unused") })
        val sid = createSession(s)
        val routes =
            listOf(
                "POST" to "/v2/chat/sessions",
                "GET" to "/v2/chat/sessions",
                "GET" to "/v2/chat/sessions/$sid",
                "DELETE" to "/v2/chat/sessions/$sid",
                "POST" to "/v2/chat/sessions/$sid/messages",
                "GET" to "/v2/chat/sessions/$sid/events",
                "POST" to "/v2/chat/sessions/$sid/cancel",
                "POST" to "/v2/chat/sessions/$sid/confirm",
            )
        for ((method, path) in routes) {
            val (none, noneBody) = call(s, method, path, body = "{}", auth = null)
            assertEquals("$method $path without token", 401, none)
            assertFalse(noneBody.getBoolean("ok"))
            val (wrong, _) = call(s, method, path, body = "{}", auth = "Bearer yanlis")
            assertEquals("$method $path with wrong token", 401, wrong)
        }
        assertEquals(200, call(s, "GET", "/v2/chat/sessions/$sid").first)
    }

    @Test
    fun session_create_list_get_and_delete() {
        val s = start(llm = ChatLlmClient { _, _, _, _ -> ChatLlmResponse("unused") })
        val (code, created) =
            call(
                s,
                "POST",
                "/v2/chat/sessions",
                """{"repo":"Suarez1907/Tessera","baseBranch":"main","modelProfile":"default","maxBudgetUsd":0.35}""",
            )
        assertEquals(201, code)
        assertTrue(created.getString("sessionId").matches(Regex("chat-[0-9a-f]{12}")))
        assertTrue(created.getLong("createdAtMs") > 0)
        val sid = created.getString("sessionId")

        val (emptyCode, emptyCreated) = call(s, "POST", "/v2/chat/sessions", "")
        assertEquals(201, emptyCode)
        val otherSid = emptyCreated.getString("sessionId")

        val (listCode, listed) = call(s, "GET", "/v2/chat/sessions")
        assertEquals(200, listCode)
        val ids = (0 until listed.getJSONArray("sessions").length()).map { listed.getJSONArray("sessions").getJSONObject(it).getString("sessionId") }
        assertTrue(ids.containsAll(listOf(sid, otherSid)))

        val (getCode, got) = call(s, "GET", "/v2/chat/sessions/$sid")
        assertEquals(200, getCode)
        assertEquals(0, got.getJSONArray("messages").length())
        assertEquals(0.0, got.getDouble("costUsd"), 0.0)
        assertEquals(0L, got.getLong("lastEventId"))

        assertEquals(200, call(s, "DELETE", "/v2/chat/sessions/$sid").first)
        assertEquals(404, call(s, "GET", "/v2/chat/sessions/$sid").first)
        assertEquals(404, call(s, "DELETE", "/v2/chat/sessions/$sid").first)
    }

    @Test
    fun invalid_session_fields_and_unknown_sessions_are_rejected() {
        val s = start(llm = ChatLlmClient { _, _, _, _ -> ChatLlmResponse("unused") })
        assertEquals(422, call(s, "POST", "/v2/chat/sessions", """{"repo":"../etc/passwd"}""").first)
        assertEquals(422, call(s, "POST", "/v2/chat/sessions", """{"baseBranch":"-evil"}""").first)
        assertEquals(422, call(s, "POST", "/v2/chat/sessions", """{"maxBudgetUsd":-1}""").first)
        assertEquals(404, call(s, "GET", "/v2/chat/sessions/chat-000000000000").first)
        assertEquals(404, call(s, "GET", "/v2/chat/sessions/..%2Fsecret").first)
        val sid = createSession(s)
        assertEquals(400, call(s, "POST", "/v2/chat/sessions/$sid/messages", """{"text":"  ","clientMessageId":"a1"}""").first)
        assertEquals(400, call(s, "POST", "/v2/chat/sessions/$sid/messages", """{"text":"hi"}""").first)
        assertEquals(413, call(s, "POST", "/v2/chat/sessions/$sid/messages", JSONObject().put("text", "x".repeat(16_001)).put("clientMessageId", "big").toString()).first)
    }

    @Test
    fun message_returns_202_streams_the_turn_and_replays_after_last_event_id() {
        val s = start(llm = ChatLlmClient { _, _, request, _ -> ChatLlmResponse("Merhaba! (${request.message})") })
        val sid = createSession(s)

        val stream = openEvents(s, sid)
        val (code, accepted) = sendMessage(s, sid, "Merhaba", "a1")
        assertEquals(202, code)
        assertEquals("turn-1", accepted.getString("turnId"))
        assertEquals("a1", accepted.getString("clientMessageId"))

        val live = stream.use { readEvents(it, ::untilTurnDone) }
        assertEquals(listOf("turn_started", "route_decided", "delta", "message_done", "turn_done"), live.types())
        assertTrue(live.all { it.data.getString("turnId") == "turn-1" && it.data.getString("clientMessageId") == "a1" })
        assertEquals("chat", live[1].data.getString("route"))
        assertEquals("Merhaba! (Merhaba)", live[3].data.getString("text"))
        assertEquals(live.map { it.id }.sorted(), live.map { it.id })
        assertEquals(live.size.toLong(), live.last().id)

        // Reconnect after the route event: only the events above that id come back.
        val afterRoute = live[1].id
        val replay = openEvents(s, sid, lastEventId = afterRoute).use { readEvents(it, ::untilTurnDone) }
        assertEquals(listOf("delta", "message_done", "turn_done"), replay.types())
        assertEquals(live[2].id, replay.first().id)

        val (getCode, got) = call(s, "GET", "/v2/chat/sessions/$sid")
        assertEquals(200, getCode)
        val messages = got.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("Merhaba", messages.getJSONObject(0).getString("text"))
        assertEquals("turn-1", messages.getJSONObject(0).getString("turnId"))
        assertEquals("assistant", messages.getJSONObject(1).getString("role"))
        assertEquals("chat", messages.getJSONObject(1).getString("route"))
        assertEquals(live.last().id, got.getLong("lastEventId"))
    }

    @Test
    fun a_retried_client_message_id_is_not_answered_twice() {
        val llmCalls = AtomicInteger()
        val s = start(llm = ChatLlmClient { _, _, _, _ -> llmCalls.incrementAndGet().let { ChatLlmResponse("once") } })
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals("turn-1", sendMessage(s, sid, "hi", "dup").second.getString("turnId"))
        stream.use { readEvents(it, ::untilTurnDone) }

        val (code, again) = sendMessage(s, sid, "hi", "dup")
        assertEquals(202, code)
        assertEquals("turn-1", again.getString("turnId"))
        assertEquals(1, llmCalls.get())
        assertEquals(2, call(s, "GET", "/v2/chat/sessions/$sid").second.getJSONArray("messages").length())
    }

    @Test
    fun a_second_message_during_a_turn_gets_409_and_cancel_stops_the_turn() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val s =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        ChatLlmResponse("late answer that must not be shown")
                    },
            )
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "first", "a1").first)
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val (busyCode, busy) = sendMessage(s, sid, "second", "a2")
        assertEquals(409, busyCode)
        assertEquals("turn_in_progress", busy.getString("error"))
        assertEquals("turn-1", busy.getString("turnId"))

        val (cancelCode, cancelled) = call(s, "POST", "/v2/chat/sessions/$sid/cancel", "{}")
        assertEquals(200, cancelCode)
        assertTrue(cancelled.getBoolean("cancelled"))
        release.countDown()

        val events = stream.use { readEvents(it, ::untilTurnDone) }
        val error = events.single { it.type == "turn_error" }
        assertEquals("cancelled", error.data.getString("code"))
        assertFalse(events.any { it.type == "message_done" })
        assertEquals("turn_done", events.last().type)

        val messages = call(s, "GET", "/v2/chat/sessions/$sid").second.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))

        assertFalse(call(s, "POST", "/v2/chat/sessions/$sid/cancel", "{}").second.getBoolean("cancelled"))
    }

    @Test
    fun coding_job_waits_for_confirm_and_then_starts_a_real_job() {
        var step = 0
        val s =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        if (step++ == 0) {
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("job-call", "start_coding_job", """{"prompt":"Add a unit test"}""")))
                        } else {
                            ChatLlmResponse("Job is running.")
                        }
                    },
            )
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "Add a test please", "a1").first)

        val confirmation = ArrayList<Sse>()
        val events =
            stream.use {
                readEvents(it) { batch ->
                    if (batch.any { e -> e.type == "confirmation_required" } && confirmation.isEmpty()) {
                        confirmation += batch.first { e -> e.type == "confirmation_required" }
                        // Nothing has started until the user answers.
                        assertTrue(s.registry.jobs.isEmpty())
                        val (confirmCode, _) = call(s, "POST", "/v2/chat/sessions/$sid/confirm", JSONObject().put("turnId", "turn-1").put("accept", true).toString())
                        assertEquals(200, confirmCode)
                    }
                    untilTurnDone(batch)
                }
            }

        val required = confirmation.single().data
        assertEquals("start_coding_job", required.getString("action"))
        assertEquals("Add a unit test", required.getString("prompt"))
        assertTrue(required.getString("branch").startsWith("feat/chat-"))

        val jobStarted = events.single { it.type == "job_started" }.data
        val jobId = jobStarted.getString("jobId")
        assertEquals(required.getString("branch"), jobStarted.getString("branch"))
        assertTrue(events.any { it.type == "tool_result" && it.data.getBoolean("ok") })
        assertEquals(listOf("turn_done"), events.takeLast(1).types())

        val job = s.registry.jobs[jobId]
        assertNotNull(job)
        assertEquals("Suarez1907/coder", job!!.spec.repo)
        assertEquals("main", job.spec.baseBranch)
        assertEquals(required.getString("branch"), job.spec.newBranch)
        assertEquals(listOf("planner", "worker"), job.spec.bindings.map { it.role })
        assertFalse(events.joinToString("\n") { it.data.toString() }.contains(TEST_MODEL.apiKey))
    }

    @Test
    fun declining_a_confirmation_starts_no_job() {
        var step = 0
        val s =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        if (step++ == 0) {
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("job-call", "start_coding_job", """{"prompt":"Refactor"}""")))
                        } else {
                            ChatLlmResponse("Okay, I will not change the code.")
                        }
                    },
            )
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "Refactor it", "a1").first)
        var answered = false
        val events =
            stream.use {
                readEvents(it) { batch ->
                    if (!answered && batch.any { e -> e.type == "confirmation_required" }) {
                        answered = true
                        assertEquals(409, call(s, "POST", "/v2/chat/sessions/$sid/confirm", JSONObject().put("turnId", "turn-9").put("accept", true).toString()).first)
                        assertEquals(200, call(s, "POST", "/v2/chat/sessions/$sid/confirm", JSONObject().put("turnId", "turn-1").put("accept", false).toString()).first)
                    }
                    untilTurnDone(batch)
                }
            }
        assertFalse(events.any { it.type == "job_started" })
        assertTrue(s.registry.jobs.isEmpty())
        assertTrue(events.any { it.type == "message_done" })
    }

    @Test
    fun confirm_without_a_pending_coding_job_is_a_conflict() {
        val s = start(llm = ChatLlmClient { _, _, _, _ -> ChatLlmResponse("hi") })
        val sid = createSession(s)
        val (code, body) = call(s, "POST", "/v2/chat/sessions/$sid/confirm", JSONObject().put("turnId", "turn-1").put("accept", true).toString())
        assertEquals(409, code)
        assertEquals("no_pending_confirmation", body.getString("error"))
    }

    @Test
    fun repo_tools_read_and_search_the_checkout_and_clean_it_up() {
        var checkoutDir: File? = null
        var step = 0
        val s =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        when (step++) {
                            0 -> ChatLlmResponse(toolCalls = listOf(ChatToolCall("read", "read_repo_file", """{"path":"src/Foo.kt"}""")))
                            1 -> ChatLlmResponse(toolCalls = listOf(ChatToolCall("grep", "grep_repo", """{"query":"hello"}""")))
                            else -> ChatLlmResponse("The function is hello().")
                        }
                    },
                toolFactory = { _, branch, dir ->
                    assertEquals("main", branch)
                    checkoutDir = dir
                    File(dir, "src").mkdirs()
                    File(dir, "src/Foo.kt").writeText("fun hello() = 1\n")
                    VpsLocalTools(dir, envProvider = { null })
                },
            )
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "Where is hello?", "a1").first)
        val events = stream.use { readEvents(it, ::untilTurnDone) }

        assertEquals("repo_read", events.first { it.type == "route_decided" }.data.getString("route"))
        val results = events.filter { it.type == "tool_result" }
        assertEquals(2, results.size)
        assertTrue(results.all { it.data.getBoolean("ok") })
        assertTrue(results[0].data.getString("summary").contains("fun hello()"))
        assertTrue(results[1].data.getString("summary").contains("hello"))
        assertEquals("message_done", events[events.size - 2].type)
        assertFalse("checkout must be removed when the turn ends", checkoutDir!!.exists())
    }

    @Test
    fun web_tools_without_a_hook_report_unavailable_and_hooks_return_sources() {
        var step = 0
        val s =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        if (step++ == 0) {
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("s1", "web_search", """{"query":"tessera"}""")))
                        } else {
                            ChatLlmResponse("Here is the answer.")
                        }
                    },
                externalTools =
                    mapOf(
                        "web_search" to
                            ChatToolExecutor { _, _ ->
                                ChatToolResult("Found the Tessera docs.", sources = listOf(ChatSource("Tessera docs", "https://example.com/tessera")))
                            },
                    ),
            )
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "What is Tessera?", "a1").first)
        val events = stream.use { readEvents(it, ::untilTurnDone) }
        assertEquals("web_research", events.first { it.type == "route_decided" }.data.getString("route"))
        assertEquals("https://example.com/tessera", events.first { it.type == "tool_result" }.data.getJSONArray("sources").getJSONObject(0).getString("url"))
        val done = events.first { it.type == "message_done" }.data
        assertEquals("https://example.com/tessera", done.getJSONArray("sources").getJSONObject(0).getString("url"))

        // Without a hook, the same tool reports unavailable instead of failing the turn.
        var calls = 0
        val bare =
            start(
                llm =
                    ChatLlmClient { _, _, _, _ ->
                        if (calls++ == 0) ChatLlmResponse(toolCalls = listOf(ChatToolCall("b1", "browser_open", """{"url":"https://example.com"}"""))) else ChatLlmResponse("Done without browsing.")
                    },
            )
        val bareSid = createSession(bare)
        val bareStream = openEvents(bare, bareSid)
        sendMessage(bare, bareSid, "Open it", "a1")
        val bareEvents = bareStream.use { readEvents(it, ::untilTurnDone) }
        val result = bareEvents.first { it.type == "tool_result" }.data
        assertFalse(result.getBoolean("ok"))
        assertEquals("message_done", bareEvents[bareEvents.size - 2].type)
    }

    @Test
    fun a_missing_chat_model_reports_model_unavailable() {
        val s = start(chatModel = null)
        val sid = createSession(s)
        val stream = openEvents(s, sid)
        assertEquals(202, sendMessage(s, sid, "Merhaba", "a1").first)
        val events = stream.use { readEvents(it, ::untilTurnDone) }
        assertEquals("model_unavailable", events.first { it.type == "turn_error" }.data.getString("code"))
        assertEquals("turn_done", events.last().type)
        assertNull(events.firstOrNull { it.type == "message_done" })
    }

    companion object {
        private const val TOKEN = "sekret"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val TEST_MODEL = ChatModelConfig(baseUrl = "http://127.0.0.1:9/v1", apiKey = "sk-test-chat-key-123", model = "test-model")
    }
}
