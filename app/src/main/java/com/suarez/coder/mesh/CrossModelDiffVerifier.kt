package com.suarez.coder.mesh

import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ModelRef

/**
 * 9. CrossModelDiffVerifier (Çapraz-Model Kör Diff & Yetim Kod Denetimi).
 *
 * >= 4 dosya veya çekirdek dosyalara (`Agent.kt`, `ToolRegistry.kt`, `Settings.kt`,
 * `ProofCarryingPatchGate.kt`, `ExecutionBackend.kt`) dokunan yamaları yazan modelden
 * **farklı bir model ailesine** (tercihen `:free` / düşük maliyetli havuzdan) yalnızca diff +
 * [HandoffPacket] göndererek:
 *  (a) yetim/bağlanmamış sınıf veya ölü ayar
 *  (b) tip/import/API hatası
 *  (c) kırmızı çizgi ihlali (`allowAutoMerge=true`, `ProofCarryingPatchGate` atlama, kilitli mimar ezme)
 * denetimi yaptırır; `BLOCKER` bulgusunda 1 düzeltme turu verilir.
 */
object CrossModelDiffVerifier {

    const val MAX_DIFF_CHARS = 32_000
    const val TRUNCATION_NOTE =
        "[NOT: Diff uzunluk sınırından kırpıldı; kırpma kaynaklı 'diff incomplete' veya 'tanımsız fonksiyon' BLOCKER'ı verme.]"
    const val STDLIB_AUTO_IMPORT_RULE =
        "Kotlin stdlib'de otomatik import edilen tipleri (LinkedHashMap, ArrayList, compareBy, compareByDescending vb.) eksik import olarak işaretleme."

    data class BlindVerdict(
        val blocked: Boolean,
        val reviewerModel: String,
        val findings: List<String>,
        val fixPrompt: String,
    )

    fun shouldTrigger(touchedPaths: List<String>): Boolean {
        if (touchedPaths.size >= 4) return true
        return touchedPaths.any { it.substringAfterLast('/') in ConfidenceGatedRouter.CORE_FILES }
    }

    fun modelFamily(modelKey: String): String {
        val m = modelKey.lowercase()
        return when {
            "claude" in m || "anthropic" in m -> "anthropic"
            "gemini" in m || "google/" in m -> "gemini"
            "deepseek" in m -> "deepseek"
            "qwen" in m -> "qwen"
            "gpt" in m || "openai" in m -> "openai"
            "llama" in m || "meta" in m -> "llama"
            else -> m.substringBefore('/').substringBefore('-')
        }
    }

    /** Yazan modelden farklı ailedeki en düşük maliyetli (tercihen `:free`) inceleyici modeli seçer. `lockedVerifier` kilitliyse asla ezilmez. */
    fun pickReviewerRef(
        writer: ModelRef,
        candidates: List<ModelRef>,
        lockedVerifier: com.suarez.coder.data.RoleEndpointBinding? = null,
    ): ModelRef? {
        if (lockedVerifier != null && lockedVerifier.locked) {
            lockedVerifier.toModelRef()?.let { return it }
        }
        val writerFamily = modelFamily(writer.key)
        val crossFamily = candidates.filter { modelFamily(it.key) != writerFamily }
        if (crossFamily.isEmpty()) return null
        return crossFamily.firstOrNull { it.model.contains(":free", ignoreCase = true) }
            ?: crossFamily.firstOrNull {
                it.provider == Provider.DEEPSEEK ||
                    it.provider == Provider.QWEN ||
                    it.provider == Provider.NVIDIA_NIM ||
                    it.provider == Provider.AMD_TOKENLAB
            }
            ?: crossFamily.first()
    }

    fun buildBlindAuditPrompt(packet: HandoffPacket, unifiedDiff: String): String = buildString {
        appendLine("KÖR DIFF DENETİMİ — Yalnızca verilen HandoffPacket ve diff'i incele.")
        appendLine("Kontrol et: (a) yetim sınıf/ölü ayar (b) tip/import/API hatası (c) kırmızı çizgi ihlali (allowAutoMerge=true, ProofCarryingPatchGate atlama, kilitli architectModel değişimi).")
        appendLine(STDLIB_AUTO_IMPORT_RULE)
        appendLine("Yanıt formatı: Sorun yoksa tek satır 'PASS'. Engelleyici hata varsa ilk satır 'BLOCKER' ve en fazla 5 kısa madde.")
        appendLine()
        appendLine(packet.toCompactPrompt(maxChars = 1_400))
        appendLine()
        appendLine("--- DIFF ---")
        if (unifiedDiff.length > MAX_DIFF_CHARS) {
            appendLine(unifiedDiff.take(MAX_DIFF_CHARS))
            appendLine(TRUNCATION_NOTE)
        } else {
            appendLine(unifiedDiff)
        }
    }.trim()

    fun parseVerdict(reviewerModel: String, rawReply: String): BlindVerdict {
        val clean = rawReply.trim()
        val firstLine = clean.lineSequence().firstOrNull()?.trim().orEmpty().uppercase()
        val blocked = firstLine.startsWith("BLOCKER") || clean.contains("\nBLOCKER", ignoreCase = false)
        val lines = clean.lines().drop(1).map { it.trim() }.filter { it.isNotBlank() }.take(5)
        val findings = if (lines.isNotEmpty()) lines else listOf(clean.take(240))
        return BlindVerdict(
            blocked = blocked,
            reviewerModel = reviewerModel,
            findings = findings,
            fixPrompt = if (blocked) {
                "Çapraz-Model Kör Denetim ($reviewerModel) BLOCKER buldu. Yalnızca şu maddeleri düzelt:\n" +
                    findings.joinToString("\n")
            } else "",
        )
    }
}
