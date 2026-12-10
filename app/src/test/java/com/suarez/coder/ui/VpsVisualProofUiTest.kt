package com.suarez.coder.ui

import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsVisualProofUiTest {
    private fun client() = PersistentVpsRunnerClient(baseUrl = "http://127.0.0.1:9")

    private fun req(
        voice: String = "",
        enabled: Boolean = false,
    ) = PersistentVpsRunnerClient.CreateJobRequest(
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        prompt = "hi",
        voiceTranscript = voice,
        visualProofEnabled = enabled,
    )

    @Test
    fun payloadOmitsVoiceAndFlagByDefault() {
        val payload = client().buildCreateJobPayload(req())
        assertFalse(payload.has("voiceTranscript"))
        assertFalse(payload.has("visualProofEnabled"))
    }

    @Test
    fun payloadSerializesTrimmedVoiceAndFlagWhenActive() {
        val payload = client().buildCreateJobPayload(req(voice = "  özet  ", enabled = true))
        assertEquals("özet", payload.optString("voiceTranscript"))
        assertTrue(payload.optBoolean("visualProofEnabled"))
    }

    @Test
    fun payloadCapsVoiceAt600() {
        val payload = client().buildCreateJobPayload(req(voice = "x".repeat(700), enabled = true))
        assertEquals(600, payload.optString("voiceTranscript").length)
    }

    @Test
    fun parsesVisualProofSseEvent() {
        val json =
            JSONObject()
                .put("status", "OK")
                .put("artifactCount", 2)
                .put("passed", true)
                .put("pixelDiffPct", 4.2)
                .put("dimensionMismatch", false)
        val snap = PersistentVpsRunnerClient.parseTelemetry(json)
        assertEquals(2, snap!!.visualProof!!.artifactCount)
        assertTrue(snap.visualProof!!.passed)
        assertEquals(4.2, snap.visualProof!!.pixelDiffPct!!, 0.0001)
        assertFalse(snap.visualProof!!.dimensionMismatch)
    }

    @Test
    fun parsesCompletedVisualProofWithNullPixelAndMismatch() {
        val json =
            JSONObject()
                .put("durationMs", 1000L)
                .put(
                    "visualProof",
                    JSONObject()
                        .put("artifactCount", 1)
                        .put("passed", false)
                        .put("pixelDiffPct", JSONObject.NULL)
                        .put("dimensionMismatch", true),
                )
        val snap = PersistentVpsRunnerClient.parseTelemetry(json)
        assertEquals(1, snap!!.visualProof!!.artifactCount)
        assertFalse(snap.visualProof!!.passed)
        assertNull(snap.visualProof!!.pixelDiffPct)
        assertTrue(snap.visualProof!!.dimensionMismatch)
    }

    @Test
    fun displayLineFormatsScreenshotCase() {
        val line = VpsVisualProofSummary(2, true, 4.2, false).displayLine()
        assertEquals("Görsel Kanıt: 2 ekran görüntüsü · Piksel farkı %4.20 · Doğrulandı", line)
    }

    @Test
    fun displayLineFormatsVoiceOnlyAndMismatchCases() {
        assertEquals(
            "Görsel Kanıt: Doğrulandı (sesli özet eklendi)",
            VpsVisualProofSummary(0, true, null, false).displayLine(),
        )
        assertEquals(
            "Görsel Kanıt: 1 ekran görüntüsü · Boyut uyuşmazlığı · Doğrulanamadı",
            VpsVisualProofSummary(1, false, null, true).displayLine(),
        )
    }
}
