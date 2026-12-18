package com.suarez.coder.vps.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ConversationalChatEngineTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `direct replies retain multi-turn history without tools`() {
        val store = store()
        val session = store.createSession()
        val seen = mutableListOf<List<ChatMessage>>()
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { prompt, messages, request, available ->
                    assertTrue(prompt.contains("Türkçe"))
                    assertEquals(6, available.size)
                    seen.add(messages)
                    ChatLlmResponse(if (request.message == "Merhaba") "Merhaba!" else "Hello again!")
                },
                ChatToolExecutor { _, _ -> error("No tools expected") },
            )
        val events = mutableListOf<ChatTurnEvent>()
        assertEquals("Merhaba!", engine.runTurn(session.id, ChatTurnRequest("Merhaba"), events::add).assistantMessage?.content)
        assertEquals(listOf("thinking", "assistant_message", "done"), events.map { it.type })
        engine.runTurn(session.id, ChatTurnRequest("Hello"))
        assertEquals(listOf("user", "assistant", "user"), seen.last().map { it.role })
        assertEquals(listOf("Merhaba", "Merhaba!", "Hello"), seen.last().map { it.content })
    }

    @Test
    fun `search results are fed back before the final answer`() {
        val store = store()
        val session = store.createSession()
        val events = mutableListOf<ChatTurnEvent>()
        var completions = 0
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, messages, _, _ ->
                    if (completions++ == 0) {
                        ChatLlmResponse(toolCalls = listOf(ChatToolCall("search-1", "web_search", """{"query":"latest"}""")))
                    } else {
                        assertEquals(listOf("user", "assistant", "tool"), messages.map { it.role })
                        assertEquals("search-1", messages.last().toolCallId)
                        assertEquals("Found a source", messages.last().content)
                        ChatLlmResponse("Here is the latest information.")
                    }
                },
                ChatToolExecutor { call, _ ->
                    assertEquals("web_search", call.name)
                    ChatToolResult("Found a source")
                },
            )
        val result = engine.runTurn(session.id, ChatTurnRequest("What is new?"), events::add)
        assertEquals("Here is the latest information.", result.assistantMessage?.content)
        assertEquals(listOf("thinking", "tool_call", "tool_result", "thinking", "assistant_message", "done"), events.map { it.type })
        assertEquals("search-1", JSONObject(events[2].payloadJson).getString("toolCallId"))
    }

    @Test
    fun `repository inspection precedes coding job delegation`() {
        val store = store()
        val session = store.createSession()
        val events = mutableListOf<ChatTurnEvent>()
        val executed = mutableListOf<String>()
        val request = ChatTurnRequest("Please change the code", "owner/repo", "main", "fast")
        var round = 0
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, messages, context, _ ->
                    assertEquals(request, context)
                    when (round++) {
                        0 -> ChatLlmResponse(toolCalls = listOf(ChatToolCall("read", "read_repo_file", """{"path":"README.md"}""")))
                        1 -> {
                            assertEquals("file contents", messages.last().content)
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("job", "start_coding_job")))
                        }
                        else -> ChatLlmResponse("The job has started.")
                    }
                },
                ChatToolExecutor { call, context ->
                    assertEquals(request, context)
                    executed.add(call.name)
                    if (call.name == "start_coding_job") ChatToolResult("Started", jobId = "job-1") else ChatToolResult("file contents")
                },
            )
        assertNull(engine.runTurn(session.id, request, events::add).error)
        assertEquals(listOf("read_repo_file", "start_coding_job"), executed)
        assertEquals("job-1", JSONObject(events.single { it.type == "job_started" }.payloadJson).getString("jobId"))
        assertEquals(listOf("user", "assistant", "tool", "assistant", "tool", "assistant"), store.getSession(session.id)!!.messages.map { it.role })
    }

    @Test
    fun `tool rounds are bounded but a final response is allowed at the limit`() {
        val store = store()
        val session = store.createSession()
        var calls = 0
        val events = mutableListOf<ChatTurnEvent>()
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, _, _, _ -> ChatLlmResponse(toolCalls = listOf(ChatToolCall("id-${calls++}", "web_search"))) },
                ChatToolExecutor { _, _ -> ChatToolResult("result") },
                maxToolRounds = 2,
            )
        val result = engine.runTurn(session.id, ChatTurnRequest("Research"), events::add)
        assertEquals("Maximum tool rounds exceeded", result.error)
        assertEquals(2, events.count { it.type == "tool_call" })
        assertEquals(listOf("error", "done"), events.takeLast(2).map { it.type })
        assertEquals(5, store.getSession(session.id)!!.messages.size)

        var step = 0
        val finalEngine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, _, _, _ ->
                    if (step++ == 0) ChatLlmResponse(toolCalls = listOf(ChatToolCall("x", "web_search"))) else ChatLlmResponse("Done")
                },
                ChatToolExecutor { _, _ -> ChatToolResult("ok") },
                maxToolRounds = 1,
            )
        assertEquals("Done", finalEngine.runTurn(session.id, ChatTurnRequest("Again")).assistantMessage?.content)
    }

    @Test
    fun `store persists sessions and returns a bounded complete-turn window`() {
        val dir = temporaryFolder.newFolder()
        val store = ConversationalChatStore(dir, historyLimit = 3)
        val session = store.createSession()
        val messages =
            listOf(
                ChatMessage(role = "user", content = "first"),
                ChatMessage(role = "assistant", toolCalls = listOf(ChatToolCall("id", "web_fetch", """{"url":"https://example.com"}"""))),
                ChatMessage(role = "tool", content = "result", toolCallId = "id"),
                ChatMessage(role = "assistant", content = "answer"),
                ChatMessage(role = "user", content = "second"),
                ChatMessage(role = "assistant", content = "answer 2"),
            )
        messages.forEach { store.appendMessage(session.id, it) }
        val reopened = ConversationalChatStore(dir, historyLimit = 3)
        assertEquals(messages, reopened.getSession(session.id)?.messages)
        assertEquals(messages.takeLast(2), reopened.history(session.id))
        assertEquals(listOf(session.id), reopened.listSessions().map { it.id })
        assertTrue(reopened.deleteSession(session.id))
        assertFalse(reopened.deleteSession(session.id))
        assertNull(ConversationalChatStore(dir).getSession(session.id))
    }

    @Test
    fun `unsupported malformed and failing tools produce tool errors without escaping`() {
        val store = store()
        val session = store.createSession()
        val events = mutableListOf<ChatTurnEvent>()
        var step = 0
        var executed = 0
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, messages, _, _ ->
                    if (step++ == 0) {
                        ChatLlmResponse(
                            toolCalls =
                                listOf(
                                    ChatToolCall("a", "shell"),
                                    ChatToolCall("b", "web_search", "not-json"),
                                    ChatToolCall("c", "web_fetch"),
                                    ChatToolCall("d", "web_search", "{} trailing"),
                                ),
                        )
                    } else {
                        assertEquals(
                            listOf("Unsupported tool", "Invalid tool arguments", "Tool execution failed", "Invalid tool arguments"),
                            messages.takeLast(4).map { it.content },
                        )
                        ChatLlmResponse("Unable to complete research.")
                    }
                },
                ChatToolExecutor { _, _ ->
                    executed++
                    throw IllegalStateException("private details")
                },
            )
        assertNull(engine.runTurn(session.id, ChatTurnRequest("Look this up"), events::add).error)
        assertEquals(1, executed)
        assertEquals(4, events.count { it.type == "tool_result" && JSONObject(it.payloadJson).getBoolean("isError") })
        assertFalse(events.any { it.payloadJson.contains("private details") })
    }

    @Test
    fun `disconnected event consumer and repeated job calls leave complete history`() {
        val store = store()
        val session = store.createSession()
        var completions = 0
        var jobs = 0
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, messages, _, _ ->
                    if (completions++ == 0) {
                        ChatLlmResponse(toolCalls = listOf(ChatToolCall("a", "start_coding_job"), ChatToolCall("b", "start_coding_job")))
                    } else {
                        assertEquals("A coding job was already requested in this turn", messages.last().content)
                        ChatLlmResponse("Started one job")
                    }
                },
                ChatToolExecutor { _, _ ->
                    jobs++
                    ChatToolResult("Started", jobId = "job-1")
                },
            )
        val result =
            engine.runTurn(session.id, ChatTurnRequest("Change the code")) {
                if (it.type == "tool_call") throw IllegalStateException("Disconnected")
            }
        assertEquals("Started one job", result.assistantMessage?.content)
        assertEquals(1, jobs)
        assertEquals(listOf("user", "assistant", "tool", "tool", "assistant"), store.getSession(session.id)!!.messages.map { it.role })
    }

    @Test
    fun `concurrent turns on the same session do not interleave`() {
        val store = store()
        val session = store.createSession()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine =
            ConversationalChatEngine(
                store,
                ChatLlmClient { _, _, request, _ ->
                    if (request.message == "first") {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    ChatLlmResponse(request.message)
                },
                ChatToolExecutor { _, _ -> error("No tools expected") },
            )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<ChatTurnResult> { engine.runTurn(session.id, ChatTurnRequest("first")) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = executor.submit<ChatTurnResult> { engine.runTurn(session.id, ChatTurnRequest("second")) }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("first", "first", "second", "second"), store.getSession(session.id)!!.messages.map { it.content })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun store() = ConversationalChatStore(temporaryFolder.newFolder())
}
