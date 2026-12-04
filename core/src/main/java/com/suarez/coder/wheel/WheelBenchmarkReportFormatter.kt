package com.suarez.coder.wheel

import java.util.Locale

/**
 * [WheelBenchmarkReport] için deterministik biçimlendiriciler:
 * - [toJson]: anahtarları alfabetik sıralı, kaçışları tam, makine okunur JSON.
 * - [toMarkdown]: okunaklı kısa Türkçe karne tablosu.
 * - [toCompactOneLiner]: tek satırlık özet; boş raporda "Wheel · henüz koşu yok".
 *
 * Saf JVM; harici JSON kütüphanesi veya Android bağımlılığı kullanmaz.
 */
object WheelBenchmarkReportFormatter {

    fun toJson(report: WheelBenchmarkReport): String {
        val fields = sortedMapOf<String, String>()
        fields["avgCachePercent"] = num(report.avgCachePercent)
        fields["avgParallelWorkers"] = num(report.avgParallelWorkers)
        fields["baselineCostUsd"] = num(report.baselineCostUsd, 6)
        fields["gearDistribution"] = gearJson(report.gearDistribution)
        fields["p50DurationMs"] = report.p50DurationMs.toString()
        fields["p95DurationMs"] = report.p95DurationMs.toString()
        fields["recommendedMode"] = report.recommendedMode?.let { quote(it.name) } ?: "null"
        fields["runCount"] = report.runCount.toString()
        fields["savingsPercent"] = num(report.savingsPercent)
        fields["successCount"] = report.successCount.toString()
        fields["successRatePercent"] = num(report.successRatePercent)
        fields["totalCachedTokens"] = report.totalCachedTokens.toString()
        fields["totalCostUsd"] = num(report.totalCostUsd, 6)
        fields["totalFailureChords"] = report.totalFailureChords.toString()
        fields["totalInputTokens"] = report.totalInputTokens.toString()
        fields["totalL2PageHits"] = report.totalL2PageHits.toString()
        fields["totalOutputTokens"] = report.totalOutputTokens.toString()
        return fields.entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) -> "${quote(k)}:$v" }
    }

    fun toMarkdown(report: WheelBenchmarkReport): String {
        val sb = StringBuilder()
        sb.appendLine("# Wheel Benchmark Karnesi")
        sb.appendLine()
        sb.appendLine("| Metrik | Değer |")
        sb.appendLine("| --- | --- |")
        row(sb, "Koşu Sayısı", report.runCount.toString())
        row(sb, "Başarılı Koşu", report.successCount.toString())
        row(sb, "Başarı Oranı", "%${num(report.successRatePercent)}")
        row(sb, "Ortalama KV-Cache", "%${num(report.avgCachePercent)}")
        row(sb, "p50 Süre (ms)", report.p50DurationMs.toString())
        row(sb, "p95 Süre (ms)", report.p95DurationMs.toString())
        row(sb, "Toplam FailureChord", report.totalFailureChords.toString())
        row(sb, "Giriş Token", report.totalInputTokens.toString())
        row(sb, "Çıkış Token", report.totalOutputTokens.toString())
        row(sb, "Cache Token", report.totalCachedTokens.toString())
        row(sb, "L2 Sayfa İsabeti", report.totalL2PageHits.toString())
        row(sb, "Ortalama Paralel İşçi", num(report.avgParallelWorkers))
        row(sb, "Toplam Maliyet (USD)", "$${num(report.totalCostUsd, 6)}")
        row(sb, "Taban Çizgisi (USD)", "$${num(report.baselineCostUsd, 6)}")
        row(sb, "Tasarruf", "%${num(report.savingsPercent)}")
        row(sb, "Önerilen Mod", report.recommendedMode?.labelTr ?: "Yok")
        sb.appendLine()
        sb.appendLine("## Vites Dağılımı")
        sb.appendLine()
        sb.appendLine("| Vites | Koşu |")
        sb.appendLine("| --- | --- |")
        for (gear in 1..3) {
            row(sb, "Vites $gear", (report.gearDistribution[gear] ?: 0).toString())
        }
        return sb.toString().trimEnd() + "\n"
    }

    /** Tek satırlık özet; boş raporda "Wheel · henüz koşu yok". Deterministik, Locale.US. */
    fun toCompactOneLiner(report: WheelBenchmarkReport): String {
        if (report.runCount <= 0) return "Wheel · henüz koşu yok"
        return "Wheel · ${report.runCount} koşu · Başarı %${num(report.successRatePercent)}" +
            " · KV %${num(report.avgCachePercent)} · Tasarruf %${num(report.savingsPercent)}"
    }

    private fun row(sb: StringBuilder, key: String, value: String) {
        sb.appendLine("| ${escapeMarkdown(key)} | ${escapeMarkdown(value)} |")
    }

    private fun gearJson(dist: Map<Int, Int>): String =
        (1..3).joinToString(separator = ",", prefix = "{", postfix = "}") { g -> "${quote(g.toString())}:${dist[g] ?: 0}" }

    /** Sabit ondalık, Locale.US — çıktı her ortamda bayt bayt aynıdır. */
    private fun num(v: Double, decimals: Int = 2): String {
        val safe = if (v.isNaN() || v.isInfinite()) 0.0 else v
        return String.format(Locale.US, "%.${decimals}f", safe)
    }

    internal fun quote(s: String): String {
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
                c.code < 0x20 -> sb.append(String.format(Locale.US, "\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    internal fun escapeMarkdown(s: String): String =
        s.replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ")
}
