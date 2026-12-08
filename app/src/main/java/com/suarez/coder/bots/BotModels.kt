package com.suarez.coder.bots

import com.suarez.coder.data.RoleEndpointBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class WorkerModelPolicy(val label: String) {
    FREE_ONLY("Ücretsiz"),
    BALANCED("Dengeli"),
    FRONTIER("Frontier"),
}

enum class AutonomyLevel(val label: String) {
    SUPERVISED("Denetimli"),
    AUTONOMOUS("Tam Otonom"),
}

enum class SkillCategory(val label: String) {
    ANDROID_COMPOSE("Android/Compose"),
    KOTLIN_GRADLE("Kotlin/Gradle"),
    CI_DEVOPS("CI/DevOps"),
    ARCHITECTURE("Mimari"),
    TESTING("Test"),
    SECURITY("Güvenlik"),
    SELF_EVO("Öz-Evrim"),
}

data class BotMemoryFact(
    val id: String = UUID.randomUUID().toString().take(8),
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(obj: JSONObject): BotMemoryFact = BotMemoryFact(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
            text = obj.optString("text"),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
        )
    }
}

data class BotProfile(
    val id: String = UUID.randomUUID().toString().take(12),
    val name: String,
    val roleInstruction: String,
    val defaultRepo: String = "",
    val branchPrefix: String = "bot/",
    val supervisorModelId: String = "",
    val workerModelPolicy: WorkerModelPolicy = WorkerModelPolicy.BALANCED,
    val autonomyLevel: AutonomyLevel = AutonomyLevel.AUTONOMOUS,
    val maxBudgetUsd: Double = 2.0,
    val maxSupervisorTurns: Int = 15,
    val autoAskArchitect: Boolean = true,
    val architectEscalationFailures: Int = 2,
    val maxCiRetries: Int = 3,
    val preferredSkillCategories: Set<SkillCategory> = emptySet(),
    val notifyOnlyOnFinalOrPause: Boolean = true,
    val allowAutoMerge: Boolean = false,
    val persistentMemory: List<BotMemoryFact> = emptyList(),
    val handle: String = "",
    val role: String = "",
    val readOnly: Boolean = false,
    val allowedTools: Set<String> = emptySet(),
    val dailyTokenCap: Long = DEFAULT_DAILY_TOKEN_CAP,
    val dailyUsdCap: Double = DEFAULT_DAILY_USD_CAP,
    val walletSpentToday: Double = 0.0,
    val tokensSpentToday: Long = 0L,
    val walletDayKey: String = "",
    val endpointBinding: RoleEndpointBinding? = null,
    /** Coding bots run on the persistent VPS worktree motor when a sandbox URL is configured. */
    val preferVpsPersistent: Boolean = true,
    /** `run_shell` inside the isolated worktree. Forced off for read-only bots. */
    val enableShellTool: Boolean = true,
    /** Worker turn ceiling on :vps-runner. Clamped to 10..200. */
    val maxWorkerTurns: Int = DEFAULT_WORKER_TURNS,
    /** Rebase onto the base branch before push. Forced off when read-only. */
    val autoRebase: Boolean = true,
    /** Poll GitHub Actions until green, then repair. Forced off when read-only. */
    val waitForCi: Boolean = true,
    /** Red-CI repair pushes. Clamped to 0..5. */
    val maxCiRepairCycles: Int = DEFAULT_CI_REPAIR_CYCLES,
) {
    /** Clamps numeric bounds and enforces immutable safety invariants (allowAutoMerge is ALWAYS false). */
    fun sanitized(): BotProfile {
        val isResearcher = id == ResearcherBotProfile.BOT_ID || readOnly
        val clampedBudget = if (workerModelPolicy == WorkerModelPolicy.FREE_ONLY) {
            0.0
        } else {
            maxBudgetUsd.coerceIn(MIN_BUDGET_USD, MAX_BUDGET_USD)
        }
        val cleanPrefix = branchPrefix.trim().ifBlank { "bot/" }.let {
            if (it.endsWith("/")) it else "$it/"
        }
        val cleanName = name.trim().ifBlank { "Otonom Bot" }
        val cleanHandle = BotIdentityProfile.normalizeHandle(
            handle.ifBlank { cleanName },
        )
        val clampedDailyUsd = if (workerModelPolicy == WorkerModelPolicy.FREE_ONLY) {
            0.0
        } else {
            dailyUsdCap.coerceIn(MIN_BUDGET_USD, MAX_DAILY_USD_CAP)
        }
        val clampedTokenCap = dailyTokenCap.coerceIn(MIN_DAILY_TOKEN_CAP, MAX_DAILY_TOKEN_CAP)
        val safeAllowedTools = if (id == ResearcherBotProfile.BOT_ID) {
            ResearcherBotProfile.ALLOWED_TOOLS
        } else if (isResearcher) {
            allowedTools.filterNot { it in ResearcherBotProfile.FORBIDDEN_WRITE_TOOLS }.toSet()
                .ifEmpty { ResearcherBotProfile.ALLOWED_TOOLS }
        } else {
            allowedTools
        }
        return copy(
            name = cleanName,
            branchPrefix = cleanPrefix,
            maxBudgetUsd = clampedBudget,
            maxSupervisorTurns = maxSupervisorTurns.coerceIn(MIN_SUPERVISOR_TURNS, MAX_SUPERVISOR_TURNS),
            architectEscalationFailures = architectEscalationFailures.coerceIn(MIN_ARCHITECT_FAILURES, MAX_ARCHITECT_FAILURES),
            maxCiRetries = maxCiRetries.coerceIn(MIN_CI_RETRIES, MAX_CI_RETRIES),
            allowAutoMerge = false,
            handle = cleanHandle,
            role = role.trim().ifBlank { if (isResearcher) "Salt-Okunur Araştırmacı" else cleanName },
            readOnly = isResearcher,
            allowedTools = safeAllowedTools,
            dailyTokenCap = clampedTokenCap,
            dailyUsdCap = clampedDailyUsd,
            walletSpentToday = walletSpentToday.coerceAtLeast(0.0),
            tokensSpentToday = tokensSpentToday.coerceAtLeast(0L),
            endpointBinding = endpointBinding?.normalized()?.takeIf { it.modelId.isNotBlank() },
            preferVpsPersistent = if (isResearcher) false else preferVpsPersistent,
            enableShellTool = if (isResearcher) false else enableShellTool,
            maxWorkerTurns = maxWorkerTurns.coerceIn(MIN_WORKER_TURNS, MAX_WORKER_TURNS),
            autoRebase = if (isResearcher) false else autoRebase,
            waitForCi = if (isResearcher) false else waitForCi,
            maxCiRepairCycles = maxCiRepairCycles.coerceIn(MIN_CI_REPAIR_CYCLES, MAX_CI_REPAIR_CYCLES),
        )
    }

    fun toIdentityProfile(): BotIdentityProfile {
        val safe = sanitized()
        return BotIdentityProfile(
            id = safe.id,
            handle = safe.handle,
            displayName = safe.name,
            role = safe.role,
            readOnly = safe.readOnly,
            allowedTools = safe.allowedTools,
            dailyTokenCap = safe.dailyTokenCap,
            dailyUsdCap = safe.dailyUsdCap,
            walletSpentToday = safe.walletSpentToday,
            tokensSpentToday = safe.tokensSpentToday,
            walletDayKey = safe.walletDayKey,
            endpointBinding = safe.endpointBinding,
        )
    }

    fun toJson(): JSONObject {
        val safe = sanitized()
        return JSONObject()
            .put("id", safe.id)
            .put("name", safe.name)
            .put("roleInstruction", safe.roleInstruction)
            .put("defaultRepo", safe.defaultRepo)
            .put("branchPrefix", safe.branchPrefix)
            .put("supervisorModelId", safe.supervisorModelId)
            .put("workerModelPolicy", safe.workerModelPolicy.name)
            .put("autonomyLevel", safe.autonomyLevel.name)
            .put("maxBudgetUsd", safe.maxBudgetUsd)
            .put("maxSupervisorTurns", safe.maxSupervisorTurns)
            .put("autoAskArchitect", safe.autoAskArchitect)
            .put("architectEscalationFailures", safe.architectEscalationFailures)
            .put("maxCiRetries", safe.maxCiRetries)
            .put("preferredSkillCategories", JSONArray(safe.preferredSkillCategories.map { it.name }))
            .put("notifyOnlyOnFinalOrPause", safe.notifyOnlyOnFinalOrPause)
            .put("allowAutoMerge", false) // Hardcoded false on serialize
            .put("persistentMemory", JSONArray().apply { safe.persistentMemory.forEach { put(it.toJson()) } })
            .put("handle", safe.handle)
            .put("role", safe.role)
            .put("readOnly", safe.readOnly)
            .put("allowedTools", JSONArray(safe.allowedTools.sorted()))
            .put("dailyTokenCap", safe.dailyTokenCap)
            .put("dailyUsdCap", safe.dailyUsdCap)
            .put("walletSpentToday", safe.walletSpentToday)
            .put("tokensSpentToday", safe.tokensSpentToday)
            .put("walletDayKey", safe.walletDayKey)
            .apply {
                safe.endpointBinding?.takeIf { it.modelId.isNotBlank() }?.let { put("endpointBinding", it.toJson()) }
            }
            .put("preferVpsPersistent", safe.preferVpsPersistent)
            .put("enableShellTool", safe.enableShellTool)
            .put("maxWorkerTurns", safe.maxWorkerTurns)
            .put("autoRebase", safe.autoRebase)
            .put("waitForCi", safe.waitForCi)
            .put("maxCiRepairCycles", safe.maxCiRepairCycles)
    }

    companion object {
        const val MIN_BUDGET_USD = 0.0
        const val MAX_BUDGET_USD = 10.0
        const val DEFAULT_DAILY_USD_CAP = 3.0
        const val MAX_DAILY_USD_CAP = 50.0
        const val DEFAULT_DAILY_TOKEN_CAP = 300_000L
        const val MIN_DAILY_TOKEN_CAP = 5_000L
        const val MAX_DAILY_TOKEN_CAP = 5_000_000L
        const val MIN_SUPERVISOR_TURNS = 4
        const val MAX_SUPERVISOR_TURNS = 60
        const val MIN_ARCHITECT_FAILURES = 1
        const val MAX_ARCHITECT_FAILURES = 3
        const val MIN_CI_RETRIES = 0
        const val MAX_CI_RETRIES = 6
        const val MIN_WORKER_TURNS = 10
        const val MAX_WORKER_TURNS = 200
        const val DEFAULT_WORKER_TURNS = 120
        const val MIN_CI_REPAIR_CYCLES = 0
        const val MAX_CI_REPAIR_CYCLES = 5
        const val DEFAULT_CI_REPAIR_CYCLES = 3

        fun fromJson(obj: JSONObject): BotProfile {
            val policy = runCatching {
                WorkerModelPolicy.valueOf(obj.optString("workerModelPolicy", WorkerModelPolicy.BALANCED.name))
            }.getOrDefault(WorkerModelPolicy.BALANCED)
            val autonomy = runCatching {
                AutonomyLevel.valueOf(obj.optString("autonomyLevel", AutonomyLevel.AUTONOMOUS.name))
            }.getOrDefault(AutonomyLevel.AUTONOMOUS)
            val categories = buildSet {
                val arr = obj.optJSONArray("preferredSkillCategories")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        runCatching { SkillCategory.valueOf(arr.optString(i)) }.getOrNull()?.let { add(it) }
                    }
                }
            }
            val memory = buildList {
                val arr = obj.optJSONArray("persistentMemory")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(BotMemoryFact.fromJson(it)) }
                    }
                }
            }
            val allowedTools = buildSet {
                val arr = obj.optJSONArray("allowedTools")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return BotProfile(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString().take(12) },
                name = obj.optString("name", "Otonom Bot"),
                roleInstruction = obj.optString("roleInstruction", ""),
                defaultRepo = obj.optString("defaultRepo", ""),
                branchPrefix = obj.optString("branchPrefix", "bot/"),
                supervisorModelId = obj.optString("supervisorModelId", ""),
                workerModelPolicy = policy,
                autonomyLevel = autonomy,
                maxBudgetUsd = obj.optDouble("maxBudgetUsd", 2.0),
                maxSupervisorTurns = obj.optInt("maxSupervisorTurns", 15),
                autoAskArchitect = obj.optBoolean("autoAskArchitect", true),
                architectEscalationFailures = obj.optInt("architectEscalationFailures", 2),
                maxCiRetries = obj.optInt("maxCiRetries", 3),
                preferredSkillCategories = categories,
                notifyOnlyOnFinalOrPause = obj.optBoolean("notifyOnlyOnFinalOrPause", true),
                allowAutoMerge = false, // Forced false even if JSON contains true
                persistentMemory = memory,
                handle = obj.optString("handle", ""),
                role = obj.optString("role", ""),
                readOnly = obj.optBoolean("readOnly", false),
                allowedTools = allowedTools,
                dailyTokenCap = obj.optLong("dailyTokenCap", DEFAULT_DAILY_TOKEN_CAP),
                dailyUsdCap = obj.optDouble("dailyUsdCap", DEFAULT_DAILY_USD_CAP),
                walletSpentToday = obj.optDouble("walletSpentToday", 0.0),
                tokensSpentToday = obj.optLong("tokensSpentToday", 0L),
                walletDayKey = obj.optString("walletDayKey", ""),
                endpointBinding = RoleEndpointBinding.fromJson(obj.optJSONObject("endpointBinding")),
                preferVpsPersistent = obj.optBoolean("preferVpsPersistent", true),
                enableShellTool = obj.optBoolean("enableShellTool", true),
                maxWorkerTurns = obj.optInt("maxWorkerTurns", DEFAULT_WORKER_TURNS),
                autoRebase = obj.optBoolean("autoRebase", true),
                waitForCi = obj.optBoolean("waitForCi", true),
                maxCiRepairCycles = obj.optInt("maxCiRepairCycles", DEFAULT_CI_REPAIR_CYCLES),
            ).sanitized()
        }
    }
}

