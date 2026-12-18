package com.suarez.coder

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.OpenAiCompatClient
import com.suarez.coder.llm.ToolCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OpenAiReasoningContentSerializationTest {
    private val client = OpenAiCompatClient("DeepSeek", "http://x", "k", "deepseek-v4-flash")
    private val call = ToolCall("c1", "read_file", JSONObject().put("path", "a"))

    @Test fun nullReasoningNeverSerialized() {
        val history = listOf(
            ChatMessage.User("go"),
            ChatMessage.Assistant("", toolCalls = listOf(call), reasoning = null),
            ChatMessage.ToolResult("c1", "read_file", "ok"),
        )
        val payload = client.messagesForTest("SYS", history).toString()
        assertFalse(payload, payload.contains("reasoning_content"))
    }

    @Test fun nonNullReasoningPreservedForCurrentToolTurn() {
        val history = listOf(
            ChatMessage.User("go"),
            ChatMessage.Assistant("", toolCalls = listOf(call), reasoning = "thinking"),
            ChatMessage.ToolResult("c1", "read_file", "ok"),
        )
        val msgs = client.messagesForTest("SYS", history)
        assertEquals("thinking", msgs.getJSONObject(2).getString("reasoning_content"))
    }
}
