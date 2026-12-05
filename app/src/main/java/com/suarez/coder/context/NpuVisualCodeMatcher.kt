package com.suarez.coder.context

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale

/**
 * Ekran görüntüsü → Compose UI dosyası eşleştiricisi.
 *
 * EmbeddingGemma 2'nin ortak 768-dim görüntü+kod uzayında, ekli bir UI hata ekran görüntüsünü
 * indekslenmiş repo parçalarıyla karşılaştırır. Vision tower inmemiş veya hazır değilse
 * boş liste döner; sohbet ve Turn-0 akışı hata üretmeden metin-only devam eder.
 *
 * Gömme çağrısı [Dispatchers.Default] üzerinde ve [EMBED_TIMEOUT_MS] ile sınırlıdır.
 * UI iş parçacığı bloklanmaz. ONNX oturumu kendi tek-iş-parçacıklı çıkarım dağıtıcısında
 * kalır (oturum güvenliği); bu sınıf yalnızca orkestrasyonu Default'ta bekler.
 */
class NpuVisualCodeMatcher(
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val retriever: HybridCodeRetriever? = null,
    private val retrieverProvider: (() -> HybridCodeRetriever?)? = null,
    private val imageEmbedder: (suspend (ByteArray) -> FloatArray?)? = null,
    private val textEmbedder: (suspend (String) -> FloatArray?)? = null,
    private val visionReady: (() -> Boolean)? = null,
    private val embedTimeoutMs: Long = EMBED_TIMEOUT_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {

    data class UiMatch(
        val path: String,
        val cosineScore: Double,
        val matchedLineRanges: List<HybridCodeRetriever.LineRange>,
    )

    data class MatchResult(
        val matches: List<UiMatch>,
        /** Vision tower hazırdı ve gömme denendi. Hazır değilse false; boş liste ile birlikte döner. */
        val visionReady: Boolean,
    ) {
        fun noticeLine(): String = formatNotice(matches)

        companion object {
            val EMPTY = MatchResult(matches = emptyList(), visionReady = false)
        }
    }

    /**
     * Ekli ekran görüntülerini indekslenmiş kod parçalarına göre sıralar.
     * Metin de varsa sorgu vektörü `0.65 * görüntü + 0.35 * metin` karışımıdır.
     * UI dosyaları (*Screen.kt, *Ui.kt, *Tabs.kt, *Sheet.kt, *Dialog.kt) sıralamada yükseltilir.
     * En fazla [TOP_MATCHES] dosya, ham kosinüs skoru ve eşleşen satır aralıklarıyla döner.
     */
    suspend fun match(
        repoKey: String,
        images: List<ByteArray>,
        userText: String = "",
    ): MatchResult {
        val usable = images.filter { it.isNotEmpty() }.take(MAX_IMAGES)
        if (usable.isEmpty()) return MatchResult.EMPTY
        val ready = isVisionReady()
        if (!ready) return MatchResult.EMPTY
        val index = resolveRetriever() ?: return MatchResult(emptyList(), visionReady = true)
        return try {
            withContext(dispatcher) {
                withTimeout(embedTimeoutMs.coerceAtLeast(1L)) {
                    rank(repoKey, usable, userText, index)
                }
            }
        } catch (te: TimeoutCancellationException) {
            MatchResult(emptyList(), visionReady = true)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            MatchResult(emptyList(), visionReady = true)
        }
    }

    private suspend fun rank(
        repoKey: String,
        images: List<ByteArray>,
        userText: String,
        index: HybridCodeRetriever,
    ): MatchResult {
        val textVec = if (shouldBlendText(userText)) embedText(userText) else null
        val best = LinkedHashMap<String, UiMatch>()
        var embedded = false
        for (bytes in images) {
            val imageVec = embedImage(bytes) ?: continue
            if (imageVec.isEmpty()) continue
            embedded = true
            val query = if (textVec != null && textVec.isNotEmpty() && textVec.size == imageVec.size) {
                blend(imageVec, textVec)
            } else {
                imageVec
            }
            val hits = index.searchByVector(
                repoKey = repoKey,
                queryVec = query,
                topK = SCAN_LIMIT,
            )
            for ((hit, cos) in hits) {
                if (cos <= 0.0 || cos.isNaN()) continue
                val prev = best[hit.path]
                if (prev == null || cos > prev.cosineScore) {
                    best[hit.path] = UiMatch(
                        path = hit.path,
                        cosineScore = cos,
                        matchedLineRanges = hit.matchedLineRanges,
                    )
                }
            }
        }
        if (!embedded || best.isEmpty()) return MatchResult(emptyList(), visionReady = true)
        val ranked = best.values
            .sortedWith(
                compareByDescending<UiMatch> { rankingScore(it) }
                    .thenByDescending { it.cosineScore }
                    .thenBy { it.path },
            )
            .take(TOP_MATCHES)
        return MatchResult(matches = ranked, visionReady = true)
    }

    private fun rankingScore(match: UiMatch): Double =
        match.cosineScore + if (isBoostedUiPath(match.path)) UI_FILE_SCORE_BOOST else 0.0

    private fun isVisionReady(): Boolean {
        visionReady?.let { return it() }
        val mgr = embeddingManager ?: return imageEmbedder != null
        return mgr.isVisionTowerReady()
    }

    private fun resolveRetriever(): HybridCodeRetriever? = retrieverProvider?.invoke() ?: retriever

    private suspend fun embedImage(bytes: ByteArray): FloatArray? = try {
        // Gömme, match() içindeki Default bağlamında başlar. Üretimdeki ONNX oturumu
        // kendi çıkarım dağıtıcısına geçebilir; zaman aşımı o beklemeyi de kapsar.
        val custom = imageEmbedder
        if (custom != null) custom(bytes) else embeddingManager?.embedImage(bytes, dispatcher)?.vector
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    private suspend fun embedText(text: String): FloatArray? = try {
        val custom = textEmbedder
        if (custom != null) custom(text) else embeddingManager?.embedQuery(text)?.vector
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val TOP_MATCHES = 3
        const val SCAN_LIMIT = 256
        const val MAX_IMAGES = 3
        const val VISUAL_WEIGHT = 0.65
        const val TEXT_WEIGHT = 0.35
        const val UI_FILE_SCORE_BOOST = 0.08
        const val EMBED_TIMEOUT_MS = 5_000L
        const val SCREENSHOT_PLACEHOLDER = "(Ekran görüntüsüne bak.)"

        /** Sıralama yükseltmesi uygulanan Compose/UI dosya son ekleri. */
        val UI_FILE_SUFFIXES = listOf(
            "screen.kt",
            "ui.kt",
            "tabs.kt",
            "sheet.kt",
            "dialog.kt",
        )

        fun isBoostedUiPath(path: String): Boolean {
            val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
            return UI_FILE_SUFFIXES.any { name.endsWith(it) }
        }

        fun shouldBlendText(userText: String): Boolean {
            val trimmed = userText.trim()
            return trimmed.isNotEmpty() && trimmed != SCREENSHOT_PLACEHOLDER
        }

        fun blend(image: FloatArray, text: FloatArray): FloatArray {
            val n = image.size
            val out = FloatArray(n)
            val m = minOf(n, text.size)
            var i = 0
            while (i < m) {
                out[i] = (VISUAL_WEIGHT * image[i] + TEXT_WEIGHT * text[i]).toFloat()
                i++
            }
            while (i < n) {
                out[i] = (VISUAL_WEIGHT * image[i]).toFloat()
                i++
            }
            return out
        }

        fun formatNotice(matches: List<UiMatch>): String {
            if (matches.isEmpty()) return ""
            val parts = matches.joinToString(", ") { m ->
                val name = m.path.substringAfterLast('/')
                String.format(Locale.US, "%s (%.2f)", name, m.cosineScore)
            }
            return "NPU Görsel Eşleşme: $parts"
        }

        /** Turn-0 kullanıcı bağlamına eklenir. Sistem önekine yazılmaz. */
        fun formatContextSection(matches: List<UiMatch>): String {
            if (matches.isEmpty()) return ""
            return buildString {
                appendLine(formatNotice(matches))
                appendLine("Ekran görüntüsü EmbeddingGemma 2 ortak 768-dim uzayında şu dosyalara bağlandı (ipucu):")
                matches.forEach { m ->
                    val ranges = m.matchedLineRanges.joinToString(", ") { "${it.startLine}-${it.endLine}" }
                    append("- `").append(m.path).append("` cos=")
                    append(String.format(Locale.US, "%.3f", m.cosineScore))
                    if (ranges.isNotBlank()) append(" · satır ").append(ranges)
                    append('\n')
                }
            }.trimEnd()
        }
    }
}
