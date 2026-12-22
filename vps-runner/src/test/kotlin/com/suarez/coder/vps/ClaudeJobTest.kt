package com.suarez.coder.vps

import com.suarez.coder.vps.llm.ClaudeMessagesClient
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whole jobs with Claude as the worker: its own protocol, its own cache and its signed thoughts. */
class ClaudeJobTest : CoreJobTestBase() {
    private val claude get() = VpsModelBinding("worker", "anthropic", "claude-opus-5-6", llm.url("/anthropic").toString(), "sk-test-key-123456", effort = "max")
    private var signature = 0

    /** What Claude streams for a turn that thinks, says [text] and makes [calls]. */
    private fun turn(
        vararg calls: JSONObject,
        text: String = "",
        stopReason: String = if (calls.isEmpty()) "end_turn" else "tool_use",
    ) = JSONObject().put(
        STREAM,
        buildString {
            fun event(json: JSONObject) = append("event: ${json.getString("type")}\ndata: $json\n\n")
            var index = 0

            fun block(
                start: JSONObject,
                delta: JSONObject,
            ) {
                event(JSONObject().put("type", "content_block_start").put("index", index).put("content_block", start))
                event(JSONObject().put("type", "content_block_delta").put("index", index).put("delta", delta))
                event(JSONObject().put("type", "content_block_stop").put("index", index++))
            }
            val usage = JSONObject().put("input_tokens", 100).put("cache_read_input_tokens", 10_000).put("cache_creation_input_tokens", 1_000).put("output_tokens", 1)
            event(JSONObject().put("type", "message_start").put("message", JSONObject().put("usage", usage)))
            block(JSONObject().put("type", "thinking").put("thinking", "").put("signature", ""), JSONObject().put("type", "signature_delta").put("signature", "sig${signature++}"))
            if (text.isNotEmpty()) block(JSONObject().put("type", "text").put("text", ""), JSONObject().put("type", "text_delta").put("text", text))
            for (call in calls) {
                val function = call.getJSONObject("function")
                block(
                    JSONObject().put("type", "tool_use").put("id", call.getString("id")).put("name", function.getString("name")).put("input", JSONObject()),
                    JSONObject().put("type", "input_json_delta").put("partial_json", function.getString("arguments")),
                )
            }
            event(JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", stopReason)).put("usage", JSONObject().put("output_tokens", 500)))
            event(JSONObject().put("type", "message_stop"))
        },
    )

    private fun turnsOf(request: JSONObject): List<String> = messages(request).map { JSONObject(it).also(::unmark).toString() }

    private fun unmark(turn: JSONObject) {
        val blocks = turn.getJSONArray("content")
        for (i in 0 until blocks.length()) blocks.getJSONObject(i).remove("cache_control")
    }

    private fun calls(): List<RecordedRequest> = List(llm.requestCount) { llm.takeRequest() }

    @Test
    fun claudeWorksThroughItsOwnApiAndKeepsItsCache() {
        replies += { turn(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), text = "I look at the greeting.") }
        replies += { turn(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "./gradlew test")) }
        replies += { turn(call("finish", "summary" to "hello() now greets the world.")) }

        val job = run(spec(claude, evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        val sent = calls()
        assertEquals(setOf("/anthropic/v1/messages"), sent.mapTo(HashSet()) { it.path })
        assertEquals("sk-test-key-123456", sent[0].getHeader("x-api-key"))

        assertEquals("the effort the user chose, for the whole job", listOf("max", "max", "max"), requests.map { it.getJSONObject("output_config").getString("effort") })
        assertEquals(128_000, requests[0].getInt("max_tokens"))
        for (i in 1 until 3) {
            val before = turnsOf(requests[i - 1])
            assertEquals("a changed word would make the cache and the signed thoughts useless", before, turnsOf(requests[i]).take(before.size))
            for (fixed in listOf("tools", "system", "thinking")) assertEquals(requests[0].get(fixed).toString(), requests[i].get(fixed).toString())
        }
        val written = JSONObject(turnsOf(requests[1])[1]).getJSONArray("content")
        assertEquals(listOf("thinking", "text", "tool_use"), (0 until written.length()).map { written.getJSONObject(it).getString("type") })
        assertEquals("sig0", written.getJSONObject(0).getString("signature"))

        // Per call: 100 new tokens, 10,000 from the cache, 1,000 into it, 500 written, at the price of Opus 5.6.
        val perCall = (100 * 4.00 + 10_000 * 0.20 + 1_000 * 5.00 + 500 * 20.00) / 1_000_000
        assertEquals(3 * perCall, JSONObject(job.events.last().data).getDouble("estimatedUsd"), 1e-6)
    }

    @Test
    fun aRefusedThoughtDoesNotEndTheJob() {
        replies += { turn(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt")) }
        replies += { JSONObject().put(STATUS, 400).put(ERROR, "messages.1.content.0: Invalid `signature` in `thinking` block") }
        replies += { turn(edit("\"hello\"", "\"hello world\"")) }
        replies += { turn(call("finish", "summary" to "hello() now greets the world.")) }

        val job = run(spec(claude, evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(requests[1].toString().contains("sig0"))
        assertFalse("the same turn again, without the thought", requests[2].toString().contains("sig0"))
        assertTrue(requests[2].toString().contains("tool_use"))
        assertTrue("later thoughts are kept", requests[3].toString().contains("sig1"))
    }

    @Test
    fun aRefusalEndsTheJobWithItsReasonAndIsNotRepeated() {
        replies += { turn(stopReason = "refusal") }

        val job = run(spec(claude, evalOnly = true), SkippedTime())

        assertEquals(job.trace(), "error", job.status)
        val summary = job.payloads("job_summary").single().getJSONObject("failureSummary")
        assertEquals("refused", summary.getString("category"))
        assertFalse(summary.getBoolean("resumable"))
        assertTrue(summary.toString(), summary.getString("paragraph").contains("güvenlik kuralları"))
        assertEquals(1, requests.size)
    }

    @Test
    fun anotherModelCanTakeOverAConversationOfClaude() {
        val worker = JSONObject().put("role", "assistant").put("content", "Look.").put(ClaudeMessagesClient.BLOCKS, JSONArray().put(JSONObject().put("type", "thinking")))
        val kept = VpsWheelJobRunner.stripProviderSpecificMessageKeys(listOf(worker)).single()
        assertFalse(kept.has(ClaudeMessagesClient.BLOCKS))
        assertEquals("Look.", kept.getString("content"))
    }
}
