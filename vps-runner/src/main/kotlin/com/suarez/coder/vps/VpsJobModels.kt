package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.film.FilmCamera
import com.suarez.coder.vps.film.FilmSpec
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.routing.LlmRequestParams
import com.suarez.coder.vps.routing.TaskComplexity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tek rol bağlaması (`PersistentVpsRunnerClient.ModelBindingPayload` ile birebir aynı tel sözleşmesi).
 * [apiKey] yalnızca bellekte tutulur; iş sonunda `wipeSecrets()` ile temizlenir, diske asla yazılmaz.
 */
data class VpsModelBinding(
    val role: String,
    val provider: String = "",
    val model: String = "",
    val baseUrl: String = "",
    var apiKey: String = "",
    val locked: Boolean = false,
    /** How hard the model is to think, `low` to `max`, as the user chose it for this role. Empty: the loop decides. */
    val effort: String = "",
)

/**
 * Free Tier Modu (`Free Tier Modu`) için tek bir ücretsiz / sıfır-marjinal-maliyet uç noktası.
 * [apiKey] yalnızca bellekte tutulur; iş sonunda `wipeSecrets()` ile temizlenir.
 */
data class VpsFreePoolEndpoint(
    val id: String,
    val label: String = "",
    val provider: String = "",
    val model: String = "",
    val baseUrl: String = "",
    var apiKey: String = "",
    val rpmLimit: Int = 15,
    val tpmLimit: Int = 60_000,
    val priority: Int = 0,
    val enabled: Boolean = true,
    /** P2-5: the user confirmed this key is free-tier. Gemini and Qwen endpoints are dropped without it. */
    val verifiedFreeTier: Boolean = false,
) {
    fun wipeSecret() {
        apiKey = ""
    }

    companion object {
        fun fromJson(o: JSONObject): VpsFreePoolEndpoint? {
            val id = o.optString("id").trim().ifBlank { o.optString("label").trim() }
            if (id.isBlank()) return null
            val provider = o.optString("provider").trim()
            val rawBaseUrl = o.optString("baseUrl").trim().trimEnd('/')
            return VpsFreePoolEndpoint(
                id = id,
                label = o.optString("label").trim().ifBlank { id },
                provider = provider,
                model = o.optString("model").trim(),
                baseUrl = rawBaseUrl.ifBlank { VpsJobSpec.defaultBaseUrlForProvider(provider) },
                apiKey = o.optString("apiKey"),
                rpmLimit = o.optInt("rpmLimit", 15).coerceAtLeast(0),
                tpmLimit = o.optInt("tpmLimit", 60_000).coerceAtLeast(0),
                priority = o.optInt("priority", 0),
                enabled = o.optBoolean("enabled", true),
                verifiedFreeTier = o.optBoolean("verifiedFreeTier", false),
            )
        }
    }
}

/**
 * `POST /v2/jobs` gövdesinin normalize edilmiş hali.
 * Kırmızı çizgiler sabittir: [allowAutoMerge] her zaman false, [blockMain] her zaman true.
 */
