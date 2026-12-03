package com.suarez.coder

import com.suarez.coder.orchestrator.RecoveryVerdict
import com.suarez.coder.orchestrator.RedLineCheck
import com.suarez.coder.repair.AutoRecoveryLedger
import com.suarez.coder.repair.AutoRecoveryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Otonom kurtarma: geri besleme, Mimar devri ve gorunur ledger raporu. */
class AutoRecoveryPolicyTest {

    @Test
    fun blockerMessagesAreClassifiedAndFedBack() {
        assertEquals(AutoRecoveryPolicy.Kind.SECRET_SCAN, AutoRecoveryPolicy.classify("SecretScanner: sahte anahtar"))
        assertEquals(AutoRecoveryPolicy.Kind.CROSS_MODEL, AutoRecoveryPolicy.classify("Çapraz-Model Kör Denetim durdurdu"))
        assertEquals(AutoRecoveryPolicy.Kind.SYMBOL_CONTRACT, AutoRecoveryPolicy.classify("Sembol Sözleşmesi commit'i durdurdu"))
        assertEquals(AutoRecoveryPolicy.Kind.BUILD, AutoRecoveryPolicy.classify("derleme hatasi: unresolved reference foo"))
        val d = AutoRecoveryPolicy().onBlocked("derleme hatasi: unresolved reference foo")
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, d.action)
        assertTrue(d.feedback.contains("unresolved reference foo"))
    }

    @Test
    fun workerTwoRoundsThenArchitectThenVisibleReport() {
        val p = AutoRecoveryPolicy()
        val msg = "SymbolContractGuard: sembol sozlesmesi durdurdu"
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, p.onBlocked(msg).action)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, p.onBlocked(msg).action)
        assertEquals(AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT, p.onBlocked(msg).action)
        val stop = p.onBlocked(msg)
        assertEquals(AutoRecoveryPolicy.Action.STOP_WITH_REPORT, stop.action)
        assertTrue(stop.feedback.isNotBlank())
    }

    @Test
    fun resolvedBlockerResetsRoundsAndWritesLedger() {
        val p = AutoRecoveryPolicy()
        val msg = "derleme hatasi: unresolved reference bar"
        assertEquals(1, p.onBlocked(msg).round)
        p.onResolved(msg, "import duzeltildi", "CI yeniden yesil")
        assertEquals(1, p.onBlocked(msg).round)
        assertEquals(1, p.ledger.size)
        val report = p.report()
        assertTrue(report.contains("Ne oldu"))
        assertTrue(report.contains("Nasıl düzelttim"))
        assertTrue(report.contains("Sana etkisi ne"))
        assertTrue(report.contains("import duzeltildi"))
    }

    @Test
    fun ledgerReportFormatAndEmptyCase() {
        val ledger = AutoRecoveryLedger()
        assertTrue(ledger.report().isNotBlank())
        assertEquals(0, ledger.size)
        ledger.record("Sahte anahtar engeli", "anahtar temizlendi", "Commit gonderildi")
        ledger.record("  ", "x", "y")
        assertEquals(1, ledger.size)
        val r = ledger.report()
        assertTrue(r.contains("Ne oldu: Sahte anahtar engeli"))
        assertTrue(r.contains("Nasıl düzelttim: anahtar temizlendi"))
        assertTrue(r.contains("Sana etkisi ne: Commit gonderildi"))
    }

    @Test
    fun unifiedRepairSourceHandlesOrchestratorDecisionsHardStopsAndArchitectNote() {
        val red = AutoRecoveryPolicy.classify("allowAutoMerge=true", RedLineCheck.from("allowAutoMerge=true"))
        assertEquals(RecoveryVerdict.HARD_STOP, red.verdict)

        val net = AutoRecoveryPolicy.classifyDecision("UnknownHostException: api.github.com")
        assertEquals(RecoveryVerdict.RECOVERABLE, net.verdict)

        val ledger = AutoRecoveryLedger()
        assertEquals("", ledger.orchestratorReport())
        ledger.record("t1", 1, net)
        ledger.record("t2", 2, red)
        ledger.noteArchitect("t1")

        assertEquals(1, ledger.hardStops().size)
        assertEquals("t2", ledger.hardStops().single().taskId)
        assertTrue(ledger.orchestratorReport().contains("3. denemede Kilitli Mimar devreye girdi"))
    }
}
