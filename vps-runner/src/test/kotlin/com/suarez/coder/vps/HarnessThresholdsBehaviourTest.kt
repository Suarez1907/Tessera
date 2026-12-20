package com.suarez.coder.vps

import com.suarez.coder.policy.HarnessThresholds
import com.suarez.coder.vps.context.TurnContextCompactor
import com.suarez.coder.vps.routing.ModelRateBudgetScheduler
import com.suarez.coder.vps.verify.ExplorationBudgetGuard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each class touched by the D9 threshold policy behaves differently with a non-default threshold. */
class HarnessThresholdsBehaviourTest {

    private fun thresholds(json: String) = HarnessThresholds.fromJson(json)

    @Test
    fun `tool call loop guard fires at the configured count, not the default third call`() {
        val guard = ToolCallLoopGuard(threshold = thresholds("""{"toolCallLoopThreshold":5}""").toolCallLoopThreshold)
        val args = JSONObject().put("path", "a.kt")
        repeat(4) { assertNull(guard.check("list_files", args)) }
        assertNotNull(guard.check("list_files", args))
    }

    @Test
    fun `default tool call loop guard fires on the third identical call`() {
        val guard = ToolCallLoopGuard()
        val args = JSONObject().put("path", "a.kt")
        assertNull(guard.check("list_files", args))
        assertNull(guard.check("list_files", args))
        assertNotNull(guard.check("list_files", args))
    }

    @Test
    fun `run_shell steer nudge fires at the configured count`() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard(
            threshold = thresholds("""{"runShellSteerThreshold":3}""").runShellSteerThreshold,
        )
        val steer = VpsWheelJobRunner.RunShellLoopGuard.Action.STEER
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, guard.onToolCall("run_shell", false, "cat a.kt", 0).action)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, guard.onToolCall("run_shell", false, "cat b.kt", 0).action)
        assertEquals(steer, guard.onToolCall("run_shell", false, "cat c.kt", 0).action)
    }

    @Test
    fun `default run_shell guard does not steer at three calls`() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        repeat(3) { assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, guard.onToolCall("run_shell", false, "cat f$it.kt", 0).action) }
    }

    @Test
    fun `exploration warning fires at the configured step count`() {
        val guard = ExplorationBudgetGuard(
            warnThreshold = thresholds("""{"explorationWarnSteps":3}""").explorationWarnSteps,
            blockThreshold = 40,
        )
        assertNull(guard.evaluate("read_file", JSONObject().put("path", "a.kt")).warning)
        assertNull(guard.evaluate("read_file", JSONObject().put("path", "b.kt")).warning)
        assertNotNull(guard.evaluate("read_file", JSONObject().put("path", "c.kt")).warning)
    }

    @Test
    fun `sticky route pin lasts for the configured duration`() {
        var now = 1_000L
        val scheduler = ModelRateBudgetScheduler(clockMs = { now })
        val primary = binding("azure", "primary-model")
        val target = binding("aws_bedrock", "overflow-model")
        val pinMs = thresholds("""{"stickyRoutePinMs":1000}""").stickyRoutePinMs
        scheduler.pinFailover(primary, target, minTurns = 0, minMs = pinMs)
        now += 2_000L
        assertFalse(scheduler.isPinned(primary))

        var defaultNow = 1_000L
        val defaultScheduler = ModelRateBudgetScheduler(clockMs = { defaultNow })
        defaultScheduler.pinFailover(primary, target, minTurns = 0)
        defaultNow += 2_000L
        assertTrue(defaultScheduler.isPinned(primary))
    }

    @Test
    fun `compaction cooldown from the policy lets a second compaction run sooner`() {
        val tokens = 40_000
        assertFalse(TurnContextCompactor.shouldCompact(effectiveTokens = tokens, currentTurn = 5, lastCompactedTurn = 4))
        val cooldown = thresholds("""{"compactorCooldownTurns":1}""").compactorCooldownTurns
        assertTrue(
            TurnContextCompactor.shouldCompact(
                effectiveTokens = tokens,
                currentTurn = 5,
                lastCompactedTurn = 4,
                cooldownTurns = cooldown,
            ),
        )
    }

    @Test
    fun `compaction high watermark from the policy starts compaction earlier`() {
        val tokens = 20_000
        assertFalse(TurnContextCompactor.shouldCompact(effectiveTokens = tokens, currentTurn = 1, lastCompactedTurn = -1))
        val watermark = thresholds("""{"compactorHighWatermarkTokens":10000}""").compactorHighWatermarkTokens
        assertTrue(
            TurnContextCompactor.shouldCompact(
                effectiveTokens = tokens,
                currentTurn = 1,
                lastCompactedTurn = -1,
                highWatermarkTokens = watermark,
            ),
        )
    }

    private fun binding(provider: String, model: String) =
        VpsModelBinding(
            role = "worker",
            provider = provider,
            model = model,
            baseUrl = "https://example.test/v1",
            apiKey = "k",
        )
}
