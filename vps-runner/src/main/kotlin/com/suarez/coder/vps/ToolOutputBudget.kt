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

    /** A read whose text exceeds this many chars is cut to [READ_FILE_CHAR_KEEP] chars, whatever its line count. */
    private const val READ_FILE_MAX_CHARS = 24_000
    private const val READ_FILE_CHAR_KEEP = 16_000
    private const val GENERIC_MAX_CHARS = 24_000
    private const val GENERIC_HEAD_CHARS = 16_000
    private const val GENERIC_TAIL_CHARS = 6_000
    private const val GENERIC_MID_ERROR_LINES = 60

    private val ERROR_LINE_PATTERNS =
        listOf("error", "e: ", "exception", "failed", "failure", "caused by", "fatal", "panic", "assert")

    private val NUMBERED_LINE = Regex("""^(\d+):""")
    private val EOF_MARKER = Regex("""^\[EOF - line (\d+) of (\d+)\]$""")

    /** Kotlin/Gradle compiler diagnostic line, e.g. `e: file:///.../Foo.kt:5:10 Unresolved reference: bar`. */
    fun isCompilerDiagnostic(line: String): Boolean = line.trimStart().startsWith("e:")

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
            val startLine = args?.let { it.optInt("start_line", it.optInt("startLine", 0)) } ?: 0
            val lines = output.split('\n')
            val numberedCount = lines.count { NUMBERED_LINE.containsMatchIn(it) }
            if (startLine <= 0) {
                if (numberedCount > READ_FILE_LINE_TRIGGER) {
                    val total = totalLines(lines)
                    val kept = lines.take(READ_FILE_HEAD_KEEP)
                    val marker =
                        "[TRUNCATED: showing lines 1-$READ_FILE_HEAD_KEEP of $total. " +
                            "Call read_file with start_line/end_line, or rg_search for a symbol, to see more.]"
                    notifyReadTruncated(kept, onReadTruncated)
                    return emitAndJoin(kept + marker, output, toolName, "read_file_head", emit)
                }
            } else if (numberedCount > READ_FILE_RANGE_KEEP) {
                val first = firstLineNumber(lines) ?: 1
                val kept = lines.take(READ_FILE_RANGE_KEEP)
                val last = lastLineNumber(kept) ?: (first + READ_FILE_RANGE_KEEP - 1)
                val marker = "[TRUNCATED: showing lines $first-$last. Request the next range to continue.]"
                notifyReadTruncated(kept, onReadTruncated)
                return emitAndJoin(kept + marker, output, toolName, "read_file_range", emit)
            }
            // Line-count rules passed, but long lines can still make the read huge (P20a gap: a 600-line
            // range of long lines reached 37.7k chars). Cap by characters for every read.
            if (output.length <= READ_FILE_MAX_CHARS) return output
            return readFileCharCap(output, lines, onReadTruncated, emit)
        }
        if (output.length <= GENERIC_MAX_CHARS) return output
        return headTail(toolName, output, emit)
    }

    /** Keeps whole leading lines up to [READ_FILE_CHAR_KEEP] chars; a single oversized line is cut to that length. */
    private fun readFileCharCap(
        output: String,
        lines: List<String>,
        onReadTruncated: (Int?) -> Unit,
        emit: (String, JSONObject) -> Unit,
    ): String {
        val kept = ArrayList<String>()
        var used = 0
        for (line in lines) {
            if (used + line.length + 1 > READ_FILE_CHAR_KEEP) break
            kept += line
            used += line.length + 1
        }
        if (kept.isEmpty()) kept += lines.first().take(READ_FILE_CHAR_KEEP)
        val first = firstLineNumber(lines) ?: 1
        val last = lastLineNumber(kept) ?: kept.size
        val marker =
            "[TRUNCATED: output is ${output.length} chars; showing lines $first-$last within a " +
                "$READ_FILE_CHAR_KEEP-char budget. Request a narrower start_line/end_line range to see more.]"
        notifyReadTruncated(kept, onReadTruncated)
        return emitAndJoin(kept + marker, output, "read_file", "read_file_chars", emit)
    }

    private fun headTail(
        toolName: String,
        output: String,
        emit: (String, JSONObject) -> Unit,
    ): String {
        val tailStart = (output.length - GENERIC_TAIL_CHARS).coerceAtLeast(0)
        // No newline after the head budget (long/minified line): cut at the budget itself, never past tailStart.
        val headCut =
            output
                .indexOf('\n', GENERIC_HEAD_CHARS)
                .let { if (it < 0) GENERIC_HEAD_CHARS else it }
                .coerceAtMost(tailStart)
        val head = output.substring(0, headCut)
        val nextNl = output.indexOf('\n', tailStart)
        val tail = if (nextNl < 0) output.substring(tailStart) else output.substring(nextNl + 1)
        val middle = if (headCut + 1 < tailStart) output.substring(headCut + 1, tailStart) else ""
        val errorLines =
            middle
                .split('\n')
                .filter { line -> ERROR_LINE_PATTERNS.any { line.contains(it, ignoreCase = true) } }
                // Stable sort: compiler diagnostics first, original order kept inside each group.
                .sortedBy { if (isCompilerDiagnostic(it)) 0 else 1 }
                .take(GENERIC_MID_ERROR_LINES)
        val omitted = (output.length - head.length - tail.length).coerceAtLeast(0)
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
