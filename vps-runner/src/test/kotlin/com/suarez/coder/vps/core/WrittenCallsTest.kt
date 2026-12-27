package com.suarez.coder.vps.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WrittenCallsTest {
    private val tools = setOf("read_file", "edit_file", "run_shell", "finish")

    private fun recovered(
        text: String,
        vararg made: CoreToolCall,
    ): CoreReply = WrittenCalls.recovered(ScriptedHost.reply(*made, text = text)(), tools)

    private fun untouched(text: String) {
        val reply = ScriptedHost.reply(text = text)()
        assertSame(text, reply, WrittenCalls.recovered(reply, tools))
    }

    @Test
    fun aCallNextToRealOnesIsMadeToo() {
        val made = ScriptedHost.call("read_file", "path" to "a.py")
        val reply = recovered("""{"name":"edit_file","arguments":{"path":"b.py","edits":[{"old_string":"x = {\"a\": 1}\n","new_string":"y }{ \\"}]}}""", made)

        assertEquals("", reply.text)
        assertEquals(listOf("edit_file", "read_file"), reply.toolCalls.map { it.name })
        assertEquals("y }{ \\", reply.toolCalls[0].args.getJSONArray("edits").getJSONObject(0).getString("new_string"))
        val calls = reply.rawMessage.getJSONArray("tool_calls")
        assertEquals("the history has them as calls, so the next request fits its results", reply.toolCalls.map { it.id }, (0 until 2).map { calls.getJSONObject(it).getString("id") })
        assertEquals("b.py", JSONObject(calls.getJSONObject(0).getJSONObject("function").getString("arguments")).getString("path"))
        assertTrue(reply.rawMessage.isNull("content"))
    }

    @Test
    fun knowsTheWaysModelsWrapThem() {
        for (text in listOf(
            "Önce dosyaya bakıyorum.\n\n{\"name\": \"read_file\", \"arguments\": {\"path\": \"a.py\"}}",
            "Önce dosyaya bakıyorum.\n```json\n{\"name\": \"read_file\", \"parameters\": {\"path\": \"a.py\"}}\n```",
            "Önce dosyaya bakıyorum.\n<tool_call>\n{\"name\": \"cat\", \"arguments\": \"{\\\"path\\\": \\\"a.py\\\"}\"}\n</tool_call>",
            "Önce dosyaya bakıyorum.\n[{\"tool\": \"read_file\", \"arguments\": {\"path\": \"a.py\"}}]",
        )) {
            val reply = recovered(text)
            assertEquals(text, "Önce dosyaya bakıyorum.", reply.text)
            assertEquals(text, "a.py", reply.toolCalls.single().args.getString("path"))
        }
        val two = recovered("<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\"}}</tool_call>\n<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"b\"}}</tool_call>")
        assertEquals(listOf("a", "b"), two.toolCalls.map { it.args.getString("path") })
        assertEquals(2, two.toolCalls.map { it.id }.toSet().size)
    }

    @Test
    fun textThatOnlyLooksLikeACallStaysText() {
        untouched("Merhaba!")
        untouched("{\"name\": \"Ali\", \"arguments\": {\"age\": 3}}")
        untouched("{\"name\": \"read_file\", \"arguments\": {\"path\": \"a.py\"}} is how a call looks.")
        untouched("A call looks like {\"name\": \"read_file\", \"arguments\": {\"path\": \"a.py\"}}")
        untouched("{\"name\": \"read_file\"}")
    }

    @Test
    fun aCallThatBreaksOffLeavesTheTextAndIsNamed() {
        val made = ScriptedHost.call("read_file", "path" to "a.py")
        val reply = recovered("Yazıyorum.\n{\"name\":\"edit_file\",\"arguments\":{\"path\":\"index.html\",\"content\":\"<html>\\n<bo", made)

        assertEquals("Yazıyorum.", reply.text)
        assertEquals("edit_file", reply.lostCall)
        assertEquals("Yazıyorum.", reply.rawMessage.getString("content"))
        assertEquals("the real one stays", listOf("read_file"), reply.toolCalls.map { it.name })
        untouched("{\"name\": \"Ali\", \"arguments\": {\"age\"")
        untouched("{\"arguments\": {\"path\"")
    }

    @Test
    fun clientsSeeOnlyWhatComesBeforeIt() {
        assertEquals("Bakıyorum.", WrittenCalls.textBefore("Bakıyorum.\n{\"name\": \"read_f"))
        assertEquals("", WrittenCalls.textBefore("```json\n{\"name\":"))
        assertEquals("Bir örnek: {\"a\": 1}", WrittenCalls.textBefore("Bir örnek: {\"a\": 1}"))
    }
}
