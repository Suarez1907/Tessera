package com.suarez.coder.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Kalıcı FIFO bekleyen görev kaydı. Sır/token alanı yoktur; yalnızca oturum/repo kimliği
 * ve görevi yeniden başlatmak için gereken istek yükü (prompt vb.) saklanır.
 */
data class PendingRunRecord(
    val queueId: String = UUID.randomUUID().toString(),
    val messageId: String = queueId,
    val sessionId: String,
    val repoId: String = "",
    val requestPayloadJson: String = "",
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val branch: String = "",
    val projectId: String = "",
    val prompt: String = "",
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("queueId", queueId)
            .put("messageId", messageId)
            .put("sessionId", sessionId)
            .put("repoId", repoId)
            .put("requestPayloadJson", requestPayloadJson)
            .put("createdAtEpochMs", createdAtEpochMs)
            .put("branch", branch)
            .put("projectId", projectId)
            .put("prompt", prompt)

    companion object {
        fun fromJson(o: JSONObject): PendingRunRecord? {
            val sessionId = o.optString("sessionId").trim()
            if (sessionId.isBlank()) return null
            val queueId = o.optString("queueId").trim().ifBlank { UUID.randomUUID().toString() }
            return PendingRunRecord(
                queueId = queueId,
                messageId = o.optString("messageId").trim().ifBlank { queueId },
                sessionId = sessionId,
                repoId = o.optString("repoId").trim(),
                requestPayloadJson = o.optString("requestPayloadJson"),
                createdAtEpochMs = o.optLong("createdAtEpochMs", 0L),
                branch = o.optString("branch").trim(),
                projectId = o.optString("projectId").trim(),
                prompt = o.optString("prompt"),
            )
        }
    }
}

/**
 * Sürümlü (v1) JSON zarfında, atomik (tmp+rename) yazılan kalıcı FIFO kuyruk.
 * Tüm mutasyonlar tek kilit altında önce kalıcılaştırılır, sonra yayımlanır.
 */
class PendingRunQueueStore(
    private val file: File? = null,
) {
    constructor() : this(null)

    private val lock = Any()
    private val records = ArrayList<PendingRunRecord>()
    private val _updates = MutableStateFlow<List<PendingRunRecord>>(emptyList())
    val updates: StateFlow<List<PendingRunRecord>> = _updates.asStateFlow()

    init {
        load()
    }

    fun snapshot(): List<PendingRunRecord> = synchronized(lock) { sorted(records) }

    /** 1-tabanlı sıra numarası; yoksa -1. */
    fun positionOf(queueId: String): Int {
        val idx = snapshot().indexOfFirst { it.queueId == queueId }
        return if (idx < 0) -1 else idx + 1
    }

    fun enqueue(record: PendingRunRecord): PendingRunRecord =
        synchronized(lock) {
            if (records.any { it.queueId == record.queueId }) return@synchronized record
            val next = ArrayList(records).apply { add(record) }
            persistLocked(next)
            records.clear()
            records.addAll(next)
            publishLocked()
            record
        }

    /** Kaydı atomik olarak kaldırır; başlatma ile yarışta yalnızca biri kazanır. */
    fun cancel(queueId: String): Boolean =
        synchronized(lock) {
            val idx = records.indexOfFirst { it.queueId == queueId }
            if (idx < 0) return@synchronized false
            val next = ArrayList(records).apply { removeAt(idx) }
            persistLocked(next)
            records.clear()
            records.addAll(next)
            publishLocked()
            true
        }

    /** Sıradaki kaydı atomik olarak sahiplenir (kuyruktan kaldırır + kalıcılaştırır). */
    fun claimNext(): PendingRunRecord? =
        synchronized(lock) {
            val first = sorted(records).firstOrNull() ?: return@synchronized null
            val next = ArrayList(records).apply { remove(first) }
            persistLocked(next)
            records.clear()
            records.addAll(next)
            publishLocked()
            first
        }

    fun load() {
        val f = file ?: return
        synchronized(lock) {
            val loaded =
                runCatching {
                    if (!f.isFile) {
                        emptyList()
                    } else {
                        val root = JSONObject(f.readText())
                        if (root.optInt("version", 0) != VERSION) {
                            emptyList()
                        } else {
                            val arr = root.optJSONArray("records") ?: JSONArray()
                            (0 until arr.length()).mapNotNull { i ->
                                arr.optJSONObject(i)?.let { PendingRunRecord.fromJson(it) }
                            }
                        }
                    }
                }.getOrDefault(emptyList())
            records.clear()
            records.addAll(loaded.distinctBy { it.queueId })
            publishLocked()
        }
    }

    private fun sorted(list: List<PendingRunRecord>): List<PendingRunRecord> =
        list.sortedWith(compareBy({ it.createdAtEpochMs }, { it.queueId }))

    private fun publishLocked() {
        _updates.value = sorted(records)
    }

    private fun persistLocked(next: List<PendingRunRecord>) {
        val f = file ?: return
        val root = JSONObject().put("version", VERSION)
        val arr = JSONArray()
        sorted(next).forEach { arr.put(it.toJson()) }
        root.put("records", arr)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val VERSION = 1
    }
}
