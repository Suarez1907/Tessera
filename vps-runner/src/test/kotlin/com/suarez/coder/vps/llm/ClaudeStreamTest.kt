package com.suarez.coder.vps.llm

import com.suarez.coder.llm.ModelRefusedException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException

class ClaudeStreamTest {
    private val seen = OpenAiStreamAccumulator()

    private fun ClaudeStream.read(vararg events: String): ClaudeStream {
        for (event in events) chunkOf(JSONObject(event))?.let { seen.add(it) }
        return this
    }

    private fun start(
        index: Int,
        block: String,
    ) = """{"type":"content_block_start","index":$index,"content_block":$block}"""

    private fun delta(
        index: Int,
        delta: String,
    ) = """{"type":"content_block_delta","index":$index,"delta":$delta}"""

    private fun end(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":42}}"""

    private val opening = """{"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":900,"cache_creation_input_tokens":90,"output_tokens":1}}}"""
    private val thinking = start(0, """{"type":"thinking","thinking":"","signature":""}""")

    private fun message(answer: JSONObject) = answer.getJSONArray("choices").getJSONObject(0).getJSONObject("message")

    private fun blocks(answer: JSONObject): List<JSONObject> = (message(answer).optJSONArray(ClaudeMessagesClient.BLOCKS) ?: JSONArray()).let { all -> (0 until all.length()).map { all.getJSONObject(it) } }

    @Test
    fun aTurnWithThoughtTextAndCall() {
        val answer =
            ClaudeStream(showsProgress = true)
                .read(
                    opening,
                    thinking,
                    delta(0, """{"type":"thinking_delta","thinking":""}"""),
                    delta(0, """{"type":"signature_delta","signature":"sig=="}"""),
                    start(1, """{"type":"thinking","thinking":"","signature":"n1"}"""),
                    delta(1, """{"type":"thinking_delta","thinking":"I look "}"""),
                    delta(1, """{"type":"thinking_delta","thinking":"at a.txt."}"""),
                    start(2, """{"type":"text","text":""}"""),
                    delta(2, """{"type":"text_delta","text":"One moment."}"""),
                    start(3, """{"type":"tool_use","id":"t1","name":"read_file","input":{}}"""),
                    delta(3, """{"type":"input_json_delta","partial_json":"{\"path\":"}"""),
                    delta(3, """{"type":"input_json_delta","partial_json":"\"a.txt\"}"}"""),
                    end("tool_use"),
                    """{"type":"message_stop"}""",
                ).answer(seen)

        assertEquals("a note reads like text", "I look at a.txt.\n\nOne moment.", message(answer).getString("content"))
        assertFalse(message(answer).has("reasoning_content"))
        val call = message(answer).getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("t1", call.getString("id"))
        assertEquals("""{"path":"a.txt"}""", call.getJSONObject("function").getString("arguments"))
        assertEquals("tool_calls", answer.getJSONArray("choices").getJSONObject(0).getString("finish_reason"))

        val own = blocks(answer)
        assertEquals(listOf("thinking", "thinking", "text", "tool_use"), own.map { it.getString("type") })
        assertEquals("sig==", own[0].getString("signature"))
        assertEquals("the empty thought goes back too", "", own[0].getString("thinking"))
        assertEquals("I look at a.txt.", own[1].getString("thinking"))
        assertEquals("a.txt", own[3].getJSONObject("input").getString("path"))

        val usage = answer.getJSONObject("usage")
        assertEquals(listOf(10, 900, 90, 42), listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "output_tokens").map { usage.getInt(it) })
    }

    @Test
    fun aSummaryCountsAsThinking() {
        val answer =
            ClaudeStream(showsProgress = false)
                .read(opening, thinking, delta(0, """{"type":"thinking_delta","thinking":"The user wants two."}"""), start(1, """{"type":"text","text":""}"""), delta(1, """{"type":"text_delta","text":"Two."}"""), end("end_turn"))
                .answer(seen)
        assertEquals("Two.", message(answer).getString("content"))
        assertEquals("The user wants two.", message(answer).getString("reasoning_content"))
    }

