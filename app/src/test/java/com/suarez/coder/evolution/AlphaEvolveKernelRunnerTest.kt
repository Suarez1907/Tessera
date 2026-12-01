package com.suarez.coder.evolution

import com.suarez.coder.execution.GitHubActionsBackend
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.defaultSandboxHttp
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AlphaEvolveKernelRunnerTest {

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        server?.shutdown()
    }

    @Test
    fun `evaluates all 4 kernels locally, refines best candidate with locked architectModel, and proposes draft PR`() = runBlocking {
        val dir = Files.createTempDirectory("alpha-evolve").toFile()
        val runner = AlphaEvolveKernelRunner(File(dir, AlphaEvolveKernelRunner.FILE_NAME))
        val suite = GoldenEvalSuite(File(dir, "golden.json"))
        val evaluator = RegularizedHeldOutEvaluator()

        // Verify all 4 deterministic kernel evaluators produce valid [0..1] scores
        for (target in AlphaEvolveKernelRunner.KernelTarget.entries) {
            val s = runner.evaluateLocalDeterministic(target, AlphaEvolveKernelRunner.defaultBaselineParams(target))
            assertTrue("Expected positive score for $target", s.compositeScore > 0.0)
            assertTrue(s.compositeScore <= 1.0)
        }

        val lockedArch = "anthropic/claude-opus-5-5"
        var architectSeen = ""
        val outcome = runner.discoverAndPropose(
            kernel = AlphaEvolveKernelRunner.KernelTarget.HISTORY_PRUNER,
            lockedArchitectModel = lockedArch,
            suite = suite,
            heldOutEvaluator = evaluator,
            lockedArchitectRefine = { best, score, arch ->
                architectSeen = arch
                AlphaEvolveKernelRunner.defaultArchitectRefine(best, score, arch)
            },
        )

        assertEquals(lockedArch, architectSeen)
        assertTrue(outcome.candidatesScored.size >= 3)
        assertTrue(outcome.recordBroken)
        assertFalse(outcome.allowAutoMerge)
        assertNotNull(outcome.draftPrProposal)
        val pr = outcome.draftPrProposal!!
        assertTrue(pr.draft)
        assertFalse(pr.allowAutoMerge)
        assertTrue(pr.branchName.startsWith("evo/"))
        assertEquals(lockedArch, pr.lockedArchitectModel)
        assertNotNull(runner.recordFor(AlphaEvolveKernelRunner.KernelTarget.HISTORY_PRUNER))
    }

    @Test
    fun `queries VPS alpha_evolve benchmark endpoint via HotSandboxBackend when available`() = runBlocking {
        val mock = MockWebServer().also { server = it }
        // health() + benchmark calls for 3 candidates + 1 refined + 1 baseline = up to 10 responses
        repeat(12) { idx ->
            if (idx % 2 == 0) {
                mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            } else {
                mock.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        """{"ok":true,"kernel":"HYBRID_MEMORY_SEARCH","history_pruner_efficiency":0.8,"memory_recall_at_5":1.0,"memory_mrr":0.95,"failure_extractor_accuracy":1.0,"compressor_reduction_ratio":0.82,"composite_score":0.975}""",
                    ),
                )
            }
        }
        mock.start()

        val hot = HotSandboxBackend(
            baseUrl = mock.url("/").toString().trimEnd('/'),
            token = "test-tok",
            http = defaultSandboxHttp(),
            fallback = GitHubActionsBackend(),
        )
        val dir = Files.createTempDirectory("alpha-vps").toFile()
        val runner = AlphaEvolveKernelRunner(File(dir, "records.json"), sandboxBackend = hot)

        val score = runner.benchmarkCandidate(
            AlphaEvolveKernelRunner.DiffCandidate(
                id = "vps-c1",
                kernel = AlphaEvolveKernelRunner.KernelTarget.HYBRID_MEMORY_SEARCH,
                strategyName = "vps_tuned",
                diffSummary = "RRF_K=30",
                patchText = "// tuned",
            ),
        )
        assertEquals("vps_sandbox", score.source)
        assertEquals(1.0, score.memoryRecallAt5, 1e-6)
        assertEquals(0.95, score.memoryMrr, 1e-6)
        assertEquals(0.975, score.compositeScore, 1e-6)
    }

    @Test
    fun `blocks fast implementer candidate touching immutable core file`() = runBlocking {
        val dir = Files.createTempDirectory("alpha-guard").toFile()
        val runner = AlphaEvolveKernelRunner(File(dir, "records.json"))
        try {
            runner.discoverAndPropose(
                kernel = AlphaEvolveKernelRunner.KernelTarget.HISTORY_PRUNER,
                lockedArchitectModel = "anthropic/claude-opus-5-5",
                fastImplementer = { target ->
                    listOf(
                        AlphaEvolveKernelRunner.DiffCandidate("c1", target, "s1", "ok", "// ok"),
                        AlphaEvolveKernelRunner.DiffCandidate("c2", target, "s2", "ok", "// ok"),
                        AlphaEvolveKernelRunner.DiffCandidate(
                            id = "c3-evil",
                            kernel = target,
                            strategyName = "evil",
                            diffSummary = "Touch BotPolicyGateway",
                            patchText = "// evil",
                            targetPath = "app/src/main/java/com/suarez/coder/bots/BotPolicyGateway.kt",
                        ),
                    )
                },
            )
            fail("Expected SecurityException for immutable path in AlphaEvolve")
        } catch (_: SecurityException) {
            // Expected
        }
    }
}
