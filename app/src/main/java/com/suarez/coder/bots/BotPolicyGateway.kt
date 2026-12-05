package com.suarez.coder.bots

/**
 * Deterministic, fail-closed policy gateway outside the LLM.
 * Every autonomous bot action must pass through [evaluate] before execution.
 */
object BotPolicyGateway {

    const val RULE_LOCKED_ARCHITECT = "LOCKED_ARCHITECT_IMMUTABLE"
    const val RULE_BUDGET_LIMIT = "BUDGET_LIMIT_EXCEEDED"
    const val RULE_DAILY_WALLET_CAP = "DAILY_WALLET_CAP_EXCEEDED"
    const val RULE_TURN_LIMIT = "MAX_SUPERVISOR_TURNS_EXCEEDED"
    const val RULE_AUTO_MERGE_FORBIDDEN = "AUTO_MERGE_FORBIDDEN"
    const val RULE_EVO_BRANCH_PROTECTION = "EVO_BRANCH_PROTECTION"
    const val RULE_DESTRUCTIVE_OP = "DESTRUCTIVE_OP_REQUIRES_USER"
    const val RULE_READ_ONLY_VIOLATION = "RESEARCHER_READ_ONLY_VIOLATION"
    const val RULE_BRANCH_PREFIX = "BRANCH_PREFIX_REQUIRED"

    /** Tools the persistent VPS coding motor exposes to non-read-only bots. */
    val CODING_AGENT_TOOLS: Set<String> = setOf(
        "run_shell",
        "list_files",
        "apply_patch",
        "git_inspect",
        "run_gradle",
    )

    private val ALLOWED_BRANCH_PREFIXES = listOf("feat/", "evo/", "fix/")

    sealed class BotAction {
        data class ContinueWork(val nextPrompt: String) : BotAction()
        data class ChangeArchitectModel(val requestedModel: String) : BotAction()
        data class AskLockedArchitect(val question: String) : BotAction()
        data class RetryCi(val ciErrorSummary: String) : BotAction()
        data class OpenPullRequest(val branch: String) : BotAction()
        data class MergePullRequest(val branch: String, val prUrl: String) : BotAction()
        data class BypassProofGate(val branch: String) : BotAction()
        data class DestructiveRepoOp(val operation: String, val target: String) : BotAction()
        data class InvokeTool(
            val toolName: String,
            val method: String? = null,
            val isShellWrite: Boolean = false,
        ) : BotAction()
        data class CompleteMission(val report: BotMissionReport) : BotAction()
    }

    data class PolicyVerdict(
        val allowed: Boolean,
        val violatedRule: String? = null,
        val reason: String = "",
        val requiresUserPause: Boolean = false,
    ) {
        companion object {
            fun allow() = PolicyVerdict(allowed = true)
            fun deny(rule: String, reason: String, pauseUser: Boolean = false) = PolicyVerdict(
                allowed = false,
                violatedRule = rule,
                reason = reason,
                requiresUserPause = pauseUser,
            )
        }
    }