    @Test
    fun anAnswerThatBreaksOffIsAFailure() {
        val stream = ClaudeStream(showsProgress = true).read(opening, start(0, """{"type":"text","text":""}"""), delta(0, """{"type":"text_delta","text":"Half an"}"""))
        assertThrows(EOFException::class.java) { stream.answer(seen) }
    }

    @Test
    fun aRefusalSaysWhy() {
        val stream = ClaudeStream(showsProgress = true).read(opening, """{"type":"message_delta","delta":{"stop_reason":"refusal","stop_details":{"category":"cyber"}},"usage":{"output_tokens":0}}""")
        val refused = assertThrows(ModelRefusedException::class.java) { stream.answer(seen) }
        assertTrue(refused.message!!, refused.message!!.contains("(cyber)"))
    }

    @Test
    fun aCallThatTheOutputLimitCutOffIsLeftOut() {
        val answer =
            ClaudeStream(showsProgress = true)
                .read(
                    opening,
                    start(0, """{"type":"tool_use","id":"whole","name":"read_file","input":{}}"""),
                    start(1, """{"type":"tool_use","id":"half","name":"write_file","input":{}}"""),
                    delta(1, """{"type":"input_json_delta","partial_json":"{\"path\":\"a.txt\",\"content\":\"begi"}"""),
                    end("max_tokens"),
                ).answer(seen)
        assertEquals(listOf("whole"), blocks(answer).map { it.getString("id") })
        assertEquals(1, message(answer).getJSONArray("tool_calls").length())
        assertEquals("length", answer.getJSONArray("choices").getJSONObject(0).getString("finish_reason"))
    }

    @Test
    fun brokenArgumentsOfAFinishedCallAreShownToTheModel() {
        val answer =
            ClaudeStream(showsProgress = true)
                .read(opening, start(0, """{"type":"tool_use","id":"t1","name":"read_file","input":{}}"""), delta(0, """{"type":"input_json_delta","partial_json":"{\"path\": a.txt}"}"""), end("tool_use"))
                .answer(seen)
        assertEquals("{\"path\": a.txt}", blocks(answer).single().getJSONObject("input").getString("INVALID_JSON"))
        assertEquals("the call itself gets its error like any other", 1, message(answer).getJSONArray("tool_calls").length())
    }

    @Test
    fun afterAnotherModelTookOverOnlyItsThoughtsAndCallsCount() {
        val answer =
            ClaudeStream(showsProgress = true)
                .read(
                    opening,
                    start(0, """{"type":"thinking","thinking":"","signature":"old"}"""),
                    start(1, """{"type":"text","text":"I begin."}"""),
                    start(2, """{"type":"tool_use","id":"old","name":"read_file","input":{}}"""),
                    start(3, """{"type":"fallback","from":{"model":"claude-opus-5-6"},"to":{"model":"claude-opus-4-8"}}"""),
                    start(4, """{"type":"thinking","thinking":"","signature":"new"}"""),
                    start(5, """{"type":"tool_use","id":"new","name":"read_file","input":{}}"""),
                    end("tool_use"),
                ).answer(seen)
        assertEquals(listOf("text", "fallback", "thinking", "tool_use"), blocks(answer).map { it.getString("type") })
        assertEquals("new", blocks(answer)[2].getString("signature"))
        assertEquals("new", message(answer).getJSONArray("tool_calls").getJSONObject(0).getString("id"))
        assertEquals(1, message(answer).getJSONArray("tool_calls").length())
    }

    @Test
    fun aPingIsOnlyASignOfLife() {
        val stream = ClaudeStream(showsProgress = true)
        assertNull(stream.chunkOf(JSONObject("""{"type":"ping"}""")))
        assertEquals("an empty thought is progress without a word", 0, stream.chunkOf(JSONObject(delta(0, """{"type":"thinking_delta","thinking":""}""")))!!.length())
    }
}
