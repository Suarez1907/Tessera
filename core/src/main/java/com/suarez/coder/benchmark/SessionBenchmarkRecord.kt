package com.suarez.coder.benchmark

import org.json.JSONObject
import java.util.Locale

/**
 * Oturum benchmark kaydının çalıştırma modu.
 *
 * `:app` tarafındaki `ExecutionMode` bilinçli olarak buraya taşınmaz: `:core` saf JVM'dir ve
 * Android/uygulama katmanına bağımlı olamaz. Eşleme uygulama katmanında yapılır.
 */
enum class BenchmarkExecutionMode {
    SINGLE_MODEL,
    FULL_STACK_DAG_NPU,
    COUNCIL,
    ;

    companion object {
        /** Bilinmeyen/bozuk değerler [SINGLE_MODEL] sayılır (eski istemci payload'ları sessizce çalışır). */
        fun from(raw: String?): BenchmarkExecutionMode {
            val key = raw?.trim().orEmpty().uppercase(Locale.ROOT)
            return entries.firstOrNull { it.name == key } ?: SINGLE_MODEL
        }
    }
}

/** İşin terminal sonucu. `HARD_STOP` watchdog/loop-breaker durdurması, `FAILED` beklenmeyen hata. */
enum class BenchmarkOutcome {
    PR_OPENED,
    HARD_STOP,
    FAILED,
    ;

    companion object {
        fun from(raw: String?): BenchmarkOutcome {
            val key = raw?.trim().orEmpty().uppercase(Locale.ROOT)
            return entries.firstOrNull { it.name == key } ?: FAILED
        }
    }
}

/**
 * Tek bir VPS/yerel işin yapılandırılmış performans + maliyet + optimizasyon karnesi.
 *
 * Sözleşme:
 *  - Saf JVM, Android bağımlılığı yok; `:vps-runner` bunu SSE `benchmark_summary` gövdesi olarak yayar,
 *    `:app` ise aynı tel biçimiyle diske yazar.
 *  - JSON tur dönüşü [toJson] / [fromJson] ile sağlanır (repo'nun org.json tel sözleşmesi düzeni).
 *  - Sayısal alanlar varsayılan 0, [firstGreenTestTurn] ve [prUrl] varsayılan null'dur.
 *  - Yüzdeler ([kvCacheHitPct], [costSavingsPct]) YUVARLANMADAN saklanır; yuvarlama yalnızca
 *    [BenchmarkMarkdownExporter] içinde sabit locale ile yapılır.
 *  - Hiçbir alan sır/token taşımaz; kayıt güvenle diske yazılabilir ve panoya kopyalanabilir.
 */