enum class BotMissionStatus(val label: String) {
    QUEUED("Sırada"),
    CONFIGURING("Hazırlanıyor"),
    RUNNING("Çalışıyor"),
    WAITING_ARCHITECT("Mimar Bekleniyor"),
    PAUSED_FOR_USER("Kullanıcı Onayı"),
    COMPLETED("Tamamlandı"),
    FAILED("Başarısız"),
    CANCELLED("İptal Edildi"),
}

enum class SupervisorDecisionType {
    CONTINUE,
    ASK_LOCKED_ARCHITECT,
    RETRY_WITH_HINT,
    PAUSE_FOR_USER,
    COMPLETE_WITH_REPORT,
    POLICY_BLOCKED,
}

data class SupervisorDecision(
    val timestamp: Long = System.currentTimeMillis(),
    val type: SupervisorDecisionType,
    val summary: String,
    val violatedRule: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp", timestamp)
        .put("type", type.name)
        .put("summary", summary)
        .apply { if (violatedRule != null) put("violatedRule", violatedRule) }

    companion object {
        fun fromJson(obj: JSONObject): SupervisorDecision = SupervisorDecision(
            timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
            type = runCatching { SupervisorDecisionType.valueOf(obj.optString("type")) }
                .getOrDefault(SupervisorDecisionType.CONTINUE),
            summary = obj.optString("summary", ""),
            violatedRule = obj.optString("violatedRule").ifBlank { null },
        )
    }
}

