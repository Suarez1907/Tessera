package com.suarez.coder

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
        assertEquals(AutoRecoveryPolicy.Kind.CROSS_MODEL, AutoRecoveryPolicy.classify("Capraz-Model Kor Denetim durdurdu"))
        assertEquals(AutoRecoveryPolicy.Kind.SYMBOL_CONTRACT, AutoRecoveryPolicy.classify("Sembol Sozlesmesi commit'i durdurdu"))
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
        assertTrue(report.contains("Nasil duzelttim"))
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
        assertTrue(r.contains("Nasil duzelttim: anahtar temizlendi"))
        assertTrue(r.contains("Sana etkisi ne: Commit gonderildi"))
    }
}