data class VpsJobSpec(
    val repo: String,
    val baseBranch: String,
    /** The branch the work goes to. A job of a chat moves to the branch of the chat's open pull request once it starts. */
    var newBranch: String,
    val prompt: String,
    val bindings: List<VpsModelBinding> = emptyList(),
    var githubToken: String = "",
    var apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val lockedArchitectModel: String = "",
    /**
     * İsteğe bağlı NPU-Guided Hybrid Bridge ipuçları: telefon NPU'su (EmbeddingGemma 2) tarafından
     * önceden çıkarılmış en ilgili dosya/satır aralıkları + semantik kapsül.
     * Eski istemciler bu alanı hiç göndermez (null) → davranış %100 geriye uyumlu.
     */
    val npuSemanticHints: JSONObject? = null,
    /** Bot/job override. Null keeps the runner's constructor ceiling. */
    val maxWorkerTurns: Int? = null,
    /**
     * Fetch the base and rebase before the final push. Forced off for read-only jobs.
     * Default true keeps coding jobs current without changing older payloads that omit the key.
     */
    val autoRebase: Boolean = true,
    /** After the Draft PR, poll GitHub Actions and repair red CI. Forced off for read-only jobs. */
    val waitForCi: Boolean = true,
    /** False for a client that acts on the CI result, such as merging when it is green: the job then ends with that result. */
    val ciInBackground: Boolean = true,
    /** Run an independent adversarial Critic review before commit/push for coding jobs. */
    val enableCriticReview: Boolean = true,
    /** Maximum Worker repair cycles after HIGH/CRITICAL Critic findings. Clamped to 0..3. */
    val maxCriticReviewCycles: Int = DEFAULT_CRITIC_REVIEW_CYCLES,
    /** How many red-CI repair pushes are allowed. Clamped to 0..2. */
    val maxCiRepairCycles: Int = DEFAULT_CI_REPAIR_CYCLES,
    /** Conflict feedbacks given back to the worker before a clean stop. */
    val maxRebaseRetries: Int = DEFAULT_REBASE_RETRIES,
    val readOnly: Boolean = false,
    /** Bot branch prefix (`feat/`, `evo/`, `bot/`, …) allowed for `--force-with-lease`. */
    val branchPrefix: String = "",
    /**
     * Paid-endpoint ceiling in USD. Requests that omit it, or send a negative / non-finite value, get
     * [DEFAULT_MAX_BUDGET_USD] when parsed from JSON. An explicit `0` is the documented opt-out and disables the cap.
     * Zero-marginal-cost endpoints are never stopped by this value.
     */
    val maxBudgetUsd: Double = 0.0,
    /** Opt-in remote push for early-stop WIP checkpoints. Local WIP commit remains enabled by default. */
    val pushWipCheckpoint: Boolean = false,
    /**
     * Free Tier Modu. `false` (varsayılan) → Normal Mode bit-bit değişmez.
     * `true` → yalnızca ücretsiz uç noktalar kullanılır; ücretli sağlayıcılar sert şekilde hariç tutulur.
     */
    val freeTierMode: Boolean = false,
    /** Free Tier Modu proaktif rotasyon havuzu (1 → 2 → 3 → 1). */
    val freeTierPool: List<VpsFreePoolEndpoint> = emptyList(),
    /**
     * Paralel Swarm DAG (Killer-1). `false` (varsayılan) → tek-dal `VpsWheelJobRunner`
     * davranışı %100 değişmez. `true` → Architect görevi ayrık sahipli 2..3 alt göreve böler;
     * bölünemezse tek-dal akışına fallback yapılır.
     */
    val parallelSwarmEnabled: Boolean = false,
    /** Swarm alt-dal üst sınırı; her zaman `2..3` aralığına clamp'lenir. */
    val swarmMaxBranches: Int = DEFAULT_SWARM_MAX_BRANCHES,
    /**
     * Mutation Kill Score kapısı (Killer-2). `false` (varsayılan) → VPS runner ve app davranışı
     * %100 değişmez. `true` → teslimat öncesi diff-kapsamlı sentetik mutantlar koşulur.
     */
    val mutationGateEnabled: Boolean = false,
    /** Denenecek mutant üst sınırı; her zaman `1..12` aralığına clamp'lenir. */
    val mutationMaxMutants: Int = DEFAULT_MUTATION_MAX_MUTANTS,
    /**
     * SpinBreaker (Konsey onaylı). `true` (varsayılan, P1-14) → Enforce:
     * `ARCHITECT_HANDOFF` -> `STOP_INCOMPLETE`. `false` yalnızca açıkça gönderilirse → Shadow gözlem modu: adaylar
     * yalnızca telemetriye yazılır, döngü durdurulmaz.
     */
    val spinBreakerEnforce: Boolean = true,
    /** SpinBreaker eşiği; her zaman `2..6` aralığına clamp'lenir. */
    val spinBreakerThreshold: Int = DEFAULT_SPIN_BREAKER_THRESHOLD,
    /** Enforce modunda izin verilen architect handoff sayısı; `0..5` aralığına clamp'lenir. */
    val spinBreakerMaxHandoffs: Int = DEFAULT_SPIN_BREAKER_MAX_HANDOFFS,
    /** Killer #4: redacted voice-brief transcript attached to the Draft PR visual-proof section. */
    val voiceTranscript: String = "",
    /** What the user wants of every job, from the settings of the app. */
    val instructions: String = "",
    /** Killer #4: collect `.tessera/visual-proof/` screenshots and embed the proof section. */
    val visualProofEnabled: Boolean = false,
    /**
     * Opt-in Safe Auto-Merge. Varsayılan `false` → eski davranış birebir korunur
     * (Draft PR açılır, merge asla çağrılmaz). `true` yalnızca [effectiveAllowAutoMerge]
     * üzerinden (readOnly değilse) etkilidir; 5 kapının tamamı geçmeden merge yapılmaz.
     */
    val allowAutoMerge: Boolean = false,
    /** Merge sonrası otomatik GitHub Release yayınlama (opt-in, varsayılan kapalı). */
    val autoRelease: Boolean = false,
    /** İstenen release etiketi; boşsa `computeNextPatchTag` ile üretilir. */
    val releaseTag: String = "",
    /**
     * Evolution replay: the task runs exactly like a real job, but on [evalBaseSha] (detached), with no rebase, no
     * push, no PR, no CI wait and no merge; at the end [evalVerifyCommand] decides pass/fail ("eval_result" event).
     * This is the real measurement the self-improvement layer scores candidates with.
     */
    val evalOnly: Boolean = false,
    val evalBaseSha: String = "",
    val evalVerifyCommand: String = "",
    /**
     * Files written into the worktree right before [evalVerifyCommand] (the benchmark's hidden tests), overwriting
     * whatever the agent left there. Lets an evaluation run hide the repository history and still verify.
     */
    val evalFiles: Map<String, String> = emptyMap(),
    /** Tool-output turns kept as full text before paging to L2 (an evolvable knob; 3 is the historical default). */
    val l1RecentTurns: Int = DEFAULT_L1_RECENT_TURNS,
    /** Wheel gear file thresholds (evolution `wheel.gear2Files` / `wheel.gear3Files`); defaults = shipped values. */
    val gear2MinFiles: Int = com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MIN_FILES,
    val gear2MaxFiles: Int = com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MAX_FILES,
    /**
     * Cascade: consecutive failed verifications before the worker moves up to the next `escalation` binding
     * (bindings with role "escalation", in the order given). Without escalation bindings nothing changes.
     */
    val cascadeAfterFailures: Int = DEFAULT_CASCADE_AFTER_FAILURES,
    /**
     * Complexity-aware routing (opt-in). `false` (default) keeps every worker step on its configured binding.
     * `true` sends TRIVIAL_MECHANICAL worker steps to the `economy` binding; see `ComplexityRouter`.
     */
    val complexityRouting: Boolean = false,
    /** Client-forced tier for every worker step. Null means classify from the task and diff signals. */
    val complexityTier: TaskComplexity? = null,
    /** Auto-WIP resume lineage. These values contain no credentials. */
    val resumedFromJobId: String = "",
    val resumeHeadSha: String = "",
    /**
     * P25b: per-job harness flag overrides for parallel A/B benchmarking without restarting the runner.
     * Empty (default) keeps every flag on its env/default resolution; old payloads never send the key.
     */
    val harnessFlags: Map<String, Boolean> = emptyMap(),
    /**
     * Which worker loop runs the job: `"core"` (the plain loop with switchable layers), `"minimal"` (the plain loop
     * alone) or `"wheel"`. Blank leaves the choice to the runner.
     */
    val harness: String = "",
    /** The chat this job is a message of; null for a job of its own. Only the core goes on with a chat, the other loops work from [prompt]. */
    val conversation: ConversationSpec? = null,
    /** Set when the chat makes a film. Its files stand in a repository of this machine. */
    val film: FilmSpec? = null,
) {
    /** Cascade tiers above the worker, cheapest first, in the order the client sent them. */
    fun escalationTiers(): List<VpsModelBinding> =
        bindings.filter { it.role.trim().equals("escalation", ignoreCase = true) && it.model.isNotBlank() }

    val blockMain: Boolean get() = true

    /**
     * P25b: serializes the spec for persistence/echo. `harnessFlags` is included only when non-empty so old
     * payloads and default specs produce byte-identical output (zero regression).
     */
    fun toJson(): JSONObject =
        JSONObject()
            .put("repo", repo)
            .put("baseBranch", baseBranch)
            .put("newBranch", newBranch)
            .put("prompt", prompt)
            .put("readOnly", readOnly)
            .put("evalOnly", evalOnly)
            .apply {
                if (harnessFlags.isNotEmpty()) put("harnessFlags", JSONObject(harnessFlags))
                if (harness.isNotBlank()) put("harness", harness)
            }

    fun effectiveAutoRebase(): Boolean = autoRebase && !readOnly && !evalOnly

    /** Auto-merge yalnızca salt-okunur olmayan işlerde etkin olabilir. */
    fun effectiveAllowAutoMerge(): Boolean = allowAutoMerge && !readOnly && !evalOnly

    fun effectiveWaitForCi(): Boolean = (waitForCi || effectiveAllowAutoMerge()) && !readOnly && !evalOnly

    fun clampedCriticReviewCycles(): Int = maxCriticReviewCycles.coerceIn(0, MAX_CRITIC_REVIEW_CYCLES)

    fun clampedCiRepairCycles(): Int = maxCiRepairCycles.coerceIn(0, MAX_CI_REPAIR_CYCLES)

    fun clampedRebaseRetries(): Int = maxRebaseRetries.coerceIn(0, MAX_REBASE_RETRIES)

    /** Swarm etkin değilse veya salt-okunur işse paralel akış asla açılmaz. */
    fun effectiveParallelSwarmEnabled(): Boolean = parallelSwarmEnabled && !readOnly

    fun clampedSwarmMaxBranches(): Int = swarmMaxBranches.coerceIn(MIN_SWARM_BRANCHES, MAX_SWARM_BRANCHES)

    /** Mutation kapısı etkin değilse veya salt-okunur işse mutant koşusu asla açılmaz. */
    fun effectiveMutationGateEnabled(): Boolean = mutationGateEnabled && !readOnly

    fun clampedMutationMaxMutants(): Int = mutationMaxMutants.coerceIn(MIN_MUTATION_MAX_MUTANTS, MAX_MUTATION_MAX_MUTANTS)

    fun clampedSpinBreakerThreshold(): Int = spinBreakerThreshold.coerceIn(MIN_SPIN_BREAKER_THRESHOLD, MAX_SPIN_BREAKER_THRESHOLD)

    fun clampedSpinBreakerMaxHandoffs(): Int = spinBreakerMaxHandoffs.coerceIn(0, MAX_SPIN_BREAKER_MAX_HANDOFFS)

    /** finally bloğunda çağrılır: tüm API/GitHub token'larını ve kullanıcının görsellerini bellekten siler. */
    fun wipeSecrets() {
        githubToken = ""
        apiKey = ""
        bindings.forEach { it.apiKey = "" }
        freeTierPool.forEach { it.apiKey = "" }
        conversation?.pictures = emptyList()
    }

    companion object {
        /**
         * İstek gövdesinde `githubToken` / `ghToken` boşsa ortam değişkenlerinden
         * (`GITHUB_TOKEN`, ardından `GH_TOKEN`) fallback okur.
         */
        fun resolveGithubToken(
            rawToken: String = "",
            envProvider: (String) -> String? = System::getenv,
        ): String =
            rawToken.trim().ifBlank {
                envProvider("GITHUB_TOKEN")?.trim().orEmpty().ifBlank {
                    envProvider("GH_TOKEN")?.trim().orEmpty()
                }
            }

        /** `modelBindings` hem JSONArray hem JSONObject (role -> binding) kabul edilir. */
        fun fromJson(
            o: JSONObject,
            jobId: String,
            envProvider: (String) -> String? = System::getenv,
        ): VpsJobSpec {
            val bindings = ArrayList<VpsModelBinding>()
            when (val raw = o.opt("modelBindings")) {
                is JSONArray -> for (i in 0 until raw.length()) {
                    val b = raw.optJSONObject(i) ?: continue
                    bindings += bindingFrom(b.optString("role"), b)
                }

                is JSONObject -> for (role in raw.keys()) {
                    val b = raw.optJSONObject(role) ?: continue
                    bindings += bindingFrom(role, b)
                }
            }
            val redLines = o.optJSONObject("redLines") ?: JSONObject()
            val base = o.optString("baseBranch").trim()
            val newBr =
                o
                    .optString("newBranch")
                    .ifBlank { o.optString("branch") }
                    .trim()
                    .ifBlank { "feat/vps-${jobId.removePrefix("job-").take(12)}" }
            val rawGithubToken =
                o
                    .optString("githubToken")
                    .trim()
                    .ifBlank { o.optString("ghToken").trim() }
            val readOnly = o.optBoolean("readOnly", false) || redLines.optBoolean("readOnly", false)
            val budget = resolveMaxBudgetUsd(o)
            val film = FilmSpec.fromJson(o.optJSONObject("film"))
            val conversation = ConversationSpec.fromJson(o.optJSONObject("conversation"))
            return VpsJobSpec(
                repo = if (film == null) o.optString("repo").trim() else FilmStudio.REPO,
                baseBranch = if (film == null) base else "main",
                newBranch = if (film == null) newBr else "film/${conversation?.id ?: jobId}",
                film = film,
                prompt = o.optString("prompt"),
                bindings = bindings,
                githubToken = resolveGithubToken(rawGithubToken, envProvider),
                apiKey = o.optString("apiKey"),
                baseUrl = o.optString("baseUrl").trim().trimEnd('/'),
                model = o.optString("model").trim(),
                lockedArchitectModel = redLines.optString("lockedArchitectModel").trim(),
                npuSemanticHints = parseNpuSemanticHints(o.opt("npu_semantic_hints")),
                maxWorkerTurns = o.optInt("maxWorkerTurns", 0).takeIf { it > 0 },
                autoRebase = if (readOnly) false else o.optBoolean("autoRebase", true),
                waitForCi = if (readOnly) false else o.optBoolean("waitForCi", true),
                ciInBackground = o.optBoolean("ciInBackground", true),
                enableCriticReview = o.optBoolean("enableCriticReview", true),
                maxCriticReviewCycles =
                    o
                        .optInt("maxCriticReviewCycles", DEFAULT_CRITIC_REVIEW_CYCLES)
                        .coerceIn(0, MAX_CRITIC_REVIEW_CYCLES),
                maxCiRepairCycles =
                    o
                        .optInt("maxCiRepairCycles", DEFAULT_CI_REPAIR_CYCLES)
                        .coerceIn(0, MAX_CI_REPAIR_CYCLES),
                maxRebaseRetries =
                    o
                        .optInt("maxRebaseRetries", DEFAULT_REBASE_RETRIES)
                        .coerceIn(0, MAX_REBASE_RETRIES),
                readOnly = readOnly,
                branchPrefix = o.optString("branchPrefix").trim(),
                // The footage has a limit of its own, which the user saw when choosing it.
                maxBudgetUsd = if (budget > 0.0 && film != null) budget + FilmCamera.usdOf(film) else budget,
                pushWipCheckpoint =
                    if (readOnly) {
                        false
                    } else {
                        (
                            o.optBoolean("pushWipCheckpoint", false) || o.optBoolean("pushWipRemote", false)
                        )
                    },
                freeTierMode = o.optBoolean("freeTierMode", false) || o.optBoolean("freeTierModeEnabled", false),
                // freeTierPool boş veya JSON null ise freePool takma adına düşer (JSON null, `?:` ile atlanmaz).
                freeTierPool = parseFreeTierPool(o.opt("freeTierPool")).ifEmpty { parseFreeTierPool(o.opt("freePool")) },
                parallelSwarmEnabled =
                    !readOnly &&
                        (
                            o.optBoolean("parallelSwarmEnabled", false) ||
                                o.optBoolean("parallelSwarm", false) ||
                                redLines.optBoolean("parallelSwarmEnabled", false)
                        ),
                swarmMaxBranches =
                    o
                        .optInt("swarmMaxBranches", DEFAULT_SWARM_MAX_BRANCHES)
                        .coerceIn(MIN_SWARM_BRANCHES, MAX_SWARM_BRANCHES),
                mutationGateEnabled =
                    !readOnly &&
                        (
                            o.optBoolean("mutationGateEnabled", false) ||
                                o.optBoolean("mutationGate", false) ||
                                redLines.optBoolean("mutationGateEnabled", false)
                        ),
                mutationMaxMutants =
                    o
                        .optInt("mutationMaxMutants", DEFAULT_MUTATION_MAX_MUTANTS)
                        .coerceIn(MIN_MUTATION_MAX_MUTANTS, MAX_MUTATION_MAX_MUTANTS),
                spinBreakerEnforce =
                    o.optBoolean("spinBreakerEnforce", true) ||
                        redLines.optBoolean("spinBreakerEnforce", false),
                spinBreakerThreshold =
                    o
                        .optInt("spinBreakerThreshold", DEFAULT_SPIN_BREAKER_THRESHOLD)
                        .coerceIn(MIN_SPIN_BREAKER_THRESHOLD, MAX_SPIN_BREAKER_THRESHOLD),
                spinBreakerMaxHandoffs =
                    o
                        .optInt("spinBreakerMaxHandoffs", DEFAULT_SPIN_BREAKER_MAX_HANDOFFS)
                        .coerceIn(0, MAX_SPIN_BREAKER_MAX_HANDOFFS),
                voiceTranscript = o.optString("voiceTranscript"),
                instructions = o.optString("instructions").trim().take(MAX_INSTRUCTIONS_CHARS),
                visualProofEnabled = o.optBoolean("visualProofEnabled", false),
                allowAutoMerge =
                    strictBoolean(o, "allowAutoMerge") ||
                        strictBoolean(redLines, "allowAutoMerge"),
                autoRelease =
                    o.optBoolean("autoRelease", false) ||
                        redLines.optBoolean("autoRelease", false),
                releaseTag = o.optString("releaseTag").trim(),
                evalOnly = o.optBoolean("evalOnly", false),
                resumedFromJobId = o.optString("resumedFromJobId").trim().take(64),
                resumeHeadSha = o.optString("resumeHeadSha").trim().takeIf { Regex("^[0-9a-fA-F]{7,40}$").matches(it) }.orEmpty(),
                evalBaseSha = o.optString("evalBaseSha").trim().takeIf { Regex("^[0-9a-fA-F]{7,40}$").matches(it) }.orEmpty(),
                evalVerifyCommand = o.optString("evalVerifyCommand").trim().take(4000),
                evalFiles = parseEvalFiles(o.optJSONObject("evalFiles")),
                l1RecentTurns = o.optInt("l1RecentTurns", DEFAULT_L1_RECENT_TURNS).coerceIn(MIN_L1_RECENT_TURNS, MAX_L1_RECENT_TURNS),
                gear2MinFiles =
                    o.optInt("gear2MinFiles", com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MIN_FILES).coerceIn(1, 32),
                gear2MaxFiles =
                    o.optInt("gear2MaxFiles", com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MAX_FILES).coerceIn(1, 64),
                cascadeAfterFailures = o.optInt("cascadeAfterFailures", DEFAULT_CASCADE_AFTER_FAILURES).coerceIn(1, 10),
                complexityRouting = strictBoolean(o, "complexityRouting"),
                complexityTier = TaskComplexity.parse(o.optString("complexityTier")),
                harness = o.optString("harness").trim(),
                conversation = conversation,
                harnessFlags =
                    runCatching {
                        val raw = o.optJSONObject("harnessFlags") ?: return@runCatching emptyMap()
                        val out = LinkedHashMap<String, Boolean>()
                        for (k in raw.keys()) {
                            val name = k.trim()
                            if (name.isEmpty()) continue
                            when (val v = raw.opt(k)) {
                                is Boolean -> out[name] = v
                                is String ->
                                    when (v.trim().lowercase()) {
                                        "true", "1", "on", "yes" -> out[name] = true
                                        "false", "0", "off", "no" -> out[name] = false
                                        else -> Unit
                                    }

                                else -> Unit
                            }
                        }
                        out
                    }.getOrDefault(emptyMap()),
            )
        }

        /**
         * P0 sertleştirme: `allowAutoMerge` yalnızca literal JSON boolean kabul eder.
         * `optBoolean`'ın gevşek dönüşümü (string `"true"`, sayı `1`) oto-merge'ü asla
         * etkinleştiremez; alan yoksa/null/boş tipte ise güvenli varsayılan `false`'tur.
         */
        private fun strictBoolean(
            o: JSONObject,
            key: String,
        ): Boolean = o.opt(key) as? Boolean ?: false

        /** Default paid-endpoint ceiling (USD) when a request omits `maxBudgetUsd` or sends an invalid value. */
        const val DEFAULT_MAX_BUDGET_USD = 5.0

        /** Missing, negative, NaN or infinite -> [DEFAULT_MAX_BUDGET_USD]; explicit `0` stays 0 (uncapped). */
        internal fun resolveMaxBudgetUsd(o: JSONObject): Double {
            if (!o.has("maxBudgetUsd") || o.isNull("maxBudgetUsd")) return DEFAULT_MAX_BUDGET_USD
            val v = o.optDouble("maxBudgetUsd", Double.NaN)
            return if (v.isNaN() || v.isInfinite() || v < 0.0) DEFAULT_MAX_BUDGET_USD else v
        }

        /** Relative, non-escaping paths only; at most 50 files and 2 MB in total. */
        internal fun parseEvalFiles(o: JSONObject?): Map<String, String> {
            if (o == null) return emptyMap()
            val out = LinkedHashMap<String, String>()
            var total = 0
            for (k in o.keys()) {
                val path = k.trim().replace('\\', '/').removePrefix("./")
                if (path.isBlank() || path.startsWith("/") || path.split('/').any { it == ".." } || path.startsWith(".git")) continue
                val content = o.optString(k)
                total += content.length
                if (out.size >= 50 || total > 2_000_000) break
                out[path] = content
            }
            return out
        }

        /** `freeTierPool` yalnızca JSONArray kabul edilir; bozuk/eksik veri boş liste sayılır (geriye uyumlu). */
        fun parseFreeTierPool(raw: Any?): List<VpsFreePoolEndpoint> {
            val arr =
                when (raw) {
                    is JSONArray -> raw
                    is JSONObject -> JSONArray().put(raw)
                    is String -> runCatching { JSONArray(raw.trim()) }.getOrNull()
                    else -> null
                } ?: return emptyList()
            val out = ArrayList<VpsFreePoolEndpoint>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                VpsFreePoolEndpoint.fromJson(obj)?.let { out += it }
            }
            return out
        }

        /** `npu_semantic_hints` JSONObject veya JSON string olarak kabul edilir; bozuk veri null sayılır. */
        fun parseNpuSemanticHints(raw: Any?): JSONObject? =
            when (raw) {
                is JSONObject -> {
                    raw.takeIf { it.length() > 0 }
                }

                is String -> {
                    runCatching {
                        val t = raw.trim()
                        if (t.startsWith("{")) JSONObject(t).takeIf { it.length() > 0 } else null
                    }.getOrNull()
                }

                else -> {
                    null
                }
            }

        /**
         * İşçi sistem/başlangıç bağlamına enjekte edilen deterministik NPU ipucu bloğu.
         * İpuçları yoksa boş string döner (eski istemci akışı bayt bazında değişmez).
         */
        fun renderNpuHintsBlock(hints: JSONObject?): String {
            if (hints == null) return ""
            val files = hints.optJSONArray("topFiles") ?: JSONArray()
            val capsule = hints.optString("semanticCapsule").trim()
            if (files.length() == 0 && capsule.isBlank()) return ""
            // Deterministik önek: dosyalar yol adına göre alfabetik sıralanır + tekilleştirilir,
            // satır aralıkları başlangıca göre sıralanır. Böylece ipucu sırası KV-cache önekini bozmaz.
            val entries = ArrayList<Triple<String, Double, String>>()
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val path = f.optString("path").trim()
                if (path.isBlank()) continue
                val ranges = f.optJSONArray("matchedLineRanges") ?: JSONArray()
                val rangeText =
                    (0 until ranges.length())
                        .mapNotNull { j -> ranges.optJSONObject(j) }
                        .sortedBy { it.optInt("start", 1) }
                        .joinToString(", ") { "${it.optInt("start", 1)}-${it.optInt("end", 1)}" }
                entries += Triple(path, f.optDouble("score", 0.0), rangeText)
            }
            val sortedFiles = entries.sortedBy { it.first }.distinctBy { it.first }.take(MAX_NPU_HINT_FILES)
            return buildString {
                appendLine("[NPU SEMANTİK İPUÇLARI — Telefon NPU / EmbeddingGemma 2]")
                appendLine(NPU_HINTS_INSTRUCTION)
                for ((path, score, rangeText) in sortedFiles) {
                    append("- ").append(path)
                    append(" (skor=").append(String.format(java.util.Locale.US, "%.3f", score))
                    if (rangeText.isNotBlank()) append("; satır aralıkları: ").append(rangeText)
                    appendLine(")")
                }
                if (capsule.isNotBlank()) {
                    appendLine("Semantik kapsül:")
                    appendLine(capsule.take(2_500))
                }
                val backend = hints.optString("npuBackend").trim()
                val latencyMs = hints.optLong("latencyMs", 0L)
                if (backend.isNotBlank() || latencyMs > 0L) {
                    append("Backend: ")
                        .append(backend.ifBlank { "NPU" })
                        .append(" · ")
                        .append(latencyMs)
                        .append(" ms")
                }
            }.trimEnd()
        }

        const val MAX_NPU_HINT_FILES = 12
        const val MAX_INSTRUCTIONS_CHARS = 8_000
        const val DEFAULT_CRITIC_REVIEW_CYCLES = 2
        const val MAX_CRITIC_REVIEW_CYCLES = 3
        const val DEFAULT_CI_REPAIR_CYCLES = 2
        const val MAX_CI_REPAIR_CYCLES = 2
        const val DEFAULT_REBASE_RETRIES = 2
        const val MAX_REBASE_RETRIES = 5
        const val MIN_SWARM_BRANCHES = 2
        const val MAX_SWARM_BRANCHES = 3
        const val DEFAULT_SWARM_MAX_BRANCHES = 3
        const val MIN_MUTATION_MAX_MUTANTS = 1
        const val MAX_MUTATION_MAX_MUTANTS = 12
        const val DEFAULT_MUTATION_MAX_MUTANTS = 6
        const val DEFAULT_CASCADE_AFTER_FAILURES = 3
        const val DEFAULT_L1_RECENT_TURNS = 3
        const val MIN_L1_RECENT_TURNS = 2
        const val MAX_L1_RECENT_TURNS = 8
        const val MIN_SPIN_BREAKER_THRESHOLD = 2
        const val MAX_SPIN_BREAKER_THRESHOLD = 6
        const val DEFAULT_SPIN_BREAKER_THRESHOLD = 3
        const val DEFAULT_SPIN_BREAKER_MAX_HANDOFFS = 2
        const val MAX_SPIN_BREAKER_MAX_HANDOFFS = 5

        const val NPU_HINTS_INSTRUCTION =
            "Telefon NPU (EmbeddingGemma 2) en ilgili dosya ve satır aralıklarını önceden çıkardı; " +
                "kör repo taraması yapmak yerine önce bunları windowed read_file (start_line/end_line) ile incele."

        const val AMD_TOKENLAB_DEFAULT_BASE_URL = "https://api.tokenlab.amd.com/v1"

        fun defaultBaseUrlForProvider(provider: String): String =
            when (provider.trim().lowercase().replace('-', '_')) {
                "amd_tokenlab" -> AMD_TOKENLAB_DEFAULT_BASE_URL
                else -> ""
            }

        private fun bindingFrom(
            role: String,
            b: JSONObject,
        ): VpsModelBinding {
            val provider = b.optString("provider").trim().lowercase()
            val rawBaseUrl = b.optString("baseUrl").trim().trimEnd('/')
            return VpsModelBinding(
                role = role.trim().lowercase(),
                provider = provider,
                model = b.optString("model").trim(),
                baseUrl = rawBaseUrl.ifBlank { defaultBaseUrlForProvider(provider) },
                apiKey = b.optString("apiKey"),
                locked = b.optBoolean("locked", false),
                effort = LlmRequestParams.chosenEffort(b.optString("effort")),
            )
        }
    }
}

/** Sunucunun iş başına çağırdığı motor sözleşmesi (testlerde sahte motor takılabilir). */
interface VpsJobEngine {
    suspend fun run(ctx: VpsJobContext)

    /** The user is typing: does now what the next job of [repo] would wait for. */
    fun warmUp(
        repo: String,
        baseBranch: String,
        githubToken: String,
    ) = Unit
}
