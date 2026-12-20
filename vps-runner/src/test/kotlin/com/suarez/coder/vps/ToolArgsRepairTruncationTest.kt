package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolArgsRepairTruncationTest {
    private val on: (String) -> String? = { if (it == ToolArgsRepair.ENV_FLAG) "on" else null }

    private fun unrepairableHint(raw: String): String {
        val r = ToolArgsRepair.repair(raw)
        assertTrue("expected Unrepairable for truncated input but was $r", r is ToolArgsRepair.Result.Unrepairable)
        return (r as ToolArgsRepair.Result.Unrepairable).errorHint
    }

    @Test
    fun truncatedWriteFileContentIsNotWrittenAndModelIsToldToSplit() {
        val hint = unrepairableHint("""{"path":"src/Main.kt","content":"fun main() {\n    println(\"hi""")
        assertTrue(hint.contains("patch_file"))
        assertTrue(hint.contains("smaller"))
        assertFalse(hint.contains('\n'))
    }

    @Test
    fun truncatedPatchNewBlockInsideOpenBlockIsUnrepairable() {
        val hint = unrepairableHint("""{"path":"A.kt","new_block":"class A {\n  fun f() {\n    if (x) {\n      y()\n    }""")
        assertTrue(hint.contains("patch_file"))
    }

    @Test
    fun unclosedBlockWithoutStringIsUnrepairable() {
        unrepairableHint("""{"path":"a.kt","opts":{"x":1""")
    }

    @Test
    fun flagOnTruncatedArgumentsCarryTheSplitHintMarker() {
        val args = ToolArgsRepair.parseArguments("""{"path":"a.kt","content":"abc""", on)
        val hint = ToolArgsRepair.unrepairableHint(args)
        assertTrue(hint != null && hint.contains("patch_file"))
    }

    @Test
    fun completeArgumentsStillRepair() {
        val r = ToolArgsRepair.repair("```json\n{'path': 'a.kt', 'content': 'x\ny',}\n```")
        assertTrue(r is ToolArgsRepair.Result.Repaired)
        assertTrue((r as ToolArgsRepair.Result.Repaired).args.getString("content") == "x\ny")
        assertTrue(JSONObject(r.args.toString()).has("path"))
    }
}
