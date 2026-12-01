package com.suarez.coder.qa

import com.suarez.coder.memory.MultimodalSemanticMemory

/**
 * One cheap vision pass over UI snapshots produced by CI or the hot sandbox.
 * No model is hard-wired: the caller supplies a judge from the user's providers.
 * With no judge, a deterministic check only flags empty or black images.
 */
object VisualQaGate {
    const val MAX_FIX_ROUNDS = 2
    const val PASS = "PASS"
    const val VISUAL_DEFECT = "VISUAL_DEFECT"

    data class Result(val verdict: String, val issues: List<String>) {
        val passed: Boolean get() = verdict == PASS
    }

    data class Probe(val name: String, val bytes: ByteArray?)

    /** UI / visual surfaces. A pure logic edit does not request a vision pass. */
    fun touchesUi(paths: Collection<String>): Boolean = paths.any { path ->
        val p = path.replace('\\', '/')
        p.contains("/ui/") || p.startsWith("ui/") ||
            p.contains("/res/layout/") || p.startsWith("res/layout/") ||
            p.endsWith(".tscn") || p.endsWith(".gd") ||
            (p.contains("/blender/") && p.endsWith(".py")) || p.startsWith("blender/") && p.endsWith(".py")
    }

    fun collectArtifacts(names: Collection<String>): List<String> =
        names.map { it.trim() }.filter { name ->
            val base = name.substringAfterLast('/').substringAfterLast('\\')
            base.matches(Regex("(?i).*(preview|snapshot|roborazzi|paparazzi).*\\.png"))
        }.distinct().sorted()

    /** Strict JSON. Anything else is a defect so a sloppy model cannot sneak a merge through. */
    fun parse(json: String): Result {
        val o = runCatching { org.json.JSONObject(json.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()) }.getOrNull()
            ?: return Result(VISUAL_DEFECT, listOf("Görsel QA JSON ayrışmadı."))
        val verdict = o.optString("verdict").trim()
        val issues = o.optJSONArray("issues")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
        return when (verdict) {
            PASS -> Result(PASS, emptyList())
            VISUAL_DEFECT -> Result(VISUAL_DEFECT, issues.ifEmpty { listOf("Görsel kusur bildirildi.") })
            else -> Result(VISUAL_DEFECT, listOf("Beklenmeyen hüküm: $verdict"))
        }
    }

    /** $0 fallback. Empty or near-black payloads are defects; a normal PNG is not guessed into a failure. */
    fun heuristic(images: List<Probe>): Result {
        if (images.isEmpty()) return Result(VISUAL_DEFECT, listOf("Görsel artifact yok."))
        val issues = ArrayList<String>()
        for (img in images) {
            val b = img.bytes
            if (b == null || b.size < 32) {
                issues += "${img.name}: boş veya siyah render"
                continue
            }
            val sample = b.copyOfRange(0, minOf(b.size, 512))
            val nonzero = sample.count { it.toInt() != 0 }
            if (nonzero < sample.size / 20) issues += "${img.name}: boş veya siyah render"
        }
        return if (issues.isEmpty()) Result(PASS, emptyList()) else Result(VISUAL_DEFECT, issues)
    }

    fun prompt(): String = "Ekran görüntüsünü denetle. Yalnızca JSON döndür: " +
        "{\"verdict\":\"PASS\"|\"VISUAL_DEFECT\",\"issues\":[\"...\"]}. " +
        "Kusurlar: kesilen veya taşan metin, durum çubuğu çakışması, düşük kontrast, bozuk hizalama, boş veya siyah render. Emoji yok."

    fun blocksMerge(result: Result?): Boolean = result != null && result.verdict == VISUAL_DEFECT

