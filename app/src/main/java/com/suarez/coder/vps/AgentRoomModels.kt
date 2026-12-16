package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A single channel row returned by `GET /v2/rooms/status`. */
data class AgentRoomChannelStatus(
    val room: String,
    val messageCount: Int = 0,
    val lastMessageAtMs: Long? = null,
    val lastSender: String? = null,
)

/** A deployment/resource lock returned by `GET /v2/rooms/status`. */
data class AgentRoomActiveLock(
    val resource: String,
    val holder: String? = null,
    val room: String? = null,
    val acquiredAtMs: Long? = null,
)

data class AgentRoomStatusResponse(
    val ok: Boolean,
    val channels: List<AgentRoomChannelStatus> = emptyList(),
    val activeLocks: List<AgentRoomActiveLock> = emptyList(),
)

/** Wire model shared by history responses, POST responses and SSE `message` events. */
data class AgentRoomMessage(
    val id: String,
    val room: String,
    val sender: String,
    val role: String,
    val body: String,
    val mentions: List<String> = emptyList(),
    val lockAction: String? = null,
    val lockResource: String? = null,
    val createdAtMs: Long = 0L,
)

data class AgentRoomMessagesResponse(
    val ok: Boolean,
    val room: String,
    val messages: List<AgentRoomMessage> = emptyList(),
)

/** One complete, I/O-free Server-Sent Event. Multi-line `data:` fields retain their newlines. */
data class AgentRoomSseEvent(
    val event: String,
    val data: String,
    val id: String? = null,
)

/**
 * Incremental SSE wire parser. Feed it lines without `\n`; a blank line dispatches the event.
 * Comments, `retry:` and unknown fields are ignored as required by the SSE specification.
 */
class AgentRoomSseParser {
    private var eventType: String = ""
    private var eventId: String? = null
    private val data = mutableListOf<String>()

    fun acceptLine(rawLine: String): AgentRoomSseEvent? {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(":")) return null

        val colon = line.indexOf(':')
        val field = if (colon >= 0) line.substring(0, colon) else line
        val value = if (colon >= 0) line.substring(colon + 1).removePrefix(" ") else ""
        when (field) {
            "event" -> eventType = value
            "data" -> data += value
            "id" -> if (!value.contains('\u0000')) eventId = value
        }
        return null
    }

    /** Dispatches a final unterminated event, if a server closes without the usual blank line. */
    fun finish(): AgentRoomSseEvent? = dispatch()

    private fun dispatch(): AgentRoomSseEvent? {
        if (eventType.isEmpty() && data.isEmpty() && eventId == null) return null
        val event =
            AgentRoomSseEvent(
                event = eventType.ifEmpty { "message" },
                data = data.joinToString("\n"),
                id = eventId,
            )
        eventType = ""
        eventId = null
        data.clear()
        return event
    }
}

/** Pure JSON/SSE contract parsing; no Android or network dependency. */
object AgentRoomJson {
    fun parseStatus(body: String): AgentRoomStatusResponse = parseStatus(JSONObject(body))

    fun parseStatus(json: JSONObject): AgentRoomStatusResponse =
        AgentRoomStatusResponse(
            ok = json.optBoolean("ok", false),
            channels =
                json
                    .optJSONArray("channels")
                    .toList { channel ->
                        AgentRoomChannelStatus(
                            room = channel.optString("room").trim(),
                            messageCount = channel.optInt("messageCount", 0).coerceAtLeast(0),
                            lastMessageAtMs = channel.nullableLong("lastMessageAtMs"),
                            lastSender = channel.nullableString("lastSender"),
                        )
                    }.filter { it.room.isNotEmpty() },
            activeLocks =
                json
                    .optJSONArray("activeLocks")
                    .toList { lock ->
                        AgentRoomActiveLock(
                            resource = lock.optString("resource").trim(),
                            holder = lock.nullableString("holder"),
                            room = lock.nullableString("room"),
                            acquiredAtMs = lock.nullableLong("acquiredAtMs"),
                        )
                    }.filter { it.resource.isNotEmpty() },
        )

    fun parseMessages(body: String): AgentRoomMessagesResponse = parseMessages(JSONObject(body))

    fun parseMessages(json: JSONObject): AgentRoomMessagesResponse =
        AgentRoomMessagesResponse(
            ok = json.optBoolean("ok", false),
            room = json.optString("room").trim(),
            messages = json.optJSONArray("messages").toList { parseMessage(it) },
        )

    fun parseMessage(body: String): AgentRoomMessage = parseMessage(JSONObject(body))

    fun parseMessage(json: JSONObject): AgentRoomMessage =
        AgentRoomMessage(
            id = json.optString("id").trim(),
            room = json.optString("room").trim(),
            sender = json.optString("sender").trim(),
            role = json.optString("role").trim(),
            body = json.optString("body"),
            mentions = json.optJSONArray("mentions").toStringList(),
            lockAction = json.nullableString("lockAction"),
            lockResource = json.nullableString("lockResource"),
            createdAtMs = json.optLong("createdAtMs", 0L).coerceAtLeast(0L),
        )

    /** Only the contract's `event: message` frames produce room messages. */
    fun parseSseMessage(event: AgentRoomSseEvent): AgentRoomMessage? {
        if (event.event != "message" || event.data.isBlank()) return null
        return runCatching { parseMessage(event.data) }.getOrNull()
    }

    private fun JSONObject.nullableString(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return optString(name).trim().takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.nullableLong(name: String): Long? {
        if (!has(name) || isNull(name)) return null
        return optLong(name, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE && it >= 0L }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val value = optString(index).trim()
                if (value.isNotEmpty()) add(value)
            }
        }
    }

    private fun <T> JSONArray?.toList(transform: (JSONObject) -> T): List<T> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                optJSONObject(index)?.let { add(transform(it)) }
            }
        }
    }
}

enum class AgentRoomRole(
    val label: String,
) {
    GEMINI("Gemini"),
    CLAUDE("Claude"),
    TESSERA("Tessera"),
    USER("Sen"),
    OTHER("Ajan"),
    ;

    companion object {
        /** Role is authoritative; sender is a fallback for older assistant-shaped payloads. */
        fun from(
            role: String,
            sender: String = "",
        ): AgentRoomRole {
            val normalizedRole = role.trim().lowercase(Locale.ROOT)
            val normalizedSender = sender.trim().lowercase(Locale.ROOT)
            return when {
                normalizedRole == "gemini" || normalizedRole == "assistant" && normalizedSender.contains("gemini") -> GEMINI
                normalizedRole == "claude" || normalizedRole == "assistant" && normalizedSender.contains("claude") -> CLAUDE
                normalizedRole == "tessera" || normalizedRole == "system" && normalizedSender.contains("tessera") -> TESSERA
                normalizedRole == "user" || normalizedRole == "sen" -> USER
                else -> OTHER
            }
        }
    }
}

/** Compact lock text shared by UI and JVM tests. */
fun formatAgentRoomLocks(locks: List<AgentRoomActiveLock>): String? {
    if (locks.isEmpty()) return null
    val first = locks.first()
    val holder =
        first.holder
            ?.takeIf { it.isNotBlank() }
            ?.let { " · $it" }
            .orEmpty()
    val additional = if (locks.size > 1) " · +${locks.size - 1} kilit" else ""
    return "${first.resource}$holder$additional"
}
