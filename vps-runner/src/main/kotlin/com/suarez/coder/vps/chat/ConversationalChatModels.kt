package com.suarez.coder.vps.chat

import java.util.UUID

/** Session ids on the wire are `chat-` followed by 12 lowercase hex characters. */
internal fun newChatSessionId(): String = "chat-" + UUID.randomUUID().toString().replace("-", "").take(12)

data class ChatSession(
    val id: String = newChatSessionId(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList(),
    val repo: String? = null,
    val baseBranch: String? = null,
    val modelProfile: String? = null,
    val maxBudgetUsd: Double? = null,
)

data class ChatToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String = "{}",
)

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: String,
    val content: String = "",
    val toolCalls: List<ChatToolCall> = emptyList(),
    val toolCallId: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val turnId: String? = null,
    val clientMessageId: String? = null,
    val route: String? = null,
)

data class ChatTurnRequest(
    val message: String,
    val repo: String? = null,
    val baseBranch: String? = null,
    val modelProfile: String? = null,
    val turnId: String? = null,
    val clientMessageId: String? = null,
)

data class ChatSource(
    val title: String,
    val url: String,
)

data class ChatTurnEvent(
    val type: String,
    val payloadJson: String,
    val ts: Long = System.currentTimeMillis(),
)

data class ChatTurnResult(
    val sessionId: String,
    val assistantMessage: ChatMessage? = null,
    val error: String? = null,
)

/** One persisted SSE event of a session. [data] is the JSON object sent as the SSE `data` line. */
data class ChatStoredEvent(
    val id: Long,
    val type: String,
    val data: String,
)
