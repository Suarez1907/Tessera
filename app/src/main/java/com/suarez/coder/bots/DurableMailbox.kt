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
 *
 * The folded state is kept in memory, so [inbox] and [ack] never re-read the log. When the log grows past
 * [COMPACT_AT_LINES] (and twice its live size) it is rewritten atomically (temp file + rename): acked messages
 * older than [ACKED_RETENTION_MS], or beyond the newest [MAX_ACKED_KEPT], are dropped; unacked ones never are.
 */
class DurableMailbox(private val file: File) {

    private var lines = 0
    private var state: List<MailMessage> = load()
    private val _stream = MutableStateFlow(state)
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
        state.filter { it.toBotId == botId && (!unackedOnly || !it.acked) }

    @Synchronized
    fun ack(messageId: String): Boolean {
        val current = state.firstOrNull { it.id == messageId } ?: return false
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

    private fun load(): List<MailMessage> {
        val raw = readRaw()
        lines = raw.size
        return fold(raw)
    }

    private fun fold(raw: List<Map<*, *>>): List<MailMessage> {
        val byId = LinkedHashMap<String, MailMessage>()
        for (record in raw) {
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
        val written = runCatching {
            file.parentFile?.mkdirs()
            file.appendText(BotJson.encode(record) + "\n")
        }.isSuccess
        if (written) lines++
        state = fold(state, record)
        if (lines > COMPACT_AT_LINES && lines > 2 * liveLines()) compact()
        _stream.value = state
    }

    /** Applies one new record to the folded state without re-reading the log. */
    private fun fold(current: List<MailMessage>, record: Map<String, Any?>): List<MailMessage> {
        val id = record["id"] as? String ?: return current
        return if (record["kind"] == "ack") {
            current.map { if (it.id == id) it.copy(acked = true) else it }
        } else {
            current.filterNot { it.id == id } + MailMessage(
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

    /** Rewrites the log with only the live state; old acked messages go. Atomic: temp file, then rename. */
    private fun compact(now: Long = System.currentTimeMillis()) {
        val ackedKept = state.filter { it.acked && now - it.at < ACKED_RETENTION_MS }.takeLast(MAX_ACKED_KEPT).map { it.id }.toSet()
        val keep = state.filter { !it.acked || it.id in ackedKept }
        val tmp = File(file.parentFile, file.name + ".tmp")
        val ok = runCatching {
            tmp.bufferedWriter().use { w ->
                for (m in keep) {
                    w.write(BotJson.encode(mapOf("kind" to "post", "id" to m.id, "from" to m.fromBotId, "to" to m.toBotId,
                        "missionId" to m.missionId, "body" to m.body, "at" to m.at)))
                    w.write("\n")
                    if (m.acked) {
                        w.write(BotJson.encode(mapOf("kind" to "ack", "id" to m.id, "at" to m.at)))
                        w.write("\n")
                    }
                }
            }
            tmp.renameTo(file) || run { file.delete(); tmp.renameTo(file) }
        }.getOrDefault(false)
        if (ok) {
            state = keep
            lines = liveLines()
        } else {
            tmp.delete()
        }
    }

    /** Lines a freshly compacted log holds: one per message, one more per ack. */
    private fun liveLines(): Int {
        val acked = state.count { it.acked }
        return (state.size - acked) + 2 * minOf(acked, MAX_ACKED_KEPT)
    }

    companion object {
        const val COMPACT_AT_LINES = 2_000
        const val MAX_ACKED_KEPT = 500
        const val ACKED_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
    }
}
