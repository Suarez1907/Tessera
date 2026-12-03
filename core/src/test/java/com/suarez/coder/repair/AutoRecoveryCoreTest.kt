package com.suarez.coder.repair

import com.suarez.coder.harness.StagedTransaction
import com.suarez.coder.orchestrator.RecoveryVerdict
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Saf JVM onarım sözleşmesi: kırmızı çizgi HARD_STOP, ProofCarryingPatchGate asla atlanmaz. */
class AutoRecoveryCoreTest {

    @Test
    fun redLineHardStopsWhileNetworkIsRecoverable() {
        val red = AutoRecoveryPolicy.classifyDecision("allowAutoMerge=true")
        assertEquals(RecoveryVerdict.HARD_STOP, red.verdict)
        assertTrue(red.stopReason.orEmpty().contains("KIRMIZI ÇİZGİ"))
        val net = AutoRecoveryPolicy.classifyDecision("UnknownHostException: api.github.com")
        assertEquals(RecoveryVerdict.RECOVERABLE, net.verdict)
    }

    @Test
    fun proofGateBlocksForbiddenTokenWithoutOverride() {
        val inv = InvariantMiner.Invariant(
            id = "behav_no_evo_automerge",
            category = InvariantMiner.Category.BEHAVIORAL,
            description = "Öz-evrim PR'ları otomatik merge edilemez.",
            targetPathPattern = "evolution/",
            forbiddenToken = "autoMergeEvolutionPr = true",
        )
        val tx = StagedTransaction()
        tx.stage("evolution/X.kt", "val a = 1", "autoMergeEvolutionPr = true")
        val proof = ProofCarryingPatchGate.verify(tx, listOf(inv))
        assertTrue(proof.blocked)
        assertTrue(proof.blockMessage().contains("Değişmez Kapısı"))
    }
}
