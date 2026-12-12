package com.suarez.coder.vps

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
) {
    fun wipeSecret() {
        apiKey = ""
    }

    companion object {
        fun fromJson(o: JSONObject): VpsFreePoolEndpoint? {
            val id = o.optString("id").trim().ifBlank { o.optString("label").trim() }
            if (id.isBlank()) return null
            return VpsFreePoolEndpoint(
                id = id,
                label = o.optString("label").trim().ifBlank { id },
                provider = o.optString("provider").trim(),
                model = o.optString("model").trim(),
                baseUrl = o.optString("baseUrl").trim().trimEnd('/'),
                apiKey = o.optString("apiKey"),
                rpmLimit = o.optInt("rpmLimit", 15).coerceAtLeast(0),
                tpmLimit = o.optInt("tpmLimit", 60_000).coerceAtLeast(0),
                priority = o.optInt("priority", 0),
                enabled = o.optBoolean("enabled", true),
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
    val newBranch: String,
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
    /** Run an independent adversarial Critic review before commit/push for coding jobs. */
    val enableCriticReview: Boolean = true,
    /** Maximum Worker repair cycles after HIGH/CRITICAL Critic findings. Clamped to 0..3. */
    val maxCriticReviewCycles: Int = DEFAULT_CRITIC_REVIEW_CYCLES,
    /** How many red-CI repair pushes are allowed. Clamped to 0..5. */
    val maxCiRepairCycles: Int = DEFAULT_CI_REPAIR_CYCLES,
    /** Conflict feedbacks given back to the worker before a clean stop. */
    val maxRebaseRetries: Int = DEFAULT_REBASE_RETRIES,
    val readOnly: Boolean = false,
    /** Bot branch prefix (`feat/`, `evo/`, `bot/`, …) allowed for `--force-with-lease`. */
    val branchPrefix: String = "",
    /**
     * Paid-endpoint ceiling in USD. `0` disables the cap (FREE_ONLY and older clients).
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
     * SpinBreaker (Konsey onaylı). `false` (varsayılan) → Shadow gözlem modu: adaylar
     * yalnızca telemetriye yazılır, döngü asla durdurulmaz. `true` → Enforce:
     * `ARCHITECT_HANDOFF` -> `STOP_INCOMPLETE`.
     */
    val spinBreakerEnforce: Boolean = false,
    /** SpinBreaker eşiği; her zaman `2..6` aralığına clamp'lenir. */
    val spinBreakerThreshold: Int = DEFAULT_SPIN_BREAKER_THRESHOLD,
    /** Enforce modunda izin verilen architect handoff sayısı; `0..5` aralığına clamp'lenir. */
    val spinBreakerMaxHandoffs: Int = DEFAULT_SPIN_BREAKER_MAX_HANDOFFS,
    /** Killer #4: redacted voice-brief transcript attached to the Draft PR visual-proof section. */
    val voiceTranscript: String = "",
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
     * Cheap-first cascade: the worker starts on the implementer binding and, after [cascadeEscalateAfterRed] red
     * verifications on one model, moves to the next stronger binding (`escalation` roles in order, then the
     * architect). Off by default (older payloads unchanged); turned on by the evolution config's `router.cheapFirst`.
     */
    val cascadeEnabled: Boolean = false,
    val cascadeEscalateAfterRed: Int = com.suarez.coder.cascade.CascadeLadder.DEFAULT_ESCALATE_AFTER_RED,
    /** Wheel gear file thresholds (evolution `wheel.gear2Files` / `wheel.gear3Files`); defaults = shipped values. */
    val gear2MinFiles: Int = com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MIN_FILES,
    val gear2MaxFiles: Int = com.suarez.coder.wheel.WheelGearAndThinkingController.DEFAULT_GEAR2_MAX_FILES,
    /** Id of the evolution configuration applied to this job ("" = none), echoed in telemetry. */
    val tuningId: String = "",
) {
    val blockMain: Boolean get() = true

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

    /** finally bloğunda çağrılır: tüm API/GitHub token'larını bellekten siler. */
    fun wipeSecrets() {
        githubToken = ""
        apiKey = ""
        bindings.forEach { it.apiKey = "" }
        freeTierPool.forEach { it.apiKey = "" }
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

        /**
         * Applies the evolution configuration (`evolvableConfig` in the payload, see `EvolvableConfig.replayPayload`)
         * to the spec. Every REPLAY-scope parameter is read here (model.editor / model.architect are resolved by the
         * app into bindings before sending). In an evaluation replay every value applies, so the measured run really
         * uses the candidate; in a real job only values evolution moved away from the default apply (it has evidence
         * for those), so the user's own settings are not overridden by defaults. The cascade always follows
         * `router.cheapFirst`.
         */
        fun applyTuning(spec: VpsJobSpec, raw: JSONObject?): VpsJobSpec {
            if (raw == null) return spec
            val cfg = com.suarez.coder.evolution.science.EvolvableConfig.fromJson(raw)
            val def = com.suarez.coder.evolution.science.EvolvableConfig.DEFAULT
            fun moved(name: String) = spec.evalOnly || cfg.values[name] != def.values[name]
            var out = spec.copy(tuningId = cfg.id.take(80))
            out = out.copy(
                cascadeEnabled = cfg.bool("router.cheapFirst") && !spec.readOnly && !spec.freeTierMode,
                cascadeEscalateAfterRed = cfg.int("cascade.escalateAfterRed"),
            )
            if (moved("budget.workerTurns")) {
                val t = cfg.int("budget.workerTurns")
                out = out.copy(maxWorkerTurns = spec.maxWorkerTurns?.let { minOf(it, t) } ?: t)
            }
            if (moved("review.criticCycles")) {
                val c = cfg.int("review.criticCycles").coerceIn(0, MAX_CRITIC_REVIEW_CYCLES)
                out = out.copy(maxCriticReviewCycles = c, enableCriticReview = spec.enableCriticReview && c > 0)
            }
            if (moved("tools.spinBreakerEnforce")) out = out.copy(spinBreakerEnforce = cfg.bool("tools.spinBreakerEnforce"))
            if (moved("tools.spinBreakerThreshold")) {
                out = out.copy(spinBreakerThreshold = cfg.int("tools.spinBreakerThreshold").coerceIn(MIN_SPIN_BREAKER_THRESHOLD, MAX_SPIN_BREAKER_THRESHOLD))
            }
            if (moved("wheel.gear2Files") || moved("wheel.gear3Files")) {
                val g2 = cfg.int("wheel.gear2Files")
                out = out.copy(gear2MinFiles = g2, gear2MaxFiles = maxOf(g2, cfg.int("wheel.gear3Files")))
            }
            if (moved("swarm.maxBranches")) out = out.copy(swarmMaxBranches = cfg.int("swarm.maxBranches").coerceIn(MIN_SWARM_BRANCHES, MAX_SWARM_BRANCHES))
            return out
        }

        /** Parameters the app resolves into bindings before sending (the runner sees their effect, not their name). */
        val APP_RESOLVED_TUNING: Set<String> = setOf("model.editor", "model.architect")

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
            val budget = o.optDouble("maxBudgetUsd", 0.0)
            val parsed = VpsJobSpec(
                repo = o.optString("repo").trim(),
                baseBranch = base,
                newBranch = newBr,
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
                maxBudgetUsd = if (budget.isNaN() || budget < 0.0) 0.0 else budget,
                pushWipCheckpoint =
                    if (readOnly) {
                        false
                    } else {
                        (
                            o.optBoolean("pushWipCheckpoint", false) || o.optBoolean("pushWipRemote", false)
                        )
                    },
                freeTierMode = o.optBoolean("freeTierMode", false) || o.optBoolean("freeTierModeEnabled", false),
                freeTierPool = parseFreeTierPool(o.opt("freeTierPool") ?: o.opt("freePool")),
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
                    o.optBoolean("spinBreakerEnforce", false) ||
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
                visualProofEnabled = o.optBoolean("visualProofEnabled", false),
                allowAutoMerge =
                    o.optBoolean("allowAutoMerge", false) ||
                        redLines.optBoolean("allowAutoMerge", false),
                autoRelease =
                    o.optBoolean("autoRelease", false) ||
                        redLines.optBoolean("autoRelease", false),
                releaseTag = o.optString("releaseTag").trim(),
                evalOnly = o.optBoolean("evalOnly", false),
                evalBaseSha = o.optString("evalBaseSha").trim().takeIf { Regex("^[0-9a-fA-F]{7,40}$").matches(it) }.orEmpty(),
                evalVerifyCommand = o.optString("evalVerifyCommand").trim().take(400),
            )
            return applyTuning(parsed, o.optJSONObject("evolvableConfig"))
        }

        /** `freeTierPool` yalnızca JSONArray kabul edilir; bozuk/eksik veri boş liste sayılır (geriye uyumlu). */
        fun parseFreeTierPool(raw: Any?): List<VpsFreePoolEndpoint> {
            val arr =
                when (raw) {
                    is JSONArray -> raw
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
        const val DEFAULT_CRITIC_REVIEW_CYCLES = 2
        const val MAX_CRITIC_REVIEW_CYCLES = 3
        const val DEFAULT_CI_REPAIR_CYCLES = 3
        const val MAX_CI_REPAIR_CYCLES = 5
        const val DEFAULT_REBASE_RETRIES = 2
        const val MAX_REBASE_RETRIES = 5
        const val MIN_SWARM_BRANCHES = 2
        const val MAX_SWARM_BRANCHES = 3
        const val DEFAULT_SWARM_MAX_BRANCHES = 3
        const val MIN_MUTATION_MAX_MUTANTS = 1
        const val MAX_MUTATION_MAX_MUTANTS = 12
        const val DEFAULT_MUTATION_MAX_MUTANTS = 6
        const val MIN_SPIN_BREAKER_THRESHOLD = 2
        const val MAX_SPIN_BREAKER_THRESHOLD = 6
        const val DEFAULT_SPIN_BREAKER_THRESHOLD = 3
        const val DEFAULT_SPIN_BREAKER_MAX_HANDOFFS = 2
        const val MAX_SPIN_BREAKER_MAX_HANDOFFS = 5

        const val NPU_HINTS_INSTRUCTION =
            "Telefon NPU (EmbeddingGemma 2) en ilgili dosya ve satır aralıklarını önceden çıkardı; " +
                "kör repo taraması yapmak yerine önce bunları windowed read_file (start_line/end_line) ile incele."

        private fun bindingFrom(
            role: String,
            b: JSONObject,
        ): VpsModelBinding =
            VpsModelBinding(
                role = role.trim().lowercase(),
                provider = b.optString("provider").trim().lowercase(),
                model = b.optString("model").trim(),
                baseUrl = b.optString("baseUrl").trim().trimEnd('/'),
                apiKey = b.optString("apiKey"),
                locked = b.optBoolean("locked", false),
            )
    }
}

/** Sunucunun iş başına çağırdığı motor sözleşmesi (testlerde sahte motor takılabilir). */
interface VpsJobEngine {
    suspend fun run(ctx: VpsJobContext)
}
