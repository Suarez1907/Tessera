package com.suarez.coder.evolution

import com.suarez.coder.llm.ModelFamily
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.ThinkingMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Closed-loop adjustment synthesized for a specific model's 22-parameter preset. */
data class HarnessTuneProposal(
    val id: String,
    val modelId: String,
    val parameter: String,
    val oldValue: String,
    val newValue: String,
    val reason: String,
    val patchJson: String,
    val applied: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("model", modelId)
        .put("param", parameter)
        .put("old", oldValue)
        .put("new", newValue)
        .put("reason", reason)
        .put("patch", patchJson)
        .put("applied", applied)
        .put("at", createdAt)

    companion object {
        fun fromJson(o: JSONObject): HarnessTuneProposal = HarnessTuneProposal(
            id = o.getString("id"),
            modelId = o.optString("model"),
            parameter = o.optString("param"),
            oldValue = o.optString("old"),
            newValue = o.optString("new"),
            reason = o.optString("reason"),
            patchJson = o.optString("patch", "{}"),
            applied = o.optBoolean("applied", false),
            createdAt = o.optLong("at", 0L),
        )
    }
}

/**
 * Evolution v2 — Adaptive Harness Tuner.
 * Observes [FailureGenomeTracker] hotspots per model and computes safe, bounded adjustments to
 * [ModelPresetRegistry] overrides (watchdog prose ceiling, editor temperature, thinking level, output ceiling)
 * while strictly honoring provider constraints (e.g. MiniMax > 0.0, Gemini 3+/4 = 1.0, reasoning temp locks).
 */
class AdaptiveHarnessTuner(private val file: File? = null) {
    private val proposals = LinkedHashMap<String, HarnessTuneProposal>()

    init {
        load()
    }

    @Synchronized
    fun all(): List<HarnessTuneProposal> = proposals.values.sortedByDescending { it.createdAt }

    /**
     * Synthesizes safe parameter adjustments from [genomes] against [currentOverridesJson].
     * When [autoApply] is true (`autonomyLevel >= 2`), returns updated overrides JSON alongside proposals.
     */
    @Synchronized
    fun synthesize(
        genomes: List<FailureGenomeRecord>,
        currentOverridesJson: String,
        autoApply: Boolean,
    ): Pair<List<HarnessTuneProposal>, String> {
        var overrides = currentOverridesJson
        val created = ArrayList<HarnessTuneProposal>()
        val byModel = genomes.groupBy { ModelPresetRegistry.normalize(it.modelId) }

        for ((normModel, modelGenomes) in byModel) {
            if (normModel.isBlank() || normModel == "unknown") continue
            val preset = ModelPresetRegistry.resolve(normModel, overrides)

            // 1. Watchdog chatter hotspot -> tighten watchdogProseLimit
            val chatterHits = modelGenomes.filter { it.axis == FailureAxis.WATCHDOG_CHATTER }.sumOf { it.occurrences }
            if (chatterHits >= 2 && preset.watchdogProseLimit > 800) {
                val nextLimit = (preset.watchdogProseLimit - 250).coerceAtLeast(750)
                val id = "tune_${normModel.replace('/', '_')}_watchdog"
                if (id !in proposals && nextLimit < preset.watchdogProseLimit) {
                    val patch = JSONObject().put("watchdogProseLimit", nextLimit)
                    val prop = HarnessTuneProposal(
                        id = id,
                        modelId = preset.id,
                        parameter = "watchdogProseLimit",
                        oldValue = preset.watchdogProseLimit.toString(),
                        newValue = nextLimit.toString(),
                        reason = "$chatterHits akış kesimi gözlendi; düzyazı tavanı daraltıldı.",
                        patchJson = patch.toString(),
                        applied = autoApply,
                    )
                    proposals[id] = prop
                    created += prop
                    if (autoApply) overrides = ModelPresetRegistry.putOverride(overrides, preset.id, patch)
                }
            }

            // 2. Diff mismatch / oscillation hotspot -> lower editorTemperature safely & bump editor thinking
            val diffHits = modelGenomes
                .filter { it.axis == FailureAxis.DIFF_MISMATCH || it.axis == FailureAxis.OSCILLATION_LOOP }
                .sumOf { it.occurrences }
            if (diffHits >= 2) {
                val curTemp = preset.editorTemperature
                val canCool = preset.supportsTemperature &&
                    curTemp != null &&
                    !(preset.family == ModelFamily.GEMINI && !preset.id.contains("2.5")) &&
                    preset.family != ModelFamily.MINIMAX
                if (canCool && curTemp != null && curTemp > 0.05) {
                    val nextTemp = 0.0
                    val id = "tune_${normModel.replace('/', '_')}_edtemp"
                    if (id !in proposals) {
                        val patch = JSONObject().put("editorTemperature", nextTemp)
                        val prop = HarnessTuneProposal(
                            id = id,
                            modelId = preset.id,
                            parameter = "editorTemperature",
                            oldValue = curTemp.toString(),
                            newValue = nextTemp.toString(),
                            reason = "$diffHits diff/salınım hatası gözlendi; deterministik düzenleme sıcaklığına çekildi.",
                            patchJson = patch.toString(),
                            applied = autoApply,
                        )
                        proposals[id] = prop
                        created += prop
                        if (autoApply) overrides = ModelPresetRegistry.putOverride(overrides, preset.id, patch)
                    }
                }
                if (preset.thinkingMode != ThinkingMode.NONE && preset.defaultEditorThinking in setOf(null, "minimal")) {
                    val id = "tune_${normModel.replace('/', '_')}_edthink"
                    if (id !in proposals) {
                        val patch = JSONObject().put("defaultEditorThinking", "low")
                        val prop = HarnessTuneProposal(
                            id = id,
                            modelId = preset.id,
                            parameter = "defaultEditorThinking",
                            oldValue = preset.defaultEditorThinking ?: "none",
                            newValue = "low",
                            reason = "$diffHits diff/salınım hatası sonrası uygulayıcı düşünme seviyesi low'a yükseltildi.",
                            patchJson = patch.toString(),
                            applied = autoApply,
                        )
                        proposals[id] = prop
                        created += prop
                        if (autoApply) overrides = ModelPresetRegistry.putOverride(overrides, preset.id, patch)
                    }
                }
            }
        }

        if (created.isNotEmpty()) save()
        return created to overrides
    }

    /** Manually applies a pending [HarnessTuneProposal] onto [currentOverridesJson]. */
    @Synchronized
    fun applyProposal(id: String, currentOverridesJson: String): String? {
        val prop = proposals[id] ?: return null
        val patch = runCatching { JSONObject(prop.patchJson) }.getOrNull() ?: return null
        val updated = ModelPresetRegistry.putOverride(currentOverridesJson, prop.modelId, patch)
        proposals[id] = prop.copy(applied = true)
        save()
        return updated
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        val arr = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            runCatching { HarnessTuneProposal.fromJson(o) }.getOrNull()?.let { proposals[it.id] = it }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            proposals.values.forEach { arr.put(it.toJson()) }
            f.writeText(arr.toString())
        }
    }
}
