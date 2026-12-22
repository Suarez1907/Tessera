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
    fun theProvidersCountDecidesNotTheLengthOfTheJson() {
        val s = session(40)
        s.messages.forEach { if (it.optString("role") == "assistant") it.put("converse_reasoning_blocks", "e".repeat(20_000)) }
        s.contextTokens = 44_000
        s.countedMessages = s.messages.size
        assertEquals(44_000, HistoryCompactor.sizeOf(s))
        assertFalse(HistoryCompactor(150_000, 20).compactIfNeeded(s) { _, _ -> })

        s.messages += JSONObject().put("role", "tool").put("tool_call_id", "x").put("name", "read_file").put("content", "z".repeat(35_000))
        assertTrue("messages added since count too", HistoryCompactor.sizeOf(s) in 54_000..54_100)
    }

    @Test
    fun withoutACountTheVisibleTextDecides() {
        val s = session(40)
        val plain = HistoryCompactor.sizeOf(s)
        assertTrue("$plain", plain in 80_000..90_000)
        s.messages[2].put("converse_reasoning_blocks", "e".repeat(20_000))
        assertTrue(HistoryCompactor.sizeOf(s) - plain < 20)
    }

    @Test
    fun runsLateAndKeepsTheNewestMessages() {
        val s = session(40)
        s.countedMessages = s.messages.size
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
    fun aRefusedConversationIsShortenedToItsEnd() {
        val s = session(6)
        s.countedMessages = s.messages.size
        s.contextTokens = 60_000
        val compactor = HistoryCompactor(150_000, 20)
        assertFalse(compactor.compactIfNeeded(s) { _, _ -> })

        fun outputs() = s.messages.filter { it.optString("role") == "tool" }.map { it.getString("content").length > 4_000 }
        assertTrue(compactor.makeRoom(s) { _, _ -> })
        assertEquals("the newest four messages are left first", listOf(false, false, false, false, true, true), outputs())
        assertTrue(compactor.makeRoom(s) { _, _ -> })
        assertEquals("then they are shortened too", List(6) { false }, outputs())
        assertFalse("nothing is left", compactor.makeRoom(s) { _, _ -> })

        s.contextTokens = 41_000
        s.countedMessages = s.messages.size
        assertFalse(compactor.compactIfNeeded(s) { _, _ -> })
    }

    @Test
    fun theTextInAListOfEditsIsShortenedToo() {
        val s = session(40)
        val edits = JSONArray().put(JSONObject().put("old_string", "a").put("new_string", "n".repeat(5_000)))
        val fn = s.messages[2].getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
        fn.put("name", "edit_file").put("arguments", JSONObject().put("path", "a.kt").put("edits", edits).toString())
        s.countedMessages = s.messages.size
        s.contextTokens = 151_000
        assertTrue(HistoryCompactor(150_000, 20).compactIfNeeded(s) { _, _ -> })
        val args = s.messages[2].getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("arguments")
        val edit = JSONObject(args).getJSONArray("edits").getJSONObject(0)
        assertEquals("a", edit.getString("old_string"))
        assertTrue(args, edit.getString("new_string").endsWith("[4800 more chars, already applied]"))
    }

    @Test
    fun doesNotRunAgainUntilTheHistoryGrew() {
        val s = session(40)
        val compactor = HistoryCompactor(150_000, 20)
        s.countedMessages = s.messages.size
        s.contextTokens = 200_000
        assertTrue(compactor.compactIfNeeded(s) { _, _ -> })
        s.contextTokens += 1_000
        assertFalse(compactor.compactIfNeeded(s) { _, _ -> })
    }
}
