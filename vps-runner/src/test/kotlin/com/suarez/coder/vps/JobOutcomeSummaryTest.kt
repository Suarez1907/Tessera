package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobOutcomeSummaryTest {
    @Test
    fun buildsCompactCompleteOutcomePayload() {
        val json =
            JobOutcomeSummary(
                status = "completed",
                lastError = null,
                rateLimit429Count = 2,
                loopBreakerHits = 3,
                timedOut = false,
                modifiedFiles = listOf("b.kt", "a.kt"),
                durationMs = 1_234,
                costUsd = 0.125,
            ).toJson()

        assertEquals("completed", json.getString("status"))
        assertEquals(JSONObject.NULL, json.get("lastError"))
        assertEquals(2, json.getInt("rateLimit429Count"))
        assertEquals(3, json.getInt("loopBreakerHits"))
        assertFalse(json.getBoolean("timedOut"))
        assertEquals(listOf("a.kt", "b.kt"), json.getJSONArray("modifiedFiles").let { (0 until it.length()).map(it::getString) })
        assertEquals(1_234, json.getLong("durationMs"))
        assertEquals(0.125, json.getDouble("costUsd"), 0.0001)
    }

    @Test
    fun errorOutcomeBoundsErrorAndDeduplicatesFiles() {
        val json =
            JobOutcomeSummary(
                status = "error",
                lastError = "x".repeat(2_000),
                rateLimit429Count = 0,
                loopBreakerHits = 0,
                timedOut = true,
                modifiedFiles = listOf("a.kt", "a.kt"),
                durationMs = -5,
                costUsd = 0.0,
            ).toJson()

        assertEquals("error", json.getString("status"))
        assertEquals(1_000, json.getString("lastError").length)
        assertTrue(json.getBoolean("timedOut"))
        assertEquals(1, json.getJSONArray("modifiedFiles").length())
        assertEquals(0, json.getLong("durationMs"))
    }
}
