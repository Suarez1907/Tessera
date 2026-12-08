package com.suarez.coder.ui

import com.suarez.coder.benchmark.BenchmarkComparator
import com.suarez.coder.benchmark.BenchmarkMarkdownExporter
import com.suarez.coder.benchmark.SessionBenchmarkRecord

/**
 * "Markdown Kopyala" için saf, deterministik pano metni seçimi.
 *
 * - 2 koşu seçili → A/B karşılaştırma tablosu (seçim sırası: A = ilk seçilen).
 * - 1 koşu seçili → tek koşu özeti.
 * - Seçim yok → tüm defter tablosu (`docs/BENCHMARKS.md` için hazır yapıştır).
 *
 * Compose/Android bağımlılığı yoktur; JVM birim testinde doğrudan çağrılır.
 */
object BenchmarkClipboard {
    fun markdownFor(
        runs: List<SessionBenchmarkRecord>,
        selectedJobIds: List<String>,
    ): String {
        val selected = selectedJobIds.mapNotNull { id -> runs.firstOrNull { it.jobId == id } }
        return when (selected.size) {
            0 -> {
                BenchmarkMarkdownExporter.renderLedger(runs)
            }

            1 -> {
                BenchmarkMarkdownExporter.renderSingle(selected[0])
            }

            else -> {
                BenchmarkMarkdownExporter.renderComparison(
                    BenchmarkComparator.compare(selected[0], selected[1]),
                )
            }
        }
    }

    /** Seçim listesi en fazla 2 eleman tutar; yenisi eklenirken en eski seçim düşer. */
    fun toggleSelection(
        current: List<String>,
        jobId: String,
    ): List<String> =
        when {
            jobId.isBlank() -> current
            jobId in current -> current - jobId
            current.size < 2 -> current + jobId
            else -> listOf(current[1], jobId)
        }
}
