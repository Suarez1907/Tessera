package com.suarez.coder.benchmark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RTK çıktı azaltma: deterministik kırpma + gerçek bayt muhasebesi.
 */
class RtkOutputCompressorTest {
    @Test
    fun utf8_bytes_count_multibyte_characters_correctly() {
        // 'ş' (U+015F) 2 bayt, '€' (U+20AC) 3 bayt: tasarruf karakter değil bayt cinsinden ölçülür.
        assertEquals(6L, RtkOutputCompressor.utf8Bytes("şşş"))
        assertEquals(3L, RtkOutputCompressor.utf8Bytes("€"))
        assertEquals(0L, RtkOutputCompressor.utf8Bytes(""))
    }

    @Test
    fun measure_reports_only_real_reduction() {
        val raw = "x".repeat(5_000)
        val kept = raw.take(2_000)
        val reduction = RtkOutputCompressor.measure(raw, kept)
        assertEquals(3_000L, reduction.bytesSaved)
        assertEquals(kept, reduction.text)
        assertEquals(0L, RtkOutputCompressor.measure(raw, raw).bytesSaved)
    }

    @Test
    fun cap_keeps_input_below_threshold() {
        val raw = "short output"
        val reduction = RtkOutputCompressor.cap(raw, maxChars = 100)
        assertEquals(raw, reduction.text)
        assertEquals(0L, reduction.bytesSaved)
    }

    @Test
    fun cap_is_deterministic_and_keeps_head_and_tail() {
        val raw = "HEAD" + "m".repeat(10_000) + "TAIL"
        val first = RtkOutputCompressor.cap(raw, maxChars = 1_000, headChars = 200, tailChars = 800)
        val second = RtkOutputCompressor.cap(raw, maxChars = 1_000, headChars = 200, tailChars = 800)
        assertEquals(first.text, second.text)
        assertTrue(first.text.startsWith("HEAD"))
        assertTrue(first.text.endsWith("TAIL"))
        assertTrue(first.text.contains("omitted by RTK compressor"))
        assertTrue(first.bytesSaved > 0L)
        assertEquals(raw.length.toLong() - first.text.length.toLong(), first.bytesSaved)
    }

    @Test
    fun ledger_accumulates_only_positive_savings() {
        val ledger = RtkOutputCompressor.Ledger()
        assertEquals(0L, ledger.bytesSaved)
        ledger.note("a".repeat(1_000), "a".repeat(400))
        ledger.note("same", "same")
        ledger.note(100L, 250L)
        assertEquals(600L, ledger.bytesSaved)
        assertEquals(1, ledger.reductions)
        ledger.reset()
        assertEquals(0L, ledger.bytesSaved)
        assertEquals(0, ledger.reductions)
    }
}
