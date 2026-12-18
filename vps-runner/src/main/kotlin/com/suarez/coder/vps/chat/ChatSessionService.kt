package com.suarez.coder.vps.chat

import com.suarez.coder.vps.VpsLocalTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock

/** A repo checkout for read-only tools, with the function that removes it after the turn. */
class ChatRepoCheckout(
    val tools: VpsLocalTools,
    val close: () -> Unit,
)

sealed interface ChatSendOutcome {
    data class Accepted(val turnId: String, val clientMessageId: String, val duplicate: Boolean) : ChatSendOutcome

    data class Busy(val turnId: String) : ChatSendOutcome

    data object NotFound : ChatSendOutcome
}

enum class ChatConfirmOutcome { OK, NO_PENDING, NOT_FOUND }

/**
 * Owns chat sessions for the HTTP layer: one turn at a time per session, SSE event log, confirmation gate and cancel.
 *
 * Turns run on [scope]. The [ConversationalChatEngine] does the model and tool loop. This class maps the engine's
 * events onto the wire events in `docs/chat-sessions-contract.md`, and records what the engine does not report:
 * the turn id, the route, sources and job branches.
 */
class ChatSessionService(
    private val store: ConversationalChatStore,
    private val llm: ChatLlmClient,
    private val scope: CoroutineScope,
    private val redact: (String) -> String,
    private val openRepo: ((repo: String, branch: String) -> ChatRepoCheckout)? = null,
    private val codingJobAvailable: Boolean = false,
    private val startCodingJob: (repo: String, baseBranch: String, branch: String, prompt: String) -> String = { _, _, _, _ ->
        error("Coding jobs are not configured")
    },
    private val externalTools: Map<String, ChatToolExecutor> = emptyMap(),
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS,
) {
    private class ActiveTurn(
        val turnId: String,
        val clientMessageId: String,
    ) {
        @Volatile var cancelled = false

        /** Set while the turn waits for `/confirm`. Guarded by the service lock. */
        var pendingConfirmation: CompletableFuture<Boolean>? = null
    }

    /** Wakes the SSE readers of one session when it gets a new event. */
    private class EventSignal {
        val lock = ReentrantLock()
        val changed: Condition = lock.newCondition()
    }

    private val lock = Any()
    private val activeTurns = HashMap<String, ActiveTurn>()
    private val signals = ConcurrentHashMap<String, EventSignal>()

    fun createSession(
        repo: String?,
        baseBranch: String?,
        modelProfile: String?,
        maxBudgetUsd: Double?,
    ): ChatSession = store.createSession(repo, baseBranch, modelProfile, maxBudgetUsd)

    fun sessionExists(sessionId: String): Boolean = store.sessionExists(sessionId)

    fun getSession(sessionId: String): ChatSession? = store.getSession(sessionId)

    fun listSessions(): List<ChatSession> = store.listSessions()

    fun lastEventId(sessionId: String): Long = store.lastEventId(sessionId)

    fun sendMessage(
        sessionId: String,
        text: String,
        clientMessageId: String,
    ): ChatSendOutcome =
        synchronized(lock) {
            val session = store.getSession(sessionId) ?: return ChatSendOutcome.NotFound
            // A retried send returns the original turn and starts nothing.
            session.messages.lastOrNull { it.role == "user" && it.clientMessageId == clientMessageId }?.let {
                return ChatSendOutcome.Accepted(it.turnId.orEmpty(), clientMessageId, duplicate = true)
            }
            activeTurns[sessionId]?.let { active ->
                return if (active.clientMessageId == clientMessageId) {
                    ChatSendOutcome.Accepted(active.turnId, clientMessageId, duplicate = true)
                } else {
                    ChatSendOutcome.Busy(active.turnId)
                }
            }
            val turnId = "turn-${session.messages.count { it.role == "user" } + 1}"
            val turn = ActiveTurn(turnId, clientMessageId)
            activeTurns[sessionId] = turn
            emit(sessionId, turn, "turn_started", JSONObject().put("atMs", System.currentTimeMillis()))
            scope.launch { runTurn(session, sessionId, turn, text) }
            ChatSendOutcome.Accepted(turnId, clientMessageId, duplicate = false)
        }

    fun confirm(
        sessionId: String,
        turnId: String,
        accept: Boolean,
    ): ChatConfirmOutcome =
        synchronized(lock) {
            if (!store.sessionExists(sessionId)) return ChatConfirmOutcome.NOT_FOUND
            val pending =
                activeTurns[sessionId]
                    ?.takeIf { it.turnId == turnId }
                    ?.pendingConfirmation
                    ?: return ChatConfirmOutcome.NO_PENDING
            pending.complete(accept)
            ChatConfirmOutcome.OK
        }

    /** Returns the cancelled turn id, or null when no turn is running. */
    fun cancel(sessionId: String): String? =
        synchronized(lock) {
            val turn = activeTurns[sessionId] ?: return null
            turn.cancelled = true
            turn.pendingConfirmation?.complete(false)
            turn.turnId
        }

    /** Ends a running turn, then deletes the session and its event log. */
    fun delete(sessionId: String): Boolean =
        synchronized(lock) {
            cancel(sessionId)
            signals.remove(sessionId)
            store.deleteSession(sessionId)
        }

    /** Events above [afterId] for the session's SSE stream. Waits up to [timeoutMs] when there are none yet. */
    fun awaitEvents(
        sessionId: String,
        afterId: Long,
        timeoutMs: Long,
    ): List<ChatStoredEvent> {
        val signal = signals.computeIfAbsent(sessionId) { EventSignal() }
        signal.lock.lock()
        try {
            // Check and wait under the signal lock. An append that lands after the check must signal, and that
            // signal can only run once this thread is waiting, so no event is missed.
            val first = store.eventsAfter(sessionId, afterId)
            if (first.isNotEmpty()) return first
            signal.changed.await(timeoutMs, TimeUnit.MILLISECONDS)
            return store.eventsAfter(sessionId, afterId)
        } finally {
            signal.lock.unlock()
        }
    }

    private fun runTurn(
        session: ChatSession,
        sessionId: String,
        turn: ActiveTurn,
        text: String,
    ) {
        val sources = LinkedHashMap<String, ChatSource>()
        val sourcesByCall = HashMap<String, List<ChatSource>>()
        val jobBranches = HashMap<String, String>()
        var route: String? = null
        var checkout: ChatRepoCheckout? = null
        val baseBranch = session.baseBranch ?: DEFAULT_BASE_BRANCH

        fun decideRoute(decided: String) {
            if (route != null) return
            route = decided
            emit(
                sessionId,
                turn,
                "route_decided",
                JSONObject().put("route", decided).put("reason", REASONS.getValue(decided)),
            )
        }

        fun mapEngineEvent(event: ChatTurnEvent) {
            val payload = JSONObject(event.payloadJson)
            when (event.type) {
                "tool_call" -> {
                    val name = payload.getString("name")
                    decideRoute(routeFor(name))
                    emit(
                        sessionId,
                        turn,
                        "tool_call",
                        JSONObject()
                            .put("tool", name)
                            .put("summary", summarize(name, payload.optString("argumentsJson", "{}")))
                            .put("callId", payload.getString("id")),
                    )
                }

                "tool_result" -> {
                    val callId = payload.getString("toolCallId")
                    val content = redact(payload.getString("content"))
                    val result =
                        JSONObject()
                            .put("callId", callId)
                            .put("ok", !payload.getBoolean("isError"))
                            .put("summary", content.lineSequence().firstOrNull().orEmpty().take(SUMMARY_CHARS))
                    sourcesByCall[callId]?.let { result.put("sources", sourcesJson(it)) }
                    emit(sessionId, turn, "tool_result", result)
                }

                "job_started" -> {
                    if (!payload.isNull("jobId")) {
                        val jobId = payload.getString("jobId")
                        emit(
                            sessionId,
                            turn,
                            "job_started",
                            JSONObject().put("jobId", jobId).put("branch", jobBranches[jobId] ?: JSONObject.NULL),
                        )
                    }
                }

                "assistant_message" -> {
                    decideRoute("chat")
                    emit(sessionId, turn, "delta", JSONObject().put("text", redact(payload.getString("content"))))
                }
            }
        }

        fun openCheckoutOnce(repo: String): VpsLocalTools {
            checkout?.let { return it.tools }
            val opener = openRepo ?: error("Repository reads are not configured")
            return opener(repo, baseBranch).also { checkout = it }.tools
        }

        val repoTools: () -> VpsLocalTools? = {
            session.repo?.let { openCheckoutOnce(it) }
        }

        val executor =
            LiveChatToolExecutor(
                repo = session.repo,
                repoTools = repoTools,
                codingJobAvailable = codingJobAvailable && session.repo != null,
                newBranch = { "feat/chat-" + UUID.randomUUID().toString().replace("-", "").take(12) },
                confirmJob = { prompt, branch -> awaitConfirmation(sessionId, turn, prompt, branch, session.maxBudgetUsd) },
                startJob = { prompt, branch ->
                    val repo = session.repo ?: error("No repo is set for this session")
                    startCodingJob(repo, baseBranch, branch, prompt).also { jobBranches[it] = branch }
                },
                externalTools = externalTools,
                redact = redact,
            )
        val recordingExecutor =
            ChatToolExecutor { call, request ->
                executor.execute(call, request).also { result ->
                    if (result.sources.isNotEmpty()) {
                        sourcesByCall[call.id] = result.sources
                        result.sources.forEach { sources.putIfAbsent(it.url, it) }
                    }
                }
            }

        val offeredTools = offeredTools(session)
        val guardedLlm =
            ChatLlmClient { systemPrompt, messages, request, available ->
                if (turn.cancelled) throw TurnCancelledException()
                val response = llm.complete(systemPrompt, messages, request, available.intersect(offeredTools))
                if (turn.cancelled) throw TurnCancelledException()
                response
            }

        var failure: Pair<String, String>? = null
        var finalMessage: ChatMessage? = null
        try {
            val engine = ConversationalChatEngine(store, guardedLlm, recordingExecutor)
            val request =
                ChatTurnRequest(
                    message = text,
                    repo = session.repo,
                    baseBranch = session.baseBranch,
                    modelProfile = session.modelProfile,
                    turnId = turn.turnId,
                    clientMessageId = turn.clientMessageId,
                )
            val result = engine.runTurn(sessionId, request) { mapEngineEvent(it) }
            finalMessage = result.assistantMessage
            if (finalMessage == null) {
                failure =
                    when {
                        turn.cancelled -> "cancelled" to "The turn was cancelled."
                        result.error == CHAT_MODEL_FAILED -> "model_unavailable" to "The chat model did not answer. Try again later."
                        result.error == TOOL_ROUNDS_EXCEEDED -> "internal" to "The turn used too many tool calls."
                        else -> "internal" to "The turn failed unexpectedly."
                    }
            }
        } catch (_: Exception) {
            failure = "internal" to "The turn failed unexpectedly."
        }

        try {
            val message = finalMessage
            if (message != null) {
                route?.let { r -> store.updateMessage(sessionId, message.id) { it.copy(route = r) } }
                emit(
                    sessionId,
                    turn,
                    "message_done",
                    JSONObject()
                        .put("text", redact(message.content))
                        .put("costUsd", COST_USD)
                        .also { if (sources.isNotEmpty()) it.put("sources", sourcesJson(sources.values.toList())) },
                )
            } else {
                val (code, text) = failure ?: ("internal" to "The turn failed unexpectedly.")
                emit(sessionId, turn, "turn_error", JSONObject().put("code", code).put("message", text))
            }
        } finally {
            checkout?.let { runCatching { it.close() } }
            synchronized(lock) {
                // Written under the lock, so a send that follows the client's turn_done finds the turn already finished.
                emit(sessionId, turn, "turn_done", JSONObject().put("costUsd", COST_USD).put("atMs", System.currentTimeMillis()))
                if (activeTurns[sessionId] === turn) activeTurns.remove(sessionId)
            }
        }
    }

    private fun awaitConfirmation(
        sessionId: String,
        turn: ActiveTurn,
        prompt: String,
        branch: String,
        maxBudgetUsd: Double?,
    ): Boolean {
        val answer = CompletableFuture<Boolean>()
        synchronized(lock) {
            if (turn.cancelled) return false
            turn.pendingConfirmation = answer
        }
        try {
            emit(
                sessionId,
                turn,
                "confirmation_required",
                JSONObject()
                    .put("action", "start_coding_job")
                    .put("prompt", redact(prompt))
                    .put("branch", branch)
                    .put("estimatedBudgetUsd", maxBudgetUsd ?: JSONObject.NULL),
            )
            return try {
                answer.get(confirmTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                false
            } catch (_: ExecutionException) {
                false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        } finally {
            synchronized(lock) { turn.pendingConfirmation = null }
        }
    }

    private fun emit(
        sessionId: String,
        turn: ActiveTurn,
        type: String,
        payload: JSONObject,
    ) {
        val data = payload.put("turnId", turn.turnId).put("clientMessageId", turn.clientMessageId)
        // A session deleted mid-turn has no log left to write to; the turn then just ends.
        runCatching { store.appendEvent(sessionId, type, data) }
        val signal = signals.computeIfAbsent(sessionId) { EventSignal() }
        signal.lock.lock()
        try {
            signal.changed.signalAll()
        } finally {
            signal.lock.unlock()
        }
    }

    private fun offeredTools(session: ChatSession): Set<String> {
        val offered = HashSet<String>()
        if (session.repo != null) {
            offered += setOf("read_repo_file", "grep_repo")
            if (codingJobAvailable) offered += "start_coding_job"
        }
        offered += externalTools.keys
        return offered
    }

    private fun summarize(
        tool: String,
        argumentsJson: String,
    ): String {
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull()
        val detail =
            when (tool) {
                "read_repo_file" -> args?.optString("path")
                "grep_repo" -> args?.optString("query")
                "web_search" -> args?.optString("query")
                "web_fetch", "browser_open" -> args?.optString("url")
                else -> null
            }
        val line = (if (detail.isNullOrBlank()) tool else "$tool: $detail").replace(WHITESPACE, " ")
        return redact(line).take(SUMMARY_CHARS)
    }

    companion object {
        const val CONFIRM_TIMEOUT_MS = 10 * 60 * 1000L
        const val DEFAULT_BASE_BRANCH = "main"
        const val COST_USD = 0.0
        private const val SUMMARY_CHARS = 160
        private const val CHAT_MODEL_FAILED = "Chat model request failed"
        private const val TOOL_ROUNDS_EXCEEDED = "Maximum tool rounds exceeded"
        private val WHITESPACE = Regex("\\s+")
        private val REASONS =
            mapOf(
                "chat" to "Answered from the conversation.",
                "repo_read" to "Reads repository files to answer.",
                "web_research" to "Searches the web for sources.",
                "coding_job" to "The user asked for code changes.",
            )

        fun routeFor(tool: String): String =
            when (tool) {
                "read_repo_file", "grep_repo" -> "repo_read"
                "web_search", "web_fetch", "browser_open" -> "web_research"
                "start_coding_job" -> "coding_job"
                else -> "chat"
            }

        fun sourcesJson(sources: List<ChatSource>): JSONArray =
            JSONArray(sources.map { JSONObject().put("title", it.title).put("url", it.url) })
    }
}

/** Thrown inside the model call once the client cancelled the turn. The engine turns it into a failed turn. */
private class TurnCancelledException : RuntimeException("Turn cancelled")
