package com.suarez.coder.vps.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationalChatConfirmationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** What a well-behaved model does for a prompt. The fake model stands in for the LLM. */
    private enum class Intent { CHAT, REPO_READ, RESEARCH, CODE }

    private class Run(
        val executed: MutableList<ChatToolCall> = mutableListOf(),
        val prompts: MutableList<String> = mutableListOf(),
    ) {
        val tools =
            ChatToolExecutor { call, _ ->
                executed.add(call)
                if (call.name == ConversationalChatEngine.START_CODING_JOB) {
                    ChatToolResult("Coding job started", jobId = "job-${executed.size}")
                } else {
                    ChatToolResult("tool output")
                }
            }

        fun model(plan: (String) -> Intent) =
            ChatLlmClient { prompt, messages, request, _ ->
                prompts.add(prompt)
                val last = messages.last()
                if (last.role == "tool") {
                    ChatLlmResponse("Answer after tool: ${last.content}")
                } else {
                    when (plan(request.message)) {
                        Intent.CHAT -> ChatLlmResponse("Cevap / Answer")
                        Intent.REPO_READ ->
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("read-${messages.size}", "read_repo_file", """{"path":"README.md"}""")))
                        Intent.RESEARCH ->
                            ChatLlmResponse(toolCalls = listOf(ChatToolCall("web-${messages.size}", "web_search", """{"query":"latest"}""")))
                        Intent.CODE ->
                            ChatLlmResponse(
                                toolCalls =
                                    listOf(
                                        ChatToolCall(
                                            "job-${messages.size}",
                                            ConversationalChatEngine.START_CODING_JOB,
                                            JSONObject().put("prompt", request.message).toString(),
                                        ),
                                    ),
                            )
                    }
                }
            }
    }

    private fun repo(message: String) = ChatTurnRequest(message, repo = "Suarez1907/Tessera", baseBranch = "main")

    private fun types(events: List<ChatTurnEvent>) = events.map { it.type }

    private fun payload(events: List<ChatTurnEvent>, type: String): JSONObject =
        JSONObject(events.single { it.type == type }.payloadJson)

    @Test
    fun `turkish and english questions and research never propose a coding job`() {
        val cases =
            listOf(
                "Merhaba, nasılsın?" to Intent.CHAT,
                "What is the latest Kotlin version?" to Intent.RESEARCH,
                "Kotlin'in son sürümü nedir?" to Intent.RESEARCH,
                "Bu repoda 429 hatasında yedek modele geçiliyor mu?" to Intent.REPO_READ,
                "Is there a fallback for HTTP 429 in this repo?" to Intent.REPO_READ,
                "Explain how the planner works" to Intent.REPO_READ,
            )
        for ((message, intent) in cases) {
            val store = ConversationalChatStore(temporaryFolder.newFolder())
            val session = store.createSession()
            val run = Run()
            val engine = ConversationalChatEngine(store, run.model { intent }, run.tools, requireCodingJobConfirmation = true)
            val result = engine.runTurn(session.id, repo(message))

            assertNull(message, result.error)
            assertNull(message, store.getSession(session.id)?.pendingConfirmation)
            assertFalse(message, run.executed.any { it.name == ConversationalChatEngine.START_CODING_JOB })
            if (intent == Intent.RESEARCH) assertEquals(message, listOf("web_search"), run.executed.map { it.name })
            if (intent == Intent.REPO_READ) assertEquals(message, listOf("read_repo_file"), run.executed.map { it.name })
        }
    }

    @Test
    fun `turkish and english code requests wait for confirmation and then run once`() {
        val messages =
            listOf(
                "Fix the null check in ChatStore",
                "Bu hatayı düzeltir misin?",
                "README'ye yeni bir bölüm ekle",
                "Please open a pull request for the fix",
                "Yeni bir test yazar mısın?",
            )
        for (message in messages) {
            val store = ConversationalChatStore(temporaryFolder.newFolder())
            val session = store.createSession()
            val run = Run()
            val engine = ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true)

            val proposal = mutableListOf<ChatTurnEvent>()
            val result = engine.runTurn(session.id, repo(message), proposal::add)
            assertNull(message, result.error)
            assertEquals(message, listOf("thinking", "tool_call", "confirmation_required", "done"), types(proposal))
            assertTrue(message, run.executed.isEmpty())
            val turnId = payload(proposal, "confirmation_required").getString("turnId")
            assertEquals(message, message, payload(proposal, "confirmation_required").getString("prompt"))

            val answered = mutableListOf<ChatTurnEvent>()
            val confirmed = engine.confirmCodingJob(session.id, turnId, accept = true, answered::add)
            assertNull(message, confirmed.error)
            assertEquals(message, listOf(ConversationalChatEngine.START_CODING_JOB), run.executed.map { it.name })
            assertEquals(message, "job-1", payload(answered, "job_started").getString("jobId"))
            assertNull(message, store.getSession(session.id)?.pendingConfirmation)
        }
    }

    @Test
    fun `declined proposal runs nothing and the model still answers`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val engine = ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true)
        val proposal = mutableListOf<ChatTurnEvent>()
        engine.runTurn(session.id, repo("Kodu değiştir"), proposal::add)

        val answer = engine.confirmCodingJob(session.id, payload(proposal, "confirmation_required").getString("turnId"), accept = false)

        assertNull(answer.error)
        assertTrue(run.executed.isEmpty())
        assertEquals("Answer after tool: The user declined to start the coding job.", answer.assistantMessage?.content)
        assertNull(store.getSession(session.id)?.pendingConfirmation)
    }

    @Test
    fun `question wrongly routed to a coding job is vetoed without a confirmation`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val events = mutableListOf<ChatTurnEvent>()
        val engine = ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true)

        val result = engine.runTurn(session.id, repo("Bu repoda 429 hatasında yedek modele geçiliyor mu?"), events::add)

        assertNull(result.error)
        assertTrue(run.executed.isEmpty())
        assertNull(store.getSession(session.id)?.pendingConfirmation)
        assertTrue(payload(events, "tool_result").getBoolean("isError"))
        assertFalse(types(events).contains("confirmation_required"))
    }

    @Test
    fun `coding request without a selected repository is vetoed`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val engine = ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true)

        engine.runTurn(session.id, ChatTurnRequest("Fix the bug"))

        assertTrue(run.executed.isEmpty())
        assertNull(store.getSession(session.id)?.pendingConfirmation)
    }

    @Test
    fun `pending proposal survives a restart and still runs only after confirmation`() {
        val dir = temporaryFolder.newFolder()
        val firstRun = Run()
        val first = ConversationalChatEngine(ConversationalChatStore(dir), firstRun.model { Intent.CODE }, firstRun.tools, requireCodingJobConfirmation = true)
        val sessionId = ConversationalChatStore(dir).createSession().id
        val proposal = mutableListOf<ChatTurnEvent>()
        first.runTurn(sessionId, repo("Fix the null check in ChatStore"), proposal::add)
        assertTrue(firstRun.executed.isEmpty())

        val restartedRun = Run()
        val restarted =
            ConversationalChatEngine(ConversationalChatStore(dir), restartedRun.model { Intent.CHAT }, restartedRun.tools, requireCodingJobConfirmation = true)
        val turnId = payload(proposal, "confirmation_required").getString("turnId")
        val answer = restarted.confirmCodingJob(sessionId, turnId, accept = true)

        assertNull(answer.error)
        assertEquals(listOf(ConversationalChatEngine.START_CODING_JOB), restartedRun.executed.map { it.name })
        assertNull(ConversationalChatStore(dir).getSession(sessionId)?.pendingConfirmation)
    }

    @Test
    fun `confirmation cannot run twice or for a different turn`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val engine = ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true)
        val proposal = mutableListOf<ChatTurnEvent>()
        engine.runTurn(session.id, repo("Add a retry to the client"), proposal::add)
        val turnId = payload(proposal, "confirmation_required").getString("turnId")

        assertNotNull(engine.confirmCodingJob(session.id, "other-turn", accept = true).error)
        assertTrue(run.executed.isEmpty())

        assertNull(engine.confirmCodingJob(session.id, turnId, accept = true).error)
        assertNotNull(engine.confirmCodingJob(session.id, turnId, accept = true).error)
        assertEquals(1, run.executed.size)
    }

    @Test
    fun `unanswered proposal is superseded by a new message without running the job`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val plan = mutableMapOf<String, Intent>("Fix the bug in ChatStore" to Intent.CODE, "Merhaba" to Intent.CHAT)
        val engine = ConversationalChatEngine(store, run.model { plan.getValue(it) }, run.tools, requireCodingJobConfirmation = true)
        engine.runTurn(session.id, repo("Fix the bug in ChatStore"))
        assertNotNull(store.getSession(session.id)?.pendingConfirmation)

        val reply = engine.runTurn(session.id, repo("Merhaba"))

        assertEquals("Cevap / Answer", reply.assistantMessage?.content)
        assertNull(store.getSession(session.id)?.pendingConfirmation)
        assertTrue(run.executed.isEmpty())
        val superseded = store.getSession(session.id)!!.messages.single { it.role == "tool" }
        assertEquals(ConversationalChatEngine.SUPERSEDED_TOOL_RESULT, superseded.content)
    }

    @Test
    fun `stale proposal times out and the job does not start`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        val proposing =
            ConversationalChatEngine(store, run.model { Intent.CODE }, run.tools, requireCodingJobConfirmation = true, nowMs = { 1_000L })
        val proposal = mutableListOf<ChatTurnEvent>()
        proposing.runTurn(session.id, repo("Fix the bug"), proposal::add)
        val turnId = payload(proposal, "confirmation_required").getString("turnId")
        val lateEngine =
            ConversationalChatEngine(
                store,
                run.model { Intent.CHAT },
                run.tools,
                requireCodingJobConfirmation = true,
                nowMs = { 1_000L + ConversationalChatEngine.CONFIRMATION_TIMEOUT_MS + 1 },
            )

        val answer = lateEngine.confirmCodingJob(session.id, turnId, accept = true)

        assertNull(answer.error)
        assertTrue(run.executed.isEmpty())
        val timedOut = store.getSession(session.id)!!.messages.single { it.role == "tool" }
        assertTrue(timedOut.content.contains("timed out"))
    }

    @Test
    fun `a second coding job in the same turn is refused`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        var step = 0
        val llm =
            ChatLlmClient { _, messages, _, _ ->
                if (step++ == 0) {
                    ChatLlmResponse(toolCalls = listOf(ChatToolCall("a", "start_coding_job"), ChatToolCall("b", "start_coding_job")))
                } else {
                    assertEquals("A coding job was already requested in this turn", messages.last().content)
                    ChatLlmResponse("Waiting for you to confirm.")
                }
            }
        val engine = ConversationalChatEngine(store, llm, run.tools, requireCodingJobConfirmation = true)
        val events = mutableListOf<ChatTurnEvent>()
        val result = engine.runTurn(session.id, repo("Fix the bug in ChatStore"), events::add)

        assertNull(result.error)
        assertTrue(types(events).contains("confirmation_required"))
        assertTrue(run.executed.isEmpty())
    }

    @Test
    fun `tool calls left open by a crash are answered before the next model request`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        store.appendMessage(session.id, ChatMessage(role = "user", content = "search"))
        store.appendMessage(session.id, ChatMessage(role = "assistant", toolCalls = listOf(ChatToolCall("x", "web_search"))))
        val run = Run()
        var seen: List<ChatMessage> = emptyList()
        val llm =
            ChatLlmClient { _, messages, _, _ ->
                seen = messages
                ChatLlmResponse("Merhaba")
            }
        ConversationalChatEngine(store, llm, run.tools, requireCodingJobConfirmation = true).runTurn(session.id, repo("Merhaba"))

        assertEquals(listOf("user", "assistant", "tool", "user"), seen.map { it.role })
        assertEquals("x", seen[2].toolCallId)
        assertTrue(run.executed.isEmpty())
    }

    @Test
    fun `system prompt asks for the user's language, read-only inspection, and confirmed coding jobs`() {
        val store = ConversationalChatStore(temporaryFolder.newFolder())
        val session = store.createSession()
        val run = Run()
        ConversationalChatEngine(store, run.model { Intent.CHAT }, run.tools).runTurn(session.id, repo("Merhaba"))

        val prompt = run.prompts.single()
        assertTrue(prompt.contains("Türkçe"))
        assertTrue(prompt.contains("English"))
        assertTrue(prompt.contains("read_repo_file"))
        assertTrue(prompt.contains("grep_repo"))
        assertTrue(prompt.contains("web_search"))
        assertTrue(prompt.contains("start_coding_job"))
        assertTrue(prompt.contains("Never call it for a question"))
    }
}