    /**
     * NPU-öncelikli görsel regresyon kapısı:
     * Önce cihazda `EmbeddingGemma 2 Vision (170M)` NPU ile Altın Kare mesafesini ölçer (`0 API maliyeti`);
     * yalnızca `distance > threshold` kayması varsa bulut Vision LLM eleştirmenini tetikler.
     */
    suspend fun evaluateWithRegressionMemory(
        regressionMemory: VisualRegressionMemory?,
        repoKey: String,
        probe: Probe,
        relatedFiles: List<String> = emptyList(),
        threshold: Double = VisualRegressionMemory.DEFAULT_DRIFT_THRESHOLD,
        cloudCritic: (suspend (probe: Probe, golden: VisualRegressionMemory.GoldenFrame?, distance: Double) -> Result)? = null,
    ): VisualRegressionMemory.GateOutcome {
        if (regressionMemory == null) {
            val fallback = heuristic(listOf(probe))
            val res = if (!fallback.passed && cloudCritic != null) {
                runCatching { cloudCritic(probe, null, 1.0) }.getOrElse { fallback }
            } else fallback
            return VisualRegressionMemory.GateOutcome(
                result = res,
                distance = if (res.passed) 0.0 else 1.0,
                threshold = threshold,
                triggeredCloudCritic = !fallback.passed && cloudCritic != null,
                goldenFrameId = null,
                backendUsed = "HEURISTIC",
            )
        }
        return regressionMemory.evaluateUiChange(
            repoKey = repoKey,
            probe = probe,
            relatedFiles = relatedFiles,
            threshold = threshold,
            cloudCritic = cloudCritic,
        )
    }

    /**
     * Görsel QA kusurlarını `EmbeddingGemma 2` ortak 256-dim Matryoshka uzayına görsel regresyon hafızası
     * olarak kaydeder (metin ve kod indeksiyle aynı uzay); PASS ise Altın Kare olarak da saklar.
     */
    suspend fun recordVisualMemory(
        memory: MultimodalSemanticMemory?,
        repoKey: String,
        probes: List<Probe>,
        result: Result,
        relatedFiles: List<String> = emptyList(),
        regressionMemory: VisualRegressionMemory? = null,
        approvedPrNumber: Int? = null,
    ) {
        if (repoKey.isBlank() || probes.isEmpty()) return
        val firstBytes = probes.firstNotNullOfOrNull { it.bytes } ?: return
        if (result.passed && regressionMemory != null) {
            runCatching {
                regressionMemory.saveGoldenFrame(
                    repoKey = repoKey,
                    screenTag = probes.first().name,
                    imageBytes = firstBytes,
                    relatedFiles = relatedFiles,
                    approvedPrNumber = approvedPrNumber,
                )
            }
        }
        if (memory == null) return
        val title = if (result.passed) {
            "Görsel QA Geçti: ${probes.first().name}"
        } else {
            "Görsel Regresyon (${probes.first().name})"
        }
        val summary = if (result.passed) {
            "UI ekran görüntüsü temiz geçti (${probes.joinToString { it.name }})."
        } else {
            result.issues.joinToString("; ").ifBlank { "Görsel kusur tespit edildi." }
        }
        memory.upsertVisual(
            id = "vqa-${probes.first().name.hashCode()}-${System.currentTimeMillis()}",
            repoKey = repoKey,
            modality = MultimodalSemanticMemory.Modality.VISUAL_QA,
            title = title,
            summary = summary,
            imageBytes = firstBytes,
            relatedFiles = relatedFiles,
            tags = listOf("visual-qa", result.verdict.lowercase()),
        )
    }

    /** Benzer geçmiş görsel regresyonları ortak 256-dim uzaydan 0 API maliyetiyle hatırlar. */
    suspend fun recallVisualRegressions(
        memory: MultimodalSemanticMemory?,
        repoKey: String,
        probe: Probe,
        topK: Int = 3,
    ): List<MultimodalSemanticMemory.MultimodalHit> {
        val bytes = probe.bytes ?: return emptyList()
        if (memory == null || repoKey.isBlank()) return emptyList()
        return memory.searchCrossModal(
            repoKey = repoKey,
            queryText = probe.name,
            queryImagesBytes = listOf(bytes),
            topK = topK,
        ).hits
    }
}
