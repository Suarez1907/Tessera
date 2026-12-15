package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

/**
 * P6 paylaşılan VPS iş raporu sözleşmesi (`GET /v2/jobs/{id}` / `/report`).
 * Tolerant deserialize: eksik veya bozuk alan → güvenli default; eski koşucu sürümleriyle
 * geriye dönük uyumlu. Bu modeller sır içermez; `promptPreview` sunucuda redakte edilmiştir.
 */
enum class VpsJobStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    FAILED,
    UNKNOWN,
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == CANCELLED || this == FAILED

    companion object {
        fun from(
            raw: String,
            terminalFlag: Boolean = false,
        ): VpsJobStatus =
            when (raw.trim().lowercase()) {
                "completed", "done" -> COMPLETED
                "cancelled", "canceled" -> CANCELLED
                "error", "failed", "interrupted", "hard_stop" -> FAILED
                "running" -> RUNNING
                "paused" -> PAUSED
                "queued" -> QUEUED
                else -> if (terminalFlag) FAILED else UNKNOWN
            }
    }
}

/** Maliyet & performans metrikleri: `$cost`, modeller, turns, token'lar, KV-cache %, 429/hata. */
data class VpsJobMetrics(
    val costUsd: Double = 0.0,
    val model: String = "",
    val modelBreakdown: String = "",
    val turns: Int = 0,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val cacheHitPct: Int = 0,
    val rateLimits429: Int = 0,
    val errorsCount: Int = 0,
    val durationMs: Long = 0L,
) {
    companion object {
        fun fromJson(
            o: JSONObject,
            fallbackDurationMs: Long = 0L,
        ): VpsJobMetrics {
            val input = o.optLong("inputTokens", 0L)
            val cached = o.optLong("cachedTokens", 0L)
            val explicitPct = o.optInt("cacheHitPct", 0)
            val pct =
                if (explicitPct > 0) {
                    explicitPct
                } else if (input > 0L) {
                    ((cached.coerceAtLeast(0L) * 100L) / input).toInt().coerceIn(0, 100)
                } else {
                    0
                }
            val duration = o.optLong("durationMs", 0L).takeIf { it > 0L } ?: fallbackDurationMs
            return VpsJobMetrics(
                costUsd = o.optDouble("costUsd", o.optDouble("estimatedUsd", 0.0)),
                model = o.optString("model"),
                modelBreakdown = o.optString("modelBreakdown"),
                turns = o.optInt("turns", 0),
                inputTokens = input,
                outputTokens = o.optLong("outputTokens", 0L),
                cachedTokens = cached,
                cacheHitPct = pct,
                rateLimits429 = o.optInt("rateLimits429", 0),
                errorsCount = o.optInt("errorsCount", 0),
                durationMs = duration,
            )
        }
    }
}

/** Kompakt kayıtlı olay: "Detaylar" bölümündeki katlanabilir log görüntüleyici için. */
data class VpsJobEvent(
    val id: Long = 0L,
    val type: String = "",
    val message: String = "",
    val tsMs: Long = 0L,
) {
    companion object {
        fun fromJson(o: JSONObject): VpsJobEvent =
            VpsJobEvent(
                id = o.optLong("id", 0L),
                type = o.optString("type"),
                message = o.optString("message"),
                tsMs = o.optLong("tsMs", 0L),
            )
    }
}

/**
 * Zengin iş detayı/raporu: durum, repo/dal, zaman damgaları, "Ne yapıldı" özeti, değişen
 * dosyalar, PR bağlantısı, test/CI sonucu, maliyet & performans metrikleri ve olay zaman çizelgesi.
 */
