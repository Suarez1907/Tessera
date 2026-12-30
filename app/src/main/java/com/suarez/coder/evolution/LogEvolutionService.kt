package com.suarez.coder.evolution

import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.science.ChampionArchive
import com.suarez.coder.evolution.science.EvolutionCurve
import com.suarez.coder.evolution.science.EvolutionRound
import com.suarez.coder.evolution.science.EvolvableConfig
import com.suarez.coder.evolution.science.ReplayScenario
import com.suarez.coder.evolution.science.ReplayScenarioPool
import com.suarez.coder.evolution.science.ScenarioExecutor
import com.suarez.coder.evolution.science.ScenarioRun
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.tools.GitHub
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.random.Random

/**
 * Self-improvement tied to real work (the "logarithmic evolution" design):
 *  - every finished real VPS task becomes a frozen, re-runnable scenario (repo + base commit + request + verify);
 *  - a round mutates the champion configuration on the current axis and replays a stratified sample of scenarios on
 *    the VPS in evaluation mode (no push, no PR), twice each, for both configurations;
 *  - a candidate replaces the champion only when it is better beyond noise and not worse on fresh held-out tasks;
 *  - every round adds one point to the curve; axes open one by one when the open ones plateau;
 *  - after an acceptance the next 20 real tasks are watched and a regression restores the previous champion.
 * Nothing here is simulated: without a VPS no round runs.
 */
