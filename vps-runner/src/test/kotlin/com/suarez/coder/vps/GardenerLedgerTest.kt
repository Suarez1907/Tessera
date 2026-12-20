package com.suarez.coder.vps

import com.suarez.coder.gardener.GardenerCategory
import com.suarez.coder.gardener.GardenerFinding
import com.suarez.coder.gardener.GardenerRunMode
import com.suarez.coder.gardener.GardenerRunReport
import com.suarez.coder.gardener.GardenerSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GardenerLedgerTest {
    private fun finding(fp: String) =
        GardenerFinding(
            id = "gardener-$fp",
            category = GardenerCategory.STALE_TODO,
            severity = GardenerSeverity.LOW,
            filePath = "A.kt",
            lineNumber = 1,
            title = "TODO",
            evidenceSnippet = "// TODO",
            remediationHint = "fix",
            fingerprint = fp,
            autoFixEligible = true,
        )

    private fun report(
        runId: String,
        fps: List<String>,
    ) = GardenerRunReport(
        runId = runId,
        repo = "o/r",
        baseBranch = "main",
        mode = GardenerRunMode.FULL_OVERNIGHT,
        startedAtMs = 0,
        finishedAtMs = 42,
        scannedFiles = 3,
        findings = fps.map(::finding),
        newFindingCount = fps.size,
        suppressedDuplicateCount = 0,
        summary = "s",
        morningBriefMarkdown = "b",
    )

    @Test fun dedupSuppressesKnownFingerprints() {
        val ledger = GardenerLedger(clock = { 0L })
        val (fresh1, sup1) = ledger.recordRun(report("r1", listOf("fp1", "fp2")))
        assertEquals(2, fresh1.size)
        assertEquals(0, sup1)
        val (fresh2, sup2) = ledger.recordRun(report("r2", listOf("fp2", "fp3")))
        assertEquals(listOf("fp3"), fresh2.map { it.fingerprint })
        assertEquals(1, sup2)
        assertEquals(2, ledger.snapshot().getInt("totalRuns"))
        assertEquals(42L, ledger.snapshot().getLong("lastRunAtMs"))
        assertTrue(ledger.isKnownFingerprint("fp1"))
    }

    @Test fun dedupSuppressesDuplicatesWithinOneRun() {
        val ledger = GardenerLedger(clock = { 0L })
        val (fresh, suppressed) = ledger.recordRun(report("r1", listOf("fp1", "fp1", "fp2")))
        assertEquals(listOf("fp1", "fp2"), fresh.map { it.fingerprint })
        assertEquals(1, suppressed)
        assertEquals(2, ledger.snapshot().getInt("knownFingerprints"))
    }

    @Test fun pauseResumeAndRedLines() {
        val ledger = GardenerLedger(clock = { 0L })
        ledger.pause("hold")
        assertTrue(ledger.isPaused())
        assertEquals("hold", ledger.snapshot().getString("pauseReason"))
        ledger.resume()
        assertFalse(ledger.isPaused())
        assertFalse(ledger.snapshot().getBoolean("allowAutoMerge"))
        assertTrue(ledger.snapshot().getBoolean("blockMain"))
    }

    @Test fun persistenceRoundTripAndCorruptFallback() {
        val dir = Files.createTempDirectory("gardener-ledger-test").toFile()
        val file = File(dir, "ledger.json")
        val first = GardenerLedger(persistenceFile = file, clock = { 0L })
        first.pause("hold")
        first.recordRun(report("r1", listOf("fp1")))
        val second = GardenerLedger(persistenceFile = file, clock = { 0L })
        assertTrue(second.isPaused())
        assertEquals(1, second.snapshot().getInt("totalRuns"))
        assertEquals(1, second.recentReports(10).size)
        assertEquals("r1", second.recentReports(10)[0].runId)
        file.writeText("{not json")
        val third = GardenerLedger(persistenceFile = file, clock = { 0L })
        assertEquals(0, third.snapshot().getInt("totalRuns"))
        dir.deleteRecursively()
    }

    @Test fun reportBoundsKeepLast20() {
        val ledger = GardenerLedger(clock = { 0L })
        repeat(25) { i -> ledger.recordRun(report("r$i", listOf("fp$i"))) }
        assertEquals(20, ledger.recentReports(100).size)
        assertEquals("r24", ledger.recentReports(1)[0].runId)
    }
}
