package com.suarez.coder.bots

import org.json.JSONArray
import java.io.File

/**
 * Crash-safe persistent FIFO queue for autonomous bot missions.
 * Compatible with QueueWorker: enforces single-owner claim semantics and supports
 * Pause, Resume, Reassign and Stop operations.
 */
class BotQueueStore(private val file: File) {

    @Synchronized
    fun all(): List<BotMission> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(BotMission.fromJson(it)) }
                }
            }
        }.getOrElse { emptyList() }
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
