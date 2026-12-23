package com.suarez.coder.vps

import com.suarez.coder.vps.llm.OpenAiStreamAccumulator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveReplyTest {
    private var now = 0L
    private val live = LiveReply(Any(), { it.replace("geheim", "***") }, { now })
    private val reply = OpenAiStreamAccumulator()

    private fun write(delta: String) {
        now += 200_000_000L
        reply.add(JSONObject("""{"choices":[{"delta":$delta}]}"""))
        live.update(reply)
    }

    private fun LiveReply.Seen.news(): JSONObject? = live.newsFor(this)

    @Test
    fun eachClientGetsOnlyWhatItHasNotSeen() {
        val early = LiveReply.Seen()
        assertNull("nothing before the first call", early.news())
        live.begin()
        assertEquals("", early.news()!!.getString("text"))
        write("""{"content":"Mer"}""")
        assertEquals("Mer", early.news()!!.getString("text"))
        write("""{"content":"haba"}""")
        val next = early.news()!!
        assertEquals(3 to "haba", next.getInt("offset") to next.getString("text"))
        assertNull(early.news())
        val late = LiveReply.Seen().news()!!
        assertEquals(0 to "Merhaba", late.getInt("offset") to late.getString("text"))
    }

    @Test
    fun aNewCallStartsFromNothing() {
        val client = LiveReply.Seen()
        live.begin()
        write("""{"content":"Bakıyorum."}""")
        client.news()
        live.begin()
        val next = client.news()!!
        assertEquals(2, next.getInt("call"))
        assertEquals(0 to "", next.getInt("offset") to next.getString("text"))
    }

    @Test
    fun aSecretThatIsCompletedLaterDisappears() {
        val client = LiveReply.Seen()
        live.begin()
        write("""{"content":"Es ist ge"}""")
        assertEquals("Es ist ge", client.news()!!.getString("text"))
        write("""{"content":"heim."}""")
        val next = client.news()!!
        assertEquals(0 to "Es ist ***.", next.getInt("offset") to next.getString("text"))
    }

    @Test
    fun thoughtsAreOneLineAndToolCallsASize() {
        val client = LiveReply.Seen()
        live.begin()
        write("""{"reasoning_content":"First I read.\nThen I look at Bye.kt"}""")
        assertEquals("Then I look at Bye.kt", client.news()!!.getString("thought"))
        write("""{"content":"Ok."}""")
        assertEquals("the answer has begun", "", client.news()!!.getString("thought"))
        write("""{"tool_calls":[{"index":0,"id":"c","function":{"name":"write_file","arguments":"{\"path\":"}}]}""")
        write("""{"tool_calls":[{"index":0,"function":{"arguments":"\"a.kt\"}"}}]}""")
        val call = client.news()!!
        assertEquals("write_file" to 15, call.getString("tool") to call.getInt("toolChars"))
        assertFalse(call.toString().contains("a.kt"))
    }

    @Test
    fun clientsAreNotWokenForEveryWord() {
        val client = LiveReply.Seen()
        live.begin()
        client.news()
        write("""{"content":"a"}""")
        reply.add(JSONObject("""{"choices":[{"delta":{"content":"b"}}]}"""))
        live.update(reply)
        assertEquals("a", client.news()!!.getString("text"))
        write("""{"content":"c"}""")
        assertTrue(client.news()!!.getString("text") == "bc")
    }
}
