package com.suarez.coder.context

import com.suarez.coder.wheel.SemanticWheelBus
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/**
 * NPU-Guided Hybrid Bridge: telefondaki gerçek NPU semantik aramasını
 * (EmbeddingGemma 2 + [HybridCodeRetriever] + [SemanticWheelBus]) :vps-runner yürütmesine
 * bağlayan kompakt `NpuSemanticHints` paketini üretir.
 *
 * - `topFiles`: en yüksek skorlu en fazla 10 dosya (path, score, matchedLineRanges).
 * - `semanticCapsule`: en fazla [MAX_CAPSULE_CHARS] karakterlik NPU-seçimli mimari özet /
 *   geçmiş ders ipucu (SimilarTasks).
 * - `npuBackend`: kullanılan model/backend adı ve ölçüm süresi (ms).
 *
 * NPU/indeks hazır değilse asla çökmez; güvenli şekilde `null` döner (VPS eski istemci
 * sözleşmesiyle ipuçsuz devam eder).
 */
class NpuSemanticBriefBuilder(
    private val retriever: HybridCodeRetriever?,
    private val wheelBus: SemanticWheelBus? = null,
    private val similarTasksHint: (suspend () -> String?)? = null,
    private val impactTelemetry: com.suarez.coder.wheel.NpuImpactTelemetry? = null,
    private val knowledgeGraph: RepoKnowledgeGraph? = null,
) {

    data class NpuFileHint(
        val path: String,
        val score: Double,
        val matchedLineRanges: List<HybridCodeRetriever.LineRange> = emptyList(),
    )

    data class NpuSemanticHints(
        val topFiles: List<NpuFileHint>,
        val semanticCapsule: String,
        val npuBackend: String,
        val latencyMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put(
                "topFiles",
                JSONArray().apply {
                    topFiles.take(MAX_TOP_FILES).forEach { f ->
                        put(
                            JSONObject()
                                .put("path", f.path)
                                .put("score", f.score)
                                .put(
                                    "matchedLineRanges",
                                    JSONArray().apply {
                                        f.matchedLineRanges.forEach { r ->
                                            put(JSONObject().put("start", r.startLine).put("end", r.endLine))
                                        }
                                    },
                                ),
                        )
                    }
                },
            )
            .put("semanticCapsule", semanticCapsule.take(MAX_CAPSULE_CHARS))
            .put("npuBackend", npuBackend)
            .put("latencyMs", latencyMs.coerceAtLeast(0L))

        companion object {
            /** Tel sözleşmesinden (VPS `npu_semantic_hints` alanı) geri okur; bozuk JSON'da null. */
            fun fromJson(o: JSONObject?): NpuSemanticHints? {
                if (o == null) return null
                return runCatching {
                    val arr = o.optJSONArray("topFiles") ?: JSONArray()
                    val files = (0 until arr.length()).mapNotNull { i ->
                        val f = arr.optJSONObject(i) ?: return@mapNotNull null
                        val path = f.optString("path").trim()
                        if (path.isBlank()) return@mapNotNull null
                        val ranges = f.optJSONArray("matchedLineRanges") ?: JSONArray()
                        NpuFileHint(
                            path = path,
                            score = f.optDouble("score", 0.0),
                            matchedLineRanges = (0 until ranges.length()).mapNotNull { j ->
                                val r = ranges.optJSONObject(j) ?: return@mapNotNull null
                                HybridCodeRetriever.LineRange(r.optInt("start", 1), r.optInt("end", 1))
                            },
                        )
                    }.take(MAX_TOP_FILES)
                    NpuSemanticHints(
                        topFiles = files,
                        semanticCapsule = o.optString("semanticCapsule").take(MAX_CAPSULE_CHARS),
                        npuBackend = o.optString("npuBackend"),
                        latencyMs = o.optLong("latencyMs", 0L).coerceAtLeast(0L),
                    )
                }.getOrNull()
            }
        }
    }

    /**
     * Verilen kullanıcı isteği için kompakt NPU semantik ipucu paketi üretir.
     * [visualMatches] ekran görüntüsünden gelen UI dosyalarını `topFiles` önüne ekler.
     * İndeks boşsa, sorgu boşsa ve görsel eşleşme yoksa `null` döner.
     */
    suspend fun build(
        repoKey: String,
        request: String,
        visualMatches: List<NpuVisualCodeMatcher.UiMatch> = emptyList(),
    ): NpuSemanticHints? {
        val visualHints = visualFileHints(visualMatches)
        if (request.isBlank()) {
            if (visualHints.isEmpty()) return null
            return visualOnly(visualHints)
        }
        val r = retriever ?: return visualOnly(visualHints).takeIf { visualHints.isNotEmpty() }
        val t0 = System.nanoTime()
        val tel = impactTelemetry ?: r.impactTelemetry
        val result = try {
            r.retrieveTopCodeMap(
                repoKey = repoKey,
                query = request,
                topK = MAX_TOP_FILES,
                attributeToTurnZero = tel != null,
                impactTelemetry = tel,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return visualOnly(visualHints).takeIf { visualHints.isNotEmpty() }
        }
        if (result.hits.isEmpty() && visualHints.isEmpty()) return null
        val semantic = result.hits.take(MAX_TOP_FILES).map { hit ->
            NpuFileHint(
                path = hit.path,
                score = hit.rrfScore,
                matchedLineRanges = hit.matchedLineRanges.take(HybridCodeRetriever.MAX_MATCHED_LINE_RANGES),
            )
        }
        val topFiles = mergeVisual(visualHints, semantic)
        if (topFiles.isEmpty()) return null
        val capsule = buildCapsule(request, result, visualMatches)
        val latencyMs = max(1L, (System.nanoTime() - t0) / 1_000_000L)
        tel?.recordTurn0PreFetch(
            fileCount = topFiles.size,
            lineRangeCount = topFiles.sumOf { it.matchedLineRanges.size },
            paths = topFiles.map { it.path },
            latencyMs = latencyMs,
            recordLatencySample = false,
        )
        val textBackend = result.backendUsed.ifBlank { "BM25" }
        val backend = when {
            visualHints.isEmpty() -> textBackend
            result.hits.isEmpty() -> "EmbeddingGemma 2 vision"
            else -> "$textBackend + vision"
        }
        return NpuSemanticHints(
            topFiles = topFiles,
            semanticCapsule = capsule.take(MAX_CAPSULE_CHARS),
            npuBackend = backend,
            latencyMs = latencyMs,
        )
    }

    private fun visualOnly(visualHints: List<NpuFileHint>): NpuSemanticHints? {
        if (visualHints.isEmpty()) return null
        val notice = NpuVisualCodeMatcher.formatNotice(visualHints.map {
            NpuVisualCodeMatcher.UiMatch(it.path, it.score, it.matchedLineRanges)
        })
        val hints = visualHints.take(MAX_TOP_FILES)
        impactTelemetry?.recordTurn0PreFetch(
            fileCount = hints.size,
            lineRangeCount = hints.sumOf { it.matchedLineRanges.size },
            paths = hints.map { it.path },
            latencyMs = 1L,
            recordLatencySample = true,
        )
        return NpuSemanticHints(
            topFiles = hints,
            semanticCapsule = notice.take(MAX_CAPSULE_CHARS),
            npuBackend = "EmbeddingGemma 2 vision",
            latencyMs = 1L,
        )
    }

    private fun visualFileHints(matches: List<NpuVisualCodeMatcher.UiMatch>): List<NpuFileHint> =
        matches.take(NpuVisualCodeMatcher.TOP_MATCHES).map { m ->
            NpuFileHint(
                path = m.path,
                score = m.cosineScore,
                matchedLineRanges = m.matchedLineRanges.take(HybridCodeRetriever.MAX_MATCHED_LINE_RANGES),
            )
        }

    /**
     * Görsel kosinüs ve metin RRF skorları aynı ölçekte değildir. Görsel eşleşmeler listenin
     * başında tutulur; aynı yol metin sonucunda da varsa görsel satır aralığı kazanır.
     * Kalan metin dosyaları kendi azalan skor sırasını korur.
     */
    private fun mergeVisual(visual: List<NpuFileHint>, semantic: List<NpuFileHint>): List<NpuFileHint> {
        if (visual.isEmpty()) return semantic.take(MAX_TOP_FILES)
        val visualPaths = visual.map { it.path }.toSet()
        val rest = semantic.filter { it.path !in visualPaths }
        return (visual + rest).take(MAX_TOP_FILES)
    }

    private suspend fun buildCapsule(
        request: String,
        result: HybridCodeRetriever.RetrievalResult,
        visualMatches: List<NpuVisualCodeMatcher.UiMatch> = emptyList(),
    ): String {
        val sb = StringBuilder()
        val visualNotice = NpuVisualCodeMatcher.formatNotice(visualMatches)
        if (visualNotice.isNotBlank()) {
            sb.append(visualNotice).append('\n')
        }
        sb.append("NPU-seçimli mimari özet (EmbeddingGemma 2 · ").append(result.backendUsed).append("):\n")
        for (hit in result.hits.take(MAX_TOP_FILES)) {
            if (hit.summary.isBlank()) continue
            sb.append("- ").append(hit.path).append(": ").append(hit.summary.take(160)).append('\n')
        }
        val hubRecall = try {
            wheelBus?.recallFromHub(query = request, topK = 3)?.renderedContext.orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ""
        }
        if (hubRecall.isNotBlank()) {
            sb.append('\n').append(hubRecall.trim()).append('\n')
        }
        val graphContext = runCatching {
            val graph = knowledgeGraph ?: return@runCatching ""
            if (!graph.hasIndex()) return@runCatching ""
            val hits = graph.queryNeighborhood(
                query = request,
                seedPaths = result.hits.map { it.path },
                topK = 6,
                hops = 1,
            )
            graph.renderCompactNeighborhood(hits, maxChars = 700)
        }.getOrDefault("")
        if (graphContext.isNotBlank()) {
            sb.append('\n').append(graphContext.trim()).append('\n')
        }
        val similar = try {
            similarTasksHint?.invoke().orEmpty()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ""
        }
        if (similar.isNotBlank()) {
            sb.append('\n').append(similar.trim()).append('\n')
        }
        return sb.toString().trim().take(MAX_CAPSULE_CHARS)
    }

    companion object {
        const val MAX_TOP_FILES = 10
        const val MAX_CAPSULE_CHARS = 2_500
    }
}
