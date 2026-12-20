package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class MidStreamWatchdogScanTest {

    @Test
    fun scansEachCharacterOnceAsTheAnswerGrows() {
        // Distinct lines, so nothing trips. Chunks of 7 characters split lines across deltas.
        val text = (1..2_000).joinToString("") { "satır $it içerik ${it * 7919 % 100_000}\n" }
        val dog = MidStreamWatchdog(proseGuard = false, diffToolAvailable = false)
        val step = text.length / 2_000 + 1 // about 2,000 chunks in total
        var total = 0L
        var halfway = 0L
        var chunks = 0
        var i = 0
        while (i < text.length) {
            val end = minOf(text.length, i + step)
            val verdict = dog.observe(text.substring(i, end))
            assertFalse(verdict.cut)
            total += end - i
            chunks++
            if (chunks == 1_000) halfway = dog.scannedChars
            i = end
        }
        assertTrue("chunks=$chunks", chunks in 1_900..2_100)
        assertTrue("scanned ${dog.scannedChars} for $total input chars", dog.scannedChars < 3 * total)
        // Linear growth: the first half of the input costs about half of the scan work.
        assertTrue("halfway=$halfway end=${dog.scannedChars}", halfway * 2 <= dog.scannedChars * 11 / 10)
    }

    @Test
    fun stillTripsOnARepeatedLineSplitAcrossChunks() {
        val line = "tekrar eden satır ".repeat(4) + "sonu"
        val dog = MidStreamWatchdog(proseGuard = false, diffToolAvailable = false)
        val feed = "$line\n$line\n$line\n".chunked(5)
        val verdict = feed.map { dog.observe(it) }.firstOrNull { it.cut }
        assertTrue(verdict != null)
        assertEquals(MidStreamWatchdog.Reason.REPEAT, verdict!!.reason)

        val twice = MidStreamWatchdog(proseGuard = false, diffToolAvailable = false)
        assertFalse(("$line\n$line\n").chunked(5).map { twice.observe(it) }.any { it.cut })
    }

    @Test
    fun rejectsBodiesOverTheCap() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val oversized = okio.Buffer().write(ByteArray((Http.MAX_BODY_BYTES + 1).toInt()))
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
            try {
                Http.executeWithRetry(Request.Builder().url(server.url("/big")).build(), backoffsMs = emptyList())
                fail("expected the body cap to reject the response")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("limit"))
            }
        } finally {
            server.shutdown()
        }
    }
}
