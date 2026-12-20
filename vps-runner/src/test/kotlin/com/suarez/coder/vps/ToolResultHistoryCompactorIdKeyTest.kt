package com.suarez.coder.vps.context

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolResultHistoryCompactorIdKeyTest {
    private fun assistantCall(id: String): JSONObject {
        val calls =
            JSONArray().put(
                JSONObject()
                    .put("id", id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "read_file").put("arguments", JSONObject().put("path", "$id.kt").toString())),
            )
        return JSONObject().put("role", "assistant").put("content", "").put("tool_calls", calls)
    }

    private fun toolResult(id: String) =
        JSONObject().put("role", "tool").put("tool_call_id", id).put("content", "line\n".repeat(900))

    private fun history(): MutableList<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (i in 1..8) {
            out += assistantCall("c$i")
            out += toolResult("c$i")
        }
        return out
    }

    @Test
    fun clonedMessagesGetTheSameReplacementAsTheOriginals() {
        val original = history()
        val first = ToolResultHistoryCompactor().view(original, cacheWarm = true)
        assertTrue(first.any { it.optString("content").startsWith("[COMPACTED") })

        // Fresh objects with the same tool_call_ids, as a message-list copy would produce.
        val clones = original.map { JSONObject(it.toString()) }
        val second = ToolResultHistoryCompactor().view(original, cacheWarm = true)
        val viaClones = ToolResultHistoryCompactor().view(clones, cacheWarm = true)

        assertEquals(second.map { it.toString() }, viaClones.map { it.toString() })
    }

    @Test
    fun replacementIsReusedForCloneOnALaterTurnWithoutRecompacting() {
        val compactor = ToolResultHistoryCompactor()
        val original = history()
        val first = compactor.view(original, cacheWarm = true)
        val clones = original.map { JSONObject(it.toString()) }

        val later = compactor.view(clones + assistantCall("c9") + toolResult("c9"), cacheWarm = true)

        for (i in first.indices) {
            if (original[i].optString("role") != "tool") continue
            assertEquals(first[i].optString("content"), later[i].optString("content"))
        }
    }

    @Test
    fun resultWithoutToolCallIdIsNeverCompacted() {
        val messages = history()
        messages.add(0, JSONObject().put("role", "tool").put("content", "orphan\n".repeat(900)))
        val view = ToolResultHistoryCompactor().view(messages, cacheWarm = true)
        assertEquals("orphan\n".repeat(900), view[0].optString("content"))
        assertFalse(view[0].optString("content").startsWith("[COMPACTED"))
    }
}
