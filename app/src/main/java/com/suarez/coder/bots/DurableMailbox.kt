package com.suarez.coder.bots

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

data class MailMessage(
    val id: String,
    val fromBotId: String,
    val toBotId: String,
    val missionId: String = "",
    val body: String,
    val acked: Boolean = false,
    val at: Long = System.currentTimeMillis(),
)

/**
 * Durable, append-only bot-to-bot mailbox backed by JSON-lines.
 *
 * Posts and acks are both written as new records; nothing is ever mutated in place.
 * Reading folds the log so the latest ack state for each message id wins, which keeps
 * [ack] idempotent and lets [inbox] return only the messages that are still unacked.
 */
class DurableMailbox(private val file: File) {

    private val _stream = MutableStateFlow(fold())
    val stream: StateFlow<List<MailMessage>> = _stream.asStateFlow()

    @Synchronized
    fun post(toBotId: String, fromBotId: String, body: String, missionId: String = ""): MailMessage {
        val message = MailMessage(
            id = UUID.randomUUID().toString(),
            fromBotId = fromBotId,
            toBotId = toBotId,
            missionId = missionId,
            body = body,
            acked = false,
            at = System.currentTimeMillis(),
        )
        append(
            mapOf(
                "kind" to "post",
                "id" to message.id,
                "from" to message.fromBotId,
                "to" to message.toBotId,
                "missionId" to message.missionId,
                "body" to message.body,
                "at" to message.at,
            ),
        )
        return message
    }

    @Synchronized
    fun inbox(botId: String, unackedOnly: Boolean = true): List<MailMessage> =
        fold().filter { it.toBotId == botId && (!unackedOnly || !it.acked) }

    @Synchronized
    fun ack(messageId: String): Boolean {
        val current = fold().firstOrNull { it.id == messageId } ?: return false
        if (current.acked) return true
        append(mapOf("kind" to "ack", "id" to messageId, "at" to System.currentTimeMillis()))
        return true
    }

    @Synchronized
    fun all(): List<MailMessage> = readRaw().mapNotNull { record ->
        val id = record["id"] as? String ?: return@mapNotNull null
        MailMessage(
            id = id,
            fromBotId = record["from"] as? String ?: "",
            toBotId = record["to"] as? String ?: "",
            missionId = record["missionId"] as? String ?: "",
            body = record["body"] as? String ?: "",
            acked = (record["kind"] as? String) == "ack",
            at = (record["at"] as? Number)?.toLong() ?: 0L,
        )
    }

    private fun fold(): List<MailMessage> {
        val byId = LinkedHashMap<String, MailMessage>()
        for (record in readRaw()) {
            val id = record["id"] as? String ?: continue
            if ((record["kind"] as? String) == "ack") {
                byId[id]?.let { byId[id] = it.copy(acked = true) }
            } else {
                byId[id] = MailMessage(
                    id = id,
                    fromBotId = record["from"] as? String ?: "",
                    toBotId = record["to"] as? String ?: "",
                    missionId = record["missionId"] as? String ?: "",
                    body = record["body"] as? String ?: "",
                    acked = false,
                    at = (record["at"] as? Number)?.toLong() ?: 0L,
                )
            }
        }
        return byId.values.toList()
    }

    private fun readRaw(): List<Map<*, *>> {
        if (!file.exists()) return emptyList()
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.mapNotNull { line ->
            if (line.isBlank()) null
            else runCatching { BotJson.decode(line) as? Map<*, *> }.getOrNull()
        }
    }

    private fun append(record: Map<String, Any?>) {
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(BotJson.encode(record) + "\n")
        }
        _stream.value = fold()
    }
}
