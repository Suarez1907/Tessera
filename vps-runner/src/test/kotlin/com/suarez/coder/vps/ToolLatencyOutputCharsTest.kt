package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolLatencyOutputCharsTest {
    @Test
    fun sumsOutputCharsPerToolAndSerializesThem() {
        val s = ToolLatencySummary()
        s.recordToolCall("codegraph_explore", 5, false, outputChars = 1_200)
        s.recordToolCall("codegraph_explore", 7, false, outputChars = 300)
        s.recordToolCall("rg_search", 3, false)
        s.recordToolCall("rg_search", 3, false, outputChars = -4)

        val byTool = s.stats().associateBy { it.tool }
        assertEquals(1_500L, byTool.getValue("codegraph_explore").outputChars)
        assertEquals(0L, byTool.getValue("rg_search").outputChars)
        val tools = s.toJson().getJSONArray("tools")
        val explore = (0 until tools.length()).map { tools.getJSONObject(it) }.first { it.getString("tool") == "codegraph_explore" }
        assertEquals(1_500, explore.getInt("outputChars"))
    }
}
