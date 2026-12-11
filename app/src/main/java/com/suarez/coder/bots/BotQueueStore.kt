package com.suarez.coder.bots

import org.json.JSONArray
import java.io.File

/**
 * Crash-safe persistent FIFO queue for autonomous bot missions.
 * Compatible with QueueWorker: enforces single-owner claim semantics and supports
 * Pause, Resume, Reassign and Stop operations.
 */
class BotQueueStore(private val file: File) {

    /**
     * SQLite table next to the legacy JSON file (`<name>.db`). Writes are transactional; the old file is imported
     * once and kept as `<name>.migrated`. Without SQLite (plain JVM tests) the JSON file is used as before.
     */
    private val table: com.suarez.coder.data.SqliteDocTable? by lazy {
        com.suarez.coder.data.SqliteDocTable.open(File(file.parentFile, file.nameWithoutExtension + ".db"))?.also { t ->
            if (t.count() == 0L && file.isFile && file.length() > 0L) {
                val legacy = readFile()
                if (legacy.isNotEmpty()) t.replaceAll(legacy.map { it.missionId to it.toJson().toString() })
                file.renameTo(File(file.parentFile, file.name + ".migrated"))
            }
        }
    }

    @Synchronized
    fun all(): List<BotMission> {
        table?.let { t ->
            return t.readAll().mapNotNull { runCatching { BotMission.fromJson(org.json.JSONObject(it)) }.getOrNull() }
        }
        return readFile()
    }

    private fun readFile(): List<BotMission> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(BotMission.fromJson(it)) }
                }
            }
        }.getOrElse {
            // Unreadable ≠ empty: keep the file aside so the next write does not wipe every mission.
            SharedFileStores.quarantine(file)
            emptyList()
        }
    }

    /**
     * Missions left RUNNING by a process that died (crash, force stop, reboot) would hold their repo lock forever:
     * at start they go back to the queue with a note. Owners still alive in this process are kept.
     */
    @Synchronized
    fun requeueOrphans(liveOwners: Set<String> = emptySet()): Int {
        val current = all().toMutableList()
        var n = 0
        for (i in current.indices) {
            val m = current[i]
            if (m.status == BotMissionStatus.RUNNING && (m.ownerId == null || m.ownerId !in liveOwners)) {
                current[i] = m.copy(status = BotMissionStatus.QUEUED, ownerId = null, updatedAt = System.currentTimeMillis())
                n++
            }
        }
        if (n > 0) writeAll(current)
        return n
    }

    @Synchronized
    fun get(missionId: String): BotMission? = all().firstOrNull { it.missionId == missionId }

    @Synchronized
    fun enqueue(mission: BotMission): BotMission {
        val current = all().toMutableList()
        current.add(mission)
        writeAll(current)
        return mission
    }

    @Synchronized
    fun update(mission: BotMission): BotMission {
        val current = all().toMutableList()
        val idx = current.indexOfFirst { it.missionId == mission.missionId }
        val stamped = mission.copy(updatedAt = System.currentTimeMillis())
        if (idx >= 0) current[idx] = stamped else current.add(stamped)
        writeAll(current)
        return stamped
    }

    /**
     * Single-owner FIFO claim: returns the oldest QUEUED mission without an active owner
     * and atomically marks it RUNNING with [ownerId].
     */
    @Synchronized
    fun claimNext(ownerId: String): BotMission? {
        val current = all().toMutableList()
        // Enforce single active owner across the queue.
        if (current.any { it.status == BotMissionStatus.RUNNING && it.ownerId != null && it.ownerId != ownerId }) {
            return null
        }
        val idx = current.indexOfFirst { it.status == BotMissionStatus.QUEUED && it.ownerId == null }
        if (idx < 0) return null
        val claimed = current[idx].copy(
            status = BotMissionStatus.RUNNING,
            ownerId = ownerId,
            updatedAt = System.currentTimeMillis(),
        )
        current[idx] = claimed
        writeAll(current)
        return claimed
    }

    /**
     * Parallel-aware claim: returns the oldest QUEUED mission whose lock key ([keyOf], typically
     * "repo@branch") is not held by another RUNNING mission, and atomically marks it RUNNING.
     * At most [maxActive] missions may be RUNNING at once. Different repos run fully in parallel;
     * missions targeting the same repo+branch are serialized to avoid commit conflicts.
     */
    @Synchronized
    fun claimParallel(ownerId: String, maxActive: Int, keyOf: (BotMission) -> String): BotMission? {
        val current = all().toMutableList()
        val running = current.filter { it.status == BotMissionStatus.RUNNING }
        if (running.size >= maxActive.coerceIn(1, 8)) return null
        val runningKeys = running.map(keyOf).toSet()
        val idx = current.indexOfFirst {
            it.status == BotMissionStatus.QUEUED && it.ownerId == null && keyOf(it) !in runningKeys
        }
        if (idx < 0) return null
        val claimed = current[idx].copy(
            status = BotMissionStatus.RUNNING,
            ownerId = ownerId,
            updatedAt = System.currentTimeMillis(),
        )
        current[idx] = claimed
        writeAll(current)
        return claimed
    }

    @Synchronized
    fun pause(missionId: String, reason: String = "Kullanıcı tarafından duraklatıldı."): BotMission? {
        val m = get(missionId) ?: return null
        return update(
            m.copy(
                status = BotMissionStatus.PAUSED_FOR_USER,
                pauseReason = reason,
                ownerId = null,
            ),
        )
    }

    @Synchronized
    fun resume(missionId: String): BotMission? {
        val m = get(missionId) ?: return null
        if (m.status != BotMissionStatus.PAUSED_FOR_USER) return m
        return update(
            m.copy(
                status = BotMissionStatus.QUEUED,
                pauseReason = null,
                pauseOptions = emptyList(),
                ownerId = null,
            ),
        )
    }

    @Synchronized
    fun reassign(missionId: String, newBotId: String): BotMission? {
        val m = get(missionId) ?: return null
        return update(
            m.copy(
                botId = newBotId,
                status = if (m.status == BotMissionStatus.PAUSED_FOR_USER) BotMissionStatus.QUEUED else m.status,
                ownerId = null,
                decisionLog = m.decisionLog + SupervisorDecision(
                    type = SupervisorDecisionType.CONTINUE,
                    summary = "Görev yeni bota atandı: $newBotId",
                ),
            ),
        )
    }

    @Synchronized
    fun stop(missionId: String): BotMission? {
        val m = get(missionId) ?: return null
        return update(
            m.copy(
                status = BotMissionStatus.CANCELLED,
                ownerId = null,
                pauseReason = null,
            ),
        )
    }

    private fun writeAll(missions: List<BotMission>) {
        table?.let { t ->
            t.replaceAll(missions.map { it.missionId to it.toJson().toString() })
            return
        }
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        missions.forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(2))
            tmp.delete()
        }
    }
}
