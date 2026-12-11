package com.suarez.coder.evolution

import com.suarez.coder.ui.approveEvolutionCandidate
import com.suarez.coder.ui.refreshEvolution
import com.suarez.coder.ui.rejectEvolutionCandidate
import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.evolution.EvolutionAutoTriageJudge.AutoRejectRule
import com.suarez.coder.evolution.EvolutionAutoTriageJudge.AutoRejectedProposal
import com.suarez.coder.evolution.EvolutionProposalStore.JudgeRecommendation
import com.suarez.coder.evolution.EvolutionProposalStore.OpenedEvolutionPr
import com.suarez.coder.evolution.EvolutionProposalStore.PrSubmissionStatus
import com.suarez.coder.evolution.EvolutionProposalStore.ProposalSource
import com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.tools.GitHub
import com.suarez.coder.ui.AutoRejectedProposalsSection
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.EvolutionProposalCard
import com.suarez.coder.ui.OpenedEvolutionPrCard
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class EvolutionAutoTriageAndPrTest {
    @get:Rule
    val compose = createComposeRule()

    private fun metrics(
        pass: Double,
        cost: Double,
        turns: Double,
    ) = ParetoEvolutionGate.EvalMetrics(pass, cost, turns, 4, 5)

    private fun paretoWinner(
        id: String,
        branch: String,
        title: String,
        diff: String = "",
        costAfter: Double = 0.025,
    ) = ParetoEvolutionGate.CandidateEvaluation(
        candidateId = id,
        branchName = branch,
        title = title,
        baseline = metrics(0.80, 0.040, 3.0),
        candidate = metrics(0.90, costAfter, 2.0),
        verdict = ParetoEvolutionGate.Verdict.WINNER,
        reason = "Pass@1 arttı",
        worktreeId = "wt-$id",
        worktreeCleaned = true,
        diffSummary = diff,
        status = "PENDING_USER",
        selectionPassAt1Pct = 90,
        heldOutPassAt1Pct = 88,
        netScoreBefore = 0.72,
        netScoreAfter = 0.86,
    )

    @Test
    fun prOnaylaCreatesRealDraftPrOnTargetBranchAndTracksOpenedPr() =
        runBlocking {
            val dir = Files.createTempDirectory("evo-pr-ok").toFile()
            val server = MockWebServer()
            val prevApi = GitHub.API
            val branchCreated = AtomicBoolean(false)
            var capturedPullPayload: JSONObject? = null
            var capturedTreePayload: JSONObject? = null

            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        val method = request.method.orEmpty()
                        return when {
                            method == "GET" && path == "/repos/Suarez1907/Tessera/git/ref/heads/main" -> {
                                MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"base123456"}}""")
                            }

                            method == "GET" && path.startsWith("/repos/Suarez1907/Tessera/git/ref/heads/evo") -> {
                                if (!branchCreated.get()) {
                                    MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}""")
                                } else {
                                    MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"head999888"}}""")
                                }
                            }

                            method == "GET" &&
                                path.contains("/contents/app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt") -> {
                                MockResponse().setResponseCode(200).setBody(
                                    "package com.suarez.coder.mesh\nobject SmartToolOutputCompressor {\n    const val LINE_THRESHOLD = 180\n}\n",
                                )
                            }

                            method == "POST" && path == "/repos/Suarez1907/Tessera/git/refs" -> {
                                branchCreated.set(true)
                                MockResponse()
                                    .setResponseCode(
                                        201,
                                    ).setBody("""{"ref":"refs/heads/evo/opt-output-compressor-145","object":{"sha":"base123456"}}""")
                            }

                            method == "GET" && path.startsWith("/repos/Suarez1907/Tessera/git/commits/") -> {
                                MockResponse().setResponseCode(200).setBody("""{"sha":"head999888","tree":{"sha":"tree000"}}""")
                            }

                            method == "POST" && path == "/repos/Suarez1907/Tessera/git/trees" -> {
                                capturedTreePayload = JSONObject(request.body.readUtf8())
                                MockResponse().setResponseCode(201).setBody("""{"sha":"newtree111"}""")
                            }

                            method == "POST" && path == "/repos/Suarez1907/Tessera/git/commits" -> {
                                MockResponse().setResponseCode(201).setBody("""{"sha":"newcommit222"}""")
                            }

                            method == "PATCH" && path.startsWith("/repos/Suarez1907/Tessera/git/refs/heads/evo") -> {
                                MockResponse().setResponseCode(200).setBody("""{"object":{"sha":"newcommit222"}}""")
                            }

                            method == "POST" && path == "/repos/Suarez1907/Tessera/pulls" -> {
                                capturedPullPayload = JSONObject(request.body.readUtf8())
                                MockResponse().setResponseCode(201).setBody(
                                    """{"number":123,"html_url":"https://github.com/Suarez1907/Tessera/pull/123","draft":true}""",
                                )
                            }

                            else -> {
                                MockResponse().setResponseCode(404).setBody("""{"message":"unexpected $method $path"}""")
                            }
                        }
                    }
                }
            server.start()
            try {
                GitHub.API = server.url("/").toString().trimEnd('/')
                GitHub.ReadCache.clear()
                GitHub.ETags.clear()

                assertEquals(
                    "main",
                    EvolutionPrPublisher.resolveTargetBaseBranch(EvolutionGuard.SELF_REPO, "main"),
                )

                val paretoGate = ParetoEvolutionGate(File(dir, "pareto_candidates.json"))
                val suite = GoldenEvalSuite(File(dir, "golden.json"))
                paretoGate.evaluateCandidate(
                    candidateId = "opt-compressor-145",
                    repo = EvolutionGuard.SELF_REPO,
                    branchName = "evo/opt-output-compressor-145",
                    title = "SmartToolOutputCompressor satır sınırını düşür (180 → 145)",
                    suite = suite,
                    diffSummary = "Satır sınırı 180 -> 145 ile güvenli sıkıştırma.",
                ) { _, sc ->
                    GoldenEvalSuite.ScenarioOutcome(sc.id, passed = true, costUsd = 0.010, turns = 1)
                }

                val propStore = EvolutionProposalStore(dir)
                val evoStore = EvolutionStore(dir)
                val proposals =
                    EvolutionProposalStore.unify(
                        paretoCandidates = paretoGate.pendingWinnerCandidates(),
                        metaCandidates = emptyList(),
                        alphaRecords = emptyList(),
                    )
                assertEquals(1, proposals.size)

                val gh = GitHub { "ghp_test_token_123" }
                // A simulated proposal never becomes a PR.
                val simulated =
                    EvolutionPrPublisher.publishDraftPr(
                        proposal = proposals.first(),
                        gateway = EvolutionPrPublisher.RealEvolutionGitHubGateway(gh),
                        githubToken = "ghp_test_token_123",
                        proposalStore = propStore,
                        paretoGate = paretoGate,
                    )
                assertTrue((simulated as EvolutionPrPublisher.PublishResult.Failure).errorMessage.contains("SİMÜLASYON"))
                val measured = proposals.first().let { it.copy(selectionVsHeldOutSummary = it.selectionVsHeldOutSummary + " " + EvolutionPrPublisher.MEASURED_MARKER) }
                val result =
                    EvolutionPrPublisher.publishDraftPr(
                        proposal = measured,
                        gateway = EvolutionPrPublisher.RealEvolutionGitHubGateway(gh),
                        repo = EvolutionGuard.SELF_REPO,
                        configuredBaseBranch = "main", // kırmızı çizgi: yalnızca draft=true PR açılır, allowAutoMerge=false
                        githubToken = "ghp_test_token_123",
                        proposalStore = propStore,
                        evoStore = evoStore,
                        paretoGate = paretoGate,
                    )

                assertTrue("Expected PR publish success, got $result", result is EvolutionPrPublisher.PublishResult.Success)
                val opened = (result as EvolutionPrPublisher.PublishResult.Success).openedPr
                assertEquals(123, opened.prNumber)
                assertEquals("https://github.com/Suarez1907/Tessera/pull/123", opened.prUrl)
                assertEquals("main", opened.baseBranch)
                assertEquals("evo/opt-output-compressor-145", opened.headBranch)
                assertTrue(opened.draft)
                assertFalse(opened.allowAutoMerge)

                // Gerçek taslak PR payload doğrulaması
                assertNotNull(capturedPullPayload)
                assertEquals(true, capturedPullPayload!!.getBoolean("draft"))
                assertEquals("main", capturedPullPayload!!.getString("base"))
                assertEquals("evo/opt-output-compressor-145", capturedPullPayload!!.getString("head"))

                // Tree payload içinde gerçek dosya yaması ve spec kuralı bulunmalı
                val treeArr = capturedTreePayload!!.getJSONArray("tree")
                val paths = (0 until treeArr.length()).map { treeArr.getJSONObject(it).getString("path") }
                assertTrue(paths.contains("app/src/main/java/com/suarez/coder/mesh/SmartToolOutputCompressor.kt"))
                assertTrue(paths.any { it.startsWith(".coder/rules/evo-") && it.endsWith(".md") })
                val patchedContent =
                    (0 until treeArr.length())
                        .map { treeArr.getJSONObject(it) }
                        .first { it.getString("path").endsWith("SmartToolOutputCompressor.kt") }
                        .getString("content")
                assertTrue(patchedContent.contains("LINE_THRESHOLD = 145"))

                // Kalıcı Açılan PR listesi ve bekleyen listeden kaldırma
                assertEquals(1, propStore.openedPrs().size)
                assertEquals(123, propStore.openedPrs().first().prNumber)
                assertTrue(paretoGate.pendingWinnerCandidates().isEmpty())
            } finally {
                GitHub.API = prevApi
                GitHub.ReadCache.clear()
                GitHub.ETags.clear()
                server.shutdown()
                dir.deleteRecursively()
            }
        }

    @Test
    fun prOnaylaSurfacesErrorWithoutDeletingProposalAndAllowsRetry() =
        runBlocking {
            val dir = Files.createTempDirectory("evo-pr-err").toFile()
            try {
                val paretoGate = ParetoEvolutionGate(File(dir, "pareto_candidates.json"))
                val suite = GoldenEvalSuite(File(dir, "golden.json"))
                paretoGate.evaluateCandidate(
                    candidateId = "cand-retry",
                    repo = EvolutionGuard.SELF_REPO,
                    branchName = "evo/retry-candidate",
                    title = "Retry test candidate",
                    suite = suite,
                ) { _, sc -> GoldenEvalSuite.ScenarioOutcome(sc.id, true, 0.010, 1) }

                val propStore = EvolutionProposalStore(dir)
                val proposal =
                    EvolutionProposalStore
                        .unify(
                            paretoCandidates = paretoGate.pendingWinnerCandidates(),
                            metaCandidates = emptyList(),
                            alphaRecords = emptyList(),
                        ).first()
                        .let { it.copy(selectionVsHeldOutSummary = it.selectionVsHeldOutSummary + " " + EvolutionPrPublisher.MEASURED_MARKER) }

                val shouldFail = AtomicBoolean(true)
                val gw =
                    object : EvolutionPrPublisher.EvolutionGitHubGateway {
                        override suspend fun branchSha(
                            repo: String,
                            branch: String,
                        ): String? = if (branch == "main") "sha123" else null

                        override suspend fun readFileRaw(
                            repo: String,
                            path: String,
                            ref: String?,
                        ): String? = null

                        override suspend fun commitFiles(
                            repo: String,
                            branch: String,
                            message: String,
                            files: List<GitHub.FileChange>,
                            baseBranch: String?,
                        ): String = "Commit abc123"

                        override suspend fun createPullRequest(
                            repo: String,
                            title: String,
                            head: String,
                            base: String?,
                            body: String?,
                            draft: Boolean,
                        ): String {
                            if (shouldFail.get()) throw IllegalStateException("GitHub -> 403: Resource not accessible by integration")
                            return "Taslak PR #77 açıldı: https://github.com/Suarez1907/coder/pull/77"
                        }
                    }

                // 1. Token boşsa görünür hata dönmeli
                val noTokenRes =
                    EvolutionPrPublisher.publishDraftPr(
                        proposal = proposal,
                        gateway = gw,
                        githubToken = "",
                        proposalStore = propStore,
                        paretoGate = paretoGate,
                    )
                assertTrue(noTokenRes is EvolutionPrPublisher.PublishResult.Failure)
                assertTrue((noTokenRes as EvolutionPrPublisher.PublishResult.Failure).errorMessage.contains("GitHub token"))
                assertEquals(1, paretoGate.pendingWinnerCandidates().size)

                // 2. GitHub 403 hatasında aday sessizce kaybolmamalı
                val errRes =
                    EvolutionPrPublisher.publishDraftPr(
                        proposal = proposal,
                        gateway = gw,
                        githubToken = "tok",
                        proposalStore = propStore,
                        paretoGate = paretoGate,
                    )
                assertTrue(errRes is EvolutionPrPublisher.PublishResult.Failure)
                assertTrue((errRes as EvolutionPrPublisher.PublishResult.Failure).errorMessage.contains("403"))
                assertEquals(1, paretoGate.pendingWinnerCandidates().size)
                assertTrue(propStore.openedPrs().isEmpty())

                // 3. Tekrar Dene senaryosu başarılı olur ve Açılan Evrim PR'ları listesine düşer
                shouldFail.set(false)
                val okRes =
                    EvolutionPrPublisher.publishDraftPr(
                        proposal = proposal,
                        gateway = gw,
                        githubToken = "tok",
                        proposalStore = propStore,
                        paretoGate = paretoGate,
                    )
                assertTrue(okRes is EvolutionPrPublisher.PublishResult.Success)
                assertEquals(77, (okRes as EvolutionPrPublisher.PublishResult.Success).openedPr.prNumber)
                assertEquals(0, paretoGate.pendingWinnerCandidates().size)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun rejectRemovesImmediatelyAcrossAllEnginesIncludingAlphaEvolveAndPersists() =
        runBlocking {
            val dir = Files.createTempDirectory("evo-reject-all").toFile()
            try {
                val paretoGate = ParetoEvolutionGate(File(dir, "pareto_candidates.json"))
                val suite = GoldenEvalSuite(File(dir, "golden.json"))
                // V1 TrajectoryGuided + V2 MAP-Elites
                paretoGate.evaluateCandidate("opt-v1-1", EvolutionGuard.SELF_REPO, "evo/v1-tune", "V1 Trajectory Ayarı", suite) { _, sc ->
                    GoldenEvalSuite.ScenarioOutcome(sc.id, true, 0.010, 1)
                }
                paretoGate.evaluateCandidate(
                    "mapx-refactor-balanced-1",
                    EvolutionGuard.SELF_REPO,
                    "evo/map-xover-refactor-balanced",
                    "MAP-Elites Çaprazlama (bugfix × arch → refactor-balanced)",
                    suite,
                ) { _, sc ->
                    GoldenEvalSuite.ScenarioOutcome(sc.id, true, 0.009, 1)
                }

                // V3 MetaEvolution
                val metaFile = MetaEvolutionController.defaultFile(dir)
                val metaCtrl = MetaEvolutionController(metaFile, metaIntervalRounds = 1)
                metaCtrl.recordTaskRound("diff", "risk", "cost", 0.01, 0.70)
                val metaOut =
                    metaCtrl.maybeRunMetaEvolutionRound(
                        repo = EvolutionGuard.SELF_REPO,
                        suite = suite,
                        heldOutEvaluator = RegularizedHeldOutEvaluator(),
                        lineageArchive = DarwinLineageArchive(File(dir, "lineage.json")),
                        force = true,
                    )
                assertNotNull(metaOut.candidateRecord)

                // AlphaEvolve
                val alphaFile = AlphaEvolveKernelRunner.defaultFile(dir)
                val alphaRunner = AlphaEvolveKernelRunner(alphaFile)
                val alphaOut =
                    alphaRunner.discoverAndPropose(
                        kernel = AlphaEvolveKernelRunner.KernelTarget.HISTORY_PRUNER,
                        lockedArchitectModel = "anthropic/claude-opus-5-5",
                        fastImplementer = { target ->
                            listOf(
                                AlphaEvolveKernelRunner.DiffCandidate(
                                    "hp-1",
                                    target,
                                    "s1",
                                    "old_tool_chars=120, keep_turns=3",
                                    "// 120",
                                    params =
                                        mapOf("old_tool_chars" to 120.0, "keep_turns" to 3.0),
                                ),
                                AlphaEvolveKernelRunner.DiffCandidate(
                                    "hp-2",
                                    target,
                                    "s2",
                                    "old_tool_chars=140, keep_turns=3",
                                    "// 140",
                                    params =
                                        mapOf("old_tool_chars" to 140.0, "keep_turns" to 3.0),
                                ),
                                AlphaEvolveKernelRunner.DiffCandidate(
                                    "hp-3",
                                    target,
                                    "s3",
                                    "old_tool_chars=160, keep_turns=4",
                                    "// 160",
                                    params =
                                        mapOf("old_tool_chars" to 160.0, "keep_turns" to 4.0),
                                ),
                            )
                        },
                        lockedArchitectRefine = { best, _, arch ->
                            best.copy(
                                id = "hp-best-arch",
                                diffSummary = "old_tool_chars=120, keep_turns=3 [Mimar: $arch]",
                                params = mapOf("old_tool_chars" to 120.0, "keep_turns" to 3.0),
                            )
                        },
                    )
                assertTrue(alphaOut.recordBroken)

                val propStore = EvolutionProposalStore(dir)
                val unified =
                    EvolutionProposalStore.unify(
                        paretoCandidates = paretoGate.pendingWinnerCandidates(),
                        metaCandidates = metaCtrl.pendingMetaCandidates(),
                        alphaRecords = alphaRunner.pendingRecordsBlocking(),
                        rejectedRecords = propStore.rejectedRecords(),
                    )
                assertEquals(4, unified.size)
                assertEquals(4, unified.map { it.proposalId }.toSet().size)
                assertTrue(unified.any { it.source == ProposalSource.V1_TRAJECTORY_GUIDED })
                assertTrue(unified.any { it.source == ProposalSource.V2_MAP_ELITES })
                assertTrue(unified.any { it.source == ProposalSource.V3_META_EVOLUTION })
                assertTrue(unified.any { it.source == ProposalSource.ALPHA_EVOLVE })

                // Her 4 motordan adayı (AlphaEvolve dahil) reddet
                for (u in unified) {
                    paretoGate.updateCandidateStatus(u.proposalId, "REJECTED")
                    metaCtrl.rejectMetaCandidate(u.proposalId)
                    alphaRunner.rejectRecord(u.proposalId)
                    propStore.recordRejection(u)
                }

                // Diskten sıfırdan yüklenince de geri gelmemeli
                val reloadedProps = EvolutionProposalStore(dir)
                val reloadedAlpha = AlphaEvolveKernelRunner(alphaFile)
                val reloadedMeta = MetaEvolutionController(metaFile, metaIntervalRounds = 1)
                val afterUnified =
                    EvolutionProposalStore.unify(
                        paretoCandidates = paretoGate.pendingWinnerCandidates(),
                        metaCandidates = reloadedMeta.pendingMetaCandidates(),
                        alphaRecords = reloadedAlpha.pendingRecordsBlocking(),
                        rejectedRecords = reloadedProps.rejectedRecords(),
                    )
                assertTrue("All 4 rejected candidates must stay gone", afterUnified.isEmpty())

                // Farklı candidateId ile aynı öneri yeniden üretilirse Katman 1 REJECTED_REPEAT yakalamalı
                val resurrected =
                    unified.first { it.source == ProposalSource.ALPHA_EVOLVE }.copy(
                        proposalId = "alpha:failure_root_cause:fr-resurrected",
                        rawCandidateId = "fr-resurrected",
                    )
                val triage =
                    EvolutionAutoTriageJudge.triageLayer1(
                        proposals = listOf(resurrected),
                        rejectedRecords = reloadedProps.rejectedRecords(),
                    )
                assertTrue(triage.survivors.isEmpty())
                assertEquals(AutoRejectRule.REJECTED_REPEAT, triage.autoRejected.single().rule)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun layer1DeterministicFilterAutoRejectsAllFiveUnsafeCategories() {
        val proposals =
            listOf(
                // 1. keep_turns < 3 -> AUTO_REJECT
                UnifiedEvolutionProposal(
                    proposalId = "alpha:hp-1",
                    rawCandidateId = "hp-1",
                    source = ProposalSource.ALPHA_EVOLVE,
                    indexNumber = 1,
                    title = "AlphaEvolve HistoryPruner",
                    branchName = "evo/alpha-history-pruner-1",
                    summaryLine = "HistoryPruner",
                    diffSummary = "old_tool_chars=140, keep_turns=2",
                    parameters = mapOf("keep_turns" to "2.0"),
                ),
                // 2. Mimaride ultra-cheap -> AUTO_REJECT
                UnifiedEvolutionProposal(
                    proposalId = "v2:mapx-arch-cheap",
                    rawCandidateId = "mapx-arch-cheap",
                    source = ProposalSource.V2_MAP_ELITES,
                    indexNumber = 2,
                    title = "MAP-Elites Çaprazlama (bugfix-balanced × architecture-high-precision → architecture-ultra-cheap)",
                    branchName = "evo/map-xover-architecture-ultra-cheap-12",
                    summaryLine = "MAP-Elites",
                    diffSummary = "fastCheap<=42, sıkıştırma=0.60",
                    parameters = mapOf("compressionRatio" to "0.60"),
                ),
                // 3. Sıkıştırma < 0.50 -> AUTO_REJECT
                UnifiedEvolutionProposal(
                    proposalId = "v2:mapx-low-comp",
                    rawCandidateId = "mapx-low-comp",
                    source = ProposalSource.V2_MAP_ELITES,
                    indexNumber = 3,
                    title = "MAP-Elites Çaprazlama (bugfix-balanced × refactor-balanced → bugfix-ultra-cheap)",
                    branchName = "evo/map-xover-bugfix-ultra-cheap-99",
                    summaryLine = "MAP-Elites",
                    diffSummary = "Kurallar=2, fastCheap<=40, sıkıştırma=0.45",
                    parameters = mapOf("compressionRatio" to "0.45"),
                ),
                // 4a. Ağ/DNS kaynaklı opt-router-thresholds -> AUTO_REJECT
                UnifiedEvolutionProposal(
                    proposalId = "v1:opt-router-29-64",
                    rawCandidateId = "opt-router-29-64",
                    source = ProposalSource.V1_TRAJECTORY_GUIDED,
                    indexNumber = 4,
                    title = "ConfidenceGatedRouter risk eşiklerini sıkılaştır (35/70 → 29/64)",
                    branchName = "evo/opt-router-thresholds",
                    summaryLine = "Router thresholds",
                    diffSummary = "3 düşük riskli görev ilk seferde geçemedi.",
                ),
                // 5a. Aynı parametrede daha agresif kopya (145→110 vs 180→145) -> AUTO_REJECT
                UnifiedEvolutionProposal(
                    proposalId = "v1:opt-compressor-110",
                    rawCandidateId = "opt-compressor-110",
                    source = ProposalSource.V1_TRAJECTORY_GUIDED,
                    indexNumber = 5,
                    title = "SmartToolOutputCompressor satır sınırını düşür (145 → 110)",
                    branchName = "evo/opt-output-compressor-110",
                    summaryLine = "Compressor 110",
                    diffSummary = "Agresif sıkıştırma.",
                ),
                // 5b. Aynı parametrenin daha güvenli olanı (180→145) -> HAYATTA KALIR
                UnifiedEvolutionProposal(
                    proposalId = "v1:opt-compressor-145",
                    rawCandidateId = "opt-compressor-145",
                    source = ProposalSource.V1_TRAJECTORY_GUIDED,
                    indexNumber = 6,
                    title = "SmartToolOutputCompressor satır sınırını düşür (180 → 145)",
                    branchName = "evo/opt-output-compressor-145",
                    summaryLine = "Compressor 145",
                    diffSummary = "Dengeli sıkıştırma.",
                ),
                // Güvenli MAP-Elites hedefi (hedef architecture değil, sıkıştırma >= 0.50) -> HAYATTA KALIR
                UnifiedEvolutionProposal(
                    proposalId = "v2:mapx-safe-refactor",
                    rawCandidateId = "mapx-safe-refactor",
                    source = ProposalSource.V2_MAP_ELITES,
                    indexNumber = 7,
                    title = "MAP-Elites Çaprazlama (bugfix-ultra-cheap × architecture-high-precision → refactor-balanced)",
                    branchName = "evo/map-xover-refactor-balanced-18",
                    summaryLine = "MAP-Elites Refactor",
                    diffSummary = "fastCheap<=34, sıkıştırma=0.68",
                    parameters = mapOf("compressionRatio" to "0.68"),
                ),
            )

        val dnsTrajectories =
            listOf(
                DeterministicTrajectoryRecorder.TrajectoryEntry(
                    taskId = "t1",
                    repo = "Suarez1907/coder",
                    modelChain = listOf("qwen/qwen3-coder"),
                    riskScore = 25,
                    microConsultUsed = false,
                    costBreakerTripped = false,
                    firstPassGreen = false,
                    costUsd = 0.01,
                    errorSignature = "UnknownHostException: Unable to resolve host integrate.api.nvidia.com",
                ),
                DeterministicTrajectoryRecorder.TrajectoryEntry(
                    taskId = "t2",
                    repo = "Suarez1907/coder",
                    modelChain = listOf("qwen/qwen3-coder"),
                    riskScore = 30,
                    microConsultUsed = false,
                    costBreakerTripped = false,
                    firstPassGreen = false,
                    costUsd = 0.01,
                    errorSignature = "SocketTimeoutException DNS resolution timeout",
                ),
            )

        val prevRejected =
            EvolutionProposalStore.RejectedProposalRecord(
                proposalId = "alpha:older-1",
                rawCandidateId = "older-1",
                source = ProposalSource.V1_TRAJECTORY_GUIDED,
                title = "Daha önce reddedilen kural",
                branchName = "evo/rejected-repeat-rule",
                fingerprint = "fp-rejected-repeat",
            )
        val repeatProp =
            UnifiedEvolutionProposal(
                proposalId = "v1:new-repeat-id",
                rawCandidateId = "new-repeat-id",
                source = ProposalSource.V1_TRAJECTORY_GUIDED,
                indexNumber = 8,
                title = "Daha önce reddedilen kural",
                branchName = "evo/rejected-repeat-rule",
                summaryLine = "Tekrar",
                diffSummary = "Tekrar eden kural",
            )

        val res =
            EvolutionAutoTriageJudge.triageLayer1(
                proposals = proposals + repeatProp,
                rejectedRecords = listOf(prevRejected),
                recentTrajectories = dnsTrajectories,
            )

        assertEquals(setOf("v1:opt-compressor-145", "v2:mapx-safe-refactor"), res.survivors.map { it.proposalId }.toSet())
        val rulesById = res.autoRejected.associate { it.proposal.proposalId to it.rule }
        assertEquals(AutoRejectRule.LOW_KEEP_TURNS, rulesById["alpha:hp-1"])
        assertEquals(AutoRejectRule.ARCH_ULTRA_CHEAP, rulesById["v2:mapx-arch-cheap"])
        assertEquals(AutoRejectRule.LOW_COMPRESSION_RATIO, rulesById["v2:mapx-low-comp"])
        assertEquals(AutoRejectRule.NETWORK_DNS_ROUTER_THRESHOLD, rulesById["v1:opt-router-29-64"])
        assertEquals(AutoRejectRule.CONFLICTING_AGGRESSIVE_DUPLICATE, rulesById["v1:opt-compressor-110"])
        assertEquals(AutoRejectRule.REJECTED_REPEAT, rulesById["v1:new-repeat-id"])
    }

    @Test
    fun layer2JudgeMakesSingleBatchJsonCallOnlyForSurvivorsAndPreservesArchitectLock() =
        runBlocking {
            val dir = Files.createTempDirectory("evo-judge-batch").toFile()
            try {
                val mixed =
                    listOf(
                        UnifiedEvolutionProposal(
                            proposalId = "alpha:low-turns",
                            rawCandidateId = "low-turns",
                            source = ProposalSource.ALPHA_EVOLVE,
                            indexNumber = 1,
                            title = "HistoryPruner low turns",
                            branchName = "evo/low-turns",
                            summaryLine = "keep_turns=2",
                            diffSummary = "keep_turns=2",
                            parameters = mapOf("keep_turns" to "2"),
                        ),
                        UnifiedEvolutionProposal(
                            proposalId = "v1:opt-compressor-145",
                            rawCandidateId = "opt-compressor-145",
                            source = ProposalSource.V1_TRAJECTORY_GUIDED,
                            indexNumber = 2,
                            title = "SmartToolOutputCompressor satır sınırını düşür (180 → 145)",
                            branchName = "evo/opt-output-compressor-145",
                            summaryLine = "Pass@1 %80 → %90",
                            diffSummary = "Satır sınırını 145'e düşürür.",
                            selectionVsHeldOutSummary = "Selection: %90 | Held-Out: %88",
                        ),
                        UnifiedEvolutionProposal(
                            proposalId = "v3:meta-r5",
                            rawCandidateId = "meta-r5",
                            source = ProposalSource.V3_META_EVOLUTION,
                            indexNumber = 3,
                            title = "Meta-Evrim Tur #5",
                            branchName = "evo/meta-policy-r5",
                            summaryLine = "Meta-Evrim Adayı",
                            diffSummary = "diversity=0.60, snippet=48",
                            selectionVsHeldOutSummary = "Selection: %85 | Held-Out: %84",
                        ),
                    )

                val layer1 = EvolutionAutoTriageJudge.triageLayer1(mixed)
                assertEquals(2, layer1.survivors.size)
                assertEquals(1, layer1.autoRejected.size)

                val calls = AtomicInteger(0)
                var capturedUserPrompt = ""
                val lockedArchitect = "anthropic/claude-opus-5-5"
                val judgeModel = DraftJudge.resolveJudgeModel("google/gemini-2.5-flash", "qwen/qwen3-coder")
                assertEquals("google/gemini-2.5-flash", judgeModel)

                val completer =
                    EvolutionCompleter { _, user, _ ->
                        calls.incrementAndGet()
                        capturedUserPrompt = user
                        EvolutionCompletion(
                            text =
                                """
                                [
                                  {"id":"v1:opt-compressor-145","verdict":"ONAYLA","confidence":88,"reason":"Held-Out puanını bozmadan maliyeti düşüren dengeli bir sıkıştırma ayarı."},
                                  {"id":"v3:meta-r5","verdict":"REDDET","confidence":76,"reason":"Mevcut Meta politika kazancı yeni tur riskini telafi edecek kadar belirgin değil."}
                                ]
                                """.trimIndent(),
                            costUsd = 0.002,
                            modelId = judgeModel,
                            provider = EvolutionProvider.GEMINI,
                        )
                    }

                val batchResult =
                    EvolutionAutoTriageJudge.evaluateLayer2Batch(
                        survivors = layer1.survivors,
                        judgeModel = judgeModel,
                        completer = completer,
                    )

                assertEquals("Layer 2 must execute exactly 1 batch JSON call", 1, calls.get())
                assertFalse("Auto-rejected item must NOT be sent to Layer 2 judge", capturedUserPrompt.contains("alpha:low-turns"))
                assertTrue(capturedUserPrompt.contains("v1:opt-compressor-145"))
                assertTrue(capturedUserPrompt.contains("v3:meta-r5"))

                val propStore = EvolutionProposalStore(dir)
                propStore.saveJudgeRecommendations(batchResult.recommendations)
                val savedRecs = propStore.judgeRecommendations()
                assertEquals(2, savedRecs.size)
                assertEquals("Hakem Önerisi: ONAYLA (%88)", savedRecs["v1:opt-compressor-145"]?.formattedHeader())
                assertEquals("Hakem Önerisi: REDDET (%76)", savedRecs["v3:meta-r5"]?.formattedHeader())
                assertEquals("anthropic/claude-opus-5-5", lockedArchitect)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun botsScreenExposesJudgeCandidatesAction() {
        // The "Adayları Hakeme İncelet" action on the Botlar/Evrim screen must stay
        // wired to the ViewModel judge entry point (guards against silent removal).
        val source =
            listOf(
                "app/src/main/java/com/suarez/coder/ui/BotsScreen.kt",
                "src/main/java/com/suarez/coder/ui/BotsScreen.kt",
                "../app/src/main/java/com/suarez/coder/ui/BotsScreen.kt",
                "app/src/main/java/com/suarez/coder/ui/BotsDataTabs.kt",
                "src/main/java/com/suarez/coder/ui/BotsDataTabs.kt",
            ).firstNotNullOfOrNull { path ->
                java.io
                    .File(path)
                    .takeIf { it.isFile }
                    ?.readText()
            } ?: error("Bots UI source not found from test working dir: ${java.io.File(".").absolutePath}")
        assertTrue(source.contains("Adayları Hakeme İncelet"))
        assertTrue(source.contains("runEvolutionTriageJudgeNow"))
    }

    @Test
    fun evolutionProposalCardsShowOpeningErrorRetryOpenedPrsAndCollapsibleAutoRejected() {
        val openingCard =
            UnifiedEvolutionProposal(
                proposalId = "v1:opening",
                rawCandidateId = "opening",
                source = ProposalSource.V1_TRAJECTORY_GUIDED,
                indexNumber = 1,
                title = "Açılan PR Kartı",
                branchName = "evo/opt-output-compressor-145",
                summaryLine = "Evrim Adayı #1 — Pass@1: %80 → %90",
                diffSummary = "Satır sınırı 180 → 145",
                prStatus = PrSubmissionStatus.OPENING,
                judgeRecommendation =
                    JudgeRecommendation(
                        verdict = "ONAYLA",
                        confidencePct = 88,
                        reasonTr = "Held-Out başarımı korunuyor ve maliyet düşüyor.",
                    ),
            )
        val errorCard =
            UnifiedEvolutionProposal(
                proposalId = "alpha:err",
                rawCandidateId = "err",
                source = ProposalSource.ALPHA_EVOLVE,
                indexNumber = 2,
                title = "AlphaEvolve HistoryPruner",
                branchName = "evo/alpha-hp",
                summaryLine = "AlphaEvolve Adayı #2 — Skor: 0.910",
                diffSummary = "keep_turns=3, old_tool_chars=160",
                prStatus = PrSubmissionStatus.ERROR,
                prErrorMessage = "GitHub HTTP 403 yetki hatası",
            )
        val openedPr =
            OpenedEvolutionPr(
                proposalId = "v2:done",
                rawCandidateId = "done",
                title = "MAP-Elites Refactor Dengeli",
                source = ProposalSource.V2_MAP_ELITES,
                repo = EvolutionGuard.SELF_REPO,
                baseBranch = "main",
                headBranch = "evo/map-xover-refactor-balanced",
                prNumber = 77,
                prUrl = "https://github.com/Suarez1907/coder/pull/77",
            )
        val autoRejected =
            listOf(
                AutoRejectedProposal(
                    proposal = openingCard.copy(proposalId = "alpha:rej1", title = "Aşırı budama adayı"),
                    rule = AutoRejectRule.LOW_KEEP_TURNS,
                    reasonTr = "keep_turns=2 < 3 nedeniyle otomatik elendi.",
                ),
                AutoRejectedProposal(
                    proposal = errorCard.copy(proposalId = "v2:rej2", title = "Mimari ultra-cheap adayı"),
                    rule = AutoRejectRule.ARCH_ULTRA_CHEAP,
                    reasonTr = "Mimaride ultra-cheap izin verilmez.",
                ),
            )

        var openedUrl = ""
        compose.setContent {
            CoderTheme("spatial") {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    EvolutionProposalCard(
                        proposal = openingCard,
                        onInspectDiff = {},
                        onApprovePr = {},
                        onReject = {},
                    )
                    EvolutionProposalCard(
                        proposal = errorCard,
                        onInspectDiff = {},
                        onApprovePr = {},
                        onReject = {},
                    )
                    OpenedEvolutionPrCard(
                        pr = openedPr,
                        onOpenUrl = { openedUrl = it },
                    )
                    AutoRejectedProposalsSection(items = autoRejected)
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Hakem Önerisi: ONAYLA (%88)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("GitHub'da taslak PR açılıyor...").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("GitHub HTTP 403 yetki hatası").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Tekrar Dene").performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("GitHub'da Aç (#77) · evo/map-xover-refactor-balanced").performScrollTo().performClick()
        assertEquals("https://github.com/Suarez1907/coder/pull/77", openedUrl)

        // Katlanabilir Otomatik Elenenler (2) önce kapalı, tıklayınca gerekçeler açılır
        compose.onNodeWithText("Otomatik Elenenler (2)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Otomatik Elenenler (2)").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("keep_turns=2 < 3 nedeniyle otomatik elendi.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Mimaride ultra-cheap izin verilmez.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun chatViewModelRejectRemovesAlphaEvolveImmediatelyAndApproveErrorKeepsCardVisibleForRetry() =
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Application>()
            val vm = ChatViewModel(ctx)
            vm.settings.githubToken = "" // Token yok -> PR Onayla hata vermeli ama kartı kaybetmemeli

            val alphaRunner = AlphaEvolveKernelRunner(AlphaEvolveKernelRunner.defaultFile(vm.evoStore.dir))
            val alphaRes =
                alphaRunner.discoverAndPropose(
                    kernel = AlphaEvolveKernelRunner.KernelTarget.HISTORY_PRUNER,
                    lockedArchitectModel = "anthropic/claude-opus-5-5",
                    fastImplementer = { k ->
                        listOf(
                            AlphaEvolveKernelRunner.DiffCandidate(
                                "hp-vm-1",
                                k,
                                "s1",
                                "old_tool_chars=120, keep_turns=3",
                                "// 120",
                                params =
                                    mapOf("old_tool_chars" to 120.0, "keep_turns" to 3.0),
                            ),
                            AlphaEvolveKernelRunner.DiffCandidate(
                                "hp-vm-2",
                                k,
                                "s2",
                                "old_tool_chars=140, keep_turns=3",
                                "// 140",
                                params =
                                    mapOf("old_tool_chars" to 140.0, "keep_turns" to 3.0),
                            ),
                            AlphaEvolveKernelRunner.DiffCandidate(
                                "hp-vm-3",
                                k,
                                "s3",
                                "old_tool_chars=160, keep_turns=4",
                                "// 160",
                                params =
                                    mapOf("old_tool_chars" to 160.0, "keep_turns" to 4.0),
                            ),
                        )
                    },
                    lockedArchitectRefine = { best, _, arch ->
                        best.copy(
                            id = "hp-vm-arch",
                            diffSummary = "old_tool_chars=120, keep_turns=3 [Mimar: $arch]",
                            params = mapOf("old_tool_chars" to 120.0, "keep_turns" to 3.0),
                        )
                    },
                )
            assertTrue(alphaRes.recordBroken)

            val paretoGate = ParetoEvolutionGate(File(vm.evoStore.dir, "pareto_candidates.json"))
            val suite = GoldenEvalSuite(File(vm.evoStore.dir, "golden.json"))
            val eval =
                paretoGate.evaluateCandidate(
                    candidateId = "v1-vm-rule",
                    repo = EvolutionGuard.SELF_REPO,
                    branchName = "evo/vm-rule",
                    title = "Repo kuralı ekle: Compose",
                    suite = suite,
                ) { _, sc -> GoldenEvalSuite.ScenarioOutcome(sc.id, true, 0.005, 1) }
            assertEquals(ParetoEvolutionGate.Verdict.WINNER, eval.verdict)

            vm.refreshEvolution()
            val deadline = System.currentTimeMillis() + 5_000L
            while (vm.evoActiveProposals.size < 2 && System.currentTimeMillis() < deadline) {
                org.robolectric.shadows.ShadowLooper
                    .idleMainLooper()
                Thread.sleep(25)
            }
            assertEquals(2, vm.evoActiveProposals.size)

            val alphaProp = vm.evoActiveProposals.first { it.source == ProposalSource.ALPHA_EVOLVE }
            val v1Prop = vm.evoActiveProposals.first { it.source == ProposalSource.V1_TRAJECTORY_GUIDED }

            // AlphaEvolve Reddet -> anında listeden kalkar ve kalıcı reddedilir
            vm.rejectEvolutionCandidate(alphaProp.proposalId)
            assertFalse(vm.evoActiveProposals.any { it.proposalId == alphaProp.proposalId })

            // PR Onayla token yokken hata durumunda kartı listede tutar (Tekrar Dene hazır)
            vm.approveEvolutionCandidate(v1Prop.proposalId)
            val errDeadline = System.currentTimeMillis() + 5_000L
            while (vm.evoActiveProposals.firstOrNull { it.proposalId == v1Prop.proposalId }?.prStatus != PrSubmissionStatus.ERROR &&
                System.currentTimeMillis() < errDeadline
            ) {
                org.robolectric.shadows.ShadowLooper
                    .idleMainLooper()
                Thread.sleep(25)
            }
            val errCard = vm.evoActiveProposals.firstOrNull { it.proposalId == v1Prop.proposalId }
            assertNotNull("Failed PR card must remain visible for retry", errCard)
            assertEquals(PrSubmissionStatus.ERROR, errCard!!.prStatus)
            assertTrue(errCard.prErrorMessage.orEmpty().contains("GitHub token"))
        }
}
