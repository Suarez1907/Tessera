package com.suarez.coder.execution

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NPU-Guided Hybrid Bridge — `/v2/jobs` tel sözleşmesi:
 * `npu_semantic_hints` varsa eklenir, yoksa eski istemcilerle %100 geriye uyumlu kalır.
 */
class NpuGuidedVpsPayloadTest {

    private fun client() = PersistentVpsRunnerClient("https://vps.example", "tok")

    private fun hintsJson(): JSONObject = JSONObject()
        .put(
            "topFiles",
            JSONArray().put(
                JSONObject()
                    .put("path", "app/src/Http.kt")
                    .put("score", 0.032)
                    .put("matchedLineRanges", JSONArray().put(JSONObject().put("start", 10).put("end", 42))),
            ),
        )
        .put("semanticCapsule", "NPU-seçimli mimari özet: Http retry")
        .put("npuBackend", "BM25 + NPU (768-dim RRF)")
        .put("latencyMs", 42L)

    @Test
    fun hintsWithoutFieldKeepsLegacyPayloadByteCompatible() {
        val req = PersistentVpsRunnerClient.CreateJobRequest(
            repo = "Suarez1907/coder",
            baseBranch = "ccr-cb1cf617-73w6ci",
            prompt = "Http retry düzelt",
        )
        val payload = client().buildCreateJobPayload(req)
        assertFalse("Eski istemcide npu_semantic_hints alanı hiç olmamalı", payload.has("npu_semantic_hints"))
        assertEquals("Suarez1907/coder", payload.getString("repo"))
        assertEquals("ccr-cb1cf617-73w6ci", payload.getString("baseBranch"))
        assertEquals("Http retry düzelt", payload.getString("prompt"))
        assertFalse(payload.getJSONObject("redLines").getBoolean("allowAutoMerge"))
        assertTrue(payload.getJSONObject("redLines").getBoolean("blockMain"))
    }

    @Test
    fun hintsPresentAreSerializedUnderSnakeCaseField() {
        val req = PersistentVpsRunnerClient.CreateJobRequest(
            repo = "Suarez1907/coder",
            baseBranch = "ccr-cb1cf617-73w6ci",
            prompt = "Http retry düzelt",
            npuSemanticHints = hintsJson(),
        )
        val payload = client().buildCreateJobPayload(req)
        assertTrue(payload.has("npu_semantic_hints"))
        val hints = payload.getJSONObject("npu_semantic_hints")
        assertEquals("app/src/Http.kt", hints.getJSONArray("topFiles").getJSONObject(0).getString("path"))
        assertEquals(42L, hints.getLong("latencyMs"))
        assertEquals(
            10,
            hints.getJSONArray("topFiles").getJSONObject(0)
                .getJSONArray("matchedLineRanges").getJSONObject(0).getInt("start"),
        )
        // Kırmızı çizgiler ipuçlarıyla birlikte de korunur.
        assertFalse(payload.getJSONObject("redLines").getBoolean("allowAutoMerge"))
        assertTrue(payload.getJSONObject("redLines").getBoolean("blockMain"))
    }

    @Test
    fun lockedArchitectModelSurvivesWithHints() {
        val req = PersistentVpsRunnerClient.CreateJobRequest(
            repo = "r/x",
            baseBranch = "dev",
            prompt = "p",
            redLines = PersistentVpsRunnerClient.RedLines(lockedArchitectModel = "gemini/gemini-2.5-pro"),
            npuSemanticHints = hintsJson(),
        )
        val payload = client().buildCreateJobPayload(req)
        assertEquals("gemini/gemini-2.5-pro", payload.getJSONObject("redLines").getString("lockedArchitectModel"))
        assertFalse(payload.getJSONObject("redLines").getBoolean("allowAutoMerge"))
    }
}
