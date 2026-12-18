package com.suarez.coder.vps.chat

import java.util.UUID

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList(),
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
)

data class ChatTurnRequest(
    val message: String,
    val repo: String? = null,
    val baseBranch: String? = null,
    val modelProfile: String? = null,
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
