package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Thread-safe per-job collector: tool call latency, tool error counts and KV-cache hit ratio.
 *
 * Purely observational. Records are added by the runner around tool calls and LLM usage; the result is
 * emitted as a compact JSON object (`toolLatency`) in `job_summary` / terminal events and `/v2/jobs/{id}`.
 */
class ToolLatencySummary {
    /** Aggregated stats for one tool name. */
    data class ToolStat(
        val tool: String,
        val calls: Int,
        val errors: Int,
        val totalMs: Long,
        val maxMs: Long,
        val outputChars: Long = 0L,
    ) {
        val avgMs: Long get() = if (calls > 0) totalMs / calls else 0L

        fun toJson(): JSONObject =
            JSONObject()
                .put("tool", tool)
                .put("calls", calls)
                .put("errors", errors)
                .put("totalMs", totalMs)
                .put("avgMs", avgMs)
                .put("maxMs", maxMs)
                .put("outputChars", outputChars)
    }

    private class Acc {
        var calls = 0
        var errors = 0
        var totalMs = 0L
        var maxMs = 0L
        var outputChars = 0L
    }

    private val lock = Any()
    private val byTool = LinkedHashMap<String, Acc>()
    private var inputTokens = 0L
    private var cachedTokens = 0L
    private var llmCalls = 0

    /**
     * Records one finished tool call. Negative durations are clamped to 0; a blank name becomes "unknown".
     * [outputChars] is the size of the tool's result, so before/after token comparisons are possible per tool.
     */
    fun recordToolCall(
        tool: String,
        durationMs: Long,
        isError: Boolean,
        outputChars: Long = 0L,
    ) {
        val name = tool.trim().take(MAX_TOOL_NAME_CHARS).ifBlank { "unknown" }
        val ms = durationMs.coerceAtLeast(0L)
        synchronized(lock) {
            val bucket = if (name in byTool || byTool.size < MAX_TRACKED_TOOLS - 1) name else OTHER_TOOL
            val acc = byTool.getOrPut(bucket) { Acc() }
            acc.calls++
            if (isError) acc.errors++
            acc.totalMs += ms
            if (ms > acc.maxMs) acc.maxMs = ms
            acc.outputChars += outputChars.coerceAtLeast(0L)
        }
    }

    /** Records one LLM call's prompt and cached-prompt token counts (KV-cache hit accounting). */
    fun recordLlmUsage(
        inputTokens: Long,
        cachedTokens: Long,
    ) {
        val inTok = inputTokens.coerceAtLeast(0L)
        synchronized(lock) {
            llmCalls++
            this.inputTokens += inTok
            this.cachedTokens += cachedTokens.coerceAtLeast(0L).coerceAtMost(inTok)
        }
    }

    val totalCalls: Int get() = synchronized(lock) { byTool.values.sumOf { it.calls } }
    val totalErrors: Int get() = synchronized(lock) { byTool.values.sumOf { it.errors } }

    val cacheHitPct: Int
        get() =
            synchronized(lock) {
                if (inputTokens > 0L) (cachedTokens.toDouble() * 100.0 / inputTokens).toInt().coerceIn(0, 100) else 0
            }

    /** Per-tool stats, slowest total time first; ties broken by tool name for deterministic output. */
    fun stats(): List<ToolStat> =
        synchronized(lock) {
            byTool.map { (name, a) -> ToolStat(name, a.calls, a.errors, a.totalMs, a.maxMs, a.outputChars) }
        }.sortedWith(compareByDescending<ToolStat> { it.totalMs }.thenBy { it.tool })

    fun toJson(): JSONObject = synchronized(lock) {
        val all = stats()
        val tools = JSONArray()
        all.take(MAX_TOOLS_IN_JSON).forEach { tools.put(it.toJson()) }
        val (inTok, cached, llm) = synchronized(lock) { Triple(inputTokens, cachedTokens, llmCalls) }
        JSONObject()
            .put("totalCalls", all.sumOf { it.calls })
            .put("totalErrors", all.sumOf { it.errors })
            .put("totalMs", all.sumOf { it.totalMs })
            .put("llmCalls", llm)
            .put("inputTokens", inTok)
            .put("cachedTokens", cached)
            .put("cacheHitPct", cacheHitPct)
            .put("tools", tools)
    }

    /** One-line human text, e.g. `tools: 3 calls, 1 err | run_gradle 2x 1.5s (1 err), read_file 1x 40ms | kv-cache 50%`. */
    fun format(): String {
        val all = stats()
        if (all.isEmpty()) return "tools: none | kv-cache $cacheHitPct%"
        val calls = all.sumOf { it.calls }
        val errors = all.sumOf { it.errors }
        val shown =
            all.take(MAX_TOOLS_IN_TEXT).joinToString(", ") { s ->
                val err = if (s.errors > 0) " (${s.errors} err)" else ""
                "${s.tool} ${s.calls}x ${formatMs(s.totalMs)}$err"
            }
        val more = if (all.size > MAX_TOOLS_IN_TEXT) ", +${all.size - MAX_TOOLS_IN_TEXT} more" else ""
        return "tools: $calls calls, $errors err | $shown$more | kv-cache $cacheHitPct%"
    }

    companion object {
        const val MAX_TOOLS_IN_JSON = 20
        const val MAX_TOOLS_IN_TEXT = 5
        const val MAX_TRACKED_TOOLS = 64
        const val MAX_TOOL_NAME_CHARS = 100
        const val OTHER_TOOL = "[other]"

        fun formatMs(ms: Long): String = if (ms < 1_000L) "${ms}ms" else String.format(Locale.ROOT, "%.1fs", ms / 1000.0)

        /** True when a tool result string is a failure (tool exception, or a non-zero Gradle exit line). */
        fun isErrorResult(
            tool: String,
            output: String,
        ): Boolean {
            if (output.startsWith("ARAÇ HATASI")) return true
            if (tool == "run_gradle" && output.startsWith("exit=")) {
                val code = output.removePrefix("exit=").takeWhile { it.isDigit() || it == '-' }.toIntOrNull()
                return code != null && code != 0
            }
            return false
        }
    }
}
