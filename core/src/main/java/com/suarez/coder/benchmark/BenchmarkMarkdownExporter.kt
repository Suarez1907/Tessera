package com.suarez.coder.benchmark

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * `docs/BENCHMARKS.md` için hazır-yapıştır GitHub Flavored Markdown ve deterministik JSON üretici.
 *
 * Determinizm sözleşmesi:
 *  - Duvar saati, rastgelelik, map iterasyon sırası veya platform satır sonu KULLANILMAZ (her satır `\n`).
 *  - Sayılar [Locale.ROOT] ile biçimlenir; yuvarlama yalnızca burada (2 ondalık, HALF_UP) yapılır.
 *  - Kayıt listeleri [sortRecords] ile sıralanır: `timestampIso` azalan, eşitlikte `jobId` artan.
 *  - JSON alan sırası sabittir (alfabetik) ve sayılar kayıpsız yazılır.
 *  - Çıktı tek bir son `\n` ile biter; sondaki boşluk yoktur.
 *
 * Saf JVM; Android veya harici JSON kütüphanesi bağımlılığı yoktur.
 */
object BenchmarkMarkdownExporter {
    /** Karşılaştırma tablosunda hesaplanamaz delta (A=0, B!=0) için sabit belirteç. */
    const val NOT_AVAILABLE = "N/A"

    private const val NL = "\n"

    // ------------------------------------------------------------------ Markdown

    /** Tek koşu özeti: başlık + sabit sıralı metrik tablosu. */
    fun renderSingle(record: SessionBenchmarkRecord): String {
        val sb = StringBuilder()
        line(sb, "# Session Benchmark — ${cell(record.jobId)}")
        line(sb, "")
        line(sb, "| Metric | Value |")
        line(sb, "| --- | --- |")
        row(sb, "Job", record.jobId)
        row(sb, "Timestamp (ISO)", record.timestampIso)
        row(sb, "Repo", record.repo)
        row(sb, "Branch", record.branch)
        row(sb, "Execution mode", record.executionMode.name)
        row(sb, "NPU", onOff(record.npuEnabled))
        row(sb, "DAG", onOff(record.dagEnabled))
        row(sb, "Architect", onOff(record.architectEnabled))
        row(sb, "Primary model", record.primaryModel)
        row(sb, "Elapsed (ms)", record.elapsedMs.coerceAtLeast(0L).toString())
        row(sb, "Total steps", record.totalSteps.coerceAtLeast(0).toString())
        row(sb, "First green test turn", record.firstGreenTestTurn?.toString() ?: NOT_AVAILABLE)
        row(sb, "Input tokens", record.inputTokens.coerceAtLeast(0L).toString())
        row(sb, "Cached input tokens", record.cachedInputTokens.coerceAtLeast(0L).toString())
        row(sb, "Output tokens", record.outputTokens.coerceAtLeast(0L).toString())
        row(sb, "KV cache hit (%)", pct(record.kvCacheHitPct))
        row(sb, "RTK bytes saved", record.rtkBytesSaved.coerceAtLeast(0L).toString())
        row(sb, "Dedup hits", record.dedupHits.coerceAtLeast(0).toString())
        row(sb, "Actual cost (USD)", usd(record.actualCostUsd))
        row(sb, "Uncached baseline (USD)", usd(record.uncachedBaselineUsd))
        row(sb, "Cost savings (%)", pct(record.costSavingsPct))
        row(sb, "PR", record.prUrl.orEmpty())
        row(sb, "Outcome", record.outcome.name)
        return finish(sb)
    }

    /** A vs B: koşu kimlik tablosu + 5 metriklik yan yana delta tablosu. */
    fun renderComparison(comparison: BenchmarkComparison): String {
        val a = comparison.a
        val b = comparison.b
        val sb = StringBuilder()
        line(sb, "# Session Benchmark — A vs B")
        line(sb, "")
        line(sb, "| Run | Job | Timestamp (ISO) | Mode | Model | Outcome |")
        line(sb, "| --- | --- | --- | --- | --- | --- |")
        identityRow(sb, "A", a)
        identityRow(sb, "B", b)
        line(sb, "")
        line(sb, "| Metric | A | B | Δ % |")
        line(sb, "| --- | --- | --- | --- |")
        deltaRow(sb, "Elapsed (ms)", a.elapsedMs.toString(), b.elapsedMs.toString(), comparison.elapsedDeltaPct)
        deltaRow(sb, "Steps", a.totalSteps.toString(), b.totalSteps.toString(), comparison.stepsDeltaPct)
        deltaRow(sb, "Input tokens", a.inputTokens.toString(), b.inputTokens.toString(), comparison.inputTokensDeltaPct)
        deltaRow(sb, "Output tokens", a.outputTokens.toString(), b.outputTokens.toString(), comparison.outputTokensDeltaPct)
        deltaRow(sb, "Cost (USD)", usd(a.actualCostUsd), usd(b.actualCostUsd), comparison.costDeltaPct)
        line(sb, "")
        line(sb, "Δ % = (B - A) / |A| × 100 · negative = improvement · $NOT_AVAILABLE = zero baseline")
        return finish(sb)
    }

