package com.suarez.coder.vps.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryCompactorTest {
    private fun session(rounds: Int): CoreSession {
        val s = CoreSession("system rules", "the task")
        for (i in 1..rounds) {
            val args = JSONObject().put("path", "a.kt").put("content", "x".repeat(3_000)).toString()
            s.messages +=
                JSONObject().put("role", "assistant").put("content", "step $i").put("reasoning_content", "r".repeat(2_000))
                    .put("tool_calls", JSONArray().put(JSONObject().put("id", "c$i").put("type", "function").put("function", JSONObject().put("name", "write_file").put("arguments", args))))
            s.messages += JSONObject().put("role", "tool").put("tool_call_id", "c$i").put("name", "write_file").put("content", "output $i " + "y".repeat(4_000))
        }
        return s
    }

    @Test
    fun runsLateAndKeepsTheNewestMessages() {
        val s = session(40)
        val events = ArrayList<String>()
        s.contextTokens = 149_999
        assertFalse("below the limit nothing changes", HistoryCompactor(150_000, 20).compactIfNeeded(s) { t, _ -> events += t })

        s.contextTokens = 151_000
        val before = s.messages.map { it.toString() }
        assertTrue(HistoryCompactor(150_000, 20).compactIfNeeded(s) { t, _ -> events += t })
        assertEquals(listOf("context_compacted"), events)
        assertEquals(before.take(2), s.messages.take(2).map { it.toString() })
        assertEquals(before.takeLast(20), s.messages.dropLast(1).takeLast(20).map { it.toString() })
        assertTrue(s.messages[3].getString("content").length < 700)
        assertFalse(s.messages[2].has("reasoning_content"))
        val call = s.messages[2].getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
        assertEquals("a.kt", JSONObject(call.getString("arguments")).getString("path"))
        assertTrue(s.contextTokens < 151_000)
        assertTrue(s.messages.last().getString("content").contains("shortened"))
    }

    @Test
    fun doesNotRunAgainUntilTheHistoryGrew() {
        val s = session(40)
        val compactor = HistoryCompactor(150_000, 20)
        s.contextTokens = 200_000
        assertTrue(compactor.compactIfNeeded(s) { _, _ -> })
        s.contextTokens += 1_000
        assertFalse(compactor.compactIfNeeded(s) { _, _ -> })
    }
}
