package com.suarez.coder.execution

import com.suarez.coder.execution.PersistentVpsRunnerClient.Conversation
import com.suarez.coder.execution.PersistentVpsRunnerClient.CreateJobRequest
import com.suarez.coder.execution.PersistentVpsRunnerClient.CreatedJob
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.delay

/** Describes a chat to a runner that keeps conversations. */
internal object ChatConversation {
    /** The runner remembers a chat by itself. This is what it goes by when it does not, for example after a change of the server. */
    private const val MAX_TURNS = 40
    private const val JOIN_ATTEMPTS = 5
    private const val JOIN_PAUSE_MS = 1_000L
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    /** Null when there is nothing to say or the chat has no usable id; the job then stands alone. */
    fun of(
        sessionId: String,
        chat: List<ChatMessage>,
    ): Conversation? {
        val at = chat.indexOfLast { it.isFromUser() }
        val said = chat.getOrNull(at) as? ChatMessage.User
        val message = said?.text?.trim().orEmpty()
        if (said == null || message.isEmpty() || !ID.matches(sessionId)) return null
        return Conversation(sessionId, message, turnsBefore(chat.subList(0, at)), said.images)
    }

    /** What the user wrote, and to each of it the last thing that was answered. What the model says between its steps is no answer. */
    private fun turnsBefore(chat: List<ChatMessage>): List<Conversation.Turn> {
        val turns = ArrayList<Conversation.Turn>()
        for (m in chat) {
            if (m is ChatMessage.User && m.isFromUser()) {
                val attached = if (m.images.isEmpty()) "" else "\n[${m.images.size} görsel ekliydi]"
                turns += Conversation.Turn(true, m.text.trim() + attached)
            } else if (m is ChatMessage.Assistant && m.text.isNotBlank()) {
                if (turns.lastOrNull()?.fromUser == false) turns.removeAt(turns.lastIndex)
                turns += Conversation.Turn(false, m.text.trim())
            }
        }
        return turns.filter { it.text.isNotEmpty() }.takeLast(MAX_TURNS)
    }

    /**
     * Starts a job for the message in [request]. A chat has one job at a time: when one is already at work, because the app
     * was closed before it knew of it, the message goes to that job, and the caller follows it instead.
     */
    suspend fun start(
        client: PersistentVpsRunnerClient,
        request: CreateJobRequest,
    ): CreatedJob {
        val said = request.conversation ?: return client.createJob(request)
        repeat(JOIN_ATTEMPTS) {
            val running =
                try {
                    return client.createJob(request)
                } catch (e: PersistentVpsRunnerClient.PersistentRunnerException) {
                    e.runningJobId.ifEmpty { throw e }
                }
            if (client.sendMessage(running, said.message, said.images)) return CreatedJob(running)
            // It is about to end and does not listen any more. Then the chat is free again.
            delay(JOIN_PAUSE_MS)
        }
        return client.createJob(request)
    }

    private fun ChatMessage.isFromUser() = this is ChatMessage.User && !isHarnessInternal
}
