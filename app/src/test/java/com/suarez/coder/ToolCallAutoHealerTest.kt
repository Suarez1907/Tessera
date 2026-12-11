package com.suarez.coder

import com.suarez.coder.tools.ToolCallAutoHealer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallAutoHealerTest {

    @Test
    fun stripsMarkdownFence() {
        val args = JSONObject().put("new_lines", "```kotlin\nval x = 1\n```")
        val healed = ToolCallAutoHealer.heal("replace_lines", args)
        assertEquals("val x = 1", healed.optString("new_lines"))
    }

    @Test
    fun removesTrailingComma() {
        // JSON payload fields are repaired...
        val args = JSONObject().put("inputs_json", "{\"a\": 1,}")
        val healed = ToolCallAutoHealer.heal("github_run_workflow", args)
        assertEquals("{\"a\": 1}", healed.optString("inputs_json"))
    }

    @Test
    fun keepsTrailingCommaInCodeFields() {
        // ...but code is never rewritten: a trailing comma is valid Kotlin/TypeScript/Python.
        val code = "foo(\n    a,\n    b,\n)"
        val healed = ToolCallAutoHealer.heal("github_apply_diff", JSONObject().put("diff", code))
        assertEquals(code, healed.optString("diff"))
    }

    @Test
    fun mapsParameterAliases() {
        val args = JSONObject().put("file_path", "app/A.kt").put("code", "val x = 1")
        val healed = ToolCallAutoHealer.heal("replace_lines", args)
        assertEquals("app/A.kt", healed.optString("path"))
        assertEquals("val x = 1", healed.optString("new_lines"))
    }

    @Test
    fun convertsQuotedInt() {
        val args = JSONObject().put("start_line", "12").put("end_line", "20")
        val healed = ToolCallAutoHealer.heal("replace_lines", args)
        assertEquals(12, healed.optInt("start_line"))
        assertEquals(20, healed.optInt("end_line"))
    }

    @Test
    fun reportsRepairsAndKeepsValidArgs() {
        val args = JSONObject().put("path", "app/A.kt").put("new_lines", "val x = 1")
        val result = ToolCallAutoHealer.healWithNotes("replace_lines", args)
        assertTrue(result.repairs.isEmpty())
        assertEquals("app/A.kt", result.args.optString("path"))
        assertEquals("val x = 1", result.args.optString("new_lines"))
    }

    @Test
    fun healsStringItemsInArrays() {
        val args = JSONObject().put("paths", JSONArray().put("```app/A.kt```"))
        val healed = ToolCallAutoHealer.heal("github_read_files", args)
        assertEquals("app/A.kt", healed.getJSONArray("paths").getString(0))
    }
}