data class VpsJobDetail(
    val jobId: String,
    val repo: String = "",
    val baseBranch: String = "",
    val newBranch: String = "",
    val rawStatus: String = "",
    val terminalFlag: Boolean = false,
    val createdAtMs: Long = 0L,
    val startedAtMs: Long = 0L,
    val finishedAtMs: Long = 0L,
    val promptPreview: String = "",
    val summary: String = "",
    val whatWasDone: String = "",
    val changedFiles: List<String> = emptyList(),
    val prNumber: Int = 0,
    val prUrl: String = "",
    val ciStatus: String = "",
    val localTest: String = "",
    val metrics: VpsJobMetrics = VpsJobMetrics(),
    val events: List<VpsJobEvent> = emptyList(),
) {
    val status: VpsJobStatus get() = VpsJobStatus.from(rawStatus, terminalFlag)
    val isTerminal: Boolean get() = status.isTerminal

    val durationMs: Long
        get() =
            metrics.durationMs.takeIf { it > 0L }
                ?: if (startedAtMs > 0L && finishedAtMs > startedAtMs) finishedAtMs - startedAtMs else 0L

    /** "Ne yapıldı": whatWasDone varsa o, yoksa summary, yoksa durum tabanlı kısa cümle. */
    val humanSummary: String
        get() =
            whatWasDone.trim().ifBlank {
                summary.trim().ifBlank {
                    when (status) {
                        VpsJobStatus.COMPLETED -> "VPS işi tamamlandı: ${repo.ifBlank { "VPS işi" }}."
                        VpsJobStatus.CANCELLED -> "VPS işi iptal edildi: ${repo.ifBlank { "VPS işi" }}."
                        VpsJobStatus.FAILED -> "VPS işi başarısız oldu: ${repo.ifBlank { "VPS işi" }}."
                        else -> "VPS işi ${rawStatus.ifBlank { "bilinmeyen durum" }}: ${repo.ifBlank { "VPS işi" }}."
                    }
                }
            }

    companion object {
        /** Tolerant parse: `jobId` boşsa null; diğer tüm eksik alanlar default alır. */
        fun fromJson(o: JSONObject): VpsJobDetail? {
            val id = o.optString("jobId").trim().ifBlank { o.optString("job_id").trim() }
            if (id.isBlank()) return null
            val started = o.optLong("startedAtMs", 0L)
            val finished = o.optLong("finishedAtMs", 0L)
            val fallbackDuration = if (started > 0L && finished > started) finished - started else 0L
            val files = o.optJSONArray("changedFiles")
            val changed =
                if (files == null) {
                    emptyList()
                } else {
                    (0 until files.length()).mapNotNull { i -> files.optString(i)?.trim()?.takeIf { it.isNotBlank() } }
                }
            val events = o.optJSONArray("events")
            val eventList =
                if (events == null) {
                    emptyList()
                } else {
                    (0 until events.length()).mapNotNull { i -> events.optJSONObject(i)?.let(VpsJobEvent::fromJson) }
                }
            return VpsJobDetail(
                jobId = id,
                repo = o.optString("repo"),
                baseBranch = o.optString("baseBranch"),
                newBranch = o.optString("newBranch"),
                rawStatus = o.optString("status"),
                terminalFlag = o.optBoolean("terminal", false),
                createdAtMs = o.optLong("createdAtMs", 0L),
                startedAtMs = started,
                finishedAtMs = finished,
                promptPreview = o.optString("promptPreview"),
                summary = o.optString("summary"),
                whatWasDone = o.optString("whatWasDone"),
                changedFiles = changed,
                prNumber = o.optInt("prNumber", 0),
                prUrl = o.optString("prUrl").takeIf { it != "null" }.orEmpty(),
                ciStatus = o.optString("ciStatus"),
                localTest = o.optString("localTest"),
                metrics = VpsJobMetrics.fromJson(o, fallbackDuration),
                events = eventList,
            )
        }

        /** `{"ok":true,"job":{...}}` zarfından parse; zarf yoksa null. */
        fun fromEnvelope(o: JSONObject): VpsJobDetail? = o.optJSONObject("job")?.let(::fromJson)
    }
}

/** Liste özeti (`GET /v2/jobs` öğesi) → ortak durum sınıflandırması. */
fun vpsJobStatusOf(
    rawStatus: String,
    terminalFlag: Boolean,
): VpsJobStatus = VpsJobStatus.from(rawStatus, terminalFlag)

/** JSON dizisi helper'ı: core tarafında testlerde kullanılır. */
internal fun jsonArrayToStringList(arr: JSONArray?): List<String> =
    if (arr == null) {
        emptyList()
    } else {
        (0 until arr.length()).mapNotNull { i -> arr.optString(i)?.trim()?.takeIf { s -> s.isNotBlank() } }
    }
