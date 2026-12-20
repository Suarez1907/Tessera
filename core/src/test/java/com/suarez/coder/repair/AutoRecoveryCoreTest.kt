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
        val red = AutoRecoveryPolicy.diffRedLineDecision("+    allowAutoMerge = true")
        assertEquals(RecoveryVerdict.HARD_STOP, red?.verdict)
        assertTrue(red?.stopReason.orEmpty().contains("KIRMIZI ÇİZGİ"))
        val net = AutoRecoveryPolicy.classifyDecision("UnknownHostException: api.github.com")
        assertEquals(RecoveryVerdict.RECOVERABLE, net.verdict)
    }

    @Test
    fun verificationOutputWordsDoNotHardStop() {
        // Gradle/test output that merely mentions budget limits, applicationId changes or branch main.
        val gradle = """
            > Task :core:test FAILED
            BudgetGuardTest > budget limit exceeded is reported FAILED
            ApplicationIdTest > applicationid changed in release build FAILED
            On branch main, your branch is up to date
        """.trimIndent()
        assertEquals(RecoveryVerdict.RECOVERABLE, AutoRecoveryPolicy.classifyDecision(gradle).verdict)
        assertEquals(
            AutoRecoveryPolicy.Action.FEED_WORKER,
            AutoRecoveryPolicy().onBlocked(gradle).action,
        )
        // The agent's own report outside verification output still stops.
        assertEquals(
            RecoveryVerdict.HARD_STOP,
            AutoRecoveryPolicy.classifyDecision("$gradle\nMimar: allowAutoMerge=true kuralı zorlandı").verdict,
        )
        // A budget overrun in the error text still stops: retrying cannot fix it.
        assertEquals(
            RecoveryVerdict.HARD_STOP,
            AutoRecoveryPolicy.classifyDecision("Bütçe üst sınırı aşıldı: 0.52 USD").verdict,
        )
        // A real red-line in the agent's diff still hard-stops.
        assertEquals(
            RecoveryVerdict.HARD_STOP,
            AutoRecoveryPolicy.diffRedLineDecision("-    applicationId = \"com.a\"\n+    applicationId = \"com.b\" // changed")?.verdict,
        )
        assertEquals(
            RecoveryVerdict.HARD_STOP,
            AutoRecoveryPolicy.diffRedLineDecision("+    budget limit exceeded, stop spending")?.verdict,
        )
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
    @Test
    fun exhaustedRecoveryNamesTheObstacleInsteadOfSayingNoRecoveryWasNeeded() {
        val policy = AutoRecoveryPolicy(maxWorkerRounds = 2, maxArchitectRounds = 1)
        val signal = "Gradle+Cargo başarısız (exit=1)\nerror: 'cargo-fmt' is not installed for the toolchain '1.92.0'"
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(signal).action)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(signal).action)
        assertEquals(AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT, policy.onBlocked(signal).action)

        val stop = policy.onBlocked(signal)

        assertEquals(AutoRecoveryPolicy.Action.STOP_WITH_REPORT, stop.action)
        assertTrue(stop.feedback, stop.feedback.startsWith("Otomatik kurtarma tükendi"))
        assertTrue(stop.feedback, stop.feedback.contains("cargo-fmt' is not installed"))
        assertTrue(stop.feedback, !stop.feedback.contains("kurtarma gerekmedi"))
    }

    private val buildFailure = "Gradle derleme hatası: e: A.kt:1:1 Unresolved reference: x"

    @Test
    fun shrinkingErrorCountIsProgressAndDoesNotExhaustRecovery() {
        val policy = AutoRecoveryPolicy()
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(buildFailure, errorCount = 30).action)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(buildFailure, errorCount = 2).action)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(buildFailure, errorCount = 1).action)
        val afterProgress = policy.onBlocked(buildFailure, errorCount = 1)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, afterProgress.action)
        assertEquals(2, afterProgress.round)
    }

    @Test
    fun identicalBuildFailuresWithoutProgressStillExhaustRecovery() {
        val policy = AutoRecoveryPolicy()
        repeat(6) {
            assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, policy.onBlocked(buildFailure, errorCount = 5).action)
        }
        assertEquals(AutoRecoveryPolicy.Action.ESCALATE_ARCHITECT, policy.onBlocked(buildFailure, errorCount = 5).action)
        val stop = policy.onBlocked(buildFailure, errorCount = 5)
        assertEquals(AutoRecoveryPolicy.Action.STOP_WITH_REPORT, stop.action)
        assertTrue(stop.feedback, stop.feedback.startsWith("Otomatik kurtarma tükendi"))
        assertTrue(stop.feedback, stop.feedback.contains("işçi 6 tur"))
    }

    @Test
    fun newPassingTestResetsExhaustedWorkerRounds() {
        val policy = AutoRecoveryPolicy()
        repeat(6) { policy.onBlocked(buildFailure, passedTests = 0) }
        val afterNewPass = policy.onBlocked(buildFailure, passedTests = 1)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, afterNewPass.action)
        assertEquals(1, afterNewPass.round)
    }

    @Test
    fun changedFailureSignatureResetsExhaustedWorkerRounds() {
        val policy = AutoRecoveryPolicy()
        repeat(6) { policy.onBlocked(buildFailure, errorCount = 5) }
        val other = policy.onBlocked("Gradle derleme hatası: e: B.kt:9:3 Type mismatch: inferred type is Int", errorCount = 5)
        assertEquals(AutoRecoveryPolicy.Action.FEED_WORKER, other.action)
        assertEquals(1, other.round)
    }
}
