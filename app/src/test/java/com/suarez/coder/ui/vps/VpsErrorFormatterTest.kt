package com.suarez.coder.ui.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsErrorFormatterTest {
    @Test
    fun http400MessageHistoryJsonBecomesOneFriendlyLine() {
        val raw =
            """LLM HTTP 400 (planner): {"error":{"message":"Messages with role 'tool' must be a response to a preceding message with 'tool_calls'","type":"invalid_request_error"}}"""

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals("Model mesaj geçmişi hatası (HTTP 400) — yeniden denenebilir.", formatted.summary)
        assertFalse("summary must be one line", formatted.summary.contains('\n'))
        assertFalse("raw JSON must not leak into the summary", formatted.summary.contains("{"))
        assertEquals(raw, formatted.technical)
        assertTrue(formatted.hasTechnicalDetail)
    }

    @Test
    fun http404KeepsStatusAndDoesNotShowRawBody() {
        val raw = """LLM HTTP 404 (architect): {"error":{"message":"model not found: gpt-x"}}"""

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals("Model veya uç nokta bulunamadı (HTTP 404).", formatted.summary)
        assertEquals(raw, formatted.technical)
    }

    @Test
    fun watchdogTimeoutIsDescribedInTurkish() {
        val raw = "🛑 Watchdog Seviye 3 (6 dk ilerlemesiz kesin durdurma)\nSon hata: tekrarlayan döngü"

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals("Zaman aşımı: işlem bir süre ilerleme göstermedi ve durduruldu.", formatted.summary)
        assertTrue(formatted.technical.startsWith("🛑 Watchdog Seviye 3"))
    }

    @Test
    fun plainTextIsCompactedToOneLine() {
        val raw = "  push reddedildi:\n\n   remote branch is protected  \n"

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals("push reddedildi: remote branch is protected", formatted.summary)
        assertEquals("push reddedildi:\n\n   remote branch is protected", formatted.technical)
    }

    @Test
    fun plainTextWithoutDifferenceHasNoTechnicalSection() {
        val formatted = VpsErrorFormatter.format("Bağlantı kesildi.")!!

        assertEquals("Bağlantı kesildi.", formatted.summary)
        assertFalse(formatted.hasTechnicalDetail)
    }

    @Test
    fun longPlainTextIsTruncatedWithEllipsis() {
        val raw = "x".repeat(400)

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals(VpsErrorFormatter.MAX_SUMMARY_CHARS, formatted.summary.length)
        assertTrue(formatted.summary.endsWith("…"))
    }

    @Test
    fun longTechnicalTraceIsCapped() {
        val raw = "trace ".repeat(1_000)

        val formatted = VpsErrorFormatter.format(raw)!!

        assertEquals(VpsErrorFormatter.MAX_TECHNICAL_CHARS, formatted.technical.length)
    }

    @Test
    fun authRateLimitAndServerErrorsGetStatusSpecificText() {
        assertEquals(
            "Kimlik doğrulama reddedildi (HTTP 401). API anahtarını veya izinleri kontrol edin.",
            VpsErrorFormatter.format("LLM HTTP 401 (planner): unauthorized")!!.summary,
        )
        assertEquals(
            "İstek sınırına ulaşıldı (HTTP 429). Biraz sonra yeniden denenebilir.",
            VpsErrorFormatter.format("LLM HTTP 429 (worker): rate limited")!!.summary,
        )
        assertEquals(
            "Sağlayıcı sunucu hatası (HTTP 503). Yeniden denenebilir.",
            VpsErrorFormatter.format("LLM HTTP 503 (critic): overloaded")!!.summary,
        )
    }

    @Test
    fun providerMessageIsUsedWhenStatusIsUnmapped() {
        val raw = """LLM HTTP 418 (worker): {"message":"teapot mode"}"""

        assertEquals("teapot mode", VpsErrorFormatter.format(raw)!!.summary)
    }

    @Test
    fun blankOrNullInputProducesNoError() {
        assertNull(VpsErrorFormatter.format(null))
        assertNull(VpsErrorFormatter.format(""))
        assertNull(VpsErrorFormatter.format("   \n  "))
    }
}
