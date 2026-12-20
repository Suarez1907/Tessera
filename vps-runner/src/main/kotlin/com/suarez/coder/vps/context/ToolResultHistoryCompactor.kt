package com.suarez.coder.vps.context

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.IdentityHashMap

/**
 * P33b: opt-in compaction of older native tool results in the worker prompt. Behind env flag
 * `TESSERA_TOOL_RESULT_COMPACTION` (default OFF; only the exact value `on`, case-insensitive, enables it).
 *
 * Rules:
 * - The newest [KEEP_RECENT_TOOL_RESULTS] `role=tool` messages stay verbatim, limited by [RECENT_CHAR_BUDGET]
 *   (the newest result always stays, even when it alone is larger).
 * - Older tool results of at least [MIN_COMPACT_CHARS] chars are candidates. They are replaced by a one-line
 *   summary (tool, path, line range, exit code, error count or symbols, original size) only when the candidates'
 *   raw size reaches [BATCH_TRIGGER_CHARS]. The whole pending batch is replaced in one step.
 * - Each replacement is stored by message identity and reused on every later turn, so it never changes again.
 *
 * KV-cache: between batch events the prompt bytes only grow by appending, so the cached prefix stays valid. A batch
 * event rewrites bytes starting at the oldest replaced message, which breaks the cache once. When [view] is told the
 * cache is warm, a batch waits for [BATCH_TRIGGER_CHARS] of raw candidates. When the cache is cold, a batch runs at
 * once because the call pays full prefill regardless.
 *
 * Only the content of `role=tool` messages changes. Assistant `tool_calls` and `tool_call_id` pairing stay intact, and
 * the input list is never mutated. Fail-safe: any exception returns the input list unchanged.
 */
