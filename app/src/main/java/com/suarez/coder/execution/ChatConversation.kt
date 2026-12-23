package com.suarez.coder.execution

import com.suarez.coder.execution.PersistentVpsRunnerClient.Conversation
import com.suarez.coder.execution.PersistentVpsRunnerClient.CreateJobRequest
import com.suarez.coder.execution.PersistentVpsRunnerClient.CreatedJob
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.NoticeCode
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
        return upTo(sessionId, chat.subList(0, at)).copy(message = message, images = said.images)
    }

    /** The chat as it stands after the user went back, with nothing new said yet. */
    fun goneBack(
        sessionId: String,
        chat: List<ChatMessage>,
    ): Conversation? = if (ID.matches(sessionId)) upTo(sessionId, chat) else null

    /** What the user wrote, and to each of it the last thing that was answered. What the model says between its steps is no answer. */
    private fun upTo(
        sessionId: String,
        chat: List<ChatMessage>,
    ): Conversation {
        val turns = ArrayList<Conversation.Turn>()
        var back: Conversation.WentBack? = null
        for (m in chat) {
            if (m is ChatMessage.User && m.isFromUser() && m.text.isNotBlank()) {
                turns += Conversation.Turn(true, m.text.trim(), m.images.size)
            } else if (m is ChatMessage.Assistant && m.text.isNotBlank()) {
                if (turns.lastOrNull()?.fromUser == false) turns.removeAt(turns.lastIndex)
                turns += Conversation.Turn(false, m.text.trim())
            } else if (ChatMark.isWayBack(m)) {
                back = Conversation.WentBack(turns.size, keepsCode = (m as ChatMessage.Notice).code == NoticeCode.WENT_BACK_TALK_ONLY)
            }
        }
        val unsent = (turns.size - MAX_TURNS).coerceAtLeast(0)
        return Conversation(
            id = sessionId,
            message = "",
            history = turns.drop(unsent),
            wentBack = back?.let { it.copy(at = it.at - unsent) }?.takeIf { it.at >= 0 },
            splitFrom = chat.asReversed().firstNotNullOfOrNull { ChatMark.sourceOf(it) }.orEmpty(),
        )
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

    /**
     * Starts the job that takes the code back to where the chat in [request] ends now. A job that still works on the chat
     * is one that the user has just stopped, or one that the app never got to know of. It would only add more code.
     */
    suspend fun goBack(
        client: PersistentVpsRunnerClient,
        request: CreateJobRequest,
    ): CreatedJob {
        repeat(JOIN_ATTEMPTS) {
            val running =
                try {
                    return client.goBack(request)
                } catch (e: PersistentVpsRunnerClient.PersistentRunnerException) {
                    e.runningJobId.ifEmpty { throw e }
                }
            client.control(running, PersistentVpsRunnerClient.JobControlAction.CANCEL)
            delay(JOIN_PAUSE_MS)
        }
        return client.goBack(request)
    }

    private fun ChatMessage.isFromUser() = this is ChatMessage.User && !isHarnessInternal
}
