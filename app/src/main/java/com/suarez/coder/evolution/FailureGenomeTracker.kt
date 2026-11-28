package com.suarez.coder.evolution

import com.suarez.coder.llm.ModelPresetRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Eight root-cause axes for structured failure genome classification. */
enum class FailureAxis(val label: String) {
    DIFF_MISMATCH("Diff Uyuşmazlığı"),
    CI_COMPILE_REGRESSION("CI Derleme Kırılması"),
    OSCILLATION_LOOP("Düzenleme Salınımı"),
    WATCHDOG_CHATTER("Watchdog Akış Kesimi"),
    ROUTE_STARVATION("Rota / Adım Açlığı"),
    PREFLIGHT_BLOCK("Ön Kontrol Engeli"),
    ESCALATION_EXHAUSTION("Yükseltme Tükenmesi"),
    USER_CORRECTION("Kullanıcı Düzeltmesi"),
}

/** Persistent genome record for a recurring root-cause failure pattern. */
data class FailureGenomeRecord(
    val genomeId: String,
    val axis: FailureAxis,
    val family: String,
    val modelId: String,
    val repo: String,
    val signature: String,
    val occurrences: Int = 1,
    val sessionIds: Set<String> = emptySet(),
    val wastedUsd: Double = 0.0,
    val mitigatedCount: Int = 0,
    val compiledGuardId: String? = null,
    val firstSeenAt: Long = System.currentTimeMillis(),
    val lastSeenAt: Long = System.currentTimeMillis(),
) {
    val severityScore: Double
        get() = occurrences * 1.5 + sessionIds.size * 2.0 + wastedUsd * 20.0 - mitigatedCount * 1.2

    fun toJson(): JSONObject = JSONObject()
        .put("id", genomeId)
        .put("axis", axis.name)
        .put("family", family)
        .put("model", modelId)
        .put("repo", repo)
        .put("sig", signature)
        .put("occ", occurrences)
        .put("sessions", JSONArray(sessionIds.toList()))
        .put("wasted", wastedUsd)
        .put("mitigated", mitigatedCount)
        .put("guard", compiledGuardId ?: JSONObject.NULL)
        .put("first", firstSeenAt)
        .put("last", lastSeenAt)

    companion object {
        fun fromJson(o: JSONObject): FailureGenomeRecord {
            val sessions = o.optJSONArray("sessions")?.let { a ->
                (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toSet()
            } ?: emptySet()
            return FailureGenomeRecord(
                genomeId = o.getString("id"),
                axis = runCatching { FailureAxis.valueOf(o.optString("axis")) }.getOrDefault(FailureAxis.DIFF_MISMATCH),
                family = o.optString("family", "UNKNOWN"),
                modelId = o.optString("model"),
                repo = o.optString("repo"),
                signature = o.optString("sig"),
                occurrences = o.optInt("occ", 1),
                sessionIds = sessions,
                wastedUsd = o.optDouble("wasted", 0.0),
                mitigatedCount = o.optInt("mitigated", 0),
                compiledGuardId = o.optNullableString("guard"),
                firstSeenAt = o.optLong("first", 0L),
                lastSeenAt = o.optLong("last", 0L),
            )
        }
    }
}

/**
 * Evolution v2 — Failure Genome Tracker.
 * Extracts root-cause failure genes from every [SessionTrace] ($0 deterministic classification)
 * so [CompiledGuardEngine] and [AdaptiveHarnessTuner] can eliminate recurring failure classes.
 */
class FailureGenomeTracker(private val file: File? = null) {
    private val records = LinkedHashMap<String, FailureGenomeRecord>()

    init {
        load()
    }

    @Synchronized
    fun all(): List<FailureGenomeRecord> =
        records.values.sortedByDescending { it.severityScore }

    @Synchronized
    fun topHotspots(limit: Int = 10): List<FailureGenomeRecord> =
        all().take(limit)

    @Synchronized
    fun forModel(modelId: String): List<FailureGenomeRecord> {
        val norm = ModelPresetRegistry.normalize(modelId)
        return records.values.filter { ModelPresetRegistry.normalize(it.modelId) == norm }
    }

    /** Extracts 0..N failure genes from [trace] and merges them into the persistent genome map. */
    @Synchronized
    fun ingest(trace: SessionTrace): List<FailureGenomeRecord> {
        val primaryModel = trace.modelsUsed.lastOrNull().orEmpty().ifBlank { "unknown" }
        val preset = ModelPresetRegistry.resolve(primaryModel)
        val extracted = extractAxes(trace)
        if (extracted.isEmpty()) return emptyList()
        val perGeneWaste = if (trace.success) 0.0 else (trace.totalCostUsd / extracted.size.coerceAtLeast(1))
        val updated = ArrayList<FailureGenomeRecord>()
        for ((axis, rawSig) in extracted) {
            val normSig = normalizeSignature(rawSig)
            val id = "${axis.name}|${preset.family.name}|${normSig.hashCode().toUInt().toString(16)}"
            val cur = records[id]
            val sess = (cur?.sessionIds ?: emptySet()) + listOfNotNull(trace.sessionId.takeIf { it.isNotBlank() } ?: trace.id)
            val next = if (cur == null) {
                FailureGenomeRecord(
                    genomeId = id,
                    axis = axis,
                    family = preset.family.name,
                    modelId = primaryModel,
                    repo = trace.repo,
                    signature = normSig,
                    occurrences = 1,
                    sessionIds = sess.take(30).toSet(),
                    wastedUsd = perGeneWaste,
                    firstSeenAt = trace.at.takeIf { it > 0 } ?: System.currentTimeMillis(),
                    lastSeenAt = trace.at.takeIf { it > 0 } ?: System.currentTimeMillis(),
                )
            } else {
                cur.copy(
                    modelId = primaryModel.ifBlank { cur.modelId },
                    repo = trace.repo.ifBlank { cur.repo },
                    occurrences = cur.occurrences + 1,
                    sessionIds = sess.take(30).toSet(),
                    wastedUsd = cur.wastedUsd + perGeneWaste,
                    lastSeenAt = maxOf(cur.lastSeenAt, trace.at),
                )
            }
            records[id] = next
            updated += next
        }
        trimAndSave()
        return updated
    }

    @Synchronized
    fun linkGuard(genomeId: String, guardId: String) {
        val cur = records[genomeId] ?: return
        records[genomeId] = cur.copy(compiledGuardId = guardId, mitigatedCount = cur.mitigatedCount + 1)
        save()
    }

    @Synchronized
    fun recordMitigation(guardId: String) {
        var changed = false
        for ((k, v) in records.entries) {
            if (v.compiledGuardId == guardId) {
                records[k] = v.copy(mitigatedCount = v.mitigatedCount + 1)
                changed = true
            }
        }
        if (changed) save()
    }

    private fun trimAndSave() {
        if (records.size > MAX_GENOMES) {
            val keep = records.values.sortedByDescending { it.severityScore }.take(MAX_GENOMES).map { it.genomeId }.toSet()
            records.keys.retainAll(keep)
        }
        save()
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            runCatching { FailureGenomeRecord.fromJson(o) }.getOrNull()?.let { records[it.genomeId] = it }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            records.values.forEach { arr.put(it.toJson()) }
            f.writeText(arr.toString())
        }
    }

    companion object {
        const val MAX_GENOMES = 120

        fun normalizeSignature(raw: String): String =
            raw.trim()
                .replace(Regex("\\b[0-9a-f]{7,40}\\b"), "<sha>")
                .replace(Regex(":\\d+(:\\d+)?"), ":<line>")
                .replace(Regex("\\s+"), " ")
                .take(140)
                .ifBlank { "unspecified" }

        /** Pure root-cause classifier over [SessionTrace]. */
        fun extractAxes(t: SessionTrace): List<Pair<FailureAxis, String>> {
            val out = ArrayList<Pair<FailureAxis, String>>()
            if (t.turnCount == 0 && t.steps.isEmpty() && !t.route.equals("QUESTION_ONLY", true) && t.request.isNotBlank()) {
                out += FailureAxis.ROUTE_STARVATION to "zero-turn:${t.route ?: "UNKNOWN"}"
            } else if (t.steps == listOf("need_more_info")) {
                out += FailureAxis.ROUTE_STARVATION to "stalled:need_more_info"
            }
            if (t.diffErrorCount > 0 || t.searchReplaceTier3Count >= 2) {
                val sample = t.diffErrorSamples.firstOrNull().orEmpty().ifBlank { "search_replace_mismatch(diffErr=${t.diffErrorCount},t3=${t.searchReplaceTier3Count})" }
                out += FailureAxis.DIFF_MISMATCH to sample
            }
            if (t.ciFailureCount > 0) {
                val sig = t.ciSignatures.firstOrNull().orEmpty().ifBlank { "ci_red(count=${t.ciFailureCount})" }
                out += FailureAxis.CI_COMPILE_REGRESSION to sig
            }
            if (t.oscillationEscalationsCount > 0) {
                out += FailureAxis.OSCILLATION_LOOP to "oscillation(count=${t.oscillationEscalationsCount})"
            }
            if (t.watchdogCuts > 0) {
                out += FailureAxis.WATCHDOG_CHATTER to "watchdog_cut(count=${t.watchdogCuts})"
            }
            if (t.preflightBlocksCount > 0 || t.prePushGateWarningsCount > 0) {
                out += FailureAxis.PREFLIGHT_BLOCK to "preflight(blocks=${t.preflightBlocksCount},warn=${t.prePushGateWarningsCount})"
            }
            if (t.escalations.isNotEmpty() && (t.stopped || t.ciFailureCount > 0)) {
                out += FailureAxis.ESCALATION_EXHAUSTION to "escalation_failed(${t.escalations.joinToString("->").take(80)})"
            }
            if (t.userCorrection || t.rating < 0) {
                out += FailureAxis.USER_CORRECTION to "user_correction(rating=${t.rating})"
            }
            return out
        }
    }
}
