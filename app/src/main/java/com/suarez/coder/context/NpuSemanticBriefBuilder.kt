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
     * İndeks boşsa, sorgu boşsa veya herhangi bir bileşen hata verirse `null` döner.
     */
    suspend fun build(repoKey: String, request: String): NpuSemanticHints? {
        val r = retriever ?: return null
        if (request.isBlank()) return null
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
            return null
        }
        if (result.hits.isEmpty()) return null
        val topFiles = result.hits.take(MAX_TOP_FILES).map { hit ->
            NpuFileHint(
                path = hit.path,
                score = hit.rrfScore,
                matchedLineRanges = hit.matchedLineRanges.take(HybridCodeRetriever.MAX_MATCHED_LINE_RANGES),
            )
        }
        val capsule = buildCapsule(request, result)
        val latencyMs = max(1L, (System.nanoTime() - t0) / 1_000_000L)
        tel?.recordTurn0PreFetch(
            fileCount = topFiles.size,
            lineRangeCount = topFiles.sumOf { it.matchedLineRanges.size },
            paths = topFiles.map { it.path },
            latencyMs = latencyMs,
            recordLatencySample = false,
        )
        return NpuSemanticHints(
            topFiles = topFiles,
            semanticCapsule = capsule.take(MAX_CAPSULE_CHARS),
            npuBackend = result.backendUsed.ifBlank { "BM25" },
            latencyMs = latencyMs,
        )
    }

    private suspend fun buildCapsule(request: String, result: HybridCodeRetriever.RetrievalResult): String {
        val sb = StringBuilder()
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
