package com.suarez.coder.vps

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * P20a: tool output budget for the worker loop. Trims oversized tool results before they are
 * appended to the conversation, keeping error lines. Behind env flag `TESSERA_TOOL_OUTPUT_BUDGET`
 * (default OFF; only the exact value `on`, case-insensitive, enables it). Fail-safe: any exception
 * inside the budget code is caught and the original output is returned unchanged. Deterministic,
 * no I/O.
 */
object ToolOutputBudget {
    const val ENV_FLAG = "TESSERA_TOOL_OUTPUT_BUDGET"

    private const val READ_FILE_LINE_TRIGGER = 400
    private const val READ_FILE_HEAD_KEEP = 250
    private const val READ_FILE_RANGE_KEEP = 600
    private const val GENERIC_MAX_CHARS = 24_000
    private const val GENERIC_HEAD_CHARS = 16_000
    private const val GENERIC_TAIL_CHARS = 6_000
    private const val GENERIC_MID_ERROR_LINES = 60

    private val ERROR_LINE_PATTERNS =
        listOf("error", "e: ", "exception", "failed", "failure", "caused by", "fatal", "panic", "assert")

    private val NUMBERED_LINE = Regex("""^(\d+):""")
    private val EOF_MARKER = Regex("""^\[EOF - line (\d+) of (\d+)\]$""")

    /** True only when the env flag is exactly `on` (case-insensitive, trimmed). */
    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean = env[ENV_FLAG]?.trim()?.equals("on", ignoreCase = true) == true

    /**
     * Applies the budget to a tool result. Returns [output] unchanged when disabled, when the
     * output is within limits, or on any exception (fail-safe). Emits one `tool_output_budget`
     * event when it truncates.
     *
     * When a `read_file` result is truncated, [onReadTruncated] receives the last line number the
     * model actually sees (the last numbered line kept), or null when that line cannot be determined.
     * Callers use it to record only the delivered range, not the range that was requested.
     */
    fun apply(
        toolName: String,
        args: JSONObject?,
        output: String,
        env: Map<String, String> = System.getenv(),
        onReadTruncated: (deliveredLastLine: Int?) -> Unit = {},
        emit: (String, JSONObject) -> Unit = { _, _ -> },
    ): String {
        if (!isEnabled(env)) return output
        return try {
            applyInternal(toolName, args, output, onReadTruncated, emit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            output
        }
    }

    private fun applyInternal(
        toolName: String,
        args: JSONObject?,
        output: String,
        onReadTruncated: (Int?) -> Unit,
        emit: (String, JSONObject) -> Unit,
    ): String {
        if (toolName == "read_file") {
            val startLine = args?.optInt("start_line", 0) ?: 0
            val lines = output.split('\n')
            val numberedCount = lines.count { NUMBERED_LINE.containsMatchIn(it) }
            if (startLine <= 0) {
                if (numberedCount <= READ_FILE_LINE_TRIGGER) return output
                val total = totalLines(lines)
                val kept = lines.take(READ_FILE_HEAD_KEEP)
                val marker =
                    "[TRUNCATED: showing lines 1-$READ_FILE_HEAD_KEEP of $total. " +
                        "Call read_file with start_line/end_line, or rg_search for a symbol, to see more.]"
                notifyReadTruncated(kept, onReadTruncated)
                return emitAndJoin(kept + marker, output, toolName, "read_file_head", emit)
            }
            if (numberedCount <= READ_FILE_RANGE_KEEP) return output
            val first = firstLineNumber(lines) ?: 1
            val kept = lines.take(READ_FILE_RANGE_KEEP)
            val last = lastLineNumber(kept) ?: (first + READ_FILE_RANGE_KEEP - 1)
            val marker = "[TRUNCATED: showing lines $first-$last. Request the next range to continue.]"
            notifyReadTruncated(kept, onReadTruncated)
            return emitAndJoin(kept + marker, output, toolName, "read_file_range", emit)
        }
        if (output.length <= GENERIC_MAX_CHARS) return output
        return headTail(toolName, output, emit)
    }

    private fun headTail(
        toolName: String,
        output: String,
        emit: (String, JSONObject) -> Unit,
    ): String {
        val headCut = output.indexOf('\n', GENERIC_HEAD_CHARS).let { if (it < 0) output.length else it }
        val head = output.substring(0, headCut)
        val tailStart = (output.length - GENERIC_TAIL_CHARS).coerceAtLeast(0)
        val nextNl = output.indexOf('\n', tailStart)
        val tail = if (nextNl < 0) output.substring(tailStart) else output.substring(nextNl + 1)
        val middle = output.substring(headCut + 1, tailStart)
        val errorLines =
            middle
                .split('\n')
                .filter { line -> ERROR_LINE_PATTERNS.any { line.contains(it, ignoreCase = true) } }
                .take(GENERIC_MID_ERROR_LINES)
        val omitted = output.length - head.length - tail.length
        val marker =
            "[TRUNCATED $toolName: $omitted characters omitted from the middle; " +
                "error lines kept. Narrow the command or range to see the rest.]"
        val parts =
            buildList {
                add(head)
                if (errorLines.isNotEmpty()) add(errorLines.joinToString("\n"))
                add(marker)
                add(tail)
            }
        return emitAndJoin(parts, output, toolName, "head_tail", emit)
    }

    private fun notifyReadTruncated(
        kept: List<String>,
        onReadTruncated: (Int?) -> Unit,
    ) {
        runCatching { onReadTruncated(lastLineNumber(kept)) }
    }

    private fun emitAndJoin(
        parts: List<String>,
        original: String,
        toolName: String,
        rule: String,
        emit: (String, JSONObject) -> Unit,
    ): String {
        val result = parts.joinToString("\n")
        runCatching {
            emit(
                "tool_output_budget",
                JSONObject()
                    .put("tool", toolName)
                    .put("originalChars", original.length)
                    .put("keptChars", result.length)
                    .put("rule", rule),
            )
        }
        return result
    }

    private fun totalLines(lines: List<String>): Int {
        for (line in lines.asReversed()) {
            val m = EOF_MARKER.matchEntire(line.trim())
            if (m != null) return m.groupValues[2].toInt()
        }
        return lastLineNumber(lines) ?: lines.size
    }

    private fun firstLineNumber(lines: List<String>): Int? =
        lines.firstNotNullOfOrNull {
            NUMBERED_LINE
                .find(it)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        }

    private fun lastLineNumber(lines: List<String>): Int? =
        lines.lastNotNullOrNull {
            NUMBERED_LINE
                .find(it)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        }

    private inline fun <T> List<T>.lastNotNullOrNull(transform: (T) -> Int?): Int? {
        for (i in size - 1 downTo 0) {
            val v = transform(this[i])
            if (v != null) return v
        }
        return null
    }
}
