package com.suarez.coder.bots

import com.suarez.coder.data.RoleEndpointBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Manus Cue: Benzersiz kimlik, @handle ve günlük cüzdan/araç sınırları olan bot kimlik profili.
 */
data class BotIdentityProfile(
    val id: String,
    val handle: String,
    val displayName: String,
    val role: String,
    val readOnly: Boolean = false,
    val allowedTools: Set<String> = emptySet(),
    val dailyTokenCap: Long = BotProfile.DEFAULT_DAILY_TOKEN_CAP,
    val dailyUsdCap: Double = BotProfile.DEFAULT_DAILY_USD_CAP,
    val walletSpentToday: Double = 0.0,
    val tokensSpentToday: Long = 0L,
    val walletDayKey: String = "",
    val endpointBinding: RoleEndpointBinding? = null,
) {
    fun normalized(): BotIdentityProfile = copy(
        handle = normalizeHandle(handle.ifBlank { displayName }),
        role = role.trim().ifBlank { displayName },
        walletSpentToday = walletSpentToday.coerceAtLeast(0.0),
        tokensSpentToday = tokensSpentToday.coerceAtLeast(0L),
        endpointBinding = endpointBinding?.normalized()?.takeIf { it.modelId.isNotBlank() },
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("handle", normalizeHandle(handle))
        .put("displayName", displayName)
        .put("role", role)
        .put("readOnly", readOnly)
        .put("allowedTools", JSONArray(allowedTools.sorted()))
        .put("dailyTokenCap", dailyTokenCap)
        .put("dailyUsdCap", dailyUsdCap)
        .put("walletSpentToday", walletSpentToday)
        .put("tokensSpentToday", tokensSpentToday)
        .put("walletDayKey", walletDayKey)
        .apply {
            endpointBinding?.takeIf { it.modelId.isNotBlank() }?.let { put("endpointBinding", it.toJson()) }
        }

    companion object {
        fun normalizeHandle(raw: String): String {
            val cleaned = raw.trim()
                .removePrefix("@")
                .lowercase(Locale.ROOT)
                .replace('ı', 'i')
                .replace('İ', 'i')
                .replace('ş', 's')
                .replace('ğ', 'g')
                .replace('ü', 'u')
                .replace('ö', 'o')
                .replace('ç', 'c')
                .replace(Regex("[^a-z0-9_-]+"), "-")
                .trim('-')
                .ifBlank { "bot" }
            return "@$cleaned"
        }

        fun fromJson(obj: JSONObject): BotIdentityProfile = BotIdentityProfile(
            id = obj.optString("id"),
            handle = obj.optString("handle"),
            displayName = obj.optString("displayName"),
            role = obj.optString("role"),
            readOnly = obj.optBoolean("readOnly", false),
            allowedTools = buildSet {
                val arr = obj.optJSONArray("allowedTools")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            },
            dailyTokenCap = obj.optLong("dailyTokenCap", BotProfile.DEFAULT_DAILY_TOKEN_CAP),
            dailyUsdCap = obj.optDouble("dailyUsdCap", BotProfile.DEFAULT_DAILY_USD_CAP),
            walletSpentToday = obj.optDouble("walletSpentToday", 0.0),
            tokensSpentToday = obj.optLong("tokensSpentToday", 0L),
            walletDayKey = obj.optString("walletDayKey", ""),
            endpointBinding = RoleEndpointBinding.fromJson(obj.optJSONObject("endpointBinding")),
        ).normalized()
    }
}

/**
 * 5. slot: Yalnızca araştırma yapan, salt-okunur Araştırmacı Bot tanımı ve HARD POLICY araç listeleri.
 */
object ResearcherBotProfile {
    const val BOT_ID = "template-researcher-bot"
    const val HANDLE = "@arastirmaci"

    /** ResearcherBot'un erişebildiği salt-okunur araştırma ve okuma araçları. */
    val ALLOWED_TOOLS: Set<String> = setOf(
        "fetch_md",
        "web_search",
        "web_fetch",
        "lookup_docs",
        "fetch_live_docs",
        "github_list_repos",
        "github_get_tree",
        "github_read_file",
        "github_read_files",
        "github_search_code",
        "github_releases",
        "github_api",
        "ci_errors",
        "load_skill",
        "research_load_skill",
        "research_save_report",
        "semantic_search",
        "find_references",
        "read_symbol",
        "github_list_symbols",
        "github_find_impact",
        "lsp_query",
        "discover_tools",
    )

    /** Fiziksel olarak yasaklı tüm yazma / değiştirme / merge araçları. */
    val FORBIDDEN_WRITE_TOOLS: Set<String> = setOf(
        "write_file",
        "github_write_files",
        "replace_lines",
        "patch_file",
        "apply_diff",
        "github_apply_diff",
        "git_commit",
        "github_create_branch",
        "github_create_pr",
        "github_create_pull_request",
        "github_merge_pull_request",
        "github_run_workflow",
        "run_cloud_tool",
        "codemod",
        "mutation_test",
        "build_apk",
        "code_mod_rename_symbol",
        "code_mod_update_imports",
        "code_mod_move_file",
        "run_batch_script",
        "vps_visual_qa",
        "parallel_swarm",
        "shell_write",
        "ci_wait",
        "run_shell",
        "apply_patch",
        "run_gradle",
        "git_inspect",
        "list_files",
    )

    fun create(defaultRepo: String = ""): BotProfile = BotProfile(
        id = BOT_ID,
        name = "Araştırmacı Bot",
        handle = HANDLE,
        role = "Salt-Okunur Araştırmacı",
        roleInstruction = "Yalnızca salt-okunur araştırma yap; last30days ve bilimsel literatür becerilerini tembel indeks üzerinden yükle. " +
            "Raporu açık, açıklayıcı Türkçe bir makale olarak yaz. Okuyucu konuyu ilk kez görüyormuş gibi anlat; ham URL yığını, teknik önek ve jargon yığma. " +
            "Makale şu bölüm başlıklarını bu sırayla kullansın: " +
            "\"## Özet\" (3-5 cümle), \"## Öne Çıkan Gelişmeler ve Neden Önemli?\", \"## Projemize Etkisi\", \"## Önerilen Aksiyonlar\". " +
            "Her önemli iddiayı kaynak, tarih ve güven derecesiyle destekle. URL'leri gövdeye dizme; research_save_report kaynak alanına yaz. " +
            "Kalın vurgu (**…**) ve maddeler (- …) yalnızca gerektiğinde. Asla kod yazma veya repo değiştirme.",
        defaultRepo = defaultRepo,
        branchPrefix = "research/",
        workerModelPolicy = WorkerModelPolicy.BALANCED,
        autonomyLevel = AutonomyLevel.AUTONOMOUS,
        maxBudgetUsd = 1.50,
        maxSupervisorTurns = 12,
        autoAskArchitect = false,
        architectEscalationFailures = 2,
        maxCiRetries = 0,
        preferredSkillCategories = setOf(SkillCategory.ARCHITECTURE, SkillCategory.SECURITY),
        notifyOnlyOnFinalOrPause = true,
        allowAutoMerge = false,
        readOnly = true,
        allowedTools = ALLOWED_TOOLS,
        preferVpsPersistent = false,
        enableShellTool = false,
        maxWorkerTurns = BotProfile.MIN_WORKER_TURNS,
        dailyTokenCap = 250_000L,
        dailyUsdCap = 2.00,
    ).sanitized()
}

/**
 * Ortak Grup Odası @Mention yönlendiricisi.
 * Örn: "@arastirmaci son 30 günün Android AGSL yeniliklerini tara"
 */
object BotMentionRouter {
    private val MENTION_RE = Regex("@([A-Za-z0-9_\\-çğıöşüÇĞİÖŞÜ]+)")

    data class MentionMatch(
        val bot: BotProfile,
        val matchedHandle: String,
        val cleanPrompt: String,
    )

    fun resolve(message: String, bots: List<BotProfile>): MentionMatch? {
        val m = MENTION_RE.find(message) ?: return null
        val requested = BotIdentityProfile.normalizeHandle(m.groupValues[1])
        val target = bots.firstOrNull { bot ->
            val safe = bot.sanitized()
            safe.handle.equals(requested, ignoreCase = true) ||
                BotIdentityProfile.normalizeHandle(safe.name).equals(requested, ignoreCase = true) ||
                aliasMatch(requested, safe)
        } ?: return null
        val stripped = message.replaceFirst(m.value, "").trim()
            .ifBlank { message.trim() }
        return MentionMatch(
            bot = target.sanitized(),
            matchedHandle = requested,
            cleanPrompt = stripped,
        )
    }

    private fun aliasMatch(handle: String, bot: BotProfile): Boolean {
        val id = bot.id.lowercase(Locale.ROOT)
        return when (handle) {
            "@kodcu", "@feature" -> id == "template-feature-builder"
            "@evrim", "@evo" -> id == "template-self-evo-free"
            "@ci", "@fixer" -> id == "template-ci-bug-fixer"
            "@testci", "@qa", "@test" -> id == "template-test-qa"
            "@arastirmaci", "@researcher" -> id == ResearcherBotProfile.BOT_ID || bot.readOnly
            "@tessera", "@omni", "@omnibot" -> OmniBotProfile.isOmni(bot)
            else -> false
        }
    }
}
