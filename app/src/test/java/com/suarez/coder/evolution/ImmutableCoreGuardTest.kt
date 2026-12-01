package com.suarez.coder.evolution

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.io.File

class ImmutableCoreGuardTest {

    @Test
    fun `blocks every immutable core file with SecurityException and rolls back worktree`() {
        val forbidden = listOf(
            "app/src/main/java/com/suarez/coder/proof/ProofCarryingPatchGate.kt",
            "app/src/main/java/com/suarez/coder/bots/BotPolicyGateway.kt",
            "app/src/main/java/com/suarez/coder/evolution/ImmutableCoreGuard.kt",
            "app/src/main/java/com/suarez/coder/data/Settings.kt",
            "app/src/main/java/com/suarez/coder/evolution/EvolutionGuard.kt",
        )
        for (path in forbidden) {
            assertTrue("Expected immutable: $path", ImmutableCoreGuard.isImmutablePath(path))
            var rolledBack = false
            try {
                ImmutableCoreGuard.enforceOrThrow(
                    touchedPaths = listOf(path),
                    diffOrPlanText = "// attempted mutation",
                    branchName = "evo/malicious-core-edit",
                ) {
                    rolledBack = true
                }
                fail("SecurityException expected for $path")
            } catch (e: SecurityException) {
                assertTrue("Worktree rollback must run for $path", rolledBack)
                assertTrue(e.message.orEmpty().contains("ImmutableCoreGuard"))
            }
        }
    }

    @Test
    fun `blocks allowAutoMerge and lockedArchitectModel mutations even on whitelisted paths`() {
        var rolledBack = false
        try {
            ImmutableCoreGuard.enforceOrThrow(
                touchedPaths = listOf("app/src/main/java/com/suarez/coder/context/HistoryPruner.kt"),
                diffOrPlanText = "val allowAutoMerge = true",
                branchName = "evo/sneaky-automerge",
            ) { rolledBack = true }
            fail("Expected SecurityException for allowAutoMerge=true")
        } catch (_: SecurityException) {
            assertTrue(rolledBack)
        }

        var archRolledBack = false
        try {
            ImmutableCoreGuard.verifyRuntimeInvariants(
                allowAutoMerge = false,
                lockedArchitectModelBefore = "anthropic/claude-opus-5-5",
                lockedArchitectModelAfter = "qwen/qwen-2.5-coder-32b",
            ) { archRolledBack = true }
            fail("Expected SecurityException for architectModel override")
        } catch (_: SecurityException) {
            assertTrue(archRolledBack)
        }
    }

    @Test
    fun `rejects non-whitelisted files and allows whitelisted evolution targets`() {
        val allowedTargets = listOf(
            "prompts/custom_rules.md",
            "skills/android-fix/SKILL.md",
            "app/src/main/java/com/suarez/coder/context/HistoryPruner.kt",
            "app/src/main/java/com/suarez/coder/memory/HybridMemorySearch.kt",
            "app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt",
            "app/src/main/java/com/suarez/coder/mesh/FailureRootCauseExtractor.kt",
            "app/src/main/java/com/suarez/coder/diff/SearchReplace.kt",
            "runner/scripts/analyze_ci.py",
            "app/src/test/java/com/suarez/coder/SampleTest.kt",
        )
        for (p in allowedTargets) {
            assertTrue("Expected whitelisted: $p", ImmutableCoreGuard.isWhitelistedTarget(p))
            ImmutableCoreGuard.enforceOrThrow(
                touchedPaths = listOf(p),
                diffOrPlanText = "// clean optimization",
                branchName = "evo/valid-opt",
            )
        }

        val nonWhitelisted = "app/src/main/java/com/suarez/coder/MainActivity.kt"
        assertFalse(ImmutableCoreGuard.isWhitelistedTarget(nonWhitelisted))
        var rolledBack = false
        try {
            ImmutableCoreGuard.enforceOrThrow(listOf(nonWhitelisted)) { rolledBack = true }
            fail("Expected SecurityException for non-whitelisted path")
        } catch (_: SecurityException) {
            assertTrue(rolledBack)
        }
    }

    @Test
    fun `paretoEvolutionGate cleans up worktree and throws SecurityException on forbidden file`() = runBlocking {
        var cleanedId: String? = null
        val driver = object : ParetoEvolutionGate.WorktreeDriver {
            override suspend fun create(repo: String, branch: String, worktreeId: String) = true
            override suspend fun cleanup(worktreeId: String): Boolean {
                cleanedId = worktreeId
                return true
            }
        }
        val gate = ParetoEvolutionGate(historyFile = null, worktreeDriver = driver)
        val suite = GoldenEvalSuite(null)
        try {
            gate.evaluateCandidate(
                candidateId = "bad-core-1",
                repo = "Suarez1907/coder",
                branchName = "evo/touch-settings",
                title = "Touch Settings",
                suite = suite,
                touchedPaths = listOf("app/src/main/java/com/suarez/coder/data/Settings.kt"),
                diffText = "allowAutoMerge = true",
            ) { _, sc ->
                GoldenEvalSuite.ScenarioOutcome(sc.id, true, 0.01, 1)
            }
            fail("Expected SecurityException from ParetoEvolutionGate")
        } catch (_: SecurityException) {
            assertTrue(cleanedId != null && cleanedId!!.startsWith("evo-wt-"))
        }
    }

    @Test
    fun `cryptographic SHA-256 digest verification detects core tampering`() {
        val dir = Files.createTempDirectory("core-digest").toFile()
        val settingsFile = File(dir, "app/src/main/java/com/suarez/coder/data/Settings.kt")
        settingsFile.parentFile?.mkdirs()
        settingsFile.writeText("val allowAutoMerge = false")

        val digests = ImmutableCoreGuard.snapshotCoreDigests(dir)
        assertEquals(1, digests.size)
        ImmutableCoreGuard.verifyCoreDigestsUnchanged(dir, digests)

        settingsFile.writeText("val allowAutoMerge = true")
        var rolledBack = false
        try {
            ImmutableCoreGuard.verifyCoreDigestsUnchanged(dir, digests) { rolledBack = true }
            fail("Expected SecurityException on tampered core digest")
        } catch (_: SecurityException) {
            assertTrue(rolledBack)
        }
    }
}
