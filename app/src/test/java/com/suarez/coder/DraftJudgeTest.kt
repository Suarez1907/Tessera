package com.suarez.coder

import com.suarez.coder.evolution.DraftDecision
import com.suarez.coder.evolution.DraftItem
import com.suarez.coder.evolution.DraftJudge
import com.suarez.coder.evolution.DraftKind
import com.suarez.coder.evolution.DraftVerdict
import com.suarez.coder.evolution.EvolutionCompleter
import com.suarez.coder.evolution.EvolutionCompletion
import com.suarez.coder.evolution.EvolutionProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DraftJudgeTest {

    @Test
    fun resolveJudgeModelFallsBackToActiveModelWithoutTouchingArchitect() {
        assertEquals("gemini-2.5-pro", DraftJudge.resolveJudgeModel("", "gemini-2.5-pro"))
        assertEquals("gemini-2.5-pro", DraftJudge.resolveJudgeModel("   ", "gemini-2.5-pro"))
        assertEquals("openai/gpt-5", DraftJudge.resolveJudgeModel(" openai/gpt-5 ", "gemini-2.5-pro"))
    }

    @Test
    fun parseDecisionsHandlesPromoteKeepFreeOnlyAndReject() {
        val drafts = listOf(
            DraftItem("r1", DraftKind.RULE, "Always check null before dereferencing"),
            DraftItem("r2", DraftKind.RULE, "Do not hallucinate Kotlin imports"),
            DraftItem("r3", DraftKind.ANTIBODY, "Duplicate rule already in active set"),
        )
        val raw = """
            ```json
            [
              {"id":"r1","verdict":"PROMOTE","reason":"Evrensel mühendislik değişmezi."},
              {"id":"r2","verdict":"KEEP_FREE_ONLY","reason":"Yalnızca küçük modellerde görülür."},
              {"id":"r3","verdict":"REJECT","reason":"Mevcut aktif kuralla tekrar ediyor."}
            ]
            ```
        """.trimIndent()

        val decisions = DraftJudge.parseDecisions(raw, drafts)
        assertEquals(3, decisions.size)
        assertEquals(DraftVerdict.PROMOTE, decisions[0].verdict)
        assertEquals(DraftVerdict.KEEP_FREE_ONLY, decisions[1].verdict)
        assertEquals(DraftVerdict.REJECT, decisions[2].verdict)
    }

    @Test
    fun guardThrowsWhenAttemptingToDeleteProofCarryingPatchGateInvariant() {
        val protectedItem = DraftItem(
            id = "inv-1",
            kind = DraftKind.RULE,
            text = "ProofCarryingPatchGate locked_invariant must verify all patches",
            scope = ".coder/invariants.json",
        )
        val badDecision = DraftDecision(protectedItem, DraftVerdict.REJECT, "Disable invariant check")
        try {
            DraftJudge.requireNotDeletingCoreInvariants(listOf(badDecision))
            fail("Expected IllegalStateException for deleting ProofCarryingPatchGate invariant")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("ProofCarryingPatchGate"))
        }
    }

    @Test
    fun evaluateDraftsProtectsCoreInvariantEvenIfLlmReturnsReject() = runBlocking {
        val drafts = listOf(
            DraftItem("inv-core", DraftKind.RULE, "ProofCarryingPatchGate core_invariant check"),
            DraftItem("d-normal", DraftKind.RULE, "Always format imports alphabetically"),
        )
        val fakeCompleter = EvolutionCompleter { _, _, _ ->
            EvolutionCompletion(
                text = """[
                    {"id":"inv-core","verdict":"REJECT","reason":"Try to remove"},
                    {"id":"d-normal","verdict":"KEEP_FREE_ONLY","reason":"Style preference"}
                ]""",
                costUsd = 0.001,
                modelId = "test-judge",
                provider = EvolutionProvider.OPENROUTER,
            )
        }
        val report = DraftJudge.evaluateDrafts(drafts, emptyList(), "test-judge", fakeCompleter)
        assertEquals(1, report.promoted)
        assertEquals(1, report.keptFreeOnly)
        assertEquals(0, report.rejected)
        assertEquals(DraftVerdict.PROMOTE, report.decisions.first { it.item.id == "inv-core" }.verdict)
    }
}