data class SessionBenchmarkRecord(
    val jobId: String = "",
    val timestampIso: String = "",
    val repo: String = "",
    val branch: String = "",
    val executionMode: BenchmarkExecutionMode = BenchmarkExecutionMode.SINGLE_MODEL,
    val npuEnabled: Boolean = false,
    val dagEnabled: Boolean = false,
    val architectEnabled: Boolean = false,
    val primaryModel: String = "",
    val elapsedMs: Long = 0L,
    val totalSteps: Int = 0,
    /** İlk yeşil Gradle/test turu; hiç yeşil görülmediyse null. */
    val firstGreenTestTurn: Int? = null,
    val inputTokens: Long = 0L,
    val cachedInputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val kvCacheHitPct: Double = 0.0,
    val rtkBytesSaved: Long = 0L,
    val dedupHits: Int = 0,
    val actualCostUsd: Double = 0.0,
    val uncachedBaselineUsd: Double = 0.0,
    val costSavingsPct: Double = 0.0,
    val prUrl: String? = null,
    val outcome: BenchmarkOutcome = BenchmarkOutcome.FAILED,
) {
    /** Tel biçimi: alan adları birebir alan adlarıyla aynı; null alanlar `JSONObject.NULL` olur. */
    fun toJson(): JSONObject =
        JSONObject()
            .put("jobId", jobId)
            .put("timestampIso", timestampIso)
            .put("repo", repo)
            .put("branch", branch)
            .put("executionMode", executionMode.name)
            .put("npuEnabled", npuEnabled)
            .put("dagEnabled", dagEnabled)
            .put("architectEnabled", architectEnabled)
            .put("primaryModel", primaryModel)
            .put("elapsedMs", elapsedMs.coerceAtLeast(0L))
            .put("totalSteps", totalSteps.coerceAtLeast(0))
            .put("firstGreenTestTurn", firstGreenTestTurn ?: JSONObject.NULL)
            .put("inputTokens", inputTokens.coerceAtLeast(0L))
            .put("cachedInputTokens", cachedInputTokens.coerceAtLeast(0L))
            .put("outputTokens", outputTokens.coerceAtLeast(0L))
            .put("kvCacheHitPct", finite(kvCacheHitPct))
            .put("rtkBytesSaved", rtkBytesSaved.coerceAtLeast(0L))
            .put("dedupHits", dedupHits.coerceAtLeast(0))
            .put("actualCostUsd", finite(actualCostUsd))
            .put("uncachedBaselineUsd", finite(uncachedBaselineUsd))
            .put("costSavingsPct", finite(costSavingsPct))
            .put("prUrl", prUrl ?: JSONObject.NULL)
            .put("outcome", outcome.name)

    companion object {
        /** Eksik/bozuk alanlar varsayılanlara düşer; NaN/Infinity asla kayda sızmaz. */
        fun fromJson(o: JSONObject): SessionBenchmarkRecord =
            SessionBenchmarkRecord(
                jobId = o.optString("jobId").trim(),
                timestampIso = o.optString("timestampIso").trim(),
                repo = o.optString("repo").trim(),
                branch = o.optString("branch").trim(),
                executionMode = BenchmarkExecutionMode.from(o.optString("executionMode")),
                npuEnabled = o.optBoolean("npuEnabled", false),
                dagEnabled = o.optBoolean("dagEnabled", false),
                architectEnabled = o.optBoolean("architectEnabled", false),
                primaryModel = o.optString("primaryModel").trim(),
                elapsedMs = o.optLong("elapsedMs", 0L).coerceAtLeast(0L),
                totalSteps = o.optInt("totalSteps", 0).coerceAtLeast(0),
                firstGreenTestTurn = o.optInt("firstGreenTestTurn", 0).takeIf { !o.isNull("firstGreenTestTurn") && it > 0 },
                inputTokens = o.optLong("inputTokens", 0L).coerceAtLeast(0L),
                cachedInputTokens = o.optLong("cachedInputTokens", 0L).coerceAtLeast(0L),
                outputTokens = o.optLong("outputTokens", 0L).coerceAtLeast(0L),
                kvCacheHitPct = finite(o.optDouble("kvCacheHitPct", 0.0)),
                rtkBytesSaved = o.optLong("rtkBytesSaved", 0L).coerceAtLeast(0L),
                dedupHits = o.optInt("dedupHits", 0).coerceAtLeast(0),
                actualCostUsd = finite(o.optDouble("actualCostUsd", 0.0)),
                uncachedBaselineUsd = finite(o.optDouble("uncachedBaselineUsd", 0.0)),
                costSavingsPct = finite(o.optDouble("costSavingsPct", 0.0)),
                prUrl = o.optString("prUrl").trim().takeIf { !o.isNull("prUrl") && it.isNotBlank() },
                outcome = BenchmarkOutcome.from(o.optString("outcome")),
            )

        /** Bozuk JSON null döner; çağıran taraf sessizce atlar (SSE akışı asla kırılmaz). */
        fun parse(raw: String?): SessionBenchmarkRecord? {
            val text = raw?.trim().orEmpty()
            if (!text.startsWith("{")) return null
            return runCatching { fromJson(JSONObject(text)) }.getOrNull()
        }

        /** KV-cache isabet yüzdesi: `cached / input * 100`, 0..100 aralığına kenetlenir; input<=0 → 0. */
        fun kvCacheHitPct(
            inputTokens: Long,
            cachedInputTokens: Long,
        ): Double {
            if (inputTokens <= 0L) return 0.0
            val cached = cachedInputTokens.coerceIn(0L, inputTokens)
            return cached.toDouble() / inputTokens.toDouble() * 100.0
        }

        /**
         * Önbelleksiz taban çizgisine göre maliyet tasarrufu: `(baseline - actual) / baseline * 100`.
         * `baseline <= 0` → 0.0 (sıfıra bölme yok). Tasarruf 100'ü aşamaz; negatif değer (maliyet artışı) korunur.
         */
        fun costSavingsPct(
            actualCostUsd: Double,
            uncachedBaselineUsd: Double,
        ): Double {
            val baseline = finite(uncachedBaselineUsd)
            if (baseline <= 0.0) return 0.0
            val actual = finite(actualCostUsd).coerceAtLeast(0.0)
            return ((baseline - actual) / baseline * 100.0).coerceAtMost(100.0)
        }

        /** JSON'da NaN/Infinity yoktur: sonlu olmayan her değer 0.0'a düşer. */
        internal fun finite(v: Double): Double = if (v.isNaN() || v.isInfinite()) 0.0 else v
    }
}
