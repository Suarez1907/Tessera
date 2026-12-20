package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AutopilotLedgerTest {
    @Test fun pauseBlocksAdmissionAndResumeAllows() {
        val ledger = AutopilotLedger(cooldownMs = 60_000, clock = { 1_000L })
        ledger.pause("maintenance")
        assertTrue(ledger.tryAdmit("o/r", "fp1", "job-1") is AutopilotLedger.Admission.Paused)
        ledger.resume()
        assertTrue(ledger.tryAdmit("o/r", "fp1", "job-1") is AutopilotLedger.Admission.Admitted)
    }

    @Test fun cooldownBlocksSameFingerprintWithinWindow() {
        var now = 0L
        val ledger = AutopilotLedger(cooldownMs = 60_000, clock = { now })
        assertTrue(ledger.tryAdmit("o/r", "fp1", "job-1") is AutopilotLedger.Admission.Admitted)
        now = 30_000L
        assertTrue(ledger.tryAdmit("o/r", "fp1", "job-2") is AutopilotLedger.Admission.Cooldown)
        now = 61_000L
        assertTrue(ledger.tryAdmit("o/r", "fp1", "job-3") is AutopilotLedger.Admission.Admitted)
    }

    @Test fun quotaBlocksBeyondMaxActivePerRepo() {
        val ledger = AutopilotLedger(cooldownMs = 0, maxActivePerRepo = 2, clock = { 0L })
        assertTrue(ledger.tryAdmit("o/r", "a", "job-1") is AutopilotLedger.Admission.Admitted)
        assertTrue(ledger.tryAdmit("o/r", "b", "job-2") is AutopilotLedger.Admission.Admitted)
        assertTrue(ledger.tryAdmit("o/r", "c", "job-3") is AutopilotLedger.Admission.QuotaExceeded)
        // Different repo unaffected.
        assertTrue(ledger.tryAdmit("o/other", "a", "job-4") is AutopilotLedger.Admission.Admitted)
    }

    @Test fun persistenceRoundTripAndCorruptFallback() {
        val dir = Files.createTempDirectory("autopilot-ledger-test").toFile()
        val file = File(dir, "ledger.json")
        val first = AutopilotLedger(persistenceFile = file, cooldownMs = 60_000, clock = { 5_000L })
        first.pause("hold")
        assertTrue(first.tryAdmit("o/r", "fp", "job-1") is AutopilotLedger.Admission.Paused)
        first.resume()
        assertTrue(first.tryAdmit("o/r", "fp", "job-1") is AutopilotLedger.Admission.Admitted)
        val second = AutopilotLedger(persistenceFile = file, cooldownMs = 60_000, clock = { 6_000L })
        assertEquals(1, second.snapshot().getInt("totalEntries"))
        assertFalse(second.snapshot().getBoolean("paused"))
        file.writeText("{not json")
        val third = AutopilotLedger(persistenceFile = file, clock = { 0L })
        assertEquals(0, third.snapshot().getInt("totalEntries"))
        dir.deleteRecursively()
    }

    @Test fun snapshotCarriesRedLines() {
        val ledger = AutopilotLedger(clock = { 0L })
        val snap = ledger.snapshot()
        assertFalse(snap.getBoolean("allowAutoMerge"))
        assertTrue(snap.getBoolean("blockMain"))
        assertEquals(60L * 60 * 1000, snap.getLong("cooldownMs"))
        assertEquals(3, snap.getInt("maxActivePerRepo"))
    }

    @Test fun startupRecoveryAbandonsOrphanedActiveEntriesAndFreesQuota() {
        val dir = Files.createTempDirectory("autopilot-ledger-recovery").toFile()
        val file = File(dir, "ledger.json")
        var now = 1_000L
        val first = AutopilotLedger(file, cooldownMs = 10, maxActivePerRepo = 1, clock = { now })
        assertTrue(first.tryAdmit("o/r", "a", "job-1") is AutopilotLedger.Admission.Admitted)
        now = 5_000L
        val second = AutopilotLedger(file, cooldownMs = 10, maxActivePerRepo = 1, clock = { now })
        assertEquals(0, second.activeCount("o/r"))
        assertTrue(second.tryAdmit("o/r", "b", "job-2") is AutopilotLedger.Admission.Admitted)
        val e = second.snapshot().getJSONArray("entries").getJSONObject(0)
        assertEquals(AutopilotLedger.STATUS_ABANDONED, e.getString("status"))
    }

    @Test fun staleActiveEntriesAreAbandonedDuringAdmission() {
        var now = 0L
        val ledger = AutopilotLedger(cooldownMs = 10, maxActivePerRepo = 1, staleActiveMs = 1_000, clock = { now })
        assertTrue(ledger.tryAdmit("o/r", "a", "job-1") is AutopilotLedger.Admission.Admitted)
        now = 500L
        assertTrue(ledger.tryAdmit("o/r", "b", "job-2") is AutopilotLedger.Admission.QuotaExceeded)
        now = 1_500L
        assertTrue(ledger.tryAdmit("o/r", "b", "job-2") is AutopilotLedger.Admission.Admitted)
    }

    @Test fun ttlPrunesOldFinishedEntries() {
        var now = 0L
        val ledger = AutopilotLedger(cooldownMs = 10, entryTtlMs = 1_000, clock = { now })
        ledger.tryAdmit("o/r", "a", "job-1")
        ledger.complete("o/r", "a", "job-1")
        assertEquals(1, ledger.snapshot().getInt("totalEntries"))
        now = 2_000L
        assertEquals(1, ledger.sweep())
        assertEquals(0, ledger.snapshot().getInt("totalEntries"))
    }
}
