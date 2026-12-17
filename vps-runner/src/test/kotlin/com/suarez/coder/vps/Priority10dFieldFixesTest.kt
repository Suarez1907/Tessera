package com.suarez.coder.vps

import com.suarez.coder.vps.context.TurnContextCompactor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Priority10dFieldFixesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `lastError is extracted and persisted across VpsJobStore and JobSummary`() {
        val store = VpsJobStore(tmp.newFile("jobs.json"))
        val registry = VpsJobRegistry(store = store)

        val explicit = registry.extractLastError("error", JSONObject().put("lastError", "max_worker_turns_reached (100)"))
        assertEquals("max_worker_turns_reached (100)", explicit)

        val fromMessage = registry.extractLastError("error", JSONObject().put("message", "verifier failed"))
        assertEquals("verifier failed", fromMessage)

        val fallback = registry.extractLastError("error", JSONObject())
        assertEquals("job_terminated_error", fallback)

        val okEmpty = registry.extractLastError("completed", JSONObject().put("message", "all green"))
        assertEquals("", okEmpty)

        val rec =
            VpsJobStore.Record(
                jobId = "job-err-1",
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/test",
                status = "error",
                terminal = true,
                createdAtMs = 1000L,
                startedAtMs = 1001L,
                finishedAtMs = 2000L,
                promptPreview = "test",
                lastError = "max_worker_turns_reached (100)",
            )
        store.upsert(rec)
        val reloaded = VpsJobStore.Record.fromJson(rec.toJson())
        assertEquals("max_worker_turns_reached (100)", reloaded?.lastError)

        val snap = registry.snapshot(10)
        assertEquals(1, snap.size)
        assertEquals("max_worker_turns_reached (100)", snap[0].lastError)
        assertEquals("max_worker_turns_reached (100)", snap[0].toJson().optString("lastError"))
    }

    @Test
    fun `compactor hysteresis enforces 32k watermark, 3-turn cooldown, and 60k emergency bypass`() {
        // Below 32K high-watermark -> never compact
        assertFalse(TurnContextCompactor.shouldCompact(effectiveTokens = 25_000, currentTurn = 5, lastCompactedTurn = -1))
        // At/above 32K first time -> compact
        assertTrue(TurnContextCompactor.shouldCompact(effectiveTokens = 32_000, currentTurn = 5, lastCompactedTurn = -1))
        // Cooldown active (turns 6 and 7 after turn 5) -> do not thrash
        assertFalse(TurnContextCompactor.shouldCompact(effectiveTokens = 40_000, currentTurn = 6, lastCompactedTurn = 5))
        assertFalse(TurnContextCompactor.shouldCompact(effectiveTokens = 45_000, currentTurn = 7, lastCompactedTurn = 5))
        // Cooldown expired (turn 8 - 5 == 3) -> compact allowed
        assertTrue(TurnContextCompactor.shouldCompact(effectiveTokens = 35_000, currentTurn = 8, lastCompactedTurn = 5))
        // Emergency ceiling (>= 60K) bypasses cooldown immediately
        assertTrue(TurnContextCompactor.shouldCompact(effectiveTokens = 60_000, currentTurn = 6, lastCompactedTurn = 5))
    }
}
