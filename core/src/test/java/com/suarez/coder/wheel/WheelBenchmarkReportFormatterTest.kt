package com.suarez.coder.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelBenchmarkReportFormatterTest {

    private fun report() = WheelBenchmarkAnalyzer.analyze(
        (1..10).map { i ->
            WheelRunSample(
                mode = WheelRunMode.HYBRID,
                gear = ((i - 1) % 3) + 1,
                durationMs = i * 100L,
                inputTokens = 1000L,
                outputTokens = 100L,
                cachedTokens = 500L,
                l2PageHits = i,
                failureChords = if (i > 8) 2 else 0,
                parallelWorkers = 2,
                costUsd = 0.025,
                success = i <= 8,
            )
        },
        singleModelBaselineUsd = 1.0,
    )

    @Test
    fun jsonIsDeterministicAcrossRepeatedCalls() {
        val r = report()
        val a = WheelBenchmarkReportFormatter.toJson(r)
        val b = WheelBenchmarkReportFormatter.toJson(report())
        assertEquals(a, b)
        assertEquals(a, WheelBenchmarkReportFormatter.toJson(r))
    }

    @Test
    fun jsonKeysAreAlphabeticallySorted() {
        val json = WheelBenchmarkReportFormatter.toJson(report())
        val keys = Regex("\"([A-Za-z0-9]+)\":").findAll(json).map { it.groupValues[1] }.toList()
        // İç içe gearDistribution anahtarları ("1","2","3") rakamla başlar; üst düzey sırayı ayıkla.
        val topLevel = keys.filter { it.first().isLetter() }
        assertEquals(topLevel.sorted(), topLevel)
        assertTrue(json.startsWith("{\"avgCachePercent\":"))
        assertTrue(json.endsWith("\"totalOutputTokens\":1000}"))
    }

    @Test
    fun jsonContainsAllMetricsWithExpectedValues() {
        val json = WheelBenchmarkReportFormatter.toJson(report())
        val expected = listOf(
            "\"avgCachePercent\":50.00",
            "\"avgParallelWorkers\":2.00",
            "\"baselineCostUsd\":1.000000",
            "\"gearDistribution\":{\"1\":4,\"2\":3,\"3\":3}",
            "\"p50DurationMs\":500",
            "\"p95DurationMs\":1000",
            "\"recommendedMode\":\"HYBRID\"",
            "\"runCount\":10",
            "\"savingsPercent\":75.00",
            "\"successCount\":8",
            "\"successRatePercent\":80.00",
            "\"totalCachedTokens\":5000",
            "\"totalCostUsd\":0.250000",
            "\"totalFailureChords\":4",
            "\"totalInputTokens\":10000",
            "\"totalL2PageHits\":55",
            "\"totalOutputTokens\":1000",
        )
        expected.forEach { assertTrue("Eksik alan: $it", json.contains(it)) }
    }

    @Test
    fun markdownIsDeterministicAndContainsAllMetrics() {
        val r = report()
        val md = WheelBenchmarkReportFormatter.toMarkdown(r)
        assertEquals(md, WheelBenchmarkReportFormatter.toMarkdown(report()))
        assertTrue(md.startsWith("# Wheel Benchmark Karnesi"))
        val expected = listOf(
            "| Koşu Sayısı | 10 |",
            "| Başarılı Koşu | 8 |",
            "| Başarı Oranı | %80.00 |",
            "| Ortalama KV-Cache | %50.00 |",
            "| p50 Süre (ms) | 500 |",
            "| p95 Süre (ms) | 1000 |",
            "| Toplam FailureChord | 4 |",
            "| Giriş Token | 10000 |",
            "| Çıkış Token | 1000 |",
            "| Cache Token | 5000 |",
            "| L2 Sayfa İsabeti | 55 |",
            "| Ortalama Paralel İşçi | 2.00 |",
            "| Toplam Maliyet (USD) | $0.250000 |",
            "| Taban Çizgisi (USD) | $1.000000 |",
            "| Tasarruf | %75.00 |",
            "| Önerilen Mod | Hibrit |",
            "## Vites Dağılımı",
            "| Vites 1 | 4 |",
            "| Vites 2 | 3 |",
            "| Vites 3 | 3 |",
        )
        expected.forEach { assertTrue("Eksik satır: $it", md.contains(it)) }
    }

    @Test
    fun emptyReportFormatsNullRecommendation() {
        val empty = WheelBenchmarkAnalyzer.analyze(emptyList())
        val json = WheelBenchmarkReportFormatter.toJson(empty)
        assertTrue(json.contains("\"recommendedMode\":null"))
        assertTrue(json.contains("\"runCount\":0"))
        val md = WheelBenchmarkReportFormatter.toMarkdown(empty)
        assertTrue(md.contains("| Önerilen Mod | Yok |"))
        assertTrue(md.contains("| Koşu Sayısı | 0 |"))
    }

    @Test
    fun compactOneLinerOnEmptyReport() {
        val empty = WheelBenchmarkAnalyzer.analyze(emptyList())
        assertEquals("Wheel · henüz koşu yok", WheelBenchmarkReportFormatter.toCompactOneLiner(empty))
    }

    @Test
    fun compactOneLinerOnFullReportIsDeterministicSingleLine() {
        val line = WheelBenchmarkReportFormatter.toCompactOneLiner(report())
        assertEquals("Wheel · 10 koşu · Başarı %80.00 · KV %50.00 · Tasarruf %75.00", line)
        assertTrue("Tek satır olmalı", !line.contains('\n') && !line.contains('\r'))
        assertEquals(line, WheelBenchmarkReportFormatter.toCompactOneLiner(report()))
    }

    @Test
    fun compactOneLinerSanitizesNonFinitePercents() {
        val bad = report().copy(successRatePercent = Double.NaN, savingsPercent = Double.POSITIVE_INFINITY)
        assertEquals(
            "Wheel · 10 koşu · Başarı %0.00 · KV %50.00 · Tasarruf %0.00",
            WheelBenchmarkReportFormatter.toCompactOneLiner(bad),
        )
    }

    @Test
    fun jsonEscapesSpecialCharacters() {
        val q = WheelBenchmarkReportFormatter.quote("a\"b\\c\nd\re\tf\u0001g")
        assertEquals("\"a\\\"b\\\\c\\nd\\re\\tf\\u0001g\"", q)
        assertEquals("\"türkçe: ğüşİöç\"", WheelBenchmarkReportFormatter.quote("türkçe: ğüşİöç"))
    }

    @Test
    fun markdownEscapesPipesAndNewlines() {
        assertEquals("a\\|b c d", WheelBenchmarkReportFormatter.escapeMarkdown("a|b\nc\rd"))
        assertEquals("a\\\\b", WheelBenchmarkReportFormatter.escapeMarkdown("a\\b"))
    }

    @Test
    fun nonFiniteDoublesRenderAsZeroDeterministically() {
        val bad = WheelBenchmarkReportFormatter.toJson(report().copy(avgCachePercent = Double.NaN, totalCostUsd = Double.POSITIVE_INFINITY))
        assertTrue(bad.contains("\"avgCachePercent\":0.00"))
        assertTrue(bad.contains("\"totalCostUsd\":0.000000"))
    }
}
