package com.suarez.coder.ui.agentroom

import com.suarez.coder.vps.AgentRoomActiveLock
import com.suarez.coder.vps.AgentRoomChannelStatus
import com.suarez.coder.vps.AgentRoomMessage

val AGENT_ROOM_CHANNELS = listOf("genel", "tessera", "taktikx", "deploy-kilidi")

data class AgentRoomUiState(
    val selectedRoom: String = AGENT_ROOM_CHANNELS.first(),
    val channels: List<AgentRoomChannelStatus> = AGENT_ROOM_CHANNELS.map { AgentRoomChannelStatus(it) },
    val activeLocks: List<AgentRoomActiveLock> = emptyList(),
    val messages: List<AgentRoomMessage> = emptyList(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val sending: Boolean = false,
    val error: String? = null,
)

/** Merge history and live frames without duplicates, preserving server chronology. */
fun mergeAgentRoomMessages(
    current: List<AgentRoomMessage>,
    incoming: Collection<AgentRoomMessage>,
): List<AgentRoomMessage> {
    val byId = LinkedHashMap<String, AgentRoomMessage>()
    (current + incoming).forEach { message ->
        val key = message.id.ifBlank { "${message.createdAtMs}:${message.sender}:${message.body}" }
        byId[key] = message
    }
    return byId.values.sortedWith(compareBy<AgentRoomMessage> { it.createdAtMs }.thenBy { it.id })
}
