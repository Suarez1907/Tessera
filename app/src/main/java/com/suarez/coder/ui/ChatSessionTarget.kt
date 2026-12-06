package com.suarez.coder.ui

import java.util.concurrent.ConcurrentHashMap

/** Immutable repository identity owned by one chat; a run keeps its own copy as a snapshot. */
data class ChatSessionTarget(
    val repo: String,
    val branch: String,
    val projectId: String,
)

/** Session-keyed target registry. Updating one chat cannot mutate another chat or an existing snapshot. */
internal class ChatSessionTargetRegistry {
    private val targets = ConcurrentHashMap<String, ChatSessionTarget>()

    operator fun get(sessionId: String): ChatSessionTarget? = targets[sessionId]

    operator fun set(sessionId: String, target: ChatSessionTarget) {
        if (sessionId.isNotBlank()) targets[sessionId] = target.copy()
    }

    fun snapshot(sessionId: String): ChatSessionTarget? = targets[sessionId]?.copy()

    fun remove(sessionId: String) {
        targets.remove(sessionId)
    }
}
