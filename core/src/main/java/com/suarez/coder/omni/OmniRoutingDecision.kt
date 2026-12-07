package com.suarez.coder.omni

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Deterministic routing decision produced by [OmniCapabilityRouter].
 *
 * Non-negotiable invariants enforced on construction:
 * - [allowAutoMerge] MUST remain `false`.
 * - [OmniCapability.RESEARCH_READ_ONLY] MUST strictly enforce [readOnlyEnforced] `= true`.
 * - [confidence] is finite and bounded in `0.0..1.0`.
 */
data class OmniRoutingDecision(
    val primaryCapability: OmniCapability,
    val confidence: Double,
    val reason: String,
    val suggestedBotId: String?,
    val readOnlyEnforced: Boolean,
    val fallbackCapability: OmniCapability,
    val explicitOverrideTag: String? = null,
    val matchedSignals: List<String> = emptyList(),
    val lockedBindingPreserved: Boolean = false,
    val allowAutoMerge: Boolean = false,
) {
    init {
        require(confidence.isFinite() && confidence in 0.0..1.0) {
            "confidence must be finite and within 0.0..1.0, was $confidence"
        }
        require(!allowAutoMerge) { "allowAutoMerge must remain false" }
        require(primaryCapability != OmniCapability.RESEARCH_READ_ONLY || readOnlyEnforced) {
            "RESEARCH_READ_ONLY must strictly enforce readOnly = true"
        }
    }

    fun confidencePercent(): Int = (confidence * 100.0).roundToInt().coerceIn(0, 100)

    fun chipTitle(): String = "Omni → ${primaryCapability.badgeTarget}"

    fun chipSummary(): String = buildString {
        append(chipTitle())
        append(" · %").append(confidencePercent())
        if (readOnlyEnforced) append(" · Salt-Okunur")
        if (reason.isNotBlank()) {
            append(" · ").append(reason.take(72))
        }
    }

    fun chipDetail(): String = buildString {
        appendLine("Yetenek: ${primaryCapability.displayLabel} (${primaryCapability.name})")
        appendLine("Hedef: ${suggestedBotId ?: primaryCapability.defaultBotHandle} · Güven: %${confidencePercent()}")
        appendLine("Gerekçe: $reason")
        explicitOverrideTag?.takeIf { it.isNotBlank() }?.let {
            appendLine("Açık Kullanıcı Etiketi: $it")
        }
        if (matchedSignals.isNotEmpty()) {
            appendLine("Sinyaller: ${matchedSignals.joinToString(", ")}")
        }
        appendLine("Yedek Yetenek: ${fallbackCapability.displayLabel}")
        append("Salt-Okunur: $readOnlyEnforced · Kilitli Rol Korundu: $lockedBindingPreserved · allowAutoMerge=false")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("primaryCapability", primaryCapability.name)
        .put("confidence", confidence)
        .put("reason", reason)
        .put("readOnlyEnforced", readOnlyEnforced)
        .put("fallbackCapability", fallbackCapability.name)
        .put("matchedSignals", JSONArray(matchedSignals))
        .put("lockedBindingPreserved", lockedBindingPreserved)
        .put("allowAutoMerge", false)
        .apply {
            suggestedBotId?.takeIf { it.isNotBlank() }?.let { put("suggestedBotId", it) }
            explicitOverrideTag?.takeIf { it.isNotBlank() }?.let { put("explicitOverrideTag", it) }
        }

    companion object {
        fun fromJson(obj: JSONObject?): OmniRoutingDecision? {
            if (obj == null) return null
            val primary = OmniCapability.fromNameOrNull(obj.optString("primaryCapability")) ?: return null
            val fallback = OmniCapability.fromNameOrNull(obj.optString("fallbackCapability"))
                ?: OmniCapability.DIRECT_CHAT
            val rawConfidence = obj.optDouble("confidence", 0.5)
            val confidence = if (rawConfidence.isFinite()) rawConfidence.coerceIn(0.0, 1.0) else 0.5
            val readOnly = if (primary == OmniCapability.RESEARCH_READ_ONLY) {
                true
            } else {
                obj.optBoolean("readOnlyEnforced", primary.enforcesReadOnly)
            }
            val signals = buildList {
                val arr = obj.optJSONArray("matchedSignals")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return OmniRoutingDecision(
                primaryCapability = primary,
                confidence = confidence,
                reason = obj.optString("reason", ""),
                suggestedBotId = obj.optString("suggestedBotId").ifBlank { null },
                readOnlyEnforced = readOnly,
                fallbackCapability = fallback,
                explicitOverrideTag = obj.optString("explicitOverrideTag").ifBlank { null },
                matchedSignals = signals,
                lockedBindingPreserved = obj.optBoolean("lockedBindingPreserved", false),
                allowAutoMerge = false,
            )
        }
    }
}
