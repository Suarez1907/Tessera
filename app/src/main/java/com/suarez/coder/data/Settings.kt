package com.suarez.coder.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolRouter

/** Stores API keys and preferences, encrypted on the device. */
class Settings(
    context: Context,
) {
    /** Set when the encrypted store could not be used: the UI shows it instead of silently storing keys in plain text. */
    var storageWarning: String? = null
        private set

    /** Process-wide cached store: values are decrypted once, every Settings instance sees every write. */
    private val prefs: CachingSharedPreferences = sharedPrefs(context)

    /** Increases on every saved change; the UI can observe this instead of a manual refresh counter. */
    val changes: kotlinx.coroutines.flow.StateFlow<Long> get() = prefs.version

    private fun sharedPrefs(context: Context): CachingSharedPreferences {
        // Keyed by the application object: one cache per process, and a fresh one when the application is recreated
        // (each Robolectric test gets a new application, so values never leak between tests).
        val owner = context.applicationContext ?: context
        shared?.takeIf { it.owner.get() === owner }?.let {
            storageWarning = it.warning
            return it.prefs
        }
        synchronized(LOCK) {
            shared?.takeIf { it.owner.get() === owner }?.let {
                storageWarning = it.warning
                return it.prefs
            }
            val p = CachingSharedPreferences(openPrefs(context))
            shared = SharedStore(java.lang.ref.WeakReference(owner), p, storageWarning)
            return p
        }
    }

    private fun encrypted(context: Context): SharedPreferences =
        EncryptedSharedPreferences.create(
            "coder_secure",
            MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    private fun openPrefs(context: Context): SharedPreferences {
        try {
            return encrypted(context)
        } catch (first: Exception) {
            // Usually the Keystore key was lost (restore to a new phone, cleared credentials): the old file cannot be
            // decrypted. Keep it aside (never deleted) and start a fresh encrypted store; the keys must be re-entered.
            val dir = java.io.File(context.applicationInfo.dataDir, "shared_prefs")
            val old = java.io.File(dir, "coder_secure.xml")
            if (old.isFile) runCatching { old.renameTo(java.io.File(dir, "coder_secure.unreadable-${System.currentTimeMillis()}.xml")) }
            try {
                return encrypted(context).also {
                    storageWarning = "Şifreli ayarlar okunamadı (cihaz anahtarı değişmiş). API anahtarlarını yeniden girmen gerekiyor; " +
                        "eski dosya silinmedi, kenara alındı."
                }
            } catch (second: Exception) {
                storageWarning = "Bu cihazda şifreli depolama kullanılamıyor (${second.javaClass.simpleName}). Anahtarlar uygulama " +
                    "verisinde şifresiz duruyor; yalnızca uygulama erişebilir ama cihaz yedeğine girmemesi için allowBackup kapalı."
                return context.getSharedPreferences("coder_plain", Context.MODE_PRIVATE)
            }
        }
    }

    private fun str(
        key: String,
        def: String = "",
    ) = prefs.getString(key, def) ?: def

    private fun put(
        key: String,
        value: String,
    ) = prefs.edit().putString(key, value).apply()

    /**
     * The user agreed that prompts, repository code and tokens go to the AI providers and the VPS they configured
     * (see PRIVACY.md). Asked once before the first message leaves the device; can be withdrawn in Settings.
     */
    var dataConsentAccepted: Boolean
        get() = prefs.getBoolean("data_consent_v1", false)
        set(v) = prefs.edit().putBoolean("data_consent_v1", v).apply()

    var geminiKey: String
        get() = str("gemini_key")
        set(v) = put("gemini_key", v.trim())

    /**
     * Daily USD for measured evolution rounds (VPS replays with real model calls). 0 = off: nothing is spent until
     * the user sets an amount; the evolution card shows what one round costs.
     */
    var logEvoDailyBudgetUsd: Double
        get() = str("log_evo_budget", "0").toDoubleOrNull()?.coerceIn(0.0, 50.0) ?: 0.0
        set(v) = put("log_evo_budget", v.coerceIn(0.0, 50.0).toString())

    /** Compounding evolution: learned axis choice, crossover, capability ledger and ROI-scaled rounds per day. */
    var logEvoCompounding: Boolean
        get() = prefs.getBoolean("log_evo_compounding", true)
        set(v) = prefs.edit().putBoolean("log_evo_compounding", v).apply()

    var deepseekKey: String
        get() = str("deepseek_key")
        set(v) = put("deepseek_key", v.trim())

    var deepseekBaseUrl: String
        get() = str("deepseek_base", "https://api.deepseek.com")
        set(v) = put("deepseek_base", v.trim().trimEnd('/'))

    var openrouterKey: String
        get() = str("openrouter_key")
        set(v) = put("openrouter_key", v.trim())

    /** OpenRouter model id, e.g. anthropic/claude-sonnet-4.5 (the provider prefix is part of the id). */
    var openrouterModel: String
        get() = str("openrouter_model", "deepseek/deepseek-chat")
        set(v) = put("openrouter_model", v.trim())

    /** Prices and image support fetched from OpenRouter's model list (JSON, see OpenRouterCatalog). */
    var openrouterMeta: String
        get() = str("openrouter_meta")
        set(v) = put("openrouter_meta", v)

    var anthropicKey: String
        get() = str("anthropic_key")
        set(v) = put("anthropic_key", v.trim())

    var anthropicModel: String
        get() = str("anthropic_model", com.suarez.coder.llm.AnthropicClient.DEFAULT_MODEL)
        set(v) = put("anthropic_model", v.trim())

    var anthropicBaseUrl: String
        get() = str("anthropic_base", "https://api.anthropic.com")
        set(v) = put("anthropic_base", v.trim().trimEnd('/'))

    var qwenKey: String
        get() = str("qwen_key")
        set(v) = put("qwen_key", v.trim())

    var qwenModel: String
        get() = str("qwen_model", "qwen3-coder-plus")
        set(v) = put("qwen_model", v.trim())

    var qwenBaseUrl: String
        get() = str("qwen_base", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1")
        set(v) = put("qwen_base", v.trim().trimEnd('/'))

    var nvidiaNimKey: String
        get() = str("nvidia_nim_key")
        set(v) = put("nvidia_nim_key", v.trim())

    var nvidiaNimModel: String
        get() = str("nvidia_nim_model", "nvidia/llama-3.3-nemotron-super-49b-v1.5")
        set(v) = put("nvidia_nim_model", v.trim())

    var nvidiaNimBaseUrl: String
        get() = str("nvidia_nim_base", "https://integrate.api.nvidia.com/v1")
        set(v) = put("nvidia_nim_base", v.trim().trimEnd('/').ifBlank { "https://integrate.api.nvidia.com/v1" })

    /** Önbellekli NVIDIA NIM canlı model listesi (satır başına model id) ve zaman damgası. */
    var nvidiaNimCatalog: List<String>
        get() = str("nvidia_nim_catalog").lines().filter { it.isNotBlank() }
        set(v) = put("nvidia_nim_catalog", v.distinct().joinToString("\n"))

    var nvidiaNimCatalogAt: Long
        get() = prefs.getLong("nvidia_nim_catalog_at", 0L)
        set(v) = prefs.edit().putLong("nvidia_nim_catalog_at", v).apply()

    var amdTokenLabKey: String
        get() = str("amd_tokenlab_key")
        set(v) = put("amd_tokenlab_key", v.trim())

    var amdTokenLabModel: String
        get() = str("amd_tokenlab_model", "DeepSeek-V4.1-Flash")
        set(v) = put("amd_tokenlab_model", v.trim())

    var amdTokenLabBaseUrl: String
        get() = str("amd_tokenlab_base", "https://api.tokenlab.amd.com/v1")
        set(v) = put("amd_tokenlab_base", v.trim().trimEnd('/').ifBlank { "https://api.tokenlab.amd.com/v1" })

    /** Önbellekli AMD Token Lab canlı model listesi (satır başına model id) ve zaman damgası. */
    var amdTokenLabCatalog: List<String>
        get() = str("amd_tokenlab_catalog").lines().filter { it.isNotBlank() }
        set(v) = put("amd_tokenlab_catalog", v.distinct().joinToString("\n"))

    var amdTokenLabCatalogAt: Long
        get() = prefs.getLong("amd_tokenlab_catalog_at", 0L)
        set(v) = prefs.edit().putLong("amd_tokenlab_catalog_at", v).apply()

    var awsBedrockKey: String
        get() = str("aws_bedrock_key")
        set(v) = put("aws_bedrock_key", v.trim())

    var awsBedrockModel: String
        get() = str("aws_bedrock_model", "anthropic.claude-sonnet-4-6")
        set(v) = put("aws_bedrock_model", v.trim())

    var awsBedrockRegion: String
        get() = str("aws_bedrock_region", "us-east-1")
        set(v) = put("aws_bedrock_region", v.trim().ifBlank { "us-east-1" })

    var awsBedrockBaseUrl: String
        get() = str("aws_bedrock_base", "https://bedrock-mantle.us-east-1.api.aws/v1")
        set(v) = put("aws_bedrock_base", v.trim().trimEnd('/').ifBlank { "https://bedrock-mantle.us-east-1.api.aws/v1" })

    var awsBedrockCatalog: List<String>
        get() = str("aws_bedrock_catalog").lines().filter { it.isNotBlank() }
        set(v) = put("aws_bedrock_catalog", v.distinct().joinToString("\n"))

    var azureAiKey: String
        get() = str("azure_ai_key")
        set(v) = put("azure_ai_key", v.trim())

    var azureAiModel: String
        get() = str("azure_ai_model", "gpt-5.4")
        set(v) = put("azure_ai_model", v.trim())

    var azureAiBaseUrl: String
        get() = str("azure_ai_base", "https://<kaynak>.services.ai.azure.com/openai/v1")
        set(v) = put("azure_ai_base", v.trim().trimEnd('/').ifBlank { "https://<kaynak>.services.ai.azure.com/openai/v1" })

    var azureAiCatalog: List<String>
        get() = str("azure_ai_catalog").lines().filter { it.isNotBlank() }
        set(v) = put("azure_ai_catalog", v.distinct().joinToString("\n"))

    /** Raw stored values, for the diagnostics bundle only (it drops and masks every credential before export). */
    fun allForDiagnostics(): Map<String, *> = prefs.all

    fun keyFor(p: Provider): String =
        when (p) {
            Provider.GEMINI -> geminiKey
            Provider.DEEPSEEK -> deepseekKey
            Provider.OPENROUTER -> openrouterKey
            Provider.ANTHROPIC -> anthropicKey
            Provider.QWEN -> qwenKey
            Provider.NVIDIA_NIM -> nvidiaNimKey
            Provider.AMD_TOKENLAB -> amdTokenLabKey
            Provider.AWS_BEDROCK -> awsBedrockKey
            Provider.AZURE_AI -> azureAiKey
        }

    fun modelFor(p: Provider): String =
        when (p) {
            Provider.GEMINI -> geminiModel
            Provider.DEEPSEEK -> deepseekModel
            Provider.OPENROUTER -> openrouterModel
            Provider.ANTHROPIC -> anthropicModel
            Provider.QWEN -> qwenModel
            Provider.NVIDIA_NIM -> nvidiaNimModel
            Provider.AMD_TOKENLAB -> amdTokenLabModel
            Provider.AWS_BEDROCK -> awsBedrockModel
            Provider.AZURE_AI -> azureAiModel
        }

    fun setModelFor(
        p: Provider,
        model: String,
    ) = when (p) {
        Provider.GEMINI -> geminiModel = model
        Provider.DEEPSEEK -> deepseekModel = model
        Provider.OPENROUTER -> openrouterModel = model
        Provider.ANTHROPIC -> anthropicModel = model
        Provider.QWEN -> qwenModel = model
        Provider.NVIDIA_NIM -> nvidiaNimModel = model
        Provider.AMD_TOKENLAB -> amdTokenLabModel = model
        Provider.AWS_BEDROCK -> awsBedrockModel = model
        Provider.AZURE_AI -> azureAiModel = model
    }

    fun baseUrlFor(p: Provider): String =
        when (p) {
            Provider.GEMINI -> "https://generativelanguage.googleapis.com"
            Provider.DEEPSEEK -> deepseekBaseUrl
            Provider.OPENROUTER -> com.suarez.coder.llm.OpenRouterCatalog.BASE_URL
            Provider.ANTHROPIC -> anthropicBaseUrl
            Provider.QWEN -> qwenBaseUrl
            Provider.NVIDIA_NIM -> nvidiaNimBaseUrl
            Provider.AMD_TOKENLAB -> amdTokenLabBaseUrl
            Provider.AWS_BEDROCK -> awsBedrockBaseUrl
            Provider.AZURE_AI -> azureAiBaseUrl
        }

    // ---- Per-role independent API + Model + Lock Matrix ----

    var roleRoutingMatrixJson: String
        get() = str("role_routing_matrix", "{}")
        set(v) = put("role_routing_matrix", v.ifBlank { "{}" })

    var roleRoutingMatrix: RoleRoutingMatrix
        get() = RoleRoutingMatrix.fromJson(roleRoutingMatrixJson)
        set(v) {
            roleRoutingMatrixJson = v.toJson()
        }

    fun roleBindingFor(role: AgentRole): RoleEndpointBinding? = roleRoutingMatrix.bindingFor(role)

    fun isRoleLocked(role: AgentRole): Boolean = roleRoutingMatrix.isLocked(role)

    fun setRoleBinding(
        role: AgentRole,
        binding: RoleEndpointBinding?,
    ) {
        val next = roleRoutingMatrix.withBinding(role, binding)
        roleRoutingMatrix = next
        if (binding != null && binding.modelId.isNotBlank()) {
            val key = "${binding.provider.name.lowercase()}/${binding.modelId.trim()}"
            when (role) {
                AgentRole.ARCHITECT -> {
                    architectModel = key
                }

                AgentRole.IMPLEMENTER -> {
                    editorModel = key
                }

                AgentRole.AGENT -> {
                    provider = binding.provider
                    setModelFor(binding.provider, binding.modelId.trim())
                }

                else -> {
                    Unit
                }
            }
        }
    }

    var githubToken: String
        get() = str("github_token")
        set(v) = put("github_token", v.trim())

    var defaultRepo: String
        get() = str("default_repo")
        set(v) {
            put("default_repo", v.trim())
            updateActive { it.copy(repo = v.trim()) }
        }

    var geminiModel: String
        get() = str("gemini_model", "gemini-2.5-pro")
        set(v) = put("gemini_model", v.trim())

    var deepseekModel: String
        get() = str("deepseek_model", "deepseek-chat")
        set(v) = put("deepseek_model", v.trim())

    var provider: Provider
        get() = runCatching { Provider.valueOf(str("provider", Provider.GEMINI.name)) }.getOrDefault(Provider.GEMINI)
        set(v) = put("provider", v.name)

    var autoApprove: Boolean
        get() = prefs.getBoolean("auto_approve", false)
        set(v) = prefs.edit().putBoolean("auto_approve", v).apply()

    var customInstructions: String
        get() = str("custom_instructions")
        set(v) {
            put("custom_instructions", v)
            updateActive { it.copy(instructions = v) }
        }

    var maxSteps: Int
        get() = prefs.getInt("max_steps", 120)
        set(v) = prefs.edit().putInt("max_steps", v.coerceIn(1, 200)).apply()

    /** Paralel otonom bot yuvası sayısı (1-8). Varsayılan 5. */
    var maxConcurrentBots: Int
        get() = prefs.getInt("max_concurrent_bots", 5)
        set(v) = prefs.edit().putInt("max_concurrent_bots", v.coerceIn(1, 8)).apply()

    companion object {
        private val LOCK = Any()

        private class SharedStore(
            val owner: java.lang.ref.WeakReference<Context>,
            val prefs: CachingSharedPreferences,
            val warning: String?,
        )

        @Volatile private var shared: SharedStore? = null

        /** Tests that swap the backing store between cases reset the process cache here. */
        @androidx.annotation.VisibleForTesting
        fun resetSharedCacheForTest() {
            synchronized(LOCK) { shared = null }
        }

        /** Gemini 4 long decode allows up to the 1M-token context window. */
        const val MAX_OUTPUT = 1_048_576

        val DEFAULT_TEMPLATES =
            listOf(
                "release" to
                    "Ana daldaki son değişikliklerle yeni bir sürüm çıkar: sürüm numarasını artır, gerekiyorsa CHANGELOG'u güncelle, " +
                    "release workflow'unu çalıştır ve ci_wait ile sonucunu bekle. Bitince APK bağlantısını ver.",
                "ui-fix" to "Ekteki ekran görüntüsündeki arayüz sorununu düzelt: ilgili ekranı bul, taşma ve hizalama sorunlarını onar, " +
                    "değişikliği küçük tut. ",
                "review" to
                    "Son commit'teki (veya açık PR'daki) değişiklikleri incele: hata, güvenlik ve performans sorunlarını listele; " +
                    "her biri için dosya:satır ve kısa düzeltme önerisi ver. Kodu değiştirme.",
                "notes" to ".coder/NOTES.md dosyasını projenin güncel durumuna göre oluştur veya güncelle: amaç, yapı, önemli dosyalar, " +
                    "derleme/test komutları, dikkat edilecekler. 60 satırı geçme.",
            )
    }

    val currentModel: String
        get() = modelFor(provider)

    /** Optional judge model for evaluating DRAFT rules/antibodies. Blank falls back to [currentModel]; never touches architectModel. */
    var draftJudgeModel: String
        get() = str("draft_judge_model")
        set(v) = put("draft_judge_model", v.trim())

    private fun bool(
        key: String,
        def: Boolean,
    ) = prefs.getBoolean(key, def)

    private fun putBool(
        key: String,
        v: Boolean,
    ) = prefs.edit().putBoolean(key, v).apply()

    // ---- Cost optimisation ----

    var architectMode: Boolean
        get() = bool("architect_mode", false)
        set(v) = putBool("architect_mode", v)

    /**
     * Yeni oturumun ilk kullanıcı turuna repo hafızasını (BM25+RRF) ekler. Yalnızca dinamik Turn-0 bloğuna girer;
     * statik sistem öneki ve prompt önbelleği bayt bazında değişmez.
     */
    var autoInjectMemoryOnTurn0: Boolean
        get() = bool("auto_inject_memory_turn0", true)
        set(v) = putBool("auto_inject_memory_turn0", v)

    /**
     * NPU-Guided Hybrid Bridge: Hibrit modda VPS sağlıklı ve erişilebilirken yürütmeyi telefondaki
     * gerçek NPU (EmbeddingGemma 2) semantik ipuçlarıyla (`npu_semantic_hints`) VPS'e devreder.
     * VPS ulaşılamazsa mevcut telefon-içi Hibrit akışa sessizce geri düşülür.
     */
    var npuGuidedVpsExecution: Boolean
        get() = bool("npu_guided_vps_execution", true)
        set(v) = putBool("npu_guided_vps_execution", v)

    /**
     * Tarayıcı gizlenme modu (Obscura stealth). Açıkken VPS oturumu `browserStealth: true` ile açılır; stealth
     * başarısız olursa VPS tarafı normal tarayıcıya otomatik döner. Varsayılan true.
     */
    var browserStealthEnabled: Boolean
        get() = bool("browser_stealth_enabled", true)
        set(v) = putBool("browser_stealth_enabled", v)

    /** "provider/model" */
    var architectModel: String
        get() = str("architect_model", "gemini/gemini-2.5-pro")
        set(v) = put("architect_model", v)

    var editorModel: String
        get() = str("editor_model", "gemini/gemini-2.5-flash")
        set(v) = put("editor_model", v)

    /** auto | low | medium | high, and with models that have them xhigh | max */
    var thinkingLevel: String
        get() = str("thinking_level", "auto")
        set(v) = put("thinking_level", v)

    var cacheEnabled: Boolean
        get() = bool("cache_enabled", true)
        set(v) = putBool("cache_enabled", v)

    var cacheTtlMinutes: Int
        get() = prefs.getInt("cache_ttl_min", 10)
        set(v) = prefs.edit().putInt("cache_ttl_min", v.coerceIn(1, 120)).apply()

    var keepTurns: Int
        get() = prefs.getInt("keep_turns", 4)
        set(v) = prefs.edit().putInt("keep_turns", v.coerceIn(1, 20)).apply()

    var budgetUsd: Double
        get() = str("budget_usd", "1.00").toDoubleOrNull() ?: 1.0
        set(v) = put("budget_usd", v.toString())

    // ---- Phase 6A: Forensic diff, differential verification, budgeted MCTS ----

    var forensicDiffEnabled: Boolean
        get() = bool("forensic_diff_enabled", true)
        set(v) = putBool("forensic_diff_enabled", v)

    var differentialVerifyEnabled: Boolean
        get() = bool("differential_verify_enabled", true)
        set(v) = putBool("differential_verify_enabled", v)

    var budgetedMctsEnabled: Boolean
        get() = bool("budgeted_mcts_enabled", false)
        set(v) = putBool("budgeted_mcts_enabled", v)

    var mctsMaxBudgetUsd: Double
        get() = str("mcts_max_budget_usd", "0.10").toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.10
        set(v) = put("mcts_max_budget_usd", v.coerceAtLeast(0.0).toString())

    // ---- Phase 6B: Architectural immunity, REM dream mode, Multi-repo mesh ----

    var architecturalImmunityEnabled: Boolean
        get() = bool("architectural_immunity_enabled", true)
        set(v) = putBool("architectural_immunity_enabled", v)

    var remDreamModeEnabled: Boolean
        get() = bool("rem_dream_mode_enabled", false)
        set(v) = putBool("rem_dream_mode_enabled", v)

    var remDailyBudgetUsd: Double
        get() = str("rem_daily_budget_usd", "0.05").toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.05
        set(v) = put("rem_daily_budget_usd", v.coerceAtLeast(0.0).toString())

    var multiRepoMeshEnabled: Boolean
        get() = bool("multi_repo_mesh_enabled", true)
        set(v) = putBool("multi_repo_mesh_enabled", v)

    // ---- Phases 7–9: Speculative prefetch, Co-evolution, Zero-cost waterfall & Output diet ----

    var speculativePrefetchEnabled: Boolean
        get() = bool("speculative_prefetch_enabled", true)
        set(v) = putBool("speculative_prefetch_enabled", v)

    var coEvolutionEnabled: Boolean
        get() = bool("co_evolution_enabled", false)
        set(v) = putBool("co_evolution_enabled", v)

    var coEvolutionDailyBudgetUsd: Double
        get() = str("co_evolution_daily_budget_usd", "0.05").toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.05
        set(v) = put("co_evolution_daily_budget_usd", v.coerceAtLeast(0.0).toString())

    var zeroCostWaterfallEnabled: Boolean
        get() = bool("zero_cost_waterfall_enabled", true)
        set(v) = putBool("zero_cost_waterfall_enabled", v)

    var freeQuotaFallbackModels: String
        get() = str("free_quota_fallback_models", "")
        set(v) = put("free_quota_fallback_models", v.trim())

    var outputDietEnabled: Boolean
        get() = bool("output_diet_enabled", true)
        set(v) = putBool("output_diet_enabled", v)

    /** Faz 9 Kademe 0: kırmızı CI'da deterministik ($0) onarım tarifi üretilsin mi. */
    var tier0RepairHook: Boolean
        get() = bool("tier0_repair_hook", true)
        set(v) = putBool("tier0_repair_hook", v)

    /** Kapalı döngü cihaz çökme onarımı: tekrar eden çökmeyi açılışta otomatik teşhis etsin mi. */
    var autoCrashRepair: Boolean
        get() = bool("auto_crash_repair", false)
        set(v) = putBool("auto_crash_repair", v)

    /** Tembel araç şeması yükleme: ikincil/MCP araç şemalarını discover_tools ile talep anında aç. */
    var lazyToolSchemas: Boolean
        get() = bool("lazy_tool_schemas", true)
        set(v) = putBool("lazy_tool_schemas", v)

    /** Best-of-N Worktree Turnuvası: birden çok adayı paralel doğrulayıp en temiz yamayı seç. */
    var tournamentEnabled: Boolean
        get() = bool("tournament_enabled", false)
        set(v) = putBool("tournament_enabled", v)

    // ---- Parallel Swarm DAG (Killer-1, opt-in; default off → single-branch flow unchanged) ----

    /** VPS görevi 2..3 ayrık alt göreve bölünüp paralel dallarda koşsun mu. Default false. */
    var parallelSwarmEnabled: Boolean
        get() = bool("parallel_swarm_enabled", false)
        set(v) = putBool("parallel_swarm_enabled", v)

    /** Swarm alt dal tavanı (2..3). Default 3; get/set her ikisinde de clamp uygulanır. */
    var swarmMaxBranches: Int
        get() = prefs.getInt("swarm_max_branches", 3).coerceIn(2, 3)
        set(v) = prefs.edit().putInt("swarm_max_branches", v.coerceIn(2, 3)).apply()

    // ---- Mutation Kill Score kapısı (Killer-2, opt-in; default off → VPS akışı değişmez) ----

    /** VPS teslimatı öncesi diff-kapsamlı mutant koşusu. Default false. */
    var mutationGateEnabled: Boolean
        get() = bool("mutation_gate_enabled", false)
        set(v) = putBool("mutation_gate_enabled", v)

    /** Denenecek mutant üst sınırı (1..12). Default 6; get/set her ikisinde de clamp uygulanır. */
    var mutationMaxMutants: Int
        get() = prefs.getInt("mutation_max_mutants", 6).coerceIn(1, 12)
        set(v) = prefs.edit().putInt("mutation_max_mutants", v.coerceIn(1, 12)).apply()

    // ---- Safe Auto-Merge + kuyruk sonu Release (opt-in; ikisi de default false) ----

    /** CI yeşilse (5 kapı) PR otomatik merge edilsin mi. Default false; `blockMain=true` her zaman korunur. */
    var autoMergeOnGreenCi: Boolean
        get() = bool("auto_merge_on_green_ci", false)
        set(v) = putBool("auto_merge_on_green_ci", v)

    /** Sıralı prompt kuyruğunun son öğesi başarıyla merge edildikten sonra Release yayınlansın mı. Default false. */
    var autoReleaseOnQueueEnd: Boolean
        get() = bool("auto_release_on_queue_end", false)
        set(v) = putBool("auto_release_on_queue_end", v)

    /** Bildirilen son webhook olayı özeti (aynı olay için tekrar bildirim atmamak için). */
    var lastWebhookEvent: String
        get() = str("last_webhook_event")
        set(v) = put("last_webhook_event", v)

    /** Mağaza Uyumluluk Kapısı: Play Store / App Store denetimi BLOCKER verirse merge/yayını durdurur. */
    var storeComplianceGate: Boolean
        get() = bool("store_compliance_gate", false)
        set(v) = putBool("store_compliance_gate", v)

    /** Claude Duet: Proaktif Sabah/Akşam Brifingi Android yerel bildirimi. */
    var proactiveBriefingEnabled: Boolean
        get() = bool("proactive_briefing_enabled", true)
        set(v) = putBool("proactive_briefing_enabled", v)

    var proactiveBriefingHour: Int
        get() = prefs.getInt("proactive_briefing_hour", 9).coerceIn(0, 23)
        set(v) = prefs.edit().putInt("proactive_briefing_hour", v.coerceIn(0, 23)).apply()

    var proactiveBriefingLastKey: String
        get() = str("proactive_briefing_last_key")
        set(v) = put("proactive_briefing_last_key", v)

    var researchSkillsLastSyncAt: Long
        get() = prefs.getLong("research_skills_last_sync_at", 0L)
        set(v) = prefs.edit().putLong("research_skills_last_sync_at", v).apply()

    var researchSkillsCount: Int
        get() = prefs.getInt("research_skills_count", 0)
        set(v) = prefs.edit().putInt("research_skills_count", v).apply()

    var usdTry: Double
        get() = str("usd_try", "42.0").toDoubleOrNull() ?: 42.0
        set(v) = put("usd_try", v.toString())

    var priceOverrides: String
        get() = str("price_overrides")
        set(v) = put("price_overrides", v)

    var tokenPreview: Boolean
        get() = bool("token_preview", true)
        set(v) = putBool("token_preview", v)

    // Models fetched from the APIs, as "provider/model" lines.
    // When the model lists were last fetched (daily background refresh).
    var catalogAt: Long
        get() = prefs.getLong("catalog_at", 0L)
        set(v) = prefs.edit().putLong("catalog_at", v).apply()

    var modelCatalog: List<String>
        get() = str("model_catalog").lines().filter { it.isNotBlank() }
        set(v) = put("model_catalog", v.distinct().joinToString("\n"))

    // ---- Per-role thinking (minimal | low | medium | high) ----

    var thinkingArchitect: String
        get() = str("thinking_architect", "medium")
        set(v) = put("thinking_architect", v)

    var thinkingEditor: String
        get() = str("thinking_editor", "minimal")
        set(v) = put("thinking_editor", v)

    // ---- Cache-friendly history and caching policy ----

    /** Uncompacted history (characters) that may accumulate before one bulk compaction. */
    var compactTailChars: Int
        get() = prefs.getInt("compact_tail_chars", 80_000)
        set(v) = prefs.edit().putInt("compact_tail_chars", v.coerceIn(20_000, 2_000_000)).apply()

    /** Use explicit caching only when the measured implicit hit rate is low. */
    var explicitCacheAuto: Boolean
        get() = bool("explicit_cache_auto", true)
        set(v) = putBool("explicit_cache_auto", v)

    /** Gemini Flex tier: 50% cheaper, minutes of latency, best-effort capacity. */
    var economyMode: Boolean
        get() = bool("economy_mode", false)
        set(v) = putBool("economy_mode", v)

    /** Keep and use .coder/NOTES.md as persistent project memory. */
    var projectNotes: Boolean
        get() = bool("project_notes", true)
        set(v) = putBool("project_notes", v)

    /** "provider/model" between editor and architect for failed edits; blank = automatic, "none" = skip. */
    var escalationModel: String
        get() = str("escalation_model")
        set(v) = put("escalation_model", v.trim())

    /** Standard (non-Flex) model requests fail with a clear message after this many seconds. */
    var requestTimeoutSec: Int
        get() = prefs.getInt("request_timeout_sec", 180)
        set(v) = prefs.edit().putInt("request_timeout_sec", v.coerceIn(30, 900)).apply()

    // Architect first tries to plan in one call (map + context, no read tools).
    // Executor self-repair attempts per file group before the run pauses for the user (never the architect).
    var maxExecutorRetries: Int
        get() = prefs.getInt("max_executor_retries", 10).coerceIn(1, 15)
        set(v) = prefs.edit().putInt("max_executor_retries", v.coerceIn(1, 15)).apply()

    var architectSingleShot: Boolean
        get() = bool("architect_single_shot", true)
        set(v) = putBool("architect_single_shot", v)

    /** "provider/model" used as architect for requests Decision 1 rates below medium difficulty; blank = off. */
    var architectModelMedium: String
        get() = str("architect_model_medium", "")
        set(v) = put("architect_model_medium", v.trim())

    /** Slash-command prompt templates (name without "/", text). Defaults until the user edits them. */
    var promptTemplates: List<Pair<String, String>>
        get() {
            val raw = prefs.getString("prompt_templates", null) ?: return DEFAULT_TEMPLATES
            return runCatching {
                val arr = org.json.JSONArray(raw)
                (0 until arr.length()).map { arr.getJSONObject(it).let { o -> o.getString("name") to o.getString("text") } }
            }.getOrDefault(DEFAULT_TEMPLATES)
        }
        set(v) {
            val arr = org.json.JSONArray()
            v.forEach { (n, t) ->
                arr.put(
                    org.json
                        .JSONObject()
                        .put("name", n)
                        .put("text", t),
                )
            }
            put("prompt_templates", arr.toString())
        }

    /** "spatial" (Tessera Spatial Pastel default), "oled", "dark", "light" or "system". */
    var themeMode: String
        get() = str("theme_mode", "spatial")
        set(v) = put("theme_mode", v)

    /** AGSL Sapphire Studio kalite modu: FULL_120HZ (default), BALANCED_60HZ, POWER_SAVE_0FPS. */
    var agslQualityMode: com.suarez.coder.ui.shader.AgslQualityMode
        get() =
            com.suarez.coder.ui.shader.AgslQualityMode
                .from(str("agsl_quality_mode", "FULL_120HZ"))
        set(v) = put("agsl_quality_mode", v.name)

    /** Kalıcı ham kalite modu adı (bilinmeyen değerler de olduğu gibi okunur). */
    val agslQualityModeName: String
        get() = str("agsl_quality_mode", "FULL_120HZ")

    // ---- Output limits ----

    /** "Sadece Diff (Açıklamasız Mod)" */
    var terseMode: Boolean
        get() = bool("terse_mode", true)
        set(v) = putBool("terse_mode", v)

    var maxOutArchitect: Int
        get() = prefs.getInt("max_out_architect", 32_768)
        set(v) = prefs.edit().putInt("max_out_architect", v.coerceIn(256, MAX_OUTPUT)).apply()

    var maxOutEditor: Int
        get() = prefs.getInt("max_out_editor", 32_768)
        set(v) = prefs.edit().putInt("max_out_editor", v.coerceIn(256, MAX_OUTPUT)).apply()

    var maxOutAgent: Int
        get() = prefs.getInt("max_out_agent", 32_768)
        set(v) = prefs.edit().putInt("max_out_agent", v.coerceIn(256, MAX_OUTPUT)).apply()

    // ---- Cache threshold, repo map ----

    var cacheMinTokens: Int
        get() = prefs.getInt("cache_min_tokens", 32_000)
        set(v) = prefs.edit().putInt("cache_min_tokens", v.coerceIn(1_024, 1_000_000)).apply()

    var repoMapForArchitect: Boolean
        get() = bool("repo_map_architect", true)
        set(v) = putBool("repo_map_architect", v)

    // ---- Local + cheap router ----

    /** "provider/model" for tier-2 classification; blank = cheapest suitable model from the catalog. */
    var routerModel: String
        get() = str("router_model")
        set(v) = put("router_model", v.trim())

    var useDecision1: Boolean
        get() = bool("use_decision1", true)
        set(v) = putBool("use_decision1", v)

    // ---- Smart routing (Gemini Decision 1) ----

    var smartRouting: Boolean
        get() = bool("smart_routing", false)
        set(v) = putBool("smart_routing", v)

    var decisionModel: String
        get() = str("decision_model", "gemini-decision-1")
        set(v) = put("decision_model", v.trim())

    // ---- Self-improvement manager (learned model choice, exams, earned autonomy) ----

    /** 1 = only proposes; 2 = applies data changes (models, prompts, skills) that won an exam; 3 = also merges self-PRs that pass the gates. */
    var autonomyLevel: Int
        get() = prefs.getInt("autonomy_level", 1).coerceIn(1, 3)
        set(v) = prefs.edit().putInt("autonomy_level", v.coerceIn(1, 3)).apply()

    /** 0 = best quality whatever it costs … 1 = cheapest that still works. */
    var costWeight: Double
        get() = str("cost_weight", "0.5").toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: 0.5
        set(v) = put("cost_weight", v.coerceIn(0.0, 1.0).toString())

    /** Models the manager may choose from ("provider/model"); fewer than two = the user's fixed choice. */
    var modelPool: List<String>
        get() = str("model_pool").lines().map { it.trim() }.filter { it.isNotBlank() }
        set(v) =
            put(
                "model_pool",
                v
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("\n"),
            )
    var learnedRouting: Boolean
        get() = bool("learned_routing", true)
        set(v) = putBool("learned_routing", v)
    var examWeeklyBudget: Double
        get() = str("exam_budget", "1.0").toDoubleOrNull()?.coerceIn(0.0, 20.0) ?: 1.0
        set(v) = put("exam_budget", v.coerceIn(0.0, 20.0).toString())
    var scoutEnabled: Boolean
        get() = bool("scout_enabled", true)
        set(v) = putBool("scout_enabled", v)

    /** The user's goal in their own words (shown in the manager card). */
    var managerGoal: String
        get() = str("manager_goal")
        set(v) = put("manager_goal", v.trim())

    // ---- Self-evolution ----

    var evoEnabled: Boolean
        get() = bool("evo_enabled", false)
        set(v) = putBool("evo_enabled", v)
    var evoMemory: Boolean
        get() = bool("evo_k1", true)
        set(v) = putBool("evo_k1", v)
    var evoRouting: Boolean
        get() = bool("evo_k2", true)
        set(v) = putBool("evo_k2", v)
    var evoSelfPr: Boolean
        get() = bool("evo_k3", true)
        set(v) = putBool("evo_k3", v)

    /** OPENROUTER or GEMINI. Independent of the chat provider and of the architect model. */
    var evoProvider: String
        get() = if (str("evo_provider", "OPENROUTER").equals("GEMINI", true)) "GEMINI" else "OPENROUTER"
        set(v) = put("evo_provider", if (v.equals("GEMINI", true)) "GEMINI" else "OPENROUTER")

    /** OpenRouter id of the isolated evolution model. Default is Nemotron. Does not write the architect model. */
    var evoModel: String
        get() = str("evo_model", "nvidia/nemotron-3-ultra")
        set(v) = put("evo_model", v.trim().removePrefix("openrouter/").ifBlank { "nvidia/nemotron-3-ultra" })

    /**
     * Evolution model as `provider/model` for any provider with a key (Qwen, NVIDIA NIM, Bedrock, Azure, DeepSeek, …).
     * Blank keeps the older OpenRouter / Gemini pair ([evoProvider], [evoModel], [evoGeminiModel]).
     */
    var evoModelRef: String
        get() = str("evo_model_ref", "")
        set(v) = put("evo_model_ref", v.trim())

    /** Gemini API model id used when [evoProvider] is GEMINI. Uses [geminiKey], not the architect model. */
    var evoGeminiModel: String
        get() = str("evo_gemini_model", "gemini-2.5-flash")
        set(v) = put("evo_gemini_model", v.trim().removePrefix("gemini/").ifBlank { "gemini-2.5-flash" })
    var evoDailyBudget: Double
        get() = str("evo_budget", "0.15").toDoubleOrNull() ?: 0.15
        set(v) = put("evo_budget", v.coerceIn(0.0, 10.0).toString())
    var evoWifiOnly: Boolean
        get() = bool("evo_wifi", false)
        set(v) = putBool("evo_wifi", v)

    /** Evolution v2: failure genome tracker, compiled pre-commit guards, adaptive harness tuner & replay bench. */
    var evoV2Enabled: Boolean
        get() = bool("evo_v2_enabled", true)
        set(v) = putBool("evo_v2_enabled", v)

    var compiledGuardsEnabled: Boolean
        get() = bool("evo_compiled_guards", true)
        set(v) = putBool("evo_compiled_guards", v)

    var adaptiveHarnessEnabled: Boolean
        get() = bool("evo_adaptive_harness", true)
        set(v) = putBool("evo_adaptive_harness", v)

    /** Per-model optimal 22-parameter presets across 11 model families + optional JSON overrides. */
    var modelPresetsEnabled: Boolean
        get() = bool("model_presets_enabled", true)
        set(v) = putBool("model_presets_enabled", v)

    var modelPresetOverrides: String
        get() = str("model_preset_overrides", "{}")
        set(v) = put("model_preset_overrides", v.trim().ifBlank { "{}" })

    fun presetFor(modelId: String): com.suarez.coder.llm.ModelPreset =
        com.suarez.coder.llm.ModelPresetRegistry
            .resolve(modelId, modelPresetOverrides.takeIf { modelPresetsEnabled })

    /** Distinct sessions required before a repeated failure may open a self-PR. */
    var clusterMinSessions: Int
        get() = prefs.getInt("cluster_min_sessions", 2).coerceIn(1, 20)
        set(v) = prefs.edit().putInt("cluster_min_sessions", v.coerceIn(1, 20)).apply()

    /** Cumulative wasted cost (USD) that also opens the self-PR gate. */
    var clusterMinCostUsd: Double
        get() = str("cluster_min_cost", "0.05").toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: 0.05
        set(v) = put("cluster_min_cost", v.coerceIn(0.0, 10.0).toString())

    /** Cost-to-green exploration for the implementer. Never changes the architect. */
    var ctgExperiments: Boolean
        get() = bool("ctg_experiments", true)
        set(v) = putBool("ctg_experiments", v)

    /** When set, the implementer stays on this model. Blank keeps cost-to-green selection. */
    var pinnedImplementer: String
        get() = str("pinned_implementer", "")
        set(v) = put("pinned_implementer", v.trim())

    /**
     * When on, the next commit the user already asked for also updates `.coder/NOTES.md`.
     * Off by default: nothing is committed on its own, and nothing is merged.
     */
    var syncProjectNotes: Boolean
        get() = bool("sync_project_notes", false)
        set(v) = putBool("sync_project_notes", v)

    /** Vague change requests get 1-3 short clarifying questions before any expensive planning. */
    var clarifyFirst: Boolean
        get() = bool("clarify_first", true)
        set(v) = putBool("clarify_first", v)

    /** Repo|tool pairs whose cloud workflow the user declined to install. */
    var workflowDeclined: Set<String>
        get() = str("workflow_declined").split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = put("workflow_declined", v.joinToString("\n"))

    /** Code index in GitHub Actions (ctags + usages) for precise references and reading single symbols. */
    var codeIndex: Boolean
        get() = bool("code_index", true)
        set(v) = putBool("code_index", v)

    /** Quick check also runs the tests that exercise the changed files. */
    var targetedTests: Boolean
        get() = bool("targeted_tests", true)
        set(v) = putBool("targeted_tests", v)

    /** Android evaluation drives the app with Maestro flows written from the acceptance criteria. */
    var androidUiTests: Boolean
        get() = bool("android_ui_tests", true)
        set(v) = putBool("android_ui_tests", v)

    /** Self-improvement may rewrite evolvable prompt sections (each rewrite must win an exam). */
    var promptEvolution: Boolean
        get() = bool("prompt_evolution", true)
        set(v) = putBool("prompt_evolution", v)

    /** Recurring successful procedures become skill candidates (tested by exams). */
    var procedureMining: Boolean
        get() = bool("procedure_mining", true)
        set(v) = putBool("procedure_mining", v)

    /** Choose models with the task context (contextual bandit) instead of per route only. */
    var contextualRouting: Boolean
        get() = bool("contextual_routing", true)
        set(v) = putBool("contextual_routing", v)

    /** Candidate edits per file group (1 = off) and when to make them: "risk" (predicted CI failure), "always", "off". */
    var candidates: Int
        get() = prefs.getInt("candidates", 3).coerceIn(1, 5)
        set(v) = prefs.edit().putInt("candidates", v.coerceIn(1, 5)).apply()
    var candidateTrigger: String
        get() = str("candidate_trigger", "risk")
        set(v) = put("candidate_trigger", v)

    /** Learn the risk of a red CI from the user's own commits (logistic regression on the phone). */
    var riskModel: Boolean
        get() = bool("risk_model", true)
        set(v) = putBool("risk_model", v)

    /** Predicted failure probability from which candidates are made. */
    var riskThreshold: Double
        get() = str("risk_threshold", "0.35").toDoubleOrNull()?.coerceIn(0.05, 0.95) ?: 0.35
        set(v) = put("risk_threshold", v.coerceIn(0.05, 0.95).toString())

    /** Skip the quick check for changes the trained risk model rates very safe. */
    var quickCheckAdaptive: Boolean
        get() = bool("quick_check_adaptive", true)
        set(v) = putBool("quick_check_adaptive", v)

    /** Measure how sure a plan is (independent guesses of the files) and ask when it is unclear. */
    var planUncertainty: Boolean
        get() = bool("plan_uncertainty", true)
        set(v) = putBool("plan_uncertainty", v)

    /** Overlap waits: tree/repo map load during routing, the next subtask is edited while CI runs, the evaluator runs with CI. */
    var pipelining: Boolean
        get() = bool("pipelining", true)
        set(v) = putBool("pipelining", v)

    /** Secrets and new dependencies (existence, look-alike names, known vulnerabilities) are checked before each commit. */
    var supplyChainCheck: Boolean
        get() = bool("supply_chain", true)
        set(v) = putBool("supply_chain", v)

    /** A red CI that looks transient (network, runner, a test known to flip) is re-run once before the agent "fixes" anything. */
    var flakyRetry: Boolean
        get() = bool("flaky_retry", true)
        set(v) = putBool("flaky_retry", v)

    /** Run the fixed evaluation set once after each app update (inside the weekly exam budget). */
    var evalOnUpdate: Boolean
        get() = bool("eval_on_update", true)
        set(v) = putBool("eval_on_update", v)

    /** A failing or overloaded model hands the call to the next model in the escalation order. */
    var failover: Boolean
        get() = bool("failover", true)
        set(v) = putBool("failover", v)

    /** Background work (self-improvement, queue) uses Gemini Flex (half price, may be slower). */
    var backgroundFlex: Boolean
        get() = bool("background_flex", true)
        set(v) = putBool("background_flex", v)

    /** Background jobs may use provider Flex / economic routing. Unsupported providers stay on the standard endpoint. */
    var flexArbitrage: Boolean
        get() = bool("flex_arbitrage", false)
        set(v) = putBool("flex_arbitrage", v)

    /** Cut a live answer that is looping, rambling, or rewriting a whole file. */
    var streamWatchdog: Boolean
        get() = bool("stream_watchdog", true)
        set(v) = putBool("stream_watchdog", v)

    /** Pack the most relevant symbols before the first coding call. */
    var turn0Pack: Boolean
        get() = bool("turn0_pack", true)
        set(v) = putBool("turn0_pack", v)

    /** Character cap of the Turn-0 pack. Symbols win over call sites, tests and rules. */
    var turn0CharCap: Int
        get() = prefs.getInt("turn0_char_cap", 14_000)
        set(v) = prefs.edit().putInt("turn0_char_cap", v.coerceIn(2_000, 80_000)).apply()

    /** Executor starts with low thinking and learned output caps; raised when it struggles. */
    var adaptiveBudget: Boolean
        get() = bool("adaptive_budget", true)
        set(v) = putBool("adaptive_budget", v)

    /** Restricts all model selections and automatic escalations to free models (:free or $0). */
    var freeOnlyMode: Boolean
        get() = bool("free_only_mode", false)
        set(v) = putBool("free_only_mode", v)

    // ---- Free Tier Mode (isolated; Normal Mode unchanged when disabled) ----

    /** Free Tier Mode: VPS jobs rotate only among configured free endpoints. Default off. */
    var freeTierModeEnabled: Boolean
        get() = bool("free_tier_mode_enabled", false)
        set(v) = putBool("free_tier_mode_enabled", v)

    /**
     * Include the Qwen flat-rate endpoint in the free pool when a Qwen key is configured. Default off (P2-5): the Qwen
     * Token Plan is a paid subscription, so it joins Free Tier Mode only when the user turns this on.
     */
    var freeTierIncludeQwenFlatRate: Boolean
        get() = bool("free_tier_include_qwen_v2", false)
        set(v) = putBool("free_tier_include_qwen_v2", v)

    /**
     * P2-5: the user says the Gemini key is a free AI Studio key. Default off, so a paid Gemini key is never used by
     * Free Tier Mode on the provider name alone.
     */
    var freeTierGeminiKeyIsFree: Boolean
        get() = bool("free_tier_gemini_key_is_free", false)
        set(v) = putBool("free_tier_gemini_key_is_free", v)

    /**
     * User-added OpenAI-compatible custom free endpoints as JSON array
     * (id,label,provider="CUSTOM_FREE",model,baseUrl,apiKey,rpmLimit,tpmLimit,priority,enabled).
     * Stored only in encrypted prefs; never logged.
     */
    var freeTierCustomEndpointsJson: String
        get() = str("free_tier_custom_endpoints", "[]")
        set(v) = put("free_tier_custom_endpoints", v.ifBlank { "[]" })

    /** Parsed custom free endpoints; malformed entries are skipped. */
    fun freeTierCustomEndpoints(): List<FreePoolEndpoint> =
        FreeTierCustomEndpointParser.parseFreeTierCustomEndpoints(freeTierCustomEndpointsJson)

    /**
     * Builds the free pool from configured keys only: NVIDIA NIM, AMD Token Lab, Gemini (OpenAI-compat),
     * OpenRouter `:free`, Qwen flat-rate (opt-in), plus CUSTOM_FREE user endpoints.
     * Paid providers (DeepSeek/Anthropic/Azure/Bedrock/OpenAI) are never included.
     * Returns empty when [freeTierModeEnabled] is false.
     */
    fun buildFreeTierPool(): List<FreePoolEndpoint> {
        if (!freeTierModeEnabled) return emptyList()
        val out = ArrayList<FreePoolEndpoint>()
        if (nvidiaNimKey.isNotBlank()) {
            out +=
                FreePoolEndpoint(
                    id = "nvidia-nim",
                    label = "NVIDIA NIM",
                    provider = "NVIDIA_NIM",
                    model = nvidiaNimModel.ifBlank { "nvidia/llama-3.3-nemotron-super-49b-v1.5" },
                    baseUrl = nvidiaNimBaseUrl,
                    apiKey = nvidiaNimKey,
                    rpmLimit = 40,
                    tpmLimit = 60_000,
                    priority = 0,
                )
        }
        if (amdTokenLabKey.isNotBlank()) {
            out +=
                FreePoolEndpoint(
                    id = "amd-tokenlab",
                    label = "AMD Token Lab",
                    provider = "AMD_TOKENLAB",
                    model = amdTokenLabModel.ifBlank { "DeepSeek-V4.1-Flash" },
                    baseUrl = amdTokenLabBaseUrl,
                    apiKey = amdTokenLabKey,
                    rpmLimit = 40,
                    tpmLimit = 60_000,
                    priority = 0,
                )
        }
        if (geminiKey.isNotBlank()) {
            out +=
                FreePoolEndpoint(
                    id = "gemini-free",
                    label = "Gemini Free",
                    provider = "GEMINI",
                    model = geminiModel.removePrefix("gemini/").ifBlank { "gemini-2.5-flash" },
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                    apiKey = geminiKey,
                    rpmLimit = 15,
                    tpmLimit = 250_000,
                    priority = 1,
                    verifiedFreeTier = freeTierGeminiKeyIsFree,
                )
        }
        if (openrouterKey.isNotBlank() && openrouterModel.endsWith(":free", ignoreCase = true)) {
            out +=
                FreePoolEndpoint(
                    id = "openrouter-free",
                    label = "OpenRouter Free",
                    provider = "OPENROUTER",
                    model = openrouterModel,
                    baseUrl = com.suarez.coder.llm.OpenRouterCatalog.BASE_URL,
                    apiKey = openrouterKey,
                    rpmLimit = 20,
                    tpmLimit = 50_000,
                    priority = 2,
                )
        }
        if (freeTierIncludeQwenFlatRate && qwenKey.isNotBlank()) {
            out +=
                FreePoolEndpoint(
                    id = "qwen-flat",
                    label = "Qwen Flat-Rate",
                    provider = "QWEN",
                    model = qwenModel,
                    baseUrl = qwenBaseUrl,
                    apiKey = qwenKey,
                    rpmLimit = 60,
                    tpmLimit = 100_000,
                    priority = 3,
                    // The user opted this flat-rate plan in explicitly with freeTierIncludeQwenFlatRate.
                    verifiedFreeTier = true,
                )
        }
        out += freeTierCustomEndpoints()
        return out
            .filter { FreeTierPoolRouter.isAllowedInFreeTier(it) }
            .distinctBy { it.id }
            .sortedBy { it.priority }
    }

    object FreeTierCustomEndpointParser {
        /** Parses CUSTOM_FREE endpoints; provider is forced to CUSTOM_FREE, malformed rows skipped. */
        fun parseFreeTierCustomEndpoints(json: String): List<FreePoolEndpoint> {
            val arr = runCatching { org.json.JSONArray(json.trim().ifBlank { "[]" }) }.getOrNull() ?: return emptyList()
            val out = ArrayList<FreePoolEndpoint>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim().ifBlank { o.optString("label").trim() }
                val model = o.optString("model").trim()
                val baseUrl = o.optString("baseUrl").trim().trimEnd('/')
                if (id.isBlank() || model.isBlank() || baseUrl.isBlank()) continue
                out +=
                    FreePoolEndpoint(
                        id = id,
                        label = o.optString("label").trim().ifBlank { id },
                        provider = "CUSTOM_FREE",
                        model = model,
                        baseUrl = baseUrl,
                        apiKey = o.optString("apiKey"),
                        rpmLimit = o.optInt("rpmLimit", 15).coerceAtLeast(0),
                        tpmLimit = o.optInt("tpmLimit", 60_000).coerceAtLeast(0),
                        priority = o.optInt("priority", 10),
                        enabled = o.optBoolean("enabled", true),
                    )
            }
            return out
        }

        /** Serializes endpoints to the persisted JSON shape (apiKey kept only in encrypted prefs). */
        fun freeTierCustomEndpointsToJson(endpoints: List<FreePoolEndpoint>): String {
            val arr = org.json.JSONArray()
            endpoints.forEach { ep ->
                arr.put(
                    org.json
                        .JSONObject()
                        .put("id", ep.id)
                        .put("label", ep.label)
                        .put("provider", "CUSTOM_FREE")
                        .put("model", ep.model)
                        .put("baseUrl", ep.baseUrl)
                        .put("apiKey", ep.apiKey)
                        .put("rpmLimit", ep.rpmLimit)
                        .put("tpmLimit", ep.tpmLimit)
                        .put("priority", ep.priority)
                        .put("enabled", ep.enabled),
                )
            }
            return arr.toString()
        }
    }

    /** Queue runs only between these local hours (start..end, may wrap midnight); -1 = any time. */
    var queueWindowStart: Int
        get() = prefs.getInt("queue_win_start", -1).coerceIn(-1, 23)
        set(v) = prefs.edit().putInt("queue_win_start", v.coerceIn(-1, 23)).apply()
    var queueWindowEnd: Int
        get() = prefs.getInt("queue_win_end", -1).coerceIn(-1, 23)
        set(v) = prefs.edit().putInt("queue_win_end", v.coerceIn(-1, 23)).apply()

    /** Warm the quick-check caches on the default branch once a day per repo. */
    var quickCheckWarm: Boolean
        get() = bool("quick_check_warm", true)
        set(v) = putBool("quick_check_warm", v)
    var quickCheckWarmedAt: String
        get() = str("quick_check_warmed")
        set(v) = put("quick_check_warmed", v)

    /** Prices of the watched models at the last check (PriceWatch JSON) and alerts the user dismissed. */
    var priceSnapshot: String
        get() = str("price_snapshot")
        set(v) = put("price_snapshot", v)
    var activePriceAlerts: Set<String>
        get() = str("price_alerts_active").split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = put("price_alerts_active", v.joinToString("\n"))
    var dismissedPriceAlerts: Set<String>
        get() = str("price_alerts_dismissed").split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = put("price_alerts_dismissed", v.joinToString("\n"))

    /** The user's ordered list of stronger models ("provider/model" per line): repairs climb it one by one. */
    var escalationChain: String
        get() = str("escalation_chain")
        set(v) = put("escalation_chain", v)

    /** "Until green": a red CI keeps the agent fixing; the same error twice moves up the escalation chain. */
    var untilGreen: Boolean
        get() = bool("until_green", true)
        set(v) = putBool("until_green", v)

    /** Red CI rounds in one task before the user is asked whether to go on. */
    var ciMaxRounds: Int
        get() = prefs.getInt("ci_max_rounds", 4).coerceIn(1, 10)
        set(v) = prefs.edit().putInt("ci_max_rounds", v.coerceIn(1, 10)).apply()

    // Auto-Ship: for user-initiated tasks only, run code, PR, CI, merge, version bump and APK
    // automatically. Never for evo-prefixed PRs. (Not a block comment: Kotlin nests /* */.)
    var autoShip: Boolean
        get() = bool("auto_ship", false)
        set(v) = putBool("auto_ship", v)

    /** Max automatic CI-fix rounds before giving up (1-5). */
    var maxCiHealAttempts: Int
        get() = prefs.getInt("max_ci_heal_attempts", 3).coerceIn(1, 5)
        set(v) = prefs.edit().putInt("max_ci_heal_attempts", v.coerceIn(1, 5)).apply()

    /** "auto" = bump version automatically on ship; "tag" = only tag a release on the existing tag flow. */
    var versionBumpMode: String
        get() = str("version_bump_mode", "auto")
        set(v) = put("version_bump_mode", v)

    /** A cheap model checks the architect's plan for missing callers/registrations before code is written. */
    var planCritic: Boolean
        get() = bool("plan_critic", true)
        set(v) = putBool("plan_critic", v)

    /** Remember how CI errors were fixed and hint the fix when the same error comes back. */
    var fixMemory: Boolean
        get() = bool("fix_memory", true)
        set(v) = putBool("fix_memory", v)

    /** Compile/type-check on a throwaway [skip ci] branch before each code commit (GitHub Actions, 1-5 min). */
    var quickCheck: Boolean
        get() = bool("quick_check", false)
        set(v) = putBool("quick_check", v)

    /** Repos where the user declined installing the quick-check workflow. */
    var quickCheckDeclined: Set<String>
        get() = str("quick_check_declined").split('\n').filter { it.isNotBlank() }.toSet()
        set(v) = put("quick_check_declined", v.joinToString("\n"))

    /** Full orchestrator on Android projects: emulator screenshots in GitHub Actions after CI passes. */
    var androidShots: Boolean
        get() = bool("android_shots", false)
        set(v) = putBool("android_shots", v)

    /** Run queued tasks unattended. */
    var queueEnabled: Boolean
        get() = bool("queue_enabled", true)
        set(v) = putBool("queue_enabled", v)

    var queueRequiresCharging: Boolean
        get() = bool("queue_charging", true)
        set(v) = putBool("queue_charging", v)

    var queueRequiresWifi: Boolean
        get() = bool("queue_wifi", true)
        set(v) = putBool("queue_wifi", v)

    /** Spending cap for one queued task. */
    var queueTaskBudget: Double
        get() = str("queue_task_budget", "0.5").toDoubleOrNull()?.coerceIn(0.05, 10.0) ?: 0.5
        set(v) = put("queue_task_budget", v.coerceIn(0.05, 10.0).toString())

    /** Issues labelled "coder" in the user's repos become queued tasks. */
    var issueWatch: Boolean
        get() = bool("issue_watch", false)
        set(v) = putBool("issue_watch", v)

    /** Weekly: the user's PR review comments become project rules (lessons). */
    var learnFromReviews: Boolean
        get() = bool("learn_reviews", true)
        set(v) = putBool("learn_reviews", v)

    /** fetch_live_docs: current library documentation (Context7, then the web). lookup_docs is an unlisted alias. */
    var docsLookup: Boolean
        get() = bool("docs_lookup", true)
        set(v) = putBool("docs_lookup", v)

    /** Optional Context7 API key (higher rate limits). */
    var context7Key: String
        get() = str("context7_key")
        set(v) = put("context7_key", v.trim())

    /** update_todos: the agent keeps a visible task list on multi-step work. */
    var todoList: Boolean
        get() = bool("todo_list", true)
        set(v) = putBool("todo_list", v)

    /** A cheap model checks every change right before it is committed. */
    var selfReview: Boolean
        get() = bool("self_review", true)
        set(v) = putBool("self_review", v)

    /** Successful earlier tasks similar to the request are given as a hint. */
    var similarTasks: Boolean
        get() = bool("similar_tasks", true)
        set(v) = putBool("similar_tasks", v)

    /** The branch head before the agent's first write is saved, so the chat can rewind to it. */
    var checkpoints: Boolean
        get() = bool("checkpoints", true)
        set(v) = putBool("checkpoints", v)

    /** semantic_search over an embedding index of the repo (Gemini key needed). */
    var semanticSearch: Boolean
        get() = bool("semantic_search", true)
        set(v) = putBool("semantic_search", v)

    /** User-defined modes (JSON list of CustomMode). */
    var customModes: String
        get() = str("custom_modes")
        set(v) = put("custom_modes", v)

    /** Name of the active custom mode; empty = automatic routing. */
    var activeMode: String
        get() = str("active_mode")
        set(v) = put("active_mode", v)

    /** Full orchestrator: two models build the same plan; the evaluator (or CI / reviewer) keeps the better one. */
    var bestOfTwo: Boolean
        get() = bool("best_of_two", false)
        set(v) = putBool("best_of_two", v)

    /** Full orchestrator: an evaluator tests the running app (web: Playwright in GitHub Actions) against the contract. */
    var evaluatorEnabled: Boolean
        get() = bool("evaluator_enabled", false)
        set(v) = putBool("evaluator_enabled", v)

    /** OrchestratorMode name; OFF keeps the normal flow untouched. */
    var orchestratorMode: String
        get() = str("orchestrator_mode", "OFF")
        set(v) = put("orchestrator_mode", v)

    var orchMaxParallel: Int
        get() = prefs.getInt("orch_max_parallel", 2).coerceIn(1, 3)
        set(v) = prefs.edit().putInt("orch_max_parallel", v.coerceIn(1, 3)).apply()

    /** Implementer A/B tactics. Off until the user enables them; the architect model is not an arm. */
    var abEnabled: Boolean
        get() = bool("ab_enabled", false)
        set(v) = putBool("ab_enabled", v)

    /** Proactive sentinel. Off by default. */
    var sentinelEnabled: Boolean
        get() = bool("sentinel_enabled", false)
        set(v) = putBool("sentinel_enabled", v)

    var sentinelHours: Int
        get() = prefs.getInt("sentinel_hours", 12).let { if (it == 6 || it == 24) it else 12 }
        set(v) = prefs.edit().putInt("sentinel_hours", if (v == 6 || v == 24) v else 12).apply()

    var sentinelRepos: String
        get() = str("sentinel_repos")
        set(v) =
            put(
                "sentinel_repos",
                v
                    .lines()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(5)
                    .joinToString("\n"),
            )

    var sentinelBudget: Double
        get() = str("sentinel_budget", "0.10").toDoubleOrNull()?.coerceIn(0.0, 5.0) ?: 0.10
        set(v) = put("sentinel_budget", v.coerceIn(0.0, 5.0).toString())

    var sentinelDraft: Boolean
        get() = bool("sentinel_draft", false)
        set(v) = putBool("sentinel_draft", v)

    var orchMaxReviewRounds: Int
        get() = prefs.getInt("orch_max_review_rounds", 2).coerceIn(0, 5)
        set(v) = prefs.edit().putInt("orch_max_review_rounds", v.coerceIn(0, 5)).apply()

    /** Automatically retry a failed DAG / sequential subtask before pausing for user confirmation. */
    var autoRetryFailedSubtask: Boolean
        get() = bool("auto_retry_failed_subtask", true)
        set(v) = putBool("auto_retry_failed_subtask", v)

    /** Max automatic recovery retries per failed subtask (1: editor self-retry, 2+: consult locked architect). */
    var maxSubtaskAutoRetries: Int
        get() = prefs.getInt("max_subtask_auto_retries", 2).coerceIn(0, 5)
        set(v) = prefs.edit().putInt("max_subtask_auto_retries", v.coerceIn(0, 5)).apply()

    /** "gemini", "openrouter" or "auto" (primary + backup). */
    var decisionProvider: String
        get() = str("decision_provider", "auto")
        set(v) = put("decision_provider", v)

    var openrouterDecisionModel: String
        get() = str("openrouter_decision_model", "typesafe/jev-1.14")
        set(v) = put("openrouter_decision_model", v.trim())

    var decisionTimeoutMs: Long
        get() = prefs.getLong("decision_timeout_ms", 2_000L)
        set(v) = prefs.edit().putLong("decision_timeout_ms", v.coerceIn(500L, 30_000L)).apply()

    /** Complex tasks wait for a spec card before code is written. Small tasks never wait. */
    var specApproval: Boolean
        get() = bool("spec_approval", false)
        set(v) = putBool("spec_approval", v)

    var visualQa: Boolean
        get() = bool("visual_qa", true)
        set(v) = putBool("visual_qa", v)

    var adversarialCritic: Boolean
        get() = bool("adversarial_critic", true)
        set(v) = putBool("adversarial_critic", v)

    /** 3 yürütme modu: ZERO_VPS_ACTIONS, HYBRID_PHONE_VPS (varsayılan), VPS_PERSISTENT. */
    var executionMode: com.suarez.coder.execution.ExecutionMode
        get() {
            val saved = str("execution_mode")
            if (saved.isNotBlank()) {
                return com.suarez.coder.execution.ExecutionMode
                    .fromIdOrName(saved)
            }
            if (prefs.contains("execution_backend") && str("execution_backend") == "github") {
                return com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS
            }
            return com.suarez.coder.execution.ExecutionMode.HYBRID_PHONE_VPS
        }
        set(v) {
            put("execution_mode", v.name)
            put(
                "execution_backend",
                if (v == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS) "github" else "sandbox",
            )
        }

    /** "github" (default) or "sandbox". An unreachable sandbox falls back to GitHub Actions. */
    var executionBackend: String
        get() = str("execution_backend", "github").let { if (it == "sandbox") it else "github" }
        set(v) {
            val clean = if (v == "sandbox") "sandbox" else "github"
            put("execution_backend", clean)
            if (clean == "github") {
                put("execution_mode", com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS.name)
            } else if (executionMode == com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS) {
                put("execution_mode", com.suarez.coder.execution.ExecutionMode.HYBRID_PHONE_VPS.name)
            }
        }

    /** Sandbox backend'te her kod commit'inden önce sıcak VPS derlemesi (preflight) çalışsın. */
    var sandboxPreflightCompile: Boolean
        get() = bool("sandbox_preflight_compile", true)
        set(v) = putBool("sandbox_preflight_compile", v)

    /** Yazıcı modelden farklı bir ücretsiz aile 3 maddelik hızlı diff denetimi yapsın. */
    var crossModelFreeAudit: Boolean
        get() = bool("cross_model_free_audit", true)
        set(v) = putBool("cross_model_free_audit", v)

    /** Best-of-N aday sayısı (1-3). */
    var freeBestOfN: Int
        get() = prefs.getInt("free_best_of_n", 2).coerceIn(1, 3)
        set(v) = prefs.edit().putInt("free_best_of_n", v.coerceIn(1, 3)).apply()

    /**
     * Sıcak VPS adresi (`https://<ip>.sslip.io`).
     * Cloud Run wake yanıtındaki yeni IP buraya yazılır. Ayrı bir `vpsUrl` alanı yoktur.
     */
    var sandboxUrl: String
        get() = str("sandbox_url")
        set(v) = put("sandbox_url", v.trim())

    var sandboxWakeUrl: String
        get() = str("sandbox_wake_url")
        set(v) = put("sandbox_wake_url", v.trim())

    var sandboxToken: String
        get() = str("sandbox_token")
        set(v) = put("sandbox_token", v.trim())

    /** User-picked on-device model. Empty means the heuristic fallback. Never an APK asset. */
    var tier0ModelPath: String
        get() = str("tier0_model")
        set(v) = put("tier0_model", v.trim())

    var tier0Redact: Boolean
        get() = bool("tier0_redact", true)
        set(v) = putBool("tier0_redact", v)

    var tier0Voice: Boolean
        get() = bool("tier0_voice", true)
        set(v) = putBool("tier0_voice", v)

    var tier0Classify: Boolean
        get() = bool("tier0_classify", true)
        set(v) = putBool("tier0_classify", v)

    /** On-device shields (NPU screen). Each one is fail-open and defaults on. */
    var guardSecretMask: Boolean
        get() = bool("guard_secret_mask", true)
        set(v) = putBool("guard_secret_mask", v)

    var guardDuplicateWarn: Boolean
        get() = bool("guard_duplicate_warn", true)
        set(v) = putBool("guard_duplicate_warn", v)

    var guardJobDigest: Boolean
        get() = bool("guard_job_digest", true)
        set(v) = putBool("guard_job_digest", v)

    var guardIntentRoute: Boolean
        get() = bool("guard_intent_route", true)
        set(v) = putBool("guard_intent_route", v)

    /** On-demand EmbeddingGemma 2 unified LiteRT-LM (.litertlm) URL (never bundled in APK). */
    var embeddingGemmaModelUrl: String
        get() {
            val saved = str("embedding_gemma_model_url")
            if (saved.isNotBlank()) {
                return com.suarez.coder.memory.OnDeviceEmbeddingManager
                    .resolveModelUrl(saved)
            }
            val legacy = str("embedding_gemma_text_url")
            return com.suarez.coder.memory.OnDeviceEmbeddingManager
                .resolveModelUrl(legacy)
        }
        set(v) =
            put(
                "embedding_gemma_model_url",
                com.suarez.coder.memory.OnDeviceEmbeddingManager
                    .resolveModelUrl(v),
            )

    var embeddingGemmaEnabled: Boolean
        get() = bool("embedding_gemma_enabled", embeddingGemmaTextEnabled)
        set(v) {
            putBool("embedding_gemma_enabled", v)
            embeddingGemmaTextEnabled = v
            embeddingGemmaVisionEnabled = v
        }

    /** Legacy key preserved for backward compatibility; defaults to ONNX INT8 URL. */
    var embeddingGemmaTextUrl: String
        get() =
            com.suarez.coder.memory.OnDeviceEmbeddingManager.resolveModelUrl(
                str(
                    "embedding_gemma_text_url",
                    com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_MINILM_URL,
                ),
            )
        set(v) = put("embedding_gemma_text_url", v.trim())

    /** Legacy key preserved for backward compatibility; defaults to ONNX INT8 URL. */
    var embeddingGemmaVisionUrl: String
        get() =
            com.suarez.coder.memory.OnDeviceEmbeddingManager.resolveModelUrl(
                str(
                    "embedding_gemma_vision_url",
                    com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_MINILM_URL,
                ),
            )
        set(v) = put("embedding_gemma_vision_url", v.trim())

    var embeddingGemmaTextEnabled: Boolean
        get() = bool("embedding_gemma_text_enabled", true)
        set(v) = putBool("embedding_gemma_text_enabled", v)

    var embeddingGemmaVisionEnabled: Boolean
        get() = bool("embedding_gemma_vision_enabled", true)
        set(v) = putBool("embedding_gemma_vision_enabled", v)

    var embeddingGemmaLastAccelerator: String
        get() = str("embedding_gemma_last_accel", "NONE")
        set(v) = put("embedding_gemma_last_accel", v.trim())

    /** EmbeddingGemma 2 çıktı boyutu: tam kalite 768-dim (varsayılan) veya Matryoshka 256-dim. */
    var embeddingGemmaTargetDim: Int
        get() =
            com.suarez.coder.memory.OnDeviceEmbeddingManager.normalizeTargetDimension(
                prefs.getInt(
                    "embedding_gemma_target_dim",
                    com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS,
                ),
            )
        set(v) =
            prefs
                .edit()
                .putInt(
                    "embedding_gemma_target_dim",
                    com.suarez.coder.memory.OnDeviceEmbeddingManager
                        .normalizeTargetDimension(v),
                ).apply()

    /** İndirilebilir EmbeddingGemma 2 Vision Tower (.onnx) URL'si (APK içine gömülmez). */
    var embeddingGemmaVisionOnnxUrl: String
        get() =
            str(
                "embedding_gemma_vision_onnx_url",
                com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_GEMMA2_VISION_ONNX_URL,
            ).ifBlank { com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_GEMMA2_VISION_ONNX_URL }
        set(v) =
            put(
                "embedding_gemma_vision_onnx_url",
                v.trim().ifBlank { com.suarez.coder.memory.OnDeviceEmbeddingManager.DEFAULT_GEMMA2_VISION_ONNX_URL },
            )

    var embeddingGemmaVisionTowerEnabled: Boolean
        get() = bool("embedding_gemma_vision_tower_enabled", true)
        set(v) = putBool("embedding_gemma_vision_tower_enabled", v)

    var mcpServers: String
        get() = str("mcp_servers", "[]")
        set(v) = put("mcp_servers", v)

    var mcpTools: String
        get() = str("mcp_tools", "[]")
        set(v) = put("mcp_tools", v)

    /** Optional official llms.txt or docs URL used by fetch_live_docs. */
    var docsLlmsUrl: String
        get() = str("docs_llms_url")
        set(v) = put("docs_llms_url", v.trim())

    // ---- Selected context files ----

    var contextRepo: String
        get() = str("context_repo")
        set(v) = put("context_repo", v.trim())

    var contextRef: String
        get() = str("context_ref")
        set(v) {
            put("context_ref", v.trim())
            updateActive { it.copy(contextRef = v.trim()) }
        }

    var contextFiles: List<String>
        get() = str("context_files").lines().filter { it.isNotBlank() }
        set(v) {
            put("context_files", v.distinct().joinToString("\n"))
            updateActive { it.copy(contextFiles = v.distinct()) }
        }

    // ---- Project profiles ----
    // The active profile is mirrored into defaultRepo / customInstructions / context*: everything that reads those
    // keeps working, and every write to them is also stored in the active profile.

    var defaultBranch: String
        get() = str("default_branch")
        set(v) {
            put("default_branch", v.trim())
            updateActive { it.copy(branch = v.trim()) }
        }

    val activeProfileId: String get() = str("active_profile")

    /** All profiles; on first use the current repo/instructions/context become the first profile. */
    fun profiles(): List<ProjectProfile> {
        val stored = ProfileJson.fromJson(str("profiles", "[]"))
        if (stored.isNotEmpty()) return stored
        val first =
            ProjectProfile(
                repo = defaultRepo,
                branch = str("default_branch"),
                instructions = customInstructions,
                contextRef = contextRef,
                contextFiles = contextFiles,
            )
        put("profiles", ProfileJson.toJson(listOf(first)))
        put("active_profile", first.id)
        return listOf(first)
    }

    fun activeProfile(): ProjectProfile = profiles().let { list -> list.firstOrNull { it.id == activeProfileId } ?: list.first() }

    private fun saveProfiles(list: List<ProjectProfile>) = put("profiles", ProfileJson.toJson(list))

    private fun updateActive(change: (ProjectProfile) -> ProjectProfile) {
        val list = ProfileJson.fromJson(str("profiles", "[]"))
        if (list.isEmpty()) return // not migrated yet: profiles() will copy the current values
        val id = activeProfileId
        saveProfiles(list.map { if (it.id == id) change(it) else it })
    }

    /** Makes [id] active and copies its values into the mirrored settings. */
    fun activateProfile(id: String) {
        val p = profiles().firstOrNull { it.id == id } ?: return
        put("active_profile", p.id)
        put("default_repo", p.repo)
        put("default_branch", p.branch)
        put("custom_instructions", p.instructions)
        put("context_repo", "")
        put("context_ref", p.contextRef)
        put("context_files", p.contextFiles.joinToString("\n"))
        if (p.architectModel.isNotBlank()) architectModel = p.architectModel
        if (p.editorModel.isNotBlank()) editorModel = p.editorModel
    }

    /** Adds or replaces a profile (matched by id). */
    fun upsertProfile(p: ProjectProfile) {
        val list = profiles()
        saveProfiles(if (list.any { it.id == p.id }) list.map { if (it.id == p.id) p else it } else list + p)
        if (p.id == activeProfileId) activateProfile(p.id)
    }

    fun deleteProfile(id: String) {
        val rest = profiles().filter { it.id != id }
        if (rest.isEmpty()) return // keep at least one
        saveProfiles(rest)
        if (id == activeProfileId) activateProfile(rest.first().id)
    }

    /** Pinned Konsey group chat roster + chairman JSON (independent of locked RoleRoutingMatrix bindings). */
    /**
     * P35b: Konsey reads "kaynak:" lines and GitHub links in a message (and attached files) as a read-only review
     * pack. On by default because nothing changes until a message carries a source; off restores the old path.
     */
    var konseyEvidenceEnabled: Boolean
        get() = prefs.getBoolean("konsey_evidence_enabled", true)
        set(v) = prefs.edit().putBoolean("konsey_evidence_enabled", v).apply()

    var konseyConfigJson: String
        get() = str("konsey_config_json", "")
        set(v) = put("konsey_config_json", v)

    /** Opt-in Unified Omni-Bot (@tessera) deterministic capability router in chat sessions. */
    var omniRouterEnabled: Boolean
        get() = prefs.getBoolean("omni_router_enabled", false)
        set(v) = prefs.edit().putBoolean("omni_router_enabled", v).apply()

}
