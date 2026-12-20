package com.suarez.coder.vps.context

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolResultHistoryCompactorTest {
    private fun fileBody(
        start: Int,
        count: Int,
    ): String =
        (start until start + count).joinToString("\n") { n ->
            val code =
                if (n % 50 == 1) {
                    "fun handler$n(input: String): String {"
                } else {
                    "    val value$n = input.trim().lowercase().replace(\"a\", \"b\") // padding"
                }
            "$n: $code"
        }

    private fun gradleOutput(turn: Int): String =
        buildString {
            append("exit=1 duration_ms=5230\n")
            append("> Task :vps-runner:compileKotlin FAILED\n")
            append("e: Foo$turn.kt:10 Unresolved reference: bar\n")
            append("e: Foo$turn.kt:14 Type mismatch\n")
            for (i in 1..60) append("w: Foo$turn.kt:$i unused variable value$i in the test fixture block\n")
            append("BUILD FAILED\n")
        }

    private fun rgOutput(turn: Int): String =
        (1..60).joinToString("\n") { i -> "src/feature/Foo$turn.kt:$i: val handler = lookup(key$i, fallback = null)" }

    private fun assistant(vararg calls: Triple<String, String, JSONObject>): JSONObject {
        val array = JSONArray()
        for ((id, name, args) in calls) {
            array.put(
                JSONObject()
                    .put("id", id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", args.toString())),
            )
        }
        return JSONObject().put("role", "assistant").put("content", "").put("tool_calls", array)
    }

    private fun tool(
        id: String,
        content: String,
    ): JSONObject = JSONObject().put("role", "tool").put("tool_call_id", id).put("content", content)

    /** An assistant `read_file` call followed by its tool result, the shape the worker loop stores. */
    private fun readPair(
        id: String,
        content: String,
        path: String = "src/feature/$id.kt",
    ): List<JSONObject> =
        listOf(
            assistant(Triple(id, "read_file", JSONObject().put("path", path).put("start_line", 1).put("end_line", 250))),
            tool(id, content),
        )

    private fun prefix(): List<JSONObject> =
        listOf(
            JSONObject().put("role", "system").put("content", "Kurallar ve araç talimatları. ".repeat(250)),
            JSONObject().put("role", "user").put("content", "Görev: sınıfı düzelt. ".repeat(120)),
        )

    private fun chars(messages: List<JSONObject>): Long = messages.sumOf { it.toString().length.toLong() }

    private fun isPrefixOf(
        prev: List<JSONObject>,
        cur: List<JSONObject>,
    ): Boolean = prev.size <= cur.size && prev.indices.all { prev[it].toString() == cur[it].toString() }

    @Test
    fun `compaction is active by default`() {
        val messages = prefix() + (1..3).flatMap { i -> readPair("r$i", fileBody(1, 250)) }
        val view = ToolResultHistoryCompactor().view(messages, cacheWarm = false)

        assertTrue(view[3].optString("content").startsWith("[COMPACTED"))
        assertSame(messages.last(), view.last())
    }

    @Test
    fun `latest gradle result stays verbatim until a newer gradle result arrives`() {
        val compactor = ToolResultHistoryCompactor()
        val history = ArrayList(prefix())
        history += assistant(Triple("g1", "run_gradle", JSONObject()))
        history += tool("g1", gradleOutput(1))
        history += assistant(Triple("g2", "run_gradle", JSONObject()))
        history += tool("g2", gradleOutput(2))
        history += (1..3).flatMap { i -> readPair("r$i", fileBody(1, 250)) }

        val first = compactor.view(history, cacheWarm = false)
        assertTrue(first[3].optString("content").startsWith("[COMPACTED tool=run_gradle"))
        assertSame(history[5], first[5])
        assertTrue(first[7].optString("content").startsWith("[COMPACTED tool=read_file"))

        history += assistant(Triple("g3", "run_gradle", JSONObject()))
        history += tool("g3", gradleOutput(3))
        val second = compactor.view(history, cacheWarm = false)
        assertSame(first[3], second[3])
        assertTrue(second[5].optString("content").startsWith("[COMPACTED tool=run_gradle"))
        assertSame(history.last(), second.last())
    }

    @Test
    fun `protected gradle result does not count towards warm batch threshold`() {
        val gradle = tool("g", "x".repeat(20_000)).put("name", "run_gradle")
        val messages = prefix() + gradle + readPair("r1", fileBody(1, 40)) + readPair("r2", fileBody(1, 250))
        val compactor = ToolResultHistoryCompactor()
        var events = 0
        val emit: (String, JSONObject) -> Unit = { _, _ -> events++ }

        assertSame(messages, compactor.view(messages, cacheWarm = true, emit = emit))
        assertEquals(0, events)
        val cold = compactor.view(messages, cacheWarm = false, emit = emit)
        assertSame(gradle, cold[2])
        assertTrue(cold[4].optString("content").startsWith("[COMPACTED tool=read_file"))
        assertEquals(1, events)
    }

    @Test
    fun `small or sub-threshold tool results leave the list unchanged`() {
        // Older results are small (under MIN_COMPACT_CHARS) and the pending sum stays under the warm trigger.
        val messages =
            prefix() +
                tool("a", "x".repeat(500)) + tool("b", "x".repeat(500)) + tool("c", "x".repeat(500)) +
                tool("d", "x".repeat(500)) + tool("e", "x".repeat(500)) + tool("f", "x".repeat(500))
        assertSame(messages, ToolResultHistoryCompactor().view(messages))

        val mid = prefix() + tool("a", fileBody(1, 40)) + tool("b", fileBody(1, 40)) + tool("c", fileBody(1, 40)) +
            tool("d", fileBody(1, 40)) + tool("e", fileBody(1, 40))
        // 5 results of ~2.8k chars: the older one is 2.8k, below the 16k warm trigger.
        assertSame(mid, ToolResultHistoryCompactor().view(mid, cacheWarm = true))
    }

    @Test
    fun `cold cache compacts pending older results at once and keeps the newest verbatim`() {
        val messages = prefix() + (1..6).flatMap { i -> readPair("r$i", fileBody(1, 40)) }
        var emitted: JSONObject? = null
        val view = ToolResultHistoryCompactor().view(messages, cacheWarm = false) { type, payload ->
            if (type == "tool_result_compaction") emitted = payload
        }
        // The newest 4 tool results stay verbatim (count limit); the 2 older ones are summarized right away.
        val toolPositions = messages.indices.filter { messages[it].optString("role") == "tool" }
        assertEquals(messages.size, view.size)
        for (pos in toolPositions.take(2)) {
            assertTrue(view[pos].optString("content"), view[pos].optString("content").startsWith("[COMPACTED tool=read_file path="))
        }
        for (pos in toolPositions.drop(2)) assertSame(messages[pos], view[pos])
        for (i in messages.indices) {
            if (messages[i].optString("role") == "assistant") assertSame(messages[i], view[i])
        }
        assertEquals(2, emitted?.optInt("compactedCount"))
        assertEquals(false, emitted?.optBoolean("cacheWarm"))
    }

    @Test
    fun `warm cache batches older results only above the trigger and keeps recent results verbatim`() {
        // Eight large (~17.5k chars) reads. Only the newest fits the 16k verbatim budget, so seven are pending at once.
        val messages = prefix() + (1..8).flatMap { i -> readPair("t$i", fileBody(1, 250)) }
        var events = 0
        var compactedCount = -1
        val view =
            ToolResultHistoryCompactor().view(messages, cacheWarm = true) { type, payload ->
                if (type == "tool_result_compaction") {
                    events++
                    compactedCount = payload.optInt("compactedCount")
                }
            }
        assertEquals(1, events)
        assertEquals(7, compactedCount)
        assertEquals(messages.size, view.size)
        for (i in 0 until 2) assertSame("prefix must stay identical", messages[i], view[i])
        val toolPositions = messages.indices.filter { messages[it].optString("role") == "tool" }
        for ((n, pos) in toolPositions.dropLast(1).withIndex()) {
            val content = view[pos].optString("content")
            assertTrue(content, content.startsWith("[COMPACTED tool=read_file path="))
            assertEquals("t${n + 1}", view[pos].optString("tool_call_id"))
            assertEquals("tool", view[pos].optString("role"))
        }
        // The newest result stays verbatim.
        assertSame(messages.last(), view.last())
        // The input list is not mutated.
        assertTrue(messages[3].optString("content").startsWith("1: fun handler1"))
    }

    @Test
    fun `summary keeps path, line range, symbols and fits in one short line`() {
        val compactor = ToolResultHistoryCompactor()
        val args = JSONObject().put("path", "src/feature/Parser.kt").put("start_line", 1).put("end_line", 250)
        val summary = compactor.summarize("read_file", args, fileBody(1, 250))
        assertEquals(
            "[COMPACTED tool=read_file path=src/feature/Parser.kt lines=1-250 symbols=handler1,handler51,handler101 was=${fileBody(1, 250).length}ch]",
            summary,
        )
        assertFalse(summary.contains('\n'))
        assertTrue(summary.length < 250)
    }

    @Test
    fun `shell summary keeps exit code and error count`() {
        val compactor = ToolResultHistoryCompactor()
        val summary = compactor.summarize("run_gradle", null, gradleOutput(1))
        assertTrue(summary, summary.contains("exit=1"))
        assertTrue(summary, summary.contains("errors=4"))
        assertTrue(summary, summary.contains("was=${gradleOutput(1).length}ch"))
        assertFalse(summary.contains('\n'))
    }

    @Test
    fun `search summary keeps the files it searched`() {
        val compactor = ToolResultHistoryCompactor()
        val summary = compactor.summarize("rg_search", JSONObject().put("query", "handler").put("path", "src"), rgOutput(3))
        assertTrue(summary, summary.startsWith("[COMPACTED tool=rg_search path=src"))
        assertTrue(summary, summary.contains("errors=0"))
    }

    @Test
    fun `replacements are sticky and reused by identity across later turns`() {
        val compactor = ToolResultHistoryCompactor()
        val history = ArrayList(prefix())
        for (i in 1..6) history += tool("t$i", fileBody(1, 250))
        val first = compactor.view(history, cacheWarm = true)
        val summaryAt2 = first[2].optString("content")
        assertTrue(summaryAt2.startsWith("[COMPACTED"))

        // Turns move on: more results arrive and the window moves forward. Replacements made earlier must not change.
        for (i in 7..9) history += tool("t$i", fileBody(1, 250))
        val second = compactor.view(history, cacheWarm = true)
        for (i in 2..6) {
            assertSame(first[i], second[i])
            assertEquals(first[i].toString(), second[i].toString())
        }
        assertEquals(summaryAt2, second[2].optString("content"))
    }

    @Test
    fun `failure in the compactor returns the original list`() {
        val boom =
            object : JSONObject() {
                override fun optString(key: String): String = throw IllegalStateException("boom")

                override fun optString(
                    key: String,
                    defaultValue: String,
                ): String = throw IllegalStateException("boom")
            }
        val messages = prefix() + listOf(boom, tool("x", fileBody(1, 250)))
        assertSame(messages, ToolResultHistoryCompactor().view(messages, cacheWarm = false))
    }

    @Test
    fun `replay of 30 turns cuts worker input over half, keeps recent context, and breaks the cache only on batch events`() {
        val compactor = ToolResultHistoryCompactor()
        var batchEvents = 0
        val emit: (String, JSONObject) -> Unit = { type, _ -> if (type == "tool_result_compaction") batchEvents++ }
        val history = ArrayList(prefix())
        var rawTotal = 0L
        var viewTotal = 0L
        var cacheBreaks = 0
        var previous: List<JSONObject>? = null
        val turns = 30
        for (turn in 1..turns) {
            when (turn % 3) {
                0 -> {
                    val c = Triple("c$turn", "read_file", JSONObject().put("path", "src/feature/File$turn.kt").put("start_line", 1).put("end_line", 250))
                    history += assistant(c)
                    history += tool(c.first, fileBody(1, 250))
                }
                1 -> {
                    val c = Triple("c$turn", "run_gradle", JSONObject().put("task", ":vps-runner:test"))
                    history += assistant(c)
                    history += tool(c.first, gradleOutput(turn))
                }
                else -> {
                    val search = Triple("s$turn", "rg_search", JSONObject().put("query", "handler").put("path", "src"))
                    val read = Triple("r$turn", "read_file", JSONObject().put("path", "src/feature/File$turn.kt").put("start_line", 1).put("end_line", 120))
                    history += assistant(search, read)
                    history += tool(search.first, rgOutput(turn))
                    history += tool(read.first, fileBody(1, 120))
                }
            }
            val raw = history.toList()
            val view = compactor.view(raw, cacheWarm = true, emit = emit)
            rawTotal += chars(raw)
            viewTotal += chars(view)

            // Recent context: the newest tool result and the newest assistant turn are byte-identical to raw.
            assertEquals(raw.last().toString(), view.last().toString())
            val lastAssistant = raw.last { it.optString("role") == "assistant" }
            assertEquals(lastAssistant.toString(), view.last { it.optString("role") == "assistant" }.toString())

            previous?.let { prev ->
                if (!isPrefixOf(prev, view)) cacheBreaks++
            }
            previous = view
        }

        val finalViewChars = chars(previous!!)
        val finalRawChars = chars(history)
        val reduction = 1.0 - viewTotal.toDouble() / rawTotal.toDouble()
        println(
            "P33b replay: turns=$turns rawTotalChars=$rawTotal viewTotalChars=$viewTotal " +
                "reduction=${"%.1f".format(reduction * 100)}% " +
                "finalTurnRawChars=$finalRawChars finalTurnViewChars=$finalViewChars " +
                "batchEvents=$batchEvents cacheBreaks=$cacheBreaks",
        )

        assertTrue("reduction ${"%.1f".format(reduction * 100)}% must exceed 50%", reduction > 0.5)
        assertTrue("final turn $finalViewChars chars must be under half of $finalRawChars", finalViewChars * 2 < finalRawChars)
        // A batch rewrites earlier bytes once, which breaks the cache. Every other turn only appends.
        assertEquals(batchEvents, cacheBreaks)
        assertTrue(batchEvents > 0)
    }
}
