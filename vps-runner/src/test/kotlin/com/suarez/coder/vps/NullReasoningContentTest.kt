package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NullReasoningContentTest {
    @Test
    fun nullReasoningContentIsRemovedFromSerializedJson() {
        val msg = JSONObject("""{"role":"assistant","content":"hi","reasoning_content":null}""")
        val out = VpsWheelJobRunner.dropNullReasoningContent(msg)
        assertFalse(out.has("reasoning_content"))
        assertFalse(out.toString().contains("reasoning_content"))
    }

    @Test
    fun stringReasoningContentIsPreserved() {
        val msg = JSONObject("""{"role":"assistant","content":"hi","reasoning_content":"thought"}""")
        val out = VpsWheelJobRunner.dropNullReasoningContent(msg)
        assertEquals("thought", out.getString("reasoning_content"))
    }

    @Test
    fun messageWithoutKeyIsUnchanged() {
        val out = VpsWheelJobRunner.dropNullReasoningContent(JSONObject("""{"role":"user","content":"x"}"""))
        assertTrue(out.has("content"))
        assertFalse(out.has("reasoning_content"))
    }
}
