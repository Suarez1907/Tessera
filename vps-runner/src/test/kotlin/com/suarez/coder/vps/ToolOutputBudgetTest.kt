package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOutputBudgetTest {
    private val on = mapOf(ToolOutputBudget.ENV_FLAG to "on")
    private val off = mapOf(ToolOutputBudget.ENV_FLAG to "off")

    private fun numberedFile(
        lineCount: Int,
        eof: Boolean = false,
    ): String {
        val sb = StringBuilder()
        for (i in 1..lineCount) {
            if (i > 1) sb.append('\n')
            sb
                .append(i)
                .append(": val line")
                .append(i)
                .append(" = \"x\"")
        }
        if (eof) {
            sb
                .append("\n[EOF - line ")
                .append(lineCount)
                .append(" of ")
                .append(lineCount)
                .append("]")
        }
        return sb.toString()
    }

    @Test
    fun `explicit off returns identical string even for huge input`() {
        val huge = numberedFile(5_000)
        assertEquals(huge, ToolOutputBudget.apply("read_file", null, huge, env = off))
        val bigShell = "x".repeat(100_000)
        assertEquals(bigShell, ToolOutputBudget.apply("run_shell", null, bigShell, env = off))
        for (value in listOf("off", " OFF ", "false", "FALSE", "0")) {
            assertFalse(value, ToolOutputBudget.isEnabled(mapOf(ToolOutputBudget.ENV_FLAG to value)))
        }
    }

    @Test
    fun `budget is active by default`() {
        assertTrue(ToolOutputBudget.isEnabled(emptyMap()))
        assertTrue(ToolOutputBudget.isEnabled(mapOf(ToolOutputBudget.ENV_FLAG to "")))
        assertTrue(ToolOutputBudget.isEnabled(on))
        assertTrue(ToolOutputBudget.isEnabled(mapOf(ToolOutputBudget.ENV_FLAG to "ON")))
        assertTrue(ToolOutputBudget.isEnabled(mapOf(ToolOutputBudget.ENV_FLAG to "true")))
        val huge = "x".repeat(100_000)
        assertTrue(ToolOutputBudget.apply("run_shell", null, huge, env = emptyMap()).length < huge.length)
    }

    @Test
    fun `enabled short output unchanged`() {
        val out = "1: hello\n2: world"
        assertEquals(out, ToolOutputBudget.apply("read_file", null, out, env = on))
        assertEquals(out, ToolOutputBudget.apply("run_shell", null, out, env = on))
    }

    @Test
    fun `read_file without range over 400 lines keeps 250 plus marker`() {
        val out = numberedFile(900)
        var events = 0
        val result =
            ToolOutputBudget.apply("read_file", JSONObject(), out, env = on) { _, _ -> events++ }
        val lines = result.split('\n')
        assertEquals(251, lines.size)
        assertTrue(lines[0].startsWith("1: "))
        assertTrue(lines[249].startsWith("250: "))
        assertEquals(
            "[TRUNCATED: showing lines 1-250 of 900. Call read_file with start_line/end_line, or rg_search for a symbol, to see more.]",
            lines[250],
        )
        assertEquals(1, events)
    }

    @Test
    fun `read_file head truncation reports the last delivered line to onReadTruncated`() {
        val reported = mutableListOf<Int?>()
        ToolOutputBudget.apply("read_file", JSONObject(), numberedFile(900), env = on, onReadTruncated = { reported += it })
        assertEquals(listOf<Int?>(250), reported)
    }

    @Test
    fun `read_file range truncation reports the last delivered line to onReadTruncated`() {
        val sb = StringBuilder()
        for (i in 100..1_000) {
            if (i > 100) sb.append('\n')
            sb.append(i).append(": line")
        }
        val reported = mutableListOf<Int?>()
        ToolOutputBudget.apply(
            "read_file",
            JSONObject().put("start_line", 100),
            sb.toString(),
            env = on,
            onReadTruncated = { reported += it },
        )
        assertEquals(listOf<Int?>(699), reported)
    }

    @Test
    fun `onReadTruncated is not called when output is untouched or budget is off`() {
        val reported = mutableListOf<Int?>()
        ToolOutputBudget.apply("read_file", JSONObject(), numberedFile(300), env = on, onReadTruncated = { reported += it })
        ToolOutputBudget.apply("read_file", JSONObject(), numberedFile(900), env = off, onReadTruncated = { reported += it })
        ToolOutputBudget.apply("run_shell", null, "x".repeat(30_000), env = on, onReadTruncated = { reported += it })
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `read_file total uses EOF marker count`() {
        val out = numberedFile(500, eof = true)
        val result = ToolOutputBudget.apply("read_file", JSONObject(), out, env = on)
        val last = result.split('\n').last()
        assertTrue(last.contains("of 500."))
    }

    @Test
    fun `read_file under 400 lines unchanged with EOF marker kept`() {
        val out = numberedFile(300, eof = true)
        assertEquals(out, ToolOutputBudget.apply("read_file", JSONObject(), out, env = on))
    }

    @Test
    fun `read_file with range over 600 lines is capped`() {
        // 1000 numbered lines; the read starts at line 100, so the tool returns lines 100..1000.
        val sb = StringBuilder()
        for (i in 100..1_000) {
            if (i > 100) sb.append('\n')
            sb
                .append(i)
                .append(": val line")
                .append(i)
                .append(" = \"x\"")
        }
        val out = sb.toString()
        val args = JSONObject().put("start_line", 100).put("end_line", 1_000)
        var rule = ""
        val result =
            ToolOutputBudget.apply("read_file", args, out, env = on) { _, payload -> rule = payload.optString("rule") }
        val lines = result.split('\n')
        assertEquals("result head: ${result.take(120)} | tail: ${result.takeLast(160)}", 601, lines.size)
        assertTrue("line 0 was: ${lines[0]}", lines[0].startsWith("100: "))
        assertTrue("line 599 was: ${lines[599]}", lines[599].startsWith("699: "))
        assertEquals("[TRUNCATED: showing lines 100-699. Request the next range to continue.]", lines[600])
        assertEquals("read_file_range", rule)
    }

    @Test
    fun `long generic output keeps head tail middle errors and marker`() {
        val sb = StringBuilder()
        for (i in 1..2_000) {
            if (i > 1) sb.append('\n')
            sb.append("normal line ").append(i).append(" padding padding padding padding padding padding")
        }
        sb.append("\njava.lang.IllegalStateException: boom\n")
        for (i in 1..500) {
            sb
                .append('\n')
                .append("tail filler line ")
                .append(i)
                .append(" padding padding padding padding")
        }
        val out = sb.toString()
        assertTrue(out.length > 24_000)
        var events = 0
        var tool = ""
        var originalChars = 0
        var keptChars = 0
        var rule = ""
        val result =
            ToolOutputBudget.apply("run_shell", null, out, env = on) { _, payload ->
                events++
                tool = payload.optString("tool")
                originalChars = payload.optInt("originalChars")
                keptChars = payload.optInt("keptChars")
                rule = payload.optString("rule")
            }
        assertEquals(1, events)
        assertEquals("run_shell", tool)
        assertEquals(out.length, originalChars)
        assertEquals("head_tail", rule)
        assertTrue(result.startsWith("normal line 1 "))
        assertTrue(result.contains("java.lang.IllegalStateException: boom"))
        assertTrue(result.contains("tail filler line 500"))
        val markerLine = result.lines().first { it.startsWith("[TRUNCATED run_shell:") }
        assertTrue(markerLine.contains("characters omitted from the middle; error lines kept."))
        assertEquals(result.length, keptChars)
    }

    @Test
    fun `head tail keeps compiler diagnostic in middle ahead of more than 60 test failure lines`() {
        val sb = StringBuilder()
        for (i in 1..200) sb.append("head line ").append(i).append(' ').append("p".repeat(100)).append('\n')
        for (i in 1..100) sb.append("java.lang.AssertionError: case ").append(i).append('\n')
        sb.append("e: file:///work/src/main/kotlin/Foo.kt:9:3 Unresolved reference: baz\n")
        for (i in 1..50) sb.append("middle filler ").append(i).append(' ').append("q".repeat(100)).append('\n')
        for (i in 1..200) sb.append("tail line ").append(i).append(' ').append("t".repeat(100)).append('\n')
        val out = sb.toString()
        assertTrue(out.length > 24_000)

        val result = ToolOutputBudget.apply("run_shell", null, out, env = on)
        assertTrue(result.contains("e: file:///work/src/main/kotlin/Foo.kt:9:3 Unresolved reference: baz"))
        assertFalse(result.contains("java.lang.AssertionError: case 100\n"))
        assertTrue(result.indexOf("e: file:///") < result.indexOf("[TRUNCATED run_shell:"))
    }

    @Test
    fun `fail-safe returns original output when budget code throws`() {
        // A JSONObject subclass whose optInt throws forces the budget body to fail.
        val boom =
            object : JSONObject() {
                override fun optInt(
                    name: String,
                    fallback: Int,
                ): Int = throw IllegalStateException("boom")
            }
        val out = numberedFile(900)
        assertEquals(out, ToolOutputBudget.apply("read_file", boom, out, env = on))
    }

    @Test
    fun `deterministic across repeated calls`() {
        val out = numberedFile(900)
        val a = ToolOutputBudget.apply("read_file", JSONObject(), out, env = on)
        val b = ToolOutputBudget.apply("read_file", JSONObject(), out, env = on)
        assertEquals(a, b)
    }

    @Test
    fun `read_file range of 600 long lines is capped by chars`() {
        // Passes the 600-line rule but holds ~57k chars: the P20a gap that let a range reach 37.7k chars.
        val out = (1..600).joinToString("\n") { "$it: " + "x".repeat(90) }
        assertTrue(out.length > 50_000)
        val args = JSONObject().put("start_line", 1).put("end_line", 600)
        var rule = ""
        val result = ToolOutputBudget.apply("read_file", args, out, env = on) { _, p -> rule = p.optString("rule") }
        assertEquals("read_file_chars", rule)
        assertTrue("kept ${result.length} chars", result.length <= 16_000 + 250)
        assertTrue(result.lines().first().startsWith("1: "))
        assertTrue(result.contains("[TRUNCATED: output is ${out.length} chars; showing lines 1-"))
    }

    @Test
    fun `read_file without numbered lines is capped by chars`() {
        // No "N:" prefixes and under 400 lines: the old line rules never fired, so this was never capped.
        val out = (1..300).joinToString("\n") { "minified_line_$it " + "y".repeat(200) }
        assertTrue(out.length > 60_000)
        var rule = ""
        val result = ToolOutputBudget.apply("read_file", JSONObject(), out, env = on) { _, p -> rule = p.optString("rule") }
        assertEquals("read_file_chars", rule)
        assertTrue(result.length < 17_000)
        assertTrue(result.startsWith("minified_line_1 "))
    }

    @Test
    fun `read_file single oversized line is cut to the char budget`() {
        val out = "z".repeat(100_000)
        val result = ToolOutputBudget.apply("read_file", JSONObject(), out, env = on)
        assertTrue(result.length < 17_000)
        assertTrue(result.startsWith("zzz"))
    }

    @Test
    fun `read_file under the char budget is unchanged`() {
        val out = (1..200).joinToString("\n") { "$it: " + "x".repeat(90) }
        assertTrue(out.length < 24_000)
        val args = JSONObject().put("start_line", 1).put("end_line", 200)
        assertEquals(out, ToolOutputBudget.apply("read_file", args, out, env = on))
    }

    @Test
    fun `single-line minified output over 24k is truncated without throwing`() {
        val minified = "a".repeat(30_000)
        val out = ToolOutputBudget.apply("run_shell", null, minified, on)
        assertTrue("must be truncated, was ${out.length}", out.length < minified.length)
        assertTrue(out.contains("[TRUNCATED run_shell"))
    }

    @Test
    fun `single-line minified read_file over 24k is capped`() {
        val out = ToolOutputBudget.apply("read_file", JSONObject().put("startLine", 5), "1:" + "b".repeat(30_000), on)
        assertTrue(out.length < 30_000)
    }

    @Test
    fun `generic output just over limit with few newlines is truncated`() {
        val text = "x".repeat(23_000) + "\n" + "y".repeat(2_000)
        val out = ToolOutputBudget.apply("run_shell", null, text, on)
        assertTrue(out.contains("[TRUNCATED run_shell"))
    }
}