    /** Kolaylık aşırı yüklemesi: karşılaştırmayı hesaplar ve aynı tabloyu üretir. */
    fun renderComparison(
        a: SessionBenchmarkRecord,
        b: SessionBenchmarkRecord,
    ): String = renderComparison(BenchmarkComparator.compare(a, b))

    /** `docs/BENCHMARKS.md` defteri: sıralı koşu tablosu (en yeni önce). */
    fun renderLedger(records: List<SessionBenchmarkRecord>): String {
        val sb = StringBuilder()
        line(sb, "# Session Benchmarks")
        line(sb, "")
        line(sb, "| Job | Timestamp (ISO) | Repo | Branch | Mode | Model | Elapsed (ms) | Steps | Tests green | KV % | Cost (USD) | Savings % | Outcome |")
        line(sb, "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
        val ordered = sortRecords(records)
        if (ordered.isEmpty()) {
            line(sb, "")
            line(sb, "_No benchmark runs recorded._")
            return finish(sb)
        }
        for (r in ordered) {
            val cells =
                listOf(
                    cell(r.jobId),
                    cell(r.timestampIso),
                    cell(r.repo),
                    cell(r.branch),
                    r.executionMode.name,
                    cell(r.primaryModel.ifBlank { "unknown" }),
                    r.elapsedMs.coerceAtLeast(0L).toString(),
                    r.totalSteps.coerceAtLeast(0).toString(),
                    // A PR being opened is not evidence the change works; the turn tests first went green is.
                    r.firstGreenTestTurn?.let { "yes (turn $it)" } ?: "no",
                    pct(r.kvCacheHitPct),
                    usd(r.actualCostUsd),
                    pct(r.costSavingsPct),
                    r.outcome.name,
                )
            line(sb, cells.joinToString(separator = " | ", prefix = "| ", postfix = " |"))
        }
        return finish(sb)
    }

    // ------------------------------------------------------------------ JSON

    /**
     * Tek kayıt: sabit (alfabetik) alan sırası, kayıpsız sayılar, tek satır.
     * Sıralama `sortedMapOf` ile yapısal olarak garantilenir; ekleme sırası çıktıyı etkilemez.
     */
    fun toJson(record: SessionBenchmarkRecord): String {
        val fields = sortedMapOf<String, String>()
        fields["actualCostUsd"] = jsonNumber(record.actualCostUsd)
        fields["architectEnabled"] = record.architectEnabled.toString()
        fields["branch"] = quote(record.branch)
        fields["cachedInputTokens"] = record.cachedInputTokens.coerceAtLeast(0L).toString()
        fields["costSavingsPct"] = jsonNumber(record.costSavingsPct)
        fields["dagEnabled"] = record.dagEnabled.toString()
        fields["dedupHits"] = record.dedupHits.coerceAtLeast(0).toString()
        fields["elapsedMs"] = record.elapsedMs.coerceAtLeast(0L).toString()
        fields["executionMode"] = quote(record.executionMode.name)
        fields["firstGreenTestTurn"] = record.firstGreenTestTurn?.toString() ?: "null"
        fields["inputTokens"] = record.inputTokens.coerceAtLeast(0L).toString()
        fields["jobId"] = quote(record.jobId)
        fields["kvCacheHitPct"] = jsonNumber(record.kvCacheHitPct)
        fields["npuEnabled"] = record.npuEnabled.toString()
        fields["outcome"] = quote(record.outcome.name)
        fields["outputTokens"] = record.outputTokens.coerceAtLeast(0L).toString()
        fields["primaryModel"] = quote(record.primaryModel)
        fields["prUrl"] = record.prUrl?.let { quote(it) } ?: "null"
        fields["repo"] = quote(record.repo)
        fields["rtkBytesSaved"] = record.rtkBytesSaved.coerceAtLeast(0L).toString()
        fields["timestampIso"] = quote(record.timestampIso)
        fields["totalSteps"] = record.totalSteps.coerceAtLeast(0).toString()
        fields["uncachedBaselineUsd"] = jsonNumber(record.uncachedBaselineUsd)
        return fields.entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) -> "${quote(k)}:$v" }
    }

    /** Sıralı kayıt dizisi; boş listede `[]`. */
    fun toJson(records: List<SessionBenchmarkRecord>): String = sortRecords(records).joinToString(separator = ",", prefix = "[", postfix = "]") { toJson(it) }

    // ------------------------------------------------------------------ yardımcılar

    /** `timestampIso` azalan (en yeni önce), eşitlikte `jobId` artan. Locale bağımsız doğal sıralama. */
    fun sortRecords(records: List<SessionBenchmarkRecord>): List<SessionBenchmarkRecord> =
        records.sortedWith(compareByDescending<SessionBenchmarkRecord> { it.timestampIso }.thenBy { it.jobId })

    /** `+12.34%` / `-3.50%` / `0.00%` / `N/A`. Yuvarlama 2 ondalık HALF_UP, [Locale.ROOT]. */
    fun formatDeltaPct(value: Double?): String {
        if (value == null) return NOT_AVAILABLE
        val safe = SessionBenchmarkRecord.finite(value)
        val rounded = BigDecimal.valueOf(safe).setScale(2, RoundingMode.HALF_UP).toDouble()
        val body = String.format(Locale.ROOT, "%.2f", kotlin.math.abs(rounded))
        return when {
            rounded > 0.0 -> "+$body%"
            rounded < 0.0 -> "-$body%"
            else -> "0.00%"
        }
    }

    /** Yüzde değeri: 2 ondalık, işaretsiz, [Locale.ROOT]. */
    fun pct(value: Double): String = String.format(Locale.ROOT, "%.2f", SessionBenchmarkRecord.finite(value))

    /** USD: 6 ondalık (mikro maliyetler kaybolmaz), [Locale.ROOT]. */
    fun usd(value: Double): String = String.format(Locale.ROOT, "%.6f", SessionBenchmarkRecord.finite(value))

    private fun identityRow(
        sb: StringBuilder,
        label: String,
        r: SessionBenchmarkRecord,
    ) {
        val cells =
            listOf(
                label,
                cell(r.jobId),
                cell(r.timestampIso),
                r.executionMode.name,
                cell(r.primaryModel),
                r.outcome.name,
            )
        line(sb, cells.joinToString(separator = " | ", prefix = "| ", postfix = " |"))
    }

    private fun deltaRow(
        sb: StringBuilder,
        metric: String,
        a: String,
        b: String,
        delta: Double?,
    ) {
        line(sb, "| ${escape(metric)} | ${escape(a)} | ${escape(b)} | ${formatDeltaPct(delta)} |")
    }

    private fun row(
        sb: StringBuilder,
        key: String,
        value: String,
    ) {
        line(sb, "| ${escape(key)} | ${cell(value)} |")
    }

    private fun onOff(v: Boolean): String = if (v) "on" else "off"

    private fun cell(raw: String): String = escape(raw).ifBlank { NOT_AVAILABLE }

    private fun line(
        sb: StringBuilder,
        text: String,
    ) {
        sb.append(text).append(NL)
    }

    private fun finish(sb: StringBuilder): String = sb.toString().trimEnd() + NL

    /** JSON sayıları: kayıpsız, üstel gösterimsiz, locale bağımsız. Sonlu olmayan değer 0.0. */
    private fun jsonNumber(value: Double): String {
        val safe = SessionBenchmarkRecord.finite(value)
        if (safe == 0.0) return "0.0"
        return BigDecimal.valueOf(safe).stripTrailingZeros().toPlainString()
    }

    private fun escape(s: String): String =
        s
            .replace("\\", "\\\\")
            .replace("|", "\\|")
            .replace("\r", " ")
            .replace("\n", " ")

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when {
                c == '\\' -> sb.append("\\\\")
                c == '"' -> sb.append("\\\"")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c.code == 0x0C -> sb.append("\\f")
                c.code < 0x20 -> sb.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }
}
