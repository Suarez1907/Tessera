package com.suarez.coder.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryScrubberTest {
    private val sha = "a".repeat(64)

    // Sahte sır örnekleri kaynakta tek parça literal olarak geçmez (secret-scanner yanlış pozitiflerini önlemek için çalışma zamanında birleştirilir).
    private val fakeGhp = "ghp" + "_" + "AbCdEf123456".repeat(3)
    private val fakeSk = "sk" + "-" + "proj" + "-" + "abcdefghij1234567890"
    private val fakeApiKey = "1234abcd" + "5678efgh"

    @Test
    fun dropsKvCacheLines() {
        val text =
            """
            Görev tamamlandı, PR açıldı.
            KV-cache %87 isabet · prefix hit 12043 token
            önbellek isabet oranı: 0.91
            """.trimIndent()
        val out = TelemetryScrubber.scrub(text)
        assertEquals("Görev tamamlandı, PR açıldı.", out)
        assertFalse(out.contains("KV"))
        assertFalse(out.contains("%87"))
    }

    @Test
    fun dropsSha256DigestLines() {
        val text = "prefix sha256: $sha\nDeğişiklikler doğrulandı."
        val out = TelemetryScrubber.scrub(text)
        assertEquals("Değişiklikler doğrulandı.", out)
        assertFalse(out.contains(sha))
    }

    @Test
    fun dropsStickyRouteAndSseLines() {
        val text =
            """
            stickyRoute=https://34.12.5.6.sslip.io/runner
            data: {"kind":"cache","pct":87}
            event: prefix
            retry: 3000
            İş 12 adımda çözüldü.
            """.trimIndent()
        val out = TelemetryScrubber.scrub(text)
        assertEquals("İş 12 adımda çözüldü.", out)
    }

    @Test
    fun dropsRawJsonAndStepDumps() {
        val text =
            """
            {
              "tool_call": "patch_file",
              "arguments": {"path":"app/Foo.kt"}
            }
            step 12: apply_patch
            adım 3: run_gradle
            Sonuç: 2 dosya güncellendi.
            """.trimIndent()
        val out = TelemetryScrubber.scrub(text)
        assertEquals("Sonuç: 2 dosya güncellendi.", out)
    }

    @Test
    fun masksSecretsEvenInsideDetailsPayload() {
        val text =
            listOf(
                "Authorization: Bearer $fakeGhp",
                "token=$fakeSk",
                "apiKey: $fakeApiKey",
                "KV-cache %92",
            ).joinToString("\n")
        val details = TelemetryScrubber.detailsPayload(text)
        assertFalse(details.contains(fakeGhp))
        assertFalse(details.contains(fakeSk))
        assertFalse(details.contains(fakeApiKey))
        assertTrue(details.contains(TelemetryScrubber.MASK))
        // Detaylar yükünde telemetri korunur (yalnızca sırlar maskelenir).
        assertTrue(details.contains("KV-cache %92"))
        assertTrue(TelemetryScrubber.containsSecret(text))
    }

    @Test
    fun keepsCleanHumanTextUntouched() {
        val text =
            """
            Ne yapıldı: Settings ekranı sadeleştirildi.
            Değişen dosyalar: 3 dosya güncellendi.
            Sonuç: Tamamlandı · PR #205 · Test: PASSED
            """.trimIndent()
        assertEquals(text, TelemetryScrubber.scrub(text))
        assertEquals(text, TelemetryScrubber.scrubAndMask(text))
        assertFalse(TelemetryScrubber.containsSecret(text))
    }

    @Test
    fun scrubAndMaskCombinesBothPasses() {
        val secretValue = "abc123" + "secret"
        val text = "KV %87 · stickyRoute=host\nÖzet: token=$secretValue değer burada."
        val out = TelemetryScrubber.scrubAndMask(text)
        assertFalse(out.contains("KV"))
        assertFalse(out.contains("stickyRoute"))
        assertFalse(out.contains(secretValue))
        assertTrue(out.contains("Özet"))
    }

    @Test
    fun stripsUrlsToolParamsAndPercentFromPrimary() {
        val text = "İş bitti. Adres: https://34.1.2.3.sslip.io/log · repo=Suarez1907/Tessera · isabet %93"
        val out = TelemetryScrubber.scrub(text)
        assertFalse(out.contains("http"))
        assertFalse(out.contains("repo="))
        assertFalse(out.contains("%"))
        assertTrue(out.contains("İş bitti."))
    }

    @Test
    fun dropsLinesWithRawJsonBraces() {
        val text = "{\"a\":1}\nÖzet hazır.\n}\nKontrol edildi."
        assertEquals("Özet hazır.\nKontrol edildi.", TelemetryScrubber.scrub(text))
    }

    @Test
    fun detailsPayloadPreservesRawTextVerbatim() {
        val raw =
            "KV-cache %93\nhttps://host/log?x=1\n{\"step\":1}\nprefix sha256: ${"c".repeat(64)}\nevent: prefix"
        // Sır yoksa Detaylar yükü ham metni birebir korur.
        assertEquals(raw, TelemetryScrubber.detailsPayload(raw))
    }
}
