package com.suarez.coder.mesh

import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.MemoryInjector
import com.suarez.coder.memory.MultimodalSemanticMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 11. PostMortemLessonExtractor (Otomatik 1-Satırlık Ders Kristalizasyonu).
 *
 * Tier-2.5 `MicroConsult` veya Tier-3 Kilitli Mimar bir derleme/test/mimari hatayı çözdüğünde:
 *  - Kök neden + çözümden tek satırlık soyut, tekrar kullanılabilir bir kural damıtır.
 *  - Mükerrer kontrolü + kapasite tavanı ile [MemoryInjector.recordLesson] üzerinden [HybridMemoryStore]'a kaydeder.
 */
object PostMortemLessonExtractor {

    fun distillOneLineRule(
        errorDigest: String,
        fixSummary: String,
        relatedFiles: List<String> = emptyList(),
    ): Pair<String, String> {
        val digest = FailureRootCauseExtractor.extractStructured(errorDigest)
        val scopeHint = relatedFiles.firstOrNull()?.substringAfterLast('/')
            ?: digest.location.substringBefore(':').substringAfterLast('/').takeIf { it != "-" }
            ?: "Genel"
        val cleanFix = fixSummary
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("{") && !it.startsWith("```") }
            .orEmpty()
            .replace(Regex("\\s+"), " ")
            .take(140)
        val title = "${digest.errorType} ($scopeHint)".take(80)
        val rule = buildString {
            append(scopeHint).append(": ")
            if (digest.location != "-") append(digest.location).append(" -> ")
            append(if (cleanFix.isNotBlank()) cleanFix else "Kilitli Mimar/MicroConsult imzasına uy")
        }.take(220)
        return title to rule
    }

    suspend fun recordIfResolved(
        store: HybridMemoryStore?,
        repoKey: String,
        tierTag: String,
        errorDigest: String,
        fixSummary: String,
        relatedFiles: List<String> = emptyList(),
        multimodal: MultimodalSemanticMemory? = null,
    ): Boolean {
        if (store == null || repoKey.isBlank() || (errorDigest.isBlank() && fixSummary.isBlank())) return false
        val (title, rule) = distillOneLineRule(errorDigest, "[$tierTag] $fixSummary", relatedFiles)
        return withContext(Dispatchers.IO) {
            val saved = MemoryInjector.recordLesson(
                store = store,
                repoKey = repoKey,
                title = title,
                summary = rule,
                relatedFiles = relatedFiles,
            )
            if (saved && multimodal != null) {
                runCatching {
                    multimodal.upsertText(
                        id = "lesson-${title.hashCode()}-${System.currentTimeMillis()}",
                        repoKey = repoKey,
                        modality = MultimodalSemanticMemory.Modality.LESSON,
                        title = title,
                        summary = rule,
                        relatedFiles = relatedFiles,
                        tags = listOf("post-mortem", tierTag.lowercase()),
                    )
                }
            }
            saved
        }
    }
}