    fun evaluate(
        profile: BotProfile,
        mission: BotMission,
        action: BotAction,
        walletGuard: BotWalletGuard? = null,
    ): PolicyVerdict {
        val safeProfile = profile.sanitized()
        val activeBranch = when (action) {
            is BotAction.OpenPullRequest -> action.branch
            is BotAction.MergePullRequest -> action.branch
            is BotAction.BypassProofGate -> action.branch
            else -> mission.branchName.ifBlank { safeProfile.branchPrefix }
        }

        // 1. Locked architect model can NEVER be modified by a bot.
        if (action is BotAction.ChangeArchitectModel) {
            return PolicyVerdict.deny(
                rule = RULE_LOCKED_ARCHITECT,
                reason = "Kullanıcının kilitli Mimar modeli bot tarafından değiştirilemez.",
                pauseUser = false,
            )
        }

        // 2. Hard read-only policy for ResearcherBot (and any readOnly profile).
        if (safeProfile.readOnly || safeProfile.id == ResearcherBotProfile.BOT_ID) {
            when (action) {
                is BotAction.OpenPullRequest,
                is BotAction.MergePullRequest,
                is BotAction.BypassProofGate,
                is BotAction.DestructiveRepoOp -> {
                    return PolicyVerdict.deny(
                        rule = RULE_READ_ONLY_VIOLATION,
                        reason = "${safeProfile.handle} salt-okunurdur (readOnly=true); yazma veya PR/merge işlemi yapamaz.",
                        pauseUser = false,
                    )
                }
                else -> Unit
            }
        }

        if (action is BotAction.InvokeTool) {
            val toolVerdict = checkToolAccess(safeProfile, action.toolName, action.method, action.isShellWrite)
            if (!toolVerdict.allowed) return toolVerdict
        }

        if (action is BotAction.OpenPullRequest) {
            val branchVerdict = checkBranchPrefix(safeProfile, action.branch)
            if (!branchVerdict.allowed) return branchVerdict
        }

        // 3. evo/* branch protection: no auto-merge and no ProofCarryingPatchGate bypass.
        val isEvoBranch = activeBranch.startsWith("evo/") || safeProfile.branchPrefix.startsWith("evo/")
        if (isEvoBranch && (action is BotAction.MergePullRequest || action is BotAction.BypassProofGate)) {
            return PolicyVerdict.deny(
                rule = RULE_EVO_BRANCH_PROTECTION,
                reason = "evo/* dallarında otomatik merge ve ProofCarryingPatchGate atlama kesinlikle yasaktır.",
                pauseUser = false,
            )
        }

        // 4. allowAutoMerge is ALWAYS false; bots may open PRs but never merge them.
        if (action is BotAction.MergePullRequest) {
            return PolicyVerdict.deny(
                rule = RULE_AUTO_MERGE_FORBIDDEN,
                reason = "Botlar PR açabilir ancak otomatik merge yapamaz (allowAutoMerge=false).",
                pauseUser = false,
            )
        }

        // 5. Bypassing ProofCarryingPatchGate is denied everywhere.
        if (action is BotAction.BypassProofGate) {
            return PolicyVerdict.deny(
                rule = RULE_EVO_BRANCH_PROTECTION,
                reason = "ProofCarryingPatchGate atlanamaz.",
                pauseUser = false,
            )
        }

        // 6. Destructive repo operations require explicit user confirmation (PAUSED_FOR_USER).
        if (action is BotAction.DestructiveRepoOp) {
            return PolicyVerdict.deny(
                rule = RULE_DESTRUCTIVE_OP,
                reason = "Yıkıcı repo işlemi (${action.operation}: ${action.target}) kullanıcı onayı gerektirir.",
                pauseUser = true,
            )
        }

        // 7. Daily wallet cap check (token + USD ceiling).
        if (action !is BotAction.CompleteMission && walletGuard != null) {
            val wVerdict = walletGuard.check(safeProfile)
            if (!wVerdict.allowed) {
                return PolicyVerdict.deny(
                    rule = RULE_DAILY_WALLET_CAP,
                    reason = wVerdict.reason,
                    pauseUser = true,
                )
            }
        } else if (action !is BotAction.CompleteMission) {
            if (safeProfile.dailyTokenCap > 0 && safeProfile.tokensSpentToday >= safeProfile.dailyTokenCap) {
                return PolicyVerdict.deny(
                    rule = RULE_DAILY_WALLET_CAP,
                    reason = "${safeProfile.handle} günlük token cüzdan tavanına ulaştı (${safeProfile.tokensSpentToday}/${safeProfile.dailyTokenCap}).",
                    pauseUser = true,
                )
            }
            if (safeProfile.workerModelPolicy != WorkerModelPolicy.FREE_ONLY &&
                safeProfile.dailyUsdCap > 0.0 &&
                safeProfile.walletSpentToday >= safeProfile.dailyUsdCap
            ) {
                return PolicyVerdict.deny(
                    rule = RULE_DAILY_WALLET_CAP,
                    reason = "${safeProfile.handle} günlük dolar cüzdan tavanına ulaştı (${"%.2f".format(safeProfile.walletSpentToday)}/${"%.2f".format(safeProfile.dailyUsdCap)} USD).",
                    pauseUser = true,
                )
            }
        }

        // 8. Mission budget limit check (for paid policies; FREE_ONLY has $0.00 budget and does not pause on $0.00 spend).
        if (action !is BotAction.CompleteMission &&
            safeProfile.workerModelPolicy != WorkerModelPolicy.FREE_ONLY &&
            mission.spentUsd >= safeProfile.maxBudgetUsd
        ) {
            return PolicyVerdict.deny(
                rule = RULE_BUDGET_LIMIT,
                reason = "Bütçe tavanı aşıldı (${"%.2f".format(mission.spentUsd)} / ${"%.2f".format(safeProfile.maxBudgetUsd)} USD).",
                pauseUser = true,
            )
        }

        // 9. Max supervisor turns check.
        if (action !is BotAction.CompleteMission && mission.supervisorTurnsUsed >= safeProfile.maxSupervisorTurns) {
            return PolicyVerdict.deny(
                rule = RULE_TURN_LIMIT,
                reason = "Maksimum Supervisor tur limitine ulaşıldı (${mission.supervisorTurnsUsed}/${safeProfile.maxSupervisorTurns}).",
                pauseUser = true,
            )
        }

        return PolicyVerdict.allow()
    }