class LogEvolutionService(
    private val dir: File,
    private val settings: Settings,
    private val clientFactory: (String) -> PersistentVpsRunnerClient = { url -> PersistentVpsRunnerClient(baseUrl = url, token = settings.sandboxToken) },
) {
    val pool = ReplayScenarioPool(File(dir, "replay_pool.json"))
    val archive = ChampionArchive(File(dir, "champion_archive.json"))
    val curve = EvolutionCurve(File(dir, "evolution_curve.jsonl"))
    val ledger = com.suarez.coder.evolution.science.CapabilityLedger(File(dir, "capability_ledger.json"))
    val frozen = com.suarez.coder.evolution.science.FrozenBenchmark(File(dir, "frozen_set.json"))
    private val configFile = File(dir, CONFIG_FILE)
    private val realTasksFile = File(dir, "real_task_outcomes.json")

    /** The configuration the agent should use now. */
    fun currentConfig(): EvolvableConfig = EvolvableConfig.load(configFile)

    fun vpsReady(): Boolean = settings.sandboxUrl.isNotBlank() && settings.sandboxToken.isNotBlank()

    /** Success rate of the last real tasks (for the regression watch baseline). */
    fun recentRealSuccess(): Double {
        val a = runCatching { JSONArray(realTasksFile.readText()) }.getOrNull() ?: return 0.0
        val list = (0 until a.length()).map { a.optBoolean(it) }.takeLast(ChampionArchive.WATCH_TASKS)
        return if (list.isEmpty()) 0.0 else list.count { it }.toDouble() / list.size
    }

    /**
     * A real task ended. Records its outcome for the regression watch (restoring the previous champion if the
     * current one made real work worse) and, for a green task with a PR, freezes it as a replay scenario.
     */
    suspend fun onRealTaskFinished(gh: GitHub, repo: String, prompt: String, prNumber: Int, green: Boolean, taskId: String): String? {
        val outcomes = (runCatching { JSONArray(realTasksFile.readText()) }.getOrNull() ?: JSONArray()).put(green)
        val trimmed = JSONArray((0 until outcomes.length()).map { outcomes.optBoolean(it) }.takeLast(200))
        dir.mkdirs(); realTasksFile.writeText(trimmed.toString())
        var note: String? = null
        archive.recordRealTask(green)?.let { fallback ->
            fallback.save(configFile)
            note = "Evrim: son şampiyon gerçek görevlerde geriledi; önceki yapılandırmaya (${fallback.id.ifBlank { "varsayılan" }}) dönüldü."
        }
        if (green && prNumber > 0 && repo.isNotBlank() && prompt.isNotBlank()) {
            runCatching { captureScenario(gh, repo, prompt, prNumber, taskId) }
        }
        return note
    }

    /** PR base commit + changed files → a scenario. The verify command follows the repository's build system. */
    internal suspend fun captureScenario(gh: GitHub, repo: String, prompt: String, prNumber: Int, taskId: String): Boolean {
        val pr = JSONObject(gh.raw("GET", "/repos/$repo/pulls/$prNumber", null).substringAfter('\n'))
        val baseSha = pr.optJSONObject("base")?.optString("sha").orEmpty()
        val files = runCatching { gh.pullRequestFiles(repo, prNumber) }.getOrDefault(emptyList())
        if (baseSha.isBlank() || files.isEmpty()) return false
        val tree = runCatching { gh.raw("GET", "/repos/$repo/contents/?ref=$baseSha", null) }.getOrDefault("")
        val verify = verifyCommandFor(tree, files)
        val s = ReplayScenario(
            id = "rs-" + ReplayScenario.sha256("$repo#$prNumber").take(16),
            repo = repo, baseSha = baseSha, prompt = prompt.take(4_000), targetFiles = files.take(40), verifyCommand = verify,
            category = ReplayScenario.classify(prompt, files), difficulty = ReplayScenario.difficultyOf(files.size, 0),
            sourceTaskId = taskId,
        )
        return pool.add(s)
    }

    private val spendFile = File(dir, "log_evo_spend.json")

    private fun today(): String = java.time.LocalDate.now().toString()

    fun spentToday(): Double = runCatching {
        JSONObject(spendFile.readText()).takeIf { it.optString("day") == today() }?.optDouble("usd") ?: 0.0
    }.getOrDefault(0.0)

    private fun addSpend(usd: Double) {
        dir.mkdirs(); spendFile.writeText(JSONObject().put("day", today()).put("usd", spentToday() + usd).toString())
    }

    /** Average cost of one replay so far (from the curve), or a cautious default before the first round. */
    fun estimatedRunCostUsd(): Double = curve.points().takeLast(10).map { it.avgCostUsd }.filter { it > 0 }.average().takeIf { !it.isNaN() } ?: DEFAULT_RUN_COST_USD

    /** Cost of the smallest meaningful round: 2 configurations × 2 repeats × (8 selection + 4 held-out) replays. */
    fun minRoundCostUsd(): Double = 2 * EvolutionRound.REPEATS * 12 * estimatedRunCostUsd()

    /** One measured round (see [EvolutionRound]); returns a human-readable summary. */
    suspend fun runRound(): String {
        if (!vpsReady()) return "Evrim turu için VPS gerekli (Ayarlar > Çalıştırma): gerçek ölçüm olmadan tur yapılmaz."
        val left = settings.logEvoDailyBudgetUsd - spentToday()
        val perRun = estimatedRunCostUsd()
        if (left < minRoundCostUsd()) {
            return "Bütçe yetersiz: bir tur en az ≈ ${"%.2f".format(minRoundCostUsd())} $ (tekrar başı ≈ ${"%.3f".format(perRun)} $). " +
                "Günlük ölçülen evrim bütçesi: ${"%.2f".format(settings.logEvoDailyBudgetUsd)} $, bugün kalan ${"%.2f".format(left.coerceAtLeast(0.0))} $."
        }
        // Sample as large as the budget allows: 2 configurations × 2 repeats per scenario, 2/3 selection, 1/3 held-out.
        val scenarios = (left / (2 * EvolutionRound.REPEATS * perRun)).toInt().coerceIn(12, 54)
        val round = EvolutionRound(pool, archive, curve, VpsReplayExecutor(), Random(System.nanoTime()), ::choicesFor,
            compounding = settings.logEvoCompounding, ledger = if (settings.logEvoCompounding) ledger else null, frozen = frozen)
        val out = round.run(recentRealSuccess(), maxUsd = left, sampleSize = scenarios * 2 / 3)
        addSpend(out.spentUsd)
        if (out.accepted) out.candidate?.save(configFile)
        return if (!out.ran) out.reason else
            "Tur ${out.point?.round} · eksen ${out.point?.axis}: " + (if (out.accepted) "KABUL" else "red") + " · ${out.reason} · harcanan ${"%.3f".format(out.spentUsd)} $"
    }

    /** How many rounds today's budget and the recent return per dollar allow (compounding mode). */
    fun compoundingPlan(): com.suarez.coder.evolution.science.CompoundingBudget.Plan =
        com.suarez.coder.evolution.science.CompoundingBudget.plan(curve.points(), settings.logEvoDailyBudgetUsd, spentToday(), minRoundCostUsd())

    fun compoundingFit(): com.suarez.coder.evolution.science.ExponentialFit.Fit =
        com.suarez.coder.evolution.science.ExponentialFit.ofEfficiency(frozen.points())

    /** Model choices for axis 2: models in the user's catalog that have a key. */
    private fun choicesFor(p: EvolvableConfig.Param): List<String> =
        if (p.type != EvolvableConfig.Type.CHOICE) p.choices
        else settings.modelCatalog.mapNotNull { ModelRef.parse(it) }.filter { settings.keyFor(it.provider).isNotBlank() }.map { it.key }.distinct().take(8)

    /** Replays a scenario on the VPS in evaluation mode with the configuration's models. */
    inner class VpsReplayExecutor : ScenarioExecutor {
        override suspend fun run(scenario: ReplayScenario, config: EvolvableConfig, attempt: Int): ScenarioRun? {
            val client = clientFactory(settings.sandboxUrl)
            val editor = config.choice("model.editor").takeIf { it.isNotBlank() }?.let { ModelRef.parse(it) }
            val architect = config.choice("model.architect").takeIf { it.isNotBlank() }
            val req = PersistentVpsRunnerClient.CreateJobRequest(
                repo = scenario.repo,
                baseBranch = "main",
                prompt = scenario.prompt,
                modelBindings = PersistentVpsRunnerClient.collectModelBindings(settings, editor),
                redLines = PersistentVpsRunnerClient.RedLines(
                    allowAutoMerge = false, blockMain = true,
                    lockedArchitectModel = architect ?: PersistentVpsRunnerClient.resolveLockedArchitectModel(settings, editor),
                ),
                newBranch = "evo-eval/${scenario.id.take(20)}-$attempt-${System.currentTimeMillis() % 100_000}",
                autoRebase = false, waitForCi = false, enableCriticReview = true, maxBudgetUsd = 0.5,
                parallelSwarmEnabled = config.int("swarm.maxBranches") > 2 && scenario.difficulty >= 3,
                swarmMaxBranches = config.int("swarm.maxBranches"),
                evalOnly = true, evalBaseSha = scenario.baseSha, evalVerifyCommand = scenario.verifyCommand,
                spinBreakerEnforce = config.bool("vps.spinBreakerEnforce"),
                spinBreakerThreshold = config.int("vps.spinBreakerThreshold"),
                l1RecentTurns = config.int("vps.l1RecentTurns"),
                // Every measured value as a job field, so the replay runs exactly this candidate.
                tuning = EvolvableConfig.runnerFields(config),
                githubToken = settings.githubToken,
            )
            val job = runCatching { client.createJob(req) }.getOrNull() ?: return null
            var passed: Boolean? = null
            var steps = 0
            val terminal = runCatching {
                client.streamEvents(job.jobId, onEvent = { e ->
                    val t = e.type.lowercase()
                    if (t == "eval_result") passed = e.json?.optBoolean("passed")
                    if (t.contains("step") || t.contains("turn") || t == "tool") steps++
                })
            }.getOrNull()
            val cost = terminal?.telemetry?.estimatedUsd ?: 0.0
            // A job that crashed before verifying is a failed run of this configuration, not "no data".
            val ok = passed ?: false
            return ScenarioRun(scenario.id, ok == scenario.expectPass, cost, steps)
        }
    }

    companion object {
        const val CONFIG_FILE = "evolvable_config.json"
        const val DEFAULT_RUN_COST_USD = 0.03

        /** The build system's test command, offline first (the worktree has a warm Gradle cache on the VPS). */
        fun verifyCommandFor(rootListing: String, files: List<String>): String {
            val root = rootListing.lowercase()
            return when {
                "gradlew" in root -> {
                    val modules = files.mapNotNull { f -> f.substringBefore("/src/", "").takeIf { it.isNotBlank() && !it.contains(' ') } }.distinct().take(3)
                    val tasks = if (modules.isEmpty()) "testDebugUnitTest" else modules.joinToString(" ") { ":${it.replace('/', ':')}:testDebugUnitTest" }
                    "chmod +x gradlew && (./gradlew $tasks --offline -q || ./gradlew $tasks -q || ./gradlew test -q)"
                }
                "package.json" in root -> "npm ci --no-audit --no-fund -s && npm test --silent"
                "pyproject.toml" in root || "requirements.txt" in root -> "python -m pytest -q"
                "cargo.toml" in root -> "cargo test -q"
                "go.mod" in root -> "go test ./..."
                else -> "git diff --quiet HEAD -- . && exit 1 || exit 0"
            }
        }
    }
}
