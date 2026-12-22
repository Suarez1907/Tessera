package com.suarez.coder.vps.harness

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** S3 through MinimalCodingLoop: one critic call on the first finish, a defect nudge once, then normal finish. */
class MinimalCodingLoopFinalDiffCriticTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val diff = "diff --git a/A.kt b/A.kt\n+fun run() = 1\n"

    private fun loop(
        critic: FinalDiffCritic.Llm?,
        diffText: String = diff,
        maxTurns: Int = 8,
        maxBudgetUsd: Double = 0.0,
    ): MinimalCodingLoop =
        MinimalCodingLoop(
            worktreeRoot = tmp.newFolder("wt-${System.nanoTime()}"),
            tools = com.suarez.coder.vps.VpsLocalTools(root = tmp.root),
            maxTurns = maxTurns,
            maxBudgetUsd = maxBudgetUsd,
            enablePromptContractCheck = false,
            finalDiffCritic = critic,
            diffSnapshot = { diffText },
        )

    private fun finishTurn(n: Int) =
        MinimalCodingLoop.TurnResponse(
            text = "",
            rawMessage = JSONObject().put("role", "assistant").put("content", "")
                .put("tool_calls", JSONArray().put(JSONObject().put("id", "tc$n").put("type", "function")
                    .put("function", JSONObject().put("name", "finish").put("arguments", "{}")))),
            toolCalls = listOf(MinimalCodingLoop.ToolCall("tc$n", "finish", JSONObject().put("summary", "done $n"))),
        )

    private fun critic(reply: String, calls: IntArray) =
        FinalDiffCritic.Llm { _, _ ->
            calls[0]++
            FinalDiffCritic.RawReply(reply, promptTokens = 900, completionTokens = 40, cachedTokens = 500, costUsd = 0.002)
        }

    private val defectReply = """{"verdict":"DEFECT","defect":"Task asks for fun runJob(); diff has run()."}"""

    @Test
    fun concrete_defect_gives_one_nudge_then_the_second_finish_is_not_reviewed_again() {
        val calls = intArrayOf(0)
        val events = mutableListOf<Pair<String, JSONObject>>()
        var worker = 0
        val messagesSeenByWorker = mutableListOf<List<JSONObject>>()
        val outcome =
            kotlinx.coroutines.runBlocking {
                loop(critic(defectReply, calls)).run(
                    prompt = "Add fun runJob()",
                    emit = { t, p -> events += t to p },
                ) { messages, _ ->
                    worker++
                    messagesSeenByWorker += messages
                    finishTurn(worker)
                }
            }
        assertEquals(1, calls[0])
        assertEquals("completed", outcome.stopReason)
        assertEquals(2, worker)
        val nudge = messagesSeenByWorker[1].last { it.optString("role") == "tool" }.optString("content")
        assertTrue(nudge.startsWith("FINISH REJECTED (diff critic"))
        assertTrue(nudge.contains("runJob"))
        val critic = events.single { it.first == "final_diff_critic" }.second
        assertEquals("DEFECT", critic.getString("verdict"))
        assertEquals("critic", critic.getString("role"))
        assertEquals(0.002, critic.getDouble("costUsd"), 1e-9)
    }

    @Test
    fun vague_feedback_is_ignored_and_the_first_finish_completes() {
        val calls = intArrayOf(0)
        var worker = 0
        val outcome =
            kotlinx.coroutines.runBlocking {
                loop(critic("""{"verdict":"OK","defect":""}""", calls)).run(prompt = "Add fun run()") { _, _ ->
                    worker++
                    finishTurn(worker)
                }
            }
        assertEquals(1, calls[0])
        assertEquals(1, worker)
        assertEquals("completed", outcome.stopReason)
    }

    @Test
    fun no_critic_binding_finishes_normally_with_no_call() {
        var worker = 0
        val outcome =
            kotlinx.coroutines.runBlocking {
                loop(critic = null).run(prompt = "Add fun run()") { _, _ ->
                    worker++
                    finishTurn(worker)
                }
            }
        assertEquals(1, worker)
        assertEquals("completed", outcome.stopReason)
    }

    @Test
    fun empty_diff_is_skipped_without_a_call() {
        val calls = intArrayOf(0)
        var worker = 0
        val outcome =
            kotlinx.coroutines.runBlocking {
                loop(critic(defectReply, calls), diffText = "").run(prompt = "Add fun run()") { _, _ ->
                    worker++
                    finishTurn(worker)
                }
            }
        assertEquals(0, calls[0])
        assertEquals("completed", outcome.stopReason)
    }

    @Test
    fun a_defect_never_pushes_a_finished_job_over_its_turn_or_budget_limit() {
        val lastTurn = intArrayOf(0)
        val overBudget = intArrayOf(0)
        kotlinx.coroutines.runBlocking {
            loop(critic(defectReply, lastTurn), maxTurns = 1).run(prompt = "Add fun runJob()") { _, _ -> finishTurn(1) }
            val outcome =
                loop(critic(defectReply, overBudget), maxBudgetUsd = 0.001).run(prompt = "Add fun runJob()") { _, _ -> finishTurn(1) }
            assertEquals("completed", outcome.stopReason)
            assertEquals(1, outcome.turns)
        }
        assertEquals("no turn left to act on a nudge", 0, lastTurn[0])
        assertEquals(1, overBudget[0])
    }

    @Test
    fun a_critic_error_never_fails_the_job() {
        val failing = FinalDiffCritic.Llm { _, _ -> throw IOException("critic boom") }
        val events = mutableListOf<Pair<String, JSONObject>>()
        var worker = 0
        val outcome =
            kotlinx.coroutines.runBlocking {
                loop(failing).run(prompt = "Add fun run()", emit = { t, p -> events += t to p }) { _, _ ->
                    worker++
                    finishTurn(worker)
                }
            }
        assertEquals("completed", outcome.stopReason)
        assertEquals(1, worker)
        assertEquals("UNAVAILABLE", events.single { it.first == "final_diff_critic" }.second.getString("verdict"))
    }
}