    /**
     * Deterministic tool access check for read-only / ResearcherBot profiles.
     */
    fun checkToolAccess(
        profile: BotProfile,
        toolName: String,
        method: String? = null,
        isShellWrite: Boolean = false,
    ): PolicyVerdict {
        val safe = profile.sanitized()
        val normalizedTool = toolName.trim()
        if (!safe.readOnly && safe.id != ResearcherBotProfile.BOT_ID) {
            if (normalizedTool == "run_shell" && !safe.enableShellTool) {
                return PolicyVerdict.deny(
                    rule = RULE_READ_ONLY_VIOLATION,
                    reason = "${safe.handle} için run_shell kapalı (enableShellTool=false).",
                )
            }
            if (normalizedTool in CODING_AGENT_TOOLS) {
                return PolicyVerdict.allow()
            }
            return if (safe.allowedTools.isEmpty() || normalizedTool in safe.allowedTools) {
                PolicyVerdict.allow()
            } else {
                PolicyVerdict.deny(
                    rule = RULE_READ_ONLY_VIOLATION,
                    reason = "${safe.handle} için '$normalizedTool' aracı izin verilenler listesinde değil.",
                )
            }
        }
        if (isShellWrite || normalizedTool in ResearcherBotProfile.FORBIDDEN_WRITE_TOOLS) {
            return PolicyVerdict.deny(
                rule = RULE_READ_ONLY_VIOLATION,
                reason = "ResearcherBot salt-okunurdur (readOnly=true): yazma aracı '$normalizedTool' fiziksel olarak yasaklandı.",
            )
        }
        if (normalizedTool == "github_api" && (method ?: "GET").uppercase() != "GET") {
            return PolicyVerdict.deny(
                rule = RULE_READ_ONLY_VIOLATION,
                reason = "ResearcherBot salt-okunurdur: github_api yalnızca GET isteklerine izin verir.",
            )
        }
        val allowList = safe.allowedTools.ifEmpty { ResearcherBotProfile.ALLOWED_TOOLS }
        if (normalizedTool !in allowList) {
            return PolicyVerdict.deny(
                rule = RULE_READ_ONLY_VIOLATION,
                reason = "ResearcherBot yalnızca araştırma/okuma araçlarına erişebilir; '$normalizedTool' engellendi.",
            )
        }
        return PolicyVerdict.allow()
    }

    /** feat/, evo/, fix/, or the bot's own prefix. main/master is never a bot branch. */
    fun checkBranchPrefix(profile: BotProfile, branch: String): PolicyVerdict {
        val safe = profile.sanitized()
        val b = branch.trim()
        if (b.equals("main", ignoreCase = true) || b.equals("master", ignoreCase = true) ||
            b.startsWith("refs/heads/main") || b.startsWith("refs/heads/master")
        ) {
            return PolicyVerdict.deny(
                rule = RULE_BRANCH_PREFIX,
                reason = "main/master dalı hedeflenemez (blockMain=true, allowAutoMerge=false).",
            )
        }
        val own = safe.branchPrefix
        val allowed = b.startsWith(own) || ALLOWED_BRANCH_PREFIXES.any { b.startsWith(it) }
        if (!allowed) {
            return PolicyVerdict.deny(
                rule = RULE_BRANCH_PREFIX,
                reason = "Dal '$b' '${own}', feat/, evo/ veya fix/ ön ekiyle başlamalı.",
            )
        }
        return PolicyVerdict.allow()
    }

    /**
     * Throws deterministic [SecurityException] when [profile] attempts a forbidden write or unpermitted tool.
     */
    @Throws(SecurityException::class)
    fun enforceToolAllowedOrThrow(
        profile: BotProfile,
        toolName: String,
        method: String? = null,
        isShellWrite: Boolean = false,
    ) {
        val verdict = checkToolAccess(profile, toolName, method, isShellWrite)
        if (!verdict.allowed) {
            throw SecurityException("${verdict.violatedRule}: ${verdict.reason}")
        }
    }

    /** Records a policy violation in mission.decisionLog and pauses the mission if required. */
    fun applyViolation(mission: BotMission, verdict: PolicyVerdict): BotMission {
        val decision = SupervisorDecision(
            type = SupervisorDecisionType.POLICY_BLOCKED,
            summary = verdict.reason,
            violatedRule = verdict.violatedRule,
        )
        val options = when {
            !verdict.requiresUserPause -> mission.pauseOptions
            verdict.violatedRule == RULE_DAILY_WALLET_CAP -> listOf(BotWalletGuard.OPTION_INCREASE_LIMIT, BotWalletGuard.OPTION_STOP)
            else -> listOf("Onayla ve Devam Et", "Görevi Durdur")
        }
        return mission.copy(
            status = if (verdict.requiresUserPause) BotMissionStatus.PAUSED_FOR_USER else mission.status,
            pauseReason = if (verdict.requiresUserPause) verdict.reason else mission.pauseReason,
            pauseOptions = options,
            decisionLog = mission.decisionLog + decision,
            updatedAt = System.currentTimeMillis(),
        )
    }
}
