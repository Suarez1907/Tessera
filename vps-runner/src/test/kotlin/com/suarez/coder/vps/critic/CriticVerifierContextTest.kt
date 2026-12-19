package com.suarez.coder.vps.critic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
