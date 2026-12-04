package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import com.suarez.coder.data.Provider
import com.suarez.coder.evolution.SpeculativeCheckpointStack
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.MemoryInjector
import com.suarez.coder.repair.SelfHealingLadder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HarnessV5MeshTest {

    @Test
    fun typedHandoffProtocol_roundTripsJsonTracksFailedHypothesesAndForbiddenPaths() {
        val base = HandoffPacket(
            taskId = "t-42",
            goalSummary = "Fix cache invalidation in Agent",
            targetFiles = listOf(TargetRange("app/src/main/java/com/suarez/coder/agent/Agent.kt", 10, 90)),
            interfaceContracts = listOf("fun run(history, ui)"),
            forbiddenPaths = listOf(".github/workflows/build.yml", "secrets/"),
            acceptanceChecks = listOf("testDebugUnitTest"),
        ).withFailedHypothesis("drop snapshots on every step")

        val restored = HandoffPacket.fromJson(base.toJson())
        assertEquals("t-42", restored.taskId)
        assertTrue(restored.isRepeatedHypothesis("drop snapshots on every step"))
        assertFalse(restored.isRepeatedHypothesis("use dirty flag"))
        assertNotNull(restored.checkForbiddenPath(".github/workflows/build.yml"))
        assertNotNull(restored.checkForbiddenPath("secrets/key.json"))
        assertNull(restored.checkForbiddenPath("app/src/main/java/com/suarez/coder/agent/Agent.kt"))
        assertTrue(restored.toCompactPrompt(maxChars = 2_000).contains("Hedef Dosyalar:"))
    }

    @Test
    fun callGraphContextBundler_populatesOneHopCallSitesAndContracts() = runBlocking {
        val graph = RepoDependencyGraph()
        graph.update(
            "app/src/main/java/com/suarez/coder/demo/Service.kt",
            "s1",
            """
            package com.suarez.coder.demo
            class Service {
                fun process(id: String): Boolean = true
            }
            """.trimIndent(),
        )
        graph.update(
            "app/src/main/java/com/suarez/coder/demo/Caller.kt",
            "s2",
            """
            package com.suarez.coder.demo
            import com.suarez.coder.demo.Service
            fun runCheck(svc: Service) {
                svc.process("42")
            }
            """.trimIndent(),
        )

        val bundler = CallGraphContextBundler(graph, SymbolIndexer(graph))
        val bundled = bundler.bundle(
            HandoffPacket(
                taskId = "cg-1",
                goalSummary = "Rename process param",
                targetFiles = listOf(TargetRange("app/src/main/java/com/suarez/coder/demo/Service.kt")),
            ),
            focusSymbols = listOf("process"),
        )
        assertTrue(bundled.interfaceContracts.any { "process" in it })
        assertTrue(bundled.callSiteSnippets.any { "Caller.kt" in it })
    }

    @Test
    fun selfHealingLadder_escalatesToTier2_5MicroConsultBeforeFullTier3() = runBlocking {
        var architectConsults = 0
        var tier3Calls = 0
        val mc = MicroConsultChannel { lockedId, prompt ->
            architectConsults++
            assertEquals("anthropic/claude-opus-4", lockedId)
            assertTrue(prompt.length <= 2_600)
            MicroConsultChannel.ConsultResult(
                resolved = true,
                guidance = "Signature: fun greet(name: String): String",
                lockedArchitectId = lockedId,
                promptChars = prompt.length,
                costUsd = 0.002,
            )
        }
        val ladder = SelfHealingLadder(
            tier2PaidImplementer = { errLog, files ->
                val cur = files.values.first()
                if ("Tier-2.5 MicroConsult" in errLog) {
                    mapOf("A.kt" to "fun greet(name: String): String = \"hi\"") to 0.0005
                } else {
                    mapOf("A.kt" to cur) to 0.0005
                }
            },
            tier3LockedArchitect = { _, _, _ ->
                tier3Calls++
                null to 0.01
            },
            microConsultChannel = mc,
        )

        val res = ladder.heal(
            errorLog = "e: file:///src/A.kt:1:5 Unresolved reference: greet",
            files = mapOf("A.kt" to "fun broken() = Unit"),
            lockedArchitectModelId = "anthropic/claude-opus-4",
            verifyFix = { tx -> tx.edits().any { "fun greet(name: String): String" in (it.after ?: "") } },
        )

        assertTrue(res.resolved)
        assertEquals(SelfHealingLadder.Tier.TIER_2_5_MICRO_CONSULT, res.tier)
        assertEquals(1, architectConsults)
        assertEquals(0, tier3Calls)
    }

    @Test
    fun symbolContractGuard_warnsOnMissingInternalImportAndAcceptsIndexedObject() {
        val graph = RepoDependencyGraph()
        graph.update(
            "app/src/main/java/com/suarez/coder/valid/RealHelper.kt",
            "v1",
            "package com.suarez.coder.valid\nobject RealHelper",
        )
        val guard = SymbolContractGuard(graph)

        val bad = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/demo/Use.kt",
                    null,
                    "package com.suarez.coder.demo\nimport com.suarez.coder.valid.GhostHelper\nclass Use",
                ),
            ),
        )
        assertFalse(bad.blocked)
        assertTrue(bad.warnings.any { "GhostHelper" in it })

        val good = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/demo/Use.kt",
                    null,
                    "package com.suarez.coder.demo\nimport com.suarez.coder.valid.RealHelper\nclass Use",
                ),
            ),
        )
        assertFalse(good.blocked)
        assertTrue(good.warnings.isEmpty())
    }

    @Test
    fun parallelMergeArbitrator_locksMergesDisjointEditsAndDetectsConflicts() = runBlocking {
        val arb = ParallelMergeArbitrator()
        assertTrue(arb.acquire("bot-1", "src/A.kt", 1, 20))
        assertFalse(arb.acquire("bot-2", "src/A.kt", 15, 30))
        assertTrue(arb.acquire("bot-2", "src/A.kt", 40, 60))
        assertEquals("bot-1", arb.ownerOf("src/A.kt"))
        arb.releaseOwner("bot-1")
        assertTrue(arb.acquire("bot-2", "src/A.kt", 1, 20))

        val base = listOf("line1", "line2", "line3", "line4").joinToString("\n")
        val left = listOf("line1_A", "line1_B", "line2", "line3", "line4").joinToString("\n")
        val right = listOf("line1", "line2", "line3", "line4_Z").joinToString("\n")
        val merged = arb.mergeThreeWay("src/A.kt", base, left, right)
        assertTrue(merged.merged)
        assertEquals("line1_A\nline1_B\nline2\nline3\nline4_Z", merged.content)

        val clashL = listOf("line1", "left_mid", "line3", "line4").joinToString("\n")
        val clashR = listOf("line1", "right_mid", "line3", "line4").joinToString("\n")
        val conflict = arb.mergeThreeWay("src/A.kt", base, clashL, clashR)
        assertFalse(conflict.merged)
        assertNotNull(conflict.conflictHunk)

        val mc = MicroConsultChannel { lockedId, _ ->
            MicroConsultChannel.ConsultResult(true, "line2_resolved", lockedId, costUsd = 0.001)
        }
        val guidance = arb.resolveConflictWithArchitect(
            conflict.conflictHunk!!,
            "anthropic/claude-opus-4",
            mc,
            HandoffPacket("m1", "Resolve merge"),
        )
        assertEquals("line2_resolved", guidance)
    }

    @Test
    fun atomicPatchTransaction_rollsBackOnTestDeletionOrCompileFailure() = runBlocking {
        val dir = createTempDirectory("atomic-tx-test").toFile()
        try {
            File(dir, "src").mkdirs()
            File(dir, "src/Foo.kt").writeText("fun ok() = 1")
            val stack = SpeculativeCheckpointStack(repoRoot = dir)
            val graph = RepoDependencyGraph()
            val tx = AtomicPatchTransaction(
                checkpoints = stack,
                symbolGuard = SymbolContractGuard(graph),
                userExplicitTestEdit = false,
                fastCompile = {
                    AtomicPatchTransaction.CompileCheck(
                        ok = false,
                        rawLog = "> Task :app:compileDebugKotlin FAILED\ne: file:///Foo.kt:12:5 Type mismatch",
                    )
                },
            )
            val res = tx.execute(listOf(Triple("src/Foo.kt", "fun ok() = 1", "fun ok() = \"bad\"")))
            assertFalse(res.committed)
            assertTrue(res.rolledBack)
            assertEquals("VpsFastCompile", res.stage)
            assertTrue(res.rootCauseDigest.contains("Type mismatch"))
            assertTrue(res.checkpointId >= 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun confidenceGatedRouter_assignsAllThreeLanesDeterministically() {
        val low = ConfidenceGatedRouter.assess("fix typo in README", listOf("README.md"))
        assertEquals(ConfidenceGatedRouter.Lane.FAST_CHEAP, low.lane)
        assertTrue(low.score <= 35)

        val mid = ConfidenceGatedRouter.assess("refactor helper & migrate", listOf("A.kt", "B.kt", "C.kt", "D.kt"))
        assertEquals(ConfidenceGatedRouter.Lane.MICRO_CONSULT, mid.lane)

        val high = ConfidenceGatedRouter.assess("refactor Agent & ProofCarryingPatchGate", listOf("Agent.kt", "ProofCarryingPatchGate.kt", "A.kt", "B.kt"), oscillationCount = 1)
        assertEquals(ConfidenceGatedRouter.Lane.LOCKED_ARCHITECT_FULL, high.lane)
        assertTrue(high.score >= 71)
        assertTrue(high.requiresBlindDiffVerify)
    }

    @Test
    fun failureRootCauseAndSmartToolCompressor_reduceLogAndLargeFileOutput() {
        val log = """
            Starting Gradle Daemon...
            > Task :app:preBuild UP-TO-DATE
            > Task :app:compileDebugKotlin FAILED
            e: file:///app/src/Demo.kt:42:9 Unresolved reference: missingFn
            FAILURE: Build failed with an exception.
        """.trimIndent()
        val digest = FailureRootCauseExtractor.extract(log)
        assertTrue(digest.lines().size <= 10)
        assertTrue(digest.contains("Unresolved reference"))

        val huge = (1..250).joinToString("\n") { idx ->
            if (idx == 130) "fun targetNeedle(x: Int): Int = x * 2"
            else "    val noiseLine$idx = $idx"
        }
        val compressed = SmartToolOutputCompressor.compressIfLarge("github_read_file", huge, listOf("targetNeedle"))
        assertTrue(compressed.contains("targetNeedle"))
        assertTrue(compressed.lines().size < 120)
    }

    @Test
    fun crossModelDiffVerifier_selectsDifferentFamilyAndParsesVerdicts() {
        assertTrue(CrossModelDiffVerifier.shouldTrigger(listOf("Agent.kt")))
        val writer = ModelRef(Provider.DEEPSEEK, "deepseek-chat")
        val cands = listOf(
            ModelRef(Provider.DEEPSEEK, "deepseek-reasoner"),
            ModelRef(Provider.OPENROUTER, "qwen/qwen3-coder:free"),
            ModelRef(Provider.ANTHROPIC, "claude-opus-4"),
        )
        val picked = CrossModelDiffVerifier.pickReviewerRef(writer, cands)
        assertNotNull(picked)
        assertEquals("qwen/qwen3-coder:free", picked?.model)

        val blocked = CrossModelDiffVerifier.parseVerdict(picked!!.key, "BLOCKER\n- Orphan class LeftoverGate")
        assertTrue(blocked.blocked)
        assertTrue(blocked.fixPrompt.contains("Orphan class LeftoverGate"))

        val passed = CrossModelDiffVerifier.parseVerdict(picked.key, "PASS")
        assertFalse(passed.blocked)
    }

    @Test
    fun crossModelDiffVerifier_enforces32kLimitTruncationNoteAndStdlibRule() {
        assertEquals(32_000, CrossModelDiffVerifier.MAX_DIFF_CHARS)
        val packet = HandoffPacket(
            taskId = "blind-audit-1",
            goalSummary = "Büyük diff denetimi",
            targetFiles = listOf(TargetRange("app/src/main/java/com/suarez/coder/mesh/CrossModelDiffVerifier.kt")),
        )

        // 10.000 karakterlik diff (eski 4.500 sınırının üstünde, yeni 32.000 sınırının altında) kırpılmaz.
        val mediumDiff = "a".repeat(10_000) + "UNIQUE_TAIL_MARKER"
        val mediumPrompt = CrossModelDiffVerifier.buildBlindAuditPrompt(packet, mediumDiff)
        assertTrue(mediumPrompt.contains("UNIQUE_TAIL_MARKER"))
        assertTrue(mediumPrompt.contains(CrossModelDiffVerifier.STDLIB_AUTO_IMPORT_RULE))
        assertFalse(mediumPrompt.contains(CrossModelDiffVerifier.TRUNCATION_NOTE))

        // 32.000 sınırı aşılınca kırpılır ve sonuna kırpma notu eklenir.
        val hugeDiff = "x".repeat(32_000) + "SHOULD_BE_TRUNCATED_MARKER"
        val hugePrompt = CrossModelDiffVerifier.buildBlindAuditPrompt(packet, hugeDiff)
        assertFalse(hugePrompt.contains("SHOULD_BE_TRUNCATED_MARKER"))
        assertTrue(hugePrompt.contains(CrossModelDiffVerifier.TRUNCATION_NOTE))
        assertTrue(hugePrompt.contains(CrossModelDiffVerifier.STDLIB_AUTO_IMPORT_RULE))
    }

    @Test
    fun runwayCostCircuitBreaker_tripsOnlyAfterBudgetAndZeroProgressThreshold() {
        val breaker = RunwayCostCircuitBreaker(budgetUsd = 1.0, budgetRatioThreshold = 0.70, zeroProgressLimit = 2)
        // Progress resets streak
        val d1 = breaker.observeTurn(newPassingTests = 1, resolvedErrors = 0, newlyCompletedFiles = emptyList(), spentUsd = 0.80)
        assertFalse(d1.tripped)
        // 1st zero-progress turn
        val d2 = breaker.observeTurn(newPassingTests = 1, resolvedErrors = 0, newlyCompletedFiles = emptyList(), spentUsd = 0.85)
        assertFalse(d2.tripped)
        // 2nd consecutive zero-progress turn with >=70% budget spent -> trips!
        val d3 = breaker.observeTurn(newPassingTests = 1, resolvedErrors = 0, newlyCompletedFiles = emptyList(), spentUsd = 0.88)
        assertTrue(d3.tripped)
        assertTrue(d3.actions.contains("Kilitli Mimara Devret"))
    }

    @Test
    fun postMortemLessonExtractorAndTrajectoryRecorder_persistOnIo() = runBlocking {
        val dir = createTempDirectory("mesh-test").toFile()
        try {
            val memDir = File(dir, "mem")
            val store = HybridMemoryStore(memDir)
            val saved = PostMortemLessonExtractor.recordIfResolved(
                store = store,
                repoKey = "Suarez1907/coder",
                tierTag = "MicroConsult",
                errorDigest = "Unresolved reference: greet @ A.kt:12",
                fixSummary = "Pass explicit default parameter in greet()",
                relatedFiles = listOf("src/A.kt"),
            )
            assertTrue(saved)
            val recalled = MemoryInjector.recall(store, "Suarez1907/coder", "Unresolved reference greet")
            assertTrue(recalled.isNotEmpty())

            val trajFile = File(dir, "trajectories.jsonl")
            val rec = DeterministicTrajectoryRecorder(trajFile)
            rec.record(DeterministicTrajectoryRecorder.TrajectoryEntry("t1", "Suarez1907/coder", listOf("deepseek", "qwen"), 45, microConsultUsed = true, costBreakerTripped = false, firstPassGreen = true, costUsd = 0.02))
            rec.record(DeterministicTrajectoryRecorder.TrajectoryEntry("t2", "Suarez1907/coder", listOf("deepseek"), 80, microConsultUsed = false, costBreakerTripped = true, firstPassGreen = false, costUsd = 0.06))
            val summary = rec.readSummary()
            assertEquals(2, summary.totalRuns)
            assertEquals(50, summary.firstPassGreenPercent)
            assertEquals(1, summary.microConsultSaves)
            assertEquals(1, summary.circuitBreaks)
        } finally {
            dir.deleteRecursively()
        }
    }
}
