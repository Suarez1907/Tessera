package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolArgsRepairTest {
    private val on: (String) -> String? = { if (it == ToolArgsRepair.ENV_FLAG) "on" else null }
    private val off: (String) -> String? = { null }

    private fun repaired(raw: String): JSONObject {
        val r = ToolArgsRepair.repair(raw)
        assertTrue("expected Repaired for: $raw but was $r", r is ToolArgsRepair.Result.Repaired)
        return (r as ToolArgsRepair.Result.Repaired).args
    }

    @Test
    fun validJsonIsUntouched() {
        val r = ToolArgsRepair.repair("""{"path":"a.kt"}""") as ToolArgsRepair.Result.Repaired
        assertFalse(r.repaired)
        assertEquals("a.kt", r.args.getString("path"))
    }

    @Test
    fun blankArgsStayEmptyObject() {
        val r = ToolArgsRepair.repair("  ") as ToolArgsRepair.Result.Repaired
        assertEquals(0, r.args.length())
    }

    @Test
    fun stripsJsonCodeFence() {
        val o = repaired("```json\n{\"path\": \"a.kt\"}\n```")
        assertEquals("a.kt", o.getString("path"))
    }

    @Test
    fun stripsBareFenceAndMissingClosingFence() {
        assertEquals("x", repaired("```\n{\"q\":\"x\"}\n```").getString("q"))
        assertEquals("x", repaired("```json\n{\"q\":\"x\"}").getString("q"))
    }

    @Test
    fun removesTrailingCommas() {
        val o = repaired("""{"a":[1,2,],"b":"x",}""")
        assertEquals(2, o.getJSONArray("a").length())
        assertEquals("x", o.getString("b"))
    }

    @Test
    fun escapesRawNewlinesAndTabsInsideStrings() {
        val o = repaired("{\"path\":\"a.txt\",\"content\":\"line1\nline2\tend\"}")
        assertEquals("line1\nline2\tend", o.getString("content"))
    }

    @Test
    fun convertsSingleQuotedKeysAndValues() {
        val o = repaired("{'path': 'a.kt', 'n': 3}")
        assertEquals("a.kt", o.getString("path"))
        assertEquals(3, o.getInt("n"))
    }

    @Test
    fun singleQuotedValueKeepsApostropheAndDoubleQuote() {
        val o = repaired("{'msg': 'it's \"ok\"'}")
        assertEquals("it's \"ok\"", o.getString("msg"))
    }

    @Test
    fun apostropheInsideDoubleQuotedStringIsKept() {
        val o = repaired("{\"msg\": \"don't\",}")
        assertEquals("don't", o.getString("msg"))
    }

    @Test
    fun truncatedBlockIsUnrepairableInsteadOfSilentlyClosed() {
        val r = ToolArgsRepair.repair("""{"files":["a","b"],"opts":{"x":1""")
        assertTrue(r is ToolArgsRepair.Result.Unrepairable)
    }

    @Test
    fun truncatedStringIsUnrepairableInsteadOfSilentlyClosed() {
        val r = ToolArgsRepair.repair("""{"content":"abc""")
        assertTrue(r is ToolArgsRepair.Result.Unrepairable)
    }

    @Test
    fun combinesSeveralDefectsWithoutTruncation() {
        val o = repaired("```json\n{'path': 'a.kt', \"content\": \"x\ny\",}\n```")
        assertEquals("a.kt", o.getString("path"))
        assertEquals("x\ny", o.getString("content"))
    }

    @Test
    fun mismatchedClosersAreUnrepairable() {
        val r = ToolArgsRepair.repair("""{"a":[1,2}""")
        assertTrue(r is ToolArgsRepair.Result.Unrepairable)
    }

    @Test
    fun garbageAndNonObjectAreUnrepairableWithOneLineHint() {
        for (raw in listOf("not json at all", "[1,2,3]", "{\"a\" \"b\"}")) {
            val r = ToolArgsRepair.repair(raw)
            assertTrue(raw, r is ToolArgsRepair.Result.Unrepairable)
            val hint = (r as ToolArgsRepair.Result.Unrepairable).errorHint
            assertTrue(hint.isNotBlank())
            assertFalse(hint.contains('\n'))
        }
    }

    @Test
    fun flagOffKeepsLegacyBehavior() {
        assertEquals(0, ToolArgsRepair.parseArguments("```json\n{\"a\":1}\n```", off).length())
        assertEquals(0, ToolArgsRepair.parseArguments("{\"c\":\"x\ny\"}", off).length())
        assertEquals(1, ToolArgsRepair.parseArguments("{\"a\":1}", off).getInt("a"))
        assertNull(ToolArgsRepair.unrepairableHint(ToolArgsRepair.parseArguments("garbage", off)))
    }

    @Test
    fun flagOffNeverInvokesRepairer() {
        var called = false
        ToolArgsRepair.parseArguments("{bad", off) {
            called = true
            ToolArgsRepair.Result.Unrepairable("x")
        }
        assertFalse(called)
    }

    @Test
    fun flagValueIsCaseInsensitiveAndOtherValuesAreOff() {
        assertTrue(ToolArgsRepair.isEnabled { "ON" })
        assertFalse(ToolArgsRepair.isEnabled { "1" })
        assertFalse(ToolArgsRepair.isEnabled { "off" })
        assertFalse(ToolArgsRepair.isEnabled { null })
        assertFalse(ToolArgsRepair.isEnabled { throw IllegalStateException("boom") })
    }

    @Test
    fun flagOnRepairsArguments() {
        val o = ToolArgsRepair.parseArguments("{'path':'a.kt',}", on)
        assertEquals("a.kt", o.getString("path"))
        assertNull(ToolArgsRepair.unrepairableHint(o))
    }

    @Test
    fun flagOnUnrepairableCarriesHintMarkerInsteadOfEmptyArgs() {
        val o = ToolArgsRepair.parseArguments("total garbage", on)
        val hint = ToolArgsRepair.unrepairableHint(o)
        assertTrue(hint != null && hint.contains("NOT run"))
    }

    @Test
    fun repairerExceptionFallsBackToLegacy() {
        val good = ToolArgsRepair.parseArguments("""{"a":1}""", on) { throw IllegalStateException("boom") }
        assertEquals(1, good.getInt("a"))
        val bad = ToolArgsRepair.parseArguments("{bad", on) { throw StackOverflowError() }
        assertEquals(0, bad.length())
    }
}
