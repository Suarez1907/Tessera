package com.suarez.coder.vps.chat

import java.util.UUID

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
)

/**
 * A coding job the model proposed and the user has not answered yet. The job starts only after
 * [ConversationalChatEngine.confirmCodingJob] is called with [turnId] and `accept = true`.
 */
data class PendingConfirmation(
    val turnId: String,
    val toolCall: ChatToolCall,
    val request: ChatTurnRequest,
    val prompt: String,
    val branch: String?,
    val estimatedBudgetUsd: Double?,
    val createdAtMs: Long = System.currentTimeMillis(),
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
