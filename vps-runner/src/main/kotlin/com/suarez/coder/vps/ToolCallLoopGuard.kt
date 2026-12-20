package com.suarez.coder.vps

import com.suarez.coder.policy.HarnessThresholds
import org.json.JSONObject

/**
 * Stops deterministic tool-call loops without preventing different tools or arguments from making progress.
 * Counts are per normalized tool invocation, so interleaved identical calls are detected as well as consecutive ones.
 */
class ToolCallLoopGuard(
    private val threshold: Int = DEFAULT_THRESHOLD,
) {
    private data class CallKey(
        val tool: String,
        val normalizedArgs: String,
    )

    /** [firstStep] is the 1-based check number of the first identical call, used to refer back to its result. */
    private class Entry(
        var count: Int,
        val firstStep: Int,
    )

    private val counts = mutableMapOf<CallKey, Entry>()
    private var step = 0

    init {
        require(threshold >= 2) { "threshold must be at least 2" }
    }

    /** Returns a loop-breaker message on the [threshold]-th identical call; otherwise executes normally. */
    @Synchronized
    fun check(
        tool: String,
        args: JSONObject,
    ): String? = check(tool, normalizeArguments(tool, args))

    /** String-based entry point useful for callers which already canonicalize their arguments. */
    @Synchronized
    fun check(
        tool: String,
        normalizedArgs: String,
    ): String? {
        val normalizedTool = tool.trim()
        step++
        val key = CallKey(normalizedTool, normalizedArgs.trim())
        val entry = counts.getOrPut(key) { Entry(0, step) }
        entry.count++
        if (entry.count < threshold) return null
        return if (normalizedTool == "read_file" || normalizedTool == "rg_search") {
            readLoopWarning(entry.firstStep)
        } else {
            "[LOOP-BREAKER:$normalizedTool] Identical tool call repeated $threshold times. " +
                "Stop repeating this call and proceed with a different action or different arguments."
        }
    }

    /** File changes make fresh reads/verification meaningful; identical shell loops remain guarded. */
    @Synchronized
    fun onFilesChanged() {
        val iterator = counts.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().tool != "run_shell") iterator.remove()
        }
    }

    @Synchronized
    fun reset() = counts.clear()

    companion object {
        val DEFAULT_THRESHOLD = HarnessThresholds.DEFAULT.toolCallLoopThreshold
        /** Common start of every read-loop note; the runner matches its own breaker message on it too. */
        const val READ_LOOP_BREAKER_PREFIX = "[Bu arama/dosya "

        /** Neutral note: the earlier result is still in context, so the model can reuse it without a re-read. */
        fun readLoopWarning(shownAtStep: Int): String =
            "[Bu arama/dosya $shownAtStep. adımda gösterildi; sonuç bağlamda mevcut.]"

        /** Stable key ordering and read-window defaults make semantically identical calls compare equal. */
        fun normalizeArguments(
            tool: String,
            args: JSONObject,
        ): String =
            when (tool.trim()) {
                "read_file" -> {
                    val path = args.optString("path").trim().replace('\\', '/').removePrefix("./")
                    val start = args.optInt("start_line", -1).takeIf { it > 0 }?.toString().orEmpty()
                    val end = args.optInt("end_line", -1).takeIf { it > 0 }?.toString().orEmpty()
                    "path=$path|start=$start|end=$end"
                }

                "rg_search" -> {
                    val query = args.optString("query").trim()
                    val path = args.optString("path").trim().replace('\\', '/').removePrefix("./").ifBlank { "." }
                    "query=$query|path=$path"
                }

                else ->
                    args
                        .keys()
                        .asSequence()
                        .sorted()
                        .joinToString("|") { key -> "$key=${args.opt(key)}" }
            }
    }
}
