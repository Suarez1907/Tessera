package com.suarez.coder.mesh

import org.json.JSONArray
import org.json.JSONObject

/**
 * 1. TypedHandoffProtocol (Sıfır-Laf Devir Zarfı).
 *
 * `ContractDagRunner`, `SelfHealingLadder`, `BotRunnerPool` ve `DurableMailbox` arasındaki
 * tüm model-model ve görev devirlerinde serbest metin yerine kompakt, deterministik JSON / metin
 * zarfı taşır; başarısız hipotez kara listesi sayesinde aynı kırık çözümün tekrarını önler.
 */
data class TargetRange(
    val path: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
) {
    fun label(): String = when {
        startLine != null && endLine != null -> "$path:$startLine-$endLine"
        startLine != null -> "$path:$startLine"
        else -> path
    }

    fun toJson(): JSONObject = JSONObject().put("path", path).apply {
        startLine?.let { put("startLine", it) }
        endLine?.let { put("endLine", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): TargetRange = TargetRange(
            path = obj.optString("path"),
            startLine = if (obj.has("startLine") && !obj.isNull("startLine")) obj.optInt("startLine") else null,
            endLine = if (obj.has("endLine") && !obj.isNull("endLine")) obj.optInt("endLine") else null,
        )
    }
}

data class HandoffPacket(
    val taskId: String,
    val goalSummary: String,
    val targetFiles: List<TargetRange> = emptyList(),
    val interfaceContracts: List<String> = emptyList(),
    val callSiteSnippets: List<String> = emptyList(),
    val hardInvariants: List<String> = DEFAULT_INVARIANTS,
    val forbiddenPaths: List<String> = emptyList(),
    val failedHypotheses: List<String> = emptyList(),
    val rootCauseDigest: String = "",
    val acceptanceChecks: List<String> = emptyList(),
    val recommendedSkills: List<String> = emptyList(),
    val recommendedEffortLane: String = "",
    val cacheSimilarity: Double? = null,
) {
    fun withFailedHypothesis(hypothesis: String): HandoffPacket {
        val norm = hypothesis.trim().take(180)
        if (norm.isBlank() || failedHypotheses.any { it.equals(norm, ignoreCase = true) }) return this
        return copy(failedHypotheses = (failedHypotheses + norm).takeLast(10))
    }

    fun isRepeatedHypothesis(candidate: String): Boolean {
        val norm = candidate.trim()
        if (norm.isBlank()) return false
        return failedHypotheses.any { it.equals(norm, ignoreCase = true) || norm.contains(it, ignoreCase = true) }
    }

    /** Yasak yolların değiştirilip değiştirilmediğini deterministik denetler. */
    fun checkForbiddenPath(candidatePath: String): String? {
        val clean = candidatePath.trim().removePrefix("./")
        val hit = forbiddenPaths.firstOrNull { fp ->
            val fClean = fp.trim().removePrefix("./")
            clean == fClean || clean.startsWith(fClean.trimEnd('/') + "/")
        } ?: return null
        return "HandoffPacket ihlali: '$clean' yasak kapsamda ('$hit')."
    }

    /** Mailbox ve düşük tokenlı devirler için sıfır-laf kompakt blok üretir. */
    fun toCompactPrompt(maxChars: Int = 2_400): String = buildString {
        appendLine("[HANDOFF #$taskId]")
        appendLine("Hedef: ${goalSummary.take(220)}")
        if (targetFiles.isNotEmpty()) {
            appendLine("Hedef Dosyalar: ${targetFiles.joinToString(", ") { it.label() }}")
        }
        if (rootCauseDigest.isNotBlank()) {
            appendLine("Kök Neden:\n${rootCauseDigest.take(520)}")
        }
        if (interfaceContracts.isNotEmpty()) {
            appendLine("Arayüz Kontratları:")
            interfaceContracts.take(8).forEach { appendLine("- $it") }
        }
        if (callSiteSnippets.isNotEmpty()) {
            appendLine("1-Hop Çağıranlar:")
            callSiteSnippets.take(6).forEach { appendLine(it) }
        }
        if (hardInvariants.isNotEmpty()) {
            appendLine("Değişmezler: ${hardInvariants.joinToString(" | ")}")
        }
        if (forbiddenPaths.isNotEmpty()) {
            appendLine("Yasak Yollar: ${forbiddenPaths.joinToString(", ")}")
        }
        if (recommendedSkills.isNotEmpty()) {
            appendLine("Önerilen Skiller: ${recommendedSkills.joinToString(", ")}")
        }
        if (recommendedEffortLane.isNotBlank()) {
            val simSuffix = cacheSimilarity?.let { " (0-token NPU benzerlik=${"%.2f".format(java.util.Locale.US, it)})" } ?: ""
            appendLine("Önerilen Minimum Efor: $recommendedEffortLane$simSuffix")
        }
        if (failedHypotheses.isNotEmpty()) {
            appendLine("Başarısız Hipotez Kara Listesi (TEKRAR DENEME):")
            failedHypotheses.takeLast(5).forEach { appendLine("× $it") }
        }
        if (acceptanceChecks.isNotEmpty()) {
            appendLine("Kabul: ${acceptanceChecks.joinToString("; ")}")
        }
    }.trim().take(maxChars)

    fun toJson(): JSONObject = JSONObject()
        .put("taskId", taskId)
        .put("goalSummary", goalSummary)
        .put("targetFiles", JSONArray().apply { targetFiles.forEach { put(it.toJson()) } })
        .put("interfaceContracts", JSONArray(interfaceContracts))
        .put("callSiteSnippets", JSONArray(callSiteSnippets))
        .put("hardInvariants", JSONArray(hardInvariants))
        .put("forbiddenPaths", JSONArray(forbiddenPaths))
        .put("failedHypotheses", JSONArray(failedHypotheses))
        .put("rootCauseDigest", rootCauseDigest)
        .put("acceptanceChecks", JSONArray(acceptanceChecks))
        .put("recommendedSkills", JSONArray(recommendedSkills))
        .put("recommendedEffortLane", recommendedEffortLane)
        .apply { cacheSimilarity?.let { put("cacheSimilarity", it) } }

    companion object {
        val DEFAULT_INVARIANTS = listOf(
            "architectModel kilitli kalır",
            "allowAutoMerge=false",
            "ProofCarryingPatchGate atlanamaz",
        )

        fun fromJson(obj: JSONObject): HandoffPacket {
            fun strList(k: String): List<String> {
                val arr = obj.optJSONArray(k) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val ranges = buildList {
                val arr = obj.optJSONArray("targetFiles")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(TargetRange.fromJson(it)) }
                    }
                }
            }
            return HandoffPacket(
                taskId = obj.optString("taskId"),
                goalSummary = obj.optString("goalSummary"),
                targetFiles = ranges,
                interfaceContracts = strList("interfaceContracts"),
                callSiteSnippets = strList("callSiteSnippets"),
                hardInvariants = strList("hardInvariants").ifEmpty { DEFAULT_INVARIANTS },
                forbiddenPaths = strList("forbiddenPaths"),
                failedHypotheses = strList("failedHypotheses"),
                rootCauseDigest = obj.optString("rootCauseDigest"),
                acceptanceChecks = strList("acceptanceChecks"),
                recommendedSkills = strList("recommendedSkills"),
                recommendedEffortLane = obj.optString("recommendedEffortLane"),
                cacheSimilarity = if (obj.has("cacheSimilarity") && !obj.isNull("cacheSimilarity")) obj.optDouble("cacheSimilarity") else null,
            )
        }
    }
}
