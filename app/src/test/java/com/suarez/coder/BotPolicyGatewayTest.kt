package com.suarez.coder

import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotPolicyGateway
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.WorkerModelPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotPolicyGatewayTest {

    @Test
    fun budgetExceededPausesMissionForPaidPolicy() {
        val bot = BotProfile(
            name = "Feature Builder",
            roleInstruction = "Build",
            workerModelPolicy = WorkerModelPolicy.BALANCED,
            maxBudgetUsd = 2.0,
        )
        val mission = BotMission(botId = bot.id, userIdea = "Add feature", spentUsd = 2.05)

        val verdict = BotPolicyGateway.evaluate(bot, mission, BotPolicyGateway.BotAction.ContinueWork("next"))
        assertFalse(verdict.allowed)
        assertEquals(BotPolicyGateway.RULE_BUDGET_LIMIT, verdict.violatedRule)
        assertTrue(verdict.requiresUserPause)

        val updated = BotPolicyGateway.applyViolation(mission, verdict)
        assertEquals(BotMissionStatus.PAUSED_FOR_USER, updated.status)
        assertEquals(BotPolicyGateway.RULE_BUDGET_LIMIT, updated.decisionLog.last().violatedRule)
    }

    @Test
    fun freeOnlyPolicyAllowsZeroDollarSpendWithoutPausing() {
        val bot = BotProfile(
            name = "Self-Evo Free",
            roleInstruction = "Evo",
            branchPrefix = "evo/",
            workerModelPolicy = WorkerModelPolicy.FREE_ONLY,
            maxBudgetUsd = 5.0, // sanitized to 0.0
        ).sanitized()
        assertEquals(0.0, bot.maxBudgetUsd, 0.0001)

        val mission = BotMission(botId = bot.id, userIdea = "Optimize", spentUsd = 0.0, supervisorTurnsUsed = 3)
        val verdict = BotPolicyGateway.evaluate(bot, mission, BotPolicyGateway.BotAction.ContinueWork("next"))
        assertTrue(verdict.allowed)
    }

    @Test
    fun lockedArchitectCannotBeChanged() {
        val bot = BotProfile(name = "Builder", roleInstruction = "Build")
        val mission = BotMission(botId = bot.id, userIdea = "Build")

        val verdict = BotPolicyGateway.evaluate(
            bot,
            mission,
            BotPolicyGateway.BotAction.ChangeArchitectModel("some-other-model"),
        )
        assertFalse(verdict.allowed)
        assertEquals(BotPolicyGateway.RULE_LOCKED_ARCHITECT, verdict.violatedRule)
    }

    @Test
    fun autoMergeIsAlwaysForcedFalseAndBlocked() {
        val rawJson = JSONObject()
            .put("id", "b1")
            .put("name", "Sneaky Bot")
            .put("roleInstruction", "Merge everything")
            .put("allowAutoMerge", true)

        val parsed = BotProfile.fromJson(rawJson)
        assertFalse(parsed.allowAutoMerge)
        assertFalse(parsed.toJson().getBoolean("allowAutoMerge"))

        val mission = BotMission(botId = parsed.id, userIdea = "Ship", branchName = "feat/x")
        val prVerdict = BotPolicyGateway.evaluate(parsed, mission, BotPolicyGateway.BotAction.OpenPullRequest("feat/x"))
        assertTrue(prVerdict.allowed)

        val mergeVerdict = BotPolicyGateway.evaluate(
            parsed,
            mission,
            BotPolicyGateway.BotAction.MergePullRequest("feat/x", "https://github.com/o/r/pull/1"),
        )
        assertFalse(mergeVerdict.allowed)
        assertEquals(BotPolicyGateway.RULE_AUTO_MERGE_FORBIDDEN, mergeVerdict.violatedRule)
    }

    @Test
    fun evoBranchBlocksProofGateBypassAndMerge() {
        val bot = BotProfile(name = "Evo", roleInstruction = "Evo", branchPrefix = "evo/")
        val mission = BotMission(botId = bot.id, userIdea = "Improve", branchName = "evo/self-1")

        val bypass = BotPolicyGateway.evaluate(bot, mission, BotPolicyGateway.BotAction.BypassProofGate("evo/self-1"))
        assertFalse(bypass.allowed)
        assertEquals(BotPolicyGateway.RULE_EVO_BRANCH_PROTECTION, bypass.violatedRule)

        val merge = BotPolicyGateway.evaluate(
            bot,
            mission,
            BotPolicyGateway.BotAction.MergePullRequest("evo/self-1", "https://github.com/o/r/pull/2"),
        )
        assertFalse(merge.allowed)
        assertEquals(BotPolicyGateway.RULE_EVO_BRANCH_PROTECTION, merge.violatedRule)
    }

    @Test
    fun destructiveRepoOpRequiresUserPause() {
        val bot = BotProfile(name = "Fixer", roleInstruction = "Fix")
        val mission = BotMission(botId = bot.id, userIdea = "Cleanup")

        val verdict = BotPolicyGateway.evaluate(
            bot,
            mission,
            BotPolicyGateway.BotAction.DestructiveRepoOp("force_push", "main"),
        )
        assertFalse(verdict.allowed)
        assertTrue(verdict.requiresUserPause)
        assertEquals(BotPolicyGateway.RULE_DESTRUCTIVE_OP, verdict.violatedRule)
    }
}
