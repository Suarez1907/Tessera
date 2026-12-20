package com.suarez.coder.vps

import java.io.File

/**
 * P16F: [AutoContextPrefetcher]'ı işçi başlangıç bağlamına bağlayan küçük entegrasyon köprüsü.
 *
 * - Herhangi bir I/O hatasında işi DÜŞÜRMEZ; sessizce boş blok döner.
 * - Çıktı kesin olarak [MAX_CONTEXT_CHARS] (6.000) karakterle sınırlıdır.
 * - Kompakt bir telemetri özeti dizesi üretir (SSE/status için).
 */
object AutoContextPrefetchWiring {
    const val MAX_CONTEXT_CHARS = 6_000

    data class WiringResult(
        val block: String,
        val matchedFiles: Int,
        val telemetry: String,
        val files: List<PrefetchedFile> = emptyList(),
    )

    /**
     * [worktreeRoot] altında [prompt]'ta anılan dosya/sembolleri ön-getirir.
     * Eşleşme yoksa veya hata olursa boş blok + sıfır eşleşme döner; asla fırlatmaz.
     */
    fun prefetchForWorker(
        worktreeRoot: File,
        prompt: String,
    ): WiringResult {
        val result =
            runCatching {
                AutoContextPrefetcher.prefetch(
                    repoRoot = worktreeRoot,
                    prompt = prompt,
                    config = PrefetchConfig(maxTotalChars = MAX_CONTEXT_CHARS),
                )
            }.getOrNull()
        if (result == null) {
            return WiringResult(block = "", matchedFiles = 0, telemetry = "auto_prefetch=error")
        }
        if (result.files.isEmpty()) {
            return WiringResult(block = "", matchedFiles = 0, telemetry = "auto_prefetch=none")
        }
        val bounded = result.renderedBlock.take(MAX_CONTEXT_CHARS)
        val telemetry = "auto_prefetch=ok files=${result.files.size} chars=${bounded.length}"
        return WiringResult(block = bounded, matchedFiles = result.files.size, telemetry = telemetry, files = result.files)
    }
}