class ToolResultHistoryCompactor(
    private val envProvider: (String) -> String? = System::getenv,
) {
    /** Original message -> replacement. Identity keys: the same message object is reused across turns. */
    private val replacements = IdentityHashMap<JSONObject, JSONObject>()

    fun isEnabled(): Boolean = envProvider(ENV_FLAG)?.trim()?.equals("on", ignoreCase = true) == true

    /**
     * Returns the prompt view of [messages]. [emit] receives one `tool_result_compaction` event per batch.
     * Returns [messages] itself when the flag is off, nothing was replaced, or any error occurred.
     */
    fun view(
        messages: List<JSONObject>,
        cacheWarm: Boolean = true,
        emit: (String, JSONObject) -> Unit = { _, _ -> },
    ): List<JSONObject> {
        if (!isEnabled()) return messages
        return try {
            viewInternal(messages, cacheWarm, emit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            messages
        }
    }

    private fun viewInternal(
        messages: List<JSONObject>,
        cacheWarm: Boolean,
        emit: (String, JSONObject) -> Unit,
    ): List<JSONObject> {
        val toolIndices = messages.indices.filter { messages[it].optString("role") == ROLE_TOOL }
        if (toolIndices.isNotEmpty()) {
            val recentFrom = recentWindowStart(messages, toolIndices)
            val pending =
                toolIndices
                    .filter { it < recentFrom }
                    .map { messages[it] }
                    .filter { !replacements.containsKey(it) && it.optString("content").length >= MIN_COMPACT_CHARS }
            // Warm cache: a rewrite breaks the cached prefix, so wait for a large pending batch.
            // Cold cache: the next call pays full prefill anyway, so the rewrite costs nothing extra.
            val threshold = if (cacheWarm) BATCH_TRIGGER_CHARS else MIN_COMPACT_CHARS
            if (pending.sumOf { it.optString("content").length } >= threshold) {
                val calls = indexToolCalls(messages)
                var beforeChars = 0
                var afterChars = 0
                for (message in pending) {
                    val content = message.optString("content")
                    val callId = message.optString("tool_call_id")
                    val (name, args) = calls[callId] ?: (message.optString("name") to null)
                    val summary = summarize(name, args, content)
                    replacements[message] = JSONObject(message.toString()).put("content", summary)
                    beforeChars += content.length
                    afterChars += summary.length
                }
                runCatching {
                    emit(
                        "tool_result_compaction",
                        JSONObject()
                            .put("compactedCount", pending.size)
                            .put("beforeChars", beforeChars)
                            .put("afterChars", afterChars)
                            .put("keptVerbatim", KEEP_RECENT_TOOL_RESULTS)
                            .put("cacheWarm", cacheWarm),
                    )
                }
            }
        }
        if (replacements.isEmpty()) return messages
        return messages.map { replacements[it] ?: it }
    }

    /**
     * Index of the oldest tool message kept verbatim. Walks back from the newest result: the newest is always kept,
     * then up to [KEEP_RECENT_TOOL_RESULTS] - 1 more while their total stays within [RECENT_CHAR_BUDGET].
     * The boundary only moves forward as results are appended, so a verbatim result never becomes a candidate
     * without a batch event.
     */
    private fun recentWindowStart(
        messages: List<JSONObject>,
        toolIndices: List<Int>,
    ): Int {
        var kept = 0
        var chars = 0
        var from = toolIndices.last()
        for (index in toolIndices.asReversed()) {
            if (kept >= KEEP_RECENT_TOOL_RESULTS) break
            val len = messages[index].optString("content").length
            if (kept > 0 && chars + len > RECENT_CHAR_BUDGET) break
            kept++
            chars += len
            from = index
        }
        return from
    }

    /** `tool_call_id` -> (tool name, parsed arguments) from every assistant `tool_calls` entry in the history. */
    private fun indexToolCalls(messages: List<JSONObject>): Map<String, Pair<String, JSONObject?>> {
        val out = HashMap<String, Pair<String, JSONObject?>>()
        for (message in messages) {
            val calls = message.optJSONArray("tool_calls") ?: continue
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id").trim()
                if (id.isEmpty()) continue
                val function = call.optJSONObject("function")
                val name = function?.optString("name").orEmpty().trim()
                val args = function?.optString("arguments").orEmpty().let { text -> runCatching { JSONObject(text) }.getOrNull() }
                out[id] = name to args
            }
        }
        return out
    }

    /** One-line summary of a tool result. Deterministic: same inputs give the same text. */
    internal fun summarize(
        toolName: String,
        args: JSONObject?,
        content: String,
    ): String {
        val name = toolName.ifBlank { "unknown" }
        val fields = ArrayList<String>()
        fields += "tool=${clean(name)}"
        pathOf(args)?.let { fields += "path=$it" }
        lineRange(name, args, content)?.let { fields += "lines=$it" }
        exitCodeOf(content)?.let { fields += "exit=$it" }
        if (name in READ_TOOLS) {
            val symbols =
                SYMBOL_DECLARATION
                    .findAll(content)
                    .map { it.groupValues[1] }
                    .distinct()
                    .take(MAX_SYMBOLS)
                    .toList()
            if (symbols.isNotEmpty()) fields += "symbols=${symbols.joinToString(",") { clean(it) }}"
        } else {
            fields += "errors=${content.lineSequence().count { ERROR_LINE.containsMatchIn(it) }}"
        }
        fields += "was=${content.length}ch"
        return "[COMPACTED ${fields.joinToString(" ")}]"
    }

    private fun pathOf(args: JSONObject?): String? {
        val single = args?.optString("path").orEmpty().trim()
        if (single.isNotEmpty()) return clean(single)
        val files = args?.optJSONArray("files") ?: return null
        val paths =
            (0 until minOf(files.length(), MAX_PATHS))
                .mapNotNull { files.optJSONObject(it)?.optString("path")?.trim()?.takeIf { p -> p.isNotEmpty() } }
        return paths.takeIf { it.isNotEmpty() }?.joinToString(",") { clean(it) }
    }

    private fun lineRange(
        toolName: String,
        args: JSONObject?,
        content: String,
    ): String? {
        if (toolName in READ_TOOLS) {
            val numbered = content.lineSequence().mapNotNull { NUMBERED_LINE.find(it)?.groupValues?.get(1)?.toIntOrNull() }.toList()
            if (numbered.isNotEmpty()) return "${numbered.first()}-${numbered.last()}"
        }
        val start = args?.optInt("start_line", -1) ?: -1
        if (start <= 0) return null
        val end = args?.optInt("end_line", -1) ?: -1
        return if (end > 0) "$start-$end" else "$start-"
    }

    private fun exitCodeOf(content: String): Int? =
        (EXIT_PREFIX.find(content) ?: EXIT_LABEL.find(content))?.groupValues?.get(1)?.toIntOrNull()

    /** Single-line, bounded field text: whitespace becomes `_`, long values are cut. */
    private fun clean(value: String): String = value.replace(WHITESPACE, "_").take(MAX_FIELD_CHARS)

    companion object {
        const val ENV_FLAG = "TESSERA_TOOL_RESULT_COMPACTION"
        /** Newest tool results kept verbatim (the newest always counts, even if it alone exceeds the char budget). */
        const val KEEP_RECENT_TOOL_RESULTS = 4
        const val RECENT_CHAR_BUDGET = 16_000
        const val MIN_COMPACT_CHARS = 1_000
        /** Pending raw candidates that trigger one batch replacement while the cache is warm. */
        const val BATCH_TRIGGER_CHARS = 16_000

        private const val ROLE_TOOL = "tool"
        private const val MAX_SYMBOLS = 3
        private const val MAX_PATHS = 5
        private const val MAX_FIELD_CHARS = 160
        private val READ_TOOLS = setOf("read_file", "batch_read_files")

        private val WHITESPACE = Regex("\\s+")
        private val NUMBERED_LINE = Regex("""^(\d+):""")
        private val SYMBOL_DECLARATION = Regex("""\b(?:fun|class|object|interface|def|func)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val ERROR_LINE = Regex("""(?i)\b(error|exception|failed|failure|fatal|panic)\b|^e: """)
        private val EXIT_PREFIX = Regex("""^exit=(-?\d+)""", RegexOption.MULTILINE)
        private val EXIT_LABEL = Regex("""exit(?:\s*code)?\s*[:=]\s*(-?\d+)""", RegexOption.IGNORE_CASE)

        /** True only when the flag is exactly `on` (case-insensitive, trimmed). Default OFF. */
        fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
            env[ENV_FLAG]?.trim()?.equals("on", ignoreCase = true) == true
    }
}
