package com.suarez.coder.bots

/**
 * Deterministic, fail-closed policy gateway outside the LLM.
 * Every autonomous bot action must pass through [evaluate] before execution.
 */
object BotPolicyGateway {

    const val RULE_LOCKED_ARCHITECT = "LOCKED_ARCHITECT_IMMUTABLE"
    const val RULE_BUDGET_LIMIT = "BUDGET_LIMIT_EXCEEDED"
    const val RULE_TURN_LIMIT = "MAX_SUPERVISOR_TURNS_EXCEEDED"
    const val RULE_AUTO_MERGE_FORBIDDEN = "AUTO_MERGE_FORBIDDEN"
    const val RULE_EVO_BRANCH_PROTECTION = "EVO_BRANCH_PROTECTION"
    const val RULE_DESTRUCTIVE_OP = "DESTRUCTIVE_OP_REQUIRES_USER"

    sealed class BotAction {
        data class ContinueWork(val nextPrompt: String) : BotAction()
        data class ChangeArchitectModel(val requestedModel: String) : BotAction()
        data class AskLockedArchitect(val question: String) : BotAction()
        data class RetryCi(val ciErrorSummary: String) : BotAction()
        data class OpenPullRequest(val branch: String) : BotAction()
        data class MergePullRequest(val branch: String, val prUrl: String) : BotAction()
        data class BypassProofGate(val branch: String) : BotAction()
        data class DestructiveRepoOp(val operation: String, val target: String) : BotAction()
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

    fun evaluate(profile: BotProfile, mission: BotMission, action: BotAction): PolicyVerdict {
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

        // 2. evo/* branch protection: no auto-merge and no ProofCarryingPatchGate bypass.
        val isEvoBranch = activeBranch.startsWith("evo/") || safeProfile.branchPrefix.startsWith("evo/")
        if (isEvoBranch && (action is BotAction.MergePullRequest || action is BotAction.BypassProofGate)) {
            return PolicyVerdict.deny(
                rule = RULE_EVO_BRANCH_PROTECTION,
                reason = "evo/* dallarında otomatik merge ve ProofCarryingPatchGate atlama kesinlikle yasaktır.",
                pauseUser = false,
            )
        }

        // 3. allowAutoMerge is ALWAYS false; bots may open PRs but never merge them.
        if (action is BotAction.MergePullRequest) {
            return PolicyVerdict.deny(
                rule = RULE_AUTO_MERGE_FORBIDDEN,
                reason = "Botlar PR açabilir ancak otomatik merge yapamaz (allowAutoMerge=false).",
                pauseUser = false,
            )
        }

        // 4. Bypassing ProofCarryingPatchGate is denied everywhere.
        if (action is BotAction.BypassProofGate) {
            return PolicyVerdict.deny(
                rule = RULE_EVO_BRANCH_PROTECTION,
                reason = "ProofCarryingPatchGate atlanamaz.",
                pauseUser = false,
            )
        }

        // 5. Destructive repo operations require explicit user confirmation (PAUSED_FOR_USER).
        if (action is BotAction.DestructiveRepoOp) {
            return PolicyVerdict.deny(
                rule = RULE_DESTRUCTIVE_OP,
                reason = "Yıkıcı repo işlemi (${action.operation}: ${action.target}) kullanıcı onayı gerektirir.",
                pauseUser = true,
            )
        }

        // 6. Budget limit check (for paid policies; FREE_ONLY has $0.00 budget and does not pause on $0.00 spend).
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

        // 7. Max supervisor turns check.
        if (action !is BotAction.CompleteMission && mission.supervisorTurnsUsed >= safeProfile.maxSupervisorTurns) {
            return PolicyVerdict.deny(
                rule = RULE_TURN_LIMIT,
                reason = "Maksimum Supervisor tur limitine ulaşıldı (${mission.supervisorTurnsUsed}/${safeProfile.maxSupervisorTurns}).",
                pauseUser = true,
            )
        }

        return PolicyVerdict.allow()
    }

    /** Records a policy violation in mission.decisionLog and pauses the mission if required. */
    fun applyViolation(mission: BotMission, verdict: PolicyVerdict): BotMission {
        val decision = SupervisorDecision(
            type = SupervisorDecisionType.POLICY_BLOCKED,
            summary = verdict.reason,
            violatedRule = verdict.violatedRule,
        )
        return mission.copy(
            status = if (verdict.requiresUserPause) BotMissionStatus.PAUSED_FOR_USER else mission.status,
            pauseReason = if (verdict.requiresUserPause) verdict.reason else mission.pauseReason,
            pauseOptions = if (verdict.requiresUserPause) listOf("Onayla ve Devam Et", "Görevi Durdur") else mission.pauseOptions,
            decisionLog = mission.decisionLog + decision,
            updatedAt = System.currentTimeMillis(),
        )
    }
}
