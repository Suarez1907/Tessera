package com.suarez.coder.vps.critic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.suarez.coder.vps.VpsAdversarialReviewer
import org.junit.Assert.assertEquals

class CriticVerifierContextTest {
    @Test
    fun missingVerifierIsAnExplicitApprovalBlocker() {
        val context = CriticVerifierContext()
        val block = context.renderPromptBlock()
        assertTrue(block.contains("[VERIFIER_EVIDENCE]"))
        assertTrue(block.contains("exitCode=NONE"))
        assertTrue(block.contains("Block approval"))
        assertFalse(context.hasPassingVerification)
    }

    @Test
    fun capturesLatestRunAndTail() {
        val context = CriticVerifierContext(outputTailChars = 30)
        context.capture("gradle", "./gradlew test", "/repo", 1, "0123456789 FAILURE: expected true")
        val failed = context.renderPromptBlock()
        assertTrue(failed.contains("tool=gradle"))
        assertTrue(failed.contains("command=./gradlew test"))
        assertTrue(failed.contains("buildRoot=/repo"))
        assertTrue(failed.contains("exitCode=1"))
        assertTrue(failed.contains("FAILURE: expected true"))
        assertFalse(context.hasPassingVerification)

        context.capture("gradle", "./gradlew test", "/repo", 0, "BUILD SUCCESSFUL")
        assertTrue(context.hasPassingVerification)
        assertTrue(context.renderPromptBlock().contains("exitCode=0"))
        assertTrue(context.renderPromptBlock().contains("BUILD SUCCESSFUL"))
    }

    @Test
    fun pendingBlockDoesNotDemandABlockingFinding() {
        val block = CriticVerifierContext().renderPendingBlock("./gradlew :core:test")
        assertTrue(block.contains("[VERIFIER_EVIDENCE]"))
        assertTrue(block.contains("status=RUNNING_IN_PARALLEL"))
        assertTrue(block.contains("command=./gradlew :core:test"))
        assertFalse(block.contains("exitCode=NONE"))
        assertFalse(block.contains("Block approval"))
    }

    private fun review(vararg issues: String) =
        VpsAdversarialReviewer.Result(VpsAdversarialReviewer.Verdict.FIX_REQUIRED, issues.map { VpsAdversarialReviewer.Finding("HIGH", "a.py", it, "fix") })

    @Test
    fun whatTheJobRanItselfIsEvidenceWhereTheRunnerHasNoBuild() {
        val context = CriticVerifierContext()
        val missing = review("No verifier ran (NO_VERIFIER_RUN_RECORDED).")
        assertEquals("a build that should have run still counts", 1, context.withoutEvidenceFindings(missing).findings.size)

        context.captureOwnChecks(listOf(CriticVerifierContext.OwnCheck("python3 -m pytest -q", passed = true)))
        val block = context.renderPromptBlock()
        assertTrue(block, "exitCode=0 command=python3 -m pytest -q" in block)
        assertFalse(block, "Block approval" in block)
        assertEquals(VpsAdversarialReviewer.Verdict.PASS, context.withoutEvidenceFindings(missing).verdict)
        val both = context.withoutEvidenceFindings(review("exitCode=NONE", "Division by zero."))
        assertEquals(listOf("Division by zero."), both.highOrCritical.map { it.issue })

        context.captureOwnChecks(listOf(CriticVerifierContext.OwnCheck("pytest", passed = false, failures = listOf("test_a: 1 != 2"))))
        assertTrue("test_a: 1 != 2" in context.renderPromptBlock())
        assertEquals(1, context.withoutEvidenceFindings(missing).findings.size)

        context.capture("gradle", "./gradlew test", "/repo", 1, "FAILED")
        assertTrue("a build of the runner comes first", "Block approval" in context.renderPromptBlock())
    }
}
