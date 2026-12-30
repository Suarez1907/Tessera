package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.GitErrorLoopDetector
import com.suarez.coder.agent.RequirementChecklistGate
import com.suarez.coder.agent.SpinAction
import com.suarez.coder.agent.SpinBreakerDetector
import com.suarez.coder.agent.StopException
import com.suarez.coder.agent.StreamIdleTimeoutException
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.benchmark.BenchmarkExecutionMode
import com.suarez.coder.benchmark.BenchmarkOutcome
import com.suarez.coder.benchmark.OutputTrimLedger
import com.suarez.coder.benchmark.ReadDedupLedger
import com.suarez.coder.benchmark.SessionBenchmarkRecord
import com.suarez.coder.context.RepoKnowledgeGraph
import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolException
import com.suarez.coder.cost.FreeTierPoolRouter
import com.suarez.coder.cost.Pricing
import com.suarez.coder.cost.RateLimitSnapshot
import com.suarez.coder.handoff.HandoffRenderer
import com.suarez.coder.handoff.ModelHandoffPacket
import com.suarez.coder.handoff.OpenFailure
import com.suarez.coder.handoff.TouchedFile
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ClaudeModel
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.Http
import com.suarez.coder.llm.JsonSyntax
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.OpenAiMessageSanitizer
import com.suarez.coder.llm.RetryPolicy
import com.suarez.coder.llm.Usage
import com.suarez.coder.llm.VisionModels
import com.suarez.coder.orchestrator.SecretScanner
import com.suarez.coder.prompt.AppendOnlyTail
import com.suarez.coder.prompt.CanonicalJson
import com.suarez.coder.prompt.ImmutablePrefix
import com.suarez.coder.prompt.InMemorySecretMasker
import com.suarez.coder.prompt.JobStartSnapshot
import com.suarez.coder.prompt.PrefixInvariants
import com.suarez.coder.prompt.RtkOutputCompressor
import com.suarez.coder.prompt.SessionReadDeduplicator
import com.suarez.coder.prompt.StickyCacheAffinityTracker
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.repair.AutoRecoveryPolicy
import com.suarez.coder.swarm.SwarmDagPlan
import com.suarez.coder.memory.CoreEmbeddingBackend
import com.suarez.coder.vps.core.Downloads
import com.suarez.coder.wheel.NpuVirtualMemoryMmu
import com.suarez.coder.wheel.SemanticWheelBus
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelGearAndThinkingController
import com.suarez.coder.wheel.WheelNode
import com.suarez.coder.wheel.WheelRing
import com.suarez.coder.vps.abilities.Abilities
import com.suarez.coder.vps.colab.Colab
import com.suarez.coder.vps.colab.ColabTool
import com.suarez.coder.vps.batch.BatchReadTools
import com.suarez.coder.vps.budget.PreCallBudgetGuard
import com.suarez.coder.vps.routing.ProviderSwitchPolicy
import com.suarez.coder.vps.budget.PromptTokenAnchor
import com.suarez.coder.vps.budget.TokenEstimator
import com.suarez.coder.vps.checklist.ChecklistCoverage
import com.suarez.coder.vps.checkpoint.JobCheckpoint
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import com.suarez.coder.vps.context.ToolResultHistoryCompactor
import com.suarez.coder.vps.context.L2PageRecall
import com.suarez.coder.vps.context.L2RecalledPage
import com.suarez.coder.vps.context.TurnContextCompactor
import com.suarez.coder.vps.context.isStaleFilePage
import com.suarez.coder.vps.context.TurnEntry
import com.suarez.coder.vps.conversation.ChatPullRequests
import com.suarez.coder.vps.conversation.ConversationStore
import com.suarez.coder.vps.conversation.JobConversation
import com.suarez.coder.vps.conversation.PullRequestState
import com.suarez.coder.vps.core.AffectedTests
import com.suarez.coder.vps.core.ArchitectLayer
import com.suarez.coder.vps.core.BranchTask
import com.suarez.coder.vps.core.CheckRun
import com.suarez.coder.vps.core.CoreHarness
import com.suarez.coder.vps.core.CoreHost
import com.suarez.coder.vps.core.CoreLimits
import com.suarez.coder.vps.core.CoreLoop
import com.suarez.coder.vps.core.CoreOutcome
import com.suarez.coder.vps.core.CoreReply
import com.suarez.coder.vps.core.CoreSession
import com.suarez.coder.vps.core.CoreStop
import com.suarez.coder.vps.core.CoreToolCall
import com.suarez.coder.vps.core.CoreToolbox
import com.suarez.coder.vps.core.JobChange
import com.suarez.coder.vps.core.LayerCost
import com.suarez.coder.vps.core.LayerSwitches
import com.suarez.coder.vps.core.MeaningIndex
import com.suarez.coder.vps.core.PageView
import com.suarez.coder.vps.core.PictureWords
import com.suarez.coder.vps.core.PlaceSearch
import com.suarez.coder.vps.core.RequestWords
import com.suarez.coder.vps.core.TaskContract
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.core.WebTools
import com.suarez.coder.vps.critic.CriticVerifierContext
import com.suarez.coder.vps.decision.Decision2Client
import com.suarez.coder.vps.decision.Decision2Config
import com.suarez.coder.vps.decision.TaskComplexityTierRouter
import com.suarez.coder.vps.decision.TaskTier
import com.suarez.coder.vps.decision.TierSource
import com.suarez.coder.vps.film.FilmCamera
import com.suarez.coder.vps.film.FilmDesk
import com.suarez.coder.vps.film.FilmPrompt
import com.suarez.coder.vps.film.FilmSpec
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.film.VideoModel
import com.suarez.coder.vps.evolution.LessonPrompt
import com.suarez.coder.vps.harness.CheapTierGate
import com.suarez.coder.vps.harness.HarnessFlagOverrides
import com.suarez.coder.vps.harness.HarnessWiring
import com.suarez.coder.vps.lsp.HotSandboxLspClient
import com.suarez.coder.vps.planning.FileLinePlanValidator
import com.suarez.coder.vps.planning.ValidationResult
import com.suarez.coder.vps.resilience.RunShellLoopNudgeInjector
import com.suarez.coder.vps.resilience.RunShellLoopNudgePolicy
import com.suarez.coder.vps.resume.JobResumeService
import com.suarez.coder.vps.routing.BedrockOverflowPlanner
import com.suarez.coder.vps.routing.ComplexityRouteDecision
import com.suarez.coder.vps.routing.ComplexityRouter
import com.suarez.coder.vps.routing.OverflowJobContext
import com.suarez.coder.vps.routing.ComplexitySignals
import com.suarez.coder.vps.routing.JobPinScope
import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import com.suarez.coder.vps.routing.RateLimitObservation
import com.suarez.coder.policy.HarnessThresholds
import com.suarez.coder.vps.llm.BedrockConverseClient
import com.suarez.coder.vps.llm.ClaudeMessagesClient
import com.suarez.coder.vps.llm.ConverseStream
import com.suarez.coder.vps.routing.LlmRequestParams
import com.suarez.coder.vps.routing.UncachedTurnCap
import com.suarez.coder.vps.llm.OpenAiSseReader
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.PictureParts
import com.suarez.coder.vps.llm.ReasoningField
import com.suarez.coder.vps.llm.StreamFormat
import com.suarez.coder.vps.llm.UserMessage
import com.suarez.coder.vps.routing.UnsupportedLlmParamCache
import com.suarez.coder.vps.timeout.RoleTimeoutGuard
import com.suarez.coder.vps.tools.OptInWorkerTools
import com.suarez.coder.vps.verify.BlindEditPolicy
import com.suarez.coder.vps.verify.ExplorationBudgetGuard
import com.suarez.coder.vps.verify.FastVerifyWiring
import com.suarez.coder.vps.verify.GradleBaselineVerifier
import com.suarez.coder.vps.verify.GradleTestTaskPolicy
import com.suarez.coder.vps.verify.MachineFault
import com.suarez.coder.vps.verify.PromptTestTargets
import com.suarez.coder.vps.verify.RootCauseFeedback
import com.suarez.coder.vps.verify.SpeculativeEditGuardSession
import com.suarez.coder.vps.verify.TestFailureClassifier
import com.suarez.coder.vps.verify.VerifierRepairLoopPolicy
import com.suarez.coder.vps.web.OpenWebSearch
import com.suarez.coder.vps.web.VpsWebTools
import com.suarez.coder.vps.web.render
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Python `persistent_runner.py` servisinin yerini alan, `:core` üzerindeki TEK kod tabanlı
 * Kotlin/JVM Wheel v2 orkestrasyon motoru.
 *
 * Görev döngüsünde doğrudan `:core` bileşenleri koşar:
 *  - [WheelGearAndThinkingController]: 3 Vites + tur bazlı thinking (Gemini 4 `carbon` clamp / temperature temizliği).
 *    OpenAI-compat `/v1beta/openai/chat/completions` gövdesi `thinking_level` değil `reasoning_effort` taşır.
 *  - [NpuVirtualMemoryMmu] + [JvmCoreEmbeddingBackend]: L1 deterministik defter/kilitler + L2 768-dim sayfa havuzu.
 *  - [SemanticWheelBus]: çember devri, FailureChord (ardışık 2 Gradle hatasında İç Halkaya cerrahi devir),
 *    [SemanticWheelBus.WheelContextSnapshot] önek yayını.
 *  - [ExecutionWatchdog] + [AutoRecoveryPolicy]: 3 seviyeli ilerleme denetimi ve otonom kurtarma defteri.
 *  - Commit öncesi [SecretScanner] + [ProofCarryingPatchGate]; push öncesi Gitleaks/Actionlint kapısı; yalnızca **Draft** PR.
 *
 * Kırmızı çizgiler: `main` asla hedeflenmez, `allowAutoMerge=false` sabittir, token'lar `finally`de silinir.
 */
class VpsWheelJobRunner(
    private val workspacesRoot: File = File("/opt/workspaces/worktrees"),
    private val gradleTask: String = "testDebugUnitTest",
    private val maxWorkerTurns: Int = MAX_WORKER_TURNS,
    private val httpClient: OkHttpClient = Http.client,
    private val githubApiBase: String = "https://api.github.com",
    private val toolsFactory: ((VpsJobSpec, File) -> VpsLocalTools)? = null,
    private val envProvider: (String) -> String? = System::getenv,
    private val ciWatcher: VpsGitHubCiWatcher? = null,
    private val llmHeartbeatIntervalMs: Long = LLM_HEARTBEAT_INTERVAL_MS,
    private val criticReviewTimeoutMs: Long = CRITIC_REVIEW_TIMEOUT_MS,
    private val watchdogHardStopMs: Long = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
    private val watchdogClock: () -> Long = { System.currentTimeMillis() },
    private val stickyCacheTracker: StickyCacheAffinityTracker = StickyCacheAffinityTracker(clock = watchdogClock),
    private val retrySleeper: suspend (Long) -> Unit = { delay(it) },
    /** Waits until a model's own per-minute window has room again. */
    private val pacingSleeper: suspend (Long) -> Unit = { delay(it) },
    private val maxSwarmSubWorkerTurns: Int = MAX_SWARM_SUB_WORKER_TURNS,
    /** Local-verification vs CI measurements per repository (decides whether a job waits for CI). */
    val ciParity: CiParityLedger =
        CiParityLedger(File(workspacesRoot.absoluteFile.parentFile ?: workspacesRoot, "ci-parity-${workspacesRoot.name}.jsonl")),
    /** Follows CI of trusted repositories after the job; the HTTP server wires its repair submitter. */
    val ciFollowUp: CiFollowUp = CiFollowUp(ciParity, httpClient, githubApiBase),
    /**
     * Start the Critic while the final Gradle run is still going and reuse its verdict when the diff did not change.
     * The production runner turns it on; it stays off by default so tests that script the Critic's replies in order
     * keep their exact call sequence.
     */
    private val speculativeCriticEnabled: Boolean = false,
    private val roleTimeoutGuard: RoleTimeoutGuard = RoleTimeoutGuard(),
    private val checkpointStore: JobCheckpointStore =
        JobCheckpointStore(File(workspacesRoot.absoluteFile.parentFile ?: workspacesRoot, "tool-endpoints/job-checkpoints.json")),
    private val rateBudgetScheduler: ModelRateBudgetScheduler =
        ModelRateBudgetScheduler(
            cacheAwarePin = {
                DefaultOnFlag.isActive(envProvider("TESSERA_CACHE_AWARE_PIN"))
            },
            envProvider = envProvider,
        ),
    private val blindEditPolicy: BlindEditPolicy = BlindEditPolicy.WARN,
    private val explorationBudgetWarnThreshold: Int = ExplorationBudgetGuard.DEFAULT_WARN_THRESHOLD,
    private val explorationBudgetBlockThreshold: Int = ExplorationBudgetGuard.DEFAULT_BLOCK_THRESHOLD,
    /**
     * Short-circuit identical unchanged `read_file` calls on the 2nd attempt via [ExplorationBudgetGuard].
     * The production runner turns it on; it stays off by default so legacy unit tests asserting
     * `SessionReadDeduplicator` / `HarnessThresholds.readRepeatThreshold=2` keep their exact 2nd-read behavior.
     * The 20-step exploration steering warning and 40-step `read_file`/`list_files` block are always active.
     */
    private val explorationDuplicateReadBlock: Boolean = false,
    /**
     * Run jobs that name no loop on the core ([CoreHarness]). The production runner turns it on; it stays off by default
     * because the tests of the wheel loop name none either.
     */
    private val coreByDefault: Boolean = false,
    /** Where chats wait for their next message. */
    private val conversations: ConversationStore =
        ConversationStore(File(workspacesRoot.absoluteFile.parentFile ?: workspacesRoot, "tool-endpoints/conversations")),
    /** What jobs can use beyond their own tools. Null leaves them with those. */
    private val abilities: Abilities? = null,
    /** The user's Google Colab. Null on a runner that cannot reach it. */
    private val colab: Colab? = null,
    /** What the files of the repositories are about. Null on a machine without the model for it. */
    private val meaning: () -> MeaningIndex? = { null },
    /** Where films are made. Null on a runner that makes none. */
    private val studio: FilmStudio? = null,
) : VpsJobEngine {

    /** Parameters an `(endpoint, model)` rejected with HTTP 400; later calls omit them upfront. */
    private val unsupportedParams = UnsupportedLlmParamCache()
    private val baselineVerifier = GradleBaselineVerifier()
    private val uncachedTurnCap = UncachedTurnCap()

    /** İç Halka (planner/architect/verifier) ve Dış Halka (implementer/worker/agent) çözümlemesi. */
    data class ResolvedRoles(
        val inner: VpsModelBinding,
        val outer: VpsModelBinding,
        val architect: VpsModelBinding,
        /** B3: the planner's own binding. An unbound planner uses the cheap worker before the architect. */
        val planner: VpsModelBinding = inner,
    )

    private data class WorkerReply(
        val actions: List<JSONObject>,
        val done: Boolean,
        val summary: String,
    )

    private data class ToolCallSpec(
        val id: String,
        val name: String,
        val args: JSONObject,
    )

    private data class LlmResponse(
        val text: String,
        val rawMessage: JSONObject,
        val toolCalls: List<ToolCallSpec>,
        val usage: Usage,
        val servedBy: VpsModelBinding? = null,
        /** True when the reply was cut at the output cap. */
        val truncated: Boolean = false,
    ) {
        /** It says or does something, and is not just a thought. */
        val isUsable: Boolean get() = text.isNotBlank() || toolCalls.isNotEmpty()
    }

    private data class ReadSearchEntry(
        val tool: String,
        val normalizedArgs: String,
        val targetPath: String,
        var count: Int,
        var bytes: Long = 0L,
    )

    /**
     * `run_gradle` loop-breaker: son Gradle koşusundan bu yana hiçbir dosya değişmediyse
     * (write_file/patch_file/delete_file çağrılmadı) Gradle'ı yeniden çalıştırmaz; modele son
     * hata çıktısını hatırlatıp önce kodu düzeltmesini söyler. Saf/deterministik — birim testlenebilir.
     */
    class GradleLoopGuard(prompt: String = "") {
        internal val namedTestEvidence = NamedTestEvidence(prompt)
        /** A finished Gradle run for one task, with the workspace state it ran against. */
        private class Run(
            val exitCode: Int,
            val output: String,
            val epoch: Long,
            val fingerprint: String,
        )

        private val runs = HashMap<String, Run>()

        /** Counts write_file/patch_file/apply_patch/delete_file calls; any increase means the workspace changed. */
        private var epoch = 0L

        /** write_file/patch_file/delete_file çağrısı: çalışma ağacı değişti, Gradle yeniden koşabilir. */
        fun onFilesChanged() {
            epoch++
        }

        /**
         * true → Gradle gerçekten çalıştırılır. false → aynı [task] daha önce koştu ve o zamandan beri
         * dosya değişmedi. [fingerprint] is the current workspace fingerprint; a change in it (for example
         * from a shell command that edited a file) also counts as a modification.
         */
        fun shouldRun(
            task: String = "",
            fingerprint: String = "",
        ): Boolean {
            val prev = runs[task] ?: return true
            return prev.epoch != epoch || prev.fingerprint != fingerprint
        }

        /** Records a finished run. [fingerprint] must be taken after Gradle finished. */
        fun recordResult(
            result: VpsLocalTools.GradleResult,
            task: String = "",
            fingerprint: String = "",
        ) {
            runs[task] = Run(result.exitCode, result.output, epoch, fingerprint)
        }

        private var testExemplars: com.suarez.coder.vps.grounding.TestExemplarFinder? = null

        /**
         * When [verifierOutput] has compile errors in a test file, an existing test of this repo that builds the
         * same classes, as an example to copy (each example at most once per job). Null otherwise.
         */
        fun testExemplarHint(root: File, verifierOutput: String): String? =
            runCatching {
                val finder = testExemplars ?: com.suarez.coder.vps.grounding.TestExemplarFinder(root).also { testExemplars = it }
                finder.hintFor(verifierOutput)
            }.getOrNull()

        fun loopBreakerMessage(task: String = ""): String {
            val prev = runs[task] ?: return GRADLE_LOOP_BREAKER_PREFIX
            return "$GRADLE_LOOP_BREAKER_PREFIX No files were modified since the last identical Gradle run " +
                "(task=${task.ifBlank { "default" }}, exit=${prev.exitCode}); Gradle was NOT re-run. " +
                "Next step: apply a concrete patch_file/write_file edit before re-running Gradle.\n" +
                "Son Gradle çıktısı (exit=${prev.exitCode}):\n${prev.output.take(1_200)}\n" +
                "Önce kodu düzelt (write_file/patch_file/apply_patch/delete_file/run_shell), sonra run_gradle ile doğrula."
        }
    }

    /**
     * `run_shell` loop-breaker: dosya düzenlemesi (`patch_file`/`write_file`/`apply_patch`/`delete_file`)
     * olmadan art arda [threshold] (varsayılan 12) `run_shell` çağrısı yapılırsa işçiye sistem yönlendirmesi
     * verir; [hardStopThreshold] (varsayılan 24) aşılırsa döngüyü durdurur.
     *
     * Yalnızca keşif sayılır: derleme/test/lint komutları (./gradlew, gradle, cargo test, pytest…) hiçbir zaman
     * sayacı artırmaz; kabuktan yapılan değişiklikler (`git commit`, `git apply`,
     * `sed -i`, dosyaya yönlendirme…) ve aynı komutun exit kodunun değişmesi ilerleme sayılıp sayacı sıfırlar.
     */
    class RunShellLoopGuard(
        val threshold: Int = HarnessThresholds.DEFAULT.runShellSteerThreshold,
        val hardStopThreshold: Int = HarnessThresholds.DEFAULT.runShellHardStopThreshold,
    ) {
        enum class Action(
            val severity: Int,
        ) {
            NONE(0),
            STEER(1),
            HARD_STOP(2),
        }

        data class Decision(
            val action: Action,
            val count: Int,
            val message: String = "",
        )

        var consecutiveShellCalls: Int = 0
            private set

        /** LB-SHELL: one grace per job. A hard stop on a workspace that already has changes turns into a verify nudge. */
        var graceUsed: Boolean = false
            private set
        private var activeHardStop: Int = hardStopThreshold

        /** Gives the worker one more short run after a hard stop: the counter restarts with a third of the limit. */
        fun grantGrace() {
            graceUsed = true
            consecutiveShellCalls = 0
            activeHardStop = maxOf(4, hardStopThreshold / 3)
        }

        private val lastExitByCommand = HashMap<String, Int>()

        private fun resetProgress(): Decision {
            consecutiveShellCalls = 0
            return Decision(Action.NONE, 0)
        }

        fun onToolCall(
            toolName: String,
            didEditFile: Boolean,
            command: String = "",
            exitCode: Int? = null,
        ): Decision {
            val norm = toolName.trim()
            if (norm in FILE_EDIT_TOOLS && didEditFile) {
                return resetProgress()
            }
            if (norm == "run_shell") {
                val cmd = command.trim().replace(Regex("\\s+"), " ")
                if (cmd.isNotEmpty() && exitCode != null) {
                    val previous = lastExitByCommand.put(cmd, exitCode)
                    // Same command, different outcome: the worktree changed under it, so this is progress.
                    if (previous != null && previous != exitCode) return resetProgress()
                }
                // A failed or blocked mutation (e.g. "nothing to commit", exit 1/126/127) is not progress.
                val mutationSucceeded = exitCode == null || exitCode !in setOf(1, 126, 127)
                if (cmd.isNotEmpty() && mutationSucceeded && SHELL_MUTATION_REGEX.containsMatchIn(cmd)) {
                    return resetProgress()
                }
                // Build, test and lint runs are verification, not exploration: they never move the counter.
                if (cmd.isNotEmpty() && SHELL_VERIFY_REGEX.containsMatchIn(cmd)) {
                    return Decision(Action.NONE, consecutiveShellCalls)
                }
                consecutiveShellCalls++
                if (consecutiveShellCalls >= activeHardStop) {
                    return Decision(
                        Action.HARD_STOP,
                        consecutiveShellCalls,
                        "$RUN_SHELL_LOOP_BREAKER_PREFIX HARD_STOP: Dosya düzenlemesi yapmadan art arda " +
                            "$consecutiveShellCalls kez run_shell çağrıldı; sonsuz keşif döngüsü durduruldu.",
                    )
                }
                if (consecutiveShellCalls == threshold ||
                    (consecutiveShellCalls > threshold && (consecutiveShellCalls - threshold) % 4 == 0)
                ) {
                    return Decision(
                        Action.STEER,
                        consecutiveShellCalls,
                        "$RUN_SHELL_LOOP_BREAKER_PREFIX [SİSTEM YÖNLENDİRMESİ] Dosya düzenlemesi " +
                            "(patch_file/write_file/apply_patch/delete_file) yapmadan art arda " +
                            "$consecutiveShellCalls kez run_shell çağırdın. Yeterince aradın; aramayı DURDUR ve " +
                            "şimdi planı uygula: değişikliği patch_file veya write_file ile yaz. Gerçekten " +
                            "yapamıyorsan Mimara (Architect) eskalasyon iste ya da eksik önkoşulu açıkça " +
                            "raporlayıp görevi sonlandır.",
                    )
                }
                return Decision(Action.NONE, consecutiveShellCalls)
            }
            return Decision(Action.NONE, consecutiveShellCalls)
        }

        companion object {
            /** Build/test/lint runs: verification, not exploration. */
            val SHELL_VERIFY_REGEX =
                Regex(
                    """(^|[;&|(]\s*)(\./gradlew|gradle|cargo (build|check|test|clippy|fmt|nextest)|npm (test|run (test|build|lint|typecheck))|""" +
                        """pnpm (test|build|lint)|yarn (test|build|lint)|npx (tsc|jest|vitest|eslint)|tsc\b|pytest|python3? -m (pytest|unittest)|""" +
                        """go (build|test|vet)|make( |$)|mvn |ruff|mypy|ktlint|shellcheck|flutter (test|analyze)|dotnet (build|test))""",
                )

            /** Shell commands that change the repository: progress, like a file edit. */
            val SHELL_MUTATION_REGEX =
                Regex(
                    """(^|[;&|(]\s*)(git (commit|apply|am|cherry-pick|merge|rebase|mv|rm|restore|checkout -- )|patch |sed -i|perl -pi|""" +
                        """mv |cp |rm |tee )|(^|[^0-9&>])>>?\s*(?!&|/dev/null|/tmp/)[\w./-]""",
                )
        }
    }

    /** Tek `(role, model)` çağrı grubunun kümülatif kullanımı (teslim raporu kırılımı). */
    data class ModelUsageEntry(
        val role: String,
        val model: String,
        var calls: Int = 0,
        var inputTokens: Long = 0L,
        var cachedTokens: Long = 0L,
        var outputTokens: Long = 0L,
        var estimatedUsd: Double = 0.0,
    ) {
        val cachePct: Int
            get() =
                if (inputTokens > 0L) {
                    ((cachedTokens.coerceAtLeast(0L) * 100L) / inputTokens).toInt().coerceIn(0, 100)
                } else {
                    0
                }

        fun toJson(): JSONObject =
            JSONObject()
                .put("role", role)
                .put("model", model)
                .put("calls", calls)
                .put("inputTokens", inputTokens)
                .put("cachedTokens", cachedTokens)
                .put("outputTokens", outputTokens)
                .put("cachePct", cachePct)
                .put("estimatedUsd", estimatedUsd)
    }

    internal class JobTelemetry(
        val startedAtMs: Long = System.currentTimeMillis(),
    ) {
        @Volatile var innerTurns: Int = 0
        @Volatile var outerTurns: Int = 0
        @Volatile var inputTokens: Long = 0L
        @Volatile var outputTokens: Long = 0L
        @Volatile var cachedTokens: Long = 0L
        @Volatile var estimatedUsd: Double = 0.0
        val rtkGradleBytesSaved = java.util.concurrent.atomic.AtomicLong(0L)
        val rtkGradleTokensSaved = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile var readDedupeHits: Int = 0
        @Volatile var readDedupeBytesSaved: Long = 0L
        @Volatile var readDedupeTokensSaved: Long = 0L
        @Volatile var stickyWarmHits: Int = 0
        @Volatile var graphIndexedFiles: Int = 0
        @Volatile var graphNeighborhoodHits: Int = 0

        /** Önbelleksiz taban çizgisi: tüm giriş token'ları tam fiyattan sayılır (KV-cache tasarrufu kanıtı). */
        @Volatile var uncachedUsd: Double = 0.0

        /** İşçi araç adımı sayacı (benchmark `totalSteps`). */
        @Volatile var totalSteps: Int = 0

        /** Per-tool latency, error counts and KV-cache hit ratio (observational only). */
        val toolLatency = ToolLatencySummary()

        /** Paralel salt-okunur araç çağrıları telemetri sayaçlarını eşzamanlı günceller; tek kilit. */
        private val counterLock = Any()

        /** `(role, model)` anahtarlı kümülatif kullanım; [counterLock] altında güncellenir. */
        private val modelUsageByKey = LinkedHashMap<Pair<String, String>, ModelUsageEntry>()

        /** Deterministik sıralı (rol, model) model kırılımı kopyası. */
        fun modelBreakdownSnapshot(): List<ModelUsageEntry> =
            synchronized(counterLock) {
                modelUsageByKey.values
                    .map { it.copy() }
                    .sortedWith(compareBy<ModelUsageEntry> { it.role.lowercase(Locale.ROOT) }.thenBy { it.model.lowercase(Locale.ROOT) })
            }

        fun modelBreakdownJson(): JSONArray {
            val arr = JSONArray()
            modelBreakdownSnapshot().forEach { arr.put(it.toJson()) }
            return arr
        }

        /** İlk yeşil Gradle/test turu; hiç yeşil görülmediyse null. */
        @Volatile var firstGreenTestTurn: Int? = null

        /** RTK çıktı azaltma muhasebesi: modele gönderilmeyen gerçek bayt. */
        val rtk = OutputTrimLedger.Ledger()

        /** Okuma/arama tekilleştirme muhasebesi. */
        val dedup = ReadDedupLedger()

        fun recordStep() {
            synchronized(counterLock) { totalSteps++ }
        }

        fun recordGreenTest(turn: Int) {
            synchronized(counterLock) {
                if (firstGreenTestTurn == null && turn > 0) firstGreenTestTurn = turn
            }
        }

        fun recordRtkGradleSavings(
            bytes: Int,
            tokens: Int,
        ) {
            rtkGradleBytesSaved.addAndGet(bytes.coerceAtLeast(0).toLong())
            rtkGradleTokensSaved.addAndGet(tokens.coerceAtLeast(0).toLong())
        }

        fun recordReadDedupe(
            bytes: Int,
            tokens: Int,
        ) {
            synchronized(counterLock) {
                readDedupeHits++
                readDedupeBytesSaved += bytes.coerceAtLeast(0)
                readDedupeTokensSaved += tokens.coerceAtLeast(0)
            }
        }

        fun recordStickyDecision(isWarm: Boolean) {
            if (isWarm) synchronized(counterLock) { stickyWarmHits++ }
        }

        fun record(
            ring: WheelRing,
            binding: VpsModelBinding,
            usage: Usage,
        ) {
            record(ring, binding, usage, roleOverride = null)
        }

        fun record(
            ring: WheelRing,
            binding: VpsModelBinding,
            usage: Usage,
            roleOverride: String?,
        ) = synchronized(counterLock) {
            if (ring == WheelRing.INNER_STRATEGY) innerTurns++ else outerTurns++
            val inTok = usage.input.coerceAtLeast(0L)
            val outTok = usage.output.coerceAtLeast(0L)
            val cachedTok = usage.cached.coerceAtLeast(0L)
            inputTokens += inTok
            outputTokens += outTok
            cachedTokens += cachedTok
            toolLatency.recordLlmUsage(inTok, cachedTok)
            var callUsd = 0.0
            if (!isZeroMarginalCostEndpoint(binding.baseUrl, binding.model, binding.provider)) {
                val price = Pricing.defaultFor(binding.model)
                val reported = usage.actualUsd?.takeIf { it.isFinite() && it > 0.0 }
                callUsd = reported ?: Pricing.cost(usage, price)
                estimatedUsd += callUsd
                // Taban çizgisi: cached=0 ve sağlayıcının bildirdiği maliyet yok sayılır.
                uncachedUsd +=
                    Pricing.cost(
                        Usage(input = usage.input, output = usage.output, cached = 0L, thoughts = usage.thoughts),
                        price,
                    )
            }
            val roleKey =
                roleOverride?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
                    ?: binding.role
                        .trim()
                        .lowercase(Locale.ROOT)
                        .ifBlank { "agent" }
            val modelKey = binding.model.trim().ifBlank { "bilinmeyen-model" }
            synchronized(counterLock) {
                val entry = modelUsageByKey.getOrPut(roleKey to modelKey) { ModelUsageEntry(roleKey, modelKey) }
                entry.calls++
                entry.inputTokens += inTok
                entry.cachedTokens += cachedTok
                entry.outputTokens += outTok
                entry.estimatedUsd += callUsd
            }
        }

        /** What a clip of a video model cost. It has no tokens, so it saved none either. */
        fun recordFootage(
            model: String,
            usd: Double,
        ) = synchronized(counterLock) {
            estimatedUsd += usd
            uncachedUsd += usd
            val entry = modelUsageByKey.getOrPut(FilmCamera.ROLE to model) { ModelUsageEntry(FilmCamera.ROLE, model) }
            entry.calls++
            entry.estimatedUsd += usd
        }

        /**
         * Swarm sub-worker findings handed to this job's single-branch worker. Scoped to the job (not the shared
         * runner) so concurrent jobs never see each other's summary.
         */
        @Volatile var swarmIntegrationSummary: String = ""
    }

    private val activeJobCount = AtomicInteger(0)

    /** Where the last job's model was asked. */
    @Volatile private var lastModelAddress: okhttp3.HttpUrl? = null

    override fun warmUp(
        repo: String,
        baseBranch: String,
        githubToken: String,
    ) {
        // Whatever the server says to this, the connection is open afterwards and the next call goes over it.
        lastModelAddress?.resolve("/")?.let { address ->
            runCatching { Http.streamClient(WARM_UP_TIMEOUT_MS, base = httpClient).newCall(Request.Builder().url(address).head().build()).execute().close() }
        }
        VpsLocalTools(File(workspacesRoot, "warm-up"), githubApiBase = githubApiBase, httpClient = httpClient, envProvider = envProvider).warmUp(repo, baseBranch, githubToken)
    }

    override suspend fun run(ctx: VpsJobContext) {
        activeJobCount.incrementAndGet()
        try {
            // The messages of a chat share a scope, so a model that took over stays warm for the next one.
            withContext(JobPinScope(ctx.spec.conversation?.id ?: ctx.jobId)) { JobRun(ctx).execute() }
        } finally {
            activeJobCount.decrementAndGet()
        }
    }

    private enum class TurnResult { NEXT, STOP_DELIVERY }

    private enum class DeliveryStep { RETRY, STOP }

    /**
     * One job's run. Its shared state (roles, routers, guards, the worker loop's counters and the delivery
     * results) lives in properties, so each phase of the job can be its own method.
     */
    private inner class JobRun(
        val ctx: VpsJobContext,
    ) {
        val spec = ctx.spec

        /**
         * Every switch this job reads goes through this lookup, which shadows the runner-wide [envProvider] for the
         * whole job. The job's `harnessFlags` override the process environment for the keys they set (A/B runs).
         */
        val envProvider: (String) -> String? = HarnessFlagOverrides(spec.harnessFlags).wrap(this@VpsWheelJobRunner.envProvider)
        val adversarialReviewer = VpsAdversarialReviewer()
        val effectiveGithubToken = VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)

        init {
            if (spec.githubToken.isBlank() && effectiveGithubToken.isNotBlank()) {
                spec.githubToken = effectiveGithubToken
            }
        }

        init {
            require(!spec.newBranch.equals("main", ignoreCase = true)) {
                "KIRMIZI ÇİZGİ: main dalına iş koşulamaz"
            }
        }

        init {
            require(!spec.newBranch.equals("master", ignoreCase = true)) {
                "KIRMIZI ÇİZGİ: master dalına iş koşulamaz"
            }
        }

        init {
            require(spec.baseBranch == "main") {
                "KIRMIZI ÇİZGİ: VPS coding job yalnızca main tabanını kullanabilir (${spec.baseBranch})"
            }
        }

        init {
            require(!spec.newBranch.equals(spec.baseBranch, ignoreCase = true)) {
                "KIRMIZI ÇİZGİ: hedef dal taban dalla aynı olamaz (${spec.baseBranch})"
            }
        }

        val telemetry = JobTelemetry(startedAtMs = watchdogClock())
        /** Per-job harness helpers (P21b/P21c/P20b). Every flag defaults OFF; each helper is fail-open. */
        val harness = HarnessWiring(envProvider = envProvider)
        var roles = resolveRoles(spec)

        // Cascade: the worker starts on the cheapest model and moves up a tier when it keeps failing verification.
        val escalationTiers = spec.escalationTiers()
        var cascadeTier = 0

        /** Moves the worker to the next escalation tier; false when there is none left. */
        fun escalateWorker(
            reason: String,
            workerMessages: AppendOnlyTail,
        ): Boolean {
            val next = escalationTiers.getOrNull(cascadeTier) ?: return false
            val from = roles.outer.model
            cascadeTier++
            roles = roles.copy(outer = next.copy(role = "worker"))
            ctx.emit(
                "cascade_escalate",
                JSONObject()
                    .put("tier", cascadeTier)
                    .put("tiers", escalationTiers.size)
                    .put("from", from)
                    .put("to", next.model)
                    .put("reason", reason)
                    .put("message", "Kademe $cascadeTier/${escalationTiers.size}: $from -> ${next.model} ($reason)"),
            )
            workerMessages +=
                JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        "[CASCADE] Önceki model takıldı ($reason). Daha güçlü bir modele geçildi: mevcut değişiklikleri " +
                            "ve hata çıktısını yeniden değerlendir, kök nedeni düzelt.",
                    )
            return true
        }

        var freeRouter: FreeTierPoolRouter? = null
        var freeActiveEndpointId: String? = null
        // ONNX MiniLM (384) when TESSERA_EMBEDDING_MODEL_DIR + SHA-256 are valid; otherwise JVM hash backend (768).
        val backend = OnnxMiniLmEmbeddingBackend.sharedOrFallback(envProvider)
        val targetDims = (backend as? OnnxMiniLmEmbeddingBackend)?.dims ?: CoreEmbeddingBackend.DEFAULT_TARGET_DIMS
        val mmu = NpuVirtualMemoryMmu(embeddingManager = backend, targetDim = targetDims)
        // Per-job harness thresholds (D9). The env var is read once per job; unset, blank or invalid means the defaults.
        val envThresholds =
            envProvider(HARNESS_THRESHOLDS_ENV)?.takeIf { it.isNotBlank() }?.let { HarnessThresholds.fromJson(it) }
        val thresholds = envThresholds ?: HarnessThresholds.DEFAULT
        val bus = SemanticWheelBus(embeddingManager = backend, targetDim = targetDims, memoryMmu = mmu, thresholds = thresholds)
        val gearCtl = WheelGearAndThinkingController()
        val watchdog =
            ExecutionWatchdog(
                hardStopStagnationMs = envThresholds?.watchdogHardStopMs ?: watchdogHardStopMs,
                clock = watchdogClock,
                thresholds = thresholds,
            )
        val recovery =
            AutoRecoveryPolicy(
                maxWorkerRounds = thresholds.autoRecoveryWorkerRounds,
                maxArchitectRounds = thresholds.autoRecoveryArchitectRounds,
                maxBuildWorkerRounds = thresholds.autoRecoveryBuildWorkerRounds,
            )
        val workdir = File(workspacesRoot, ctx.jobId)
        val tools =
            toolsFactory?.invoke(spec, workdir)
                ?: VpsLocalTools(
                    workdir,
                    githubApiBase = githubApiBase,
                    httpClient = httpClient,
                    envProvider = envProvider,
                    lspClient = HotSandboxLspClient.fromEnv(envProvider, spec.repo, spec.baseBranch, httpClient),
                )
        private val coreChosen = spec.film != null || CoreHarness.isEnabled(spec, envProvider, coreByDefault)

        /** What the core changed in the worktree of this job. */
        private val change = changeIn(workdir, tools)

        /** True once the core works on this job. */
        private var coreRuns = false

        /** The chat this job is a message of. A job that only reads or measures stands for itself. */
        private val chat =
            spec.conversation?.takeIf { coreChosen && !spec.evalOnly && !spec.readOnly }?.let { conversation ->
                val git = gitOf(tools)
                JobConversation(conversation, spec.repo, conversations, TreeState(workdir, git = git).apply { wanted = tools::isAskedFor }, git, OnGitHub(), ::withoutSecrets, watchdogClock, resumed = spec.resumeHeadSha.isNotBlank() && spec.film == null, change::fork, isFilm = spec.film != null)
            }

        private inner class OnGitHub : ChatPullRequests {
            override suspend fun stateOf(url: String): PullRequestState? = tools.pullRequest(spec.repo, url, spec.githubToken)?.also { newestSeen = it.head }?.state

            override suspend fun close(url: String): Boolean = tools.setPullRequestOpen(spec.repo, url, open = false, spec.githubToken)

            override suspend fun reopen(url: String): Boolean = tools.setPullRequestOpen(spec.repo, url, open = true, spec.githubToken)

            override suspend fun sendBack(
                branch: String,
                then: String,
            ): Boolean = tools.pushEarlierState(spec.repo, branch, then, spec.githubToken)
        }

        /** The newest commit of the pull request that GitHub was last asked for. */
        private var newestSeen = ""

        /** What the user asks for. The prompt of a chat message also tells what came before, for the loops that keep no conversation. */
        private val task = if (chat == null) spec.prompt else spec.conversation!!.message

        /** How GitHub's checks stand on the pull request that the chat goes on with. Asked for while the worktree is made. */
        private var ciNow: Deferred<CiReport.Report?>? = null
        private val ciReport by lazy { CiReport(githubApiBase, httpClient) { tools.redactSensitiveText(it, sensitiveValues) } }

        private suspend fun lookAtCi(commit: String) {
            val token = VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)
            ciNow = CoroutineScope(currentCoroutineContext()).async(Dispatchers.IO) { ciReport.of(spec.repo, commit, token, CiReport.LOOK_MS) }
        }

        /** [task] in the words of the code, for a search. Asked for while the worktree is made. */
        private var requestWords: Deferred<RequestWords.Words?>? = null

        private suspend fun askForWords() {
            val worker = roles.outer
            // A film has skills of its own and no code to look through.
            if (spec.film != null || !coreSwitches(worker).isOn("places", LayerCost.FREE) || spec.conversation?.goesBackOnly == true || !RequestWords.isWorthASearch(task)) return
            val question = RequestWords.question(task, goesOn = chat?.goesOn == true)
            requestWords =
                CoroutineScope(currentCoroutineContext()).async(Dispatchers.IO) {
                    if (question == null) return@async RequestWords.Words(task)
                    try {
                        withTimeoutOrNull(RequestWords.LIMIT_MS) { inWordsOfTheCode(question, worker) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // The search only helps. What is wrong with the model shows at the first real call.
                        null
                    }
                }
        }

        private suspend fun inWordsOfTheCode(
            question: List<JSONObject>,
            worker: VpsModelBinding,
        ): RequestWords.Words? {
            val resp =
                callLlmMessages(
                    watchdog = watchdog,
                    binding = worker,
                    messages = question,
                    decision = gearCtl.resolveTurnEffort(WheelGearAndThinkingController.TurnEffortContext(modelId = worker.model, roleEffortOverride = "low")),
                    secretMasker = secretMasker,
                    immutablePrefixCount = 1,
                    allowEmptyResponse = true,
                    maxOutputTokens = RequestWords.MAX_TOKENS,
                )
            telemetry.record(WheelRing.INNER_STRATEGY, resp.servedBy ?: worker, resp.usage, roleOverride = RequestWords.ROLE)
            return RequestWords.read(resp.text)
        }

        /** Where in the code [task] belongs, when it does not say so itself; blank when nothing fits. */
        private suspend fun placesOfTheTask(): String {
            val words = requestWords?.await()?.takeIf { it.areOfCode }?.text ?: return ""
            val startedAt = watchdogClock()
            val git = { args: List<String> -> tools.runCommandInFull(args).let { TreeState.Result(it.exitCode, it.output) } }
            val tree = TreeState(workdir, git = git)
            val search = PlaceSearch(workdir, tree::files, git, (if (spec.evalOnly) null else meaning())?.of(workdir, tree::contents))
            val found = runCatching { search.find(words) }.getOrNull() ?: return ""
            val text = search.describe(words, found)
            if (text.isEmpty()) return ""
            val names = found.files.take(PlaceSearch.FILES_SHOWN)
            ctx.emit(
                "places",
                JSONObject()
                    .put("files", JSONArray(names))
                    .put("words", tools.redactSensitiveText(words, sensitiveValues))
                    .put("byMeaning", found.usedMeaning)
                    .put("durationMs", watchdogClock() - startedAt)
                    .put("message", "İsteğin koddaki yeri arandı: ${names.take(3).joinToString(", ") { it.substringAfterLast('/') }}"),
            )
            return text
        }

        /** The skills of the library that are about the kind of work of [task], ready to be read; blank when none is. */
        private suspend fun skillsForTheTask(): String {
            val library = abilities?.library?.takeUnless { spec.evalOnly } ?: return ""
            val words = requestWords?.await()?.text ?: return ""
            val fitting = runCatching { library.fitting(words) }.getOrDefault(emptyList())
            val text = library.offer(fitting, workdir)
            if (text.isEmpty()) return ""
            ctx.emit("skills_offered", JSONObject().put("names", JSONArray(fitting.map { it.name })).put("message", "Kitaplıktan uygun beceri: ${fitting.joinToString(", ") { it.name }}"))
            return text
        }

        /** What the user may ask for next about the open pull request: whether it still fits the base branch, and what its checks say. */
        private suspend fun howThePullRequestStands(): String {
            val base = spec.baseBranch
            val clash = BaseMerge(workdir, tools::runCommandInFull).conflictsWith(tools.baseRef(base))
            val notes =
                listOfNotNull(
                    clash.takeIf { it.isNotEmpty() }?.let {
                        "The pull request conflicts with the newest $base in ${it.joinToString(", ")}. To solve that, run git merge $base, keep what both sides wanted in these files and call finish; the merge is then committed for you."
                    },
                    ciNow?.await()?.putInto(workdir),
                )
            return if (notes.isEmpty()) "" else "[harness] ${notes.joinToString("\n")}"
        }

        /** What the user attached to [task]. */
        private val pictures = if (chat == null) emptyList() else spec.conversation!!.pictures
        private var pictureWords: String? = null

        /** Blank when [worker] sees the pictures itself, or when there are none. */
        private suspend fun picturesInWords(worker: VpsModelBinding): String {
            if (pictures.isEmpty() || VisionModels.canSee(worker.model)) return ""
            return pictureWords ?: inWords(UserMessage(task, pictures), worker).also { pictureWords = it }
        }

        private fun gitOf(tools: VpsLocalTools): (List<String>) -> TreeState.Result = { args -> tools.runCommandInFull(args).let { TreeState.Result(it.exitCode, it.output) } }

        private fun changeIn(
            root: File,
            tools: VpsLocalTools,
        ) = JobChange(root, spec.baseBranch.trim(), tools::fetchedBase, gitOf(tools)).apply { wanted = tools::isAskedFor }

        private val turnChangedPaths = TurnChangedPaths(tools::changedPaths)
        val criticVerifierContext = CriticVerifierContext()
        var fileMutatingTurns = 0
        val resumeService =
            JobResumeService(checkpointStore) { worktree, branch, checkpointTurn ->
                val wip =
                    tools.commitAndPushWipCheckpoint(
                        newBranch = branch,
                        baseBranch = spec.baseBranch,
                        repo = spec.repo,
                        githubToken = spec.githubToken,
                        branchPrefix = spec.branchPrefix,
                        readOnly = spec.readOnly,
                        pushToRemote = spec.pushWipCheckpoint,
                        commitMessage = JobResumeService.commitMessage(checkpointTurn),
                    )
                if (!wip.committed) null
                else wip.commitSha.ifBlank { tools.runCommand(listOf("git", "rev-parse", "HEAD")).output.trim() }.ifBlank { null }
            }
        /** Godot repositories: the headless checks from the repo's own CI, run as the local verifier (no Gradle wrapper). */
        var godotPlan: GodotToolchain.Plan? = null
        var godotSkipped = false
        val history = mutableListOf<ChatMessage>()
        var repoRulesBlock = ""
        var rateLimit429Count = 0
        var loopBreakerHits = 0
        var jobSummaryEmitted = false
        /** D12: the planner error that caused a planner bypass in this job, if any. Shown in the job summary. */
        private var plannerFailureTrace: PlannerFailureTrace? = null

        /** The last few tool calls, so a failed job's summary can say what it was doing when it stopped. */
        val recentToolCalls = ArrayDeque<JobFailureSummaryFormatter.ToolCall>()

        fun noteRecentToolCall(name: String, argument: String, exitCode: Int?) {
            synchronized(recentToolCalls) {
                recentToolCalls.addLast(JobFailureSummaryFormatter.ToolCall(name, argument.take(300), exitCode))
                while (recentToolCalls.size > RECENT_TOOL_CALLS_KEPT) recentToolCalls.removeFirst()
            }
        }
        val readSearchCounts = HashMap<Pair<String, String>, ReadSearchEntry>()

        // Paralel salt-okunur araç çağrıları dedup/okuma sayaçlarını eşzamanlı günceller; tek kilit.
        val readSearchLock = Any()
        val gradleGuard = GradleLoopGuard(task)
        val shellLoopGuard =
            RunShellLoopGuard(
                threshold = thresholds.runShellSteerThreshold,
                hardStopThreshold = thresholds.runShellHardStopThreshold,
            )
        // P27c: soft and urgent run_shell nudges, counted by shellLoopGuard with the guard's own thresholds.
        val runShellNudge =
            RunShellLoopNudgeInjector(
                RunShellLoopNudgePolicy(
                    softNudgeThreshold = shellLoopGuard.threshold,
                    hardStopThreshold = shellLoopGuard.hardStopThreshold,
                ),
            )
        val gitErrorLoopDetector = GitErrorLoopDetector()

        // SpinBreaker: iş-ömürlü, epoch/handoff ile sıfırlanmaz. Varsayılan Shadow (enforce=false).
        val spinBreaker =
            SpinBreakerDetector(
                threshold = spec.clampedSpinBreakerThreshold(),
                enforce = spec.spinBreakerEnforce,
                maxHandoffs = spec.clampedSpinBreakerMaxHandoffs(),
            )
        val readDeduplicator = SessionReadDeduplicator()
        val speculativeEditGuard = SpeculativeEditGuardSession.forWorktree(workdir, ctx.jobId, blindEditPolicy)
        val explorationBudgetGuard =
            ExplorationBudgetGuard(
                warnThreshold = envThresholds?.explorationWarnSteps ?: explorationBudgetWarnThreshold,
                blockThreshold = envThresholds?.explorationBlockSteps ?: explorationBudgetBlockThreshold,
                blockDuplicateReads = explorationDuplicateReadBlock,
            )
        val toolCallLoopGuard = ToolCallLoopGuard(thresholds.toolCallLoopThreshold)
        var lastVerifyFailureCount: Int? = null
        val knowledgeGraph = RepoKnowledgeGraph()
        val sensitiveValues =
            (listOf(spec.githubToken, spec.apiKey) + spec.bindings.map { it.apiKey } + spec.freeTierPool.map { it.apiKey })
                .filter { it.isNotBlank() }
                .distinct()
        val secretMasker = InMemorySecretMasker(knownSecrets = sensitiveValues)
        var allowWipCheckpointOnStop = true
        var telemetryFlushed = false

        // Benchmark kaydı için teslim edilen Draft PR adresi (catch bloğundan da görünür).
        var benchmarkPrUrl: String? = null
        var cleanCompletedWithDraftPr = false

        // Yapılandırılmış cross-model devir: tur boyunca biriken deterministik paket defteri.
        val handoffLedger =
            HandoffLedger(
                goal = task,
                lockedConstraints =
                    buildList {
                        add("allowAutoMerge=false")
                        add("main/master dalına push yok; hedef yalnızca ${spec.newBranch}")
                        add("applicationId com.suarez.coder ve app/coder.keystore değişmez")
                        if (spec.readOnly) add("readOnly=true: dosya yazma/commit/push yok")
                    },
            )

        // ---- Worker loop and delivery state ----
        var hasBackpressure = false
        var gradleStreak = 0

        /** Provider of the worker call that last succeeded; used only when complexity routing is on. */
        var lastWorkerProvider: String? = null
        /** P2-2: binding that served the last routed turn, and whether that turn had to fail over. */
        var lastServedWorker: VpsModelBinding? = null
        var lastTurnFailedOver: Boolean = false
        var ktlintRepairTurns = 0
        var verifierRepairAttempts = 0
        var checklistNudges = 0
        val checklistGate = RequirementChecklistGate.fromPrompt(task)
        val workerSummaries = ArrayList<String>()
        val allTouchedFiles = LinkedHashSet<String>()
        var verified = false
        var baseCommitSha = ""
        var turn = 0
        var toolStep = 0
        var selfReview = ""
        var gradleSummary = ""
        var gateBlockFeedback: String? = null
        val turnBudget = (spec.maxWorkerTurns ?: maxWorkerTurns).coerceIn(1, 200)
        var deliveryPass = true
        var rebaseAttempts = 0
        var ciRepairs = 0
        var heldPrUrl: String? = null
        var heldCiStatus = VpsGitHubCiWatcher.STATUS_SKIPPED
        /** PR açıldıktan sonra doğrulanmamış işçi turu sayısı ve üst üste araçsız-mesajsız tur sayısı (P22b). */
        var postPrWorkerTurns = 0
        var postPrNoToolStreak = 0
        /** Decided before the push: a trusted repo's job does not wait for CI (see [CiParityLedger]). */
        var backgroundCi = false
        var ciParityRecorded = false
        var heldFailingChecks = emptyList<String>()
        var heldSha = ""
        var heldDiff = ""
        var heldSecurity = ""
        var heldProof = ""
        var heldStopNote = ""
        var heldMerged = false
        var heldMergeSha = ""
        var heldPrNumber = 0
        var heldReleaseUrl = ""
        var heldReleaseTag = ""
        var heldSecurityBlocked = false
        var heldCriticBlocked = false
        var heldGradleExit = -1
        var criticReviewSummary =
            if (!spec.enableCriticReview) {
                "SKIPPED — devre dışı"
            } else {
                "SKIPPED — uygun bağımsız Critic binding yok"
            }
        var criticRepairCycles = 0
        var mutationSummary = ""
        var visualProofReport: com.suarez.coder.proof.VisualProofReport? = null
        val fixedCriticFindings = ArrayList<VpsAdversarialReviewer.Finding>()
        var forceWithLeasePush = false
        val ciWatch =
            ciWatcher ?: VpsGitHubCiWatcher(
                httpClient = httpClient,
                githubApiBase = githubApiBase,
                envProvider = envProvider,
                commandRunner = VpsLocalTools.CommandRunner { args, _ -> tools.runCommand(args) },
            )

        fun emitHandoff(
            from: String,
            to: String,
            packet: ModelHandoffPacket,
        ) {
            val json = packet.toJson()
            ctx.emit(
                "handoff",
                JSONObject()
                    .put("from", from)
                    .put("to", to)
                    .put("chars", json.length)
                    .put("packet", json)
                    .put("message", "Handoff · $from → $to"),
            )
        }

        fun emitVerifierResult(
            tool: String,
            command: String,
            buildRoot: File?,
            exitCode: Int,
            output: String,
        ) {
            criticVerifierContext.capture(
                tool = tool,
                command = command,
                buildRoot = BuildRootDetector.displayPath(workdir, buildRoot),
                exitCode = exitCode,
                output = output,
            )
            ctx.emit(
                "verifier_result",
                JSONObject()
                    .put("tool", tool)
                    .put("command", command)
                    .put("buildRoot", BuildRootDetector.displayPath(workdir, buildRoot))
                    .put("exitCode", exitCode)
                    .put("passed", exitCode == 0)
                    .put("summary", output.take(1_000))
                    .put("message", "Doğrulama ($tool): exit=$exitCode · ${if (exitCode == 0) "geçti" else "başarısız"}"),
            )
        }

        fun checkpointWip(force: Boolean): JobCheckpoint? {
            if (spec.readOnly || spec.evalOnly) return null
            val checkpoint =
                runCatching {
                    resumeService.checkpoint(
                        jobId = ctx.jobId,
                        repo = spec.repo,
                        baseBranch = spec.baseBranch,
                        branch = spec.newBranch,
                        turn = turn,
                        fileMutatingTurn = fileMutatingTurns,
                        worktreePath = workdir,
                        prompt = spec.prompt,
                        force = force,
                    )
                }.getOrNull() ?: return null
            ctx.emit(
                "wip_checkpoint",
                JSONObject()
                    .put("branch", checkpoint.branch)
                    .put("commitSha", checkpoint.headSha)
                    .put("headSha", checkpoint.headSha)
                    .put("turn", checkpoint.turn)
                    .put("committed", true)
                    .put("pushed", false)
                    .put("message", "WIP checkpoint kaydedildi: tur ${checkpoint.turn} · ${checkpoint.headSha.take(12)}"),
            )
            return checkpoint
        }

        fun noteFileMutatingTurn() {
            fileMutatingTurns++
            if (fileMutatingTurns % JobResumeService.DEFAULT_CHECKPOINT_TURN_INTERVAL == 0) checkpointWip(force = false)
        }

        fun emitJobSummary(
            status: String,
            elapsedMs: Long,
            lastError: String? = null,
            timedOut: Boolean = false,
            wipBranch: String? = null,
            wipCommitSha: String? = null,
        ) {
            if (jobSummaryEmitted) return
            jobSummaryEmitted = true
            val modified = (allTouchedFiles + runCatching { tools.changedPaths() }.getOrDefault(emptyList())).distinct()
            val payload =
                JobOutcomeSummary(
                    status = status,
                    lastError = lastError,
                    rateLimit429Count = rateLimit429Count,
                    loopBreakerHits = loopBreakerHits,
                    timedOut = timedOut,
                    modifiedFiles = modified,
                    durationMs = elapsedMs,
                    costUsd = telemetry.estimatedUsd,
                    plannerFailure = plannerFailureTrace,
                ).toJson()
            runCatching {
                JobFailureSummaryFormatter.summarize(
                    JobFailureSummaryFormatter.Input(
                        status = status,
                        lastError = lastError,
                        timedOut = timedOut,
                        rateLimit429Count = rateLimit429Count,
                        loopBreakerHits = loopBreakerHits,
                        modifiedFiles = modified,
                        wipBranch = wipBranch,
                        wipCommitSha = wipCommitSha,
                        recentToolCalls = synchronized(recentToolCalls) { recentToolCalls.toList() },
                        durationMs = elapsedMs,
                        costUsd = telemetry.estimatedUsd,
                    ),
                )
            }.getOrNull()?.let { payload.put("failureSummary", it.toJson()) }
            runCatching {
                payload.put("toolLatency", telemetry.toolLatency.toJson())
                payload.put("toolLatencyText", telemetry.toolLatency.format())
            }
            ctx.emit("job_summary", payload)
        }

        suspend fun execute() {
            try {
                telemetry.swarmIntegrationSummary = ""
                ctx.checkpoint()
                // ---- Free Tier Modu: sert ücretsiz izolasyon + fail-fast + proaktif rotasyon ----
                // freeTierMode == false (varsayılan) iken bu blok hiç çalışmaz → Normal Mode bit-bit değişmez.
                if (spec.freeTierMode) {
                    // AMD Token Lab profilleri (havuz girdisi veya modelBindings) ücretsiz uç olarak çözülür.
                    // Ücretli sağlayıcılar çözümleyicide havuzdan çıkarılır; kalan ücretsiz uç yoksa iş başlamaz.
                    val resolution = FreeTierEndpointResolver.resolve(spec)
                    if (resolution.endpoints.isEmpty()) {
                        throw FreeTierPoolException(resolution.noEndpointMessage())
                    }
                    val router = FreeTierPoolRouter(resolution.endpoints.map { it.toCoreFreeEndpoint() })
                    val selection = router.selectOrThrow()
                    val outerBinding = selection.endpoint.toFreeBinding("worker")
                    roles =
                        ResolvedRoles(
                            inner = selection.endpoint.toFreeBinding("planner"),
                            outer = outerBinding,
                            architect = selection.endpoint.toFreeBinding("architect"),
                        )
                    freeRouter = router
                    freeActiveEndpointId = selection.endpoint.id
                    ctx.emit(
                        "free_tier",
                        JSONObject()
                            .put("active", selection.endpoint.id)
                            .put("activeLabel", selection.endpoint.label)
                            .put("provider", selection.endpoint.provider)
                            .put("model", selection.endpoint.model)
                            .put("rotationCount", 1)
                            .put("droppedPaid", JSONArray(resolution.droppedPaid))
                            .put("skipped", JSONArray(resolution.skipped))
                            .put("status", router.status().renderSummary())
                            .put("message", "Free Tier Modu aktif · ${selection.endpoint.label} (ücretli uçlar kapalı)"),
                    )
                }
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "worktree")
                chat?.begin()?.let {
                    spec.newBranch = it
                    if (newestSeen.isNotBlank() && !chat.takesBack) lookAtCi(newestSeen)
                }
                if (spec.film != null) {
                    executeFilm(spec.film)
                    return
                }
                if (coreChosen) askForWords()
                tools.prepareWorktree(
                    repo = spec.repo,
                    baseBranch = spec.baseBranch,
                    githubToken = spec.githubToken,
                    targetBranch = spec.newBranch,
                )
                ctx.showPathsOf(ProjectPaths(workdir, gitOf(tools)))
                baseCommitSha =
                    tools.runCommand(listOf("git", "rev-parse", "--verify", "refs/heads/${spec.baseBranch}^{commit}"))
                        .takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
                if (spec.conversation?.goesBackOnly == true) {
                    goBackOnly()
                    return
                }
                if (spec.resumeHeadSha.isNotBlank()) {
                    require(spec.resumeHeadSha.matches(Regex("[0-9a-fA-F]{7,64}"))) { "Resume checkpoint SHA geçersiz" }
                    val resumed = tools.runCommand(listOf("git", "checkout", "-B", spec.newBranch, spec.resumeHeadSha))
                    if (resumed.exitCode != 0) {
                        throw IllegalStateException("Resume checkpoint açılamadı: ${resumed.output.take(200)}")
                    }
                }
                if (spec.evalOnly && spec.evalBaseSha.isNotBlank()) {
                    val co = tools.checkoutDetached(spec.evalBaseSha)
                    if (co.exitCode !=
                        0
                    ) {
                        throw IllegalStateException(
                            "Değerlendirme commit'i bulunamadı (${spec.evalBaseSha.take(12)}): ${co.output.take(200)}",
                        )
                    }
                    // The answer is a later commit of the same repository: cut the history before the agent starts.
                    val iso = tools.isolateHistoryForEval()
                    if (iso.exitCode != 0) throw IllegalStateException("Değerlendirme geçmişi ayrılamadı: ${iso.output.take(200)}")
                    baseCommitSha = tools.runCommand(listOf("git", "rev-parse", "HEAD")).output.trim()
                }
                // Generate compact symbol map and inherit repository rules after the worktree exists (non-fatal, bounded).
                // The ranked map goes into the static prefix (below); the legacy alphabetical dump is the fallback.
                if (!com.suarez.coder.vps.symbols.RankedRepoMap.isEnabled(envProvider)) runCatching {
                    val symbolMap = com.suarez.coder.vps.symbols.RepoSymbolMapGenerator.generate(
                        rootPath = workdir.absolutePath,
                        maxChars = 32_000,
                    )
                    if (symbolMap.isNotBlank()) history.add(ChatMessage.User("[SYMBOL_MAP]\n$symbolMap"))
                }
                repoRulesBlock = runCatching { RepoRulesLoader.load(workdir) }.getOrDefault("")
                if (repoRulesBlock.isNotBlank()) history.add(ChatMessage.User(repoRulesBlock))
                ctx.emit(
                    "worktree",
                    JSONObject()
                        .put("path", workdir.absolutePath)
                        .put("baseBranch", spec.baseBranch)
                        .put("evalOnly", spec.evalOnly)
                        .put(
                            "message",
                            if (spec.evalOnly) {
                                "Değerlendirme worktree'si hazır · ${spec.evalBaseSha.take(
                                    12,
                                ).ifBlank { spec.baseBranch }}"
                            } else {
                                "Worktree hazır · ${spec.baseBranch}"
                            },
                        ),
                )
                // E10: warm the Gradle caches in the background while the model still reads. A replay job of the core does it
                // too, because it measures what a real job gets. A job that only reads builds nothing, and a chat message may
                // only want an answer, so there the warm-up waits for the first tool call.
                when {
                    spec.readOnly || chat != null -> Unit
                    coreChosen -> warmUpForCore()
                    !spec.evalOnly -> tools.startGradlePrewarm()
                }
                // CodeGraph index, in the background. Inert without the binary; eval jobs score a fixed snapshot, so skip them.
                // The core has no tool that reads it.
                if (!spec.evalOnly && !coreChosen) tools.codeGraph.startIndexInBackground()
                setUpGradleIfNeeded()
                setUpGodotIfNeeded()
                setUpCargoIfNeeded()
                tools.networkClosed = spec.evalOnly && envProvider(EVAL_NETWORK_FLAG) != "1"
                tools.userWords = (spec.conversation?.history.orEmpty().filter { it.fromUser }.map { it.text } + task).joinToString("\n")

                if (coreChosen && executeCore()) return
                spec.conversation?.pictures?.size?.takeIf { it > 0 }?.let {
                    ctx.emit("pictures", JSONObject().put("count", it).put("message", "Bu iş görsellere bakamayan döngüyle sürüyor; ekli görseller okunmadı"))
                }
                if (coreChosen || com.suarez.coder.vps.harness.MinimalCodingLoop.isEnabled(spec, envProvider)) {
                    executeMinimalHarness()
                    return
                }

                val gear =
                    gearCtl.selectGear(
                        WheelGearAndThinkingController.GearSelectionInput(
                            estimatedFileCount = 0,
                            requestText = spec.prompt,
                            gear2MinFiles = spec.gear2MinFiles,
                            gear2MaxFiles = spec.gear2MaxFiles,
                        ),
                    )
                ctx.emit(
                    "gear",
                    JSONObject()
                        .put("gear", gear.shortLabel)
                        .put("nodes", gear.activeNodes.joinToString(",") { it.name })
                        .put("message", "${gear.shortLabel} · Hazır"),
                )
                bus.publishToHub(WheelNode.ROUTER, SemanticWheelBus.HubArtifactKind.INTENT, "Görev niyeti", spec.prompt)

                // ---- NPU-Guided Hybrid Bridge: telefon NPU ipuçları (isteğe bağlı, geriye uyumlu) ----
                val npuHintsBlock = VpsJobSpec.renderNpuHintsBlock(spec.npuSemanticHints)
                val hintFiles = spec.npuSemanticHints?.optJSONArray("topFiles") ?: JSONArray()
                val hintPaths =
                    (0 until hintFiles.length()).mapNotNull {
                        hintFiles
                            .optJSONObject(it)
                            ?.optString("path")
                            ?.trim()
                            ?.takeIf { p -> p.isNotBlank() }
                    }
                if (npuHintsBlock.isNotBlank()) {
                    val hintLatencyMs = spec.npuSemanticHints?.optLong("latencyMs", 0L) ?: 0L
                    mmu.ledger.recordNpuSemanticHints(
                        "EmbeddingGemma 2 · ${hintPaths.size} dosya · $hintLatencyMs ms · " +
                            "önce windowed read_file ile incele: ${hintPaths.take(10).joinToString(", ")}",
                    )
                    bus.publishToHub(
                        WheelNode.ROUTER,
                        SemanticWheelBus.HubArtifactKind.INTENT,
                        "NPU semantik ipuçları",
                        npuHintsBlock.take(2_400),
                        hintPaths,
                    )
                    ctx.emit(
                        "npu_hints",
                        JSONObject()
                            .put("files", hintPaths.size)
                            .put("latencyMs", hintLatencyMs)
                            .put("message", "NPU semantik ipuçları yüklendi: ${hintPaths.size} dosya · $hintLatencyMs ms"),
                    )
                }

                // ---- Codebase Knowledge Graph (incremental, keyed by gitHash) ----
                val graphHashes =
                    runCatching {
                        parseGitLsFilesHashes(tools.runCommand(listOf("git", "ls-files", "-s")).output)
                    }.getOrDefault(emptyMap())
                val graphStats =
                    runCatching {
                        knowledgeGraph.indexWorktree(workdir, gitHashes = graphHashes)
                    }.getOrNull()
                telemetry.graphIndexedFiles = graphStats?.totalFiles ?: 0
                val graphHits =
                    runCatching {
                        knowledgeGraph.queryNeighborhood(spec.prompt, seedPaths = hintPaths, topK = 8, hops = 1)
                    }.getOrDefault(emptyList())
                telemetry.graphNeighborhoodHits = graphHits.size
                val graphBlock = knowledgeGraph.renderCompactNeighborhood(graphHits)
                val autoPrefetch = AutoContextPrefetchWiring.prefetchForWorker(workdir, spec.prompt)
                val starterPack =
                    if (spec.readOnly) {
                        TaskStarterPack.Pack(emptyList(), "")
                    } else {
                        runCatching { TaskStarterPack.build(workdir, spec.prompt, hintPaths, prefetchedFiles = autoPrefetch.files) }
                            .getOrDefault(TaskStarterPack.Pack(emptyList(), ""))
                            .let { it.copy(text = secretMasker.mask(it.text)) }
                    }
                // Files the starter pack showed whole may be rewritten with write_file without another read_file (P2-8).
                starterPack.fullFiles.forEach { tools.markFullyKnown(it) }
                if (starterPack.files.isNotEmpty()) {
                    ctx.emit(
                        "status",
                        JSONObject().put("message", "Başlangıç bağlamı: ${starterPack.files.size} dosya işçiye hazır verildi"),
                    )
                }

                // ---- P16F: AutoContextPrefetcher — prompt'ta anılan dosya/sembolleri işçiye hazır ver ----
                // Yalnızca >= 1 eşleşme varsa eklenir; hata olursa iş düşmez, blok boş kalır.
                if (autoPrefetch.matchedFiles >= 1) {
                    ctx.emit(
                        "status",
                        JSONObject()
                            .put("message", "Otomatik ön-getirme: ${autoPrefetch.matchedFiles} dosya bağlama hazır")
                            .put("telemetry", autoPrefetch.telemetry),
                    )
                }

                // ---- Değişmez Önek (Immutable Prefix): iş başında BİR KEZ dondurulur ----
                // Toolkit probe süreç boyunca önbelleklidir; yine de önek iş başında tek kez yakalanır ki
                // plan/işçi/mimar/critic tüm roller aynı bayt dizilimini kullansın (KV-cache öneki sabit).
                val repoMapBlock =
                    runCatching { com.suarez.coder.vps.symbols.RankedRepoMap.prefixBlock(workdir, envProvider) }.getOrDefault("")
                val lessonBlock =
                    if (CheapTierGate.isCheapTier(
                            roles.outer.model,
                            isZeroMarginalCostEndpoint(roles.outer.baseUrl, roles.outer.model, roles.outer.provider),
                        )
                    ) {
                        runCatching { LessonPrompt.select(spec.prompt, ctx.lessons) }.getOrDefault("")
                    } else {
                        ""
                    }
                val jobStaticPrefix = effectiveStaticPrefix() + repoMapBlock
                val jobStartSnapshot =
                    JobStartSnapshot.capture(
                        staticPrefix = jobStaticPrefix,
                        toolkitSummary = VpsToolkitProbe.cachedSummary(),
                        npuHintsBlock = npuHintsBlock,
                    )

                // ---- İç Halka (Strateji): plan turu + hiperçark önek yayını ----
                gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
                val snapshot = bus.broadcastContextSnapshot(jobStaticPrefix, mmu, query = spec.prompt)
                val planDecision =
                    gearCtl.resolveTurnEffort(
                        WheelGearAndThinkingController.TurnEffortContext(
                            modelId = roles.planner.model,
                            activeRing = WheelRing.INNER_STRATEGY,
                            wheelNode = WheelNode.PLANNER,
                            isPlanOrAuditTurn = true,
                        ),
                        recordTelemetry = true,
                    )
                val freeTierPlannerChain =
                    freeRouter?.let { freeTierFailoverCandidates(it, roles, roles.planner) }.orEmpty()
                val plannerEscalationCandidates =
                    if (freeRouter != null) {
                        freeTierPlannerChain
                    } else {
                        distinctAvailableFailoverCandidates(roles.planner, spec.escalationTiers())
                    }
                val plannerStallCandidates =
                    if (freeRouter != null) freeTierPlannerChain else plannerFailoverCandidates(spec, roles, roles.planner)
                val plannerFallback = plannerStallCandidates.firstOrNull() ?: roles.architect

                suspend fun callPlanner(
                    binding: VpsModelBinding,
                    escalationCandidates: List<VpsModelBinding>,
                    stallCandidates: List<VpsModelBinding>,
                ): LlmResponse =
                    callLlm(
                        watchdog,
                        binding,
                        jobStaticPrefix + PLAN_PROTOCOL,
                        secretMasker.mask(planUser(spec, snapshot, npuHintsBlock, graphBlock, repoRulesBlock)),
                        planDecision,
                        sse = { type, payload -> ctx.emit(type, payload) },
                        escalationCandidates = providerFailoverChain(binding, escalationCandidates, stallCandidates),
                        stallFailoverCandidates = stallCandidates,
                        freeRouter = freeRouter,
                    )
                val plannerSkipped = FastVerifyWiring.shouldSkipPlanner(spec.prompt)
                var plannerFailureCapture: PlannerFailureTrace? = null
                val planResult =
                    if (plannerSkipped) {
                        null
                    } else {
                        bus.executeNodeWithBypass(WheelNode.PLANNER, currentGear = gear) {
                            val (resp, usedBinding) =
                                recordPlannerFailure(onFailure = { trace -> plannerFailureCapture = trace }) {
                                roleTimeoutGuard.execute(
                                    role = "planner",
                                    fallbackModel = plannerFallback.model,
                                    primary = {
                                        val r = callPlanner(roles.planner, plannerEscalationCandidates, plannerStallCandidates)
                                        r to (r.servedBy ?: roles.planner)
                                    },
                                    fallback = {
                                        val remainingEscalations =
                                            plannerEscalationCandidates.filterNot { sameModelBinding(it, plannerFallback) }
                                        val remainingStalls =
                                            plannerStallCandidates.filterNot { sameModelBinding(it, plannerFallback) }
                                        val r = callPlanner(plannerFallback, remainingEscalations, remainingStalls)
                                        r to (r.servedBy ?: plannerFallback)
                                    },
                                    isBlank = { pair -> pair.first.text.isBlank() },
                                    onTimeout = { event -> ctx.emit("role_timeout", event.toJson()) },
                                )
                                }
                            telemetry.record(WheelRing.INNER_STRATEGY, usedBinding, resp.usage, roleOverride = "planner")
                            resp.text
                        }
                    }
                if (plannerSkipped) {
                    ctx.emit(
                        "bypass",
                        JSONObject()
                            .put("node", "PLANNER")
                            .put("reason", "prompt names at most three files or test names")
                            .put("message", "PLANNER atlandı · görev prompt'ta açıkça hedeflenmiş"),
                    )
                } else if (planResult?.bypassed == true) {
                    gearCtl.stepDownGear(planResult.reason)
                    ctx.emit(
                        "bypass",
                        JSONObject()
                            .put("node", "PLANNER")
                            .put("reason", planResult.reason)
                            .put("message", "PLANNER kısa devre · ${planResult.reason.take(80)}"),
                    )
                    // D12: keep the error type and message. A timeout or empty reply has no exception, so it is recorded as "bypass".
                    val trace = plannerFailureCapture ?: PlannerFailureTrace("bypass", planResult.reason)
                    plannerFailureTrace = trace
                    ctx.emit(
                        "planner_failed",
                        trace.toJson().put("message", "Planlayıcı başarısız (${trace.errorType}); görev doğrudan uygulanacak"),
                    )
                }
                val plan =
                    planResult?.value
                        ?: if (plannerSkipped) {
                            "Planner skipped for a small, explicitly targeted task. Implement directly from the prompt."
                        } else {
                            "Planlayıcı kısa devreyle atlandı; görev doğrudan uygulanacak:\n${spec.prompt.take(800)}"
                        }
                val planGrounding =
                    try {
                        FileLinePlanValidator.validate(plan, workdir)
                    } catch (t: Throwable) {
                        ValidationResult(
                            referencedCount = 0,
                            verifiedCount = 0,
                            missingPaths = emptyList(),
                            outOfRangeLines = emptyList(),
                            warningBlock =
                                "[PLAN_GROUNDING_WARNING]\nPlan dayanak doğrulaması çalıştırılamadı " +
                                    "(${t.javaClass.simpleName}); düzenlemeden önce read_file ile gerçek dosya ve satırları doğrula.",
                        )
                    }
                val planGroundingWarning = planGrounding.warningBlock
                if (planGroundingWarning.isNotBlank()) {
                    ctx.emit(
                        "plan_grounding_warning",
                        JSONObject()
                            .put("referenced", planGrounding.referencedCount)
                            .put("verified", planGrounding.verifiedCount)
                            .put("warning", planGroundingWarning.take(2_000))
                            .put("message", "Plan dayanakları doğrulanamadı; işçiden gerçek dosya ve satırları yeniden okuması istendi"),
                    )
                }
                bus.publishToHub(WheelNode.PLANNER, SemanticWheelBus.HubArtifactKind.PLAN, "Tur planı", plan)
                ctx.emit(
                    "plan",
                    JSONObject()
                        .put("summary", plan.take(1_500))
                        .put("prefixSha256", snapshot.prefixSha256)
                        .put("thinking", planDecision.wireValue)
                        .put("message", "Plan hazır (${planDecision.wireValue})"),
                )
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "plan")

                // ---- Paralel Swarm DAG v2: açık opt-in veya AutoSwarmHeuristic çok-paketli kararla ----
                // Architect DAG üretemezse veya doğrulama düşerse `swarm_fallback` yayınıp akış aynen sürer.
                var swarmTouchedFiles: List<String> = emptyList()
                val swarmActivation =
                    FastVerifyWiring.resolveSwarmActivation(
                        spec = spec,
                        plan = plan,
                        activeJobs = activeJobCount.get(),
                        maxConcurrentJobs = VpsJobScheduler.resolveMaxConcurrentJobs(envProvider),
                    )
                ctx.emit("swarm_decision", swarmActivation.toSsePayload(spec.parallelSwarmEnabled))
                if (swarmActivation.enabled) {
                    val swarmResult =
                        runParallelSwarmIfEnabled(
                            ctx = ctx,
                            spec = spec,
                            roles = roles,
                            watchdog = watchdog,
                            gearCtl = gearCtl,
                            telemetry = telemetry,
                            tools = tools,
                            jobStaticPrefix = jobStaticPrefix,
                            secretMasker = secretMasker,
                            freeRouter = freeRouter,
                            plan = plan,
                            autoSwarmApproved = swarmActivation.autoEnabled,
                        )
                    if (swarmResult != null) {
                        swarmTouchedFiles =
                            swarmResult.subtaskResults.flatMap { it.changedFiles }
                    }
                    if (swarmResult != null && swarmResult.success) {
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "post_swarm_ok")
                        // Entegrasyon dalı hazır: aşağıdaki tek-dal işçi döngüsü, birleştirilmiş
                        // değişiklikler üzerinde doğrulama + teslimat kapılarından aynen geçer.
                        ctx.emit(
                            "swarm_integrated",
                            JSONObject()
                                .put("branch", spec.newBranch)
                                .put("mergedBranches", JSONArray(swarmResult.mergeResult?.mergedBranches.orEmpty()))
                                .put("message", "Swarm alt dalları entegrasyon dalına birleştirildi; doğrulama tek-dal akışıyla sürüyor"),
                        )
                    } else if (swarmResult != null) {
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "post_swarm_fallback")
                    }
                }

                // ---- Dış Halka: kalıcı OpenAI messages geçmişi (KV-cache %90+) + işçi turları + Kör Denetçi (Gradle) ----
                val initialWorkerSnap =
                    bus.broadcastContextSnapshot(
                        jobStaticPrefix,
                        mmu,
                        query = spec.prompt,
                        explicitRoundId = 0,
                    )
                // Planner -> Worker: plan kararları + kilitli kısıtlar downstream'e taşınır.
                val plannerHandoff =
                    handoffLedger.packet(
                        nextAction = "Planı uygula: dosya listesi ve kabul ölçütlerine göre kodu yaz, sonra run_gradle ile doğrula.",
                        sensitiveValues = sensitiveValues,
                    )
                emitHandoff("PLANNER", "WORKER", plannerHandoff)
                // P23a: behind TESSERA_ATOMIC_MICRO_PLAN (default OFF) and cheap-tier only. Frontier workers get no block.
                val atomicPlanBlock =
                    harness.atomicMicroPlanBlock(
                        taskPrompt = spec.prompt,
                        repoRoot = workdir,
                        workerModel = roles.outer.model,
                        zeroMarginalCost = isZeroMarginalCostEndpoint(roles.outer.baseUrl, roles.outer.model, roles.outer.provider),
                    )
                if (atomicPlanBlock.isNotBlank()) {
                    ctx.emit(
                        "atomic_micro_plan",
                        JSONObject()
                            .put("chars", atomicPlanBlock.length)
                            .put("message", "Atomic micro-plan · first worker turn (cheap-tier model ${roles.outer.model})"),
                    )
                }
                val workerMessages =
                    AppendOnlyTail.of(
                        listOf(
                            JSONObject().put("role", "system").put(
                                "content",
                                composeWorkerSystemContent(initialWorkerSnap.renderedSharedPrefix, npuHintsBlock).let { content ->
                                    if (spec.readOnly) {
                                        "$content\n\n[READ-ONLY MODE] Inspect and report only. Do not modify files, run shell/Gradle, commit, push, or open a PR.\n"
                                    } else {
                                        content
                                    }
                                } + lessonBlock,
                            ),
                            JSONObject().put("role", "user").put(
                                "content",
                                workerUser(
                                    spec, plan, telemetry.swarmIntegrationSummary, mmu, plannerHandoff.renderSummary(), graphBlock,
                                    starterPack = starterPack.text,
                                    autoPrefetchBlock = autoPrefetch.block,
                                    repoRulesBlock = repoRulesBlock,
                                    planGroundingWarning = planGroundingWarning,
                                    atomicPlanBlock = atomicPlanBlock,
                                ),
                            ),
                        ),
                    )
                // Değişmez önek parmak izi: sıralı tool şemaları + dondurulmuş sistem metni.
                val workerPrefix =
                    ImmutablePrefix.of(
                        workerMessages[0].getString("content"),
                        workerToolDefinitions(spec.readOnly, envProvider),
                    )
                ctx.emit(
                    "prefix",
                    JSONObject()
                        .put("prefixSha256", workerPrefix.sha256)
                        .put("snapshotSha256", jobStartSnapshot.sha256)
                        .put("message", "Değişmez önek donduruldu · ${workerPrefix.sha256.take(12)}"),
                )

                // Swarm committed files + adversarial paths (integration worktree already merged).
                allTouchedFiles.addAll(swarmTouchedFiles)
                runCatching { tools.adversarialChangedPaths(spec.baseBranch) }.getOrDefault(emptyList()).forEach { allTouchedFiles += it }
                delivery@ while (deliveryPass) {
                    deliveryPass = false
                    while (turn < turnBudget && !verified) {
                        takeUserMessages(workerMessages)
                        if (workerTurn(gear, snapshot, workerMessages, workerPrefix) == TurnResult.STOP_DELIVERY) break@delivery
                    }
                    // A message that arrived after verification reopens the work once, before delivery.
                    if (takeUserMessages(workerMessages) && turn < turnBudget) {
                        verified = false
                        deliveryPass = true
                        continue@delivery
                    }
                    if (deliver(workerMessages) == DeliveryStep.RETRY) continue@delivery
                    break@delivery
                }
                completeJob()
            } catch (t: Throwable) {
                failJob(t)
            } finally {
                runCatching { speculativeEditGuard.pruneAll() }
                runCatching { tools.cargoBuild?.giveBack() }
                if (cleanCompletedWithDraftPr) {
                    runCatching { tools.cleanupJobWorktree(spec.repo) }
                }
                chat?.end()
                colab?.jobEnded(colabOwner, stays = chat != null)
                runCatching {
                    tools.pruneOrphanedWorktrees(
                        workspacesRoot = workspacesRoot,
                        repo = spec.repo,
                        nowMs = watchdogClock(),
                        excludeDir = if (cleanCompletedWithDraftPr) null else workdir,
                    )
                }
                speculativeCritic?.second?.cancel()
                speculativeCritic = null
                runCatching { tools.cancelGradlePrewarm() }
                mmu.ledger.releaseFileLocks(WORKER_ID)
                // Tüm API/GitHub token'ları ve oturum sır maskeleri bellekten temizlenir (diske zaten hiç yazılmadı).
                secretMasker.wipe()
                freeRouter?.wipeSecrets()
                spec.wipeSecrets()
            }
        }

        /**
         * P22b: PR açık ve CI kırmızı değilken işi mevcut PR ile tamamlar. PR'a yeni bir push yapılmaz; açık PR,
         * yerel doğrulamayı geçmiş commit'tir. Doğrulanmamış sonraki değişiklikler teslim edilmez.
         */
        private fun finalizeWithExistingPr(reason: String) {
            allowWipCheckpointOnStop = false
            val note = PostPrCompletionPolicy.describe(reason)
            heldStopNote = if (heldStopNote.isBlank()) note else "$heldStopNote\n$note"
            ctx.emit(
                "post_pr_finalize",
                JSONObject()
                    .put("reason", reason)
                    .put("turns", postPrWorkerTurns)
                    .put("prUrl", heldPrUrl ?: JSONObject.NULL)
                    .put("ciStatus", heldCiStatus)
                    .put("message", note),
            )
        }

        private val deliveryTitle: String get() = PrHygiene.sanitizeTitle("feat(vps): $task", branchName = spec.newBranch)

        /**
         * Delivery after the worker turns: verified check, read-only finish, commit/push, Draft PR, CI watch and
         * repair, critic and security gates, rebase retries, then opt-in auto-merge. RETRY runs another delivery
         * pass (more worker turns); STOP ends delivery.
         */
        private suspend fun deliver(
            workerMessages: AppendOnlyTail,
        ): DeliveryStep {
            if (verified && !spec.readOnly && !completionDecision(explicitDone = true, textOnly = false).canVerify) {
                verified = false
            }
            if (!verified) {
                val blocked = gateBlockFeedback
                // P22b: PR zaten açık ve CI kırmızı değilse tur bütçesinin dolması işi ERROR yapmaz.
                if (blocked == null &&
                    PostPrCompletionPolicy.canCompleteWithExistingPr(heldPrUrl, heldCiStatus, spec.readOnly, spec.evalOnly)
                ) {
                    finalizeWithExistingPr(PostPrCompletionPolicy.REASON_TURN_BUDGET)
                    return DeliveryStep.STOP
                }
                if (blocked != null) allowWipCheckpointOnStop = false
                throw StopException(
                    if (blocked != null) {
                        securityGateFeedback(blocked)
                    } else {
                        coreGaveUp ?: "Maksimum işçi turu ($turnBudget) aşıldı; Gradle doğrulaması yeşile dönmedi."
                    },
                )
            }

            if (spec.readOnly) {
                heldSecurity = "SKIPPED — readOnly=true; no delivery security gate was run."
                heldProof = "readOnly=true — no files were committed or delivered."
                heldDiff = tools.lastDiffStat.ifBlank { "(read-only inspection; no commit diff)" }
            } else {
                autoRebase(workerMessages)?.let { return it }
                if (!completionDecision(explicitDone = true, textOnly = false).canVerify) {
                    verified = false
                    workerMessages += JSONObject().put("role", "user").put("content", "Rebase sonrası diff boş; görevde adı geçen testleri yeniden çalıştır.")
                    deliveryPass = true
                    return DeliveryStep.RETRY
                }

                // Teslimat kapılarına (Proof/SecurityGate/Critic) girildiğinde bloklama olursa WIP push yapılmasın.
                allowWipCheckpointOnStop = false
                // ---- Commit kapısı: SecretScanner + ProofCarryingPatchGate ----
                val original = tools.stagedChanges()
                val realSecrets = original.flatMap { (p, _, after) -> after?.let { SecretScanner.blocking(it, p) } ?: emptyList() }
                for ((path, _, after) in original) {
                    if (after == null) continue
                    val masked = SecretScanner.mask(after)
                    if (masked != after) tools.writeFile(path, masked)
                }
                if (realSecrets.isNotEmpty()) {
                    ctx.emit(
                        "secret_scan",
                        JSONObject()
                            .put("masked", realSecrets.size)
                            .put("message", "Sır desenleri ***REDACTED*** ile maskelendi; anahtarları iptal edip yenileyin."),
                    )
                }
                val invariants = loadInvariants(File(workdir, ".coder/invariants.json"))
                val proof = ProofCarryingPatchGate.verifyChanges(tools.stagedChanges(), invariants)
                if (proof.blocked) throw StopException(proof.blockMessage())

                // Pre-PR Security & Lint Gate: git push / Draft PR hemen öncesi. Sır varsa push yok; final ktlint nits warn.
                val finalGate =
                    tools.runSecurityLintGate(
                        gradleSummary = gradleSummary,
                        baselineBranch = if (tools.hasCommitsAheadOf(spec.baseBranch)) spec.baseBranch else null,
                        allowKtlintWarnOnly = true,
                    )
                if (finalGate.blocked) {
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", true)
                            .put("feedback", finalGate.feedback.take(1_500))
                            .put("message", "Security & Lint Gate · push engellendi"),
                    )
                    throw StopException(securityGateFeedback(finalGate.feedback))
                }
                if (finalGate.ktlintAutoFormatted) {
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", false)
                            .put("ktlintAutoFormatted", true)
                            .put("message", "Security & Lint Gate · ktlint --format ile otomatik düzeltildi"),
                    )
                }
                if (finalGate.ktlintWarnOnly) {
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", false)
                            .put("ktlintWarnOnly", true)
                            .put(
                                "message",
                                "Security & Lint Gate · ktlint onarım sınırı ($MAX_KTLINT_REPAIR_TURNS) doldu; " +
                                    "yalnızca biçim uyarısı (warn) olarak PR kontrol listesine yazıldı",
                            ),
                    )
                }
                heldSecurityBlocked = finalGate.blocked
                heldSecurity = finalGate.checklist
                runCriticGate(workerMessages)?.let { return it }
                // ---- Mutation Kill Score kapısı (Killer-2, opt-in): yalnızca mutationGateEnabled == true ----
                // Varsayılan (false) iken bu blok hiç çalışmaz → teslimat akışı %100 değişmez.
                // Kapı yalnızca raporlar; survived mutant push'u engellemez (Draft PR gövdesine yazılır).
                // The core leaves it out, whatever an older app asks for: it held a delivery up for 11 to 14 minutes on the
                // user's server, found nothing in any of them, and changes nothing about what is delivered.
                if (!coreRuns && spec.effectiveMutationGateEnabled()) {
                    val mutationRunner =
                        VpsMutationGateRunner(
                            tools = tools,
                            gradleTask = gradleTask,
                        )
                    val mutationReport =
                        runCatching {
                            mutationRunner.run(
                                changedPaths = tools.changedPaths(),
                                maxMutants = spec.clampedMutationMaxMutants(),
                                baseBranch = spec.baseBranch,
                            )
                        }.getOrNull()
                    if (mutationReport != null) {
                        mutationSummary = mutationReport.renderMarkdownCard()
                        ctx.emit(
                            "mutation_kill_score",
                            mutationRunner.eventPayload(mutationReport),
                        )
                    } else {
                        mutationSummary = "Mutation kapısı çalıştırılamadı; kill score hesaplanamadı."
                        ctx.emit(
                            "mutation_kill_score",
                            JSONObject()
                                .put("status", "UNAVAILABLE")
                                .put("killScorePercent", 100)
                                .put("message", "Mutation Kill Score hesaplanamadı; teslimat sürdürülüyor."),
                        )
                    }
                }
                // Killer #4 Visual Proof (opt-in): collect before PR, embed section.
                var visualProofMarkdown = ""
                if (VpsVisualProofCollector.isEnabled(spec)) {
                    val report =
                        VpsVisualProofCollector.collect(
                            worktreeRoot = tools.root,
                            voiceTranscript = spec.voiceTranscript,
                            redact = { tools.redactSensitiveText(it, sensitiveValues) },
                        )
                    visualProofReport = report
                    visualProofMarkdown = report.toPrMarkdown(redact = { tools.redactSensitiveText(it, sensitiveValues) })
                    val diff = report.pixelDiff
                    ctx.emit(
                        "visual_proof",
                        JSONObject()
                            .put("status", if (report.passed) "OK" else "FAILED")
                            .put("artifactCount", report.artifacts.size)
                            .put("passed", report.passed)
                            .put("pixelDiffPct", diff?.let { it.diffRatio * 100.0 } ?: JSONObject.NULL)
                            .put("diffRatio", diff?.diffRatio ?: JSONObject.NULL)
                            .put("changedPixels", diff?.changedPixels ?: JSONObject.NULL)
                            .put("totalPixels", diff?.totalPixels ?: JSONObject.NULL)
                            .put("dimensionMismatch", diff?.dimensionMismatch ?: false),
                    )
                }
                runHiddenEval(stopReason = "completed")
                backgroundCi =
                    !spec.evalOnly &&
                    spec.effectiveWaitForCi() &&
                    spec.ciInBackground &&
                    !spec.effectiveAllowAutoMerge() &&
                    localVerificationCoversCi() &&
                    ciParity.modeFor(spec.repo) == CiParityLedger.Mode.TRUSTED
                val pushedUrl =
                    if (spec.evalOnly) {
                        null
                    } else {
                        tools.commitPushAndDraftPr(
                            message = deliveryTitle,
                            newBranch = spec.newBranch,
                            baseBranch = spec.baseBranch,
                            repo = spec.repo,
                            githubToken = spec.githubToken,
                            addsToPr = chat?.continuesPullRequest == true,
                            proofSummary = proof.prSummary(),
                            gradleSummary = testsForPullRequest(),
                            gradleOutputCapChars = thresholds.gradleOutputCapChars,
                            selfReview = selfReview,
                            adversarialReviewSummary = tools.redactSensitiveText(criticReviewSummary),
                            securityChecklist = finalGate.checklist,
                            securityGate = finalGate,
                            forceWithLease = forceWithLeasePush,
                            branchPrefix = spec.branchPrefix,
                            readOnly = spec.readOnly,
                            mutationSummary = mutationSummary,
                            visualProofMarkdown = visualProofMarkdown,
                            draftPr = !spec.effectiveAllowAutoMerge(),
                            localVerifiedMarker = backgroundCi,
                        )
                    }
                if (pushedUrl != null) {
                    heldPrUrl = pushedUrl
                    benchmarkPrUrl = pushedUrl
                }
                if (tools.lastDiffStat.isNotBlank()) heldDiff = tools.lastDiffStat
                if (tools.lastHeadSha.isNotBlank()) heldSha = tools.lastHeadSha
                if (pushedUrl != null) change.begin(delivered = heldSha)
                heldPrNumber = VpsLocalTools.prNumberFromUrl(heldPrUrl)
                heldProof = proof.prSummary()

                val ciToken = VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)
                if (pushedUrl != null && !spec.effectiveAllowAutoMerge() && heldPrNumber > 0) {
                    val ready = tools.markPullRequestReadyForReview(tools.lastPrNodeId, ciToken)
                    ctx.emit(
                        "pr_ready",
                        JSONObject()
                            .put("status", if (ready) "READY" else "FAILED")
                            .put("pr", heldPrNumber)
                            .put(
                                "message",
                                if (ready) {
                                    "Yerel doğrulama geçti; Draft PR incelemeye hazır işaretlendi."
                                } else {
                                    "Draft PR incelemeye hazır işaretlenemedi; teslimat Draft olarak korunuyor."
                                },
                            ),
                    )
                }
                watchCiAndRepair(workerMessages, ciToken)?.let { return it }
            }
            autoMergeIfAllowed()
            return DeliveryStep.STOP
        }

        /** CI watch on the Draft PR head: waits for checks and runs bounded CI repair rounds. Returns a delivery step to take, or null to continue delivery. */
        private suspend fun watchCiAndRepair(
            workerMessages: AppendOnlyTail,
            ciToken: String,
        ): DeliveryStep? {
            if (spec.effectiveWaitForCi() && !VpsLocalTools.hasGitHubWorkflows(tools.root)) {
                heldCiStatus = VpsGitHubCiWatcher.STATUS_SKIPPED
                heldStopNote = "Repoda .github/workflows/*.yml veya *.yaml bulunmadığı için GitHub Actions CI beklenmedi."
                ctx.emit(
                    "ci",
                    JSONObject()
                        .put("status", VpsGitHubCiWatcher.STATUS_SKIPPED)
                        .put("reason", "no_workflows")
                        .put("message", heldStopNote),
                )
                return null
            }
            if (backgroundCi && ciToken.isNotBlank() && heldSha.isNotBlank() && heldPrNumber > 0) {
                ciFollowUp.follow(spec, heldPrNumber, heldSha, ciToken)
                heldCiStatus = STATUS_CI_BACKGROUND
                heldStopNote =
                    "Yerel doğrulama bu repoda son ${CiParityLedger.TRUST_WINDOW} PR'da CI ile hep aynı sonucu verdi; " +
                    "CI beklenmedi. CI, PR incelemeye hazır işaretlenince çalışır ve arka planda izlenir; " +
                    "kırmızıysa en fazla ${CiFollowUp.MAX_BACKGROUND_REPAIRS} onarım işi açılır."
                ctx.emit(
                    "ci",
                    JSONObject()
                        .put("status", STATUS_CI_BACKGROUND)
                        .put("message", "CI arka planda izleniyor; iş CI'ı beklemeden bitti."),
                )
                return null
            }
            if (spec.effectiveWaitForCi() && ciToken.isNotBlank() && heldSha.isNotBlank()) {
                if (chat != null) showDelivery()
                val watched = ciVerdict(ciToken) ?: return DeliveryStep.RETRY.also { reopenForUser(workerMessages) }
                heldCiStatus = watched.status
                heldFailingChecks = watched.failingChecks
                // Measurement: only the first CI verdict of the job's first push answers "did local verification catch it".
                if (!ciParityRecorded &&
                    heldPrNumber > 0 &&
                    (watched.status == VpsGitHubCiWatcher.STATUS_GREEN || watched.status == VpsGitHubCiWatcher.STATUS_FAILED)
                ) {
                    ciParityRecorded = true
                    ciParity.record(
                        CiParityLedger.Entry(
                            repo = spec.repo,
                            pr = heldPrNumber,
                            sha = heldSha,
                            mode = CiParityLedger.MODE_WAITED,
                            localPassed = localVerificationCoversCi(),
                            ci = watched.status,
                            failingChecks = watched.failingChecks,
                        ),
                    )
                }
                when (watched.status) {
                    VpsGitHubCiWatcher.STATUS_GREEN -> {
                        // Auto-merge bloğu aşağıda çalışsın diye delivery döngüsünden çıkma;
                        // yalnızca bu delivery turunu bitir.
                    }

                    VpsGitHubCiWatcher.STATUS_TIMEOUT, VpsGitHubCiWatcher.STATUS_SKIPPED -> {
                        heldStopNote = watched.detail
                    }

                    else -> {
                        if (!shouldStartCiRepair(ciRepairs, spec.clampedCiRepairCycles())) {
                            heldStopNote = watched.detail
                            // Onarım hakkı yok: auto-merge bloğu (RED kapısı) çalışsın.
                        } else {
                            ciRepairs++
                            verified = false
                            allowWipCheckpointOnStop = true
                            workerMessages +=
                                JSONObject()
                                    .put("role", "user")
                                    .put(
                                        "content",
                                        (if (coreRuns) ciRepairForCore(ciToken) else null)
                                            ?: VpsGitHubCiWatcher.ciRepairFeedback(
                                                watched.detail,
                                                ciRepairs,
                                                spec.clampedCiRepairCycles(),
                                            ),
                                    )
                            deliveryPass = true
                            return DeliveryStep.RETRY
                        }
                    }
                }
            }
            return null
        }

        private suspend fun ciRepairForCore(token: String): String? {
            val report = ciReport.of(spec.repo, heldSha, token, CiReport.REPAIR_MS)?.takeIf { it.failed } ?: return null
            return "[harness] What you delivered failed on GitHub (repair $ciRepairs of ${spec.clampedCiRepairCycles()}). ${report.putInto(workdir)}\n" +
                "Fix the cause and call finish; your change is then delivered again. When a failure has nothing to do with your change, say so in the summary."
        }

        /** What GitHub CI says about the delivered commit. Null when the user of the chat wrote something first: nobody has to wait for CI to be heard. */
        private suspend fun ciVerdict(token: String): VpsGitHubCiWatcher.WatchResult? =
            coroutineScope {
                val verdict =
                    async {
                        ciWatch.watch(spec.repo, heldSha, token) { msg ->
                            // Waiting on CI is not stagnation: without this a CI run longer than the watchdog window
                            // handed a finished job to the architect for a new plan.
                            watchdog.recordExternalWait("ci_wait")
                            ctx.emit(
                                "ci",
                                JSONObject()
                                    .put("status", "PENDING")
                                    .put("message", msg),
                            )
                        }
                    }
                while (chat != null && !ctx.hasUserMessages && withTimeoutOrNull(INBOX_POLL_MS) { verdict.join() } == null) Unit
                if (chat != null && ctx.hasUserMessages) {
                    verdict.cancel()
                    null
                } else {
                    verdict.await()
                }
            }

        /** The chat keeps what the user wrote while the job ran as the client sent it, because the next job compares it with the client's history. */
        private suspend fun hearUser(): List<UserMessage> {
            val messages = ctx.drainUserMessages()
            messages.forEach { tools.userWords += "\n${it.text}" }
            val before = mainSession
            messages.forEachIndexed { i, message -> chat?.hear(message.text, (before?.messages?.size ?: 0) + i, before?.contextTokens ?: 0L, delivered()) }
            return messages.map { forWorker(it.copy(text = secretMasker.mask(it.text)), roles.outer) }
        }

        /** The conversation that the user's messages go to. */
        private var mainSession: CoreSession? = null

        private fun delivered() = JobConversation.Delivered(spec.newBranch, heldPrUrl.orEmpty(), heldSha)

        /** [message] as [worker] can take it: with words in the place of pictures that it cannot see. */
        private suspend fun forWorker(
            message: UserMessage,
            worker: VpsModelBinding,
        ): UserMessage = if (message.pictures.isEmpty() || VisionModels.canSee(worker.model)) message else UserMessage("${message.text}\n\n${inWords(message, worker)}")

        /** What the pictures of [message] show. The models of this job that can see are asked in turn, so that [blind] can work with the pictures too. */
        private suspend fun inWords(
            message: UserMessage,
            blind: VpsModelBinding,
        ): String {
            val count = message.pictures.size
            val candidates =
                PictureWords.eyesFor(blind, listOf(roles.architect, roles.inner) + escalationTiers + spec.bindings).filter {
                    freeRouter == null || isZeroMarginalCostEndpoint(it.baseUrl, it.model, it.provider)
                }
            if (candidates.isNotEmpty()) ctx.emit("status", JSONObject().put("message", if (count > 1) "Görsellere bakılıyor" else "Görsele bakılıyor"))
            for (eyes in candidates) {
                val startedAt = watchdogClock()
                val resp =
                    try {
                        withTimeoutOrNull(PictureWords.LIMIT_MS) {
                            callLlmMessages(
                                watchdog = watchdog,
                                binding = eyes,
                                messages = PictureWords.question(message, task),
                                decision = gearCtl.resolveTurnEffort(WheelGearAndThinkingController.TurnEffortContext(modelId = eyes.model, roleEffortOverride = "low")),
                                secretMasker = secretMasker,
                                immutablePrefixCount = 1,
                                sse = ctx::emit,
                                allowEmptyResponse = true,
                                maxOutputTokens = PictureWords.MAX_TOKENS,
                            )
                        }
                    } catch (t: Throwable) {
                        if (endsJob(t)) throw t
                        null
                    } ?: continue
                telemetry.record(WheelRing.INNER_STRATEGY, resp.servedBy ?: eyes, resp.usage, roleOverride = PictureWords.ROLE)
                if (resp.text.isBlank()) continue
                val words = secretMasker.mask(resp.text.trim())
                ctx.emit(
                    "pictures",
                    JSONObject()
                        .put("count", count)
                        .put("model", eyes.model)
                        .put("durationMs", watchdogClock() - startedAt)
                        .put("words", words.take(MAX_ANSWER_CHARS))
                        .put("message", "${blind.model} görsel göremiyor; ${if (count > 1) "görselleri" else "görseli"} ona ${eyes.model} anlattı"),
                )
                return PictureWords.note(words, message)
            }
            val why = if (candidates.isEmpty()) "bu işte görebilen başka bir model yok" else "görebilen modeller yanıt vermedi (${candidates.joinToString { it.model }})"
            ctx.emit("pictures", JSONObject().put("count", count).put("message", "${blind.model} görsel göremiyor ve $why"))
            return PictureWords.unseen(message)
        }

        private fun endsJob(t: Throwable): Boolean =
            (t is CancellationException && t !is TimeoutCancellationException) || t is InterruptedException || t is StopException

        /** The user wrote while CI was running. The conversation goes on, and what it changes joins the same pull request. */
        private suspend fun reopenForUser(workerMessages: AppendOnlyTail) {
            val messages = hearUser()
            val text = messages.joinToString("\n\n") { it.text }
            val token = VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)
            val standing = ciReport.of(spec.repo, heldSha, token, CiReport.LOOK_MS)?.putInto(workdir) ?: "GitHub CI is checking it."
            val said = UserMessage("${CoreLoop.USER_MESSAGE_PREFIX}$text\n\n[harness] Your change is delivered in $heldPrUrl. What you change now is added to it. $standing", messages.flatMap { it.pictures })
            workerMessages += JSONObject().put("role", "user").put("content", said.content())
            verified = false
            allowWipCheckpointOnStop = true
            deliveryPass = true
        }

        /** The finished work, for a chat to show while CI is still running. */
        private fun showDelivery() {
            ctx.emit(
                "delivered",
                JSONObject()
                    .put("message", tools.redactSensitiveText(selfReview, sensitiveValues).take(MAX_ANSWER_CHARS))
                    .put("prUrl", heldPrUrl ?: JSONObject.NULL)
                    .put("prNumber", heldPrNumber)
                    .put("branch", spec.newBranch)
                    .put("files", changedFilesJson())
                    .put("checks", checksJson())
                    .put("ciStatus", "PENDING"),
            )
        }

        /** Static guard report for the change the Critic would review. Null when that diff cannot be read; the Critic then runs without the guard. */
        private fun preCriticGuardReport(): PreCriticStaticGuard.Report? =
            try {
                PreCriticStaticGuard.inspect(tools.staticGuardDiff(spec.baseBranch))
            } catch (unavailable: VpsLocalTools.AdversarialDiffUnavailableException) {
                null
            }

        /** Critic prompt evidence: the verifier block followed by the guard's advisory hints (blank parts are dropped). */
        private fun verifierEvidenceWithHints(staticGuard: PreCriticStaticGuard.Report?): String =
            listOf(criticVerifierContext.renderPromptBlock(), staticGuard?.criticHints().orEmpty())
                .filter { it.isNotBlank() }
                .joinToString("\n\n")

        /** Evidence for the speculative Critic, which runs while the final verifier is still running. */
        private fun pendingVerifierEvidenceWithHints(staticGuard: PreCriticStaticGuard.Report?): String =
            listOf(criticVerifierContext.renderPendingBlock("final verifier"), staticGuard?.criticHints().orEmpty())
                .filter { it.isNotBlank() }
                .joinToString("\n\n")

        /** Independent critic review with bounded repair cycles; a blocking finding stops delivery. Returns a delivery step to take, or null to continue delivery. */
        private suspend fun runCriticGate(
            workerMessages: AppendOnlyTail,
        ): DeliveryStep? {
            if (spec.enableCriticReview && !spec.readOnly && freeRouter == null) {
                val criticBinding = resolveCriticBinding(spec, roles)
                if (criticBinding == null) {
                    val missingReason =
                        "Bağımsız Critic/Architect model binding'i bulunamadı (Tek Model modu); " +
                            "Gradle ve Security Gate geçtiği için Draft PR (allowAutoMerge=false) uyarı ile açıldı."
                    criticReviewSummary = "UNAVAILABLE_DEGRADED — $missingReason"
                    handoffLedger.recordVerifiedFact(
                        "Adversarial Critic: UNAVAILABLE_DEGRADED (bağımsız binding yok; Draft PR uyarı ile açıldı)",
                    )
                    ctx.emit(
                        "critic_review",
                        JSONObject()
                            .put("status", "UNAVAILABLE_DEGRADED")
                            .put("degraded", true)
                            .put("reason", "no_independent_binding")
                            .put("allowAutoMerge", false)
                            .put("warning", missingReason)
                            .put("message", "UNAVAILABLE_DEGRADED: $missingReason"),
                    )
                } else {
                    // Deterministic checks first: a clear-cut problem goes back to the Worker without a Critic call.
                    val staticGuard = preCriticGuardReport()
                    if (staticGuard != null && staticGuard.shortCircuit && criticRepairCycles < spec.clampedCriticReviewCycles()) {
                        val repairCycle = criticRepairCycles + 1
                        ctx.emit(
                            "critic_review",
                            JSONObject()
                                .put("status", "PRE_CHECK_FIX_REQUIRED")
                                .put("findings", staticGuard.findings.size)
                                .put("cycle", repairCycle)
                                .put("message", "Statik ön kontrol sorun buldu; Critic çalıştırılmadan Worker düzeltiyor."),
                        )
                        staticGuard.findings
                            .filter { it.action == PreCriticStaticGuard.Action.RETURN_TO_WORKER }
                            .forEach { handoffLedger.recordOpenFailure("pre_critic", "[${it.code}] ${it.render()}") }
                        val guardHandoff =
                            handoffLedger.packet(
                                nextAction =
                                    "Statik ön kontrol bulgularını düzelt; yalnızca ilgili kodu değiştir, " +
                                        "sonra run_gradle ile doğrula.",
                                sensitiveValues = sensitiveValues,
                            )
                        emitHandoff("CRITIC", "WORKER", guardHandoff)
                        workerMessages +=
                            JSONObject()
                                .put("role", "user")
                                .put("content", guardHandoff.renderSummary() + "\n\n" + staticGuard.workerMessage())
                        criticRepairCycles = repairCycle
                        verified = false
                        allowWipCheckpointOnStop = true
                        deliveryPass = true
                        return DeliveryStep.RETRY
                    }
                    handoffLedger.clearOpenFailures("pre_critic")
                    val guardHints = staticGuard?.criticHints().orEmpty()
                    if (guardHints.isNotBlank()) {
                        val hintCount = staticGuard?.findings?.size ?: 0
                        ctx.emit(
                            "critic_review",
                            JSONObject()
                                .put("status", "PRE_CHECK_HINTS")
                                .put("findings", hintCount)
                                .put("message", "Statik ön kontrol $hintCount ipucu buldu; Critic bunları doğrulayacak."),
                        )
                    }
                    val reviewSecrets =
                        listOf(spec.githubToken, spec.apiKey, criticBinding.apiKey) + spec.bindings.map { it.apiKey }
                    ctx.emit(
                        "critic_review",
                        JSONObject()
                            .put("status", "RUNNING")
                            .put("message", "Bağımsız Critic incelemesi başlatıldı (${criticBinding.role})."),
                    )
                    val criticHandoff =
                        handoffLedger.packet(
                            nextAction = "Bağımsız inceleme: diff ve bağlamı denetle; HIGH/CRITICAL bulguları JSON ile bildir.",
                            sensitiveValues = sensitiveValues,
                        )
                    emitHandoff("WORKER", "CRITIC", criticHandoff)

                    var diffUnavailableWarning: String? = null

                    // Put together once and outside the time of a model: neither the fallback nor the second try reads the change anew.
                    var parts: List<String>? = null

                    suspend fun partsOfTheReview(): List<String> =
                        parts ?: withContext(Dispatchers.IO) { adversarialReviewer.assembleContexts(tools, spec.baseBranch, reviewSecrets) }.also { parts = it }

                    suspend fun reviewWith(binding: VpsModelBinding): VpsAdversarialReviewer.Result =
                        runAdversarialReview(
                            contexts = partsOfTheReview(),
                            reviewer = adversarialReviewer,
                            tools = tools,
                            baseBranch = spec.baseBranch,
                            binding = binding,
                            sensitiveValues = reviewSecrets,
                            watchdog = watchdog,
                            gearCtl = gearCtl,
                            telemetry = telemetry,
                            handoff = criticHandoff,
                            sse = { type, payload -> ctx.emit(type, payload) },
                            verifierEvidence = verifierEvidenceWithHints(staticGuard),
                            stallFailoverCandidates =
                                if (freeRouter != null) emptyList() else criticFailoverCandidates(spec, roles, binding),
                        )

                    suspend fun invokeCriticOnce(binding: VpsModelBinding = criticBinding): VpsAdversarialReviewer.Result =
                        try {
                            val fallback = alternateCriticBinding(spec, roles, binding) ?: binding
                            val rounds = (partsOfTheReview().size + CRITIC_PARTS_AT_ONCE - 1) / CRITIC_PARTS_AT_ONCE
                            roleTimeoutGuard.execute(
                                role = "critic",
                                timeoutMs = roleTimeoutGuard.criticTimeoutMs * rounds.coerceAtLeast(1),
                                fallbackModel = fallback.model,
                                primary = { reviewWith(binding) },
                                fallback = { reviewWith(fallback) },
                                isBlank = { false },
                                onTimeout = { event -> ctx.emit("role_timeout", event.toJson()) },
                            )
                        } catch (incomplete: VpsLocalTools.AdversarialDiffUnavailableException) {
                            val safeReason =
                                tools
                                    .redactSensitiveText(
                                        incomplete.message.orEmpty().ifBlank { "Critic bağlamı için gerekli diff toplanamadı." },
                                        reviewSecrets,
                                    ).take(300)
                            diffUnavailableWarning = safeReason
                            adversarialReviewer.parseResponse("").copy(
                                warning = "Critic diff/bağlam toplanamadı: $safeReason",
                            )
                        } catch (timeout: TimeoutCancellationException) {
                            adversarialReviewer.parseResponse("").copy(
                                warning =
                                    "Critic çağrısı zaman aşımına uğradı: ${tools.redactSensitiveText(
                                        timeout.message.orEmpty(),
                                        reviewSecrets,
                                    ).take(160)}",
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            adversarialReviewer.parseResponse("").copy(
                                warning =
                                    "Critic çağrısı başarısız oldu: ${tools.redactSensitiveText(
                                        t.message ?: t.javaClass.simpleName,
                                        reviewSecrets,
                                    ).take(160)}",
                            )
                        }

                    var review =
                        takeSpeculativeCritic()?.also {
                            ctx.emit(
                                "critic_review",
                                JSONObject().put("status", "REUSED").put("message", "Critic incelemesi Gradle sırasında tamamlandı; diff değişmedi."),
                            )
                        } ?: invokeCriticOnce()
                    if (diffUnavailableWarning == null && review.verdict == VpsAdversarialReviewer.Verdict.UNAVAILABLE) {
                        ctx.emit(
                            "critic_review",
                            JSONObject()
                                .put("status", "RETRYING")
                                .put("attempt", 1)
                                .put("message", "Bağımsız Critic yanıt veremedi (UNAVAILABLE); 1 kez yeniden deneniyor..."),
                        )
                        // Aynı model zaman aşımına düştüyse ikinci deneme varsa başka bir bağımsız modelle yapılır.
                        val retryBinding = alternateCriticBinding(spec, roles, criticBinding) ?: criticBinding
                        if (retryBinding !== criticBinding) {
                            ctx.emit(
                                "critic_review",
                                JSONObject()
                                    .put("status", "RETRYING_OTHER_MODEL")
                                    .put("message", "Critic ikinci denemede ${retryBinding.model} ile çalışıyor."),
                            )
                        }
                        review = invokeCriticOnce(retryBinding)
                    }
                    review = criticVerifierContext.withoutEvidenceFindings(review)
                    if (review.verdict == VpsAdversarialReviewer.Verdict.UNAVAILABLE) {
                        val safeWarning = tools.redactSensitiveText(review.warning, reviewSecrets).take(500)
                        val degradedDetail = adversarialReviewer.summarize(review, criticRepairCycles, fixedCriticFindings)
                        val attemptsUsed = if (diffUnavailableWarning != null) 1 else 2
                        criticReviewSummary =
                            "UNAVAILABLE_DEGRADED — Bağımsız Critic doğrulanamadı ($safeWarning); " +
                            "Gradle ve Security Gate geçtiği için Draft PR (allowAutoMerge=false) uyarı ile açıldı.\n" +
                            degradedDetail
                        handoffLedger.recordVerifiedFact("Adversarial Critic: UNAVAILABLE_DEGRADED (Draft PR uyarı ile açıldı)")
                        ctx.emit(
                            "critic_review",
                            JSONObject()
                                .put("status", "UNAVAILABLE_DEGRADED")
                                .put("degraded", true)
                                .put(
                                    "reason",
                                    when {
                                        diffUnavailableWarning != null -> "diff_unavailable"
                                        review.warning.contains("429") ||
                                            review.warning.contains("capacity", ignoreCase = true) ||
                                            RoleTimeoutGuard.isRateLimitOrQuotaText(review.warning) -> "rate_limited"
                                        else -> "critic_unavailable"
                                    },
                                )
                                .put("attempts", attemptsUsed)
                                .put("allowAutoMerge", false)
                                .put("warning", safeWarning)
                                .put(
                                    "message",
                                    "UNAVAILABLE_DEGRADED: Bağımsız Critic doğrulanamadı; " +
                                        "Draft PR (allowAutoMerge=false) uyarı ile açılıyor. $safeWarning",
                                ),
                        )
                    } else {
                        val blockers = review.highOrCritical
                        heldCriticBlocked = blockers.isNotEmpty()
                        if (blockers.isNotEmpty()) {
                            if (criticRepairCycles >= spec.clampedCriticReviewCycles()) {
                                criticReviewSummary = adversarialReviewer.summarize(review, criticRepairCycles, fixedCriticFindings)
                                val safeSummary = tools.redactSensitiveText(criticReviewSummary)
                                ctx.emit(
                                    "critic_review",
                                    JSONObject()
                                        .put("status", "BLOCKED")
                                        .put("findings", blockers.size)
                                        .put(
                                            "message",
                                            "Critic onarım sınırı doldu; çözülmemiş HIGH/CRITICAL bulgular nedeniyle push durduruldu.",
                                        ),
                                )
                                throw StopException(
                                    "Adversarial Critic HIGH/CRITICAL bulguları çözülemedi; push engellendi." +
                                        (if (chat != null) " Değişiklik bu sohbette duruyor; \"devam et\" yazarsan oradan sürer." else "") +
                                        "\n$safeSummary",
                                )
                            }
                            fixedCriticFindings += blockers
                            val repairCycle = criticRepairCycles + 1
                            ctx.emit(
                                "critic_review",
                                JSONObject()
                                    .put("status", "FIX_REQUIRED")
                                    .put("findings", blockers.size)
                                    .put("cycle", repairCycle)
                                    .put(
                                        "message",
                                        "Bağımsız Critic incelemesi ${blockers.size} kritik/yüksek bulgu yakaladı; düzeltiliyor...",
                                    ),
                            )
                            blockers.forEach {
                                handoffLedger.recordOpenFailure("critic", "[${it.severity}] ${it.file}: ${it.issue}")
                            }
                            val repairHandoff =
                                handoffLedger.packet(
                                    nextAction =
                                        "Critic HIGH/CRITICAL bulgularını düzelt; yalnızca ilgili kodu değiştir, " +
                                            "sonra run_gradle ile doğrula.",
                                    sensitiveValues = sensitiveValues,
                                )
                            emitHandoff("CRITIC", "WORKER", repairHandoff)
                            workerMessages +=
                                JSONObject()
                                    .put("role", "user")
                                    .put(
                                        "content",
                                        repairHandoff.renderSummary() + "\n\n" + adversarialReviewer.repairMessage(blockers),
                                    )
                            criticRepairCycles = repairCycle
                            verified = false
                            allowWipCheckpointOnStop = true
                            deliveryPass = true
                            return DeliveryStep.RETRY
                        }
                        handoffLedger.recordVerifiedFact("Adversarial Critic: ${review.verdict}")
                        handoffLedger.clearOpenFailures("critic")
                        criticReviewSummary = adversarialReviewer.summarize(review, criticRepairCycles, fixedCriticFindings)
                        ctx.emit(
                            "critic_review",
                            JSONObject()
                                .put("status", review.verdict.name)
                                .put("findings", review.findings.size)
                                .put("repairCycles", criticRepairCycles)
                                .put("message", tools.redactSensitiveText(criticReviewSummary).take(1_000)),
                        )
                    }
                }
            } else if (spec.readOnly) {
                criticReviewSummary = "SKIPPED — readOnly=true; Critic review/push akışı çalıştırılmadı."
            } else if (freeRouter != null) {
                criticReviewSummary =
                    "SKIPPED — Free Tier Modu; bağımsız Critic için ücretli uç çalıştırılmaz " +
                    "(allowAutoMerge=false korunur)."
            }
            return null
        }

        /** Auto-rebase onto the latest base before delivery; conflicts go back to the worker (RETRY). Returns a delivery step to take, or null to continue delivery. */
        private suspend fun autoRebase(
            workerMessages: AppendOnlyTail,
        ): DeliveryStep? {
            if (spec.effectiveAutoRebase()) {
                val retriesLeft = shouldRetryRebase(rebaseAttempts, spec.clampedRebaseRetries())
                val rebase =
                    tools.rebaseOntoBase(
                        spec.baseBranch,
                        repo = spec.repo,
                        githubToken = spec.githubToken,
                        // The core solves a conflict in the files. The older loop gets the names of the files, as before.
                        leaveConflicts = coreRuns && retriesLeft,
                        commitWorkAs = deliveryTitle,
                    )
                ctx.emit(
                    "rebase",
                    JSONObject()
                        .put("kind", rebase.kind.name)
                        .put(
                            "message",
                            when (rebase.kind) {
                                VpsLocalTools.RebaseResult.Kind.UP_TO_DATE -> "Rebase gerekmedi · origin/${spec.baseBranch}"
                                VpsLocalTools.RebaseResult.Kind.CLEAN -> (if (rebase.merged) "Birleştirme temiz" else "Rebase temiz") + " · origin/${spec.baseBranch}"
                                VpsLocalTools.RebaseResult.Kind.CONFLICT ->
                                    if (rebase.merged) "${spec.baseBranch} ile çakışma çözülüyor: ${rebase.conflictingFiles.take(5).joinToString(", ")}" else "Rebase çatışması · abort"
                                VpsLocalTools.RebaseResult.Kind.ERROR -> "Rebase hatası"
                            },
                        ),
                )
                if (rebase.kind == VpsLocalTools.RebaseResult.Kind.CLEAN ||
                    rebase.kind == VpsLocalTools.RebaseResult.Kind.UP_TO_DATE
                ) {
                    baseCommitSha = tools.runCommand(listOf("git", "rev-parse", "--verify", "FETCH_HEAD^{commit}"))
                        .takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
                    if (coreRuns) change.moved()
                }
                when (rebase.kind) {
                    VpsLocalTools.RebaseResult.Kind.UP_TO_DATE -> {
                        forceWithLeasePush = false
                    }

                    VpsLocalTools.RebaseResult.Kind.CLEAN -> {
                        if (!rebase.merged && !VpsLocalTools.isForceWithLeaseAllowed(spec.newBranch, spec.baseBranch, spec.branchPrefix)) {
                            heldStopNote = "KIRMIZI ÇİZGİ: --force-with-lease engellendi (${spec.newBranch})"
                            return DeliveryStep.STOP
                        }
                        forceWithLeasePush = !rebase.merged
                        if (rebase.codeFilesChanged && tools.hasGradleWrapper()) {
                            val rebaseGradleTask =
                                resolveFinalGradleTask(
                                    gradleTask,
                                    currentChangedPathsForFinalVerify(
                                        tools,
                                        spec.baseBranch,
                                        allTouchedFiles,
                                    ),
                                )
                            ctx.emit(
                                "verify",
                                JSONObject()
                                    .put("task", rebaseGradleTask)
                                    .put("message", "Rebase sonrası doğrulama · $rebaseGradleTask"),
                            )
                            val startedMs = System.currentTimeMillis()
                            val rawGradle = tools.runGradle(rebaseGradleTask)
                            val (baselinePassed, baselineNote) = checkGradleBaseline(rawGradle, startedMs, workerMessages)
                            val gradle =
                                if (baselinePassed) VpsLocalTools.GradleResult(0, rawGradle.output) else rawGradle
                            mmu.ledger.recordGradleOutcome(gradle.exitCode, rawOutput = gradle.output)
                            watchdog.recordGradleCompletion(rebaseGradleTask, gradle.exitCode, gradle.output)
                            if (gradle.exitCode != 0) {
                                verified = false
                                // A failed verification is a Gradle result, not a file change: record it so the
                                // worker's next identical run_gradle needs an edit first.
                                gradleGuard.recordResult(
                                    VpsLocalTools.GradleResult(gradle.exitCode, gradle.output),
                                    "$rebaseGradleTask|",
                                    workspaceFingerprint(tools),
                                )
                                workerMessages +=
                                    JSONObject()
                                        .put("role", "user")
                                        .put(
                                            "content",
                                            "REBASE SONRASI DOĞRULAMA BAŞARISIZ ($rebaseGradleTask). " +
                                                "Kodu tabana uyarlayıp run_gradle ile yeniden doğrula. allowAutoMerge=false.\n" +
                                                gradle.output.take(4_000),
                                        )
                                allowWipCheckpointOnStop = true
                                deliveryPass = true
                                return DeliveryStep.RETRY
                            }
                            gradleSummary =
                                if (baselinePassed) {
                                    "BASELINE — $rebaseGradleTask: only tests already failing on base were excluded.\n$baselineNote"
                                } else {
                                    "Gradle doğrulaması geçti · $rebaseGradleTask · exit=0"
                                }
                            val allowKtlintWarn = ktlintRepairTurns >= MAX_KTLINT_REPAIR_TURNS
                            val gate =
                                tools.runSecurityLintGate(
                                    gradleSummary = gradleSummary,
                                    baselineBranch = if (tools.hasCommitsAheadOf(spec.baseBranch)) spec.baseBranch else null,
                                    allowKtlintWarnOnly = allowKtlintWarn,
                                )
                            if (gate.blocked) {
                                if (gate.blockedOnlyByKtlint) ktlintRepairTurns++
                                verified = false
                                heldSecurity = gate.checklist
                                workerMessages +=
                                    JSONObject()
                                        .put("role", "user")
                                        .put("content", securityGateFeedback(gate.feedback))
                                allowWipCheckpointOnStop = true
                                deliveryPass = true
                                return DeliveryStep.RETRY
                            }
                            heldSecurity = gate.checklist
                        }
                    }

                    VpsLocalTools.RebaseResult.Kind.CONFLICT, VpsLocalTools.RebaseResult.Kind.ERROR -> {
                        when (rebaseExhaustedAction(retriesLeft, verified)) {
                            RebaseExhaustedAction.STOP -> {
                                heldStopNote = rebase.summary
                                return DeliveryStep.STOP
                            }

                            RebaseExhaustedAction.CONTINUE_WITHOUT_REBASE -> {
                                // Verified work is delivered on the branch as it is: a normal push, never a force push.
                                forceWithLeasePush = false
                                val note =
                                    "Dal ${spec.newBranch} taban dalı ${spec.baseBranch} üzerine rebase edilemedi; " +
                                        "PR çatışma gösterebilir. (${rebase.kind.name})"
                                heldStopNote = if (heldStopNote.isBlank()) note else "$heldStopNote\n$note"
                                return null
                            }

                            RebaseExhaustedAction.RETRY -> Unit
                        }
                        rebaseAttempts++
                        verified = false
                        workerMessages +=
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "content",
                                    if (rebase.merged) {
                                        VpsLocalTools.mergeConflictFeedback(rebase, spec.baseBranch)
                                    } else {
                                        VpsLocalTools.rebaseConflictFeedback(rebase, rebaseAttempts, spec.clampedRebaseRetries())
                                    },
                                )
                        allowWipCheckpointOnStop = true
                        deliveryPass = true
                        return DeliveryStep.RETRY
                    }
                }
            }
            return null
        }

        /** The client's `economy` binding for complexity routing, or null when none is configured. */
        private fun economyBinding(): VpsModelBinding? =
            spec.bindings.firstOrNull {
                it.role.trim().equals(ComplexityRouter.ECONOMY_ROLE, ignoreCase = true) && reviewerBindingAvailable(it)
            }

        /** Picks the worker binding for one turn and emits a `complexity_route` event. Only called when routing is on. */
        private fun routeWorkerTurn(
            turn: Int,
            freeTierActive: Boolean,
        ): ComplexityRouteDecision {
            val decision =
                ComplexityRouter.decide(
                    enabled = true,
                    worker = roles.outer,
                    economy = economyBinding(),
                    signals =
                        ComplexitySignals(
                            taskPrompt = spec.prompt,
                            changedFileCount = turnChangedPaths.get().size,
                            failureStreak = gradleStreak,
                            verifierBackpressure = hasBackpressure,
                        ),
                    tierOverride = spec.complexityTier,
                    escalated = cascadeTier > 0,
                    freeTierActive = freeTierActive,
                )
            ctx.emit("complexity_route", decision.toTelemetryJson(turn, escalated = cascadeTier > 0))
            return decision
        }

        /**
         * One worker turn: model call, tool calls (native or legacy JSON), spin/loop guards, checklist and the
         * final Gradle verification. NEXT starts the next turn; STOP_DELIVERY ends delivery (read-only done).
         */
        private suspend fun workerTurn(
            gear: WheelGear,
            snapshot: SemanticWheelBus.WheelContextSnapshot,
            workerMessages: AppendOnlyTail,
            workerPrefix: ImmutablePrefix,
        ): TurnResult {
            turn++
            turnChangedPaths.invalidate()
            ctx.checkpoint()
            // P22b: PR zaten açık ve CI kırmızı değilse, PR sonrası ek turlar iş sonucunu ERROR'a çevirmemeli.
            if (!heldPrUrl.isNullOrBlank()) {
                postPrWorkerTurns++
                val stop = PostPrCompletionPolicy.stopReason(postPrWorkerTurns, postPrNoToolStreak)
                if (stop != null &&
                    PostPrCompletionPolicy.canCompleteWithExistingPr(heldPrUrl, heldCiStatus, spec.readOnly, spec.evalOnly)
                ) {
                    finalizeWithExistingPr(stop)
                    return TurnResult.STOP_DELIVERY
                }
            }
            when (val verdict = watchdog.evaluate()) {
                is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                    ctx.emit(
                        "watchdog",
                        JSONObject()
                            .put("level", 2)
                            .put("reason", verdict.reason)
                            .put("message", "Watchdog Seviye 2 · Mimara devredildi"),
                    )
                    val watchdogHandoff =
                        handoffLedger.packet(
                            nextAction = "Watchdog stagnation: kök nedeni analiz et ve cerrahi düzeltme planı ver.",
                            sensitiveValues = sensitiveValues,
                        )
                    emitHandoff("WORKER", "ARCHITECT", watchdogHandoff)
                    val advice =
                        consultArchitect(
                            watchdog,
                            roles,
                            gearCtl,
                            verdict.reason,
                            spec,
                            telemetry,
                            handoff = watchdogHandoff,
                            sse = { type, payload -> ctx.emit(type, payload) },
                            freeRouter = freeRouter,
                            tools = tools,
                        )
                    handoffLedger.recordVerifiedFact("Mimar kararı: ${advice.take(160)}")
                    workerMessages.appendStrippingOlderReasoning(JSONObject().put("role", "user").put("content", "Mimar yönlendirmesi:\n$advice"))
                    hasBackpressure = true
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "architect_handoff")
                }

                is ExecutionWatchdog.Verdict.HardStopStagnation -> {
                    throw WatchdogStagnationException(verdict.rootCause3Lines, verdict.stagnantMs)
                }

                ExecutionWatchdog.Verdict.Healthy -> {
                    Unit
                }
            }

            val effort =
                gearCtl.resolveTurnEffort(
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = roles.outer.model,
                        touchedFileCount = turnChangedPaths.get().size,
                        isFirstCompileOrTestFailure = gradleStreak == 1,
                        isVerifierBackpressure = hasBackpressure,
                        repeatedErrorCount = gradleStreak,
                        wheelNode = WheelNode.WORKER,
                        activeRing = gearCtl.currentRing,
                        // G4: measured signals. turnsSinceLastEdit is not tracked by the runner yet, so it stays null.
                        measured =
                            WheelGearAndThinkingController.MeasuredEffortSignals(
                                failureStreak = gradleStreak,
                                turnsSinceLastEdit = null,
                                spentUsd = telemetry.estimatedUsd,
                                budgetUsd = spec.maxBudgetUsd,
                            ),
                    ),
                    recordTelemetry = true,
                )
            effort.measuredAdjustment?.let { adj ->
                ctx.emit(
                    "effort_adjusted",
                    JSONObject()
                        .put("turn", turn)
                        .put("from", adj.from)
                        .put("to", adj.to)
                        .put("reason", adj.reason)
                        .put("message", "Efor ${adj.from} → ${adj.to} · tur $turn (${adj.reason})"),
                )
            }
            // Önek değişmezliği denetimi: sistem + ilk kullanıcı mesajı bayt bazında sabit kalmalı.
            val prefixReport = workerMessages.verify()
            if (!prefixReport.ok) {
                ctx.emit(
                    "prefix_invariant",
                    JSONObject()
                        .put("round", turn)
                        .put("violations", JSONArray(prefixReport.violations))
                        .put("message", "Önek değişmezliği ihlali · tur $turn"),
                )
            }
            val affinityKey = "${ctx.jobId}:${workerPrefix.sha256.take(16)}"
            val outerRoute = stickyRouteKey(roles.outer)
            val innerRoute = stickyRouteKey(roles.inner)
            val affinityDecision =
                stickyCacheTracker.resolve(
                    sessionKey = affinityKey,
                    candidateRoutes = listOf(outerRoute, innerRoute),
                    nowMs = watchdogClock(),
                )
            telemetry.recordStickyDecision(affinityDecision.isWarm)
            // Free Tier Modu: proaktif rotasyon — bu turdan önce uygun ücretsiz uca geç (1 → 2 → 3 → 1).
            // Provider değişirse reasoning/thinking strip + ModelHandoffPacket enjeksiyonu (aynı worktree).
            val activeFreeRouter = freeRouter
            var freeTierCtx: FreeTierCallContext? = null
            if (activeFreeRouter != null && freeActiveEndpointId != null) {
                freeTierCtx = rotateFreeTier(activeFreeRouter, workerMessages)
            }
            val routeDecision = if (spec.complexityRouting) routeWorkerTurn(turn, freeTierCtx != null) else null
            val routedCandidate = routeDecision?.takeIf { it.routed }?.selected
            // P2-2: while the cache is warm, a routed provider switch waits. Stay on the last provider unless it is failing.
            val keepWarm =
                routedCandidate != null &&
                    ProviderSwitchPolicy.keepWarmProvider(
                        routedProvider = routedCandidate.provider,
                        lastProvider = lastWorkerProvider,
                        cacheWarm = affinityDecision.isWarm,
                        lastTurnFailedOver = lastTurnFailedOver,
                    )
            if (keepWarm) {
                ctx.emit(
                    "provider_switch_deferred",
                    JSONObject()
                        .put("round", turn)
                        .put("fromProvider", lastWorkerProvider.orEmpty())
                        .put("toProvider", routedCandidate?.provider.orEmpty())
                        .put("message", "KV-cache sıcak: sağlayıcı değişimi ertelendi · tur $turn"),
                )
            }
            val routedWorker =
                when {
                    routedCandidate == null -> null
                    keepWarm -> lastServedWorker
                    else -> routedCandidate
                }
            val callWorker = routedWorker ?: roles.outer
            val promptMessages =
                toolResultHistory.view(
                    compactWorkerPromptIfNeeded(workerMessages, callWorker.model, freeTierCtx != null),
                    cacheWarm = affinityDecision.isWarm,
                ) { type, payload ->
                    if (type == "tool_result_compaction" && payload.optInt("compactedCount", 0) > 0) {
                        resetReadStateAfterCompaction()
                    }
                    ctx.emit(type, payload)
                }
            // P20b telemetry only: pin the Turn-1 static prefix (canonical JSON + canonical tool definitions) and report
            // when a later turn changes it, or when a volatile timestamp/turn value sits inside the static prefix.
            val promptTools = workerToolDefinitions(readOnly = spec.readOnly, envProvider = envProvider)
            harness
                .observePrefix(
                    turn = turn,
                    staticPrefix = promptMessages.firstOrNull(),
                    toolDefinitions = (0 until promptTools.length()).mapNotNull { promptTools.optJSONObject(it) },
                )?.takeIf { it.drifted || it.volatileLeakDetected || turn == 1 }
                ?.let { report ->
                    ctx.emit(
                        "prefix_pinning",
                        JSONObject()
                            .put("turn", report.turn)
                            .put("drifted", report.drifted)
                            .put("volatileLeakDetected", report.volatileLeakDetected)
                            .put("expectedHash", report.expectedHash.orEmpty())
                            .put("actualHash", report.actualHash.orEmpty())
                            .put("cause", report.suspectedCause.orEmpty()),
                    )
                }
            // Provider-specific reasoning keys from another provider would break the call, so strip them on switch.
            val providerSwitched =
                spec.complexityRouting &&
                    lastWorkerProvider != null &&
                    !callWorker.provider.equals(lastWorkerProvider, ignoreCase = true)
            val callMessages = if (providerSwitched) stripProviderSpecificMessageKeys(promptMessages) else promptMessages
            // P30a: behind TESSERA_PRE_CALL_BUDGET_GUARD (default OFF). Blocks the call before it is sent when its projected
            // cost would pass the cap. Same exemptions as the post-call shouldStopForBudget: uncapped and zero-cost jobs skip it.
            // Messages plus the serialized tool schema, because the runner sends tools on every outer call.
            // B13: the shared estimator. It is anchored to the previous call's real usage.input, and it counts decoded text.
            fun estimateCallInputTokens(): Int =
                TokenEstimator.estimateInputTokens(
                    messageChars = TokenEstimator.messagesChars(callMessages),
                    toolSchemaChars = TokenEstimator.schemaChars(workerToolDefinitions(spec.readOnly, envProvider)),
                    anchor = promptAnchor.current(),
                )
            // B14: price the model the scheduler will pick for this call, not always callWorker. The chain mirrors the
            // inner-model escalation that callLlmMessages uses for this call.
            val guardChain = if (freeTierCtx != null || routedWorker != null) emptyList() else listOf(roles.inner)
            val preCallDecision =
                if (spec.maxBudgetUsd > 0.0 && !isZeroMarginalCostEndpoint(callWorker.baseUrl, callWorker.model, callWorker.provider)) {
                    val pickedModel =
                        rateBudgetScheduler
                            .previewCandidate(
                                callWorker,
                                guardChain,
                                estimateCallInputTokens() + PreCallBudgetGuard.DEFAULT_OUTPUT_TOKEN_ESTIMATE,
                                scope = ctx.jobId,
                            ).model
                    harness.preCallBudgetDecision(
                        spentUsd = telemetry.estimatedUsd,
                        maxBudgetUsd = spec.maxBudgetUsd,
                        model = pickedModel,
                        estimateInputTokens = { estimateCallInputTokens() },
                        cacheHitRatio = promptAnchor.cacheHitRatio(),
                        // B16: an unpriced model in a capped job is priced at the highest tier of its chain.
                        pricedModels =
                            if (Pricing.isKnown(pickedModel)) {
                                listOf(pickedModel)
                            } else {
                                listOf(pickedModel) + guardChain.map { it.model }
                            },
                    )
                } else {
                    null
                }
            preCallDecision?.takeIf { !it.allow }?.let { decision ->
                throw StopException("Pre-call budget guard stopped the job before the next LLM call. ${decision.reason}.")
            }
            // P32a: overflow calls respect the same cap and P30a guard as the primary call.
            val overflowContext =
                OverflowJobContext(spec.bindings) { overflowModel ->
                spec.maxBudgetUsd <= 0.0 ||
                    (
                        telemetry.estimatedUsd < spec.maxBudgetUsd &&
                            harness
                                .preCallBudgetDecision(
                                    spentUsd = telemetry.estimatedUsd,
                                    maxBudgetUsd = spec.maxBudgetUsd,
                                    model = overflowModel,
                                    estimateInputTokens = { estimateCallInputTokens() },
                                )?.allow != false
                    )
            }
            val (llmResp, usedBinding) =
                withContext(overflowContext) {
                callOuterWithInnerFallback(
                    watchdog,
                    if (routedWorker != null) roles.copy(outer = routedWorker) else roles,
                    gearCtl,
                    callMessages,
                    effort,
                    telemetry,
                    includeTools = true,
                    readOnly = spec.readOnly,
                    secretMasker = secretMasker,
                    immutablePrefixCount = 2,
                    sse = { type, payload -> ctx.emit(type, payload) },
                    freeTier = freeTierCtx,
                    escalationTiers = escalationTiers,
                    routedFrom = if (routedWorker != null) roles.outer else null,
                )
                }
            // 200 kaydı callLlmMessages içinde header snapshot ile yapıldı; burada tekrar yok.
            val servedBinding = llmResp.servedBy ?: usedBinding
            promptAnchor.record(llmResp.usage.input, llmResp.usage.cached, TokenEstimator.messagesChars(callMessages))
            // B16: an unpriced model is reported once per job, so the cost figure is not silently a guess.
            if (!Pricing.isKnown(servedBinding.model) && priceFallbackSeen.add(servedBinding.model.lowercase())) {
                val fallback = Pricing.defaultFor(servedBinding.model)
                ctx.emit(
                    "price_fallback",
                    JSONObject()
                        .put("model", servedBinding.model)
                        .put("inputUsdPer1M", fallback.input)
                        .put("outputUsdPer1M", fallback.output)
                        .put("message", "Fiyat tablosunda yok: ${servedBinding.model}; genel yedek fiyat kullanıldı"),
                )
            }
            if (spec.complexityRouting) {
                lastWorkerProvider = servedBinding.provider
                lastServedWorker = servedBinding
                lastTurnFailedOver = !servedBinding.provider.equals(callWorker.provider, ignoreCase = true)
            }
            val usedRoute = stickyRouteKey(servedBinding)
            stickyCacheTracker.recordTurn(
                sessionKey = affinityKey,
                routeKey = usedRoute,
                model = servedBinding.model,
                provider = servedBinding.provider,
                inputTokens = llmResp.usage.input,
                cachedReadTokens = llmResp.usage.cached,
                implicitWrite = true,
                nowMs = watchdogClock(),
            )
            // Tur bazlı cached-token oranı raporlaması (güvenli bölme; input<=0 → %0).
            val turnCachePct = PrefixInvariants.cachePercent(llmResp.usage.cached, llmResp.usage.input)
            ctx.emit(
                "cache",
                JSONObject()
                    .put("round", turn)
                    .put("inputTokens", llmResp.usage.input)
                    .put("cachedTokens", llmResp.usage.cached)
                    .put("cachePct", turnCachePct)
                    .put("stickyWarm", affinityDecision.isWarm)
                    .put("stickyRoute", usedRoute)
                    .put("message", "KV-cache · tur $turn · %$turnCachePct"),
            )
            // Check the endpoint that actually answered: failover can move a paid call to a zero-cost endpoint or back.
            if (shouldStopForBudget(
                    baseUrl = servedBinding.baseUrl,
                    spentUsd = telemetry.estimatedUsd,
                    maxBudgetUsd = spec.maxBudgetUsd,
                    model = servedBinding.model,
                    provider = servedBinding.provider,
                )
            ) {
                throw StopException(
                    "Bot bütçesi (\$%.2f) doldu.".format(spec.maxBudgetUsd),
                )
            }

            // Her turda choices[0].message (role="assistant", content, tool_calls) eksiksiz korunarak eklenir.
            val assistantMsg = JSONObject(llmResp.rawMessage.toString())
            if (assistantMsg.optString("role").isBlank()) assistantMsg.put("role", "assistant")
            workerMessages += assistantMsg

            history += ChatMessage.User("tur #$turn")
            history += ChatMessage.Assistant(llmResp.text.ifBlank { assistantMsg.toString() }, model = roles.outer.model)
            llmResp.text
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let {
                    selfReview = it.take(2_000)
                    workerSummaries += it
                }

            val outputs = ArrayList<String>()
            val touched = ArrayList<String>()

            val reply: WorkerReply
            if (llmResp.toolCalls.isNotEmpty()) {
                postPrNoToolStreak = 0
                handleNativeToolCalls(llmResp, workerMessages, outputs, touched)
                val finish = llmResp.toolCalls.lastOrNull { it.name.trim() == "finish" && validFinish(it.args) }
                if (finish == null) return TurnResult.NEXT
                touched.clear()
                reply = WorkerReply(emptyList(), done = true, summary = finish.args.optString("summary").take(1_200))
            } else {
                reply = parseWorkerReply(llmResp.text)
            }
            // P22b: PR açıkken araç çağrısı ya da bitiş işareti olmayan metin turları "durma" sinyali sayılır.
            if (reply.actions.isNotEmpty() || reply.done) {
                postPrNoToolStreak = 0
            } else if (!heldPrUrl.isNullOrBlank()) {
                postPrNoToolStreak++
            }
            reply.summary
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let {
                    selfReview = it.take(2_000)
                    workerSummaries += it
                }
            val (legacyShellDecision, legacyGitHint) =
                if (llmResp.toolCalls.isEmpty()) {
                    runLegacyActions(reply, workerMessages, outputs, touched)
                } else {
                    RunShellLoopGuard.Decision(RunShellLoopGuard.Action.NONE, 0) to null
                }
            if (touched.isNotEmpty()) {
                allTouchedFiles.addAll(touched)
                mmu.ledger.recordModifiedFiles(touched)
                bus.publishToHub(
                    WheelNode.WORKER,
                    SemanticWheelBus.HubArtifactKind.PATCH,
                    "Tur #$turn yamaları",
                    outputs.joinToString("\n").take(2_400),
                    touched,
                )
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, touched.first())
                noteFileMutatingTurn()
            }
            mmu.evictEligibleToL2Async(history, keepRecentTurns = spec.l1RecentTurns)

            if (legacyShellDecision.action == RunShellLoopGuard.Action.HARD_STOP &&
                !grantShellLoopGrace(workerMessages, legacyShellDecision.count)
            ) {
                ctx.emit(
                    "loop_breaker",
                    JSONObject()
                        .put("tool", "run_shell")
                        .put("count", legacyShellDecision.count)
                        .put("hardStop", true)
                        .put("message", legacyShellDecision.message),
                )
                throw StopException(legacyShellDecision.message)
            }

            val isJsonObj = looksLikeJsonObject(llmResp.text)
            val finishAction = reply.actions.lastOrNull { it.optString("tool").trim() == "finish" && validFinish(it) }
            if (finishAction != null) {
                selfReview = finishAction.optString("summary").take(2_000)
                workerSummaries += selfReview
            }
            val decision =
                completionDecision(
                    explicitDone = reply.done || finishAction != null,
                    textOnly = llmResp.toolCalls.isEmpty() && !isJsonObj && reply.actions.isEmpty(),
                )
            val effectiveDone = decision.done

            if (reply.actions.isEmpty() && !effectiveDone) {
                val msg =
                    "Yanıtında geçerli araç çağrısı yok. Yalnızca araç çağrısı veya JSON protokolüyle yanıtla.\n" +
                        reply.summary.take(800)
                workerMessages.appendStrippingOlderReasoning(JSONObject().put("role", "user").put("content", msg))
                hasBackpressure = true
                return TurnResult.NEXT
            }
            if (!effectiveDone) {
                val rawToolOutputs = outputs.joinToString("\n")
                val keptToolOutputs = rawToolOutputs.take(8_000)
                telemetry.rtk.note(rawToolOutputs, keptToolOutputs)
                workerMessages +=
                    JSONObject()
                        .put("role", "user")
                        .put("content", "Araç çıktıları (tur #$turn):\n$keptToolOutputs")
                if (legacyShellDecision.action == RunShellLoopGuard.Action.STEER) {
                    ctx.emit(
                        "loop_breaker",
                        JSONObject()
                            .put("tool", "run_shell")
                            .put("count", legacyShellDecision.count)
                            .put("hardStop", false)
                            .put("message", legacyShellDecision.message),
                    )
                    workerMessages +=
                        JSONObject()
                            .put("role", "user")
                            .put("content", legacyShellDecision.message)
                    hasBackpressure = true
                } else {
                    hasBackpressure = false
                }
                if (legacyGitHint != null) {
                    ctx.emit(
                        "loop_breaker",
                        JSONObject()
                            .put("tool", "run_shell")
                            .put("gitExitCode", legacyGitHint!!.exitCode)
                            .put("count", legacyGitHint!!.count)
                            .put("hardStop", false)
                            .put("message", legacyGitHint!!.message),
                    )
                    workerMessages +=
                        JSONObject()
                            .put("role", "user")
                            .put("content", legacyGitHint!!.message)
                    hasBackpressure = true
                }
                return TurnResult.NEXT
            }

            if (!spec.readOnly && !requireVerificationEvidence(workerMessages, decision)) return TurnResult.NEXT

            if (checklistGate.isActive && checklistNudges < MAX_CHECKLIST_NUDGES && turn < turnBudget) {
                val check =
                    ChecklistCoverage.evaluate(
                        items = checklistGate.items,
                        changedPaths = (allTouchedFiles + turnChangedPaths.get()).distinct(),
                        diff = jobDiffText(),
                    )
                if (!check.allAddressed) {
                    checklistNudges++
                    val nudge = check.nudgeMessage()
                    ctx.emit(
                        "checklist_gate",
                        JSONObject()
                            .put("nudge", checklistNudges)
                            .put("missingCount", check.missingItems.size)
                            .put("missingNumbers", JSONArray(check.missingItems.map { it.number }))
                            .put("message", nudge),
                    )
                    workerMessages.appendStrippingOlderReasoning(JSONObject().put("role", "user").put("content", nudge))
                    hasBackpressure = true
                    return TurnResult.NEXT
                }
            }

            if (spec.readOnly) {
                gradleSummary = "SKIPPED — readOnly=true; Gradle/project writes are disabled."
                heldStopNote = "readOnly=true — inspection completed without commit, push, or Draft PR."
                criticReviewSummary = "SKIPPED — readOnly=true; Critic/push flow was not run."
                heldCiStatus = VpsGitHubCiWatcher.STATUS_SKIPPED
                return TurnResult.STOP_DELIVERY
            }

            return finalVerify(workerMessages)
        }

        private fun completionDecision(explicitDone: Boolean, textOnly: Boolean): WorkerCompletionDecision {
            // What goes into the open pull request of a chat is measured against its newest commit: taking something back is a change too.
            val inOpenPr = chat != null && change.delivered.isNotEmpty()
            val hasDiff =
                runCatching {
                    if (inOpenPr) return@runCatching change.isUndelivered()
                    val base = spec.baseBranch.trim()
                    val ref =
                        if (VpsLocalTools.isSafeBranch(base)) {
                            listOf("origin/$base", base).firstNotNullOfOrNull { candidate ->
                                val result = tools.runCommand(listOf("git", "merge-base", candidate, "HEAD"))
                                result.output.trim().takeIf { result.exitCode == 0 && it.matches(Regex("[0-9a-fA-F]{40,64}")) }
                            } ?: "HEAD"
                        } else {
                            "HEAD"
                        }
                    val diff = tools.runCommand(listOf("git", "diff", "--name-only", "-z", ref, "--"))
                    val untracked = tools.runCommand(listOf("git", "ls-files", "--others", "--exclude-standard", "-z"))
                    diff.exitCode == 0 && untracked.exitCode == 0 &&
                        (diff.output + "\u0000" + untracked.output).split('\u0000').any {
                            it.isNotBlank() && !VpsLocalTools.isExcludedToolOrCachePath(it)
                        }
                }.getOrDefault(false)
            return workerCompletionDecision(
                explicitDone = explicitDone,
                textOnly = textOnly,
                hasDiff = hasDiff,
                namedTestsPassed = gradleGuard.namedTestEvidence.passed(workspaceFingerprint(tools)),
            )
        }

        /**
         * LB-SHELL: a run_shell hard stop ends the job only when nothing has changed yet, or after one grace.
         * When the worktree already holds the worker's edits, the worker is told to stop exploring and verify,
         * so a long read-only shell run gets real test feedback instead of throwing the work away.
         */
        private fun grantShellLoopGrace(
            workerMessages: AppendOnlyTail,
            count: Int,
        ): Boolean {
            if (shellLoopGuard.graceUsed || spec.readOnly) return false
            val hasDiff = runCatching { completionDecision(explicitDone = true, textOnly = false).canVerify }.getOrDefault(false)
            // The loop breaker is the last resort: one grace either way. With changes the worker is sent to verify them;
            // without any change it is told to stop searching and write the change it has planned (pilot-v10 task 3
            // explored 24 shell calls with no edit and was stopped without ever being told to write).
            shellLoopGuard.grantGrace()
            hasBackpressure = true
            ctx.emit(
                "loop_breaker",
                JSONObject()
                    .put("tool", "run_shell")
                    .put("count", count)
                    .put("hardStop", false)
                    .put("grace", true)
                    .put("hasDiff", hasDiff)
                    .put(
                        "message",
                        if (hasDiff) {
                            "run_shell keşif döngüsü: değişiklik var, işçi doğrulamaya yönlendirildi"
                        } else {
                            "run_shell keşif döngüsü: değişiklik yok, işçi değişikliği yazmaya yönlendirildi"
                        },
                    ),
            )
            workerMessages +=
                JSONObject()
                    .put("role", "user")
                    .put("content", shellLoopGraceMessage(hasDiff))
            return true
        }

        private fun requireVerificationEvidence(
            workerMessages: AppendOnlyTail,
            decision: WorkerCompletionDecision = completionDecision(explicitDone = true, textOnly = false),
        ): Boolean {
            if (decision.canVerify) return true
            workerMessages +=
                JSONObject()
                    .put("role", "user")
                    .put("content", "Diff boş. İşi tamamlamadan önce değişiklik yap veya görevde adı geçen testleri çalıştırıp geçmesini sağla.")
            hasBackpressure = true
            return false
        }

        /** P33b: view that shortens older tool results. Per job. */
        private val toolResultHistory = ToolResultHistoryCompactor()

        /** B13/B14: the last call's real usage, used to anchor the next pre-call estimate and cache discount. Per job. */
        private val promptAnchor = PromptTokenAnchor()

        /** B16: models already reported with a `price_fallback` event in this job. Each model is reported once. */
        private val priceFallbackSeen = HashSet<String>()
        private var lastCompactedTurn: Int = -1
        private var cachedCompactionDigest: JSONObject? = null
        private var cachedCompactedTailCount: Int = 0

        /**
         * Compaction removes turns that earlier reads and searches point to. Their state would then answer
         * "already read" for content the model no longer has, so every compaction starts that state over.
         */
        private fun resetReadStateAfterCompaction() {
            explorationBudgetGuard.clearReadHistory()
            synchronized(readSearchLock) { readSearchCounts.clear() }
            readDeduplicator.reset()
            toolCallLoopGuard.reset()
        }

        /**
         * Keeps the append-only ledger intact; applies tail-only hysteresis and reuses the exact cached digest between compactions
         * so KV-cache stays warm across turns.
         */
        /** L2 pages from the job's NPU memory; staleness is checked against the job's worktree. */
        private fun l2PageRecall(): L2PageRecall =
            object : L2PageRecall {
                override suspend fun search(query: String, topK: Int): List<L2RecalledPage> =
                    mmu.searchMemoryPages(query, topK).map { hit ->
                        L2RecalledPage(hit.page.sourceLabel, hit.page.fullContent, hit.page.createdAtMs)
                    }

                override fun isStale(sourceLabel: String, storedAtMs: Long): Boolean =
                    isStaleFilePage(workdir, sourceLabel, storedAtMs)
            }

        private suspend fun compactWorkerPromptIfNeeded(workerMessages: AppendOnlyTail, model: String, freeTier: Boolean): List<JSONObject> {
            val prefixCount = workerMessages.prefixCount.coerceAtMost(workerMessages.size)
            val prefix = workerMessages.take(prefixCount)
            val activePrompt =
                if (cachedCompactionDigest != null && cachedCompactedTailCount > 0 && (prefixCount + cachedCompactedTailCount) <= workerMessages.size) {
                    prefix + listOfNotNull(cachedCompactionDigest) + workerMessages.drop(prefixCount + cachedCompactedTailCount)
                } else {
                    workerMessages
                }
            val contextWindow = if (freeTier) 0 else com.suarez.coder.llm.ModelPresetRegistry.resolve(model).contextWindow
            val budget = TurnContextCompactor.budgetForContextWindow(contextWindow)
            if (!TurnContextCompactor.shouldCompactTail(activePrompt, prefixCount, turn, lastCompactedTurn, budget)) {
                return activePrompt
            }
            val entries = workerMessages.drop(prefixCount).map(TurnEntry::fromChatMessage)
            val result =
                TurnContextCompactor.compactWithL2Recall(
                    entries,
                    keepRecentTurns = 4,
                    targetTokenBudget = budget.target,
                    jobPrompt = spec.prompt,
                    recall = l2PageRecall(),
                )
            if (!result.compacted) return activePrompt
            resetReadStateAfterCompaction()
            ctx.emit("context_compacted", result.toEventJson().put("round", turn))
            val digest =
                JSONObject()
                    .put("role", "user")
                    .put("content", "Önceki işçi turlarının sıkıştırılmış özeti:\n${result.summaryBlock}")
            cachedCompactionDigest = digest
            cachedCompactedTailCount = result.compactedTurns
            lastCompactedTurn = turn
            return prefix + digest + result.keptTurns.mapNotNull { it.rawMessage }
        }

        /**
         * Diff of this job against its base branch, committed and uncommitted, for the requirement coverage check.
         * Empty when git cannot produce it; the coverage check then relies on the changed paths alone.
         */
        private fun jobDiffText(): String {
            val base = spec.baseBranch.trim()
            for (ref in listOf(base, "origin/$base")) {
                val result = runCatching { tools.runCommand(listOf("git", "diff", "--no-color", "--unified=0", ref)) }.getOrNull() ?: continue
                if (result.exitCode == 0) return result.output.take(2_000_000)
            }
            return ""
        }

        /** P27c: telemetry/SSE note for an injected soft or urgent `run_shell` nudge. It never aborts the job. */
        private fun emitRunShellNudge(
            tool: String,
            nudge: RunShellLoopNudgeInjector.Nudge,
        ) {
            ctx.emit(
                "loop_nudge",
                JSONObject()
                    .put("tool", tool)
                    .put("level", nudge.level.name.lowercase())
                    .put("count", nudge.streak)
                    .put("message", nudge.message),
            )
        }

        /** Legacy JSON-protocol actions (no native tool_calls): runs them and reports the loop-guard state. */
        private suspend fun runLegacyActions(
            reply: WorkerReply,
            workerMessages: AppendOnlyTail,
            outputs: ArrayList<String>,
            touched: ArrayList<String>,
        ): Pair<RunShellLoopGuard.Decision, GitErrorLoopDetector.RecoveryHint?> {
            var legacyShellDecision = RunShellLoopGuard.Decision(RunShellLoopGuard.Action.NONE, 0)
            var legacyGitHint: GitErrorLoopDetector.RecoveryHint? = null
            for (action in reply.actions) {
                ctx.checkpoint()
                val tool = action.optString("tool")
                val normName = tool.trim()
                val path = toolTarget(action)
                val displayArg = toolDisplayArg(normName, action, tools, sensitiveValues)
                val nextToolStep = toolStep + 1
                val (out, didWrite) =
                    executeToolGuarded(
                        tools,
                        mmu,
                        readSearchCounts,
                        gradleGuard,
                        normName,
                        action,
                        readOnly = spec.readOnly,
                        readDeduplicator = readDeduplicator,
                        currentToolStep = nextToolStep,
                        telemetry = telemetry,
                        readSearchLock = readSearchLock,
                        emitEvent = ctx::emit,
                        speculativeEditGuard = speculativeEditGuard,
                        explorationBudgetGuard = explorationBudgetGuard,
                        jobId = ctx.jobId,
                        harness = harness,
                        toolCallLoopGuard = toolCallLoopGuard,
                        changedPaths = turnChangedPaths::get,
                        thresholds = thresholds,
                    )
                turnChangedPaths.afterTool(normName)
                val safeOut =
                    ToolOutputBudget.apply(
                        normName,
                        action,
                        secretMasker.mask(out),
                        onReadTruncated = { last -> explorationBudgetGuard?.narrowRead(action, last) },
                    ) { type, payload -> ctx.emit(type, payload) }
                toolStep = nextToolStep
                telemetry.recordStep()
                val isFileEdit = normName in FILE_EDIT_TOOLS && didWrite
                val shellExit = if (normName == "run_shell") parseExitCode(safeOut) else null
                val shellDecision = shellLoopGuard.onToolCall(normName, isFileEdit, displayArg, shellExit)
                val nudge = runShellNudge.onToolResult(shellLoopGuard.consecutiveShellCalls, safeOut)
                val modelOut = nudge.modelOutput
                nudge.nudge?.let { emitRunShellNudge(normName, it) }
                outputs += "[$tool] $modelOut"
                if (isFileEdit) {
                    gitErrorLoopDetector.reset()
                }
                if (isFileEdit && path.isNotBlank()) {
                    touched += path
                    handoffLedger.recordTouch(path, "$normName · tur #$turn")
                } else if (safeOut.startsWith("ARAÇ HATASI") && normName in FILE_EDIT_TOOLS) {
                    handoffLedger.recordFailedEdit("$normName $path: ${safeOut.take(160)}")
                }
                recordToolWatchdogProgress(
                    watchdog = watchdog,
                    normName = normName,
                    args = action,
                    displayArg = displayArg,
                    safeOut = safeOut,
                )
                if (normName == "run_shell") {
                    parseExitCode(safeOut)?.let { code ->
                        gitErrorLoopDetector.recordShellOutcome(displayArg, code, safeOut)?.let { hint ->
                            legacyGitHint = hint
                        }
                    }
                }
                noteRecentToolCall(normName, displayArg, shellExit)
                if (shellDecision.action.severity > legacyShellDecision.action.severity) {
                    legacyShellDecision = shellDecision
                }
                if (safeOut.startsWith(ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX) || safeOut.startsWith(GRADLE_LOOP_BREAKER_PREFIX)) loopBreakerHits++
                history += ChatMessage.ToolResult("t$turn-${outputs.size}", tool, modelOut)
                val toolPayload =
                    JSONObject()
                        .put("step", toolStep)
                        .put("tool", tool)
                        .put("path", path)
                        .put("message", formatToolMessage(toolStep, normName, displayArg))
                        .put("result", safeOut.take(500))
                if (normName == "run_shell") {
                    toolPayload.put("command", formatShellPreview(displayArg))
                }
                ctx.emit("tool", toolPayload)
            }
            return legacyShellDecision to legacyGitHint
        }

        /** The job's own verification really ran and passed (not "skipped, CI verifies"). */
        fun localVerificationCoversCi(): Boolean =
            verified && !gradleSummary.startsWith("SKIPPED") && !gradleSummary.startsWith("BASELINE")

        /**
         * A Godot repository (no Gradle wrapper, a `project.godot`) gets the engine version its CI downloads, installed
         * once per VPS, and `godot` / `$GODOT_BIN` in `run_shell`. The CI's headless checks become the local verifier.
         */
        /** Appends the user's in-flight messages to the worker conversation; true when there were any. */
        fun takeUserMessages(workerMessages: AppendOnlyTail): Boolean {
            val msgs = ctx.drainUserMessages()
            if (msgs.isEmpty()) return false
            msgs.forEach { message ->
                workerMessages += JSONObject().put("role", "user").put(
                    "content",
                    "Kullanıcı iş sürerken şunu yazdı (asıl görev geçerli; bunu da dikkate al):\n${secretMasker.mask(message.text)}" +
                        if (message.pictures.isEmpty()) "" else "\n\n" + PictureWords.unseen(message),
                )
                handoffLedger.recordVerifiedFact("Kullanıcı mesajı: ${secretMasker.mask(message.text).take(160)}")
            }
            ctx.emit("status", JSONObject().put("message", "Kullanıcı mesajı işçiye iletildi (${msgs.size})"))
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "user_message")
            return true
        }

        /** A Gradle build without `gradlew`: provide Gradle so local verification runs like CI. */
        fun setUpGradleIfNeeded() {
            if (tools.hasGradleWrapper()) return
            val url = runCatching { GradleDistribution.distributionUrlFor(workdir) }.getOrNull() ?: return
            val bin =
                GradleDistribution.ensure(url, envProvider) { line ->
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "gradle_install")
                    ctx.emit("status", JSONObject().put("message", line))
                }
            if (bin != null) {
                tools.gradleExecutable = bin.absolutePath
                // Plain `gradle` works in the shell too. Its absolute path lies outside the worktree, where commands may not reach.
                tools.shellEnvironment += "PATH" to bin.parentFile.path + File.pathSeparator + (System.getenv("PATH") ?: "/usr/bin:/bin")
                handoffLedger.recordVerifiedFact(
                    "Bu repoda gradlew yok; koşucu Gradle'ı sağladı. Derleme ve testleri run_gradle ile çalıştır " +
                        "(Gradle'ı elle kurmaya çalışma). run_shell'de: gradle",
                )
            }
            ctx.emit(
                "status",
                JSONObject().put(
                    "message",
                    if (bin != null) "Gradle hazır (gradlew yok; ${GradleDistribution.distName(url)}) · yerel doğrulama çalışacak"
                    else "Gradle kurulamadı; doğrulama CI'da kalacak",
                ),
            )
        }

        fun setUpGodotIfNeeded() {
            if (tools.hasGradleWrapper()) return
            val plan = runCatching { GodotToolchain.planFor(workdir) }.getOrNull() ?: return
            godotPlan = plan
            val first = plan.checks.first().engine
            val bin =
                GodotToolchain.ensureEngine(first, envProvider) { line ->
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "godot_install")
                    ctx.emit("godot", JSONObject().put("message", line))
                }
            if (bin != null) {
                tools.shellEnvironment = GodotToolchain.shellEnvironment(bin)
                tools.godotVerifier = { runGodotChecks(plan) }
                GitExclude.add(workdir, plan.projects.map { (project, _) -> File("/$project/.godot/").normalize().path + "/" })
                tools.godotImports = lazy { GodotToolchain.restoreImports(plan, workdir, spec.repo, envProvider) }
            }
            ctx.emit(
                "godot",
                JSONObject()
                    .put("source", plan.source)
                    .put("checks", plan.checks.size)
                    .put("engine", first.tag)
                    .put(
                        "message",
                        if (bin != null) {
                            "Godot ${first.tag} hazır · ${plan.checks.size} kontrol yerelde çalışacak (${plan.source})"
                        } else {
                            "Godot kurulamadı; doğrulama CI'da kalacak"
                        },
                    ),
            )
            if (bin != null) {
                handoffLedger.recordVerifiedFact(
                    "Godot ${first.tag} kurulu: run_shell'de `godot` ya da \$GODOT_BIN; run_gradle bu repoda Godot kontrollerini koşar: " +
                        plan.checks.joinToString("; ") { "(${it.workdir}) ${it.label}" }.take(600),
                )
            }
        }

        /**
         * A Rust workspace. Its first build in a new worktree compiles every crate it uses, so the build folder goes from job to
         * job. Without debug information it takes a quarter of the space; a failed test names its line all the same.
         */
        fun setUpCargoIfNeeded() {
            val workspace = BuildRootDetector.cargoRoot(workdir) ?: return
            val folder = workspace.relativeTo(workdir).path
            GitExclude.add(workdir, listOf(if (folder.isEmpty()) "/target/" else "/$folder/target/"))
            if (envProvider(CARGO_DEBUG_INFO) == null) tools.shellEnvironment += CARGO_DEBUG_INFO to "0"
            val store = File(workspacesRoot.absoluteFile.parentFile ?: workspacesRoot, "cargo-build/${"${spec.repo}/$folder".trimEnd('/').replace(Regex("[^A-Za-z0-9._-]+"), "-")}")
            tools.cargoBuild = com.suarez.coder.vps.rust.KeptCargoBuild(workdir, File(workspace, "target"), store)
        }

        /** Godot checks as a Gradle-shaped result, so the repair / spin-breaker path stays one. */
        fun runGodotChecks(plan: GodotToolchain.Plan): VpsLocalTools.GradleResult {
            val r =
                GodotToolchain.run(
                    plan = plan,
                    root = workdir,
                    repoKey = spec.repo,
                    envProvider = envProvider,
                    onProgress = { line ->
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "godot")
                        ctx.emit("godot", JSONObject().put("message", line))
                    },
                )
            godotSkipped = r.skipped
            return VpsLocalTools.GradleResult(r.exitCode, r.output)
        }

        /** [changed] are all files of the job's change. */
        fun runCargoChecks(
            workspace: File,
            changed: List<String>,
        ): VpsLocalTools.GradleResult {
            if (tools.hasTool("cargo")) {
                // The core has already run the tests that the change concerns.
                return com.suarez.coder.vps.rust.CargoGate(workdir, workspace) { tools.runRawShell(it, CARGO_TIMEOUT_SEC) }.check(changed.toSet(), withTests = !coreRuns)
            }
            val result = com.suarez.coder.vps.rust.RustDockerVerifier().verify(workdir)
            return VpsLocalTools.GradleResult(result.exitCode, result.log.ifBlank { result.message })
        }

        /** Blind auditor: final Gradle verification of the turn's work, repairs, then verified state. */
        /** A critic review started while the final Gradle run works, keyed by the diff it saw. */
        private var speculativeCritic: Pair<String, kotlinx.coroutines.Deferred<VpsAdversarialReviewer.Result?>>? = null
        private var speculativeCriticUsed = false

        /** Identifies the exact working state the critic would review (HEAD plus uncommitted changes). */
        private fun diffFingerprint(): String =
            runCatching {
                val head = tools.runCommand(listOf("git", "rev-parse", "HEAD")).output.trim()
                val diff = tools.runCommand(listOf("git", "diff", "HEAD")).output
                val status = tools.runCommand(listOf("git", "status", "--porcelain")).output
                com.suarez.coder.prompt.CanonicalJson.sha256Hex(head + "\n" + status + "\n" + diff)
            }.getOrDefault("")

        /**
         * Pipelining: the final Gradle run takes minutes and the critic waited for it. Now the critic reviews the same
         * diff meanwhile; delivery uses that verdict only when the diff is unchanged (otherwise it reviews again).
         * At most once per job, so a red build costs at most one extra review.
         */
        private suspend fun startSpeculativeCritic() {
            if (!speculativeCriticEnabled || speculativeCriticUsed || !spec.enableCriticReview || spec.readOnly || freeRouter != null) return
            val binding = resolveCriticBinding(spec, roles) ?: return
            val fingerprint = diffFingerprint().ifBlank { return }
            // A diff the static guard sends back to the Worker is not worth a Critic call; runCriticGate re-checks it.
            val staticGuard = preCriticGuardReport()
            if (staticGuard?.shortCircuit == true) return
            speculativeCriticUsed = true
            // Not a child of the job: an unanswered review must never keep the job (or a test) from finishing.
            // The job's finally block cancels it.
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val secrets = listOf(spec.githubToken, spec.apiKey, binding.apiKey) + spec.bindings.map { it.apiKey }
            val handoff =
                handoffLedger.packet(
                    nextAction = "Bağımsız inceleme: diff ve bağlamı denetle; HIGH/CRITICAL bulguları JSON ile bildir.",
                    sensitiveValues = sensitiveValues,
                )
            val deferred =
                scope.async(Dispatchers.IO) {
                    runCatching {
                        runAdversarialReview(
                            reviewer = adversarialReviewer,
                            tools = tools,
                            baseBranch = spec.baseBranch,
                            binding = binding,
                            sensitiveValues = secrets,
                            watchdog = watchdog,
                            gearCtl = gearCtl,
                            telemetry = telemetry,
                            handoff = handoff,
                            verifierEvidence = pendingVerifierEvidenceWithHints(staticGuard),
                            stallFailoverCandidates = criticFailoverCandidates(spec, roles, binding),
                        )
                    }.getOrNull()
                }
            speculativeCritic = fingerprint to deferred
            ctx.emit("critic_review", JSONObject().put("status", "SPECULATIVE").put("message", "Critic, Gradle çalışırken aynı değişikliği inceliyor."))
        }

        /**
         * X1: the change touches no Gradle module, so no Gradle run happens. A changed `.py` file runs pytest instead
         * (when python3 is available); its exit code is the verification result. Otherwise the check is skipped.
         */
        private suspend fun verifyWithoutGradleModule(
            workerMessages: AppendOnlyTail,
            changedPaths: List<String>,
        ): TurnResult {
            val python3 = runCatching { tools.runShell("python3 -c 'import pytest'").exitCode == 0 }.getOrDefault(false)
            val pytest = VpsLocalTools.pythonVerifyCommand(changedPaths, python3) ?: return nothingToVerify(workerMessages, "Gradle modülü değişmedi; Gradle doğrulaması atlandı")
            ctx.emit(
                "verify",
                JSONObject()
                    .put("task", pytest)
                    .put("round", turn)
                    .put("message", "Doğrulama · $pytest (tur $turn)"),
            )
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "final_verify:$turn")
            val result = tools.runShell(pytest)
            if (result.exitCode == NO_PYTHON_TESTS) return nothingToVerify(workerMessages, "Değişen klasörlerde Python testi yok; yerel doğrulama atlandı")
            val tail = result.output.lines().takeLast(40).joinToString("\n").take(1_500)
            ctx.emit(
                "gradle",
                JSONObject()
                    .put("exitCode", result.exitCode)
                    .put("output", tail)
                    .put(
                        "message",
                        if (result.exitCode == 0) "pytest geçti · $pytest" else "pytest başarısız (exit=${result.exitCode})",
                    ),
            )
            if (result.exitCode != 0) {
                workerMessages +=
                    JSONObject()
                        .put("role", "user")
                        .put("content", "pytest başarısız (exit=${result.exitCode}) · $pytest\n$tail\nHatayı düzelt ve yeniden doğrula.")
                hasBackpressure = true
                return TurnResult.NEXT
            }
            val pytestSummary = "pytest doğrulaması geçti · $pytest · exit=0"
            if (securityGateBlocksNonGradle(workerMessages, pytestSummary)) return TurnResult.NEXT
            verified = true
            gradleSummary = pytestSummary
            criticVerifierContext.capture("pytest", pytest, workdir, 0, tail)
            handoffLedger.recordVerifiedFact("pytest geçti · $pytest · exit=0")
            handoffLedger.clearOpenFailures("gradle")
            bus.markVerifierPassed()
            return TurnResult.NEXT
        }

        private suspend fun nothingToVerify(
            workerMessages: AppendOnlyTail,
            note: String,
        ): TurnResult {
            ctx.emit(
                "verify",
                JSONObject()
                    .put("task", "")
                    .put("round", turn)
                    .put("skipped", true)
                    .put("message", note),
            )
            val skippedSummary = "SKIPPED — değişiklik hiçbir Gradle modülüne dokunmuyor; Gradle çalıştırılmadı."
            if (securityGateBlocksNonGradle(workerMessages, skippedSummary)) return TurnResult.NEXT
            handoffLedger.recordVerifiedFact(note)
            verified = true
            gradleSummary = skippedSummary
            criticVerifierContext.captureOwnChecks(emptyList())
            return TurnResult.NEXT
        }

        /**
         * X1: a change outside every Gradle module still goes through the Security & Lint Gate (secrets, banned
         * patterns) before it counts as verified. Returns true when the gate blocked the push.
         */
        private suspend fun securityGateBlocksNonGradle(workerMessages: AppendOnlyTail, summary: String): Boolean {
            val gate =
                tools.runSecurityLintGate(
                    gradleSummary = summary,
                    baselineBranch = if (tools.hasCommitsAheadOf(spec.baseBranch)) spec.baseBranch else null,
                    allowKtlintWarnOnly = ktlintRepairTurns >= MAX_KTLINT_REPAIR_TURNS,
                )
            if (!gate.blocked) {
                gateBlockFeedback = null
                return false
            }
            if (gate.blockedOnlyByKtlint) ktlintRepairTurns++
            gateBlockFeedback = gate.feedback
            ctx.emit(
                "security_gate",
                JSONObject()
                    .put("blocked", true)
                    .put("round", turn)
                    .put("feedback", gate.feedback.take(1_500))
                    .put("message", "Security & Lint Gate · push engellendi (tur $turn)"),
            )
            workerMessages +=
                JSONObject()
                    .put("role", "user")
                    .put("content", securityGateFeedback(gate.feedback))
            hasBackpressure = true
            return true
        }

        /** The speculative verdict when it reviewed exactly the current diff; null means review now. */
        private suspend fun takeSpeculativeCritic(): VpsAdversarialReviewer.Result? {
            val (fingerprint, deferred) = speculativeCritic ?: return null
            speculativeCritic = null
            if (fingerprint != diffFingerprint()) {
                deferred.cancel()
                return null
            }
            return deferred.await()?.takeIf { it.verdict != VpsAdversarialReviewer.Verdict.UNAVAILABLE }
        }

        private suspend fun checkGradleBaseline(
            gradle: VpsLocalTools.GradleResult,
            startedMs: Long,
            workerMessages: AppendOnlyTail,
        ): Pair<Boolean, String> {
            if (gradle.exitCode == 0) return false to ""
            val baseline =
                try {
                    baselineVerifier.check(
                        spec.repo, baseCommitSha, workdir, gradle.output, startedMs, tools.gradleExecutable, tools::runCommandAt,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            val note =
                baseline?.decision?.alreadyRed?.takeIf { it.isNotEmpty() }?.let { ids ->
                    "Tests already failing on base $baseCommitSha (do not repair these as part of this job):\n" +
                        ids.sortedWith(compareBy({ it.task }, { it.testClass }, { it.test }))
                            .joinToString("\n") { "- ${it.task}: ${it.filter}" }
                }.orEmpty()
            if (note.isNotEmpty()) {
                ctx.emit("verify", JSONObject().put("baselineFailures", note).put("message", note.take(1_200)))
                handoffLedger.recordVerifiedFact(note)
                workerMessages += JSONObject().put("role", "user").put("content", note)
            }
            val protectedRed =
                baseline?.decision?.alreadyRed?.let { red ->
                    val changed = runCatching { tools.changedPaths() }.getOrDefault(emptyList())
                    com.suarez.coder.vps.verify.BaselineVerification.protectedTests(
                        red, PromptTestTargets.extract(spec.prompt).classes, changed,
                    )
                }.orEmpty()
            if (protectedRed.isNotEmpty()) {
                val msg =
                    "These failing tests are named in the task or were changed by this job, so they are not excused " +
                        "as already failing on base:\n" + protectedRed.joinToString("\n") { "- ${it.task}: ${it.filter}" }
                ctx.emit("verify", JSONObject().put("message", msg.take(1_200)))
                return false to note
            }
            return (baseline?.passed == true) to note
        }

        private suspend fun finalVerify(workerMessages: AppendOnlyTail): TurnResult {
            // A repository without a Gradle wrapper (Godot, web, …) has no local Gradle check: stopping the job with
            // "./gradlew not found" threw the work away. The change goes to a Draft PR and CI is the verifier.
            val gradleHere = tools.hasGradleWrapper()
            val godot = if (gradleHere) null else godotPlan
            val cargoHere = BuildRootDetector.cargoRoot(workdir)
            val changedForFinal =
                if (godot == null && (gradleHere || cargoHere != null)) {
                    currentChangedPathsForFinalVerify(tools, spec.baseBranch, allTouchedFiles, turnChangedPaths::get)
                } else {
                    emptyList()
                }
            // A build runs when the change touches what it is made of. With no list of changed files, every build runs.
            val forCargo = if (cargoHere == null) emptyList() else BuildRootDetector.cargoPart(workdir, cargoHere, changedForFinal, alone = !gradleHere)
            val forGradle = changedForFinal - forCargo.toSet()
            val cargoRoot = cargoHere?.takeIf { changedForFinal.isEmpty() || forCargo.isNotEmpty() }
            // X1: the change touches no Gradle module (bench scripts, docs, a Rust backend): the module suite is not run at all.
            val gradleUntouched =
                gradleHere && changedForFinal.isNotEmpty() && gradleTask.trim() == DEFAULT_GRADLE_TASK &&
                    (forGradle.isEmpty() || VpsLocalTools.resolveAffectedGradleTask(forGradle, DEFAULT_GRADLE_TASK, spec.evalOnly) == VpsLocalTools.NO_GRADLE_MODULE_TASK)
            if (gradleUntouched && cargoRoot == null) return verifyWithoutGradleModule(workerMessages, changedForFinal)
            val hasGradle = gradleHere && !gradleUntouched
            if (!hasGradle && godot == null && cargoRoot == null) {
                if (!requireVerificationEvidence(workerMessages)) return TurnResult.NEXT
                ctx.emit(
                    "verify",
                    JSONObject()
                        .put("task", "")
                        .put("round", turn)
                        .put("skipped", true)
                        .put("message", if (coreRuns) "Bu depoda Gradle yok; işçinin geçen testleri ve GitHub CI geçerli" else "Yerel doğrulama yok: repoda Gradle sarmalayıcısı (gradlew) bulunmuyor; sonuç CI'dan okunacak"),
                )
                handoffLedger.recordVerifiedFact("Yerel Gradle doğrulaması yok (gradlew bulunmuyor); doğrulama CI'da")
                criticVerifierContext.captureOwnChecks(emptyList())
                verified = true
                gradleSummary = "SKIPPED — repoda gradlew yok; koşucu ayrıca derleme/test çalıştırmadı, doğrulama CI'da."
                return TurnResult.NEXT
            }
            startSpeculativeCritic()
            val cargoTask = if (coreRuns && tools.hasTool("cargo")) "cargo fmt && cargo clippy" else "cargo fmt --check && cargo clippy -- -D warnings && cargo test"
            // ---- Kör Denetçi: Gradle doğrulaması ----
            val finalGradleTask =
                if (godot != null) {
                    "godot"
                } else if (hasGradle) {
                    FastVerifyWiring.resolveFastVerifyGradle(
                        configuredTask = gradleTask,
                        changedPaths = forGradle,
                        isFinalGate = true,
                        resolveFinalTask = { task, paths ->
                            resolveFinalGradleTask(task, paths, spec.evalOnly, this.task, workdir)
                        },
                        repoRoot = workdir,
                    ).task
                } else {
                    cargoTask
                }
            val verifierName =
                when {
                    godot != null -> "Godot"
                    hasGradle && cargoRoot != null -> "Gradle+Cargo"
                    hasGradle -> "Gradle"
                    else -> "Cargo"
                }
            ctx.emit(
                "verify",
                JSONObject()
                    .put("task", finalGradleTask)
                    .put("round", turn)
                    .put("message", "Doğrulama · $finalGradleTask (tur $turn)"),
            )
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "final_verify:$turn")
            val verifyStartedMs = System.currentTimeMillis()
            // The tests the prompt names run first, on their own: a failure there is the verdict, the module suite is skipped.
            val namedTests = PromptTestTargets.extract(task)
            val namedTestsGradle =
                GradleTestTaskPolicy.testTaskOf(finalGradleTask)
                    ?.takeIf { hasGradle && godot == null && namedTests.classes.isNotEmpty() }
                    ?.let { tools.runGradle(it, extraArgs = namedTests.gradleTestArgs()) }
            val rawGradle =
                when {
                    godot != null -> runGodotChecks(godot)
                    namedTestsGradle != null && namedTestsGradle.exitCode != 0 -> namedTestsGradle
                    hasGradle -> tools.runGradle(finalGradleTask)
                    else -> VpsLocalTools.GradleResult(0, "")
                }
            val (baselinePassed, baselineNote) =
                if (hasGradle && godot == null && rawGradle.exitCode != 0) {
                    checkGradleBaseline(rawGradle, verifyStartedMs, workerMessages)
                } else {
                    false to ""
                }
            if (hasGradle && godot == null && rawGradle.exitCode != 0 && !baselinePassed) {
                MachineFault.of(rawGradle.output, workdir)?.let { fault ->
                    machineFault = fault
                    ctx.emit("verify", JSONObject().put("task", finalGradleTask).put("round", turn).put("skipped", true).put("message", "Son kontrol burada çalışamadı: ${fault.words}. Sonuç GitHub CI'dan okunacak"))
                    handoffLedger.recordVerifiedFact("Son kontrol sunucuda çalışamadı (${fault.words}); doğrulama CI'da")
                    verified = true
                    gradleSummary = "SKIPPED — ${fault.words}; doğrulama CI'da."
                    return TurnResult.NEXT
                }
            }
            if (godot != null || hasGradle) {
                emitVerifierResult(
                    tool = if (godot != null) "godot" else "gradle",
                    command = if (godot != null) "godot --headless" else "./gradlew $finalGradleTask",
                    buildRoot = if (godot != null) workdir else BuildRootDetector.gradleRoot(workdir),
                    exitCode = rawGradle.exitCode,
                    output = rawGradle.output,
                )
            }
            val rawCargo = cargoRoot?.let { runCargoChecks(it, changedForFinal) }
            if (rawCargo != null) {
                emitVerifierResult(
                    tool = "cargo",
                    command = cargoTask,
                    buildRoot = cargoRoot,
                    exitCode = rawCargo.exitCode,
                    output = rawCargo.output,
                )
            }
            val effectiveGradle =
                if (baselinePassed) {
                    VpsLocalTools.GradleResult(0, rawGradle.output)
                } else {
                    rawGradle
                }
            val combinedRaw =
                if (rawCargo == null) {
                    effectiveGradle
                } else {
                    VpsLocalTools.GradleResult(
                        if (effectiveGradle.exitCode != 0) effectiveGradle.exitCode else rawCargo.exitCode,
                        listOf(rawGradle.output, rawCargo.output).filter { it.isNotBlank() }.joinToString("\n"),
                    )
                }
            val compressedGradle =
                RtkOutputCompressor.compress(
                    raw = combinedRaw.output,
                    command = if (hasGradle) "gradlew $finalGradleTask" else finalGradleTask,
                    exitCode = combinedRaw.exitCode,
                    config = RtkOutputCompressor.Config(onEmpty = ""),
                )
            telemetry.recordRtkGradleSavings(compressedGradle.bytesSaved, compressedGradle.estimatedTokensSaved)
            val gradle = VpsLocalTools.GradleResult(combinedRaw.exitCode, compressedGradle.output)
            mmu.ledger.recordGradleOutcome(gradle.exitCode, rawOutput = gradle.output)
            ctx.emit(
                "gradle",
                JSONObject()
                    .put("exitCode", gradle.exitCode)
                    .put("output", gradle.output.take(1_200))
                    .put(
                        "message",
                        if (gradle.exitCode == 0) {
                            "$verifierName geçti · $finalGradleTask"
                        } else {
                            "$verifierName başarısız (exit=${gradle.exitCode})"
                        },
                    ),
            )
            if (gradle.exitCode == 0) {
                lastVerifyFailureCount = 0
                verifierRepairAttempts = 0
                heldGradleExit = 0
                // Yeşil tur: SpinBreaker adayını çözülmüş say, sayacı sıfırla.
                evaluateSpinBreaker(spinBreaker, tools, workdir, gradle.output, gradle.exitCode)
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, finalGradleTask)
                telemetry.recordGreenTest(turn)
                val passedSummary =
                    if (godot != null && godotSkipped) {
                        "SKIPPED — Godot içe aktarması bu işte bitmedi; kontroller çalıştırılmadı, doğrulama CI'da."
                    } else if (baselinePassed) {
                        "BASELINE — $finalGradleTask: only tests already failing on base were excluded.\n$baselineNote"
                    } else {
                        "$verifierName doğrulaması geçti · $finalGradleTask · exit=0"
                    }
                val allowKtlintWarn = ktlintRepairTurns >= MAX_KTLINT_REPAIR_TURNS
                val gate =
                    tools.runSecurityLintGate(
                        gradleSummary = passedSummary,
                        baselineBranch = if (tools.hasCommitsAheadOf(spec.baseBranch)) spec.baseBranch else null,
                        allowKtlintWarnOnly = allowKtlintWarn,
                    )
                if (gate.blocked) {
                    if (gate.blockedOnlyByKtlint) ktlintRepairTurns++
                    gateBlockFeedback = gate.feedback
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", true)
                            .put("round", turn)
                            .put("feedback", gate.feedback.take(1_500))
                            .put("message", "Security & Lint Gate · push engellendi (tur $turn)"),
                    )
                    workerMessages +=
                        JSONObject()
                            .put("role", "user")
                            .put("content", securityGateFeedback(gate.feedback))
                    hasBackpressure = true
                    return TurnResult.NEXT
                }
                if (gate.ktlintAutoFormatted) {
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", false)
                            .put("round", turn)
                            .put("ktlintAutoFormatted", true)
                            .put("message", "Security & Lint Gate · ktlint --format ile otomatik düzeltildi"),
                    )
                }
                if (gate.ktlintWarnOnly) {
                    ctx.emit(
                        "security_gate",
                        JSONObject()
                            .put("blocked", false)
                            .put("round", turn)
                            .put("ktlintWarnOnly", true)
                            .put(
                                "message",
                                "Security & Lint Gate · ktlint onarım sınırı ($MAX_KTLINT_REPAIR_TURNS) doldu; " +
                                    "yalnızca biçim uyarısı (warn) olarak kaydedildi",
                            ),
                    )
                }
                gateBlockFeedback = null
                if (!requireVerificationEvidence(workerMessages)) return TurnResult.NEXT
                verified = true
                gradleSummary = passedSummary
                // Keep the handoff wording for a normal green run; only a baseline pass records the baseline note.
                handoffLedger.recordVerifiedFact(
                    if (baselinePassed) passedSummary else "$verifierName geçti · $finalGradleTask · exit=0",
                )
                handoffLedger.clearOpenFailures("gradle")
                bus.markVerifierPassed()
                bus.publishToHub(
                    WheelNode.VERIFIER,
                    SemanticWheelBus.HubArtifactKind.AUDIT,
                    "Doğrulama geçti",
                    gradle.output.take(1_500),
                )
                if (gradleStreak > 0) recovery.onResolved("Gradle derleme hatası", "Cerrahi onarım turları", "Derleme yeşile döndü")
                gradleStreak = 0
            } else {
                heldGradleExit = gradle.exitCode
                val currentFailures = parseErrorCount(gradle.output)
                val previousFailures = lastVerifyFailureCount
                if (previousFailures != null && currentFailures != null && currentFailures > previousFailures) {
                    val rollback = runCatching { speculativeEditGuard.rollbackIfWorse(previousFailures, currentFailures) }.getOrNull()
                    if (rollback?.rolledBack == true) {
                        val payload = speculativeEditGuard.rollbackSsePayload(rollback, previousFailures, currentFailures)
                        ctx.emit("speculative_edit_guard", payload)
                    }
                }
                if (currentFailures != null) lastVerifyFailureCount = currentFailures
                val verifierCommand =
                    when {
                        godot != null -> "godot --headless"
                        hasGradle && rawGradle.exitCode != 0 -> "./gradlew $finalGradleTask"
                        rawCargo != null -> cargoTask
                        else -> finalGradleTask
                    }
                val failureOutput =
                    when {
                        hasGradle && rawGradle.exitCode != 0 -> rawGradle.output
                        rawCargo != null -> rawCargo.output
                        else -> combinedRaw.output
                    }
                val failureDigest =
                    VerifierRepairLoopPolicy.classifyAndExtract(verifierCommand, gradle.exitCode, failureOutput)
                // P23b: behind TESSERA_BEST_OF_N (default OFF), cheap-tier only. Shadow decision: it reports whether a
                // best-of-2 second attempt would be warranted, and does not launch one.
                harness.bestOfNShadowDecision(
                    workerModel = roles.outer.model,
                    zeroMarginalCost = isZeroMarginalCostEndpoint(roles.outer.baseUrl, roles.outer.model, roles.outer.provider),
                    verificationPassed = false,
                    failedTestCount = currentFailures ?: 0,
                    costUsd = telemetry.estimatedUsd,
                    remainingBudgetUsd =
                        if (spec.maxBudgetUsd > 0.0) spec.maxBudgetUsd - telemetry.estimatedUsd else Double.POSITIVE_INFINITY,
                )?.let { warranted ->
                    ctx.emit(
                        "best_of_n_decision",
                        JSONObject()
                            .put("launched", false)
                            .put("secondAttemptWarranted", warranted)
                            .put("message", "Best-of-N shadow · second attempt warranted=$warranted (not launched)"),
                    )
                }
                var repairPrompt: String? = null
                if (VerifierRepairLoopPolicy.shouldAttemptMicroRepair(failureDigest, verifierRepairAttempts)) {
                    verifierRepairAttempts++
                    ctx.emit(
                        "verifier_repair_attempt",
                        JSONObject()
                            .put("message", "Verifier micro-repair · deneme $verifierRepairAttempts/2")
                            .put("attempt", verifierRepairAttempts)
                            .put("category", failureDigest.category.name)
                            .put("diagnostics", JSONArray(failureDigest.diagnostics)),
                    )
                    repairPrompt = VerifierRepairLoopPolicy.buildRepairPrompt(failureDigest, verifierRepairAttempts)
                }
                gradleStreak++
                if (gradleStreak >= spec.cascadeAfterFailures &&
                    escalateWorker("$gradleStreak art arda doğrulama hatası", workerMessages)
                ) {
                    gradleStreak = 0
                    spinBreaker.resetProgress()
                }
                // SpinBreaker: yalnızca dışsal sinyaller (imza + hata sayısı + tree hash).
                val spinAction = evaluateSpinBreaker(spinBreaker, tools, workdir, gradle.output, gradle.exitCode)
                ctx.emit(
                    "spin_breaker",
                    JSONObject()
                        .put("action", spinAction.name)
                        .put("mode", if (spec.spinBreakerEnforce) "enforce" else "shadow")
                        .put("consecutiveNoProgressTurns", spinBreaker.consecutiveNoProgressTurns)
                        .put("candidateTrips", spinBreaker.candidateTrips)
                        .put("handoffCount", spinBreaker.handoffCount)
                        .put("failureSignatureHash", spinBreaker.failureSignatureHash)
                        .put("telemetry", spinBreaker.toTelemetryJson())
                        .put("message", "SpinBreaker · ${spinAction.name} · tur $turn"),
                )
                when (spinAction) {
                    SpinAction.SHADOW_CANDIDATE -> {
                        workerMessages +=
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "content",
                                    "[SPIN-BREAKER:SHADOW] Aynı hata imzası dışsal ilerleme olmadan tekrar ediyor " +
                                        "(tur $turn). Shadow mod: döngü durdurulmadı; farklı bir düzeltme dene.",
                                )
                        hasBackpressure = true
                    }

                    SpinAction.ARCHITECT_HANDOFF -> {
                        val spinHandoff =
                            handoffLedger.packet(
                                nextAction =
                                    "SpinBreaker: aynı hata imzası ilerlemesiz tekrar ediyor; " +
                                        "kök nedeni analiz et ve cerrahi düzeltme planı ver.",
                                sensitiveValues = sensitiveValues,
                            )
                        emitHandoff("WORKER", "ARCHITECT", spinHandoff)
                        val spinAdvice =
                            consultArchitect(
                                watchdog,
                                roles,
                                gearCtl,
                                "SpinBreaker ARCHITECT_HANDOFF · ${spinBreaker.toTelemetryJson()}\n${gradle.output.take(3_000)}",
                                spec,
                                telemetry,
                                handoff = spinHandoff,
                                sse = { type, payload -> ctx.emit(type, payload) },
                                freeRouter = freeRouter,
                                tools = tools,
                                sourceErrorText = gradle.output,
                            )
                        handoffLedger.recordVerifiedFact("SpinBreaker mimar kararı: ${spinAdvice.take(160)}")
                        workerMessages +=
                            JSONObject().put("role", "user").put("content", "SpinBreaker mimar yönlendirmesi:\n$spinAdvice")
                        hasBackpressure = true
                    }

                    SpinAction.STOP_INCOMPLETE -> {
                        // Cascade first: a stronger model gets the same failure instead of the job stopping.
                        if (escalateWorker("döngü kesici: aynı hata ilerlemesiz tekrar etti", workerMessages)) {
                            spinBreaker.resetProgress()
                            gradleStreak = 0
                        } else {
                            throw StopException(
                                "SpinBreaker STOP_INCOMPLETE: dışsal ilerleme olmadan aynı hata imzası tekrar etti. " +
                                    spinBreaker.toTelemetryJson(),
                            )
                        }
                    }

                    SpinAction.NONE -> {
                        Unit
                    }
                }
                watchdog.recordGradleCompletion(finalGradleTask, gradle.exitCode, gradle.output)
                firstErrorLines(gradle.output).forEach { handoffLedger.recordOpenFailure("gradle", it) }
                val resolution =
                    bus.routeVerifierFailure(
                        findings = firstErrorLines(gradle.output),
                        affectedFiles = tools.changedPaths().ifEmpty { listOf(finalGradleTask) },
                        fullErrorOrStacktrace = gradle.output.take(6_000),
                        consecutiveLocalFailures = gradleStreak,
                        round = turn,
                        queryForIntent = spec.prompt,
                    )
                val rec =
                    recovery.onBlocked(
                        "Gradle derleme hatası: ${gradle.output.take(1_500)}",
                        errorCount = parseErrorCount(gradle.output),
                        passedTests = gradle.output.lineSequence().count { it.trimEnd().endsWith(" PASSED") },
                    )
                val verifyFeedback =
                    when (resolution) {
                        is SemanticWheelBus.VerifierFailureResolution.LocalBackEdge -> {
                            ctx.emit(
                                "backpressure",
                                JSONObject()
                                    .put("round", turn)
                                    .put("streak", gradleStreak)
                                    .put("message", "Geri basınç · tur $turn (seri $gradleStreak)"),
                            )
                            resolution.capsule.renderCompact() + "\n" + rec.feedback
                        }

                        is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord -> {
                            // Ardışık 2 Gradle hatası: ROUTER atlanır, VERIFIER ⇢ PLANNER Hata Kirişi.
                            // gradleStreak is not reset here: the tier escalation counts consecutive failures, and a
                            // handoff to the architect must not hide them from it.
                            ctx.emit(
                                "failure_chord",
                                JSONObject()
                                    .put("round", turn)
                                    .put("packet", resolution.packet.renderCompact().take(2_000))
                                    .put("l2PageId", resolution.packet.l2MemoryPageId ?: -1)
                                    .put("message", "FailureChord · Mimara cerrahi devir (tur $turn)"),
                            )
                            gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
                            val architectHandoff =
                                handoffLedger.packet(
                                    nextAction = "Kök nedeni analiz et ve işçiye tek turluk cerrahi düzeltme planı ver.",
                                    sensitiveValues = sensitiveValues,
                                )
                            emitHandoff("WORKER", "ARCHITECT", architectHandoff)
                            val advice =
                                consultArchitect(
                                    watchdog,
                                    roles,
                                    gearCtl,
                                    resolution.packet.renderCompact(),
                                    spec,
                                    telemetry,
                                    handoff = architectHandoff,
                                    sse = { type, payload -> ctx.emit(type, payload) },
                                    freeRouter = freeRouter,
                                    tools = tools,
                                    sourceErrorText = gradle.output,
                                )
                            handoffLedger.recordVerifiedFact("Mimar kararı: ${advice.take(160)}")
                            bus.publishToHub(
                                WheelNode.PLANNER,
                                SemanticWheelBus.HubArtifactKind.PLAN,
                                "FailureChord cerrahi planı",
                                advice,
                            )
                            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "failure_chord_handoff")
                            advice + "\n" + rec.feedback
                        }
                    }
                val focusedFeedback =
                    listOfNotNull(TestFailureClassifier.repairGuidance(failureOutput), repairPrompt, verifyFeedback)
                        .joinToString("\n\n")
                val exemplarHint = gradleGuard.testExemplarHint(tools.root, combinedRaw.output)
                // G3: root-cause summary at the top of the worker feedback; on any failure the legacy message is sent.
                val rootCause = RootCauseFeedback.summarize(failureOutput)
                if (rootCause != null) {
                    ctx.emit(
                        "root_cause",
                        JSONObject()
                            .put("round", turn)
                            .put("summary", rootCause)
                            .put("message", "Kök neden · ${rootCause.lineSequence().firstOrNull().orEmpty().take(160)}"),
                    )
                }
                workerMessages +=
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            RootCauseFeedback.verifyFeedbackMessage(
                                turn = turn,
                                baselineNote = baselineNote,
                                focusedFeedback = focusedFeedback,
                                exemplarHint = exemplarHint,
                                rootCause = rootCause,
                            ),
                        )
                hasBackpressure = true
                if (rec.action == AutoRecoveryPolicy.Action.STOP_WITH_REPORT) throw StopException(rec.feedback)
                gateBlockFeedback = null
            }
            return TurnResult.NEXT
        }

        /** Native `tool_calls` turn: runs each call through the guards, records outputs and touched files. */
        private suspend fun handleNativeToolCalls(
            llmResp: LlmResponse,
            workerMessages: AppendOnlyTail,
            outputs: ArrayList<String>,
            touched: ArrayList<String>,
        ) {
            var batchShellDecision = RunShellLoopGuard.Decision(RunShellLoopGuard.Action.NONE, 0)
            var batchGitHint: GitErrorLoopDetector.RecoveryHint? = null
            // Ardışık saf salt-okunur bloklar sınırlı paralel koşar; mutating/shell/Gradle çağrıları
            // her zaman tekil ve sıralı kalır. Yanıt sırası özgün toolCalls sırasıyla birebir korunur.
            val batches = partitionToolCallBatches(llmResp.toolCalls.map { it.name })
            for (batch in batches) {
                ctx.checkpoint()
                val batchStartStep = toolStep
                val results: List<Pair<String, Boolean>> =
                    if (batch.size > 1) {
                        val permits = Semaphore(MAX_PARALLEL_READ_TOOLS)
                        coroutineScope {
                            batch
                                .mapIndexed { offset, index ->
                                    async(Dispatchers.IO) {
                                        permits.withPermit {
                                            val tc = llmResp.toolCalls[index]
                                            executeToolGuarded(
                                                tools,
                                                mmu,
                                                readSearchCounts,
                                                gradleGuard,
                                                tc.name.trim(),
                                                tc.args,
                                                readOnly = spec.readOnly,
                                                readDeduplicator = readDeduplicator,
                                                currentToolStep = batchStartStep + 1 + offset,
                                                telemetry = telemetry,
                                                readSearchLock = readSearchLock,
                                                emitEvent = ctx::emit,
                                                speculativeEditGuard = speculativeEditGuard,
                                                explorationBudgetGuard = explorationBudgetGuard,
                                                jobId = ctx.jobId,
                                                harness = harness,
                                                toolCallLoopGuard = toolCallLoopGuard,
                                                changedPaths = turnChangedPaths::get,
                                                thresholds = thresholds,
                                            )
                                        }
                                    }
                                }.awaitAll()
                        }
                    } else {
                        val tc = llmResp.toolCalls[batch.first()]
                        listOf(
                            executeToolGuarded(
                                tools,
                                mmu,
                                readSearchCounts,
                                gradleGuard,
                                tc.name.trim(),
                                tc.args,
                                readOnly = spec.readOnly,
                                readDeduplicator = readDeduplicator,
                                currentToolStep = batchStartStep + 1,
                                telemetry = telemetry,
                                readSearchLock = readSearchLock,
                                emitEvent = ctx::emit,
                                speculativeEditGuard = speculativeEditGuard,
                                explorationBudgetGuard = explorationBudgetGuard,
                                jobId = ctx.jobId,
                                harness = harness,
                                toolCallLoopGuard = toolCallLoopGuard,
                                changedPaths = turnChangedPaths::get,
                                thresholds = thresholds,
                            ),
                        )
                    }
                for ((offset, index) in batch.withIndex()) {
                    val tc = llmResp.toolCalls[index]
                    val normName = tc.name.trim()
                    turnChangedPaths.afterTool(normName)
                    val path = toolTarget(tc.args)
                    val displayArg = toolDisplayArg(normName, tc.args, tools, sensitiveValues)
                    val (out, didWrite) = results[offset]
                    val safeOut =
                        ToolOutputBudget.apply(
                            normName,
                            tc.args,
                            secretMasker.mask(out),
                            onReadTruncated = { last -> explorationBudgetGuard?.narrowRead(tc.args, last) },
                        ) { type, payload -> ctx.emit(type, payload) }
                    toolStep = batchStartStep + offset + 1
                    telemetry.recordStep()
                    val isFileEdit = normName in FILE_EDIT_TOOLS && didWrite
                    val shellExit = if (normName == "run_shell") parseExitCode(safeOut) else null
                    val shellDecision = shellLoopGuard.onToolCall(normName, isFileEdit, displayArg, shellExit)
                    val nudge = runShellNudge.onToolResult(shellLoopGuard.consecutiveShellCalls, safeOut)
                    val modelOut = nudge.modelOutput
                    nudge.nudge?.let { emitRunShellNudge(normName, it) }
                    outputs += "[${tc.name}] $modelOut"
                    if (isFileEdit) {
                        gitErrorLoopDetector.reset()
                    }
                    if (isFileEdit && path.isNotBlank()) {
                        touched += path
                        handoffLedger.recordTouch(path, "$normName · tur #$turn")
                    } else if (safeOut.startsWith("ARAÇ HATASI") && normName in FILE_EDIT_TOOLS) {
                        handoffLedger.recordFailedEdit("$normName $path: ${safeOut.take(160)}")
                    }
                    recordToolWatchdogProgress(
                        watchdog = watchdog,
                        normName = normName,
                        args = tc.args,
                        displayArg = displayArg,
                        safeOut = safeOut,
                    )
                    if (normName == "run_shell") {
                        parseExitCode(safeOut)?.let { code ->
                            gitErrorLoopDetector.recordShellOutcome(displayArg, code, safeOut)?.let { hint ->
                                batchGitHint = hint
                            }
                        }
                    }
                    noteRecentToolCall(normName, displayArg, shellExit)
                    if (shellDecision.action.severity > batchShellDecision.action.severity) {
                        batchShellDecision = shellDecision
                    }
                    if (safeOut.startsWith(ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX) || safeOut.startsWith(GRADLE_LOOP_BREAKER_PREFIX)) loopBreakerHits++
                    history += ChatMessage.ToolResult(tc.id, tc.name, modelOut)
                    // Eksiksiz tool_call_id eşleşmesiyle role="tool" çıktısını kalıcı geçmişe ekle.
                    workerMessages +=
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", tc.id)
                            .put("content", modelOut)
                    val toolPayload =
                        JSONObject()
                            .put("step", toolStep)
                            .put("tool", tc.name)
                            .put("path", path)
                            .put("message", formatToolMessage(toolStep, normName, displayArg))
                            .put("result", safeOut.take(500))
                    if (normName == "run_shell") {
                        toolPayload.put("command", formatShellPreview(displayArg))
                    }
                    ctx.emit("tool", toolPayload)
                }
            }
            if (touched.isNotEmpty()) {
                allTouchedFiles.addAll(touched)
                mmu.ledger.recordModifiedFiles(touched)
                bus.publishToHub(
                    WheelNode.WORKER,
                    SemanticWheelBus.HubArtifactKind.PATCH,
                    "Tur #$turn yamaları",
                    outputs.joinToString("\n").take(2_400),
                    touched,
                )
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, touched.first())
                noteFileMutatingTurn()
            }
            mmu.evictEligibleToL2Async(history, keepRecentTurns = spec.l1RecentTurns)
            when (batchShellDecision.action) {
                RunShellLoopGuard.Action.HARD_STOP -> {
                    loopBreakerHits++
                    if (grantShellLoopGrace(workerMessages, batchShellDecision.count)) return
                    ctx.emit(
                        "loop_breaker",
                        JSONObject()
                            .put("tool", "run_shell")
                            .put("count", batchShellDecision.count)
                            .put("hardStop", true)
                            .put("message", batchShellDecision.message),
                    )
                    throw StopException(batchShellDecision.message)
                }

                RunShellLoopGuard.Action.STEER -> {
                    loopBreakerHits++
                    ctx.emit(
                        "loop_breaker",
                        JSONObject()
                            .put("tool", "run_shell")
                            .put("count", batchShellDecision.count)
                            .put("hardStop", false)
                            .put("message", batchShellDecision.message),
                    )
                    workerMessages +=
                        JSONObject()
                            .put("role", "user")
                            .put("content", batchShellDecision.message)
                    hasBackpressure = true
                }

                RunShellLoopGuard.Action.NONE -> {
                    hasBackpressure = false
                }
            }
            if (batchGitHint != null) {
                ctx.emit(
                    "loop_breaker",
                    JSONObject()
                        .put("tool", "run_shell")
                        .put("gitExitCode", batchGitHint!!.exitCode)
                        .put("count", batchGitHint!!.count)
                        .put("hardStop", false)
                        .put("message", batchGitHint!!.message),
                )
                workerMessages +=
                    JSONObject()
                        .put("role", "user")
                        .put("content", batchGitHint!!.message)
                hasBackpressure = true
            }
        }

        /**
         * Free tier mode: before this turn, move to the next available free endpoint (waiting out cooldowns), and
         * on a provider change strip provider-specific keys and inject a handoff packet. Returns the call context.
         */
        private suspend fun rotateFreeTier(
            activeFreeRouter: FreeTierPoolRouter,
            workerMessages: AppendOnlyTail,
        ): FreeTierCallContext? {
            var freeTierCtx: FreeTierCallContext? = null
            var sel = activeFreeRouter.select()
            var cooldownWaitedMs = 0L
            while (sel == null && cooldownWaitedMs <= FREE_POOL_MAX_COOLDOWN_WAIT_MS) {
                val waitMs =
                    (activeFreeRouter.waitMsUntilNextAvailable() ?: 0L)
                        .coerceIn(1L, FREE_POOL_COOLDOWN_CAP_MS)
                cooldownWaitedMs += waitMs
                watchdog.recordProgress(
                    ExecutionWatchdog.ProgressKind.STAGE_CHANGED,
                    "free_pool_cooldown_wait",
                )
                ctx.emit(
                    "free_tier_cooldown_wait",
                    JSONObject()
                        .put("waitMs", waitMs)
                        .put("message", "Free Tier havuzu cooldown'da; ${waitMs}ms bekleniyor"),
                )
                delay(waitMs)
                sel = activeFreeRouter.select()
            }
            if (sel != null && sel.endpoint.id != freeActiveEndpointId) {
                val fromProvider = roles.outer.provider
                val to = sel.endpoint
                roles =
                    roles.copy(
                        outer = to.toFreeBinding("worker"),
                        inner = to.toFreeBinding("planner"),
                        architect = to.toFreeBinding("architect"),
                    )
                freeActiveEndpointId = to.id
                ctx.emit(
                    "free_tier_rotate",
                    JSONObject()
                        .put("active", to.id)
                        .put("activeLabel", to.label)
                        .put("provider", to.provider)
                        .put("model", to.model)
                        .put("switchedFrom", sel.switchedFromId ?: JSONObject.NULL)
                        .put("reason", sel.switchReason ?: "")
                        .put("rotationCount", activeFreeRouter.status().rotationCount)
                        .put("message", "Free Tier rotasyon · ${to.label} (${sel.switchReason})"),
                )
                if (!to.provider.equals(fromProvider, ignoreCase = true)) {
                    val stripped = stripProviderSpecificMessageKeys(workerMessages.toList())
                    val diffStat =
                        runCatching {
                            tools.runCommand(listOf("git", "diff", "--stat")).output
                        }.getOrDefault("")
                    val remaining =
                        checklistGate
                            .evaluate(
                                workerSummaries.joinToString("\n"),
                                allTouchedFiles,
                            ).missingItems
                            .map { "#${it.number} ${it.title}" }
                    val packet =
                        ModelHandoffPacket.create(
                            goal = spec.prompt.take(1_200),
                            lockedConstraints =
                                listOf(
                                    "allowAutoMerge=false",
                                    "hedef yalnızca ${spec.newBranch}",
                                    "Free Tier: yalnızca ücretsiz uçlar",
                                ),
                            verifiedFacts =
                                buildList {
                                    if (diffStat.isNotBlank()) add("git diff --stat: ${diffStat.take(600)}")
                                    if (remaining.isNotEmpty()) add("Kalan checklist: ${remaining.joinToString(", ")}")
                                    if (gradleSummary.isNotBlank()) add("Son doğrulama: ${gradleSummary.take(300)}")
                                },
                            openFailures =
                                if (gradleSummary.isNotBlank()) {
                                    listOf(
                                        com.suarez.coder.handoff
                                            .OpenFailure("verification", gradleSummary.take(300)),
                                    )
                                } else {
                                    emptyList()
                                },
                            nextAction = "Aynı worktree'den devam et; kalan maddeleri uygula ve run_gradle ile doğrula.",
                            sensitiveValues = sensitiveValues,
                        )
                    emitHandoff(fromProvider, to.provider, packet)
                    // Append-only: strip edilmiş kopya + handoff yeni mesajlar olarak eklenir (önek baytları korunur).
                    workerMessages.appendTurnTail(
                        JSONObject()
                            .put("role", "system")
                            .put("content", freeTierHandoffSystemPrefix(to)),
                    )
                    workerMessages.appendTurnTail(
                        JSONObject()
                            .put("role", "user")
                            .put("content", HandoffRenderer.render(packet)),
                    )
                    @Suppress("UNUSED_EXPRESSION")
                    stripped
                }
            }
            freeTierCtx =
                FreeTierCallContext(
                    router = activeFreeRouter,
                    activeEndpointId = freeActiveEndpointId!!,
                    activeProvider = roles.outer.provider,
                    onRotate = { ep, reason ->
                        roles =
                            roles.copy(
                                outer = ep.toFreeBinding("worker"),
                                inner = ep.toFreeBinding("planner"),
                                architect = ep.toFreeBinding("architect"),
                            )
                        freeActiveEndpointId = ep.id
                        ctx.emit(
                            "free_tier_rotate",
                            JSONObject()
                                .put("active", ep.id)
                                .put("activeLabel", ep.label)
                                .put("provider", ep.provider)
                                .put("model", ep.model)
                                .put("reason", reason)
                                .put("rotationCount", activeFreeRouter.status().rotationCount)
                                .put("message", "Free Tier rotasyon · ${ep.label} ($reason)"),
                        )
                    },
                    buildHandoffMessages = { fromProvider, to ->
                        val diffStat =
                            runCatching {
                                tools.runCommand(listOf("git", "diff", "--stat")).output
                            }.getOrDefault("")
                        val remaining =
                            checklistGate
                                .evaluate(
                                    workerSummaries.joinToString("\n"),
                                    allTouchedFiles,
                                ).missingItems
                                .map { "#${it.number} ${it.title}" }
                        val packet =
                            ModelHandoffPacket.create(
                                goal = spec.prompt.take(1_200),
                                lockedConstraints =
                                    listOf(
                                        "allowAutoMerge=false",
                                        "hedef yalnızca ${spec.newBranch}",
                                        "Free Tier: yalnızca ücretsiz uçlar",
                                    ),
                                verifiedFacts =
                                    buildList {
                                        if (diffStat.isNotBlank()) add("git diff --stat: ${diffStat.take(600)}")
                                        if (remaining.isNotEmpty()) add("Kalan checklist: ${remaining.joinToString(", ")}")
                                    },
                                openFailures =
                                    if (gradleSummary.isNotBlank()) {
                                        listOf(
                                            com.suarez.coder.handoff
                                                .OpenFailure("verification", gradleSummary.take(300)),
                                        )
                                    } else {
                                        emptyList()
                                    },
                                nextAction = "Aynı worktree'den devam et; kalan maddeleri uygula ve run_gradle ile doğrula.",
                                sensitiveValues = sensitiveValues,
                            )
                        emitHandoff(fromProvider, to.provider, packet)
                        stripProviderSpecificMessageKeys(workerMessages.toList()) +
                            listOf(
                                JSONObject().put("role", "system").put("content", freeTierHandoffSystemPrefix(to)),
                                JSONObject().put("role", "user").put("content", HandoffRenderer.render(packet)),
                            )
                    },
                )
            return freeTierCtx
        }

        /** Opt-in safe auto-merge (5 gates) and the optional post-merge release. Off by default. */
        private suspend fun autoMergeIfAllowed() {
            // ---- Opt-in Safe Auto-Merge (5 kapı) + opsiyonel post-merge Release ----
            // Varsayılan (allowAutoMerge=false) iken bu blok hiç merge çağırmaz.
            if (spec.effectiveAllowAutoMerge()) {
                val mergeToken = VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)
                val gateReasons = ArrayList<String>()
                if (!spec.effectiveAllowAutoMerge()) gateReasons += "allowAutoMerge etkin değil"
                if (heldGradleExit != 0) gateReasons += "yerel Gradle geçmedi (exit=$heldGradleExit)"
                if (heldSecurityBlocked) gateReasons += "pre-PR Security & Lint Gate blocked"
                if (heldCriticBlocked) gateReasons += "çözülmemiş HIGH/CRITICAL Critic bulgusu var"
                if (heldCiStatus != VpsGitHubCiWatcher.STATUS_GREEN) {
                    gateReasons += "GitHub CI GREEN değil (ciStatus=$heldCiStatus)"
                }
                if (heldPrNumber <= 0) gateReasons += "PR numarası bulunamadı"
                if (mergeToken.isBlank()) gateReasons += "githubToken yok"
                if (gateReasons.isEmpty()) {
                    val mergeResult =
                        tools.squashMergePullRequest(
                            repo = spec.repo,
                            prNumber = heldPrNumber,
                            commitTitle = "feat(vps): ${spec.prompt.lineSequence().first().take(100)}",
                            githubToken = mergeToken,
                        )
                    heldMerged = mergeResult.merged
                    heldMergeSha = mergeResult.sha
                    ctx.emit(
                        "auto_merge",
                        JSONObject()
                            .put("merged", mergeResult.merged)
                            .put("prNumber", heldPrNumber)
                            .put("mergeSha", mergeResult.sha)
                            .put("httpCode", mergeResult.httpCode)
                            .put(
                                "reason",
                                if (mergeResult.merged) "5 kapı geçti; squash merge tamamlandı" else mergeResult.message,
                            ).put("message", "Auto-merge: ${if (mergeResult.merged) "merged" else "blocked"}"),
                    )
                    if (mergeResult.merged && spec.autoRelease && !spec.readOnly) {
                        val releaseResult =
                            tools.publishGitHubRelease(
                                repo = spec.repo,
                                targetBranch = spec.baseBranch.ifBlank { "main" },
                                requestedTag = spec.releaseTag,
                                releaseName = spec.releaseTag,
                                body = "Tessera VPS auto-release · PR #$heldPrNumber · merge ${mergeResult.sha}",
                                githubToken = mergeToken,
                            )
                        heldReleaseUrl = releaseResult.htmlUrl
                        heldReleaseTag = releaseResult.tagName
                        ctx.emit(
                            "release_published",
                            JSONObject()
                                .put("published", releaseResult.published)
                                .put("tagName", releaseResult.tagName)
                                .put("releaseTag", releaseResult.tagName)
                                .put("releaseUrl", releaseResult.htmlUrl)
                                .put("httpCode", releaseResult.httpCode)
                                .put("message", releaseResult.message)
                                .put("reason", releaseResult.message),
                        )
                    }
                } else {
                    ctx.emit(
                        "auto_merge",
                        JSONObject()
                            .put("merged", false)
                            .put("prNumber", heldPrNumber)
                            .put("mergeSha", "")
                            .put("reason", gateReasons.joinToString("; "))
                            .put("message", "Auto-merge engellendi: ${gateReasons.joinToString("; ")}"),
                    )
                }
            }
        }

        /** Final report: telemetry footer, summary, benchmark record, and the `complete` event. */
        private suspend fun completeJob() {
            val stats = bus.stats()
            val efforts = gearCtl.effortCounts()
            val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
            val completionFooter =
                formatTelemetryFooter(
                    elapsedMs = elapsedMs,
                    inputTokens = telemetry.inputTokens,
                    outputTokens = telemetry.outputTokens,
                    cachedTokens = telemetry.cachedTokens,
                    estimatedUsd = telemetry.estimatedUsd,
                )
            val telemetryLine =
                formatCompletionTelemetry(
                    innerModel = roles.inner.model,
                    innerTurns = telemetry.innerTurns,
                    outerModel = roles.outer.model,
                    outerTurns = telemetry.outerTurns,
                    failureChords = stats.failureChordCount,
                    elapsedMs = elapsedMs,
                    inputTokens = telemetry.inputTokens,
                    outputTokens = telemetry.outputTokens,
                    cachedTokens = telemetry.cachedTokens,
                    estimatedUsd = telemetry.estimatedUsd,
                )
            val npuSavings = VpsGitHubCiWatcher.npuSavingsLine(spec.npuSemanticHints)
            val diffStat = heldDiff.ifBlank { "(git diff --stat boş)" }
            val touchedForReport =
                (allTouchedFiles + runCatching { tools.changedPaths() }.getOrDefault(emptyList())).distinct().sorted()
            val newFilesForReport = tools.withoutDownloads(tools.untrackedPaths().toList())
            val workerFinalSummary =
                (listOf(selfReview) + workerSummaries.reversed()).firstOrNull { it.isNotBlank() }.orEmpty()
            val whatWasDone =
                buildWhatWasDone(
                    workerSummary = tools.redactSensitiveText(workerFinalSummary, sensitiveValues),
                    touchedFiles = touchedForReport,
                    newFiles = newFilesForReport,
                    gradleSummary = gradleSummary,
                    prUrl = heldPrUrl,
                    readOnly = spec.readOnly,
                )
            val modelBreakdownText = formatModelUsageBreakdown(telemetry.modelBreakdownSnapshot())
            val criticFull = tools.redactSensitiveText(criticReviewSummary)
            val summaryText =
                VpsGitHubCiWatcher.renderDeliverySummary(
                    prUrl = heldPrUrl,
                    branch = spec.newBranch,
                    headSha = heldSha,
                    ciStatus = heldCiStatus,
                    localTest = gradleSummary,
                    diffStat = diffStat,
                    securityGate = heldSecurity,
                    npuSavings = npuSavings,
                    telemetry = telemetryLine,
                    failingChecks = heldFailingChecks,
                    stopNote = heldStopNote,
                ) + "\n\n" +
                    whatWasDone +
                    "\n\n## Model Kullanımı\n" +
                    modelBreakdownText +
                    "\n\nAdversarial Critic Review:\n" + criticFull.take(1_000)
            val fullReportText =
                VpsGitHubCiWatcher.renderDeliverySummary(
                    prUrl = heldPrUrl,
                    branch = spec.newBranch,
                    headSha = heldSha,
                    ciStatus = heldCiStatus,
                    localTest = gradleSummary,
                    diffStat = diffStat,
                    securityGate = heldSecurity,
                    npuSavings = npuSavings,
                    telemetry = telemetryLine,
                    failingChecks = heldFailingChecks,
                    stopNote = heldStopNote,
                ) + "\n\n" +
                    whatWasDone +
                    "\n\n## Model Kullanımı\n" +
                    modelBreakdownText +
                    "\n\nAdversarial Critic Review:\n" + criticFull
            val persistedReport =
                if (spec.readOnly) {
                    runCatching {
                        ReportPersistence.persistFullReport(
                            reportsDir = File(workdir, "reports"),
                            report = fullReportText,
                        )
                    }.getOrNull()
                } else {
                    null
                }
            persistedReport?.let { persisted ->
                ctx.emit("readonly_report", ReportPersistence.toMetadata(persisted))
            }
            // Before finalizing delivery, run deterministic zero-turn fixer on modified files (non-fatal)
            runCatching {
                val changed = tools.changedPaths()
                if (changed.isNotEmpty()) {
                    val paths = changed.mapNotNull { p ->
                        val f = java.io.File(workdir, p)
                        if (f.isFile) f.toPath() else null
                    }
                    if (paths.isNotEmpty()) {
                        com.suarez.coder.vps.autofix.DeterministicZeroTurnFixer.fixFiles(paths)
                    }
                }
            }

            val failingArr = JSONArray()
            heldFailingChecks.forEach { failingArr.put(it) }
            ctx.emit(
                "delivery",
                JSONObject()
                    .put(
                        "message",
                        when {
                            spec.readOnly -> "Salt-okunur inceleme tamamlandı; commit/push/PR yapılmadı"
                            heldPrUrl.isNullOrBlank() && heldSha.isBlank() -> VpsGitHubCiWatcher.EMPTY_DELIVERY_HEADER
                            else -> VpsGitHubCiWatcher.DELIVERED_HEADER
                        },
                    ).put("prUrl", heldPrUrl ?: JSONObject.NULL)
                    .put("ciStatus", heldCiStatus)
                    .put("branch", spec.newBranch)
                    .put("diffStat", diffStat)
                    .put("npuSavings", npuSavings)
                    .put("adversarialCriticReview", criticFull.take(6_000))
                    .put("reportPath", persistedReport?.path ?: JSONObject.NULL)
                    .put("reportSummary", persistedReport?.summary ?: JSONObject.NULL),
            )
            val rtkBytesSaved = telemetry.rtkGradleBytesSaved.get() + tools.rtkShellBytesSaved.get()
            val rtkTokensSaved = telemetry.rtkGradleTokensSaved.get() + tools.rtkShellTokensSaved.get()
            telemetryFlushed = true
            runCatching {
                emitBenchmarkSummary(
                    ctx = ctx,
                    spec = spec,
                    roles = roles,
                    telemetry = telemetry,
                    elapsedMs = elapsedMs,
                    terminalType = "completed",
                    prUrl = benchmarkPrUrl,
                    rtkShellBytesSaved = tools.rtkShellBytesSaved.get(),
                )
            }
            runCatching { emitJobSummary(status = "completed", elapsedMs = elapsedMs) }
            ctx.complete(
                "completed",
                JSONObject()
                    .put("summary", summaryText)
                    .put("answer", tools.redactSensitiveText(lastWords.ifBlank { workerFinalSummary }, sensitiveValues).take(MAX_ANSWER_CHARS))
                    .put("whatWasDone", whatWasDone)
                    .put("modelBreakdown", telemetry.modelBreakdownJson())
                    .put("modelUsageText", modelBreakdownText)
                    .put("toolLatency", telemetry.toolLatency.toJson())
                    .put("telemetry", telemetryLine)
                    .put("footer", completionFooter)
                    .put("branch", spec.newBranch)
                    .put("headSha", heldSha)
                    .put("diffStat", diffStat)
                    .put("files", changedFilesJson())
                    .put("checks", checksJson())
                    .put("localTest", gradleSummary)
                    .put("securityGate", heldSecurity)
                    .put("adversarialCriticReview", tools.redactSensitiveText(criticReviewSummary).take(6_000))
                    .put(
                        "visualProof",
                        visualProofReport?.let { r ->
                            JSONObject()
                                .put("artifactCount", r.artifacts.size)
                                .put("passed", r.passed)
                                .put("pixelDiffPct", r.pixelDiff?.let { it.diffRatio * 100.0 } ?: JSONObject.NULL)
                                .put("diffRatio", r.pixelDiff?.diffRatio ?: JSONObject.NULL)
                                .put("dimensionMismatch", r.pixelDiff?.dimensionMismatch ?: false)
                        } ?: JSONObject.NULL,
                    ).put("criticRepairCycles", criticRepairCycles)
                    .put("ciStatus", heldCiStatus)
                    .put("failingChecks", failingArr)
                    .put("ciRepairCycles", ciRepairs)
                    .put("rebaseAttempts", rebaseAttempts)
                    .put("npuSavings", npuSavings)
                    .put("durationMs", elapsedMs)
                    .put("elapsedMs", elapsedMs)
                    .put("turns", telemetry.innerTurns + telemetry.outerTurns)
                    .put("prUrl", heldPrUrl ?: JSONObject.NULL)
                    .put("reportPath", persistedReport?.path ?: JSONObject.NULL)
                    .put("reportSummary", persistedReport?.summary ?: JSONObject.NULL)
                    .put("draft", heldPrUrl != null && !heldMerged)
                    .put("allowAutoMerge", spec.effectiveAllowAutoMerge())
                    .put("merged", heldMerged)
                    .put("mergeSha", heldMergeSha)
                    .put("prNumber", heldPrNumber)
                    .put("releaseUrl", heldReleaseUrl)
                    .put("releaseTag", heldReleaseTag)
                    .put("model", roles.outer.model.ifBlank { roles.inner.model })
                    .put("inputTokens", telemetry.inputTokens)
                    .put("outputTokens", telemetry.outputTokens)
                    .put("cachedTokens", telemetry.cachedTokens)
                    .put("estimatedUsd", telemetry.estimatedUsd)
                    .put("rtkBytesSaved", rtkBytesSaved)
                    .put("rtkTokensSaved", rtkTokensSaved)
                    .put("readDedupeHits", telemetry.readDedupeHits)
                    .put("readDedupeBytesSaved", telemetry.readDedupeBytesSaved)
                    .put("readDedupeTokensSaved", telemetry.readDedupeTokensSaved)
                    .put("stickyWarmHits", telemetry.stickyWarmHits)
                    .put("maskedSecretsCount", secretMasker.maskedSecretCount())
                    .put("graphIndexedFiles", telemetry.graphIndexedFiles)
                    .put("graphNeighborhoodHits", telemetry.graphNeighborhoodHits)
                    .put("proof", heldProof.ifBlank { "proof beklenmedi" })
                    .put("failureChords", stats.failureChordCount)
                    .put("backpressure", stats.backpressureCount)
                    .put("effort", "LOW:${efforts.low} MED:${efforts.medium} HIGH:${efforts.high + efforts.xHigh}")
                    .put("spinBreaker", spinBreaker.toTelemetryJson())
                    .put("recovery", recovery.report().take(1_500)),
            )
            cleanCompletedWithDraftPr = !spec.readOnly && !heldPrUrl.isNullOrBlank()
        }

        /**
         * Opt-in minimalist ReAct coding loop (`harness=minimal` / `TESSERA_MINIMAL_HARNESS=on`).
         * Bypasses Planner, AutoSwarm, MMU, SemanticWheelBus, ExplorationBudgetGuard, LoopBreaker,
         * and aggressive tool-result compaction for clean KV-cache preservation and A/B benchmarking.
         */
        private suspend fun executeMinimalHarness() {
            val minimalMaxTurns = (spec.maxWorkerTurns ?: com.suarez.coder.vps.harness.MinimalCodingLoop.DEFAULT_MAX_TURNS).coerceIn(1, 150)
            ctx.emit(
                "harness_mode",
                JSONObject()
                    .put("mode", "minimal")
                    .put("model", roles.outer.model)
                    .put("maxTurns", minimalMaxTurns)
                    .put("message", "Minimal Coding Harness aktif · ${roles.outer.model} (maxTurns=$minimalMaxTurns)"),
            )
            val loop =
                com.suarez.coder.vps.harness.MinimalCodingLoop(
                    worktreeRoot = workdir,
                    tools = tools,
                    readOnly = spec.readOnly,
                    maxTurns = minimalMaxTurns,
                    maxBudgetUsd = spec.maxBudgetUsd,
                )
            val decision =
                gearCtl.resolveTurnEffort(
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = roles.outer.model,
                        wheelNode = WheelNode.WORKER,
                    ),
                    recordTelemetry = false,
                )
            val outcome =
                loop.run(
                    prompt = spec.prompt,
                    repoRules = repoRulesBlock,
                    checkpoint = { ctx.checkpoint() },
                    emit = { type, payload -> ctx.emit(type, payload) },
                    callLlm = { messages, toolDefs ->
                        val beforeUsd = telemetry.estimatedUsd
                        val resp =
                            callLlmMessages(
                                watchdog = watchdog,
                                binding = roles.outer,
                                messages = messages,
                                decision = decision,
                                includeTools = true,
                                readOnly = spec.readOnly,
                                secretMasker = secretMasker,
                                immutablePrefixCount = 1,
                                sse = { evType, evPayload -> ctx.emit(evType, evPayload) },
                                customTools = toolDefs,
                                allowEmptyResponse = true,
                            )
                        val served = resp.servedBy ?: roles.outer
                        telemetry.record(WheelRing.OUTER_PARALLEL_WORKERS, served, resp.usage, roleOverride = "worker")
                        val deltaUsd = (telemetry.estimatedUsd - beforeUsd).coerceAtLeast(0.0)
                        com.suarez.coder.vps.harness.MinimalCodingLoop.TurnResponse(
                            text = resp.text,
                            rawMessage = resp.rawMessage,
                            toolCalls =
                                resp.toolCalls.map { tc ->
                                    com.suarez.coder.vps.harness.MinimalCodingLoop.ToolCall(
                                        id = tc.id,
                                        name = tc.name,
                                        args = tc.args,
                                    )
                                },
                            promptTokens = resp.usage.input,
                            completionTokens = resp.usage.output,
                            cachedTokens = resp.usage.cached,
                            costUsd = deltaUsd,
                        )
                    },
                )
            val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
            if (spec.evalOnly) {
                runHiddenEval(stopReason = outcome.stopReason)
            } else if (!spec.readOnly && outcome.changedFiles.isNotEmpty()) {
                val gate =
                    tools.runSecurityLintGate(
                        gradleSummary = "",
                        baselineBranch = if (tools.hasCommitsAheadOf(spec.baseBranch)) spec.baseBranch else null,
                        allowKtlintWarnOnly = true,
                    )
                heldSecurity = gate.checklist
                if (!gate.blocked) {
                    val pushedUrl =
                        tools.commitPushAndDraftPr(
                            message = PrHygiene.sanitizeTitle("feat(vps): ${spec.prompt}", branchName = spec.newBranch),
                            newBranch = spec.newBranch,
                            baseBranch = spec.baseBranch,
                            repo = spec.repo,
                            githubToken = spec.githubToken,
                            proofSummary = "Minimal harness (${outcome.turns} turns, ${outcome.toolCalls} tool calls)",
                            gradleSummary = "",
                            gradleOutputCapChars = thresholds.gradleOutputCapChars,
                            selfReview = outcome.summary.take(4_000),
                            adversarialReviewSummary = "SKIPPED — minimal harness",
                            securityChecklist = gate.checklist,
                            securityGate = gate,
                            forceWithLease = false,
                            branchPrefix = spec.branchPrefix,
                            readOnly = false,
                            mutationSummary = "",
                            visualProofMarkdown = "",
                            draftPr = true,
                            localVerifiedMarker = false,
                        )
                    if (pushedUrl != null) {
                        heldPrUrl = pushedUrl
                        benchmarkPrUrl = pushedUrl
                    }
                }
            }
            completeLoopJob("minimal", elapsedMs, outcome.summary, outcome.turns, outcome.toolCalls, outcome.stopReason, outcome.changedFiles)
        }

        /** Ends a job that does not go through [completeJob]: telemetry, benchmark record, job summary, `completed` event. */
        private fun completeLoopJob(
            harnessName: String,
            elapsedMs: Long,
            summary: String,
            turns: Int,
            toolCalls: Int,
            stopReason: String,
            changedFiles: List<String>,
            /** What the user reads as the reply, when the message needed one and no change. */
            answer: String? = null,
            closedPr: String? = null,
            film: JSONObject? = null,
        ) {
            val telPayload =
                buildTelemetryPayload(
                    telemetry = telemetry,
                    roles = roles,
                    failureChords = 0,
                    elapsedMs = elapsedMs,
                    rtkShellBytesSaved = tools.rtkShellBytesSaved.get(),
                    rtkShellTokensSaved = tools.rtkShellTokensSaved.get(),
                    maskedSecretsCount = secretMasker.maskedSecretCount(),
                )
            if (!telemetryFlushed) {
                runCatching { ctx.emit("telemetry", telPayload) }
                telemetryFlushed = true
            }
            // An answer in a chat is no run to compare: without a pull request it would count as one that failed.
            if (answer == null) {
                runCatching {
                    emitBenchmarkSummary(
                        ctx = ctx,
                        spec = spec,
                        roles = roles,
                        telemetry = telemetry,
                        elapsedMs = elapsedMs,
                        terminalType = "completed",
                        prUrl = benchmarkPrUrl,
                        rtkShellBytesSaved = tools.rtkShellBytesSaved.get(),
                    )
                }
            }
            runCatching { emitJobSummary(status = "completed", elapsedMs = elapsedMs) }
            ctx.complete(
                "completed",
                JSONObject()
                    .put("harness", harnessName)
                    .put("summary", summary.take(8_000))
                    .put("answered", answer != null)
                    .put("answer", answer ?: JSONObject.NULL)
                    .put("turns", turns)
                    .put("toolCalls", toolCalls)
                    .put("stopReason", stopReason)
                    .put("changedFiles", JSONArray(changedFiles))
                    .put("prUrl", closedPr ?: heldPrUrl ?: JSONObject.NULL)
                    .put("prClosed", closedPr != null)
                    .put("branch", spec.newBranch)
                    .putOpt("film", film)
                    .put("durationMs", elapsedMs)
                    .put("estimatedUsd", telemetry.estimatedUsd)
                    .put("modelBreakdown", telemetry.modelBreakdownJson()),
            )
        }

        // ---- Core harness (core/CoreLoop): the plain tool loop with layers that can each be switched off ----

        /** Connects a [CoreHarness] to this job: model calls, money, user messages and cancellation. */
        private inner class JobCoreHost(
            private val gear: WheelGear,
            /** Set for a swarm branch. It works in its own worktree, and the user's messages go to the main conversation. */
            private val branch: VpsParallelSwarmRunner.SubWorkerContext? = null,
        ) : CoreHost {
            /** The conversation in progress. */
            var session: CoreSession? = null
            private var failureStreak = 0

            /** Replies in a row that ended while the model was still thinking. */
            private var cutThoughts = 0
            private val branchWorker = branch?.let { resolveSwarmBranchBinding(it.branchIndex, spec, freeRouter, roles).binding }

            /** The model at work. The main conversation can move to a stronger one while the job runs. */
            val worker: VpsModelBinding get() = branchWorker ?: roles.outer

            /** The model that took over when the quota or the limit of [worker] was used up. It stays for the rest of the job. */
            private var movedTo: VpsModelBinding? = null

            /** How much of the conversation was there then. What another provider sealed in it means nothing to this one. */
            private var messagesBeforeMove = 0
            private val atWork: VpsModelBinding get() = movedTo ?: worker

            override fun isTakenBack(): Boolean = chat != null && branch == null && change.isTakenBack()

            private fun backups(): List<VpsModelBinding> =
                when {
                    branch != null -> swarmSubWorkerFailoverCandidates(worker, roles, spec, freeRouter)
                    // A free job never falls back to a model that costs money.
                    freeRouter != null -> emptyList()
                    else -> distinctAvailableFailoverCandidates(worker, lowTpmLast(listOf(roles.inner) + escalationTiers + listOf(roles.architect)))
                }

            /** Claude's cache of the conversation holds for one effort only, and a thought of its own that was cut off cannot go back. */
            private val isClaude: Boolean get() = ClaudeMessagesClient.serves(atWork.baseUrl, atWork.model)

            /** One model call. A model that fails hands over to the job's other models; a busy one is waited for. */
            private suspend fun call(
                messages: List<JSONObject>,
                toolDefinitions: JSONArray?,
                effort: WheelGearAndThinkingController.TurnEffortContext,
                role: String,
                freeTier: FreeTierCallContext? = null,
            ): CoreReply {
                val spentBefore = telemetry.estimatedUsd
                val mayCut = toolDefinitions != null && !isClaude && cutThoughts < MAX_CUT_THOUGHTS && coreSwitches(atWork).isOn("think_cap", LayerCost.FREE)
                val decision = gearCtl.resolveTurnEffort(effort, recordTelemetry = true)
                val asked = atWork
                val kept = messagesBeforeMove.coerceAtMost(messages.size)
                val sent = if (movedTo == null) messages else stripProviderSpecificMessageKeys(messages.take(kept)) + messages.drop(kept)
                var isMoving = false
                var usedUp: String? = null

                fun note(
                    type: String,
                    payload: JSONObject,
                ) {
                    if (type == "model_budget_routed") {
                        isMoving = true
                        if (payload.optString("reason") == "quota_used_up") usedUp = payload.optString("fromModel")
                    }
                    emit(type, payload)
                }

                suspend fun answer() =
                    outlastOutages { isDown ->
                        callLlmMessages(
                            watchdog = watchdog,
                            binding = asked,
                            messages = sent,
                            decision = decision,
                            includeTools = toolDefinitions != null,
                            readOnly = spec.readOnly,
                            secretMasker = secretMasker,
                            immutablePrefixCount = 1,
                            sse = ::note,
                            freeTier = freeTier,
                            // Moving costs the provider's cache of the conversation, so it takes more than a short breakdown.
                            escalationCandidates = if (isDown) backups() else emptyList(),
                            stallFailoverCandidates = backups(),
                            customTools = toolDefinitions,
                            allowEmptyResponse = true,
                            repairToolArgs = true,
                            maxOutputTokens = CORE_MAX_OUTPUT_TOKENS,
                            mustCallTool = cutThoughts > 0,
                            streamLimits = if (mayCut) OpenAiSseReader.Limits(maxThinkingChars = CORE_MAX_THINKING_CHARS) else OpenAiSseReader.Limits(),
                            live = ctx.live.takeIf { branch == null && toolDefinitions != null },
                        )
                    }
                val resp =
                    try {
                        answer()
                    } catch (e: IOException) {
                        // The last error is that of the stand-in, but the user has to hear what began it.
                        throw if (usedUp == null) e else IOException("$usedUp kotası bitti, yerine denenen model de yanıt vermedi: ${e.message}", e)
                    }
                if (isMoving && freeTier == null) {
                    resp.servedBy?.takeIf { !sameModelBinding(it, asked) }?.let {
                        movedTo = it
                        messagesBeforeMove = messages.size
                    }
                }
                cutThoughts = if (!resp.isUsable && resp.truncated) cutThoughts + 1 else 0
                // A stream the reader cut has no token count of its own. Its input was the conversation so far, most of it cached.
                val known = session?.contextTokens?.takeIf { resp.truncated && resp.usage.input == 0L && it > 0L }
                val usage = if (known == null) resp.usage else resp.usage.copy(input = known, cached = known)
                telemetry.record(WheelRing.OUTER_PARALLEL_WORKERS, resp.servedBy ?: asked, usage, roleOverride = role)
                return CoreReply(
                    text = resp.text,
                    rawMessage = resp.rawMessage,
                    toolCalls = resp.toolCalls.map { CoreToolCall(it.id, it.name, it.args) },
                    promptTokens = usage.input,
                    completionTokens = usage.output,
                    cachedTokens = usage.cached,
                    costUsd = (telemetry.estimatedUsd - spentBefore).coerceAtLeast(0.0),
                    truncated = resp.truncated,
                )
            }

            /**
             * Sends a call again while the provider is down. The conversation has not changed, so waiting loses nothing,
             * and giving up would throw away all the work so far: a live job ended like that after 41 minutes.
             */
            private suspend fun <T> outlastOutages(call: suspend (isDown: Boolean) -> T): T {
                val startedAt = watchdogClock()
                var waitedMs = 0L
                var pauseMs = FIRST_OUTAGE_PAUSE_MS
                while (true) {
                    try {
                        return call(waitedMs > 0L)
                    } catch (e: Exception) {
                        if (!isProviderOutage(e) || waitedMs >= MAX_OUTAGE_PAUSES_MS || watchdogClock() - startedAt >= MAX_OUTAGE_MS) throw e
                        emit(
                            "llm_retry",
                            JSONObject()
                                .put("reason", "provider_outage")
                                .put("delayMs", pauseMs)
                                .put("message", "Sağlayıcı yanıt vermiyor (${e.message.orEmpty().take(80)}); iş korunuyor, ${pauseMs / 1_000} sn sonra aynı çağrı yinelenecek"),
                        )
                        watchdog.recordExternalWait("provider_outage")
                        retrySleeper(pauseMs)
                        watchdog.recordExternalWait("provider_outage")
                        ctx.checkpoint()
                        waitedMs += pauseMs
                        pauseMs = (pauseMs * 2).coerceAtMost(MAX_OUTAGE_PAUSE_MS)
                    }
                }
            }

            override suspend fun callWorker(
                messages: List<JSONObject>,
                tools: JSONArray,
            ): CoreReply {
                val current = session
                if (current != null) {
                    if (branch == null) {
                        turn = current.turns
                        toolStep = current.toolCalls
                    }
                    // Effort only goes up: moving it back and forth would cost the provider's prompt cache each time. The one
                    // exception is the turn after a cut thought, where reading the history once more is cheaper than thinking on.
                    failureStreak = maxOf(failureStreak, current.work.sameFailureStreak())
                }
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "core_turn${branch?.subtask?.id.orEmpty()}")
                // A cheap model makes up for its size by thinking longer, and its thinking costs next to nothing.
                val thinksLonger = gear == WheelGear.GEAR_3_ARCHITECT || coreSwitches(atWork).isOn("think", LayerCost.PAID)
                val effort =
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = atWork.model,
                        roleEffortOverride = atWork.effort.ifBlank { if (!isClaude) null else if (thinksLonger) "high" else ClaudeModel.DEFAULT_EFFORT },
                        isSingleFilePatch = true,
                        isVerifierBackpressure = thinksLonger,
                        repeatedErrorCount = failureStreak,
                        wheelNode = WheelNode.WORKER,
                        followsCutThought = cutThoughts > 0,
                    )
                val role = if (branch == null) "worker" else "swarm"
                val router = freeRouter?.takeIf { branch == null && freeActiveEndpointId != null } ?: return call(messages, tools, effort, role)
                // Free tier: the pool may move to another endpoint first. What it has to say joins the conversation.
                val history = AppendOnlyTail.of(messages)
                val endpoint = rotateFreeTier(router, history)
                val added = history.drop(messages.size).map { JSONObject().put("role", "user").put("content", it.optString("content")) }
                current?.messages?.addAll(added)
                return call(messages + added, tools, effort, role, endpoint)
            }

            /** The model the user bound for the hard moments. A swarm branch and a free job work without it. */
            private val architectBinding: VpsModelBinding?
                get() =
                    roles.architect.takeIf { it.model.isNotBlank() && it.baseUrl.isNotBlank() && branch == null && freeRouter == null }

            override val architect: String?
                get() =
                    architectBinding
                        ?.takeIf { !sameModelBinding(it, worker) && spec.bindings.any { b -> b.role.trim().equals("architect", ignoreCase = true) && b.model.isNotBlank() } }
                        ?.model

            override suspend fun ask(
                purpose: String,
                system: String,
                user: String,
            ): CoreReply? {
                val messages = listOf(JSONObject().put("role", "system").put("content", system), JSONObject().put("role", "user").put("content", user))
                if (purpose == ArchitectLayer.PURPOSE) return askArchitect(messages)
                val effort = WheelGearAndThinkingController.TurnEffortContext(modelId = worker.model, isVerifierBackpressure = true, wheelNode = WheelNode.VERIFIER)
                return call(messages, null, effort, purpose)
            }

            /** The worker gets on without an answer, so the architect has one try and not much time for it. */
            private suspend fun askArchitect(messages: List<JSONObject>): CoreReply? {
                val architect = architectBinding ?: return null
                val spentBefore = telemetry.estimatedUsd
                val effort = WheelGearAndThinkingController.TurnEffortContext(modelId = architect.model, isVerifierBackpressure = true, wheelNode = WheelNode.PLANNER)
                val resp =
                    try {
                        withTimeoutOrNull(CORE_ARCHITECT_LIMIT_MS) {
                            callLlmMessages(
                                watchdog = watchdog,
                                binding = architect,
                                messages = messages,
                                decision = gearCtl.resolveTurnEffort(effort, recordTelemetry = true),
                                readOnly = spec.readOnly,
                                secretMasker = secretMasker,
                                immutablePrefixCount = 1,
                                sse = ::emit,
                                allowEmptyResponse = true,
                                maxOutputTokens = CORE_ARCHITECT_MAX_OUTPUT_TOKENS,
                            )
                        }
                    } catch (t: Throwable) {
                        if (endsJob(t)) throw t
                        null
                    }
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "core_architect")
                if (resp == null) {
                    emit("status", JSONObject().put("message", "Mimar yanıt vermedi, işçi kendi yolunda sürüyor"))
                    return null
                }
                telemetry.record(WheelRing.INNER_STRATEGY, resp.servedBy ?: architect, resp.usage, roleOverride = "architect")
                return CoreReply(
                    text = resp.text,
                    rawMessage = resp.rawMessage,
                    promptTokens = resp.usage.input,
                    completionTokens = resp.usage.output,
                    cachedTokens = resp.usage.cached,
                    costUsd = (telemetry.estimatedUsd - spentBefore).coerceAtLeast(0.0),
                )
            }

            override suspend fun checkpoint() = ctx.checkpoint()

            override suspend fun beforeTool(heavy: Boolean) {
                if (chat == null) return
                // Someone who asks a question hardly ever wants a build.
                val expectsWork = !task.trimEnd().endsWith("?")
                if (heavy) ctx.takeSlot() else if (!expectsWork || !ctx.takeFreeSlot()) return
                if (spec.film == null) warmUpForCore()
            }

            override fun emit(
                type: String,
                payload: JSONObject,
            ) {
                for (key in CORE_PREVIEW_KEYS) if (payload.has(key)) payload.put(key, secretMasker.mask(payload.optString(key)))
                if (type == "tool_call") noteRecentToolCall(payload.optString("tool"), payload.optString("argsPreview"), null)
                if (type == "tool_result") {
                    telemetry.recordStep()
                    telemetry.toolLatency.recordToolCall(payload.optString("tool"), payload.optLong("durationMs"), payload.optBoolean("failed"), payload.optLong("chars"))
                    if (payload.optBoolean("testsGreen")) telemetry.recordGreenTest(payload.optInt("turn"))
                }
                if (branch != null) payload.put("subtaskId", branch.subtask.id)
                ctx.emit(type, payload)
            }

            override suspend fun userMessages(): List<UserMessage> {
                if (branch != null) return emptyList()
                val messages = hearUser()
                if (messages.isNotEmpty()) {
                    messages.forEach { handoffLedger.recordVerifiedFact("Kullanıcı mesajı: ${it.text.take(160)}") }
                    ctx.emit("status", JSONObject().put("message", "Kullanıcı mesajı işçiye iletildi (${messages.size})"))
                }
                return messages
            }

            override suspend fun forWorker(message: UserMessage): UserMessage = forWorker(message, worker)

            override suspend fun inWords(message: UserMessage): String = inWords(message, worker)

            override fun keepPicture(picture: Picture): Int? = ctx.keepPicture(picture)

            override fun spentUsd(): Double =
                if (isZeroMarginalCostEndpoint(worker.baseUrl, worker.model, worker.provider)) 0.0 else telemetry.estimatedUsd

            override fun endsJob(t: Throwable): Boolean = this@JobRun.endsJob(t)
        }

        /**
         * How much thought the task gets. The wheel's own rules decide, unless the small decision model is switched on
         * and sure of its answer. It never holds a job up: without an answer in time the rules stand.
         */
        private suspend fun coreGear(): WheelGear {
            val byRules =
                gearCtl.selectGear(
                    WheelGearAndThinkingController.GearSelectionInput(
                        estimatedFileCount = 0,
                        requestText = task,
                        gear2MinFiles = spec.gear2MinFiles,
                        gear2MaxFiles = spec.gear2MaxFiles,
                    ),
                )
            val decisions = Decision2Client(Decision2Config.fromEnv(envProvider))
            if (!decisions.available) return byRules
            val tier = TaskComplexityTierRouter(decisions).classify(task)
            return when {
                tier.source != TierSource.DECISION2 -> byRules
                tier.tier == TaskTier.SIMPLE_FIX -> WheelGear.GEAR_1_FAST
                else -> maxOf(byRules, WheelGear.GEAR_2_BALANCED)
            }
        }

        /** Files the phone's NPU found for this task. Only names go in; the model reads what it needs. */
        private fun npuStartHints(): String {
            val files = spec.npuSemanticHints?.optJSONArray("topFiles") ?: return ""
            val paths =
                (0 until files.length())
                    .mapNotNull { files.optJSONObject(it)?.optString("path")?.trim()?.removePrefix("./") }
                    .filter { it.isNotEmpty() && ".." !in it && File(workdir, it).isFile }
                    .distinct()
                    .take(MAX_CORE_HINT_FILES)
            if (paths.isEmpty()) return ""
            ctx.emit("npu_hints", JSONObject().put("files", paths.size).put("message", "NPU semantik ipuçları yüklendi: ${paths.size} dosya"))
            return "A search by meaning found these files for the task; they may be the right place to start: ${paths.joinToString(", ")}"
        }

        private var warmedUp = false

        private fun warmUpForCore() {
            if (warmedUp) return
            warmedUp = true
            tools.startGradlePrewarm(runCatching { AffectedTests.warmUpTasks(workdir, TaskContract.extract(task).files) }.getOrDefault(""))
        }

        /** A chat as it may be stored. The next job counts its stand-ins from one again, so an old one must not look like one of those. */
        private fun withoutSecrets(messages: List<JSONObject>): List<JSONObject> =
            secretMasker.maskAppendOnlyMessages(messages, 0).map { message ->
                val text = message.toString()
                if (InMemorySecretMasker.PLACEHOLDER_PREFIX in text) JSONObject(InMemorySecretMasker.withoutPlaceholders(text)) else message
            }

        /** Names who wrote the replies of a chat. */
        private fun idOf(worker: VpsModelBinding): String = "${worker.provider}|${worker.baseUrl}|${worker.model}"

        private fun revealSecret(standIn: String): String = secretMasker.restoreForLocalExecution(standIn, authorized = true)

        private fun isCheap(worker: VpsModelBinding): Boolean =
            CheapTierGate.isCheapTier(worker.model, isZeroMarginalCostEndpoint(worker.baseUrl, worker.model, worker.provider))

        private fun coreSwitches(worker: VpsModelBinding) = LayerSwitches(HarnessFlagOverrides(spec.harnessFlags), envProvider, isCheap(worker))

        private fun coreLimits(
            worker: VpsModelBinding,
            maxTurns: Int,
        ) = CoreLimits(
            maxTurns = maxTurns,
            maxBudgetUsd = spec.maxBudgetUsd,
            compactAtTokens = CoreLimits.compactAtTokensOf(worker),
        )

        private suspend fun newCore(host: JobCoreHost): CoreHarness {
            val worker = host.worker
            val setup =
                CoreHarness.Setup(
                    task = task,
                    readOnly = spec.readOnly,
                    talk = chat != null,
                    model = worker.model,
                    limits = coreLimits(worker, (spec.maxWorkerTurns ?: CoreLimits.DEFAULT_MAX_TURNS).coerceIn(1, 200)),
                    switches = coreSwitches(worker),
                    sections = listOf(repoRulesBlock, godotPlan?.takeIf { tools.godotVerifier != null }?.let(GodotToolchain::describe).orEmpty(), npuStartHints()),
                    lessons = if (isCheap(worker)) runCatching { LessonPrompt.select(task, ctx.lessons) }.getOrDefault("") else "",
                    reviewedLater = !spec.evalOnly && spec.enableCriticReview && freeRouter == null && resolveCriticBinding(spec, roles) != null,
                    base = change::start,
                    reveal = ::revealSecret,
                    pictures = if (VisionModels.canSee(worker.model)) pictures else emptyList(),
                    web = webTools,
                    pages = if (tools.hasBrowser) PageView(workdir, tools, outside = webTools != null) else null,
                    abilities = offer,
                    colab = colabTool,
                    wishes = spec.instructions,
                )
            return CoreHarness(workdir, tools, setup, host)
        }

        /** An evaluation has to find the same tools every time, so it gets none of these. */
        private val offer: Abilities.Offer? by lazy {
            if (spec.evalOnly || abilities == null) return@lazy null
            tools.toolbox = abilities.toolbox
            abilities.offerTo(workdir, spec.readOnly, hasNetwork = !tools.networkClosed)
        }

        private val colabTool: ColabTool? by lazy {
            if (spec.readOnly || tools.networkClosed || colab?.isConnected != true) null else ColabTool(colab, colabOwner, workdir, TreeState(workdir) { args -> tools.runCommandInFull(args).let { TreeState.Result(it.exitCode, it.output) } }::files)
        }

        /** The messages of a chat share a machine. */
        private val colabOwner: String get() = spec.conversation?.id ?: ctx.jobId

        /** The answer to an evaluation task is public, so its job has no internet. */
        private val webTools: WebTools? by lazy {
            if (tools.networkClosed) null else WebTools(OpenWebSearch(githubToken = spec.githubToken, githubApi = githubApiBase))
        }

        /**
         * Splits the job over parallel branches when it asks for that, or when it looks large enough and the layer is on.
         * Returns what the branches did, for the conversation that finishes the job; blank when there was no split.
         */
        private suspend fun coreSwarm(gear: WheelGear): String {
            if (spec.readOnly || spec.evalOnly || pictures.isNotEmpty()) return ""
            val activation =
                FastVerifyWiring.resolveSwarmActivation(
                    // In a chat the setting stands for work that can be split, not for every message.
                    spec = if (chat == null) spec else spec.copy(prompt = task, parallelSwarmEnabled = false),
                    plan = "",
                    activeJobs = activeJobCount.get(),
                    maxConcurrentJobs = VpsJobScheduler.resolveMaxConcurrentJobs(envProvider),
                )
            val large = activation.autoEnabled && coreSwitches(roles.outer).isOn("swarm", LayerCost.PAID, defaultOn = false)
            val asked = spec.effectiveParallelSwarmEnabled() && (chat == null || activation.autoEnabled)
            if (!asked && !large) return ""
            ctx.emit("swarm_decision", activation.toSsePayload(spec.parallelSwarmEnabled))
            val result =
                runParallelSwarmIfEnabled(
                    ctx = ctx,
                    spec = spec,
                    roles = roles,
                    watchdog = watchdog,
                    gearCtl = gearCtl,
                    telemetry = telemetry,
                    tools = tools,
                    jobStaticPrefix = repoRulesBlock,
                    secretMasker = secretMasker,
                    freeRouter = freeRouter,
                    autoSwarmApproved = large,
                    subWorker = { runCoreBranch(it, gear) },
                ) ?: return ""
            allTouchedFiles += result.subtaskResults.flatMap { it.changedFiles }
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "post_swarm")
            return telemetry.swarmIntegrationSummary.let { if (it.isBlank()) it else BranchTask.afterMerge(it) }
        }

        /** One swarm branch: the same loop, tools and checks as the main conversation, held to the files the branch owns. */
        private suspend fun runCoreBranch(
            branch: VpsParallelSwarmRunner.SubWorkerContext,
            gear: WheelGear,
        ): VpsParallelSwarmRunner.SubWorkerOutcome {
            val host = JobCoreHost(gear, branch)
            val worker = host.worker
            branch.tools.userWords = tools.userWords
            branch.tools.toolbox = tools.toolbox
            val setup =
                CoreHarness.Setup(
                    task = BranchTask.task(branch),
                    contract = BranchTask.contract(branch),
                    limits = coreLimits(worker, MAX_CORE_BRANCH_TURNS),
                    switches = coreSwitches(worker),
                    sections = listOf(repoRulesBlock),
                    reviewedLater = true,
                    base = change::start,
                    web = webTools,
                )
            val change = changeIn(branch.worktreeDir, branch.tools).apply { begin() }
            val toolbox =
                CoreToolbox(
                    worktreeRoot = branch.worktreeDir,
                    tools = branch.tools,
                    base = change::start,
                    writeBlock = { path ->
                        val foreign = SwarmDagPlan.ownedPathViolations(listOf(path), branch.subtask).isNotEmpty() && !branch.claimPath(path)
                        if (foreign) "$path belongs to another branch of this job. Change only: ${branch.subtask.ownedPaths.joinToString(", ")}." else null
                    },
                    commandBlock = SwarmCommandGuard::setUpReason,
                    reveal = ::revealSecret,
                    web = webTools,
                )
            val core = CoreHarness(branch.worktreeDir, branch.tools, setup, host, toolbox)
            val session = core.newSession(BranchTask.context(branch))
            host.session = session
            val outcome = core.work(session)
            change.takeIn()
            val finished = outcome.stop == CoreStop.FINISHED
            return VpsParallelSwarmRunner.SubWorkerOutcome(
                success = finished,
                summary = outcome.summary,
                error = if (finished) "" else "alt işçi bitiremeden durdu (${outcome.stop.wire})",
                notes = if (outcome.changedFiles.isEmpty()) "" else "Düzenlenen: ${outcome.changedFiles.take(30).joinToString(", ")}",
                assignedModel = worker.model,
                assignedProvider = worker.provider,
            )
        }

        /** The commit without any work of this job. A resumed job has its earlier work in commits; that belongs to the change too. */
        private fun commitBeforeJob(): String {
            fun git(vararg args: String): String = tools.runCommand(listOf("git") + args).takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
            val fork = if (spec.resumeHeadSha.isBlank() || baseCommitSha.isBlank()) "" else git("merge-base", baseCommitSha, TreeState.HEAD)
            return fork.ifEmpty { git("rev-parse", TreeState.HEAD) }.ifEmpty { TreeState.HEAD }
        }

        /** The user took the chat back and says nothing yet, so there is no work for a model. */
        private suspend fun goBackOnly() {
            val news = if (chat == null) JobConversation.CodeNews("Kod olduğu gibi kaldı: bu işçi sohbet geçmişi tutmuyor", failed = true) else chat.goBack()
            news?.let(::tellOfCode)
            val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
            completeLoopJob(CoreHarness.NAME, elapsedMs, news?.text.orEmpty(), turns = 0, toolCalls = 0, CoreStop.ANSWERED.wire, emptyList(), answer = news?.text.orEmpty())
            runCatching { tools.cleanupJobWorktree(spec.repo) }
        }

        /** Tells the user what going back did to the code. */
        private fun tellOfCode(news: JobConversation.CodeNews) =
            ctx.emit("code_back", JSONObject().put("message", news.text).put("details", JSONArray(news.details.map { tools.redactSensitiveText(it, sensitiveValues) })).put("failed", news.failed))

        /** A user who asked why there was no pull request heard from the worker that it may not open one, and the change stayed where it was. */
        private fun undeliveredWork(files: List<String>): String =
            if (files.isEmpty()) {
                ""
            } else {
                "[harness] Changes from earlier in this chat are in no pull request yet: ${files.take(MAX_CORE_HINT_FILES).joinToString(", ")}${if (files.size > MAX_CORE_HINT_FILES) " and ${files.size - MAX_CORE_HINT_FILES} more" else ""}. " +
                    "When the user wants them delivered, asks for the pull request or says to go on and nothing is left to do, call finish: the change is then checked and its pull request opened."
            }

        /** Runs the job on the core. Returns false when that could not be set up; the caller then takes the plain loop. */
        private suspend fun executeCore(): Boolean {
            val host: JobCoreHost
            var core: CoreHarness
            var session: CoreSession
            try {
                val gear = coreGear()
                val opening = chat?.open(idOf(roles.outer), CoreLimits.cacheLifetimeMsOf(roles.outer))
                opening?.news?.let(::tellOfCode)
                val before = commitBeforeJob()
                val inPullRequest = if (chat?.continuesPullRequest == true) chat.startHead else ""
                val fromBranches = coreSwarm(gear)
                change.begin(earlier = if (fromBranches.isBlank() && spec.resumeHeadSha.isBlank()) "" else before, delivered = inPullRequest)
                host = JobCoreHost(gear)
                core = newCore(host)
                val standing = if (inPullRequest.isEmpty() || spec.resumeHeadSha.isNotBlank()) "" else howThePullRequestStands()
                val undelivered = if (chat == null || spec.readOnly || inPullRequest.isNotEmpty()) "" else undeliveredWork(core.toolbox.changedPaths())
                val context = listOf(placesOfTheTask(), skillsForTheTask(), picturesInWords(host.worker), fromBranches, opening?.context.orEmpty(), standing, undelivered).filter { it.isNotBlank() }
                session =
                    if (opening == null || opening.earlier.isEmpty()) {
                        core.newSession(context.joinToString("\n\n"))
                    } else {
                        core.continueSession(opening.earlier, opening.contextTokens, (listOf(npuStartHints()) + context).filter { it.isNotBlank() }.joinToString("\n\n"))
                    }
            } catch (t: Throwable) {
                if (t is CancellationException || t is InterruptedException || t is StopException) throw t
                ctx.emit(
                    "core_unavailable",
                    JSONObject().put("error", t.javaClass.simpleName).put("message", "Çekirdek kurulamadı (${t.javaClass.simpleName}); sade döngüyle sürüyor"),
                )
                return false
            }
            ctx.emit(
                "harness_mode",
                JSONObject()
                    .put("mode", CoreHarness.NAME)
                    .put("model", roles.outer.model)
                    .put("layers", JSONArray(core.layers.map { it.id }))
                    .put("message", "Çekirdek harness aktif · ${roles.outer.model} · katmanlar: ${core.layers.joinToString(", ") { it.id }}"),
            )
            coreRuns = true
            // The delivery gates write their feedback into this list; the conversation picks it up from there.
            val mailbox = AppendOnlyTail.of(session.messages.take(2))
            var read = mailbox.size

            fun readMail() {
                while (read < mailbox.size) PictureParts.read(mailbox[read++]).let { session.addUserMessage(it.text, it.pictures) }
            }

            /** Hands the job to the next stronger model. It starts a conversation of its own and gets the state of the work, not the history. */
            suspend fun handOver(reason: String): Boolean {
                val from = roles.outer.model
                // The tiers above cost money, which a free job never spends.
                if (freeRouter != null || !escalateWorker(reason, mailbox)) return false
                val packet = coreHandoff(core, session)
                emitHandoff(from, roles.outer.model, packet)
                core = newCore(host)
                chat?.beginAnew()
                session = core.newSession(listOf(picturesInWords(host.worker), HandoffRenderer.render(packet), chat?.transcript().orEmpty()).filter { it.isNotBlank() }.joinToString("\n\n"))
                read = mailbox.size
                return true
            }

            suspend fun work(): CoreOutcome {
                while (true) {
                    host.session = session
                    mainSession = session
                    val outcome = core.work(session)
                    change.takeIn()
                    turn = session.turns
                    toolStep = session.toolCalls
                    val last = session.work.lastCheck
                    val reason =
                        when {
                            outcome.stop == CoreStop.BUDGET || outcome.stop == CoreStop.ANSWERED -> null
                            outcome.stop != CoreStop.FINISHED -> "işçi bitiremeden durdu (${outcome.stop.wire})"
                            last != null && !last.passed && last.editSeq == session.work.editSeq -> "son doğrulama kırmızı"
                            else -> null
                        }
                    if (reason == null || !handOver(reason)) return outcome
                }
            }

            if (spec.evalOnly) {
                val outcome = work()
                val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
                runHiddenEval(stopReason = outcome.stop.wire)
                completeLoopJob(CoreHarness.NAME, elapsedMs, outcome.summary, outcome.turns, outcome.toolCalls, outcome.stop.wire, outcome.changedFiles)
                return true
            }

            /** Keeps the chat for its next message. */
            fun keep() {
                runCatching { chat?.save(session.messages, session.contextTokens, idOf(host.worker), delivered()) }
                    .onFailure { ctx.emit("status", JSONObject().put("message", "Sohbet kaydedilemedi (${it.javaClass.simpleName}); sonraki mesaj yazışmanın metninden sürecek")) }
            }

            try {
                delivery@ while (deliveryPass) {
                    deliveryPass = false
                    var idlePasses = 0
                    while (!verified) {
                        val editsBefore = session.work.editSeq
                        val tierBefore = cascadeTier
                        val outcome = work()
                        // After a finding of the Critic a plain reply says that nothing is left to repair, so the finished change is delivered.
                        val repliedToCritic = criticRepairCycles > 0 && outcome.stop == CoreStop.ANSWERED && outcome.changedFiles.isNotEmpty() && heldPrUrl == null
                        val talked = !repliedToCritic && outcome.stop == CoreStop.ANSWERED || outcome.stop == CoreStop.FINISHED && outcome.changedFiles.isEmpty()
                        // An answer closes nothing, unless the files were taken back on the way to it.
                        val takenBack = (outcome.stop == CoreStop.FINISHED || talked && session.work.editSeq != editsBefore) && host.isTakenBack()
                        if (chat != null && (talked || takenBack)) {
                            // Something the user wrote while the reply was on its way belongs to the same talk.
                            val late = host.userMessages()
                            if (late.isNotEmpty()) {
                                ctx.emit("assistant", JSONObject().put("message", outcome.summary))
                                late.forEach(session::hear)
                                continue
                            }
                            val closedPr = if (takenBack) withdrawPullRequest() else null
                            if (closedPr != null || !takenBack && heldPrUrl == null) {
                                keep()
                                answerInChat(outcome, closedPr)
                                return true
                            }
                            if (!takenBack) {
                                // The user asked something while CI was running. The change stands as it was delivered, and only CI is still open.
                                ctx.emit("assistant", JSONObject().put("message", outcome.summary))
                                lastWords = outcome.summary
                                verified = true
                                if (watchCiAndRepair(mailbox, VpsJobSpec.resolveGithubToken(spec.githubToken, envProvider)) == null) break@delivery
                                readMail()
                                continue
                            }
                        }
                        val leftOut = if (outcome.changedFiles.isEmpty()) emptyList() else core.toolbox.tree.leftOut()
                        selfReview = (if (repliedToCritic) workerSummaries.lastOrNull() ?: outcome.summary else outcome.summary) + if (leftOut.isEmpty()) "" else "\n\n${Downloads.noteForUser(leftOut)}"
                        lastWords = ""
                        workerSummaries += selfReview
                        allTouchedFiles += outcome.changedFiles
                        turnChangedPaths.invalidate()
                        if (spec.readOnly) {
                            gradleSummary = "SKIPPED — readOnly=true; Gradle/project writes are disabled."
                            heldStopNote = "readOnly=true — inspection completed without commit, push, or Draft PR."
                            criticReviewSummary = "SKIPPED — readOnly=true; Critic/push flow was not run."
                            heldCiStatus = VpsGitHubCiWatcher.STATUS_SKIPPED
                            break@delivery
                        }
                        val broke = "Bot bütçesi (\$%.2f) doldu.".format(spec.maxBudgetUsd)
                        val broken = outcome.stop == CoreStop.BUDGET
                        val ranOut = broken || outcome.stop == CoreStop.TURNS
                        // Without a change there is nothing to build.
                        if (ranOut && outcome.changedFiles.isEmpty() && heldPrUrl == null) throw StopException(if (broken) broke else whyNotDelivered(outcome))
                        machineFault = null
                        finalVerify(mailbox)
                        machineFault?.let { selfReview += "\n\nSon kontrol sunucuda çalışamadı: ${it.words}. Bu, kodun hatası değil; değişikliği GitHub CI denetliyor." }
                        // Nobody said that this change is finished, and no build or test speaks for it. The chat keeps it, and the user hears how far it is.
                        if (ranOut && chat != null && heldPrUrl == null && (!verified || gradleSummary.startsWith("SKIPPED"))) {
                            verified = false
                            readMail()
                            val words = core.partingWord(session)
                            keep()
                            answerInChat(outcome.copy(summary = listOfNotNull(words, unfinishedNote(if (broken) "%.2f \$ bütçesi".format(Locale.US, spec.maxBudgetUsd) else "${outcome.turns} adımlık sınırı", broken)).joinToString("\n\n")))
                            return true
                        }
                        if (verified) break
                        if (broken) throw StopException(broke)
                        coreGaveUp = whyNotDelivered(outcome)
                        if (outcome.stop != CoreStop.FINISHED && !takenBack) break
                        // The final check may have moved the job to a stronger model by itself. That one goes on in this conversation.
                        if (cascadeTier == tierBefore && session.work.editSeq == editsBefore && ++idlePasses >= MAX_IDLE_CORE_PASSES) break
                        readMail()
                    }
                    // A message that arrived after the check reopens the work once, before delivery.
                    val late = if (verified) host.userMessages() else emptyList()
                    if (late.isNotEmpty()) {
                        late.forEach(session::hear)
                        verified = false
                        deliveryPass = true
                        continue@delivery
                    }
                    noteFinalChecks(session)
                    if (deliver(mailbox) == DeliveryStep.RETRY) {
                        readMail()
                        continue@delivery
                    }
                    break@delivery
                }
            } catch (t: Throwable) {
                // The chat goes on from files that somebody finished, not from a conflict in the middle of being solved.
                runCatching { change.leaveNothingHalfDone() }
                keep()
                throw t
            }
            keep()
            completeJob()
            return true
        }

        // ---- Films (film/FilmStudio): the same loop, with a film as what it delivers ----

        /** Makes a film or changes one. Its files stand in a repository of this machine, and the finished film is the delivery. */
        private suspend fun executeFilm(wish: FilmSpec) {
            val studio = studio?.takeIf { it.isReady } ?: throw StopException("Bu sunucuda film stüdyosu kurulu değil.")
            val talk = chat ?: throw StopException("Film isteği bir sohbete ait değil.")
            val id = spec.conversation!!.id
            tools.studio = studio
            tools.prepareFilmWorktree(spec.repo, studio.start)
            if (spec.conversation.goesBackOnly) {
                goBackOnly()
                return
            }
            val camera = cameraFor(wish, studio)
            val opening = talk.open(idOf(roles.outer), CoreLimits.cacheLifetimeMsOf(roles.outer))
            opening.news?.let(::tellOfCode)
            change.begin()
            val host = JobCoreHost(coreGear())
            val desk = FilmDesk(workdir)
            val core = filmCore(host, studio, camera)
            val files = core.toolbox.tree
            // Footage is large and belongs to the film, which goes to no place but this machine.
            files.wanted = { it.startsWith("assets/") }
            val earlier = studio.films.film(id)?.versions?.firstOrNull { it.n == wish.from }
            val isBack = earlier != null && files.restore(earlier.tree) != null
            val context =
                listOf(
                    opening.context,
                    if (isBack) "[studio] The user goes on from version ${earlier!!.n} of the film. The files are those of that version again; what came after it is gone." else "",
                    desk.lay(wish, pictures, studio.clips.of(id)),
                    picturesInWords(host.worker),
                ).filter { it.isNotBlank() }.joinToString("\n\n")
            val session = if (opening.earlier.isEmpty()) core.newSession(context) else core.continueSession(opening.earlier, opening.contextTokens, context)
            host.session = session
            mainSession = session
            coreRuns = true
            ctx.emit("harness_mode", JSONObject().put("mode", CoreHarness.NAME).put("model", roles.outer.model).put("layers", JSONArray(core.layers.map { it.id })).put("message", "Film stüdyosu · ${roles.outer.model}"))

            fun keep() {
                runCatching { talk.save(session.messages, session.contextTokens, idOf(host.worker), delivered()) }
                    .onFailure { ctx.emit("status", JSONObject().put("message", "Sohbet kaydedilemedi (${it.javaClass.simpleName}); sonraki mesaj yazışmanın metninden sürecek")) }
            }

            /** What the user wrote while the work was going on belongs to the same film. */
            suspend fun hearsMore(outcome: CoreOutcome): Boolean {
                val late = host.userMessages()
                if (late.isEmpty()) return false
                ctx.emit("assistant", JSONObject().put("message", outcome.summary))
                late.forEach(session::hear)
                return true
            }
            try {
                var repairs = 0
                while (true) {
                    val outcome = core.work(session)
                    change.takeIn()
                    turn = session.turns
                    toolStep = session.toolCalls
                    if (hearsMore(outcome)) continue
                    val tree = if (outcome.changedFiles.isEmpty()) null else files.snapshot()
                    val isNew = tree != null && tree != studio.films.film(id)?.newest?.tree
                    if (outcome.stop == CoreStop.EMPTY) throw StopException(whyNotDelivered(outcome))
                    if (outcome.stop == CoreStop.ANSWERED || outcome.stop == CoreStop.FINISHED && !isNew) {
                        keep()
                        answerInChat(outcome)
                        return
                    }
                    val isOutOfRoom = outcome.stop == CoreStop.BUDGET || outcome.stop == CoreStop.TURNS
                    val failure = if (isNew) renderFilm(desk) else "Filmde değişen bir şey yok."
                    if (failure != null && !isOutOfRoom && repairs++ < MAX_FILM_REPAIRS) {
                        session.addUserMessage("[harness] The film passed the check but could not be rendered. Find the cause, put it right and call finish again:\n$failure")
                        continue
                    }
                    if (failure != null && !isOutOfRoom) throw StopException("Film çıkarılamadı: ${failure.lines().last { it.isNotBlank() }.take(200)}")
                    val film = if (failure != null) null else studio.films.publish(id, desk.out, tree!!, spec.conversation.message, ctx.jobId, telemetry.estimatedUsd).let { it.toJson().put("version", it.newest!!.toJson()) }
                    film?.let { ctx.emit("film_ready", JSONObject().put("film", it).put("message", "Film hazır: ${it.optString("title")}")) }
                    if (hearsMore(outcome)) continue
                    val words = if (isOutOfRoom) listOfNotNull(core.partingWord(session), unfinishedFilmNote(outcome, isShown = film != null)).joinToString("\n\n") else outcome.summary
                    keep()
                    answerInChat(outcome.copy(summary = words), film = film)
                    return
                }
            } catch (t: Throwable) {
                keep()
                throw if (t is VideoModel.NoAccess) StopException(t.message!!) else t
            }
        }

        /** Null for a film that is drawn. A key that Google refuses ends the job here, before the worker has cost anything. */
        private suspend fun cameraFor(
            wish: FilmSpec,
            studio: FilmStudio,
        ): FilmCamera? {
            if (wish.footage == null) return null
            val google = spec.bindings.firstOrNull { it.role == FilmCamera.ROLE && it.apiKey.isNotBlank() } ?: throw StopException("Gerçekçi çekim için Gemini anahtarı gerekiyor. Ayarlar'dan ekle ya da görüntü olarak çizimi seç.")
            val model = VideoModel(google.baseUrl, google.apiKey, httpClient)
            try {
                runInterruptible(Dispatchers.IO) { model.checkKey() }
            } catch (e: VideoModel.NoAccess) {
                throw StopException(e.message!!)
            }
            runCatching { studio.clips.forgetOld() }
            return FilmCamera(
                folder = workdir,
                wish = wish,
                model = model,
                takes = studio.clips.takesOf(spec.conversation!!.id),
                studio = { command -> tools.runRawShell(command, MAX_FILM_JOIN_SEC).let { it.exitCode to it.output } },
                paid = { _, usd -> telemetry.recordFootage(VideoModel.MODEL, usd) },
                progress = { done, all -> ctx.emit("film_step", JSONObject().put("step", "shoot").put("done", done).put("all", all).put("message", if (done < all) "Sahneler çekiliyor · $done/$all" else "Sahneler birleştiriliyor")) },
                waiting = { watchdog.recordExternalWait("film_footage") },
            )
        }

        private fun filmCore(
            host: JobCoreHost,
            studio: FilmStudio,
            camera: FilmCamera?,
        ): CoreHarness {
            val worker = host.worker
            val setup =
                CoreHarness.Setup(
                    task = task,
                    talk = true,
                    model = worker.model,
                    limits = coreLimits(worker, (spec.maxWorkerTurns ?: MAX_FILM_TURNS).coerceIn(1, 200)),
                    switches = coreSwitches(worker),
                    base = change::start,
                    reveal = ::revealSecret,
                    pictures = if (VisionModels.canSee(worker.model)) pictures else emptyList(),
                    web = webTools,
                    pages = if (tools.hasBrowser) PageView(workdir, tools, outside = webTools != null) else null,
                    wishes = spec.instructions,
                    film = FilmPrompt.system(worker.model, studio.skillLines(), studio.namedSkills()),
                    camera = camera,
                )
            return CoreHarness(workdir, tools, setup, host)
        }

        /** Renders what stands in the worktree. Returns what went wrong, or null when the film is there. */
        private suspend fun renderFilm(desk: FilmDesk): String? {
            ctx.takeSlot()

            fun tell(percent: Int) = ctx.emit("film_step", JSONObject().put("step", "render").put("percent", percent).put("message", "Film çıkarılıyor · %$percent"))
            tell(0)
            val run =
                coroutineScope {
                    val reporter =
                        launch(Dispatchers.IO) {
                            var told = 0
                            while (isActive) {
                                delay(FILM_PROGRESS_MS)
                                watchdog.recordExternalWait("film_render")
                                desk.progress().takeIf { it in told + FILM_PROGRESS_STEP..99 }?.let {
                                    told = it
                                    tell(it)
                                }
                            }
                        }
                    try {
                        // Cancelling the job ends the thread's wait, and with it the renderer.
                        runInterruptible(Dispatchers.IO) { tools.runRawShell("film render", MAX_FILM_RENDER_SEC) }
                    } finally {
                        reporter.cancel()
                    }
                }
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "film_render")
            return if (run.exitCode == 0 && desk.made() != null) null else run.output.trim().takeLast(2_000).ifEmpty { "film render ended with ${run.exitCode}." }
        }

        private fun unfinishedFilmNote(
            outcome: CoreOutcome,
            isShown: Boolean,
        ): String {
            val limit = if (outcome.stop == CoreStop.BUDGET) "%.2f \$ bütçesi".format(Locale.US, spec.maxBudgetUsd) else "${outcome.turns} adımlık sınırı"
            return "Bu mesajın $limit burada doldu. ${if (isShown) "Film son hâliyle yukarıda" else "Film henüz çıkarılmadı, dosyaları bu sohbette duruyor"}. “Devam et” yazarsan kaldığı yerden sürer."
        }

        /** [limit] is what ran out, for example "0.50 $ bütçesi". */
        private fun unfinishedNote(
            limit: String,
            isMoney: Boolean,
        ): String =
            "Bu mesajın $limit burada doldu. Değişiklik bu sohbette duruyor, henüz PR açılmadı. “Devam et” yazarsan yeni ${if (isMoney) "bütçeyle" else "adımlarla"} kaldığı yerden sürer." +
                if (isMoney) " Sınırı Ayarlar → Talimatlar ve bütçe sayfasından değiştirebilirsin." else ""

        /** Why the core's work did not get as far as a delivery, for the user. */
        private var coreGaveUp: String? = null

        /** Set when the last check could not run because of this machine. */
        private var machineFault: MachineFault? = null

        private fun whyNotDelivered(outcome: CoreOutcome): String =
            when {
                outcome.stop == CoreStop.TURNS -> "İşçi ${outcome.turns} turda bitiremedi; değişiklik teslim edilmedi."
                outcome.stop == CoreStop.EMPTY -> "Model üst üste boş cevap verdi; iş yarım kaldı."
                outcome.changedFiles.isEmpty() -> "İşçi hiçbir dosyayı değiştirmeden bitirdi: ${outcome.summary}"
                else -> "Değişiklik son kontrolden geçmedi ve işçi bunu düzeltemedi; teslim edilmedi. İşçinin özeti: ${outcome.summary}"
            }

        /** Builds and tests that ran on exactly the delivered files. */
        private var finalChecks: List<CheckRun> = emptyList()

        /** What a chat said last, when that is not the summary of the delivered work. */
        private var lastWords = ""

        private fun noteFinalChecks(session: CoreSession) {
            finalChecks = session.work.let { it.passedNow + listOfNotNull(it.lastCheck?.takeIf { last -> !last.passed && last.editSeq == it.editSeq }) }
            // Without a build of the runner's own, the Critic goes by what the job ran itself.
            if (gradleSummary.startsWith("SKIPPED")) {
                criticVerifierContext.captureOwnChecks(listedChecks().map { CriticVerifierContext.OwnCheck(it.command, it.passed, it.failures.map(tools::redactSensitiveText)) })
            }
        }

        private fun listedChecks(): List<CheckRun> =
            finalChecks.distinctBy { it.command }.takeLast(MAX_LISTED_CHECKS).map { it.copy(command = tools.redactSensitiveText(it.command, sensitiveValues).take(200)) }

        private fun checksJson(): JSONArray =
            JSONArray(listedChecks().map { JSONObject().put("command", it.command).put("kind", it.kind.name.lowercase()).put("passed", it.passed) })

        /** Where the runner has no tests of its own for a repository, the reader learns what the worker ran. */
        private fun testsForPullRequest(): String {
            val checks = listedChecks()
            if (checks.isEmpty() || !(gradleSummary.startsWith("SKIPPED") || gradleSummary.startsWith("Cargo"))) return gradleSummary
            return checks.joinToString("\n", prefix = "$gradleSummary\nİşçinin teslim edilen dosyalarla çalıştırdıkları:\n") { "- `${it.command.replace('`', '\'')}`: ${if (it.passed) "geçti" else "geçmedi"}" }
        }

        private fun changedFilesJson(): JSONArray =
            JSONArray(tools.lastChange.take(MAX_LISTED_FILES).map { JSONObject().put("path", it.path).put("added", it.added).put("removed", it.removed) })

        /**
         * The user took back everything that the chat's pull request brings. It is closed instead of getting one more commit
         * that empties it: GitHub keeps the change and can open it again. Returns its address, or null when GitHub did not
         * close it.
         */
        private suspend fun withdrawPullRequest(): String? {
            val url = heldPrUrl ?: chat?.openPullRequest ?: return null
            val fork = change.fork() ?: return null
            if (!tools.setPullRequestOpen(spec.repo, url, open = false, spec.githubToken)) return null
            // The files are those of the base branch already. Only the commits of the closed pull request go.
            tools.runCommand(listOf("git", "reset", "-q", "--hard", fork))
            chat?.startOver()
            return url
        }

        /** Ends a chat message that needed no change to deliver: an answer, or the end of the pull request [closedPr]. */
        private fun answerInChat(
            outcome: CoreOutcome,
            closedPr: String? = null,
            film: JSONObject? = null,
        ) {
            val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
            val answer = tools.redactSensitiveText(outcome.summary, sensitiveValues)
            completeLoopJob(CoreHarness.NAME, elapsedMs, answer, outcome.turns, outcome.toolCalls, CoreStop.ANSWERED.wire, emptyList(), answer = answer, closedPr = closedPr, film = film)
            // Nothing in the worktree is needed any more: a change that was not delivered stands in the stored chat.
            runCatching { tools.cleanupJobWorktree(spec.repo) }
        }

        /** What the next model needs to know about the work so far. */
        private fun coreHandoff(
            core: CoreHarness,
            session: CoreSession,
        ): ModelHandoffPacket {
            val work = session.work
            val changed = core.toolbox.changedPaths()
            return ModelHandoffPacket.create(
                goal = "The task above. Another model worked on it before you and got stuck; its changes are still in the worktree.",
                touchedFiles = changed.map { TouchedFile(it, "changed by the earlier model") },
                verifiedFacts =
                    work.passedNow.map { "passes: ${it.command.take(200)}" }.distinct() +
                        listOf(session.lastSummary.take(600)).filter { it.isNotBlank() }.map { "the earlier model's own words, not checked: $it" },
                openFailures = work.lastCheck?.takeIf { !it.passed }?.failures.orEmpty().take(8).map { OpenFailure("check", it.take(400)) },
                nextAction = "Read the changes with git diff and judge them yourself. Keep what is right, take back what is wrong, and finish the task.",
                sensitiveValues = sensitiveValues,
            )
        }

        /** A1: true once this eval job's hidden tests were scored, so no exit path scores twice. */
        private var hiddenEvalEmitted = false

        /**
         * A1: scores an eval job from whatever the agent left in the worktree. Runs once, on the clean finish or on
         * any failure (budget, timeout, watchdog, stop, error); [stopReason] says which.
         */
        private suspend fun runHiddenEval(stopReason: String) {
            if (!spec.evalOnly || hiddenEvalEmitted) return
            hiddenEvalEmitted = true
            tools.networkClosed = false // The agent is done, and the verify command is the operator's own.
            // Replay measurement: nothing leaves the VM. The verify command decides the outcome.
            // Hidden tests arrive with the job and overwrite whatever the agent wrote at those paths.
            val hiddenWriteErrors = writeHiddenEvalFiles(tools, spec.evalFiles)
            val verifyCmd =
                spec.evalVerifyCommand.ifBlank {
                    "./gradlew testDebugUnitTest --offline -q || ./gradlew test --offline -q"
                }
            // Gradle's report directory keeps only a second's precision on some filesystems.
            val verifyStartedMs = System.currentTimeMillis() - 2_000L
            val verify =
                runCatching { tools.runShell(verifyCmd, timeoutSec = 900) }
                    .getOrElse { VpsLocalTools.CommandResult(1, it.message.orEmpty()) }
            // Which hidden test failed and why: Gradle's console output names neither.
            val failedTests =
                if (verify.exitCode == 0) {
                    emptyList()
                } else {
                    runCatching {
                        com.suarez.coder.vps.verify.JUnitFailureReader
                            .read(tools.root, verifyStartedMs)
                            .map { it.copy(message = tools.redactSensitiveText(it.message, sensitiveValues)) }
                    }.getOrDefault(emptyList())
                }
            ctx.emit(
                "eval_result",
                hiddenEvalOutcome(verify.exitCode, hiddenWriteErrors.map { tools.redactSensitiveText(it, sensitiveValues) })
                    .put("stopReason", stopReason)
                    .put("verifyExit", verify.exitCode)
                    .put("changedFiles", tools.changedPaths().size)
                    .put("failedTests", com.suarez.coder.vps.verify.JUnitFailureReader.toJson(failedTests))
                    .put("output", tools.redactSensitiveText(verify.output.takeLast(1_500), sensitiveValues)),
            )
        }

        /** Failure path: WIP checkpoint when allowed, stop/error event, then rethrows [t]. */
        private suspend fun failJob(t: Throwable): Nothing {
            val elapsedMs = (watchdogClock() - telemetry.startedAtMs).coerceAtLeast(0L)
            val failureChords = runCatching { bus.stats().failureChordCount }.getOrDefault(0)
            val telPayload =
                buildTelemetryPayload(
                    telemetry = telemetry,
                    roles = roles,
                    failureChords = failureChords,
                    elapsedMs = elapsedMs,
                    rtkShellBytesSaved = tools.rtkShellBytesSaved.get(),
                    rtkShellTokensSaved = tools.rtkShellTokensSaved.get(),
                    maskedSecretsCount = secretMasker.maskedSecretCount(),
                )
            if (t is CancellationException && t !is TimeoutCancellationException) {
                if (!telemetryFlushed) {
                    runCatching { ctx.emit("telemetry", telPayload) }
                    telemetryFlushed = true
                }
                runCatching {
                    emitJobSummary(status = "cancelled", elapsedMs = elapsedMs, lastError = t.message)
                }
                throw t
            }
            if (spec.evalOnly && com.suarez.coder.vps.verify.HiddenEvalPolicy.scoreOnFailure(t)) {
                runCatching {
                    withContext(NonCancellable) {
                        runHiddenEval(com.suarez.coder.vps.verify.HiddenEvalPolicy.stopReason(t))
                    }
                }
            }
            val wipEligible =
                allowWipCheckpointOnStop && !spec.readOnly && !spec.evalOnly && (
                    t is WatchdogStagnationException ||
                        t is StopException ||
                        t is TimeoutCancellationException ||
                        t is StreamIdleTimeoutException
                )
            val wip =
                if (wipEligible) {
                    runCatching {
                        tools.commitAndPushWipCheckpoint(
                            newBranch = spec.newBranch,
                            baseBranch = spec.baseBranch,
                            repo = spec.repo,
                            githubToken = spec.githubToken,
                            branchPrefix = spec.branchPrefix,
                            readOnly = spec.readOnly,
                            pushToRemote = spec.pushWipCheckpoint,
                        )
                    }.getOrNull()
                } else {
                    null
                }
            if (wip?.committed == true) {
                runCatching {
                    val sha = wip.commitSha.ifBlank { tools.runCommand(listOf("git", "rev-parse", "HEAD")).output.trim() }
                    if (sha.isNotBlank()) {
                        checkpointStore.save(
                            JobCheckpoint(
                                jobId = ctx.jobId,
                                repo = spec.repo,
                                branch = wip.branch.ifBlank { spec.newBranch },
                                status = "wip_checkpoint",
                                phase = "worker",
                                updatedAtMs = System.currentTimeMillis(),
                                worktreePath = workdir.absolutePath,
                                baseBranch = spec.baseBranch,
                                headSha = sha,
                                turn = turn,
                                prompt = spec.prompt,
                            ),
                        )
                    }
                }
                val filesArr = JSONArray().apply { wip.changedFiles.take(30).forEach { put(it) } }
                runCatching {
                    ctx.emit(
                        "wip_checkpoint",
                        JSONObject()
                            .put("branch", wip.branch)
                            .put("commitSha", wip.commitSha)
                            .put("committed", true)
                            .put("pushed", wip.pushed)
                            .put("files", filesArr)
                            .put(
                                "message",
                                if (wip.pushed) {
                                    "WIP Checkpoint kaydedildi: ${wip.branch} (${wip.changedFiles.size} dosya)"
                                } else {
                                    "Yerel WIP Checkpoint alındı: ${wip.branch} (${wip.changedFiles.size} dosya; uzak push opt-in kapalı)"
                                },
                            ),
                    )
                }
            }
            if (!telemetryFlushed) {
                runCatching { ctx.emit("telemetry", telPayload) }
                telemetryFlushed = true
            }
            val footer = telPayload.getString("footer")
            val rawReason =
                tools.redactSensitiveText(
                    t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName,
                    sensitiveValues,
                )
            val stopMsg =
                buildString {
                    append(rawReason)
                    if (wip?.committed == true) {
                        val filePreview = wip.changedFiles.take(10).joinToString(", ")
                        val more = if (wip.changedFiles.size > 10) " (+${wip.changedFiles.size - 10} dosya daha)" else ""
                        if (wip.pushed) {
                            append(
                                "\nWIP Checkpoint: dal '${wip.branch}' üzerine kaydedildi (${wip.changedFiles.size} dosya: $filePreview$more).",
                            )
                        } else {
                            append(
                                "\nYerel WIP Checkpoint: dal '${wip.branch}' üzerine commit alındı (uzak push kapalı; ${wip.changedFiles.size} dosya: $filePreview$more).",
                            )
                        }
                    }
                    append("\n").append(footer)
                }
            val terminalType = if (t is WatchdogStagnationException) "hard_stop" else "error"
            val errorPayload =
                JSONObject()
                    .put("message", stopMsg)
                    .put("durationMs", elapsedMs)
                    .put("elapsedMs", elapsedMs)
                    .put("turns", telemetry.innerTurns + telemetry.outerTurns)
                    .put("modelBreakdown", telemetry.modelBreakdownJson())
                    .put("toolLatency", telemetry.toolLatency.toJson())
                    .put("inputTokens", telemetry.inputTokens)
                    .put("outputTokens", telemetry.outputTokens)
                    .put("cachedTokens", telemetry.cachedTokens)
                    .put("estimatedUsd", telemetry.estimatedUsd)
                    .put("rtkBytesSaved", telemetry.rtkGradleBytesSaved.get() + tools.rtkShellBytesSaved.get())
                    .put("rtkTokensSaved", telemetry.rtkGradleTokensSaved.get() + tools.rtkShellTokensSaved.get())
                    .put("readDedupeHits", telemetry.readDedupeHits)
                    .put("readDedupeBytesSaved", telemetry.readDedupeBytesSaved)
                    .put("readDedupeTokensSaved", telemetry.readDedupeTokensSaved)
                    .put("stickyWarmHits", telemetry.stickyWarmHits)
                    .put("maskedSecretsCount", secretMasker.maskedSecretCount())
                    .put("model", roles.outer.model.ifBlank { roles.inner.model })
                    .put("footer", footer)
                    .put("telemetry", telPayload.getString("telemetry"))
                    .put("branch", spec.newBranch)
                    .put("allowAutoMerge", false)
                    .put("wipCheckpointCommitted", wip?.committed == true)
                    .put("spinBreaker", spinBreaker.toTelemetryJson())
                    .put("wipCheckpointPushed", wip?.pushed == true)
            if (wip?.committed == true) {
                val filesArr = JSONArray().apply { wip.changedFiles.take(30).forEach { put(it) } }
                errorPayload.put("wipBranch", wip.branch)
                errorPayload.put("wipCommitSha", wip.commitSha)
                errorPayload.put("wipFiles", filesArr)
            }
            runCatching {
                emitBenchmarkSummary(
                    ctx = ctx,
                    spec = spec,
                    roles = roles,
                    telemetry = telemetry,
                    elapsedMs = elapsedMs,
                    terminalType = terminalType,
                    prUrl = benchmarkPrUrl,
                    rtkShellBytesSaved = tools.rtkShellBytesSaved.get(),
                )
            }
            runCatching {
                emitJobSummary(
                    status = terminalType,
                    elapsedMs = elapsedMs,
                    lastError = rawReason,
                    timedOut = t is TimeoutCancellationException || t is StreamIdleTimeoutException,
                    wipBranch = wip?.takeIf { it.committed }?.branch,
                    wipCommitSha = wip?.takeIf { it.committed }?.commitSha,
                )
            }
            runCatching { ctx.complete(terminalType, errorPayload) }
            throw t
        }
    }

    // ---------------------------------------------------------------- rol çözümleme

    fun resolveRoles(spec: VpsJobSpec): ResolvedRoles {
        val byRole = LinkedHashMap<String, VpsModelBinding>()
        for (b in spec.bindings) if (b.model.isNotBlank()) byRole.putIfAbsent(b.role.trim().lowercase(), b)

        fun pick(vararg names: String): VpsModelBinding? = names.firstNotNullOfOrNull { byRole[it] }
        val fallback = VpsModelBinding("default", model = spec.model, baseUrl = spec.baseUrl, apiKey = spec.apiKey)
        val inner = pick("planner", "architect", "verifier") ?: fallback
        // Dış Halka hata verirse turlar İç Halkaya düşer; kilitli (locked=true) bağlamalar asla ezilmez.
        val outer = pick("implementer", "worker", "agent") ?: inner
        val architectRaw = pick("architect") ?: inner
        val architect =
            if (!architectRaw.locked && spec.lockedArchitectModel.isNotBlank()) {
                architectRaw.copy(model = spec.lockedArchitectModel)
            } else {
                architectRaw
            }
        // B3: an unbound planner uses the cheap worker binding, not the architect (often an expensive or low-TPM model).
        val planner = pick("planner") ?: pick("worker", "implementer", "agent") ?: inner
        return ResolvedRoles(inner = inner, outer = outer, architect = architect, planner = planner)
    }

    /**
     * B3: low-TPM models (grok-*) reach their 429 quota within a few calls. They are ordered last in a failover chain
     * so a worker 429 never lands on them first. The relative order of every other candidate is kept.
     */
    internal fun lowTpmLast(candidates: List<VpsModelBinding>): List<VpsModelBinding> {
        val (lowTpm, others) = candidates.partition { it.model.trim().lowercase(Locale.ROOT).contains("grok") }
        return others + lowTpm
    }

    private fun resolveCriticBinding(
        spec: VpsJobSpec,
        roles: ResolvedRoles,
    ): VpsModelBinding? {
        val critic =
            spec.bindings.firstOrNull { binding ->
                binding.role.trim().equals("critic", ignoreCase = true) &&
                    reviewerBindingAvailable(binding) && !sameModelBinding(binding, roles.outer)
            }
        if (critic != null) return critic

        // Only an explicit architect binding is an allowed fallback; never repurpose planner/worker.
        val explicitArchitect =
            spec.bindings.any {
                it.role.trim().equals("architect", ignoreCase = true) && it.model.isNotBlank()
            }
        return roles.architect.takeIf {
            explicitArchitect && reviewerBindingAvailable(it) && !sameModelBinding(it, roles.outer)
        }
    }

    /** İlk Critic modeli yanıt veremezse kullanılacak başka bir bağımsız model (mimar veya bağımsız kademe), yoksa null. */
    internal fun alternateCriticBinding(
        spec: VpsJobSpec,
        roles: ResolvedRoles,
        first: VpsModelBinding,
    ): VpsModelBinding? {
        val explicitArchitect =
            spec.bindings.any { it.role.trim().equals("architect", ignoreCase = true) && it.model.isNotBlank() }
        val architectAlt =
            roles.architect.takeIf {
                explicitArchitect && reviewerBindingAvailable(it) && !sameModelBinding(it, roles.outer) && !sameModelBinding(it, first)
            }
        if (architectAlt != null) return architectAlt
        return spec.escalationTiers().firstOrNull { tier ->
            reviewerBindingAvailable(tier) && !sameModelBinding(tier, roles.outer) && !sameModelBinding(tier, first)
        }
    }

    /**
     * Ordered stall/timeout failover candidates for Planner / Architect calls:
     * configured escalation tiers -> architect -> worker (last resort) -> spec fallback binding.
     */
    internal fun plannerFailoverCandidates(
        spec: VpsJobSpec,
        roles: ResolvedRoles,
        primary: VpsModelBinding,
    ): List<VpsModelBinding> {
        val raw =
            buildList {
                addAll(spec.escalationTiers())
                add(roles.architect)
                add(roles.outer)
                if (spec.model.isNotBlank() && spec.baseUrl.isNotBlank()) {
                    add(VpsModelBinding("default", model = spec.model, baseUrl = spec.baseUrl, apiKey = spec.apiKey))
                }
            }
        return distinctAvailableFailoverCandidates(primary, raw)
    }

    /**
     * Ordered stall/timeout failover candidates for Critic calls:
     * independent escalation tiers -> independent architect -> independent planner ->
     * remaining escalation tiers -> worker model as last resort.
     */
    internal fun criticFailoverCandidates(
        spec: VpsJobSpec,
        roles: ResolvedRoles,
        primary: VpsModelBinding,
    ): List<VpsModelBinding> {
        val explicitArchitect =
            spec.bindings.any { it.role.trim().equals("architect", ignoreCase = true) && it.model.isNotBlank() }
        val escalations = spec.escalationTiers()
        val raw =
            buildList {
                addAll(escalations.filterNot { sameModelBinding(it, roles.outer) })
                if (explicitArchitect && !sameModelBinding(roles.architect, roles.outer)) {
                    add(roles.architect)
                }
                if (!sameModelBinding(roles.inner, roles.outer)) {
                    add(roles.inner)
                }
                addAll(escalations)
                add(roles.outer)
            }
        return distinctAvailableFailoverCandidates(primary, raw)
    }

    /**
     * One ordered chain for Planner/Critic calls. HTTP 429, 5xx, and quota failures use it for in-call failover,
     * and stall/timeout failures use the same order, so every failure kind moves to the same next healthy model.
     */
    private fun providerFailoverChain(
        primary: VpsModelBinding,
        escalationCandidates: List<VpsModelBinding>,
        stallCandidates: List<VpsModelBinding>,
    ): List<VpsModelBinding> = distinctAvailableFailoverCandidates(primary, escalationCandidates + stallCandidates)

    /**
     * 429 / 5xx / stall failover chain for a Swarm sub-worker call, in the same order the main worker uses. Free Tier
     * runs draw from the pool; normal runs use the inner model, the escalation tiers, then the architect and worker.
     * Without this list a rate-limited branch model had no backup and the subtask failed.
     */
    internal fun swarmSubWorkerFailoverCandidates(
        primary: VpsModelBinding,
        roles: ResolvedRoles,
        spec: VpsJobSpec,
        freeRouter: FreeTierPoolRouter?,
    ): List<VpsModelBinding> =
        if (freeRouter != null) {
            freeTierFailoverCandidates(freeRouter, roles, primary)
        } else {
            distinctAvailableFailoverCandidates(
                primary,
                listOf(roles.inner) + spec.escalationTiers() + listOf(roles.architect, roles.outer),
            )
        }

    /**
     * Free Tier chain for Planner/Architect calls: every other pool endpoint in router order, then the architect and
     * worker bindings. Only keyed bindings distinct from [primary] are kept.
     */
    internal fun freeTierFailoverCandidates(
        router: FreeTierPoolRouter,
        roles: ResolvedRoles,
        primary: VpsModelBinding,
    ): List<VpsModelBinding> {
        val pool =
            router
                .rotationOrder()
                .map { it.toFreeBinding("planner") }
                .filter { it.apiKey.isNotBlank() }
        return distinctAvailableFailoverCandidates(primary, pool + listOf(roles.architect, roles.outer))
    }

    /** A 429 or 5xx from a free endpoint cools that endpoint in the router, so Worker rotation also avoids it. */
    private fun markFreeEndpointFailure(
        router: FreeTierPoolRouter,
        binding: VpsModelBinding,
        httpCode: Int,
        headers: Map<String, String>,
    ) {
        if (httpCode != 429 && httpCode !in 500..599) return
        val endpoint =
            router.rotationOrder().firstOrNull { ep ->
                ep.provider.equals(binding.provider, ignoreCase = true) &&
                    ep.model == binding.model &&
                    ep.baseUrl.trimEnd('/').equals(binding.baseUrl.trimEnd('/'), ignoreCase = true)
            } ?: return
        router.recordResponse(endpoint.id, httpCode, snapshot = rateLimitSnapshotFromHeaders(headers))
    }

    private fun distinctAvailableFailoverCandidates(
        primary: VpsModelBinding,
        candidates: List<VpsModelBinding>,
    ): List<VpsModelBinding> {
        val out = ArrayList<VpsModelBinding>(candidates.size)
        for (candidate in candidates) {
            if (candidate.model.isBlank() || candidate.baseUrl.isBlank()) continue
            if (sameModelBinding(candidate, primary)) continue
            if (out.any { sameModelBinding(it, candidate) }) continue
            out += candidate
        }
        return out
    }

    private fun reviewerBindingAvailable(binding: VpsModelBinding): Boolean =
        binding.model.isNotBlank() && binding.baseUrl.isNotBlank() && binding.apiKey.isNotBlank()

    private fun sameModelBinding(
        left: VpsModelBinding,
        right: VpsModelBinding,
    ): Boolean =
        left.model.trim().equals(right.model.trim(), ignoreCase = true) &&
            left.baseUrl
                .trim()
                .trimEnd('/')
                .equals(right.baseUrl.trim().trimEnd('/'), ignoreCase = true)

    private suspend fun runAdversarialReview(
        reviewer: VpsAdversarialReviewer,
        tools: VpsLocalTools,
        baseBranch: String,
        binding: VpsModelBinding,
        sensitiveValues: Collection<String>,
        watchdog: ExecutionWatchdog,
        gearCtl: WheelGearAndThinkingController,
        telemetry: JobTelemetry,
        handoff: ModelHandoffPacket? = null,
        sse: ((String, JSONObject) -> Unit)? = null,
        perCallTimeoutMs: Long = criticReviewTimeoutMs,
        verifierEvidence: String = "",
        stallFailoverCandidates: List<VpsModelBinding> = emptyList(),
        contexts: List<String> = reviewer.assembleContexts(tools, baseBranch, sensitiveValues),
    ): VpsAdversarialReviewer.Result {
        if (contexts.size > 1) {
            sse?.invoke(
                "critic_review",
                JSONObject()
                    .put("status", "SPLIT")
                    .put("parts", contexts.size)
                    .put("message", "Değişiklik tek incelemeye sığmıyor; Critic ${contexts.size} parçada inceliyor."),
            )
        }
        val summary = handoff?.renderSummary()?.takeIf { it.isNotBlank() }
        val atOnce = Semaphore(CRITIC_PARTS_AT_ONCE)

        suspend fun review(
            i: Int,
            part: String,
        ): VpsAdversarialReviewer.Result {
                val context =
                    buildString {
                        summary?.let {
                            appendLine(it)
                            appendLine()
                        }
                        append(part)
                        if (verifierEvidence.isNotBlank()) {
                            appendLine()
                            appendLine()
                            append(verifierEvidence)
                        }
                    }
                return try {
                    // Each part has the full critic budget: a split review must not time out because it has more calls.
                    withTimeout(perCallTimeoutMs.coerceAtLeast(1L)) {
                        criticCall(
                            reviewer,
                            tools,
                            binding,
                            sensitiveValues,
                            watchdog,
                            gearCtl,
                            telemetry,
                            context,
                            sse,
                            stallFailoverCandidates,
                        )
                    }
                } catch (timeout: TimeoutCancellationException) {
                    if (contexts.size == 1) throw timeout
                    reviewer.parseResponse("").copy(warning = "zaman aşımı (parça ${i + 1})")
                }
        }
        val results = coroutineScope { contexts.mapIndexed { i, part -> async { atOnce.withPermit { review(i, part) } } }.awaitAll() }
        return reviewer.mergeResults(results)
    }

    private suspend fun criticCall(
        reviewer: VpsAdversarialReviewer,
        tools: VpsLocalTools,
        binding: VpsModelBinding,
        sensitiveValues: Collection<String>,
        watchdog: ExecutionWatchdog,
        gearCtl: WheelGearAndThinkingController,
        telemetry: JobTelemetry,
        context: String,
        sse: ((String, JSONObject) -> Unit)?,
        stallFailoverCandidates: List<VpsModelBinding> = emptyList(),
    ): VpsAdversarialReviewer.Result {
        val decision =
            gearCtl.resolveTurnEffort(
                WheelGearAndThinkingController.TurnEffortContext(
                    modelId = binding.model,
                    activeRing = WheelRing.INNER_STRATEGY,
                    wheelNode = WheelNode.VERIFIER,
                    isPlanOrAuditTurn = true,
                ),
                recordTelemetry = true,
            )
        // Critic is an independent, read-only one-shot call: no worker transcript or tools are sent.
        val response =
            callLlm(
                watchdog = watchdog,
                binding = binding,
                system = effectiveStaticPrefix() + VpsAdversarialReviewer.SYSTEM_PROMPT,
                user = context,
                decision = decision,
                sse = sse,
                escalationCandidates = providerFailoverChain(binding, emptyList(), stallFailoverCandidates),
                stallFailoverCandidates = stallFailoverCandidates,
            )
        telemetry.record(WheelRing.INNER_STRATEGY, response.servedBy ?: binding, response.usage, roleOverride = "critic")
        return reviewer.parseResponse(tools.redactSensitiveText(response.text, sensitiveValues))
    }

    // ---------------------------------------------------------------- LLM çağrıları

    private suspend fun callOuterWithInnerFallback(
        watchdog: ExecutionWatchdog,
        roles: ResolvedRoles,
        gearCtl: WheelGearAndThinkingController,
        messages: List<JSONObject>,
        effort: WheelGearAndThinkingController.TurnEffortDecision,
        telemetry: JobTelemetry,
        includeTools: Boolean = false,
        readOnly: Boolean = false,
        secretMasker: InMemorySecretMasker? = null,
        immutablePrefixCount: Int = 0,
        sse: ((String, JSONObject) -> Unit)? = null,
        freeTier: FreeTierCallContext? = null,
        escalationTiers: List<VpsModelBinding> = emptyList(),
        /** Worker binding a complexity-routed step replaced. Non-null keeps budget/stall failover off the high-reasoning tiers. */
        routedFrom: VpsModelBinding? = null,
    ): Pair<LlmResponse, VpsModelBinding> =
        try {
            val outerStallCandidates =
                when {
                    freeTier != null -> emptyList()
                    routedFrom != null -> listOf(routedFrom)
                    else ->
                        distinctAvailableFailoverCandidates(
                            roles.outer,
                            lowTpmLast(listOf(roles.inner) + escalationTiers + listOf(roles.architect)),
                        )
                }
            callLlmMessages(
                watchdog = watchdog,
                binding = roles.outer,
                messages = messages,
                decision = effort,
                includeTools = includeTools,
                readOnly = readOnly,
                secretMasker = secretMasker,
                immutablePrefixCount = immutablePrefixCount,
                sse = sse,
                freeTier = freeTier,
                escalationCandidates = if (freeTier != null || routedFrom != null) emptyList() else lowTpmLast(listOf(roles.inner)),
                stallFailoverCandidates = outerStallCandidates,
            ).let { resp ->
                val served = resp.servedBy ?: roles.outer
                telemetry.record(WheelRing.OUTER_PARALLEL_WORKERS, served, resp.usage, roleOverride = "implementer")
                resp to served
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
            val innerEffort =
                gearCtl.resolveTurnEffort(
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = roles.inner.model,
                        isArchitectRecovery = true,
                        wheelNode = WheelNode.PLANNER,
                    ),
                    recordTelemetry = true,
                )
            val innerEscalations =
                if (freeTier != null) emptyList() else distinctAvailableFailoverCandidates(roles.inner, escalationTiers)
            val innerStallCandidates =
                if (freeTier != null) {
                    emptyList()
                } else {
                    distinctAvailableFailoverCandidates(roles.inner, escalationTiers + listOf(roles.architect, roles.outer))
                }
            callLlmMessages(
                watchdog = watchdog,
                binding = roles.inner,
                messages = messages,
                decision = innerEffort,
                includeTools = includeTools,
                readOnly = readOnly,
                secretMasker = secretMasker,
                immutablePrefixCount = immutablePrefixCount,
                sse = sse,
                freeTier = freeTier,
                escalationCandidates = providerFailoverChain(roles.inner, innerEscalations, innerStallCandidates),
                stallFailoverCandidates = innerStallCandidates,
            ).let { resp ->
                val served = resp.servedBy ?: roles.inner
                telemetry.record(WheelRing.INNER_STRATEGY, served, resp.usage, roleOverride = "planner")
                resp to served
            }
        }

    private suspend fun consultArchitect(
        watchdog: ExecutionWatchdog,
        roles: ResolvedRoles,
        gearCtl: WheelGearAndThinkingController,
        errorContext: String,
        spec: VpsJobSpec,
        telemetry: JobTelemetry,
        handoff: ModelHandoffPacket? = null,
        sse: ((String, JSONObject) -> Unit)? = null,
        freeRouter: FreeTierPoolRouter? = null,
        tools: VpsLocalTools,
        sourceErrorText: String = errorContext,
    ): String {
        gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
        val decision =
            gearCtl.resolveTurnEffort(
                WheelGearAndThinkingController.TurnEffortContext(
                    modelId = roles.architect.model,
                    isArchitectRecovery = true,
                    wheelNode = WheelNode.PLANNER,
                    isPlanOrAuditTurn = true,
                ),
                recordTelemetry = true,
            )
        val freeTierChain = freeRouter?.let { freeTierFailoverCandidates(it, roles, roles.architect) }.orEmpty()
        val repoContext = architectRepoContext(tools, spec.prompt, sourceErrorText)
        return try {
            val resp =
                callLlm(
                    watchdog,
                    roles.architect,
                    effectiveStaticPrefix() + ARCHITECT_PROTOCOL,
                    buildString {
                        handoff?.renderSummary()?.takeIf { it.isNotBlank() }?.let {
                            appendLine(it)
                            appendLine()
                        }
                        append(
                            "Görev: ${spec.prompt.take(
                                1_200,
                            )}\n\nKök neden / hata kirişi:\n${errorContext.take(4_000)}\n\n",
                        )
                        if (repoContext.isNotBlank()) append(repoContext).append("\n\n")
                        append("Cerrahi düzeltme planı ver.")
                    },
                    decision,
                    sse,
                    escalationCandidates = freeTierChain,
                    stallFailoverCandidates =
                        if (spec.freeTierMode) freeTierChain else plannerFailoverCandidates(spec, roles, roles.architect),
                    freeRouter = freeRouter,
                )
            telemetry.record(WheelRing.INNER_STRATEGY, resp.servedBy ?: roles.architect, resp.usage, roleOverride = "architect")
            resp.text.take(4_000)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val secrets = listOf(spec.apiKey, spec.githubToken) + spec.bindings.map { it.apiKey }
            val safeMessage = tools.redactSensitiveText(t.message.orEmpty(), secrets).take(300)
            sse?.invoke(
                "architect_error",
                JSONObject()
                    .put("exceptionClass", t.javaClass.name)
                    .put("errorMessage", safeMessage)
                    .put(
                        "message",
                        "Mimar çağrısı başarısız (${t.javaClass.simpleName}); işçi cerrahi düzeltmeyle devam ediyor.",
                    ),
            )
            "Mimar yanıtsız (${safeMessage.take(120)}); en küçük cerrahi düzeltmeyi uygula ve tekrar dene."
        }
    }

    /**
     * The worktree diff (against HEAD), source windows around the error locations, and the test files the task names,
     * for the architect. Secrets are masked. Blank when nothing can be read.
     */
    private fun architectRepoContext(
        tools: VpsLocalTools,
        prompt: String,
        errorText: String,
    ): String {
        val diff = runCatching { tools.runCommand(listOf("git", "diff", "HEAD")).output }.getOrDefault("")
        val root = runCatching { tools.root.canonicalFile }.getOrNull() ?: return ""
        val context =
            ArchitectRepoContext.build(
                diff = diff,
                errorText = errorText,
                readFile = { ref -> readWorktreeLines(root, ref) },
                testPaths = ArchitectRepoContext.testPathsFromPrompt(prompt),
            )
        return SecretScanner.mask(context)
    }

    /** Lines of a file named in an error, only when it lies inside the worktree [root]; null otherwise. */
    private fun readWorktreeLines(
        root: File,
        ref: String,
    ): List<String>? =
        runCatching {
            val file = File(ref).let { if (it.isAbsolute) it else File(root, ref) }.canonicalFile
            if (file.isFile && file.toPath().startsWith(root.toPath())) file.readLines() else null
        }.getOrNull()

    /**
     * Paralel Swarm DAG köprüsü (yalnızca `parallelSwarmEnabled == true`).
     *
     * Architect binding'i DAG JSON'u üretir; `freeTierMode` aktifken [roles] zaten yalnızca
     * aktif Free Tier endpoint'inden çözülmüştür → ücretli fallback yoktur. Alt işçi koşumu
     * bu motorda hafif tutulur: her alt görev, kendi worktree'sinde tek turluk araçsız
     * (metin) üretim + sahiplik guard'ı ile koşar; asıl doğrulama entegrasyon sonrası
     * tek-dal döngüsünde yapılır. Herhangi bir adımda temiz bölünme yoksa null döner ve
     * çağıran tek-dal akışına aynen devam eder.
     */
    private suspend fun runParallelSwarmIfEnabled(
        ctx: VpsJobContext,
        spec: VpsJobSpec,
        roles: ResolvedRoles,
        watchdog: ExecutionWatchdog,
        gearCtl: WheelGearAndThinkingController,
        telemetry: JobTelemetry,
        tools: VpsLocalTools,
        jobStaticPrefix: String,
        secretMasker: InMemorySecretMasker,
        freeRouter: FreeTierPoolRouter? = null,
        plan: String = "",
        autoSwarmApproved: Boolean = false,
        subWorker: suspend (VpsParallelSwarmRunner.SubWorkerContext) -> VpsParallelSwarmRunner.SubWorkerOutcome = { subCtx ->
            runSwarmSubWorkerLoop(
                subCtx = subCtx,
                roles = roles,
                watchdog = watchdog,
                gearCtl = gearCtl,
                telemetry = telemetry,
                jobStaticPrefix = jobStaticPrefix,
                secretMasker = secretMasker,
                freeRouter = freeRouter,
            )
        },
    ): VpsParallelSwarmRunner.SwarmRunResult? {
        if (!spec.effectiveParallelSwarmEnabled() && !autoSwarmApproved) return null
        val architect = roles.architect
        if (architect.model.isBlank() || architect.baseUrl.isBlank()) {
            ctx.emit(
                "swarm_fallback",
                JSONObject()
                    .put("fallbackToSingleBranch", true)
                    .put("reason", "Architect binding eksik; tek-dal akışına geri dönülüyor.")
                    .put("message", "swarm_fallback · Architect binding eksik"),
            )
            return null
        }
        val dagJson =
            try {
                gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
                val decision =
                    gearCtl.resolveTurnEffort(
                        WheelGearAndThinkingController.TurnEffortContext(
                            modelId = architect.model,
                            // F7: the swarm split is not a recovery turn, so it never asks for xhigh.
                            isSplitTurn = true,
                            splitPartCount = null,
                            wheelNode = WheelNode.PLANNER,
                            isPlanOrAuditTurn = true,
                        ),
                        recordTelemetry = true,
                    )
                val swarmFreeChain = freeRouter?.let { freeTierFailoverCandidates(it, roles, architect) }.orEmpty()
                val resp =
                    callLlm(
                        watchdog,
                        architect,
                        jobStaticPrefix + VpsParallelSwarmRunner.ARCHITECT_DAG_PROTOCOL,
                        secretMasker.mask(
                            buildSwarmArchitectUser(spec, plan, tools),
                        ),
                        decision,
                        sse = { type, payload -> ctx.emit(type, payload) },
                        escalationCandidates = swarmFreeChain,
                        stallFailoverCandidates =
                            if (freeRouter != null) swarmFreeChain else plannerFailoverCandidates(spec, roles, architect),
                        freeRouter = freeRouter,
                    )
                telemetry.record(WheelRing.INNER_STRATEGY, resp.servedBy ?: architect, resp.usage, roleOverride = "architect")
                resp.text
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ctx.emit(
                    "swarm_fallback",
                    JSONObject()
                        .put("fallbackToSingleBranch", true)
                        .put("reason", "Architect DAG çağrısı başarısız; tek-dal akışına geri dönülüyor.")
                        .put("message", "swarm_fallback · Architect DAG çağrısı başarısız"),
                )
                return null
            }
        serialChainReason(dagJson)?.let { reason ->
            ctx.emit(
                "swarm_fallback",
                JSONObject()
                    .put("fallbackToSingleBranch", true)
                    .put("reason", reason)
                    .put("message", "swarm_fallback · $reason"),
            )
            return null
        }
        val runner =
            VpsParallelSwarmRunner(
                workspacesRoot = workspacesRoot,
                toolsFactory = toolsFactory,
            ) { subCtx ->
                try {
                    subWorker(subCtx)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    VpsParallelSwarmRunner.SubWorkerOutcome(
                        success = false,
                        error = tools.redactSensitiveText(t.message ?: t.javaClass.simpleName).take(300),
                    )
                }
            }
        val swarmResult =
            try {
                runner.runSwarm(ctx, spec, dagJson, tools, planContext = plan)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ctx.emit(
                    "swarm_fallback",
                    JSONObject()
                        .put("fallbackToSingleBranch", true)
                        .put("reason", "Swarm başarısız; tek-dal akışına geri dönülüyor.")
                        .put("message", "swarm_fallback · Swarm başarısız"),
                )
                return null
            }
        val mergedBranches =
            (swarmResult.mergeResult?.mergedBranches.orEmpty() + swarmResult.rescuedBranches).distinct()
        val handoffWorthy =
            swarmResult.subtaskResults.any { it.summary.isNotBlank() || it.notes.isNotBlank() || it.changedFiles.isNotEmpty() }
        if (mergedBranches.isEmpty() && handoffWorthy) {
            // Hiçbir dal birleşmese de alt işçilerin öğrendikleri tek-dal işçisine aktarılır.
            telemetry.swarmIntegrationSummary = buildSwarmIntegrationSummary(swarmResult)
        }
        if (mergedBranches.isNotEmpty()) {
            val summary = buildSwarmIntegrationSummary(swarmResult)
            ctx.emit(
                "swarm_integration_summary",
                JSONObject()
                    .put("branch", spec.newBranch)
                    .put("mergedBranches", JSONArray(mergedBranches))
                    .put("rescuedBranches", JSONArray(swarmResult.rescuedBranches))
                    .put("failedSubtasks", JSONArray(swarmResult.failedSubtasks))
                    .put("summary", summary)
                    .put("message", "Swarm entegrasyon özeti hazır · ${mergedBranches.size} dal birleştirildi"),
            )
            // Entegrasyon bağlamı: ana işçi döngüsü bu özeti workerUser üzerinden görür;
            // kısmi kurtarmada da fallback işçisi yalnızca kalan işi bitirir.
            telemetry.swarmIntegrationSummary = summary
        }
        return swarmResult
    }

    /** Architect DAG isteği: görev + planlayıcının planı + gerçek repo dosya listesi. */
    internal fun buildSwarmArchitectUser(
        spec: VpsJobSpec,
        plan: String,
        tools: VpsLocalTools,
    ): String =
        buildString {
            append("Repo: ${spec.repo} · taban: ${spec.baseBranch} · hedef: ${spec.newBranch}\n")
            append("Görev:\n${spec.prompt.take(6_000)}\n")
            if (plan.isNotBlank()) {
                append("\n[PLANLAYICININ PLANI]\n${plan.trim().take(5_000)}\n")
            }
            val listing =
                runCatching { tools.listFiles(".", maxResults = VpsParallelSwarmRunner.SHARED_LIST_MAX_FILES) }
                    .getOrDefault("")
                    .take(VpsParallelSwarmRunner.SHARED_LIST_MAX_CHARS)
            if (listing.isNotBlank() && !listing.startsWith("Dosya yok") && !listing.startsWith("Dizin bulunamadı")) {
                append("\n[REPO DOSYALARI]\n$listing\n")
            }
        }

    internal fun buildSwarmIntegrationSummary(result: VpsParallelSwarmRunner.SwarmRunResult): String =
        buildString {
            appendLine("[SWARM v2 DOĞRULANMIŞ ENTEGRASYON ÖZETİ]")
            val merged =
                (result.mergeResult?.mergedBranches.orEmpty() + result.rescuedBranches).distinct()
            appendLine("Birleştirilen dallar: ${merged.joinToString(", ")}")
            if (result.rescuedBranches.isNotEmpty()) {
                appendLine("Kısmi kurtarma ile birleştirilen dallar: ${result.rescuedBranches.joinToString(", ")}")
            }
            for (r in result.subtaskResults) {
                val state =
                    when {
                        r.success -> ""
                        r.partial -> " [YARIM: bu dosyalar entegrasyon dalında, işi tamamla]"
                        else -> " [BAŞARISIZ]"
                    }
                appendLine(
                    "- ${r.subtask.id} (${r.subBranch})$state: ${r.changedFiles.joinToString(", ").ifBlank { "(değişiklik yok)" }}",
                )
                if (!r.success) appendLine("  Görev: ${r.subtask.title.take(200)} · ${r.subtask.instructions.take(600)}")
                if (!r.success && r.error.isNotBlank()) appendLine("  Neden: ${r.error.take(300)}")
                if (r.summary.isNotBlank()) appendLine("  Özet: ${r.summary.take(600)}")
                if (r.notes.isNotBlank()) appendLine("  ${r.notes.take(800)}")
            }
            if (result.failedSubtasks.isNotEmpty()) {
                appendLine("Başarısız / kalan alt görevler: ${result.failedSubtasks.joinToString(", ")}")
                appendLine(
                    "Yukarıdaki birleştirilmiş dallar zaten entegrasyon dalında; yalnızca kalan alt görevleri bitir, " +
                        "birleştirilmiş dosyaları yeniden yazma.",
                )
            } else {
                appendLine(
                    "Bu dosyalar zaten entegrasyon dalına birleştirildi ve alt işçi doğrulamasından geçti; " +
                        "yeniden yazma. Yalnızca çapraz-modül yapıştırma (glue) ve tam doğrulama (run_gradle) yap.",
                )
            }
        }

    /**
     * Gerçek sınırlı tool-calling mini-worker döngüsü (Swarm v2).
     * Deterministik statik sistem öneki + append-only mesajlar (KV-cache sıcak kalır);
     * araçlar yalnızca izole alt worktree'nin [VpsParallelSwarmRunner.SubWorkerContext.tools]'una karşı koşar.
     */
    private val swarmBudgetHarness: HarnessWiring by lazy { HarnessWiring(envProvider = envProvider) }

    /**
     * P34a: the reason a swarm sub-worker call must not be sent because it would pass the job's cap, or null when it may
     * go ahead. Null when the job is uncapped, the endpoint costs nothing, the flag is off, or the check itself fails.
     */
    internal fun swarmSubWorkerBudgetBlock(
        spec: VpsJobSpec,
        binding: VpsModelBinding,
        telemetry: JobTelemetry,
        messages: List<JSONObject>,
    ): String? =
        runCatching {
            if (spec.maxBudgetUsd <= 0.0 || isZeroMarginalCostEndpoint(binding.baseUrl, binding.model, binding.provider)) {
                null
            } else {
                swarmBudgetHarness
                    .preCallBudgetDecision(
                        spentUsd = telemetry.estimatedUsd,
                        maxBudgetUsd = spec.maxBudgetUsd,
                        model = binding.model,
                        estimateInputTokens = {
                            TokenEstimator.estimateInputTokens(
                                messageChars = TokenEstimator.messagesChars(messages),
                                toolSchemaChars = TokenEstimator.schemaChars(workerToolDefinitions(spec.readOnly)),
                                anchor = null,
                            )
                        },
                    )?.takeIf { !it.allow }
                    ?.reason
            }
        }.getOrNull()

    internal suspend fun runSwarmSubWorkerLoop(
        subCtx: VpsParallelSwarmRunner.SubWorkerContext,
        roles: ResolvedRoles,
        watchdog: ExecutionWatchdog,
        gearCtl: WheelGearAndThinkingController,
        telemetry: JobTelemetry,
        jobStaticPrefix: String,
        secretMasker: InMemorySecretMasker,
        freeRouter: FreeTierPoolRouter? = null,
        maxTurns: Int = maxSwarmSubWorkerTurns,
        harness: HarnessWiring = HarnessWiring(envProvider = envProvider),
    ): VpsParallelSwarmRunner.SubWorkerOutcome {
        val bindingInfo = resolveSwarmBranchBinding(subCtx.branchIndex, subCtx.spec, freeRouter, roles)
        var binding = bindingInfo.binding
        // Model that actually answered the last turn. A 429 failover can move it off [binding].
        var servedBinding = binding
        val systemContent = jobStaticPrefix + WORKER_PROTOCOL
        val messages =
            mutableListOf(
                JSONObject().put("role", "system").put("content", systemContent),
                JSONObject().put("role", "user").put("content", secretMasker.mask(subCtx.workerPrompt())),
            )
        val turnCap = maxTurns.coerceIn(1, MAX_SWARM_SUB_WORKER_TURNS)
        var lastText = ""
        // Dala özel model (ör. "agent" rolü) kota/hata verirse alt görev düşmesin: bir kez ana işçi modeline geçilir.
        var switchedToMainWorker = false
        val readPaths = LinkedHashSet<String>()
        val editedPaths = LinkedHashSet<String>()

        fun notes(): String =
            buildString {
                if (editedPaths.isNotEmpty()) append("Düzenlenen: ${editedPaths.take(30).joinToString(", ")}")
                if (readPaths.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("Okunan: ${readPaths.take(40).joinToString(", ")}")
                }
            }
        for (turn in 1..turnCap) {
            if (turnCap >= SWARM_WRAP_UP_MIN_CAP && turn == turnCap - SWARM_WRAP_UP_TURNS_LEFT + 1) {
                messages +=
                    JSONObject().put("role", "user").put(
                        "content",
                        "[TUR BÜTÇESİ] Son $SWARM_WRAP_UP_TURNS_LEFT turun kaldı. Yeni keşif yapma; yarım düzenlemeleri " +
                            "tamamla ve araç çağırmadan kısa bir özetle bitir (neyin yapıldığını ve kalanı yaz).",
                    )
            }
            watchdog.recordProgress(
                ExecutionWatchdog.ProgressKind.STAGE_CHANGED,
                "swarm_${subCtx.subtask.id}_t$turn",
            )
            // P34a: swarm sub-workers share the job's budget. Without this check parallel branches spent past the cap
            // (gate run Dec 19: job-70635da7f738 reached $1.27 against $0.50) before the main loop's guard ran again.
            // Same TESSERA_PRE_CALL_BUDGET_GUARD flag as the main loop; any error in the check lets the call go ahead.
            swarmSubWorkerBudgetBlock(subCtx.spec, binding, telemetry, messages)?.let { reason ->
                subCtx.emit(
                    "swarm_budget_stop",
                    JSONObject()
                        .put("subtaskId", subCtx.subtask.id)
                        .put("message", "Bütçe koruması alt görevi durdurdu · ${subCtx.subtask.id}: $reason"),
                )
                return VpsParallelSwarmRunner.SubWorkerOutcome(
                    success = false,
                    error = "Bütçe koruması alt görevi durdurdu: $reason",
                    summary = lastText.take(1_500),
                    notes = notes(),
                    assignedModel = servedBinding.model.takeIf { it.isNotBlank() },
                    assignedProvider = servedBinding.provider.takeIf { it.isNotBlank() },
                )
            }
            val decision =
                gearCtl.resolveTurnEffort(
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = binding.model,
                        wheelNode = WheelNode.WORKER,
                    ),
                    recordTelemetry = true,
                )
            fun checkSwarmBudgetOrThrow(target: VpsModelBinding) {
                if (subCtx.spec.maxBudgetUsd <= 0.0) return
                if (isZeroMarginalCostEndpoint(target.baseUrl, target.model, target.provider)) return
                val budgetDecision =
                    harness.preCallBudgetDecision(
                        spentUsd = telemetry.estimatedUsd,
                        maxBudgetUsd = subCtx.spec.maxBudgetUsd,
                        model = target.model,
                        estimateInputTokens = {
                            TokenEstimator.estimateInputTokens(
                                messageChars = TokenEstimator.messagesChars(messages),
                                toolSchemaChars = TokenEstimator.schemaChars(workerToolDefinitions(subCtx.spec.readOnly)),
                                anchor = null,
                            )
                        },
                    )
                budgetDecision?.takeIf { !it.allow }?.let { d ->
                    throw StopException("Pre-call budget guard stopped the job before the next LLM call. ${d.reason}.")
                }
            }
            val swarmOverflowContext =
                OverflowJobContext(subCtx.spec.bindings) { overflowModel ->
                    subCtx.spec.maxBudgetUsd <= 0.0 ||
                        (
                            telemetry.estimatedUsd < subCtx.spec.maxBudgetUsd &&
                                harness
                                    .preCallBudgetDecision(
                                        spentUsd = telemetry.estimatedUsd,
                                        maxBudgetUsd = subCtx.spec.maxBudgetUsd,
                                        model = overflowModel,
                                        estimateInputTokens = {
                                            TokenEstimator.estimateInputTokens(
                                                messageChars = TokenEstimator.messagesChars(messages),
                                                toolSchemaChars = TokenEstimator.schemaChars(workerToolDefinitions(subCtx.spec.readOnly)),
                                                anchor = null,
                                            )
                                        },
                                    )?.allow != false
                        )
                }
            checkSwarmBudgetOrThrow(binding)
            val resp =
                try {
                    withContext(swarmOverflowContext) {
                        callLlmMessages(
                            watchdog = watchdog,
                            binding = binding,
                            messages = messages,
                            decision = decision,
                            includeTools = true,
                            readOnly = false,
                            secretMasker = secretMasker,
                            immutablePrefixCount = 2,
                            sse = { type, payload -> subCtx.emit(type, payload) },
                            escalationCandidates = swarmSubWorkerFailoverCandidates(binding, roles, subCtx.spec, freeRouter),
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: StopException) {
                    throw se
                } catch (t: Throwable) {
                    // Free Tier: 429/5xx sonrası router'a geri bildirim + bir sonraki dalda rotasyon.
                    if (freeRouter != null && bindingInfo.endpointId != null) {
                        val status = if (t.message.orEmpty().contains("429")) 429 else 500
                        freeRouter.recordResponse(bindingInfo.endpointId, status)
                        runCatching {
                            binding = resolveSwarmBranchBinding(subCtx.branchIndex, subCtx.spec, freeRouter, roles).binding
                        }
                        throw t
                    }
                    val main = roles.outer
                    val canSwitch =
                        !switchedToMainWorker && main.model.isNotBlank() && main.baseUrl.isNotBlank() &&
                            (main.model != binding.model || main.baseUrl.trimEnd('/') != binding.baseUrl.trimEnd('/'))
                    if (!canSwitch) throw t
                    switchedToMainWorker = true
                    subCtx.emit(
                        "swarm_model_fallback",
                        JSONObject()
                            .put("subtaskId", subCtx.subtask.id)
                            .put("from", binding.model)
                            .put("to", main.model)
                            .put("message", "Swarm alt görevi ${subCtx.subtask.id}: ${binding.model} hata verdi, ${main.model} ile sürüyor"),
                    )
                    binding = main
                    checkSwarmBudgetOrThrow(binding)
                    withContext(swarmOverflowContext) {
                        callLlmMessages(
                            watchdog = watchdog,
                            binding = binding,
                            messages = messages,
                            decision = decision,
                            includeTools = true,
                            readOnly = false,
                            secretMasker = secretMasker,
                            immutablePrefixCount = 2,
                            sse = { type, payload -> subCtx.emit(type, payload) },
                            escalationCandidates = swarmSubWorkerFailoverCandidates(binding, roles, subCtx.spec, freeRouter),
                        )
                    }
                }
            servedBinding = resp.servedBy ?: binding
            telemetry.record(WheelRing.OUTER_PARALLEL_WORKERS, servedBinding, resp.usage, roleOverride = "swarm")
            val assistantMsg = JSONObject(resp.rawMessage.toString())
            if (assistantMsg.optString("role").isBlank()) assistantMsg.put("role", "assistant")
            messages += assistantMsg
            if (resp.text.isNotBlank()) lastText = resp.text
            if (resp.toolCalls.isEmpty()) {
                // Final non-tool-call response: scoped verify (best-effort, in isolated worktree).
                val verifyNote = runScopedVerify(subCtx)
                val summary =
                    buildString {
                        append(lastText.take(2_000))
                        if (verifyNote.isNotBlank()) append("\nDoğrulama: $verifyNote")
                    }
                return VpsParallelSwarmRunner.SubWorkerOutcome(
                    success = true,
                    summary = summary.ifBlank { "alt işçi tamamlandı" },
                    notes = notes(),
                    assignedModel = servedBinding.model.takeIf { it.isNotBlank() },
                    assignedProvider = servedBinding.provider.takeIf { it.isNotBlank() },
                )
            }
            // Execute tool calls strictly against subCtx.tools, read-only batches in parallel.
            val batches = partitionToolCallBatches(resp.toolCalls.map { it.name })
            for (batch in batches) {
                val batchResults: List<Pair<String, Boolean>> =
                    if (batch.size > 1) {
                        val permits = Semaphore(MAX_PARALLEL_READ_TOOLS)
                        coroutineScope {
                            batch
                                .map { index ->
                                    async(Dispatchers.IO) {
                                        permits.withPermit {
                                            val tc = resp.toolCalls[index]
                                            executeSwarmSubTool(subCtx, tc.name.trim(), tc.args, watchdog)
                                        }
                                    }
                                }.awaitAll()
                        }
                    } else {
                        val tc = resp.toolCalls[batch.first()]
                        listOf(executeSwarmSubTool(subCtx, tc.name.trim(), tc.args, watchdog))
                    }
                for ((offset, index) in batch.withIndex()) {
                    val tc = resp.toolCalls[index]
                    val (out, _) = batchResults[offset]
                    val toolPath = tc.args.optString("path").trim()
                    if (toolPath.isNotBlank() && !out.startsWith("ARAÇ HATASI")) {
                        when (tc.name.trim()) {
                            "read_file" -> readPaths += toolPath
                            in FILE_EDIT_TOOLS -> editedPaths += toolPath
                        }
                    }
                    val safeOut = ToolOutputBudget.apply(tc.name.trim(), tc.args, secretMasker.mask(out)) { type, payload -> subCtx.emit(type, payload) }
                    messages +=
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", tc.id)
                            .put("content", safeOut)
                    subCtx.emit(
                        "tool",
                        JSONObject()
                            .put("tool", tc.name)
                            .put("path", toolTarget(tc.args))
                            .put("subtaskId", subCtx.subtask.id)
                            .put("result", safeOut.take(500))
                            .put("message", formatToolMessage(turn, tc.name.trim(), toolTarget(tc.args))),
                    )
                }
            }
        }
        return VpsParallelSwarmRunner.SubWorkerOutcome(
            success = false,
            error = "alt işçi tur sınırı aşıldı ($turnCap tur); son yanıt: ${lastText.take(300)}",
            summary = lastText.take(1_500),
            notes = notes(),
            assignedModel = servedBinding.model.takeIf { it.isNotBlank() },
            assignedProvider = servedBinding.provider.takeIf { it.isNotBlank() },
        )
    }

    private fun runScopedVerify(subCtx: VpsParallelSwarmRunner.SubWorkerContext): String {
        val cmd = subCtx.subtask.verifyCommand.trim()
        if (cmd.isBlank()) return ""
        return runCatching {
            val r = subCtx.tools.runShell(cmd, timeoutSec = 300)
            "exit=${r.exitCode} · ${r.output.take(800)}"
        }.getOrElse { "doğrulama çalıştırılamadı: ${it.message?.take(200)}" }
    }

    /**
     * Tek swarm tool çağrısı: in-flight ownedPaths yazma guard'ı + watchdog ilerlemesi.
     * Guard ihlalinde araç çalıştırılmaz; işçiye kapsam içi düzeltme talimatı döner.
     */
    internal fun executeSwarmSubTool(
        subCtx: VpsParallelSwarmRunner.SubWorkerContext,
        toolName: String,
        args: JSONObject,
        watchdog: ExecutionWatchdog? = null,
    ): Pair<String, Boolean> {
        val norm = toolName.trim()
        ToolArgsRepair.unrepairableHint(args)?.let { return "ARAÇ HATASI ($norm): $it" to false }
        if (norm in BatchReadTools.NAMES) {
            // Swarm subtasks already run in parallel, so this batch runs its targets one after another.
            val plan = BatchReadTools.plan(norm, args)
            return BatchReadTools.runSequential(plan) { target ->
                executeSwarmSubTool(subCtx, target.toolName, target.args, watchdog).first
            } to false
        }
        if (norm == "run_shell") {
            val command = args.optString("command").ifBlank { args.optString("cmd") }
            SwarmCommandGuard.blockedReason(command)?.let { reason ->
                return ("ARAÇ ENGELLENDİ (run_shell): $reason. Komut çalıştırılmadı: ${command.take(200)}") to false
            }
        }
        if (norm in FILE_EDIT_TOOLS) {
            val targetPath = args.optString("path").trim()
            if (targetPath.isNotBlank()) {
                val violations = SwarmDagPlan.ownedPathViolations(listOf(targetPath), subCtx.subtask)
                if (violations.isNotEmpty() && !subCtx.claimPath(targetPath)) {
                    val owned = subCtx.subtask.ownedPaths.joinToString(", ")
                    return (
                        "ARAÇ HATASI (ownedPaths guard): '$targetPath' başka bir alt görevin sahipliğinde ya da yasak bir yol. " +
                            "Yalnızca ownedPaths içinde düzenle: [$owned]. Kapsam dışı yazım engellendi; " +
                            "işi kendi ownedPaths içindeki bir dosyaya taşı ve yeniden dene."
                    ) to false
                }
            }
        }
        return try {
            val out = executeTool(subCtx.tools, norm, args)
            // E5: run_shell counts as an edit only when its before/after workspace fingerprint changed.
            val didEdit =
                (norm in FILE_EDIT_TOOLS && toolMayHaveModifiedFiles(norm, out)) ||
                    (norm == "run_shell" && subCtx.tools.lastShellChangedWorkspace)
            if (didEdit) {
                val targetPath = args.optString("path").trim()
                if (targetPath.isNotBlank()) {
                    watchdog?.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, targetPath)
                }
            }
            out to didEdit
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            "ARAÇ HATASI ($norm): ${t.message?.take(300) ?: t.javaClass.simpleName}" to false
        }
    }

    /** Per-branch model yayılımı (Swarm v2 Req 3). Sır taşımaz; yalnızca binding referansı döner. */
    internal fun resolveSwarmBranchBinding(
        branchIndex: Int,
        spec: VpsJobSpec,
        freeRouter: FreeTierPoolRouter?,
        roles: ResolvedRoles? = null,
    ): SwarmBranchBinding {
        val idx = branchIndex.coerceAtLeast(0)
        if (freeRouter != null) {
            val order = freeRouter.rotationOrder()
            if (order.isNotEmpty()) {
                val ep = order[idx % order.size]
                return SwarmBranchBinding(
                    binding = ep.toFreeBinding("worker"),
                    endpointId = ep.id,
                    model = ep.model,
                    provider = ep.provider,
                    baseUrl = ep.baseUrl,
                )
            }
            val sel = freeRouter.select()
            if (sel != null) {
                val ep = sel.endpoint
                return SwarmBranchBinding(
                    binding = ep.toFreeBinding("worker"),
                    endpointId = ep.id,
                    model = ep.model,
                    provider = ep.provider,
                    baseUrl = ep.baseUrl,
                )
            }
            // No free endpoint available: never fall back to paid. Use roles.outer only if it is itself free.
            val outer = roles?.outer
            if (outer != null && isZeroMarginalCostEndpoint(outer.baseUrl, outer.model, outer.provider)) {
                return SwarmBranchBinding(
                    binding = outer,
                    endpointId = null,
                    model = outer.model,
                    provider = outer.provider,
                    baseUrl = outer.baseUrl,
                )
            }
            throw FreeTierPoolException("Free Tier Modu: swarm dalı $idx için uygun ücretsiz uç yok; ücretli fallback yapılmaz.")
        }
        val workerBindings =
            spec.bindings.filter {
                it.role.trim().equals("worker", ignoreCase = true) && it.model.isNotBlank() && it.baseUrl.isNotBlank()
            }
        val distinctWorkers = workerBindings.distinctBy { "${it.provider}|${it.baseUrl}|${it.model}" }
        val chosen =
            if (distinctWorkers.size > 1) {
                distinctWorkers[idx % distinctWorkers.size]
            } else {
                fun findRole(vararg names: String): VpsModelBinding? =
                    names.firstNotNullOfOrNull { name ->
                        spec.bindings.firstOrNull {
                            it.role.trim().equals(name, ignoreCase = true) && it.model.isNotBlank() && it.baseUrl.isNotBlank()
                        }
                    }
                val roleSlots =
                    listOfNotNull(
                        findRole("implementer", "worker") ?: roles?.outer ?: distinctWorkers.firstOrNull(),
                        findRole("agent", "single", "chat"),
                        findRole("planner"),
                    )
                if (roleSlots.isNotEmpty()) {
                    roleSlots[idx % roleSlots.size]
                } else {
                    VpsModelBinding("worker", model = spec.model, baseUrl = spec.baseUrl, apiKey = spec.apiKey)
                }
            }
        return SwarmBranchBinding(
            binding = chosen,
            endpointId = null,
            model = chosen.model,
            provider = chosen.provider,
            baseUrl = chosen.baseUrl,
        )
    }

    /** Swarm dalı binding özeti; apiKey asla serialize edilmez. */
    data class SwarmBranchBinding(
        val binding: VpsModelBinding,
        val endpointId: String?,
        val model: String,
        val provider: String,
        val baseUrl: String,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("endpointId", endpointId ?: JSONObject.NULL)
                .put("model", model)
                .put("provider", provider)
                .put("baseUrl", baseUrl)
    }

    private suspend fun callLlm(
        watchdog: ExecutionWatchdog,
        binding: VpsModelBinding,
        system: String,
        user: String,
        decision: WheelGearAndThinkingController.TurnEffortDecision,
        sse: ((String, JSONObject) -> Unit)? = null,
        escalationCandidates: List<VpsModelBinding> = emptyList(),
        stallFailoverCandidates: List<VpsModelBinding> = emptyList(),
        freeRouter: FreeTierPoolRouter? = null,
    ): LlmResponse =
        callLlmMessages(
            watchdog = watchdog,
            binding = binding,
            messages =
                listOf(
                    JSONObject().put("role", "system").put("content", system),
                    JSONObject().put("role", "user").put("content", user),
                ),
            decision = decision,
            includeTools = false,
            sse = sse,
            escalationCandidates = escalationCandidates,
            stallFailoverCandidates = stallFailoverCandidates,
            freeRouter = freeRouter,
        )

    /** Free Tier runtime context threaded into [callLlmMessages]; null in Normal Mode. */
    private class FreeTierCallContext(
        val router: FreeTierPoolRouter,
        var activeEndpointId: String,
        var activeProvider: String,
        val onRotate: (endpoint: FreePoolEndpoint, reason: String) -> Unit,
        val buildHandoffMessages: (fromProvider: String, toEndpoint: FreePoolEndpoint) -> List<JSONObject>,
    )

    private val effortsLoweredInJob = WeakHashMap<ExecutionWatchdog, ConcurrentHashMap<String, String>>()

    private suspend fun callLlmMessages(
        watchdog: ExecutionWatchdog,
        binding: VpsModelBinding,
        messages: List<JSONObject>,
        decision: WheelGearAndThinkingController.TurnEffortDecision,
        includeTools: Boolean = false,
        readOnly: Boolean = false,
        secretMasker: InMemorySecretMasker? = null,
        immutablePrefixCount: Int = 0,
        sse: ((String, JSONObject) -> Unit)? = null,
        freeTier: FreeTierCallContext? = null,
        escalationCandidates: List<VpsModelBinding> = emptyList(),
        stallFailoverCandidates: List<VpsModelBinding> = emptyList(),
        freeRouter: FreeTierPoolRouter? = null,
        customTools: JSONArray? = null,
        allowEmptyResponse: Boolean = false,
        /** Repairs malformed tool arguments whatever [ToolArgsRepair.ENV_FLAG] says. */
        repairToolArgs: Boolean = false,
        /** Output cap of this call; null means the cap of the binding's role. */
        maxOutputTokens: Int? = null,
        /** Takes no answer without a tool call, where the provider lets a request ask for that. */
        mustCallTool: Boolean = false,
        streamLimits: OpenAiSseReader.Limits = OpenAiSseReader.Limits(),
        /** Shows the reply while it is being written. */
        live: LiveReply? = null,
    ): LlmResponse {
        if (binding.model.isBlank() || binding.baseUrl.isBlank()) {
            throw IOException("Rol '${binding.role}' için model/baseUrl eksik")
        }
        // B13: the same estimator as the pre-call guard. It counts message text and tool_calls arguments, plus the tool schema when sent.
        val estimatedTokens =
            rateBudgetScheduler.estimateTokens(
                messages = messages,
                toolSchemaChars = if (includeTools) TokenEstimator.schemaChars(customTools ?: workerToolDefinitions(readOnly)) else 0L,
            )
        // P32a: flag OFF (default) leaves the chain untouched. Overflow candidates go first, the existing chain follows.
        val overflowJob = currentCoroutineContext()[OverflowJobContext]
        // Failover pins belong to this job only. Two jobs on the same runner never share a sticky model.
        val pinScope = currentCoroutineContext()[JobPinScope]?.jobId.orEmpty()
        val overflowCandidates =
            if (BedrockOverflowPlanner.isEnabled(envProvider(BedrockOverflowPlanner.ENV_FLAG))) {
                BedrockOverflowPlanner.plan(
                    primary = binding,
                    configured = overflowJob?.bindings ?: emptyList(),
                    env = envProvider,
                    budgetAllows = overflowJob?.budgetGate ?: { true },
                )
            } else {
                emptyList()
            }
        @Suppress("NAME_SHADOWING")
        val escalationCandidates =
            if (overflowCandidates.isEmpty()) escalationCandidates else overflowCandidates + escalationCandidates
        val budgetSelection = rateBudgetScheduler.selectCandidate(binding, escalationCandidates, estimatedTokens, scope = pinScope)
        var activeBinding = budgetSelection.binding
        // B5: after two uncached turns in a row for this job, wait for the primary's cooldown (max 60 s) instead of another uncached turn.
        if (rateBudgetScheduler.hasPromptCache(binding) &&
            !rateBudgetScheduler.hasPromptCache(activeBinding) &&
            uncachedTurnCap.isBlocked(pinScope)
        ) {
            val capWaitMs =
                uncachedTurnCap.waitMs(rateBudgetScheduler.cooldownRemainingMs(binding.provider, binding.model))
            sse?.invoke(
                "model_budget_wait",
                JSONObject()
                    .put(
                        "message",
                        "${activeBinding.model} önbelleksiz üst üste ${uncachedTurnCap.streak(pinScope)} tur; " +
                            "${binding.model} için ${(capWaitMs + 999L) / 1000L} sn bekleniyor",
                    ).put("model", binding.model)
                    .put("waitMs", capWaitMs),
            )
            if (capWaitMs > 0L) delay(capWaitMs)
            activeBinding = binding
        }
        uncachedTurnCap.record(pinScope, rateBudgetScheduler.hasPromptCache(activeBinding))
        if (budgetSelection.routed) {
            sse?.invoke(
                "model_budget_routed",
                JSONObject()
                    .put("message", budgetSelection.message.ifBlank { "Model bütçesi nedeniyle ${activeBinding.model} modeline yönlendirildi" })
                    .put("fromModel", binding.model)
                    .put("toModel", activeBinding.model)
                    .put("reason", budgetSelection.reason ?: "budget")
                    .put("estimatedTokens", estimatedTokens),
            )
        }
        if (!budgetSelection.routed) {
            // No other model can take this call: pace it into the model's own TPM/RPM window
            // instead of sending it now and drawing a 429 (Azure deployments have hard per-minute limits).
            val paceMs = rateBudgetScheduler.waitMsBeforeCall(activeBinding, estimatedTokens)
            if (paceMs > 0L) {
                sse?.invoke(
                    "model_budget_wait",
                    JSONObject()
                        .put("message", "${activeBinding.model} dakikalık token sınırına yakın; ${(paceMs + 999L) / 1000L} sn bekleniyor")
                        .put("model", activeBinding.model)
                        .put("waitMs", paceMs)
                        .put("estimatedTokens", estimatedTokens),
                )
                pacingSleeper(paceMs)
            }
        }
        var url = endpointUrl(activeBinding)
        var outgoingMessages =
            if (secretMasker != null) {
                secretMasker.maskAppendOnlyMessages(messages, immutablePrefixCount = immutablePrefixCount)
            } else {
                messages
            }

        fun buildBody(
            currentBinding: VpsModelBinding,
            currentMessages: List<JSONObject>,
        ): JSONObject {
            val msgArray = JSONArray()
            val eligibleMessages =
                LessonPrompt.forModel(
                    currentMessages,
                    currentBinding.model,
                    isZeroMarginalCostEndpoint(currentBinding.baseUrl, currentBinding.model, currentBinding.provider),
                )
            val chatCompletions = !ClaudeMessagesClient.serves(currentBinding.baseUrl, currentBinding.model) &&
                !BedrockConverseClient.isConverseBinding(currentBinding.provider, currentBinding.model, currentBinding.baseUrl)
            val sees = VisionModels.canSee(currentBinding.model)
            for (m in OpenAiMessageSanitizer.sanitize(eligibleMessages)) {
                val message = dropNullReasoningContent(JSONObject((if (sees) m else PictureParts.inWords(m)).toString()))
                // A strict server refuses a message with a field it does not know.
                if (chatCompletions) NATIVE_BLOCK_KEYS.forEach { message.remove(it) }
                msgArray.put(ReasoningField.forEndpoint(message, currentBinding.baseUrl, currentBinding.model))
            }
            return JSONObject().put("model", currentBinding.model).put("messages", msgArray)
        }

        fun freshPayload(
            binding: VpsModelBinding,
            currentMessages: List<JSONObject>,
        ): JSONObject {
            val effort = binding.effort.ifBlank { decision.wireValue }
            if (ClaudeMessagesClient.serves(binding.baseUrl, binding.model)) {
                return ClaudeMessagesClient.requestBody(
                    baseUrl = binding.baseUrl,
                    model = binding.model,
                    messages = buildBody(binding, currentMessages).getJSONArray("messages"),
                    tools = if (includeTools) (customTools ?: workerToolDefinitions(readOnly)) else null,
                    // Claude thinks before it answers, and only what it writes is paid for. A cap could cut an answer, not a cost.
                    maxTokens = LlmRequestParams.outputCapFor(binding.model, binding.role, Int.MAX_VALUE),
                    effort = effort,
                )
            }
            if (BedrockConverseClient.isConverseBinding(binding.provider, binding.model, binding.baseUrl)) {
                // Bedrock native Converse: same messages and tools, Converse body. The client places the cache points.
                val oa = buildBody(binding, currentMessages)
                val temperature =
                    if (decision.allowTemperature && !GeminiClient.isGemini4(binding.model)) {
                        LlmRequestParams.temperatureFor(binding.role, binding.model)
                    } else {
                        null
                    }
                return BedrockConverseClient.buildRequestBody(
                    model = binding.model,
                    messages = oa.getJSONArray("messages"),
                    tools = if (includeTools) (customTools ?: workerToolDefinitions(readOnly)) else null,
                    maxTokens = LlmRequestParams.outputCapFor(binding.model, binding.role, maxOutputTokens),
                    temperature = temperature,
                    mustCallTool = mustCallTool,
                )
            }
            val payload = buildBody(binding, currentMessages)
            if (binding.baseUrl.contains("openrouter.ai", ignoreCase = true) ||
                binding.provider.trim().equals("openrouter", ignoreCase = true)
            ) {
                payload.put("usage", JSONObject().put("include", true))
            }
            if (includeTools) {
                payload.put("tools", customTools ?: workerToolDefinitions(readOnly))
            }
            // B7: output cap under the model's own key, never above the preset's maximum.
            LlmRequestParams.putOutputCap(payload, binding.model, binding.role, maxOutputTokens)
            // Gemini 4: temperature ASLA gönderilmez. OpenAI-compat ucu `thinking_level` ile HTTP 400 döner;
            // `reasoning_effort` gönderilir ve `minimal` `low`a indirilir.
            // B7: temperature only when the preset supports it (and the model is not a known reasoning family).
            if (decision.allowTemperature && !GeminiClient.isGemini4(binding.model)) {
                LlmRequestParams.temperatureFor(binding.role, binding.model)?.let { payload.put("temperature", it) }
            }
            // B8a: effort mapped to the provider's valid set (xhigh -> high unless the model is known to accept it).
            val wireEffort =
                if (GeminiClient.isGemini4(binding.model)) {
                    GeminiClient.normalizeGemini4ThinkingLevel(binding.model, effort).let {
                        if (it == "minimal") "low" else it
                    }
                } else {
                    effort
                }
            payload.put("reasoning_effort", LlmRequestParams.mapEffort(binding.model, wireEffort))
            // B6: stream every OpenAI-compatible answer so progress is visible and usage arrives in the final chunk.
            // A per-(endpoint, model) rejection is cached in unsupportedParams and stripped by stripKnownUnsupported.
            payload.put("stream", true).put("stream_options", JSONObject().put("include_usage", true))
            unsupportedParams.stripKnownUnsupported(binding.baseUrl, binding.model, payload)
            return payload
        }
        // An effort at which the model only thought and wrote nothing is not tried again in this job.
        val lowerEfforts = synchronized(effortsLoweredInJob) { effortsLoweredInJob.getOrPut(watchdog) { ConcurrentHashMap() } }

        fun effortKey(
            of: VpsModelBinding,
            effort: String,
        ) = "${of.baseUrl}|${of.model}|${of.role}|$effort"

        fun buildPayload(
            binding: VpsModelBinding,
            currentMessages: List<JSONObject>,
        ): JSONObject =
            freshPayload(binding, currentMessages).also { made ->
                lowerEfforts[effortKey(binding, made.optString("reasoning_effort"))]?.let { made.put("reasoning_effort", it) }
            }

        var body = buildPayload(activeBinding, outgoingMessages)

        fun buildRequest(payload: JSONObject): Request {
            val reqBuilder =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .post(CanonicalJson.write(payload).toRequestBody(Http.JSON))
            if (ClaudeMessagesClient.serves(activeBinding.baseUrl, activeBinding.model)) {
                ClaudeMessagesClient.headers(activeBinding.baseUrl, activeBinding.model, activeBinding.apiKey).forEach { (name, value) -> reqBuilder.header(name, value) }
            } else {
                reqBuilder.header("Authorization", "Bearer ${activeBinding.apiKey}")
            }
            if (isAzureEndpoint(activeBinding.baseUrl, activeBinding.provider)) {
                reqBuilder.header("api-key", activeBinding.apiKey)
            }
            return reqBuilder.build()
        }

        // Free Tier: record every response (200 and non-200) with parsed rate-limit headers.
        fun recordFreeResponse(
            httpStatus: Int,
            headers: Map<String, String>,
            tokensUsed: Long = 0L,
        ) {
            val ctx = freeTier ?: return
            ctx.router.recordResponse(
                ctx.activeEndpointId,
                httpStatus,
                snapshot = rateLimitSnapshotFromHeaders(headers),
                tokensUsed = tokensUsed,
            )
        }

        // Free Tier: rotate to next healthy endpoint; wait out full cooldown when none is available.
        // Returns true when the caller should retry the turn on the rotated endpoint (same worktree).
        suspend fun tryFreeTierRotate(reason: String): Boolean {
            val ctx = freeTier ?: return false
            var waitedMs = 0L
            while (true) {
                val sel = ctx.router.select()
                if (sel != null && sel.endpoint.id != ctx.activeEndpointId) {
                    val fromProvider = ctx.activeProvider
                    val to = sel.endpoint
                    ctx.activeEndpointId = to.id
                    ctx.activeProvider = to.provider
                    activeBinding = to.toFreeBinding(binding.role)
                    url = endpointUrl(activeBinding)
                    if (!to.provider.equals(fromProvider, ignoreCase = true)) {
                        outgoingMessages = ctx.buildHandoffMessages(fromProvider, to)
                    }
                    // Rebuild through buildPayload so the rotated binding keeps the Gemini 4 effort mapping,
                    // temperature rules, OpenRouter usage.include and unsupported-parameter stripping.
                    body = buildPayload(activeBinding, outgoingMessages)
                    ctx.onRotate(to, sel.switchReason ?: reason)
                    return true
                }
                if (sel != null) return false // same endpoint still selected; let transient retry handle it
                val waitMs = (ctx.router.waitMsUntilNextAvailable() ?: 0L).coerceIn(1L, FREE_POOL_COOLDOWN_CAP_MS)
                if (waitedMs + waitMs > FREE_POOL_MAX_COOLDOWN_WAIT_MS) return false
                waitedMs += waitMs
                watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "free_pool_cooldown_wait")
                sse?.invoke(
                    "free_tier_cooldown_wait",
                    JSONObject().put("waitMs", waitMs).put("message", "Free Tier havuzu cooldown'da; ${waitMs}ms bekleniyor"),
                )
                delay(waitMs)
            }
        }
        // Akışsız derin çıkarım bayt üretmez. 60 sn stream idle bu çağrıları keser.
        val idleMs = if (binding.role == "architect") 300_000L else 180_000L
        // Model başına eşzamanlılık sınırı: permit, watchdog/heartbeat kapsamı DIŞINDA alınır.
        // Sırada beklemek ilerleme sayılmaz ama zaman aşımına da düşmez; watchdog yalnız
        // permit alındıktan sonraki gerçek LLM çağrısını izler.
        return LlmConcurrencyLimiter.shared.withPermit(activeBinding.baseUrl, activeBinding.model) {
            awaitWithSseHeartbeat(llmHeartbeatIntervalMs, binding.role, sse) {
                var currentRequest = buildRequest(body)
                var transientRetries = 0
                var rateLimitWaits = 0
                var rateLimitPacedMs = 0L
                // Tokens billed by attempts that returned no usable answer. Added to the answer that finally succeeds,
                // so telemetry and cost count them once.
                var emptyAttemptUsage = Usage()
                val strippedParams = HashSet<String>(2)
                // B8b: an invalid reasoning_effort value gets exactly one retry at the next lower effort.
                var effortLoweredOnce = false
                // B6: a 400 that names `stream` is retried once without streaming.
                var streamFallbackTried = false
                val failedFailoverKeys = HashSet<String>()
                val allStallCandidates =
                    buildList {
                        addAll(escalationCandidates)
                        for (c in stallFailoverCandidates) {
                            if (none { sameModelBinding(it, c) }) add(c)
                        }
                    }

                fun failoverKey(b: VpsModelBinding): String {
                    val base = b.baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
                    return "${b.provider.trim().lowercase(Locale.ROOT)}|${b.model.trim().lowercase(Locale.ROOT)}|$base"
                }

                /** P32a: when an overflow model fails and nothing else is left, go back to the primary (wait/retry path). */
                fun revertOverflowToPrimary(failed: VpsModelBinding) {
                    if (overflowCandidates.isEmpty() || !BedrockOverflowPlanner.isOverflowBinding(failed)) return
                    activeBinding = binding
                    url = endpointUrl(activeBinding)
                    outgoingMessages = stripProviderSpecificMessageKeys(outgoingMessages)
                    strippedParams.clear()
                    body = buildPayload(activeBinding, outgoingMessages)
                    currentRequest = buildRequest(body)
                    transientRetries = 0
                }

                fun tryFailoverAfterFailure(
                    candidates: List<VpsModelBinding>,
                    eventType: String,
                    reasonCode: String,
                    failureDescription: String,
                    httpCode: Int? = null,
                    retryAfterSec: Long? = null,
                    modelUnavailable: Boolean = false,
                ): Boolean {
                    val failedBinding = activeBinding
                    if (modelUnavailable) {
                        rateBudgetScheduler.recordModelUnavailable(failedBinding.provider, failedBinding.model)
                    } else if (httpCode != null) {
                        rateBudgetScheduler.recordFailure(
                            failedBinding.provider,
                            failedBinding.model,
                            httpCode,
                            retryAfterSec = retryAfterSec,
                        )
                    } else {
                        rateBudgetScheduler.recordTimeoutFailure(
                            failedBinding.provider,
                            failedBinding.model,
                        )
                    }
                    if (overflowCandidates.isNotEmpty() && BedrockOverflowPlanner.isOverflowBinding(failedBinding)) {
                        // P32a: any overflow error (4xx/5xx/network) puts that model in short cooldown.
                        rateBudgetScheduler.recordTimeoutFailure(
                            failedBinding.provider,
                            failedBinding.model,
                            BedrockOverflowPlanner.ERROR_COOLDOWN_SEC,
                        )
                    }
                    failedFailoverKeys += failoverKey(failedBinding)
                    val remaining =
                        candidates.filter { candidate ->
                            candidate.model.isNotBlank() &&
                                candidate.baseUrl.isNotBlank() &&
                                failoverKey(candidate) !in failedFailoverKeys
                        }
                    if (remaining.isEmpty()) {
                        revertOverflowToPrimary(failedBinding)
                        return false
                    }
                    val failover =
                        rateBudgetScheduler.selectCandidate(
                            failedBinding,
                            remaining,
                            estimatedTokens,
                            scope = pinScope,
                        )
                    if (!failover.routed) {
                        revertOverflowToPrimary(failedBinding)
                        return false
                    }
                    activeBinding = failover.binding
                    if (reasonCode == "instant_failover_429") {
                        // Stay on the failover model for a sticky window; flipping back drops its warm KV-cache.
                        rateBudgetScheduler.pinFailover(
                            failedBinding,
                            activeBinding,
                            minMs = watchdog.thresholds.stickyRoutePinMs,
                            scope = pinScope,
                        )
                        if (!sameModelBinding(binding, failedBinding)) {
                            rateBudgetScheduler.pinFailover(
                                binding,
                                activeBinding,
                                minMs = watchdog.thresholds.stickyRoutePinMs,
                                scope = pinScope,
                            )
                        }
                    }
                    url = endpointUrl(activeBinding)
                    if (!activeBinding.provider.equals(failedBinding.provider, ignoreCase = true) ||
                        !activeBinding.baseUrl.trimEnd('/').equals(failedBinding.baseUrl.trimEnd('/'), ignoreCase = true)
                    ) {
                        outgoingMessages = stripProviderSpecificMessageKeys(outgoingMessages)
                    }
                    strippedParams.clear()
                    body = buildPayload(activeBinding, outgoingMessages)
                    currentRequest = buildRequest(body)
                    transientRetries = 0
                    sse?.invoke(
                        eventType,
                        JSONObject()
                            .put(
                                "message",
                                "${failedBinding.model} $failureDescription; ${activeBinding.model} modeline anında geçildi (rol: ${binding.role})",
                            ).put("role", binding.role)
                            .put("fromModel", failedBinding.model)
                            .put("toModel", activeBinding.model)
                            .put("reason", reasonCode)
                            .put("cooldownMs", rateBudgetScheduler.cooldownRemainingMs(failedBinding.provider, failedBinding.model))
                            .put("estimatedTokens", estimatedTokens),
                    )
                    return true
                }

                /**
                 * P32a: any error on an overflow model (4xx/5xx/network/bad body) moves on to the next candidate, or back
                 * to the primary wait/retry path. Returns true when the request was rebuilt and the loop should continue.
                 */
                fun overflowFallthrough(
                    httpCode: Int?,
                    description: String,
                ): Boolean {
                    if (overflowCandidates.isEmpty() || !BedrockOverflowPlanner.isOverflowBinding(activeBinding)) return false
                    if (tryFailoverAfterFailure(
                            candidates = escalationCandidates,
                            eventType = "model_budget_routed",
                            reasonCode = "overflow_error_fallthrough",
                            failureDescription = description,
                            httpCode = httpCode,
                        )
                    ) {
                        return true
                    }
                    // tryFailoverAfterFailure reverted to the primary when nothing else was left.
                    return !BedrockOverflowPlanner.isOverflowBinding(activeBinding)
                }

                suspend fun tryScheduleTransientRetry(
                    httpCode: Int? = null,
                    retryAfterHeader: String? = null,
                    reason: String? = null,
                    message: String,
                ): Boolean {
                    if (transientRetries >= LLM_RETRY_BACKOFF_MS.size) return false
                    val waitMs = resolveLlmRetryDelayMs(transientRetries, httpCode, retryAfterHeader)
                    transientRetries++
                    val payload =
                        JSONObject()
                            .put("role", binding.role)
                            .put("attempt", transientRetries)
                            .put("maxRetries", LLM_RETRY_BACKOFF_MS.size)
                            .put("delayMs", waitMs)
                            .put("message", "$message ($transientRetries/${LLM_RETRY_BACKOFF_MS.size}, ${waitMs}ms)...")
                    if (httpCode != null) payload.put("code", httpCode)
                    if (!reason.isNullOrBlank()) payload.put("reason", reason)
                    sse?.invoke("llm_retry", payload)
                    retrySleeper(waitMs)
                    return true
                }

                while (true) {
                    val res =
                        try {
                            watchdog.runWithIdleBreaker(
                                "llm:${binding.role}",
                                idleTimeoutMs = idleMs,
                                maxRetries = 0,
                            ) { _, freshSocket, heartbeat ->
                                val client = Http.streamClient(idleMs, freshSocket || transientRetries > 0, httpClient)
                                live?.begin()
                                lastModelAddress = currentRequest.url
                                val format =
                                    when {
                                        ClaudeMessagesClient.serves(activeBinding.baseUrl, activeBinding.model) -> ClaudeMessagesClient.streamOf(body)
                                        BedrockConverseClient.isConverseBinding(activeBinding.provider, activeBinding.model, activeBinding.baseUrl) -> ConverseStream()
                                        body.optBoolean("stream") -> StreamFormat.ChatCompletions
                                        else -> null
                                    }
                                if (format != null) {
                                    OpenAiSseReader.read(currentRequest, client, streamLimits, { live?.update(it) }, format, heartbeat)
                                } else {
                                    Http.executeWithRetry(
                                        request = currentRequest,
                                        client = client,
                                        backoffsMs = emptyList(),
                                    )
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (idle: StreamIdleTimeoutException) {
                            if (freeTier != null) {
                                freeTier.router.markCooldown(freeTier.activeEndpointId, 30L)
                                if (tryFreeTierRotate("idle_timeout")) {
                                    currentRequest = buildRequest(body)
                                    continue
                                }
                            }
                            if (tryFailoverAfterFailure(
                                    candidates = allStallCandidates,
                                    eventType = "llm_stall_failover",
                                    reasonCode = "stall_failover_idle_timeout",
                                    failureDescription = "akış/soket zaman aşımına uğradı (${idleMs / 1000L} sn yanıt yok)",
                                )
                            ) {
                                continue
                            }
                            if (tryScheduleTransientRetry(
                                    reason = "idle_timeout",
                                    message = "LLM zaman aşımı (${binding.role}); yeniden deneniyor",
                                )
                            ) {
                                continue
                            }
                            throw idle
                        } catch (io: IOException) {
                            if (freeTier != null && isTransientLlmIoException(io)) {
                                freeTier.router.markCooldown(freeTier.activeEndpointId, 30L)
                                if (tryFreeTierRotate(io.javaClass.simpleName)) {
                                    currentRequest = buildRequest(body)
                                    continue
                                }
                            }
                            if (RoleTimeoutGuard.isStallOrTimeoutFailure(io) &&
                                tryFailoverAfterFailure(
                                    candidates = allStallCandidates,
                                    eventType = "llm_stall_failover",
                                    reasonCode = "stall_failover_socket_timeout",
                                    failureDescription = "soket zaman aşımına uğradı (${io.javaClass.simpleName})",
                                )
                            ) {
                                continue
                            }
                            if (isTransientLlmIoException(io) &&
                                tryScheduleTransientRetry(
                                    reason = io.javaClass.simpleName,
                                    message = "LLM ağ hatası (${binding.role}: ${io.javaClass.simpleName}); yeniden deneniyor",
                                )
                            ) {
                                continue
                            }
                            if (overflowFallthrough(null, "ağ hatası (${io.javaClass.simpleName})")) continue
                            throw io
                        }

                    if (BedrockConverseClient.isStreamRefused(res.code, res.body) && !streamFallbackTried) {
                        streamFallbackTried = true
                        url = BedrockConverseClient.wholeAnswerUrl(activeBinding.baseUrl, activeBinding.model)
                        currentRequest = buildRequest(body)
                        continue
                    }
                    if (res.code == 400) {
                        if (body.optBoolean("stream") && !streamFallbackTried && STREAM_PARAM_REJECTED.containsMatchIn(res.body)) {
                            streamFallbackTried = true
                            body.remove("stream")
                            body.remove("stream_options")
                            unsupportedParams.record(activeBinding.baseUrl, activeBinding.model, listOf("stream", "stream_options"))
                            currentRequest = buildRequest(body)
                            sse?.invoke(
                                "llm_retry",
                                JSONObject()
                                    .put("role", binding.role)
                                    .put("code", 400)
                                    .put("loweredParam", "stream")
                                    .put("message", "LLM HTTP 400 (${binding.role}): stream desteklenmiyor; akışsız yeniden deneniyor"),
                            )
                            continue
                        }
                        val diagnosis = LlmRequestParams.diagnose400(res.body)
                        val currentEffort = body.optString("reasoning_effort", "")
                        val loweredEffort =
                            if (!effortLoweredOnce &&
                                "reasoning_effort" in diagnosis.invalidValueParams &&
                                body.has("reasoning_effort")
                            ) {
                                LlmRequestParams.lowerEffort(currentEffort)
                            } else {
                                null
                            }
                        if (loweredEffort != null) {
                            // The VALUE was rejected, not the parameter: retry once at the next lower effort and cache nothing.
                            effortLoweredOnce = true
                            body.put("reasoning_effort", loweredEffort)
                            currentRequest = buildRequest(body)
                            sse?.invoke(
                                "llm_retry",
                                JSONObject()
                                    .put("role", binding.role)
                                    .put("code", 400)
                                    .put("loweredParam", "reasoning_effort")
                                    .put("message", "LLM HTTP 400 (${binding.role}): reasoning_effort $currentEffort geçersiz; $loweredEffort ile yeniden deneniyor..."),
                            )
                            continue
                        }
                        // Unknown parameters are cached per (endpoint, model). Rejected values are only dropped for this request.
                        val candidates = diagnosis.unknownParams + diagnosis.invalidValueParams
                        val toStrip = candidates.filter { body.has(it) && strippedParams.add(it) }
                        if (toStrip.isNotEmpty()) {
                            toStrip.forEach { body.remove(it) }
                            unsupportedParams.record(
                                activeBinding.baseUrl,
                                activeBinding.model,
                                toStrip.filter { it in diagnosis.unknownParams },
                            )
                            currentRequest = buildRequest(body)
                            sse?.invoke(
                                "llm_retry",
                                JSONObject()
                                    .put("role", binding.role)
                                    .put("code", 400)
                                    .put("strippedParams", JSONArray(toStrip))
                                    .put(
                                        "message",
                                        "LLM HTTP 400 (${binding.role}): desteklenmeyen parametreler kaldırıldı " +
                                            "(${toStrip.joinToString(", ")}); yeniden deneniyor...",
                                    ),
                            )
                            continue
                        }
                    }

                    if (res.code !in 200..299) {
                        recordFreeResponse(res.code, res.rateLimitHeaders)
                        rateBudgetScheduler.recordRateLimitHeaders(
                            activeBinding.provider,
                            activeBinding.model,
                            RateLimitObservation.fromHeaders(res.rateLimitHeaders),
                        )
                        if (freeTier == null && freeRouter != null) {
                            markFreeEndpointFailure(freeRouter, activeBinding, res.code, res.rateLimitHeaders)
                        }
                        if (res.code == 408) {
                            if (tryFailoverAfterFailure(
                                    candidates = allStallCandidates,
                                    eventType = "llm_stall_failover",
                                    reasonCode = "stall_failover_http_408",
                                    failureDescription = "HTTP 408 zaman aşımı döndürdü",
                                    httpCode = 408,
                                    retryAfterSec = res.retryAfter?.trim()?.toLongOrNull(),
                                )
                            ) {
                                continue
                            }
                        }
                        // HTTP 404 or a model_not_found body: the model is gone, so cool it down and move on at once.
                        if (RoleTimeoutGuard.isModelUnavailableResponse(res.code, res.body)) {
                            if (tryFailoverAfterFailure(
                                    candidates = escalationCandidates,
                                    eventType = "model_budget_routed",
                                    reasonCode = "instant_failover_model_unavailable",
                                    failureDescription = "HTTP ${res.code} model bulunamadı",
                                    httpCode = res.code,
                                    modelUnavailable = true,
                                )
                            ) {
                                continue
                            }
                        }
                        // B5: a 429 whose Retry-After is within LLM_RETRY_AFTER_CAP_MS is waited out once on the same model.
                        // Only a second 429 in the same call fails over, so one blip does not move the job to another model.
                        // The wait sits outside runWithIdleBreaker, so the idle watchdog never counts it as a stall.
                        // Free Tier calls skip this and rotate to another endpoint at once.
                        // A quota that is used up stays so for days: no wait helps, only another model does.
                        val isUsedUp = freeTier == null && freeRouter == null && res.code in QUOTA_HTTP_CODES + 429 && QUOTA_USED_UP.containsMatchIn(res.body)
                        if (isUsedUp) {
                            if (tryFailoverAfterFailure(
                                    candidates = allStallCandidates,
                                    eventType = "model_budget_routed",
                                    reasonCode = "quota_used_up",
                                    failureDescription = "kotası bitti",
                                    httpCode = 429,
                                    modelUnavailable = true,
                                )
                            ) {
                                continue
                            }
                            throw IOException("LLM HTTP ${res.code} (${binding.role}): ${activeBinding.model} kotası bitti. ${res.body.take(200)}")
                        }
                        if (res.code == 429 && rateLimitWaits == 0 && freeTier == null && freeRouter == null) {
                            // X5: without a Retry-After header the same model still gets one short wait, so a brief
                            // quota blip does not move the job to another model and drop its warm prompt cache.
                            val waitMs =
                                com.suarez.coder.llm.RetryPolicy.retryAfterMs(res.retryAfter, Long.MAX_VALUE)
                                    ?: NO_RETRY_AFTER_429_WAIT_MS
                            if (waitMs <= LLM_RETRY_AFTER_CAP_MS) {
                                rateLimitWaits++
                                rateBudgetScheduler.recordFailure(
                                    activeBinding.provider,
                                    activeBinding.model,
                                    429,
                                    retryAfterSec = (waitMs / 1_000L).coerceAtLeast(1L),
                                )
                                sse?.invoke(
                                    "llm_retry",
                                    JSONObject()
                                        .put("role", binding.role)
                                        .put("code", 429)
                                        .put("delayMs", waitMs)
                                        .put(
                                            "message",
                                            "LLM HTTP 429 (${binding.role}): ${(waitMs + 999L) / 1_000L} sn Retry-After bekleniyor; aynı model yeniden deneniyor...",
                                        ),
                                )
                                retrySleeper(waitMs)
                                continue
                            }
                        }
                        // Some providers report an exhausted quota as 402/403 instead of 429; the body decides.
                        val quotaExhausted = res.code in QUOTA_HTTP_CODES && RoleTimeoutGuard.isRateLimitOrQuotaText(res.body)
                        val rateLimited = res.code == 429 || quotaExhausted
                        if (rateLimited || res.code in 500..599) {
                            val reason = if (rateLimited) "instant_failover_429" else "instant_failover_5xx"
                            val description =
                                if (quotaExhausted) "HTTP ${res.code} kota sınırına takıldı" else "HTTP ${res.code} döndürdü"
                            if (tryFailoverAfterFailure(
                                    candidates = escalationCandidates,
                                    eventType = "model_budget_routed",
                                    reasonCode = reason,
                                    failureDescription = description,
                                    httpCode = if (rateLimited) 429 else res.code,
                                    // Same parser as the wait path: delta-seconds and HTTP-date both count.
                                    retryAfterSec = RetryPolicy.retryAfterMs(res.retryAfter, Long.MAX_VALUE)?.let { (it + 999L) / 1_000L },
                                )
                            ) {
                                continue
                            }
                        }
                        if (overflowFallthrough(res.code, "HTTP ${res.code} döndürdü")) continue
                        if (freeTier != null && (res.code == 429 || res.code in 500..599)) {
                            if (tryFreeTierRotate("http_${res.code}")) {
                                currentRequest = buildRequest(body)
                                continue
                            }
                        }
                        if (isTransientLlmHttpCode(res.code) &&
                            tryScheduleTransientRetry(
                                httpCode = res.code,
                                retryAfterHeader = res.retryAfter,
                                message = "LLM HTTP ${res.code} (${binding.role}); yeniden deneniyor",
                            )
                        ) {
                            continue
                        }
                        // A rate limit with nowhere cached to go is a wait, not a failure: pace the same model (its warm
                        // prompt cache stays) within RATE_LIMIT_PACING_BUDGET_MS instead of ending the job. Seen in
                        // pilot-v9: a shared Azure minute quota killed two planner calls after about three minutes.
                        val finalRateLimited =
                            res.code == 429 ||
                                (res.code in QUOTA_HTTP_CODES && RoleTimeoutGuard.isRateLimitOrQuotaText(res.body))
                        if (finalRateLimited && freeTier == null && freeRouter == null) {
                            // A limit that holds for minutes is no short jam. Another model of the job goes on, if there is one.
                            if (rateLimitPacedMs >= RATE_LIMIT_PATIENCE_MS &&
                                tryFailoverAfterFailure(
                                    candidates = allStallCandidates,
                                    eventType = "model_budget_routed",
                                    reasonCode = "instant_failover_429",
                                    failureDescription = "istek sınırı ${rateLimitPacedMs / 1_000L} sn'dir dolu",
                                    httpCode = 429,
                                )
                            ) {
                                continue
                            }
                            val paceMs = rateLimitPaceMs(res.retryAfter, rateLimitPacedMs)
                            if (paceMs != null) {
                                rateLimitPacedMs += paceMs
                                rateBudgetScheduler.recordFailure(
                                    activeBinding.provider,
                                    activeBinding.model,
                                    429,
                                    retryAfterSec = (paceMs / 1_000L).coerceAtLeast(1L),
                                )
                                watchdog.recordExternalWait("rate_limit_wait")
                                sse?.invoke(
                                    "llm_retry",
                                    JSONObject()
                                        .put("role", binding.role)
                                        .put("code", res.code)
                                        .put("delayMs", paceMs)
                                        .put("reason", "rate_limit_pacing")
                                        .put(
                                            "message",
                                            "LLM HTTP ${res.code} (${binding.role}): dakika kotası dolu; " +
                                                "${(paceMs + 999L) / 1_000L} sn bekleyip aynı modelle yeniden deneniyor " +
                                                "(toplam ${(rateLimitPacedMs + 999L) / 1_000L} sn)...",
                                        ),
                                )
                                retrySleeper(paceMs)
                                transientRetries = 0
                                continue
                            }
                        }
                        throw IOException("LLM HTTP ${res.code} (${binding.role}): ${res.body.take(200)}")
                    }

                    val wireBody =
                        if (BedrockConverseClient.isConverseBinding(activeBinding.provider, activeBinding.model, activeBinding.baseUrl)) {
                            BedrockConverseClient.toOpenAiShape(res.body)
                        } else {
                            res.body
                        }
                    val parsed = parseLlmHttpBody(wireBody, binding.role, allowEmptyResponse = allowEmptyResponse, repairToolArgs = repairToolArgs)
                    if (parsed.response != null) {
                        recordFreeResponse(
                            res.code,
                            res.rateLimitHeaders,
                            tokensUsed = parsed.response.usage.input + parsed.response.usage.output,
                        )
                        rateBudgetScheduler.recordUsage(
                            activeBinding.provider,
                            activeBinding.model,
                            parsed.response.usage.input,
                            parsed.response.usage.output,
                            parsed.response.usage.cached,
                        )
                        rateBudgetScheduler.recordCacheObservation(
                            activeBinding.provider,
                            activeBinding.model,
                            parsed.response.usage.input,
                            parsed.response.usage.cached,
                        )
                        rateBudgetScheduler.recordRateLimitHeaders(
                            activeBinding.provider,
                            activeBinding.model,
                            RateLimitObservation.fromHeaders(res.rateLimitHeaders),
                        )
                        return@awaitWithSseHeartbeat parsed.response.copy(
                            usage = parsed.response.usage + emptyAttemptUsage,
                            servedBy = activeBinding,
                        )
                    }
                    // An empty or malformed 200 can still carry a usage block. The provider bills it, so count it.
                    val billed = parsed.emptyUsage
                    if (billed != null) {
                        emptyAttemptUsage += billed
                        recordFreeResponse(res.code, res.rateLimitHeaders, tokensUsed = billed.input + billed.output)
                        rateBudgetScheduler.recordUsage(activeBinding.provider, activeBinding.model, billed.input, billed.output, billed.cached)
                    } else {
                        recordFreeResponse(res.code, res.rateLimitHeaders)
                    }
                    // An empty answer whose billed output filled the cap spent it all on reasoning. Repeating the same
                    // request burns the same budget for minutes (pilot-v10: three architect retries, ~10 minutes, no plan),
                    // so the retry goes one reasoning-effort step lower.
                    if (parsed.retryable &&
                        billed != null &&
                        body.has("reasoning_effort") &&
                        LlmRequestParams.emptyAnswerUsedOutputCap(billed.output, activeBinding.model, binding.role)
                    ) {
                        val currentEffort = body.optString("reasoning_effort", "")
                        val lowered = LlmRequestParams.lowerEffort(currentEffort)
                        if (lowered != null) {
                            lowerEfforts[effortKey(activeBinding, currentEffort)] = lowered
                            body.put("reasoning_effort", lowered)
                            currentRequest = buildRequest(body)
                            sse?.invoke(
                                "llm_retry",
                                JSONObject()
                                    .put("role", binding.role)
                                    .put("code", res.code)
                                    .put("reason", "empty_reasoning_overflow")
                                    .put("loweredParam", "reasoning_effort")
                                    .put(
                                        "message",
                                        "LLM boş yanıt (${binding.role}): çıktı sınırı düşünmeye gitti; " +
                                            "reasoning_effort $currentEffort → $lowered ile yeniden deneniyor...",
                                    ),
                            )
                            continue
                        }
                    }
                    if (parsed.retryable &&
                        tryScheduleTransientRetry(
                            httpCode = res.code,
                            reason = "empty_response",
                            message = "LLM boş/eksik yanıt (${binding.role}); yeniden deneniyor",
                        )
                    ) {
                        continue
                    }
                    if (overflowFallthrough(res.code, "geçersiz yanıt")) continue
                    throw IOException(parsed.errorMessage)
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        }
    }

    private fun parseLlmHttpBody(
        rawBody: String,
        role: String,
        allowEmptyResponse: Boolean = false,
        repairToolArgs: Boolean = false,
    ): ParsedLlmBody {
        val json =
            runCatching { JSONObject(rawBody) }.getOrNull()
                ?: return ParsedLlmBody(errorMessage = "LLM geçersiz JSON yanıtı ($role)", retryable = true)
        val choice = json.optJSONArray("choices")?.optJSONObject(0)
        val rawMsg =
            choice?.optJSONObject("message")
                ?: return ParsedLlmBody(
                    errorMessage = "LLM message eksik ($role)",
                    retryable = true,
                    emptyUsage = parseUsage(json.optJSONObject("usage")).takeIf { it.input > 0L || it.output > 0L },
                )
        // The message goes back with every later request, and strict servers refuse a field that is null.
        rawMsg.keySet().filter { it != "content" && rawMsg.isNull(it) }.forEach { rawMsg.remove(it) }
        ReasoningField.store(rawMsg)
        val content = rawMsg.opt("content")
        val rawText =
            when (content) {
                is String -> {
                    content
                }

                is JSONArray -> {
                    (0 until content.length())
                        .mapNotNull { content.optJSONObject(it)?.optString("text") }
                        .joinToString("\n")
                }

                else -> {
                    ""
                }
            }
        val structuredToolCalls = parseOpenAiToolCalls(rawMsg, repairToolArgs)
        if (rawMsg.isNull("content") && !rawMsg.has("tool_calls")) rawMsg.put("content", "")
        // A model may write its tool call as DSML text instead. Only used when no structured call came back.
        // The text is checked first, then reasoning_content. The DSML markup is stripped from the stored text.
        val fromContent = if (structuredToolCalls.isEmpty()) DsmlToolCalls.extract(rawText) else null
        val fromReasoning =
            if (structuredToolCalls.isEmpty() && fromContent?.calls.isNullOrEmpty()) {
                DsmlToolCalls.extract(rawMsg.optString("reasoning_content"))
            } else {
                null
            }
        val dsmlCalls = fromContent?.calls?.ifEmpty { fromReasoning?.calls.orEmpty() } ?: fromReasoning?.calls.orEmpty()
        val dsmlSpecs =
            dsmlCalls.mapIndexed { i, c ->
                ToolCallSpec(id = "dsml_${java.util.UUID.randomUUID().toString().take(8)}_${i + 1}", name = c.name, args = c.args)
            }
        val toolCalls = structuredToolCalls + dsmlSpecs
        val text = fromContent?.takeIf { it.calls.isNotEmpty() }?.text ?: rawText
        if (dsmlSpecs.isNotEmpty()) {
            // The stored assistant message must carry the calls, or the tool results that follow have no matching
            // tool_calls entry and the next request is rejected.
            rawMsg.put("content", text)
            rawMsg.put("tool_calls", dsmlToolCallsJson(dsmlSpecs))
        }
        if (!allowEmptyResponse && text.isBlank() && toolCalls.isEmpty()) {
            return ParsedLlmBody(
                errorMessage = "LLM boş yanıt ($role)",
                retryable = true,
                emptyUsage = parseUsage(json.optJSONObject("usage")).takeIf { it.input > 0L || it.output > 0L },
            )
        }
        val usage = parseUsage(json.optJSONObject("usage"))
        return ParsedLlmBody(
            response = LlmResponse(
                text = text,
                rawMessage = rawMsg,
                toolCalls = toolCalls,
                usage = usage,
                truncated = choice.optString("finish_reason") == "length",
            ),
        )
    }

    private data class ParsedLlmBody(
        val response: LlmResponse? = null,
        val errorMessage: String = "",
        val retryable: Boolean = false,
        /** Usage reported with an unusable 200 body (no choices or empty text). Null when the body had none. */
        val emptyUsage: Usage? = null,
    )

    // ---------------------------------------------------------------- yardımcılar

    /** OpenAI-style `tool_calls` entries for calls recovered from DSML text. */
    private fun dsmlToolCallsJson(calls: List<ToolCallSpec>): JSONArray =
        JSONArray().apply {
            calls.forEach { c ->
                put(
                    JSONObject()
                        .put("id", c.id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", c.name).put("arguments", c.args.toString())),
                )
            }
        }

    /**
     * Reads the tool calls of [message] and leaves them there in a form every server takes back: each with a name, an id and
     * a JSON object as arguments. The message is sent again with each later request, and one call without arguments made
     * Qwen4's server answer HTTP 400 to the whole conversation, which ends a job.
     */
    private fun parseOpenAiToolCalls(
        message: JSONObject,
        alwaysRepair: Boolean,
    ): List<ToolCallSpec> {
        val received = message.optJSONArray("tool_calls") ?: return emptyList()
        val out = ArrayList<ToolCallSpec>(received.length())
        val kept = JSONArray()
        for (i in 0 until received.length()) {
            val item = received.optJSONObject(i) ?: continue
            val fn = item.optJSONObject("function") ?: continue
            val name = fn.optString("name").trim()
            if (name.isBlank()) continue
            val id = item.optString("id").ifBlank { "call_${i + 1}" }
            val rawArgs = fn.opt("arguments")
            val args =
                when (rawArgs) {
                    is JSONObject -> rawArgs
                    is String -> ToolArgsRepair.parseArguments(rawArgs, if (alwaysRepair) ({ "on" }) else envProvider)
                    else -> JSONObject()
                }
            if (rawArgs !is String || !JsonSyntax.isObject(rawArgs)) {
                fn.put("arguments", if (ToolArgsRepair.unrepairableHint(args) == null) args.toString() else "{}")
            }
            kept.put(item.put("id", id))
            out += ToolCallSpec(id = id, name = name, args = args)
        }
        if (kept.isEmpty) message.remove("tool_calls") else message.put("tool_calls", kept)
        return out
    }

    /**
     * Records Watchdog progress on finished tests/Gradle, verification `run_shell` commands
     * (`./gradlew`, `ktlint`, `actionlint`, `pytest`, `npm test`), and non-duplicate exploration reads.
     */
    private fun recordToolWatchdogProgress(
        watchdog: ExecutionWatchdog,
        normName: String,
        args: JSONObject,
        displayArg: String,
        safeOut: String,
    ) {
        when (normName) {
            "run_gradle" -> {
                val exit = parseExitCode(safeOut) ?: return
                val taskName = args.optString("task").ifBlank { gradleTask }
                watchdog.recordGradleCompletion(taskName, exit, safeOut)
            }

            "run_shell" -> {
                val exit = parseExitCode(safeOut) ?: return
                watchdog.recordVerificationShellResult(displayArg, exit, safeOut)
            }

            "read_file", "rg_search", BatchReadTools.READ_FILES, BatchReadTools.GREP -> {
                if (safeOut.startsWith(ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX) ||
                    safeOut.startsWith("ARAÇ HATASI") ||
                    safeOut.startsWith("ARAÇ ENGELLENDİ") ||
                    safeOut.startsWith("[UNCHANGED since step")
                ) {
                    return
                }
                watchdog.recordExplorationProgress(normName, normalizeToolArgs(normName, args), displayArg)
            }

            else -> {
                if (normName in FILE_EDIT_TOOLS && toolMayHaveModifiedFiles(normName, safeOut)) {
                    val target = args.optString("path").trim()
                    if (target.isNotBlank()) {
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, target)
                    }
                }
            }
        }
    }

    private fun parseUsage(u: JSONObject?): Usage = parseUsageJson(u)

    /**
     * Workspace fingerprint for the `run_gradle` loop-breaker. It covers the status list, the full `git diff HEAD`
     * (so an edit to an already-modified file changes it), and size and mtime of untracked files. Read-only shell
     * commands leave it unchanged. Returns "" when git is unavailable, and the guard then relies on write tools alone.
     */
    private fun workspaceFingerprint(tools: VpsLocalTools): String =
        runCatching {
            val statusResult = tools.runCommand(listOf("git", "status", "--porcelain", "-uall"))
            val diffResult = tools.runCommand(listOf("git", "diff", "HEAD"))
            val headResult = tools.runCommand(listOf("git", "rev-parse", "HEAD"))
            if (statusResult.exitCode != 0 || diffResult.exitCode != 0 || headResult.exitCode != 0 || headResult.output.isBlank()) return@runCatching ""
            val status = statusResult.output
            val diff = diffResult.output
            val head = headResult.output
            val untracked =
                status
                    .lineSequence()
                    .filter { it.startsWith("??") }
                    .take(GRADLE_FINGERPRINT_MAX_UNTRACKED)
                    .joinToString("\n") { line ->
                        val file = File(tools.root, line.substring(3).trim().removeSurrounding("\""))
                        "$line|${file.length()}|${file.lastModified()}"
                    }
            SpinBreakerDetector.sha256Hex16(head + "\u0000" + status + "\u0000" + diff + "\u0000" + untracked)
        }.getOrDefault("")

    /** Dışsal tree hash'i: `git status --porcelain` + diff çıktısının SHA-256'sı (model öz-bildirimi değil). */
    private fun workspaceTreeHash(
        tools: VpsLocalTools,
        dir: File,
    ): String =
        runCatching {
            val status = tools.runCommand(listOf("git", "status", "--porcelain")).output
            val diff = runCatching { tools.runCommand(listOf("git", "diff", "--stat")).output }.getOrDefault("")
            SpinBreakerDetector.sha256Hex16(status + "|" + diff + "|" + dir.absolutePath)
        }.getOrDefault("")

    private fun evaluateSpinBreaker(
        detector: SpinBreakerDetector,
        tools: VpsLocalTools,
        workdir: File,
        gradleOutput: String,
        exitCode: Int,
    ): SpinAction {
        val treeHash = workspaceTreeHash(tools, workdir)
        if (exitCode == 0) {
            return detector.recordTurnProgress(null, emptyList(), 0, treeHash)
        }
        return detector.recordTurnProgress(
            rawError = gradleOutput,
            failingTests = parseFailingTests(gradleOutput),
            errorCount = parseErrorCount(gradleOutput),
            workspaceTreeHash = treeHash,
        )
    }

    /** Times [executeToolGuardedInner] into [JobTelemetry.toolLatency]; behavior is otherwise unchanged. */
    private suspend fun executeToolGuarded(
        tools: VpsLocalTools,
        mmu: NpuVirtualMemoryMmu,
        readSearchCounts: MutableMap<Pair<String, String>, ReadSearchEntry>,
        gradleGuard: GradleLoopGuard,
        toolName: String,
        args: JSONObject,
        readOnly: Boolean = false,
        readDeduplicator: SessionReadDeduplicator? = null,
        currentToolStep: Int = 1,
        telemetry: JobTelemetry? = null,
        readSearchLock: Any = readSearchCounts,
        emitEvent: ((String, JSONObject) -> Unit)? = null,
        speculativeEditGuard: SpeculativeEditGuardSession? = null,
        explorationBudgetGuard: ExplorationBudgetGuard? = null,
        jobId: String = "",
        harness: HarnessWiring? = null,
        toolCallLoopGuard: ToolCallLoopGuard,
        changedPaths: () -> List<String> = tools::changedPaths,
        thresholds: HarnessThresholds = HarnessThresholds.DEFAULT,
    ): Pair<String, Boolean> {
        val startNs = System.nanoTime()
        var isError = true
        var outputChars = 0L
        try {
            val result =
                executeToolGuardedInner(
                    tools = tools,
                    mmu = mmu,
                    readSearchCounts = readSearchCounts,
                    gradleGuard = gradleGuard,
                    toolName = toolName,
                    args = args,
                    readOnly = readOnly,
                    readDeduplicator = readDeduplicator,
                    currentToolStep = currentToolStep,
                    telemetry = telemetry,
                    readSearchLock = readSearchLock,
                    emitEvent = emitEvent,
                    speculativeEditGuard = speculativeEditGuard,
                    explorationBudgetGuard = explorationBudgetGuard,
                    jobId = jobId,
                    harness = harness,
                    toolCallLoopGuard = toolCallLoopGuard,
                    changedPaths = changedPaths,
                    thresholds = thresholds,
                )
            isError = ToolLatencySummary.isErrorResult(toolName.trim(), result.first)
            outputChars = result.first.length.toLong()
            return result
        } finally {
            telemetry?.toolLatency?.recordToolCall(
                tool = toolName,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                isError = isError,
                outputChars = outputChars,
            )
        }
    }

    private suspend fun executeToolGuardedInner(
        tools: VpsLocalTools,
        mmu: NpuVirtualMemoryMmu,
        readSearchCounts: MutableMap<Pair<String, String>, ReadSearchEntry>,
        gradleGuard: GradleLoopGuard,
        toolName: String,
        args: JSONObject,
        readOnly: Boolean = false,
        readDeduplicator: SessionReadDeduplicator? = null,
        currentToolStep: Int = 1,
        telemetry: JobTelemetry? = null,
        readSearchLock: Any = readSearchCounts,
        emitEvent: ((String, JSONObject) -> Unit)? = null,
        speculativeEditGuard: SpeculativeEditGuardSession? = null,
        explorationBudgetGuard: ExplorationBudgetGuard? = null,
        jobId: String = "",
        harness: HarnessWiring? = null,
        toolCallLoopGuard: ToolCallLoopGuard,
        changedPaths: () -> List<String> = tools::changedPaths,
        thresholds: HarnessThresholds = HarnessThresholds.DEFAULT,
    ): Pair<String, Boolean> {
        val normTool = toolName.trim()
        ToolArgsRepair.unrepairableHint(args)?.let { return "ARAÇ HATASI ($normTool): $it" to false }
        if (readOnly && normTool !in READ_ONLY_TOOLS) {
            return "ARAÇ ENGELLENDİ (readOnly=true): '$normTool' Salt-okunur işlerde yalnızca inceleme araçları kullanılabilir." to false
        }
        if (normTool == "finish") return executeTool(tools, normTool, args) to false
        // run_shell already has command-aware Git/Shell loop guards which must see every failing outcome.
        if (normTool != "run_shell") toolCallLoopGuard.check(normTool, args)?.let { return it to false }
        if (normTool in BatchReadTools.NAMES) {
            // Each target re-enters this function as read_file / rg_search, so the budget guard,
            // read dedup and loop breaker see every file individually.
            val plan = BatchReadTools.plan(normTool, args)
            val batchOut =
                BatchReadTools.runParallel(plan) { target ->
                    executeToolGuarded(
                        tools,
                        mmu,
                        readSearchCounts,
                        gradleGuard,
                        target.toolName,
                        target.args,
                        readOnly = readOnly,
                        readDeduplicator = readDeduplicator,
                        currentToolStep = currentToolStep,
                        telemetry = telemetry,
                        readSearchLock = readSearchLock,
                        emitEvent = emitEvent,
                        speculativeEditGuard = speculativeEditGuard,
                        explorationBudgetGuard = explorationBudgetGuard,
                        jobId = jobId,
                        toolCallLoopGuard = toolCallLoopGuard,
                        thresholds = thresholds,
                        harness = harness,
                    ).first
                }
            return batchOut to false
        }
        val explorationDecision =
            if (!readOnly && explorationBudgetGuard != null && normTool in ExplorationBudgetGuard.EXPLORATION_TOOLS) {
                val readTarget = args.optString("path")
                val readExempt =
                    normTool == "read_file" &&
                        speculativeEditGuard?.hasBlockedEditAwaitingRead(readTarget) == true
                explorationBudgetGuard.evaluate(normTool, args, targetedReadExempt = readExempt).also { decision ->
                    if (decision.shouldEmitSse) {
                        emitEvent?.invoke("exploration_budget_guard", decision.toSsePayload(normTool))
                    }
                }
            } else {
                null
            }
        if (explorationDecision != null && !explorationDecision.allowed) {
            return "ENGELLENDİ: ${explorationDecision.directive}" to false
        }
        val editGuardOutcome =
            if (speculativeEditGuard != null && normTool in FILE_EDIT_TOOLS) {
                val target = args.optString("path")
                if (target.isNotBlank()) {
                    val exists = runCatching { tools.resolve(target).isFile }.getOrDefault(false)
                    speculativeEditGuard.evaluateEdit(tools.root.toPath(), jobId, target, exists, tool = normTool).also { o ->
                        if (!o.allowed || o.blindEdit || o.snapshotCaptured) {
                            emitEvent?.invoke("speculative_edit_guard", o.toSsePayload(normTool))
                        }
                    }
                } else {
                    null
                }
            } else {
                null
            }
        if (editGuardOutcome != null && !editGuardOutcome.allowed) return "ENGELLENDİ: ${editGuardOutcome.warning}" to false
        if (normTool == "run_gradle" && !tools.hasGradleWrapper()) {
            tools.godotVerifier?.let { godot ->
                if (!gradleGuard.shouldRun("godot", workspaceFingerprint(tools))) {
                    return gradleGuard.loopBreakerMessage("godot") to false
                }
                val g = godot()
                gradleGuard.recordResult(g, "godot", workspaceFingerprint(tools))
                return "exit=${g.exitCode}\n${RtkOutputCompressor.compress(
                    raw = g.output,
                    command = "godot --headless",
                    exitCode = g.exitCode,
                    config = RtkOutputCompressor.Config(onEmpty = ""),
                ).output}" to false
            }
            return (
                "run_gradle kullanılamaz: bu repoda Gradle sarmalayıcısı (gradlew) yok. Repo'nun kendi test komutunu " +
                    "run_shell ile çalıştır (örn. package.json script'i, Godot --headless testleri ya da CI iş akışındaki komut)."
            ) to false
        }
        if (normTool == "run_gradle") {
            // Same task again with no workspace change since its last run: return the cached result instead of
            // running Gradle again. A different task, or any edit (write tool or shell edit), runs normally.
            val taskName = args.optString("task").ifBlank { gradleTask }
            val testsFilter = args.optString("tests").ifBlank { args.optString("testFilter") }.trim()
            val gradleKey = "$taskName|$testsFilter"
            if (!gradleGuard.shouldRun(gradleKey, workspaceFingerprint(tools))) {
                return gradleGuard.loopBreakerMessage(gradleKey) to false
            }
            // A real build or test run is progress: the exploration budget starts over.
            explorationBudgetGuard?.recordVerification()
            val changedNow = runCatching { changedPaths() }.getOrDefault(emptyList())
            // X1: the default task on a change that touches no Gradle module (bench scripts, docs): nothing to verify.
            if (taskName.trim() == DEFAULT_GRADLE_TASK && changedNow.isNotEmpty() &&
                VpsLocalTools.resolveAffectedGradleTask(changedNow, DEFAULT_GRADLE_TASK) == VpsLocalTools.NO_GRADLE_MODULE_TASK
            ) {
                return "SKIPPED — değişiklik hiçbir Gradle modülüne ya da build dosyasına dokunmuyor; Gradle çalıştırılmadı." to false
            }
            return try {
                val beforeFingerprint = workspaceFingerprint(tools)
                val fastRes =
                    FastVerifyWiring.resolveFastVerifyGradle(
                        configuredTask = taskName,
                        explicitTests = testsFilter,
                        changedPaths = changedNow,
                        isFinalGate = false,
                        resolveFinalTask = { task, paths -> resolveFinalGradleTask(task, paths) },
                        repoRoot = tools.root,
                    )
                if (fastRes.narrowed) emitEvent?.invoke("fast_verify", fastRes.toSsePayload())
                var effectiveTask = fastRes.task
                var effectiveTests = fastRes.testsFilter.orEmpty()
                // runInterruptible: a job cancel interrupts the thread, so the Gradle child is killed instead of running on.
                var g =
                    runInterruptible(Dispatchers.IO) {
                        if (effectiveTests.isBlank()) {
                            tools.runGradle(effectiveTask)
                        } else {
                            tools.runGradle(effectiveTask, tests = effectiveTests)
                        }
                    }
                if (fastRes.narrowed && g.exitCode != 0 && g.output.contains("No tests found for given includes", ignoreCase = true)) {
                    effectiveTask = taskName
                    effectiveTests = ""
                    g = tools.runGradle(effectiveTask)
                }
                val afterFingerprint = workspaceFingerprint(tools)
                if (beforeFingerprint == afterFingerprint && Regex("""[:\w-]+""").matches(effectiveTask.trim()) &&
                    com.suarez.coder.vps.verify.GradleTestTaskPolicy.isTestTask(effectiveTask)
                ) {
                    gradleGuard.namedTestEvidence.record(
                        "$effectiveTask $effectiveTests",
                        g.exitCode,
                        g.output,
                        afterFingerprint,
                        filtered = effectiveTests.isNotBlank(),
                    )
                }
                val compressed =
                    RtkOutputCompressor.compress(
                        raw = g.output,
                        command =
                            if (effectiveTests.isBlank()) {
                                "gradlew $effectiveTask"
                            } else {
                                "gradlew $effectiveTask --tests $effectiveTests"
                            },
                        exitCode = g.exitCode,
                        config = RtkOutputCompressor.Config(onEmpty = ""),
                    )
                telemetry?.recordRtkGradleSavings(compressed.bytesSaved, compressed.estimatedTokensSaved)
                gradleGuard.recordResult(
                    VpsLocalTools.GradleResult(g.exitCode, compressed.output),
                    gradleKey,
                    workspaceFingerprint(tools),
                )
                val keptOutput = gradleKeptOutput(g.exitCode, compressed.output, g.output)
                telemetry?.rtk?.note(compressed.output, keptOutput)
                val exemplar = if (g.exitCode != 0) gradleGuard.testExemplarHint(tools.root, g.output) else null
                val text = if (exemplar == null) "exit=${g.exitCode}\n$keptOutput" else "exit=${g.exitCode}\n$keptOutput\n\n$exemplar"
                val gradleCommand =
                    if (effectiveTests.isBlank()) "gradlew $effectiveTask" else "gradlew $effectiveTask --tests $effectiveTests"
                (
                    harness?.afterBuildOutcome(
                        output = text,
                        command = gradleCommand,
                        exitCode = g.exitCode,
                        rawBuildOutput = g.output,
                        sourceDir = tools.root,
                        failureText = { firstErrorLines(g.output).joinToString("\n") },
                    ) ?: text
                ) to false
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                "ARAÇ HATASI (run_gradle): ${t.message?.take(300) ?: t.javaClass.simpleName}" to false
            }
        }
        if (normTool == "run_shell" || normTool == "apply_patch") {
            val path = args.optString("path")
            return try {
                val beforeFingerprint = if (normTool == "run_shell") workspaceFingerprint(tools) else ""
                val out =
                    if (normTool == "apply_patch" && path.isNotBlank()) {
                        mmu.ledger.withFileLocks(WORKER_ID, listOf(path)) { executeTool(tools, normTool, args) }
                    } else {
                        // runInterruptible: a job cancel interrupts the thread, so the shell child is killed promptly.
                        runInterruptible(Dispatchers.IO) { executeTool(tools, normTool, args) }
                    }
                val mutated =
                    if (normTool == "run_shell") tools.lastShellChangedWorkspace else toolMayHaveModifiedFiles(normTool, out)
                if (mutated) {
                    if (normTool == "apply_patch" && path.isNotBlank()) speculativeEditGuard?.recordWritten(path)
                    explorationBudgetGuard?.recordEdit(path.takeIf { normTool == "apply_patch" && it.isNotBlank() })
                    toolCallLoopGuard.onFilesChanged()
                    notePotentialFileMutation(
                        tool = normTool,
                        output = out,
                        guard = gradleGuard,
                        path = path,
                        clearReads = {
                            synchronized(readSearchLock) { readSearchCounts.clear() }
                            readDeduplicator?.invalidateAll()
                        },
                        invalidatePath = {
                            synchronized(readSearchLock) { invalidateReadSearchCache(readSearchCounts, it) }
                            readDeduplicator?.invalidatePath(it)
                        },
                    )
                }
                val shellCommand = args.optString("command").ifBlank { args.optString("cmd") }
                if (normTool == "run_shell") {
                    val afterFingerprint = workspaceFingerprint(tools)
                    val exitCode = parseExitCode(out)
                    if (beforeFingerprint == afterFingerprint && exitCode != null) {
                        gradleGuard.namedTestEvidence.recordShell(shellCommand, exitCode, out, afterFingerprint)
                    }
                }
                val shellOut =
                    if (normTool == "run_shell" && harness != null && HarnessWiring.isBuildOrTestCommand(shellCommand)) {
                        harness.afterBuildOutcome(
                            output = out,
                            command = shellCommand,
                            exitCode = parseExitCode(out),
                            rawBuildOutput = out,
                            sourceDir = tools.root,
                            failureText = { firstErrorLines(out).joinToString("\n") },
                        )
                    } else {
                        out
                    }
                val finalOut = if (mutated && editGuardOutcome?.warning != null) "$shellOut\n[UYARI] ${editGuardOutcome.warning}" else shellOut
                finalOut to mutated
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                "ARAÇ HATASI ($normTool): ${t.message?.take(300) ?: t.javaClass.simpleName}" to false
            }
        }
        if (normTool in READ_SEARCH_TOOLS) {
            val normArgs = normalizeToolArgs(normTool, args)
            val key = normTool to normArgs
            val existing = synchronized(readSearchLock) { readSearchCounts[key] }
            if (existing != null && existing.count >= thresholds.readRepeatThreshold) {
                // Loop-breaker tekrar okumayı engelledi: kaçınılan bayt gerçek RTK/dedup tasarrufudur.
                telemetry?.dedup?.noteBlocked(existing.bytes)
                return LOOP_BREAKER_WARNING to false
            }
            var dedupedOutcome: SessionReadDeduplicator.DedupeOutcome? = null
            val result =
                try {
                    val rawOut = executeTool(tools, normTool, args)
                    if (normTool == "read_file" && readDeduplicator != null) {
                        val readPath = args.optString("path")
                        val fileText = runCatching { tools.resolve(readPath).takeIf { it.isFile }?.readText() }.getOrNull()
                        if (fileText != null) {
                            val startLine = args.optInt("start_line", -1).takeIf { it > 0 }
                            val endLine = args.optInt("end_line", -1).takeIf { it > 0 }
                            dedupedOutcome =
                                readDeduplicator.recordOrDeduplicate(
                                    path = readPath,
                                    rawFileContent = fileText,
                                    renderedOutput = rawOut,
                                    startLine = startLine,
                                    endLine = endLine,
                                    step = currentToolStep,
                                )
                            dedupedOutcome!!.output
                        } else {
                            rawOut
                        }
                    } else {
                        rawOut
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    "ARAÇ HATASI ($normTool): ${t.message?.take(300) ?: t.javaClass.simpleName}"
                }
            if (normTool == "read_file") {
                if (result.startsWith("ARAÇ HATASI")) {
                    explorationBudgetGuard?.forgetRead(args)
                } else {
                    speculativeEditGuard?.recordRead(args.optString("path"))
                }
            }
            if (dedupedOutcome?.deduplicated == true) {
                telemetry?.recordReadDedupe(dedupedOutcome!!.bytesSaved, dedupedOutcome!!.estimatedTokensSaved)
            }
            val targetPath = normalizePath(args.optString("path")).ifBlank { if (normTool == "rg_search") "." else "" }
            val outBytes = OutputTrimLedger.utf8Bytes(result)
            // Paralel okumalarda kayıp/çift sayım olmaması için sayaç güncellemesi kilit altında.
            synchronized(readSearchLock) {
                val entry = readSearchCounts[key]
                if (entry == null) {
                    readSearchCounts[key] = ReadSearchEntry(normTool, normArgs, targetPath, 1, outBytes)
                } else {
                    entry.count++
                    entry.bytes = outBytes
                    telemetry?.dedup?.noteRepeat(outBytes)
                }
            }
            val finalResult =
                if (explorationDecision?.warning != null) {
                    "$result\n[UYARI] ${explorationDecision.warning}"
                } else {
                    result
                }
            return finalResult to false
        }

        val path = args.optString("path")
        return try {
            val out =
                if (normTool in WRITE_TOOLS && path.isNotBlank()) {
                    mmu.ledger.withFileLocks(WORKER_ID, listOf(path)) { executeTool(tools, normTool, args, harness) }
                } else {
                    executeTool(tools, normTool, args, harness)
                }
            // Result-based: a rejected (ENGELLENDİ) or failed (ARAÇ HATASI) write is not an edit.
            val didWrite = wroteFile(normTool, path, out)
            if (didWrite) {
                if (normTool != "delete_file") speculativeEditGuard?.recordWritten(path)
                explorationBudgetGuard?.recordEdit(path)
                toolCallLoopGuard.onFilesChanged()
                synchronized(readSearchLock) { invalidateReadSearchCache(readSearchCounts, path) }
                readDeduplicator?.invalidatePath(path)
                gradleGuard.onFilesChanged()
            }
            val baseOut = if (didWrite && editGuardOutcome?.warning != null) "$out\n[UYARI] ${editGuardOutcome.warning}" else out
            val finalOut =
                if (explorationDecision?.warning != null) {
                    "$baseOut\n[UYARI] ${explorationDecision.warning}"
                } else {
                    baseOut
                }
            finalOut to didWrite
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            "ARAÇ HATASI ($normTool): ${t.message?.take(300) ?: t.javaClass.simpleName}" to false
        }
    }

    private fun invalidateReadSearchCache(
        readSearchCounts: MutableMap<Pair<String, String>, ReadSearchEntry>,
        modifiedPath: String,
    ) {
        val normMod = normalizePath(modifiedPath)
        if (normMod.isBlank()) return
        val iter = readSearchCounts.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            val matches =
                when (e.tool) {
                    "read_file" -> {
                        e.targetPath == normMod
                    }

                    "rg_search" -> {
                        e.targetPath == "." || e.targetPath.isBlank() ||
                            normMod == e.targetPath || normMod.startsWith("${e.targetPath}/")
                    }

                    else -> {
                        false
                    }
                }
            if (matches) iter.remove()
        }
    }

    private fun executeTool(
        tools: VpsLocalTools,
        toolName: String,
        a: JSONObject,
        harness: HarnessWiring? = null,
    ): String =
        when (toolName) {
            "finish" -> {
                if (!validFinish(a)) "ARAÇ HATASI (finish): summary gerekli." else "Tamamlama isteği alındı."
            }

            "rg_search" -> {
                tools.rgSearch(a.optString("query"), a.optString("path").ifBlank { "." })
            }

            "find_definition" -> {
                tools.findDefinition(a.optString("path"), a.optInt("line", 1), a.optInt("character", 0))
            }

            "find_references" -> {
                tools.findReferences(a.optString("path"), a.optInt("line", 1), a.optInt("character", 0))
            }
            "codegraph_explore" -> tools.codeGraph.explore(a.optString("query"))
            "codegraph_callers" -> tools.codeGraph.callers(a.optString("symbol"))
            "codegraph_impact" -> tools.codeGraph.impact(a.optString("symbol"))

            "read_file" -> {
                val start = a.optInt("start_line", -1).takeIf { it > 0 }
                val end = a.optInt("end_line", -1).takeIf { it > 0 }
                tools.readFile(a.optString("path"), start, widenReadWindow(start, end))
            }

            "patch_file" -> {
                val path = a.optString("path")
                val oldBlock = a.optString("old_block").ifBlank { a.optString("oldBlock") }
                val newBlock = a.optString("new_block").ifBlank { a.optString("newBlock") }
                try {
                    tools.patchFile(path, oldBlock, newBlock)
                } catch (e: IOException) {
                    // Exact and tolerant matching both missed. The fuzzy fallback applies only a unique match.
                    harness?.fuzzyPatchFallback(
                        path = path,
                        oldBlock = oldBlock,
                        newBlock = newBlock,
                        failure = e,
                        read = { p -> tools.resolve(p).takeIf { it.isFile }?.readText() },
                        write = { p, content -> tools.writeFile(p, content) },
                    ) ?: throw e
                }
            }

            "write_file" -> {
                try {
                    tools.writeFile(
                        a.optString("path"),
                        a.optString("content"),
                        a.optBoolean("allow_destructive_shrink", a.optBoolean("allowDestructiveShrink", false)),
                    )
                } catch (g: VpsLocalTools.WriteGuardRejectedException) {
                    // Recoverable: tell the model to switch to a surgical edit instead of failing the job.
                    "ENGELLENDİ / ERROR: ${g.message}\nwrite_file reddedildi; dosyayı değiştirmek için apply_patch (veya patch_file) kullan."
                }
            }

            "delete_file" -> {
                tools.deleteFile(a.optString("path"))
            }

            "run_shell" -> {
                tools
                    .runShell(
                        a.optString("command").ifBlank { a.optString("cmd") },
                        // E3: no explicit timeout → auto (600s for build/test runners, 60s otherwise).
                        listOf("timeout_sec", "timeoutSec").firstOrNull { a.has(it) }?.let { a.optInt(it) },
                    ).output
            }

            "list_files" -> {
                tools.listFiles(
                    a.optString("path").ifBlank { "." },
                    a.optString("glob"),
                    a.optInt("max_results", a.optInt("maxResults", VpsLocalTools.DEFAULT_LIST_MAX)),
                )
            }

            "apply_patch" -> {
                tools.applyPatch(a.optString("path"), parsePatchHunks(a))
            }

            "git_inspect" -> {
                tools.gitInspect(
                    a.optString("action").ifBlank { "status" },
                    a.optString("target").ifBlank { a.optString("path") },
                )
            }

            "verify_web_ui" -> {
                val wait =
                    when {
                        a.has("wait_ms") -> a.optInt("wait_ms")
                        a.has("waitMs") -> a.optInt("waitMs")
                        else -> 1_500
                    }
                val ocr =
                    when {
                        a.has("capture_ocr") -> a.optBoolean("capture_ocr")
                        a.has("captureOcr") -> a.optBoolean("captureOcr")
                        else -> false
                    }
                tools.verifyWebUi(
                    target = a.optString("target").ifBlank { a.optString("path") },
                    waitMs = wait,
                    captureOcr = ocr,
                )
            }

            "web_search" -> {
                val query = a.optString("query")
                if (query.isBlank()) {
                    "web_search: 'query' parametresi zorunludur"
                } else if (tools.networkClosed) {
                    VpsLocalTools.NO_NETWORK_NOTE
                } else {
                    WebTools().search(a)
                }
            }

            "web_fetch" -> {
                val url = a.optString("url")
                if (url.isBlank()) {
                    "web_fetch: 'url' parametresi zorunludur"
                } else if (tools.networkClosed) {
                    VpsLocalTools.NO_NETWORK_NOTE
                } else {
                    val maxChars = a.optInt("max_chars", a.optInt("maxChars", 8_000)).coerceIn(500, 64_000)
                    VpsWebTools.webFetch(url, maxChars).render()
                }
            }

            else -> {
                // P28: opt-in tools (repomix_pack, markitdown_convert, difftastic_diff). Null for any other name.
                OptInWorkerTools(tools.root).execute(toolName, a) ?: "Bilinmeyen araç: $toolName"
            }
        }

    private fun toolDisplayArg(
        toolName: String,
        args: JSONObject,
        tools: VpsLocalTools,
        sensitiveValues: Collection<String>,
    ): String {
        if (toolName.trim() == "run_shell") {
            val rawCmd = args.optString("command").ifBlank { args.optString("cmd") }
            return tools.redactSensitiveText(rawCmd, sensitiveValues)
        }
        return toolTarget(args)
    }

    private fun buildTelemetryPayload(
        telemetry: JobTelemetry,
        roles: ResolvedRoles,
        failureChords: Int,
        elapsedMs: Long,
        rtkShellBytesSaved: Long = 0L,
        rtkShellTokensSaved: Long = 0L,
        maskedSecretsCount: Int = 0,
    ): JSONObject {
        val safeElapsed = elapsedMs.coerceAtLeast(0L)
        val footer =
            formatTelemetryFooter(
                elapsedMs = safeElapsed,
                inputTokens = telemetry.inputTokens,
                outputTokens = telemetry.outputTokens,
                cachedTokens = telemetry.cachedTokens,
                estimatedUsd = telemetry.estimatedUsd,
            )
        val telemetryLine =
            formatCompletionTelemetry(
                innerModel = roles.inner.model,
                innerTurns = telemetry.innerTurns,
                outerModel = roles.outer.model,
                outerTurns = telemetry.outerTurns,
                failureChords = failureChords,
                elapsedMs = safeElapsed,
                inputTokens = telemetry.inputTokens,
                outputTokens = telemetry.outputTokens,
                cachedTokens = telemetry.cachedTokens,
                estimatedUsd = telemetry.estimatedUsd,
            )
        return JSONObject()
            .put("durationMs", safeElapsed)
            .put("elapsedMs", safeElapsed)
            .put("modelBreakdown", telemetry.modelBreakdownJson())
            .put("toolLatency", telemetry.toolLatency.toJson())
            .put("inputTokens", telemetry.inputTokens)
            .put("outputTokens", telemetry.outputTokens)
            .put("cachedTokens", telemetry.cachedTokens)
            .put("estimatedUsd", telemetry.estimatedUsd)
            .put("rtkBytesSaved", telemetry.rtkGradleBytesSaved.get() + rtkShellBytesSaved)
            .put("rtkTokensSaved", telemetry.rtkGradleTokensSaved.get() + rtkShellTokensSaved)
            .put("readDedupeHits", telemetry.readDedupeHits)
            .put("readDedupeBytesSaved", telemetry.readDedupeBytesSaved)
            .put("readDedupeTokensSaved", telemetry.readDedupeTokensSaved)
            .put("stickyWarmHits", telemetry.stickyWarmHits)
            .put("maskedSecretsCount", maskedSecretsCount)
            .put("graphIndexedFiles", telemetry.graphIndexedFiles)
            .put("graphNeighborhoodHits", telemetry.graphNeighborhoodHits)
            .put("model", roles.outer.model.ifBlank { roles.inner.model })
            .put("innerModel", roles.inner.model)
            .put("outerModel", roles.outer.model)
            .put("innerTurns", telemetry.innerTurns)
            .put("outerTurns", telemetry.outerTurns)
            .put("footer", footer)
            .put("telemetry", telemetryLine)
            .put("message", "Telemetri $footer")
    }

    /**
     * İş bitiminde (başarı veya HARD_STOP) yapılandırılmış benchmark kaydını `benchmark_summary`
     * SSE olayı olarak yayar. Terminal olaydan ÖNCE çağrılır ve `runCatching` ile sarılır:
     * telemetri asla iş akışını bozmaz. İş başındaki değişmez KV-cache öneki DEĞİŞTİRİLMEZ;
     * yalnızca birikmiş sayaçlar okunur.
     */
    private fun emitBenchmarkSummary(
        ctx: VpsJobContext,
        spec: VpsJobSpec,
        roles: ResolvedRoles,
        telemetry: JobTelemetry,
        elapsedMs: Long,
        terminalType: String,
        prUrl: String?,
        rtkShellBytesSaved: Long = 0L,
    ) {
        val npuEnabled = spec.npuSemanticHints != null
        val architectEnabled =
            roles.architect.model.isNotBlank() && !sameModelBinding(roles.architect, roles.outer)
        val record =
            SessionBenchmarkRecord(
                jobId = ctx.jobId,
                timestampIso = Instant.ofEpochMilli(watchdogClock()).toString(),
                repo = spec.repo,
                branch = spec.newBranch,
                executionMode =
                    benchmarkExecutionMode(
                        npuEnabled = npuEnabled,
                        dagEnabled = true,
                        architectEnabled = architectEnabled,
                    ),
                npuEnabled = npuEnabled,
                dagEnabled = true,
                architectEnabled = architectEnabled,
                primaryModel = roles.outer.model.ifBlank { roles.inner.model },
                elapsedMs = elapsedMs.coerceAtLeast(0L),
                totalSteps = telemetry.totalSteps,
                firstGreenTestTurn = telemetry.firstGreenTestTurn,
                inputTokens = telemetry.inputTokens,
                cachedInputTokens = telemetry.cachedTokens,
                outputTokens = telemetry.outputTokens,
                kvCacheHitPct = SessionBenchmarkRecord.kvCacheHitPct(telemetry.inputTokens, telemetry.cachedTokens),
                rtkBytesSaved = telemetry.rtkGradleBytesSaved.get() + rtkShellBytesSaved + telemetry.rtk.bytesSaved,
                dedupHits = maxOf(telemetry.dedup.hits, telemetry.readDedupeHits),
                actualCostUsd = telemetry.estimatedUsd,
                uncachedBaselineUsd = telemetry.uncachedUsd,
                costSavingsPct = SessionBenchmarkRecord.costSavingsPct(telemetry.estimatedUsd, telemetry.uncachedUsd),
                prUrl = prUrl,
                outcome = benchmarkOutcome(terminalType, prUrl),
            )
        ctx.emit(
            "benchmark_summary",
            record.toJson().put(
                "message",
                "Benchmark · ${record.executionMode.name} · ${record.outcome.name} · " +
                    "KV %${String.format(Locale.ROOT, "%.2f", record.kvCacheHitPct)}",
            ),
        )
    }

    private fun toolTarget(args: JSONObject): String =
        args.optString("path").ifBlank {
            args.optString("target").ifBlank {
                args.optString("url").ifBlank { args.optString("query").take(40) }
            }
        }

    private fun looksLikeJsonObject(raw: String): Boolean {
        val cleaned =
            raw
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return false
        return runCatching { JSONObject(cleaned.substring(start, end + 1)) }.isSuccess
    }

    private fun validFinish(args: JSONObject): Boolean =
        args.opt("summary") is String && args.optString("summary").isNotBlank() && ToolArgsRepair.unrepairableHint(args) == null

    private fun parseWorkerReply(raw: String): WorkerReply {
        val cleaned =
            raw
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return WorkerReply(emptyList(), done = false, summary = raw.take(1_200))
        val obj =
            runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
                ?: return WorkerReply(emptyList(), done = false, summary = raw.take(1_200))
        val actions =
            obj.optJSONArray("actions")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            } ?: emptyList()
        return WorkerReply(actions, obj.optBoolean("done", false), obj.optString("summary"))
    }

    private fun firstErrorLines(output: String): List<String> = actionableGradleLines(output)

    private fun parsePatchHunks(a: JSONObject): List<VpsLocalTools.PatchHunk> {
        val arr = a.optJSONArray("patches") ?: a.optJSONArray("hunks")
        if (arr != null && arr.length() > 0) {
            return (0 until arr.length()).mapNotNull { i ->
                val h = arr.optJSONObject(i) ?: return@mapNotNull null
                VpsLocalTools.PatchHunk(
                    oldBlock = h.optString("old_block").ifBlank { h.optString("oldBlock") },
                    newBlock = h.optString("new_block").ifBlank { h.optString("newBlock") },
                )
            }
        }
        val oldBlock = a.optString("old_block").ifBlank { a.optString("oldBlock") }
        val newBlock = a.optString("new_block").ifBlank { a.optString("newBlock") }
        return if (oldBlock.isNotEmpty()) listOf(VpsLocalTools.PatchHunk(oldBlock, newBlock)) else emptyList()
    }

    private fun loadInvariants(file: File): List<InvariantMiner.Invariant> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val text = file.readText().trim()
            val arr = if (text.startsWith("[")) JSONArray(text) else JSONObject(text).optJSONArray("invariants") ?: JSONArray()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { InvariantMiner.Invariant.fromJson(it) }
        }.getOrDefault(emptyList())
    }

    private fun stickyRouteKey(binding: VpsModelBinding): String =
        "${binding.provider.ifBlank { "default" }}|${binding.baseUrl}|${binding.model}"

    /**
     * Final pre-PR Gradle kapsamı: varsayılan görev etkilenen modüllerden çözülür.
     * Eval işlerinde mevcut, istemde adı geçen test sınıflarıyla da sınırlandırılır.
     */
    internal fun resolveFinalGradleTask(
        configuredTask: String,
        changedPaths: List<String>,
        evalOnly: Boolean = false,
        prompt: String = "",
        repoRoot: File? = null,
    ): String {
        val tasks = if (configuredTask.trim() == DEFAULT_GRADLE_TASK) {
            VpsLocalTools.resolveAffectedGradleTask(changedPaths, DEFAULT_GRADLE_TASK, evalOnly)
        } else {
            configuredTask
        }
        if (!evalOnly) return tasks
        if (!tasks.trim().split(Regex("\\s+")).all { it.matches(Regex("[:A-Za-z0-9_.-]+")) } ||
            !com.suarez.coder.vps.verify.GradleTestTaskPolicy.isTestTask(tasks)
        ) return tasks
        val requestedTests = Regex("""(?<![A-Za-z0-9_])((?:[A-Za-z_][A-Za-z0-9_]*\.)*(?:[A-Z][A-Za-z0-9_]*(?:Test|Tests)|Test[A-Z][A-Za-z0-9_]*))(?:\.(?:kt|java))?\b""")
            .findAll(prompt)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        if (requestedTests.isEmpty()) return tasks
        val taskList = tasks.trim().split(Regex("\\s+"))
        val testPaths = if (repoRoot == null) {
            changedPaths
        } else {
            val names = requestedTests.map { it.substringAfterLast('.') }.toSet()
            taskList.flatMap { task ->
                val module = task.substringBeforeLast(':', "").removePrefix(":")
                val src = File(File(repoRoot, module), "src")
                if (!src.canonicalFile.toPath().startsWith(repoRoot.canonicalFile.toPath())) return@flatMap emptyList()
                src.walkTopDown()
                    .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .filter {
                        !java.nio.file.Files.isSymbolicLink(it.toPath()) &&
                            it.isFile && it.extension in setOf("kt", "java") && it.nameWithoutExtension in names
                    }
                    .map { it.relativeTo(repoRoot).invariantSeparatorsPath }
                    .filter { Regex("""(?:^|/)src/test[^/]*/""").containsMatchIn(it) }
                    .toList()
            }
        }
        val tests = if (repoRoot == null) requestedTests else requestedTests.filter { test ->
            testPaths.any { it.substringAfterLast('/').substringBeforeLast('.') == test.substringAfterLast('.') }
        }
        if (tests.isEmpty()) return tasks
        return taskList.joinToString(" ") { task ->
            val module = task.substringBeforeLast(':').removePrefix(":")
            val selected = if (taskList.size == 1) {
                tests
            } else {
                tests.filter { test ->
                    val name = test.substringAfterLast('.')
                    val matchingPaths = testPaths.filter { path ->
                        path.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.') == name
                    }
                    matchingPaths.isEmpty() || matchingPaths.any { it.replace('\\', '/').removePrefix("./").startsWith("$module/") }
                }
            }
            task + selected.joinToString("") { " --tests $it" }
        }
    }

    internal fun writeHiddenEvalFiles(tools: VpsLocalTools, files: Map<String, String>): List<String> =
        files.mapNotNull { (path, content) ->
            runCatching {
                val file = tools.resolve(path)
                require(file.relativeTo(tools.root.canonicalFile).invariantSeparatorsPath.split('/').none { it == ".git" }) {
                    "Git metadata path is not allowed"
                }
                file.parentFile?.mkdirs()
                file.writeText(content)
            }.exceptionOrNull()?.let { "$path: ${it.message.orEmpty()}" }
        }

    internal fun hiddenEvalOutcome(verifyExit: Int, hiddenWriteErrors: List<String>): JSONObject =
        JSONObject()
            .put("passed", verifyExit == 0 && hiddenWriteErrors.isEmpty())
            .put("hiddenWriteErrors", JSONArray(hiddenWriteErrors))

    private fun currentChangedPathsForFinalVerify(
        tools: VpsLocalTools,
        baseBranch: String,
        touchedFiles: Collection<String>,
        changedPaths: () -> List<String> = tools::changedPaths,
    ): List<String> {
        val fromTools = runCatching { changedPaths() }.getOrDefault(emptyList())
        val fromAdversarial =
            runCatching { tools.adversarialChangedPaths(baseBranch) }.getOrDefault(emptyList())
        return (fromTools + fromAdversarial + touchedFiles)
            .map { VpsLocalTools.normalizeChangedPath(it) }
            .filter { it.isNotBlank() && !VpsLocalTools.isExcludedToolOrCachePath(it) }
            .distinct()
            .sorted()
    }

    private fun parseGitLsFilesHashes(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (line in raw.lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val meta = line.substring(0, tab).trim().split(Regex("\\s+"))
            if (meta.size < 2) continue
            val hash = meta[1].trim()
            val path =
                line
                    .substring(tab + 1)
                    .trim()
                    .replace('\\', '/')
                    .removePrefix("./")
            if (hash.length >= 7 && path.isNotBlank()) map[path] = hash
        }
        return map
    }

    private fun planUser(
        spec: VpsJobSpec,
        snapshot: SemanticWheelBus.WheelContextSnapshot,
        npuHintsBlock: String,
        graphBlock: String = "",
        repoRulesBlock: String = "",
    ): String =
        buildString {
            appendLine(snapshot.renderedSharedPrefix.take(6_000))
            appendLine("Repo: ${spec.repo} · taban: ${spec.baseBranch} · hedef: ${spec.newBranch}")
            if (npuHintsBlock.isNotBlank()) {
                appendLine(npuHintsBlock.take(3_000))
            }
            if (graphBlock.isNotBlank()) {
                appendLine(graphBlock.take(1_800))
            }
            if (repoRulesBlock.isNotBlank()) appendLine(repoRulesBlock)
            appendLine("Görev:")
            append(spec.prompt.take(MAX_TASK_PROMPT_CHARS))
        }

    private fun workerUser(
        spec: VpsJobSpec,
        plan: String,
        feedback: String,
        mmu: NpuVirtualMemoryMmu,
        handoffBlock: String = "",
        graphBlock: String = "",
        starterPack: String = "",
        autoPrefetchBlock: String = "",
        repoRulesBlock: String = "",
        planGroundingWarning: String = "",
        atomicPlanBlock: String = "",
    ): String =
        buildString {
            // The whole task: a long request (with a patch or a list of fixes) used to be cut at 3,000 characters.
            appendLine("Görev: ${spec.prompt.take(MAX_TASK_PROMPT_CHARS)}")
            appendLine("Plan:\n${plan.take(2_500)}")
            if (starterPack.isNotBlank()) appendLine(starterPack)
            if (autoPrefetchBlock.isNotBlank()) appendLine(autoPrefetchBlock)
            if (atomicPlanBlock.isNotBlank()) appendLine(atomicPlanBlock.take(3_000))
            val namedTests = PromptTestTargets.extract(spec.prompt)
            if (!namedTests.isEmpty) appendLine(namedTestsDirective(namedTests))
            else if (testFirstApplies(spec.prompt, spec.readOnly)) appendLine(TEST_FIRST_DIRECTIVE)
            appendLine(mmu.ledger.renderDeterministicContractSummary(includeActiveLocks = true).take(1_500))
            if (graphBlock.isNotBlank()) appendLine(graphBlock.take(1_800))
            if (repoRulesBlock.isNotBlank()) appendLine(repoRulesBlock)
            if (planGroundingWarning.isNotBlank()) appendLine(planGroundingWarning.take(2_000))
            if (handoffBlock.isNotBlank()) appendLine(handoffBlock)
            if (feedback.isNotBlank()) appendLine("Önceki tur geri bildirimi:\n${feedback.take(4_000)}")
        }

    companion object {
        /** `:vps-runner` tel modeli → `:core` saf-JVM uç noktası (yalnızca freeTierMode; Normal Mode etkilenmez). */
        internal fun VpsFreePoolEndpoint.toCoreFreeEndpoint(): FreePoolEndpoint =
            FreePoolEndpoint(
                id = id,
                label = label.ifBlank { id },
                provider = provider,
                model = model,
                baseUrl = baseUrl,
                apiKey = apiKey,
                rpmLimit = rpmLimit,
                tpmLimit = tpmLimit,
                priority = priority,
                enabled = enabled,
                verifiedFreeTier = verifiedFreeTier,
            )

        /** `:core` ücretsiz uç noktası → çağrı bağlaması. Kilitli: ücretli uca asla düşülmez. */
        internal fun FreePoolEndpoint.toFreeBinding(role: String): VpsModelBinding =
            VpsModelBinding(
                role = role.trim().lowercase(Locale.ROOT),
                provider = provider.trim().lowercase(Locale.ROOT),
                model = model,
                baseUrl = baseUrl,
                apiKey = apiKey,
                locked = true,
            )

        const val DEFAULT_GRADLE_TASK = "testDebugUnitTest"

        /** "1" lets commands of an evaluation job reach the whole network, for Go and for dependencies from a git host. */
        const val EVAL_NETWORK_FLAG = "TESSERA_EVAL_NETWORK"

        /** Longest task text the planner and worker see (the app sends at most ~20k). */
        const val MAX_TASK_PROMPT_CHARS = 20_000

        const val MAX_WORKER_TURNS = 140
        const val MAX_SWARM_SUB_WORKER_TURNS = 28

        /** Tur bütçesi uyarısı: son N tur kala alt işçiye toparlaması söylenir. */
        internal const val SWARM_WRAP_UP_TURNS_LEFT = 3
        internal const val SWARM_WRAP_UP_MIN_CAP = 8

        /** Bir tur içinde paralel koşabilen saf salt-okunur araçlar (yan etkisiz). */
        val PARALLEL_READ_ONLY_TOOLS =
            setOf("read_file", "rg_search", "list_files", "git_inspect", BatchReadTools.READ_FILES, BatchReadTools.GREP)

        /** Salt-okunur blok başına eşzamanlılık tavanı (sınırlı paralellik). */
        const val MAX_PARALLEL_READ_TOOLS = 4

        /**
         * Tur içi araç çağrılarını ardışık (contiguous) bloklara böler:
         * art arda gelen saf salt-okunur çağrılar tek paralel blokta toplanır;
         * mutating/shell/Gradle çağrıları her zaman tekil (sıralı) blok olur.
         * Dönen indeks listeleri özgün çağrı sırasını birebir korur.
         */
        fun partitionToolCallBatches(toolNames: List<String>): List<List<Int>> {
            val batches = ArrayList<List<Int>>()
            var current = ArrayList<Int>()
            var currentReadOnly = false
            for ((index, name) in toolNames.withIndex()) {
                val isReadOnly = name.trim() in PARALLEL_READ_ONLY_TOOLS
                if (current.isNotEmpty() && (!isReadOnly || !currentReadOnly)) {
                    batches += current.toList()
                    current = ArrayList()
                }
                if (current.isEmpty()) currentReadOnly = isReadOnly
                current += index
            }
            if (current.isNotEmpty()) batches += current.toList()
            return batches
        }

        const val MAX_FREE_VERIFY_SHELL_CALLS = 8
        const val RECENT_TOOL_CALLS_KEPT = 3

        /**
         * Reasoning counts as output, so the core gets room for a long file plus the thinking before it: the longest useful one
         * of 1,666 replies of Ergo had 15,294 tokens. With 49,152 it thought on until there in two jobs of three, and all three
         * took longer than the same job with this cap.
         */
        private const val CORE_MAX_OUTPUT_TOKENS = 16_384

        /** One plan in two ended without a word at 16,384 tokens: the model had thought that long. */
        private const val CORE_ARCHITECT_MAX_OUTPUT_TOKENS = 49_152

        /** About 5,000 tokens. The longest reply of a job that went well had 5,400, a written file included. */
        private const val CORE_MAX_THINKING_CHARS = 20_000

        /** The worker waits for the architect, so an answer that takes longer than this comes too late. */
        private const val CORE_ARCHITECT_LIMIT_MS = 240_000L

        /** After this many cut thoughts in a row the model may think as long as it wants, so the cap can never hold up a job. */
        private const val MAX_CUT_THOUGHTS = 2

        /** Pauses of a core job whose provider is down: 15 s, 30 s, 60 s, then every two minutes. After that the job fails as before. */
        private const val FIRST_OUTAGE_PAUSE_MS = 15_000L
        private const val MAX_OUTAGE_PAUSE_MS = 120_000L
        private const val MAX_OUTAGE_PAUSES_MS = 15 * 60_000L

        /** The same limit on the clock, because a call that gets no answer takes minutes itself. */
        private const val MAX_OUTAGE_MS = 40 * 60_000L

        /** `LLM HTTP 503 (worker): ...`, what [callLlmMessages] throws when its own quick retries are used up. */
        private val OUTAGE_STATUS = Regex("""^LLM HTTP (?:408|5\d\d)\b""")

        private fun isProviderOutage(e: Exception): Boolean =
            e is StreamIdleTimeoutException || (e is IOException && (isTransientLlmIoException(e) || OUTAGE_STATUS.containsMatchIn(e.message.orEmpty())))

        private const val MAX_CORE_HINT_FILES = 8

        /** A swarm branch does a part of the job, so it gets half the turns of a whole one. */
        private const val MAX_CORE_BRANCH_TURNS = 60

        /** A film takes about ten replies. */
        private const val MAX_FILM_TURNS = 50
        private const val MAX_FILM_REPAIRS = 2
        private const val MAX_FILM_RENDER_SEC = 1_800
        private const val MAX_FILM_JOIN_SEC = 600
        private const val FILM_PROGRESS_MS = 1_000L
        private const val FILM_PROGRESS_STEP = 10

        /** Core passes in a row that may end with a red check and no change before delivery gives up. */
        private const val MAX_IDLE_CORE_PASSES = 2

        /** How pytest says that it found no test. */
        private const val NO_PYTHON_TESTS = 5
        private const val CARGO_DEBUG_INFO = "CARGO_PROFILE_DEV_DEBUG"
        private const val CARGO_TIMEOUT_SEC = 900
        private val CORE_PREVIEW_KEYS = listOf("argsPreview", "target", "preview", "tail", "diff", "advice")
        const val RUN_SHELL_PREVIEW_MAX_CHARS = 42

        /** Optional JSON object of [HarnessThresholds] overrides, read once per job (engel raporu D9). */
        const val HARNESS_THRESHOLDS_ENV = "TESSERA_HARNESS_THRESHOLDS"
        const val RUN_SHELL_LOOP_BREAKER_PREFIX = "[LOOP-BREAKER:run_shell]"
        const val LOOP_BREAKER_WARNING = "${ToolCallLoopGuard.READ_LOOP_BREAKER_PREFIX}daha önce gösterildi; sonuç bağlamda mevcut.]"
        const val GRADLE_LOOP_BREAKER_PREFIX = "[LOOP-BREAKER:Gradle]"
        private const val GRADLE_FINGERPRINT_MAX_UNTRACKED = 500
        const val GEMINI_OPENAI_CHAT_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"

        /** SSE keepalive cadence while a non-streaming LLM call is in flight. */
        private const val WARM_UP_TIMEOUT_MS = 10_000L
        const val LLM_HEARTBEAT_INTERVAL_MS = 20_000L
        const val CRITIC_REVIEW_TIMEOUT_MS = 180_000L

        /** The job did not wait for CI; [CiFollowUp] follows it after the job. */
        const val STATUS_CI_BACKGROUND = "BACKGROUND"

        const val LLM_HEARTBEAT_EVENT = "progress"
        const val LLM_HEARTBEAT_MESSAGE = "LLM yanıtı bekleniyor"
        const val MAX_KTLINT_REPAIR_TURNS = 1

        /**
         * Narrowest range a read_file returns. Field runs paged a 2,000-line file in 20–40 line slices, seven reads in a
         * row, and one swarm subtask spent its whole turn budget that way. A wider slice costs a few hundred tokens and
         * saves whole turns; the start the model asked for is kept.
         */
        const val MIN_READ_WINDOW_LINES = 120

        // Verb forms only: the bare noun "hata" ("error") appears in most Turkish task texts and is not a fix request.
        private val BUG_FIX_WORDS =
            Regex(
                "(?U)\\b(hata\\w*\\s+gider\\w*|düzelt\\w*|fix(es|ed|ing)?|bugs?|buglar\\w*|çök\\w*|crash\\w*|regresyon|regression|yanlış|bozul\\w*)\\b",
                setOf(RegexOption.IGNORE_CASE),
            )

        /** A task that asks to fix behaviour (not to add a feature or a release). */
        internal fun isBugFixTask(prompt: String): Boolean = BUG_FIX_WORDS.containsMatchIn(prompt.take(4_000))

        /**
         * TEST_FIRST asks the worker to invent a test for a fix. When the prompt already names the tests, the worker is
         * told to write exactly those instead (see [namedTestsDirective]), so TEST_FIRST does not apply.
         */
        internal fun testFirstApplies(
            prompt: String,
            readOnly: Boolean,
        ): Boolean = !readOnly && PromptTestTargets.extract(prompt).isEmpty && isBugFixTask(prompt)

        internal fun namedTestsDirective(targets: PromptTestTargets.Targets): String {
            val names = (targets.classes + targets.methods + targets.files).joinToString(", ")
            return "Bu testlerle puanlanacaksın: $names. Aynı ad ve yolla oluştur, beklenen genel API'ye uy."
        }

        /**
         * A fix is only proven by a test that failed before it. It also lets the local test run catch a wrong fix, so the
         * Critic and CI do not have to (in a field run the Critic sent the work back twice for behaviour a test would have
         * pinned).
         */
        internal const val TEST_FIRST_DIRECTIVE =
            "Önce test: Bu bir hata düzeltmesi. Kodu değiştirmeden önce hatayı gösteren bir birim testi yaz (repodaki test " +
                "düzenini ve çerçevesini kullan), sonra düzeltmeyi yap; test düzeltmeden önce başarısız, sonra başarılı " +
                "olmalı. Test altyapısı yoksa yeni bir çerçeve kurma; bunun yerine teslim özetinde nasıl doğruladığını yaz."

        internal fun widenReadWindow(
            start: Int?,
            end: Int?,
        ): Int? {
            if (start == null || end == null || end < start) return end
            return if (end - start + 1 < MIN_READ_WINDOW_LINES) start + MIN_READ_WINDOW_LINES - 1 else end
        }
        internal const val MAX_CHECKLIST_NUDGES = 2
        val LLM_RETRY_BACKOFF_MS: List<Long> = listOf(2_000L, 5_000L, 12_000L)
        const val LLM_RETRY_AFTER_CAP_MS: Long = 90_000L

        /**
         * B6: a 400 that names the `stream` / `stream_options` parameter itself. Whole-word match, so an unrelated
         * "upstream error" never switches streaming off for a model.
         */
        internal val STREAM_PARAM_REJECTED = Regex("""(?i)(?<![a-z_])stream(?:_options)?(?![a-z_])""")

        /** X5: the single wait on a 429 that carries no Retry-After header, before any failover. */
        const val NO_RETRY_AFTER_429_WAIT_MS: Long = 5_000L
        private val TRANSIENT_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)

        /** Statuses that some providers use for an exhausted quota; they count as rate limits only with a quota body. */
        private val QUOTA_HTTP_CODES = setOf(402, 403)

        internal fun isTransientLlmHttpCode(code: Int): Boolean = code in TRANSIENT_HTTP_CODES

        const val FREE_POOL_COOLDOWN_CAP_MS = 65_000L
        const val FREE_POOL_MAX_COOLDOWN_WAIT_MS = 10 * 60_000L

        /** Parses rate-limit headers (case-insensitive keys) into a snapshot; retry-after may be seconds or HTTP-date. */
        internal fun rateLimitSnapshotFromHeaders(headers: Map<String, String>): RateLimitSnapshot {
            val lower = headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }

            fun intHeader(name: String): Int? = lower[name]?.toIntOrNull()?.takeIf { it >= 0 }
            val retryAfterSec =
                lower["retry-after"]?.let { raw ->
                    raw.toLongOrNull()?.takeIf { it >= 0 }
                        ?: runCatching { java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME) }
                            .getOrNull()
                            ?.let {
                                java.time.Duration
                                    .between(java.time.ZonedDateTime.now(it.zone), it)
                                    .seconds
                            }?.takeIf { it >= 0 }
                }
            return RateLimitSnapshot(
                remainingRequests = intHeader("x-ratelimit-remaining-requests"),
                limitRequests = intHeader("x-ratelimit-limit-requests"),
                remainingTokens = intHeader("x-ratelimit-remaining-tokens"),
                limitTokens = intHeader("x-ratelimit-limit-tokens"),
                retryAfterSeconds = retryAfterSec,
            )
        }

        /**
         * Providers (e.g. DeepSeek) return `"reasoning_content": null` on non-thinking turns; echoing that back
         * is rejected with HTTP 400 ("Expected string, received null"). Removes the key when it is JSON null.
         */
        internal fun dropNullReasoningContent(msg: JSONObject): JSONObject {
            if (msg.has("reasoning_content") && msg.isNull("reasoning_content")) msg.remove("reasoning_content")
            return msg
        }

        /** What a model wrote, as its own API wants it back. No other API knows these fields. */
        private val NATIVE_BLOCK_KEYS = listOf(ClaudeMessagesClient.BLOCKS, "converse_reasoning_blocks")

        /** Strips provider-specific reasoning/thinking keys so a new provider never gets HTTP 400. */
        internal fun stripProviderSpecificMessageKeys(messages: List<JSONObject>): List<JSONObject> {
            val strip = setOf("reasoning_content", "thinking", "thinking_signature", "signature", "reasoning_details") + NATIVE_BLOCK_KEYS
            return messages.map { msg ->
                val copy = JSONObject(msg.toString())
                strip.forEach { copy.remove(it) }
                val content = copy.opt("content")
                if (content is JSONArray) {
                    for (i in 0 until content.length()) {
                        val part = content.optJSONObject(i) ?: continue
                        strip.forEach { part.remove(it) }
                        if (part.optString("type").equals("thinking", ignoreCase = true)) part.remove("thinking")
                    }
                }
                copy
            }
        }

        /** Deterministic fresh system prefix for the new provider after a mid-job rotation. */
        internal fun freeTierHandoffSystemPrefix(to: FreePoolEndpoint): String =
            "[FREE TIER HANDOFF] Provider changed to ${to.provider}/${to.model} (${to.label}). " +
                "Continue seamlessly from the current git worktree; do not restart, reset, or re-read unchanged files. " +
                "Provider-specific reasoning/thinking fields were stripped; rely on the handoff packet below."

        /** The one-time message that replaces a run_shell hard stop (LB-SHELL grace). */
        internal fun shellLoopGraceMessage(hasDiff: Boolean): String =
            if (hasDiff) {
                "$RUN_SHELL_LOOP_BREAKER_PREFIX Keşfi bırak. Çalışma alanında değişikliklerin var. Şimdi görevde adı " +
                    "geçen testleri run_gradle ile çalıştır ve çıkan hataya göre dosyayı düzenle. Okumak için " +
                    "run_shell yerine read_file veya batch_read_files kullan. Bu son uyarı."
            } else {
                "$RUN_SHELL_LOOP_BREAKER_PREFIX Yeterince aradın; daha fazla arama yapma. Şimdi planı uygula: " +
                    "görevin istediği değişikliği patch_file veya write_file ile hemen yaz. Bir dosyayı okuman " +
                    "gerekirse run_shell yerine read_file veya batch_read_files kullan. Bu son uyarı; bir sonraki " +
                    "aramada iş durdurulur."
            }

        /** Longest total time one model call may wait out rate limits before the job gives up on it. */
        const val RATE_LIMIT_PACING_BUDGET_MS: Long = 10L * 60L * 1000L

        /** Paced waiting for the same model before another one of the job goes on. With the short retries in between, two minutes. */
        private const val RATE_LIMIT_PATIENCE_MS: Long = 60L * 1000L

        /** Not "exceeded your current quota": Gemini says that about a full minute too. */
        private val QUOTA_USED_UP = Regex("insufficient[_ ]quota|used all your|billing hard limit|monthly quota", RegexOption.IGNORE_CASE)

        /** Parts of one split review that are read at the same time. */
        private const val CRITIC_PARTS_AT_ONCE = 3

        /** One rate-limit pacing wait when no Retry-After is given. */
        const val RATE_LIMIT_PACING_DEFAULT_MS: Long = 30_000L

        /** Longest single rate-limit pacing wait. */
        const val RATE_LIMIT_PACING_MAX_STEP_MS: Long = 60_000L

        /**
         * Next pacing wait after a rate limit, honouring Retry-After (capped at [RATE_LIMIT_PACING_MAX_STEP_MS]), or null
         * once [RATE_LIMIT_PACING_BUDGET_MS] is spent. The last wait is cut to what is left of the budget.
         */
        internal fun rateLimitPaceMs(
            retryAfterHeader: String?,
            pacedSoFarMs: Long,
        ): Long? {
            val left = RATE_LIMIT_PACING_BUDGET_MS - pacedSoFarMs.coerceAtLeast(0L)
            if (left <= 0L) return null
            val wanted =
                com.suarez.coder.llm.RetryPolicy
                    .retryAfterMs(retryAfterHeader, RATE_LIMIT_PACING_MAX_STEP_MS)
                    ?: RATE_LIMIT_PACING_DEFAULT_MS
            return wanted.coerceIn(1_000L, RATE_LIMIT_PACING_MAX_STEP_MS).coerceAtMost(left)
        }

        internal fun resolveLlmRetryDelayMs(
            attemptIndex: Int,
            httpCode: Int?,
            retryAfterHeader: String?,
        ): Long {
            val base = LLM_RETRY_BACKOFF_MS.getOrElse(attemptIndex) { LLM_RETRY_BACKOFF_MS.last() }
            if (httpCode == 429) {
                com.suarez.coder.llm.RetryPolicy
                    .retryAfterMs(retryAfterHeader, LLM_RETRY_AFTER_CAP_MS)
                    ?.let { return it }
            }
            return base
        }

        internal fun isTransientLlmIoException(e: IOException): Boolean {
            if (Http.isTransientNetworkFailure(e)) return true
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth++ < 8) {
                if (cur is SocketTimeoutException ||
                    cur is ConnectException ||
                    cur is SocketException ||
                    cur is UnknownHostException ||
                    cur is EOFException ||
                    cur is InterruptedIOException ||
                    cur is ProtocolException ||
                    cur.javaClass.simpleName.contains("StreamReset", ignoreCase = true)
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        /**
         * Google's OpenAI-compatible chat endpoint rejects `thinking_level` (HTTP 400) and
         * rejects `reasoning_effort=minimal`. `minimal` / `none` / `off` become `low`.
         */
        fun gemini4OpenAiReasoningEffort(
            model: String,
            wireValue: String,
        ): String = GeminiClient.normalizeGemini4ThinkingLevel(model, wireValue).let { if (it == "minimal") "low" else it }

        /** Architect deep-reasoning waits 300s; every other role waits 180s. The 60s stream idle is too short. */
        fun nonStreamingLlmIdleMs(role: String): Long = if (role == "architect") 300_000L else 180_000L

        /**
         * Emits a lightweight `progress` keepalive on [intervalMs] while [block] runs.
         * The event carries `keepalive=true` so chat surfaces do not append a message.
         * The child is cancelled when [block] returns or throws.
         */
        suspend fun <T> awaitWithSseHeartbeat(
            intervalMs: Long,
            role: String,
            emit: ((String, JSONObject) -> Unit)?,
            block: suspend () -> T,
        ): T {
            if (emit == null || intervalMs <= 0L) return block()
            return coroutineScope {
                val beat =
                    launch {
                        val payload =
                            JSONObject()
                                .put("keepalive", true)
                                .put("role", role)
                                .put("message", LLM_HEARTBEAT_MESSAGE)
                        while (isActive) {
                            delay(intervalMs)
                            if (!isActive) break
                            try {
                                emit(LLM_HEARTBEAT_EVENT, payload)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                            }
                        }
                    }
                try {
                    block()
                } finally {
                    beat.cancel()
                }
            }
        }

        private const val WORKER_ID = "vps-worker-1"
        private val FILE_EDIT_TOOLS = setOf("patch_file", "write_file", "apply_patch", "delete_file")
        private val WRITE_TOOLS = setOf("write_file", "patch_file", "delete_file")
        private val READ_SEARCH_TOOLS = setOf("read_file", "rg_search")
        private val READ_ONLY_TOOLS =
            setOf(
                "read_file",
                "rg_search",
                "find_definition",
                "find_references",
                "codegraph_explore",
                "codegraph_callers",
                "codegraph_impact",
                "list_files",
                "git_inspect",
                "verify_web_ui",
                "finish",
                BatchReadTools.READ_FILES,
                BatchReadTools.GREP,
            )

        private val GRADLE_TASK_NOISE_REGEX =
            Regex(
                """^>?\s*Task\s+:?\S*\s+(?:UP-TO-DATE|SKIPPED|NO-SOURCE|FROM-CACHE)\b""",
                RegexOption.IGNORE_CASE,
            )

        /** Watchdog / Gradle hata özetinden `UP-TO-DATE` / `SKIPPED` gürültüsünü ayıklayıp kök nedeni çıkarır. */
        fun extractGradleRootCause(
            output: String,
            maxChars: Int = 200,
        ): String = ExecutionWatchdog.extractRootCauseLine(output, maxChars)

        /**
         * E2: the run_gradle text the model sees. Exit 0 keeps the head of the compressed output (2,000 chars). A non-zero
         * exit puts the compiler errors and failing assertions first (up to 1,500 chars), then the compressed head, in 4,000 chars.
         */
        internal fun gradleKeptOutput(
            exitCode: Int,
            compressedOutput: String,
            rawOutput: String,
        ): String {
            if (exitCode == 0) return compressedOutput.take(2_000)
            val errors = actionableGradleLines(rawOutput).joinToString("\n").take(1_500)
            return buildString {
                if (errors.isNotEmpty()) append(errors).append("\n")
                append(compressedOutput)
            }.take(4_000)
        }

        /**
         * Gradle failure fallback: up to 35 meaningful lines and 6,000 characters, preferring
         * AssertionError, FAILED, `e: ` and Exception while filtering out `UP-TO-DATE`/`SKIPPED` noise.
         */
        fun actionableGradleLines(
            output: String,
            limit: Int = 35,
            maxChars: Int = 6_000,
        ): List<String> {
            val cap = limit.coerceIn(1, 35)
            val allLines =
                output
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()
            if (allLines.isEmpty()) return emptyList()
            val lines = allLines.filterNot { GRADLE_TASK_NOISE_REGEX.containsMatchIn(it) }.ifEmpty { allLines }

            // Compiler diagnostics (`e: file:///...`) are the root cause, so they rank above test and exception lines.
            val compiler = lines.filter { ToolOutputBudget.isCompilerDiagnostic(it) }
            fun priority(line: String): Boolean =
                line.contains("AssertionError") ||
                    line.contains("FAILED") ||
                    line.contains("Exception") ||
                    line.contains("e: ") ||
                    line.trimStart().startsWith("e:")
            val ranked = lines.filter { it !in compiler && priority(it) }
            val secondary =
                lines.filter { line ->
                    line !in compiler && line !in ranked && (line.contains("error:", ignoreCase = true) || line.contains("FAILURE"))
                }
            val picked = (compiler + ranked + secondary).distinct()
            val chosen = (if (picked.isNotEmpty()) picked else lines).take(cap)
            val bounded = ArrayList<String>(chosen.size)
            var used = 0
            for (line in chosen) {
                val next = if (bounded.isEmpty()) line.length else line.length + 1
                if (used + next > maxChars) {
                    val room = (maxChars - used - if (bounded.isEmpty()) 0 else 1).coerceAtLeast(0)
                    if (room > 0) bounded += line.take(room)
                    break
                }
                bounded += line
                used += next
            }
            return bounded
        }

        /** True only when a write/patch/delete tool actually changed a file, judged from its result. */
        fun wroteFile(
            tool: String,
            path: String,
            output: String,
        ): Boolean = tool in WRITE_TOOLS && path.isNotBlank() && toolMayHaveModifiedFiles(tool, output)

        /** True when a tool call may have changed files in the worktree. */
        fun toolMayHaveModifiedFiles(
            tool: String,
            output: String,
        ): Boolean {
            if (output.startsWith("ARAÇ HATASI") || output.contains("\nENGELLENDİ") || output.startsWith("ENGELLENDİ")) {
                return false
            }
            return when (tool.trim()) {
                "write_file", "patch_file", "delete_file" -> !output.startsWith("ARAÇ HATASI")
                "apply_patch" -> output.startsWith("apply_patch OK")
                "run_shell" -> true
                else -> false
            }
        }

        /**
         * Drops read/search cache entries and arms the Gradle loop guard after a mutating tool.
         * `run_shell` clears the whole cache because the command can touch any path.
         */
        fun notePotentialFileMutation(
            tool: String,
            output: String,
            guard: GradleLoopGuard,
            path: String,
            clearReads: () -> Unit,
            invalidatePath: (String) -> Unit,
        ) {
            if (!toolMayHaveModifiedFiles(tool, output)) return
            if (tool.trim() == "run_shell") clearReads() else invalidatePath(path)
            // run_shell is also used for plain reads, so it does not bump the epoch. The next run_gradle compares
            // the workspace fingerprint instead, which catches a shell edit without re-arming on every `cat`/`grep`.
            if (tool.trim() != "run_shell") guard.onFilesChanged()
        }

        fun effectiveStaticPrefix(): String {
            val toolkit = VpsToolkitProbe.cachedSummary()
            return if (STATIC_PREFIX.contains("INSTALLED_TOOLKIT_SUMMARY")) {
                STATIC_PREFIX
            } else {
                STATIC_PREFIX + toolkit + "\n"
            }
        }

        private fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

        fun normalizeToolArgs(
            tool: String,
            args: JSONObject,
        ): String =
            when (tool.trim()) {
                "read_file" -> {
                    val p = normalizePath(args.optString("path"))
                    val s = args.optInt("start_line", -1).takeIf { it > 0 }?.toString() ?: ""
                    val e = args.optInt("end_line", -1).takeIf { it > 0 }?.toString() ?: ""
                    "path=$p|start=$s|end=$e"
                }

                "rg_search" -> {
                    val q = args.optString("query").trim()
                    val p = normalizePath(args.optString("path")).ifBlank { "." }
                    "query=$q|path=$p"
                }

                else -> {
                    args
                        .keys()
                        .asSequence()
                        .sorted()
                        .joinToString("|") { k -> "$k=${args.opt(k)}" }
                }
            }

        /**
         * Parses OpenAI/OpenRouter/Anthropic-shaped usage JSON including optional provider-reported USD cost.
         *
         * Prompt-cache accounting: OpenAI reports `prompt_tokens` with the cached part included, and Anthropic reports
         * `input_tokens` with `cache_read_input_tokens` and `cache_creation_input_tokens` counted outside it. For
         * Anthropic-shaped usage the total input is therefore `input_tokens + cache_read + cache_creation`. Only cache
         * reads count as cached tokens (KV-cache hits). Cache writes are input that some providers charge more for.
         */
        fun parseUsageJson(u: JSONObject?): Usage {
            if (u == null) return Usage()
            val openAiShaped = u.has("prompt_tokens")
            val anthropicCacheRead = u.optLong("cache_read_input_tokens", 0L).coerceAtLeast(0L)
            val anthropicCacheWrite = u.optLong("cache_creation_input_tokens", 0L).coerceAtLeast(0L)
            val reportedInput = u.optLong("prompt_tokens", u.optLong("input_tokens", 0L)).coerceAtLeast(0L)
            val input =
                if (openAiShaped) reportedInput else reportedInput + anthropicCacheRead + anthropicCacheWrite
            val output = u.optLong("completion_tokens", u.optLong("output_tokens", 0L)).coerceAtLeast(0L)
            val promptDetails = u.optJSONObject("prompt_tokens_details")
            val cached =
                (
                    promptDetails?.optLong("cached_tokens", -1L)?.takeIf { it >= 0L }
                        ?: u.optLong("prompt_cache_hit_tokens", -1L).takeIf { it >= 0L }
                        ?: u.optLong("cache_read_input_tokens", -1L).takeIf { it >= 0L }
                        ?: u.optLong("cached_tokens", 0L)
                ).coerceAtLeast(0L)
            val cacheWrite = promptDetails?.optLong("cache_write_tokens", 0L)?.takeIf { it > 0L } ?: anthropicCacheWrite
            val compDetails = u.optJSONObject("completion_tokens_details")
            val thoughts =
                (
                    compDetails?.optLong("reasoning_tokens", -1L)?.takeIf { it >= 0L }
                        ?: u.optLong("reasoning_tokens", 0L)
                ).coerceAtLeast(0L)
            val actualUsd = Usage.parseCostUsd(u)
            return Usage(input = input, output = output, cached = cached, thoughts = thoughts, actualUsd = actualUsd, cacheWrite = cacheWrite)
        }

        /** `aliyuncs.com` (Alibaba DashScope), NVIDIA NIM (`integrate.api.nvidia.com`), and AMD Token Lab (`api.tokenlab.amd.com`) have 0 marginal USD cost. */
        fun isZeroMarginalCostEndpoint(baseUrl: String): Boolean {
            val u = baseUrl.lowercase()
            return u.contains("aliyuncs.com") ||
                u.contains("integrate.api.nvidia.com") ||
                u.contains("api.tokenlab.amd.com") ||
                u.contains("tokenlab.amd.com")
        }

        /** Full zero-marginal-cost check including `nvidia_nim` / `amd_tokenlab` providers and `:free` / `qwen4-max` / `coarena` models. */
        fun isZeroMarginalCostEndpoint(
            baseUrl: String,
            model: String,
            provider: String = "",
        ): Boolean {
            if (isZeroMarginalCostEndpoint(baseUrl)) return true
            val p = provider.trim()
            if (p.equals("nvidia_nim", ignoreCase = true)) return true
            if (p.equals("amd_tokenlab", ignoreCase = true) || p.equals("amd-tokenlab", ignoreCase = true)) return true
            val m = model.trim()
            return m.endsWith(":free", ignoreCase = true) ||
                m.contains("qwen4-max", ignoreCase = true) ||
                m.contains("coarena", ignoreCase = true)
        }

        /** Paid endpoints stop at [maxBudgetUsd]. FREE_ONLY (`0`) and zero-marginal hosts never do. */
        fun shouldStopForBudget(
            baseUrl: String,
            spentUsd: Double,
            maxBudgetUsd: Double,
            model: String = "",
            provider: String = "",
        ): Boolean {
            if (maxBudgetUsd <= 0.0) return false
            if (isZeroMarginalCostEndpoint(baseUrl, model, provider)) return false
            return spentUsd >= maxBudgetUsd
        }

        private fun parseExitCode(output: String): Int? =
            Regex("""^exit=(-?\d+)\b""")
                .find(output)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()

        /** True while another red-CI repair push is still inside the cap (default 3, max 5). */
        fun shouldStartCiRepair(
            repairsAlreadyStarted: Int,
            maxCycles: Int,
        ): Boolean = repairsAlreadyStarted < maxCycles.coerceIn(0, VpsJobSpec.MAX_CI_REPAIR_CYCLES)

        /** True while another rebase conflict can be handed back to the worker (default 2). */
        fun shouldRetryRebase(
            attemptsUsed: Int,
            maxRetries: Int,
        ): Boolean = attemptsUsed < maxRetries.coerceIn(0, VpsJobSpec.MAX_REBASE_RETRIES)

        /** What to do when a rebase CONFLICT/ERROR cannot be handed back to the worker any more. */
        enum class RebaseExhaustedAction { RETRY, CONTINUE_WITHOUT_REBASE, STOP }

        /**
         * Retries first. Once they are used up, verified work is not thrown away: delivery continues on the branch
         * as it is (normal push). Unverified work stops as before.
         */
        fun rebaseExhaustedAction(
            retriesLeft: Boolean,
            verified: Boolean,
        ): RebaseExhaustedAction =
            when {
                retriesLeft -> RebaseExhaustedAction.RETRY
                verified -> RebaseExhaustedAction.CONTINUE_WITHOUT_REBASE
                else -> RebaseExhaustedAction.STOP
            }

        /**
         * Benchmark çalıştırma modu: Wheel DAG her zaman açıktır; NPU ipuçları veya ayrı bir Mimar
         * bağlaması varsa tam yığın DAG+NPU, aksi halde tek model. `COUNCIL` bu motorda üretilmez.
         */
        fun benchmarkExecutionMode(
            npuEnabled: Boolean,
            dagEnabled: Boolean,
            architectEnabled: Boolean,
        ): BenchmarkExecutionMode =
            if (dagEnabled && (npuEnabled || architectEnabled)) {
                BenchmarkExecutionMode.FULL_STACK_DAG_NPU
            } else {
                BenchmarkExecutionMode.SINGLE_MODEL
            }

        /**
         * Terminal olay türü + teslim edilen PR adresinden benchmark sonucu.
         * PR açıldıysa `PR_OPENED`; PR'siz temiz duruş (completed/hard_stop/cancelled) `HARD_STOP`;
         * beklenmeyen hata `FAILED`.
         */
        fun benchmarkOutcome(
            terminalType: String,
            prUrl: String?,
        ): BenchmarkOutcome {
            if (!prUrl.isNullOrBlank()) return BenchmarkOutcome.PR_OPENED
            val cleanStop = terminalType.trim().lowercase(Locale.ROOT) in CLEAN_STOP_TERMINAL_TYPES
            return if (cleanStop) BenchmarkOutcome.HARD_STOP else BenchmarkOutcome.FAILED
        }

        private const val MAX_LISTED_CHECKS = 6

        /** The closing words of a job, as clients get them. */
        private const val MAX_ANSWER_CHARS = 8_000

        /** How often a job that waits for CI looks for a message of the user. */
        private const val INBOX_POLL_MS = 500L
        private const val MAX_LISTED_FILES = 200
        private val CLEAN_STOP_TERMINAL_TYPES = setOf("completed", "done", "hard_stop", "cancelled", "canceled")

        /** Kısa `(süre · token · $maliyet)` altbilgisi: HARD_STOP/hata ve telemetri olaylarında gösterilir. */
        fun formatTelemetryFooter(
            elapsedMs: Long,
            inputTokens: Long,
            outputTokens: Long,
            cachedTokens: Long,
            estimatedUsd: Double,
        ): String {
            val elapsedSec = elapsedMs.coerceAtLeast(0L) / 1000L
            val dur = if (elapsedSec >= 60L) "${elapsedSec / 60L}dk ${elapsedSec % 60L}sn" else "${elapsedSec}sn"
            val tokIn = Pricing.formatTokens(inputTokens.coerceAtLeast(0L))
            val tokOut = Pricing.formatTokens(outputTokens.coerceAtLeast(0L))
            val tokenPart =
                if (cachedTokens > 0L && inputTokens > 0L) {
                    val cachePct = ((cachedTokens * 100L) / inputTokens).coerceIn(0L, 100L)
                    "$tokIn→$tokOut (%$cachePct)"
                } else {
                    "$tokIn→$tokOut"
                }
            val usdStr =
                when {
                    estimatedUsd <= 0.0 -> "0.00"
                    estimatedUsd < 0.01 -> String.format(Locale.US, "%.4f", estimatedUsd)
                    else -> String.format(Locale.US, "%.2f", estimatedUsd)
                }
            return "($dur · $tokenPart · \$$usdStr)"
        }

        /** Rol anahtarını Türkçe etikete çevirir; bilinmeyen roller olduğu gibi gösterilir. */
        fun turkishRoleLabel(role: String): String =
            when (role.trim().lowercase(Locale.ROOT)) {
                "planner" -> "Planlayıcı"
                "architect" -> "Mimar"
                "implementer", "worker", "agent" -> "Uygulayıcı"
                "critic", "verifier" -> "Eleştirmen"
                "swarm" -> "Sürü İşçisi"
                else -> role.trim().ifBlank { "Ajan" }
            }

        /**
         * Deterministik Türkçe model kullanım kırılımı satırları.
         * Örnek: `- Mimar · Kimi-K3.1-Pro: 3 çağrı · 42.1k→3.4k token (önbellek %65) · $0.12`
         */
        fun formatModelUsageBreakdown(entries: List<ModelUsageEntry>): String {
            if (entries.isEmpty()) return "- (bu koşuda model kullanımı kaydedilmedi)"
            val sorted =
                entries.sortedWith(
                    compareBy<ModelUsageEntry> { it.role.lowercase(Locale.ROOT) }.thenBy { it.model.lowercase(Locale.ROOT) },
                )
            return sorted.joinToString("\n") { e ->
                val usdStr =
                    when {
                        e.estimatedUsd <= 0.0 -> "0.00"
                        e.estimatedUsd < 0.01 -> String.format(Locale.US, "%.4f", e.estimatedUsd)
                        else -> String.format(Locale.US, "%.2f", e.estimatedUsd)
                    }
                "- ${turkishRoleLabel(e.role)} · ${e.model}: ${e.calls} çağrı · " +
                    "${Pricing.formatTokens(
                        e.inputTokens.coerceAtLeast(0L),
                    )}→${Pricing.formatTokens(e.outputTokens.coerceAtLeast(0L))} token " +
                    "(önbellek %${e.cachePct}) · \$$usdStr"
            }
        }

        /** `elapsedMs` değerini Türkçe süre etiketine çevirir (`36dk 38sn`, `45sn`, `1sa 5dk`). */
        fun formatElapsedTurkish(elapsedMs: Long): String {
            val totalSec = elapsedMs.coerceAtLeast(0L) / 1000L
            val hours = totalSec / 3600L
            val minutes = (totalSec % 3600L) / 60L
            val seconds = totalSec % 60L
            return when {
                hours > 0L -> "${hours}sa ${minutes}dk"
                minutes > 0L -> "${minutes}dk ${seconds}sn"
                else -> "${seconds}sn"
            }
        }

        /**
         * Sade Türkçe "Ne Yapıldı?" özeti: işçinin nihai sözleri + dokunulan dosya
         * kategorileri + Gradle sonucu + PR bağlantısı. Ham diff yalnızca yardımcı ayrıntıdır.
         */
        fun buildWhatWasDone(
            workerSummary: String,
            touchedFiles: List<String>,
            newFiles: List<String> = emptyList(),
            gradleSummary: String,
            prUrl: String?,
            readOnly: Boolean = false,
        ): String {
            val cleanSummary =
                DsmlToolCalls
                    .stripMarkup(workerSummary)
                    .trim()
                    .lines()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("\n")
                    .take(2_000)
            val testFiles = touchedFiles.filter { it.contains("/test/", ignoreCase = true) || it.contains("Test.kt") }
            val sourceFiles = touchedFiles - testFiles.toSet()
            val newSet = newFiles.toSet()
            val newSource = sourceFiles.filter { it in newSet }
            val updatedSource = sourceFiles.filter { it !in newSet }
            val newTests = testFiles.filter { it in newSet }
            val updatedTests = testFiles.filter { it !in newSet }

            fun fileLine(
                label: String,
                files: List<String>,
            ): String? =
                if (files.isEmpty()) {
                    null
                } else {
                    val preview = files.take(8).joinToString(", ")
                    val more = if (files.size > 8) " (+${files.size - 8} dosya daha)" else ""
                    "- $label (${files.size} dosya): $preview$more"
                }
            val lines = ArrayList<String>()
            lines += "## Ne Yapıldı"
            if (cleanSummary.isNotBlank()) {
                lines += cleanSummary
            } else if (readOnly) {
                lines += "Kod değiştirilmedi; salt-okunur inceleme yapıldı ve bulgular rapora yazıldı."
            } else if (touchedFiles.isNotEmpty()) {
                lines += "Kodda değişiklik yapıldı ve doğrulama adımları tamamlandı."
            } else {
                lines += "Bu koşuda dosyaya dokunulmadı; görev mevcut durum incelenerek tamamlandı."
            }
            fileLine("Yeni eklenen kaynak dosyaları", newSource)?.let { lines += it }
            fileLine("Güncellenen kaynak dosyaları", updatedSource)?.let { lines += it }
            fileLine("Yeni eklenen test dosyaları", newTests)?.let { lines += it }
            fileLine("Güncellenen test dosyaları", updatedTests)?.let { lines += it }
            if (gradleSummary.isNotBlank()) lines += "- Doğrulama: ${gradleSummary.trim().take(300)}"
            if (!prUrl.isNullOrBlank()) lines += "- Açılan PR: $prUrl"
            return lines.joinToString("\n")
        }

        /** Görev tamamlandığında `completed` özetine eklenen tek satırlık Wheel v4 telemetrisi. */
        fun formatCompletionTelemetry(
            innerModel: String,
            innerTurns: Int,
            outerModel: String,
            outerTurns: Int,
            failureChords: Int,
            elapsedMs: Long,
            inputTokens: Long,
            outputTokens: Long,
            cachedTokens: Long,
            estimatedUsd: Double,
        ): String {
            val elapsedSec = elapsedMs.coerceAtLeast(0L) / 1000L
            val dur = if (elapsedSec >= 60L) "${elapsedSec / 60L}dk ${elapsedSec % 60L}sn" else "${elapsedSec}sn"
            val cachePct = if (inputTokens > 0L) ((cachedTokens * 100L) / inputTokens).coerceIn(0L, 100L) else 0L
            val usdStr =
                when {
                    estimatedUsd <= 0.0 -> "0.00"
                    estimatedUsd < 0.01 -> String.format(Locale.US, "%.4f", estimatedUsd)
                    else -> String.format(Locale.US, "%.2f", estimatedUsd)
                }
            return "Wheel v4 (Kotlin :core) · Ic:$innerModel($innerTurns) Dis:$outerModel($outerTurns) Chord:$failureChords · " +
                "Sure: $dur · Token: ${Pricing.formatTokens(inputTokens)}->${Pricing.formatTokens(outputTokens)} " +
                "(onbellek %$cachePct) · Tahmini: \$$usdStr"
        }

        /** Converse models and Claude have an address of their own; every other binding uses the chat-completions one. */
        fun endpointUrl(b: VpsModelBinding): String =
            when {
                BedrockConverseClient.isConverseBinding(b.provider, b.model, b.baseUrl) -> BedrockConverseClient.converseUrl(b.baseUrl, b.model)
                ClaudeMessagesClient.serves(b.baseUrl, b.model) -> ClaudeMessagesClient.url(b.baseUrl, b.model)
                else -> resolveChatCompletionsUrl(b.baseUrl)
            }

        /**
         * LLM sohbet tamamlama uç noktasını çözümler.
         * Gemini OpenAI-uyumlu uç nokta (`generativelanguage.googleapis.com`) için doğrudan
         * `/v1beta/openai/chat/completions` adresini döndürür (HTTP 404 düzeltmesi).
         */
        fun resolveChatCompletionsUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
                return GEMINI_OPENAI_CHAT_URL
            }
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

        /** Azure AI Foundry / Azure OpenAI uç noktaları için `api-key` başlığını korur. */
        fun isAzureEndpoint(
            baseUrl: String,
            provider: String = "",
        ): Boolean {
            val u = baseUrl.lowercase()
            val p = provider.trim().lowercase()
            return u.contains("azure.com") || u.contains("services.ai.azure.com") || p == "azure_ai" || p == "azure"
        }

        /**
         * İşçi sistem bağlamı: paylaşımlı önek + (varsa) NPU semantik ipuçları + işçi protokolü.
         * İpuçları yoksa eski istemcilerle bayt bazında aynı çıktı üretilir.
         */
        fun composeWorkerSystemContent(
            renderedSharedPrefix: String,
            npuHintsBlock: String,
            toolkitSummary: String = VpsToolkitProbe.cachedSummary(),
        ): String {
            val prefix =
                if (renderedSharedPrefix.contains("INSTALLED_TOOLKIT_SUMMARY") || toolkitSummary.isBlank()) {
                    renderedSharedPrefix
                } else {
                    renderedSharedPrefix + "\n" + toolkitSummary.trimEnd() + "\n"
                }
            return if (npuHintsBlock.isBlank()) {
                prefix + WORKER_PROTOCOL
            } else {
                prefix + "\n\n" + npuHintsBlock.trimEnd() + "\n" + WORKER_PROTOCOL
            }
        }

        /** Gradle çıktısından başarısız test adlarını çıkarır (dışsal sinyal). */
        fun parseFailingTests(output: String): List<String> =
            Regex("(?m)^\\s*([\\w.$]+(?:\\.[\\w$]+)+)\\s*>\\s*[^\\n]*FAILED")
                .findAll(output)
                .map { it.groupValues[1] }
                .distinct()
                .toList()

        /** Gradle çıktısından hata sayısını çıkarır; bulunamazsa null (bilinmiyor). */
        fun parseErrorCount(output: String): Int? {
            Regex("(\\d+)\\s+tests?\\s+completed,\\s+(\\d+)\\s+failed", RegexOption.IGNORE_CASE)
                .find(output)
                ?.let { return it.groupValues[2].toIntOrNull() }
            Regex("(?i)(\\d+)\\s+errors?\\b").find(output)?.let { return it.groupValues[1].toIntOrNull() }
            val failedLines = output.lineSequence().count { it.contains("FAILED") || it.trimStart().startsWith("e: ") }
            return failedLines.takeIf { it > 0 }
        }

        fun formatShellPreview(
            rawCommand: String,
            maxChars: Int = RUN_SHELL_PREVIEW_MAX_CHARS,
        ): String {
            val redacted = VpsLocalTools.redactInlineEnvSecrets(VpsLocalTools.redactShellOutput(rawCommand))
            val collapsed = redacted.replace(Regex("\\s+"), " ").trim()
            if (collapsed.isBlank()) return ""
            if (collapsed.length <= maxChars) return collapsed
            val cap = (maxChars - 1).coerceAtLeast(1)
            return collapsed.take(cap).trimEnd() + "…"
        }

        /** SSE `tool` olayları için kısa, insan-okunur başlık üretir. */
        fun formatToolMessage(
            step: Int,
            tool: String,
            path: String = "",
        ): String {
            val name = tool.trim().ifBlank { "tool" }
            val target =
                if (name == "run_shell") {
                    formatShellPreview(path)
                } else {
                    path.trim().substringAfterLast('/').take(60)
                }
            return if (target.isNotBlank()) "Adım $step · $name($target)" else "Adım $step · $name"
        }

        private fun toolDef(
            name: String,
            description: String,
            props: JSONObject,
            required: List<String>,
        ): JSONObject =
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", props)
                                .put("required", JSONArray(required)),
                        ),
                )

        private val WORKER_TOOLS: JSONArray =
            JSONArray()
                .put(
                    toolDef(
                        "finish",
                        "İş tamamlandığında kısa bir özetle doğrulama ve teslimatı başlatır.",
                        JSONObject().put("summary", JSONObject().put("type", "string").put("maxLength", 500)),
                        listOf("summary"),
                    ),
                ).put(
                    toolDef(
                        "read_file",
                        "Dosyayı satır numaralarıyla okur. path worktree köküne göreli (src/A.kt).",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("start_line", JSONObject().put("type", "integer"))
                            .put("end_line", JSONObject().put("type", "integer")),
                        listOf("path"),
                    ),
                ).put(
                    toolDef(
                        "rg_search",
                        "Worktree'de regex arar; dosya:satır döner, en fazla 200 eşleşme. path ile kapsamı daraltır.",
                        JSONObject()
                            .put("query", JSONObject().put("type", "string"))
                            .put("path", JSONObject().put("type", "string")),
                        listOf("query"),
                    ),
                ).put(
                    toolDef(
                        "find_definition",
                        "Symbol definition at path:line (line 1-based, character 0-based) via live LSP. If LSP is down, use rg_search.",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("line", JSONObject().put("type", "integer"))
                            .put("character", JSONObject().put("type", "integer")),
                        listOf("path", "line"),
                    ),
                ).put(
                    toolDef(
                        "find_references",
                        "Usages of the symbol at path:line (line 1-based, character 0-based) via live LSP, declaration excluded, max 200. If LSP is down, use rg_search.",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("line", JSONObject().put("type", "integer"))
                            .put("character", JSONObject().put("type", "integer")),
                        listOf("path", "line"),
                    ),
                ).put(
                    toolDef(
                        "patch_file",
                        "Tercih edilen düzenleme aracı. path worktree köküne göreli. old_block dosyada tam 1 kez geçmeli; " +
                            "birebir kopyala (girinti dahil). Eşleşmezse en yakın satırlar döner.",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("old_block", JSONObject().put("type", "string"))
                            .put("new_block", JSONObject().put("type", "string")),
                        listOf("path", "old_block", "new_block"),
                    ),
                ).put(
                    toolDef(
                        "write_file",
                        "Dosyayı oluşturur ya da tamamen yazar. Mevcut dosyada küçük değişiklik için patch_file kullan.",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("content", JSONObject().put("type", "string"))
                            .put("allow_destructive_shrink", JSONObject().put("type", "boolean")),
                        listOf("path", "content"),
                    ),
                ).put(
                    toolDef(
                        "delete_file",
                        "Worktree'deki bir dosyayı siler (dizin değil).",
                        JSONObject().put("path", JSONObject().put("type", "string")),
                        listOf("path"),
                    ),
                ).put(
                    toolDef(
                        "run_gradle",
                        "Gradle görevini çalıştırır. Ara turda tests ile tek sınıf filtrelenebilir; başarısız testler JUnit raporundan listelenir.",
                        JSONObject()
                            .put("task", JSONObject().put("type", "string"))
                            .put("tests", JSONObject().put("type", "string")),
                        emptyList(),
                    ),
                ).put(
                    toolDef(
                        "run_shell",
                        "Worktree kökünde bash -lc çalıştırır (cd gerekmez). Yasak: rm -rf /, sudo, systemctl, main/master push, sır dosyaları. Çıktı kırpılır.",
                        JSONObject()
                            .put("command", JSONObject().put("type", "string"))
                            .put("timeout_sec", JSONObject().put("type", "integer")),
                        listOf("command"),
                    ),
                ).put(
                    toolDef(
                        "list_files",
                        "Worktree dizinini veya glob'u listeler (.git, build, .gradle, node_modules hariç).",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put("glob", JSONObject().put("type", "string"))
                            .put("max_results", JSONObject().put("type", "integer")),
                        emptyList(),
                    ),
                ).put(
                    toolDef(
                        "apply_patch",
                        "Tek dosyada birden çok old_block/new_block hunk'ını uygular; biri eşleşmezse hiçbiri yazılmaz.",
                        JSONObject()
                            .put("path", JSONObject().put("type", "string"))
                            .put(
                                "patches",
                                JSONObject()
                                    .put("type", "array")
                                    .put(
                                        "items",
                                        JSONObject()
                                            .put("type", "object")
                                            .put(
                                                "properties",
                                                JSONObject()
                                                    .put("old_block", JSONObject().put("type", "string"))
                                                    .put("new_block", JSONObject().put("type", "string")),
                                            ),
                                    ),
                            ),
                        listOf("path", "patches"),
                    ),
                ).put(
                    toolDef(
                        "web_search",
                        "DuckDuckGo üzerinden API anahtarsız web araması yapar; başlık, URL ve snippet döner.",
                        JSONObject()
                            .put("query", JSONObject().put("type", "string"))
                            .put("max_results", JSONObject().put("type", "integer")),
                        listOf("query"),
                    ),
                ).put(
                    toolDef(
                        "web_fetch",
                        "URL'i indirip düz metne çevirir. Yalnızca http/https; özel ağ hedefleri SSRF nedeniyle engellenir.",
                        JSONObject()
                            .put("url", JSONObject().put("type", "string"))
                            .put("max_chars", JSONObject().put("type", "integer")),
                        listOf("url"),
                    ),
                ).put(
                    toolDef(
                        "git_inspect",
                        "Commit öncesi self-review: status, diff, log veya show_stat.",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put(
                                        "type",
                                        "string",
                                    ).put(
                                        "enum",
                                        JSONArray()
                                            .put("status")
                                            .put("diff")
                                            .put("log")
                                            .put("show_stat"),
                                    ),
                            ).put("target", JSONObject().put("type", "string")),
                        listOf("action"),
                    ),
                ).put(
                    toolDef(
                        "verify_web_ui",
                        "Headless Chromium ile worktree HTML dosyasını veya localhost adresini açar; JS/sayfa hatalarını, HTTP>=400 ve " +
                            "yatay taşmayı toplar. Dış ağ yasak.",
                        JSONObject()
                            .put("target", JSONObject().put("type", "string"))
                            .put("wait_ms", JSONObject().put("type", "integer"))
                            .put("capture_ocr", JSONObject().put("type", "boolean")),
                        listOf("target"),
                    ),
                ).put(
                    toolDef(
                        BatchReadTools.READ_FILES,
                        "Birden çok dosyayı (en fazla ${BatchReadTools.MAX_FILES_PER_CALL}) tek çağrıda okur. Her öğe " +
                            "path, start_line, end_line alabilir. Dosya başına satır sınırı uygulanır " +
                            "(varsayılan ${BatchReadTools.DEFAULT_LINES_PER_FILE}); kesilen dosya için devam satırı yazılır. " +
                            "Bir dosyanın hatası diğerlerini etkilemez.",
                        BatchReadTools.readFilesSchemaProperties(),
                        listOf("files"),
                    ),
                ).put(
                    toolDef(
                        BatchReadTools.GREP,
                        "Birden çok metin/regex aramasını (en fazla ${BatchReadTools.MAX_QUERIES_PER_CALL}) tek çağrıda yapar. " +
                            "Sorgu başına eşleşme sınırı uygulanır; path ile kapsam daraltılabilir.",
                        BatchReadTools.grepSchemaProperties(),
                        listOf("queries"),
                    ),
                )

        /** The codegraph_* tools. Listed only when the codegraph binary is installed, so the schema stays smaller without it. */
        private val CODEGRAPH_TOOLS: List<JSONObject> =
            listOf(
                toolDef(
                    "codegraph_explore",
                    "Code-graph search: relevant source and call paths for a query. Unavailable: rg_search.",
                    JSONObject().put("query", JSONObject().put("type", "string")),
                    listOf("query"),
                ),
                toolDef(
                    "codegraph_callers",
                    "Callers of a symbol from the code-graph index (max 30). Unavailable: rg_search.",
                    JSONObject().put("symbol", JSONObject().put("type", "string")),
                    listOf("symbol"),
                ),
                toolDef(
                    "codegraph_impact",
                    "Symbols affected by changing a symbol, 2 hops, from the code-graph index. Unavailable: rg_search.",
                    JSONObject().put("symbol", JSONObject().put("type", "string")),
                    listOf("symbol"),
                ),
            )

        internal fun workerToolDefinitions(
            readOnly: Boolean,
            envProvider: (String) -> String? = System::getenv,
        ): JSONArray {
            // Tool şemaları ada göre alfabetik sıralanır (KV-cache öneki kayan tool sırasından bozulmaz).
            // P28: opt-in araçlar yalnızca kendi bayrakları açıkken eklenir (kapalıyken şema değişmez).
            val base = (0 until WORKER_TOOLS.length()).mapNotNull { WORKER_TOOLS.optJSONObject(it) }
            val filtered =
                (base + OptInWorkerTools.schemas(envProvider) + codeGraphSchemas(envProvider))
                    .filter { definition ->
                        val name = definition.optJSONObject("function")?.optString("name").orEmpty()
                        !readOnly || name in READ_ONLY_TOOLS
                    }.sortedBy { it.optJSONObject("function")?.optString("name").orEmpty() }
            return JSONArray().apply { filtered.forEach { put(JSONObject(it.toString())) } }
        }

        /** The codegraph_* schemas when the binary resolves, else none. */
        internal fun codeGraphSchemas(
            envProvider: (String) -> String?,
            onPath: (String) -> Boolean = VpsToolkitProbe::onPath,
        ): List<JSONObject> =
            if (com.suarez.coder.vps.codegraph.CodeGraphCli.resolveBinary(envProvider, onPath) != null) CODEGRAPH_TOOLS else emptyList()

        /** :vps-runner'ın kendi sabit öneki; :app AgentPrompts.kt'ye dokunmaz. */
        const val STATIC_PREFIX =
            "Sen Tessera VPS Wheel v3 koşucususun. İzole git worktree içinde çalışırsın; " +
                "main dalına asla dokunmazsın, allowAutoMerge=false sabittir. Sır/token üretmez veya loglamazsın.\n"

        private const val PLAN_PROTOCOL =
            "\n[GÖREV] Kısa, uygulanabilir bir mühendislik planı çıkar (dosya listesi + kabul ölçütleri). Düz metin yanıtla.\n" +
                "Düzenlemeleri repo anlık görüntüsü/sembol haritasına dayanarak path/to/File.ext:line ile sabitle; yeni dosyalar için NEW: path/to/File.ext yaz.\n"

        private const val ARCHITECT_PROTOCOL =
            "\n[GÖREV] Kilitli Mimar olarak kök nedeni analiz et ve işçiye tek turluk cerrahi düzeltme talimatı ver. Düz metin yanıtla.\n"

        private const val WORKER_PROTOCOL =
            "\n[PROTOKOL] Araçları OpenAI function/tool_calls veya tek JSON nesnesiyle çağır:\n" +
                "{\"summary\":\"...\",\"done\":false,\"actions\":[{\"tool\":\"write_file\",\"path\":\"...\",\"content\":\"...\"}," +
                "{\"tool\":\"patch_file\",\"path\":\"...\",\"old_block\":\"...\",\"new_block\":\"...\"}," +
                "{\"tool\":\"delete_file\",\"path\":\"...\"},{\"tool\":\"read_file\",\"path\":\"...\"}," +
                "{\"tool\":\"rg_search\",\"query\":\"...\"},{\"tool\":\"run_gradle\",\"task\":\"testDebugUnitTest\"}," +
                "{\"tool\":\"run_shell\",\"command\":\"git diff --stat\",\"timeout_sec\":60}," +
                "{\"tool\":\"list_files\",\"path\":\".\",\"glob\":\"**/*.kt\"}," +
                "{\"tool\":\"apply_patch\",\"path\":\"...\",\"patches\":[{\"old_block\":\"...\",\"new_block\":\"...\"}]}," +
                "{\"tool\":\"git_inspect\",\"action\":\"show_stat\"}," +
                "{\"tool\":\"verify_web_ui\",\"target\":\"index.html\",\"wait_ms\":1500,\"capture_ocr\":false}," +
                "{\"tool\":\"finish\",\"summary\":\"Kısa sonuç\"}]}\n" +
                "Draft PR öncesi git_inspect ile tam diff'i gözden geçir. " +
                "Yerel HTML veya http://127.0.0.1 / http://localhost için verify_web_ui kullan; dış URL yasaktır. " +
                "Push öncesi Gitleaks ve (workflow değiştiyse) Actionlint kapısı çalışır; sızıntı push'u engeller. " +
                "İstenen değişiklik repoda zaten varsa dosyalara dokunma (ad, biçim veya yorum değişikliği de yapma); " +
                "görevde adı geçen testleri çalıştır ve finish özetinde nerede olduğunu yaz. " +
                "Bağlam toplarken birden çok dosyayı tek turda okumak için batch_read_files (files: en fazla 10 öğe), " +
                "birden çok aramayı tek turda yapmak için batch_grep (queries: en fazla 8 sorgu) kullan. " +
                "Kesilen çıktıda verilen start_line ile devam et.\n" +
                "Tüm değişiklikler bittiğinde finish aracını kısa summary ile çağır; Kör Denetçi doğrulamayı koşacak. " +
                "Boş diff yalnızca görevde adı geçen testler geçtiyse doğrulanabilir; boş diff ile düz metin tamamlandı sinyali değildir.\n"

        /**
         * Kapı bulgusunu işçiye veren kullanıcı mesajı. Şablon sabittir; bulgu metni redakte edilir.
         * Sistem önekine eklenmez (KV-cache prefix değişmez).
         */
        fun securityGateFeedback(findings: String): String {
            val safe = VpsLocalTools.redactShellOutput(findings).take(4_000)
            return "PRE-PR SECURITY & LINT GATE push'u engelledi. Sızıntıyı veya workflow sözdizimini düzelt ve done=true yap. " +
                "Ham sır yazılmaz; secret=***REDACTED***. allowAutoMerge=false.\n$safe"
        }
    }
}

internal class TurnChangedPaths(private val load: () -> List<String>) {
    private var paths: List<String>? = null

    fun get(): List<String> = paths ?: load().also { paths = it }

    fun invalidate() {
        paths = null
    }

    fun afterTool(name: String) {
        if (name.trim() in MUTATING_TOOLS) {
            invalidate()
        }
    }

    private companion object {
        val MUTATING_TOOLS = setOf("write_file", "patch_file", "apply_patch", "delete_file", "run_shell", "run_gradle")
    }
}

/**
 * A plan in which every subtask waits for the previous one has no parallel wave, so splitting it only adds
 * worktrees, merges and a separate turn budget per step. Field data: in both such runs the last link (usually
 * "write the tests") used its whole 28-turn budget without the context of the earlier link and the job fell back
 * to a single branch anyway. Such plans go straight to the single-branch worker.
 */
internal fun serialChainReason(dagJson: String): String? {
    val plan =
        com.suarez.coder.swarm.SwarmDagPlan
            .fromJsonOrNull(dagJson) ?: return null
    if (plan.subtasks.size < 2) return null
    val waves = plan.topologicalWaves()
    if (waves.isEmpty() || waves.any { it.size > 1 }) return null
    return "Plan tamamen sıralı (${waves.joinToString(" → ") { w -> w.first().id }}); paralel kazanç yok, tek dalda sürdürülüyor."
}