data class BotMissionReport(
    val summary: String,
    val prUrl: String? = null,
    val testResult: String = "",
    val spentUsd: Double = 0.0,
    val artifactInfo: String? = null,
    val learnedFacts: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("summary", summary)
        .put("testResult", testResult)
        .put("spentUsd", spentUsd)
        .put("learnedFacts", JSONArray(learnedFacts))
        .apply {
            if (prUrl != null) put("prUrl", prUrl)
            if (artifactInfo != null) put("artifactInfo", artifactInfo)
        }

    companion object {
        fun fromJson(obj: JSONObject): BotMissionReport {
            val facts = buildList {
                val arr = obj.optJSONArray("learnedFacts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return BotMissionReport(
                summary = obj.optString("summary", ""),
                prUrl = obj.optCleanNullableString("prUrl"),
                testResult = obj.optString("testResult", ""),
                spentUsd = obj.optDouble("spentUsd", 0.0),
                artifactInfo = obj.optCleanNullableString("artifactInfo"),
                learnedFacts = facts,
            )
        }
    }
}

data class BotMission(
    val missionId: String = "bm-" + UUID.randomUUID().toString().take(8),
    val botId: String,
    val userIdea: String,
    val status: BotMissionStatus = BotMissionStatus.QUEUED,
    val linkedChatId: String = "bot-" + UUID.randomUUID().toString().take(8),
    val repo: String = "",
    val spentUsd: Double = 0.0,
    val supervisorTurnsUsed: Int = 0,
    val ciRetriesUsed: Int = 0,
    val decisionLog: List<SupervisorDecision> = emptyList(),
    val finalReport: BotMissionReport? = null,
    val branchName: String = "",
    val pauseReason: String? = null,
    val pauseOptions: List<String> = emptyList(),
    val ownerId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("missionId", missionId)
        .put("botId", botId)
        .put("userIdea", userIdea)
        .put("status", status.name)
        .put("linkedChatId", linkedChatId)
        .put("repo", repo)
        .put("spentUsd", spentUsd)
        .put("supervisorTurnsUsed", supervisorTurnsUsed)
        .put("ciRetriesUsed", ciRetriesUsed)
        .put("decisionLog", JSONArray().apply { decisionLog.forEach { put(it.toJson()) } })
        .put("branchName", branchName)
        .put("pauseOptions", JSONArray(pauseOptions))
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .apply {
            if (finalReport != null) put("finalReport", finalReport.toJson())
            if (pauseReason != null) put("pauseReason", pauseReason)
            if (ownerId != null) put("ownerId", ownerId)
        }

    companion object {
        fun fromJson(obj: JSONObject): BotMission {
            val decisions = buildList {
                val arr = obj.optJSONArray("decisionLog")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(SupervisorDecision.fromJson(it)) }
                    }
                }
            }
            val options = buildList {
                val arr = obj.optJSONArray("pauseOptions")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return BotMission(
                missionId = obj.optString("missionId").ifBlank { "bm-" + UUID.randomUUID().toString().take(8) },
                botId = obj.optString("botId", ""),
                userIdea = obj.optString("userIdea", ""),
                status = runCatching { BotMissionStatus.valueOf(obj.optString("status")) }
                    .getOrDefault(BotMissionStatus.QUEUED),
                linkedChatId = obj.optString("linkedChatId", ""),
                repo = obj.optString("repo", ""),
                spentUsd = obj.optDouble("spentUsd", 0.0),
                supervisorTurnsUsed = obj.optInt("supervisorTurnsUsed", 0),
                ciRetriesUsed = obj.optInt("ciRetriesUsed", 0),
                decisionLog = decisions,
                finalReport = obj.optJSONObject("finalReport")?.let { BotMissionReport.fromJson(it) },
                branchName = obj.optString("branchName", ""),
                pauseReason = obj.optCleanNullableString("pauseReason"),
                pauseOptions = options,
                ownerId = obj.optCleanNullableString("ownerId"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
            )
        }
    }
}

private fun JSONObject.optCleanNullableString(key: String): String? =
    if (isNull(key)) {
        null
    } else {
        optString(key).trim().takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }
