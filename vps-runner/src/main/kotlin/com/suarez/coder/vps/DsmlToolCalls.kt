package com.suarez.coder.vps

import org.json.JSONObject
import org.json.JSONTokener

/**
 * Some models (e.g. DeepSeek-V4.1-Flash) write a tool call as DSML markup inside the message text instead of
 * in `tool_calls`:
 *
 * ```
 * <｜DSML｜function_calls>
 *   <｜DSML｜invoke name="run_shell">
 *     <｜DSML｜parameter name="command" string="true">ls</｜DSML｜parameter>
 *   </｜DSML｜invoke>
 * </｜DSML｜function_calls>
 * ```
 *
 * Both the full-width bar (U+FF5C) and the ASCII bar are accepted. Only complete invoke blocks become calls.
 * Truncated blocks are left alone.
 */
internal object DsmlToolCalls {
    data class Call(
        val name: String,
        val args: JSONObject,
    )

    data class Extracted(
        val calls: List<Call>,
        /** The text with the complete invoke blocks and their wrapper removed. Equal to the input when no call was found. */
        val text: String,
    )

    private const val BAR = "[｜|]"

    private val INVOKE =
        Regex(
            "<${BAR}DSML${BAR}invoke\\s+name=\"([^\"]*)\"\\s*>(.*?)</${BAR}DSML${BAR}invoke\\s*>",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
    private val PARAMETER =
        Regex(
            "<${BAR}DSML${BAR}parameter\\s+name=\"([^\"]*)\"((?:\\s+[A-Za-z_]+=\"[^\"]*\")*)\\s*>(.*?)</${BAR}DSML${BAR}parameter\\s*>",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
    private val STRING_ATTR = Regex("\\bstring\\s*=\\s*\"true\"")
    private val FUNCTION_CALLS_WRAPPER = Regex("</?${BAR}DSML${BAR}function_calls\\s*>")
    private val ANY_DSML_TAG = Regex("</?${BAR}DSML${BAR}[^>]*>")
    private val REASONING_BLOCK =
        Regex(
            "<(reasoning|think)\\b[^>]*>.*?</\\1\\s*>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
    private val REASONING_TAG = Regex("</?(reasoning|think)\\b[^>]*>", RegexOption.IGNORE_CASE)

    /** Turns complete DSML invoke blocks in [text] into calls and returns the text without them. */
    fun extract(text: String): Extracted {
        if (!text.contains("DSML")) return Extracted(emptyList(), text)
        val calls =
            INVOKE.findAll(text).mapNotNull { m ->
                val name = m.groupValues[1].trim()
                if (name.isBlank()) return@mapNotNull null
                Call(name = name, args = parameters(m.groupValues[2]))
            }.toList()
        if (calls.isEmpty()) return Extracted(emptyList(), text)
        val cleaned = FUNCTION_CALLS_WRAPPER.replace(INVOKE.replace(text, ""), "").trim()
        return Extracted(calls, cleaned)
    }

    /**
     * Removes `<reasoning>` / `<think>` blocks and any DSML markup from text that is about to be shown
     * or stored as a summary. Leftover opening or closing tags of those kinds are removed too.
     */
    fun stripMarkup(text: String): String {
        var out = REASONING_BLOCK.replace(text, "")
        out = INVOKE.replace(out, "")
        out = ANY_DSML_TAG.replace(out, "")
        out = REASONING_TAG.replace(out, "")
        return out
    }

    private fun parameters(body: String): JSONObject {
        val args = JSONObject()
        for (m in PARAMETER.findAll(body)) {
            val name = m.groupValues[1].trim()
            if (name.isBlank()) continue
            val isString = STRING_ATTR.containsMatchIn(m.groupValues[2])
            args.put(name, if (isString) m.groupValues[3] else typedValue(m.groupValues[3]))
        }
        return args
    }

    /** A non-string parameter is parsed as JSON. Anything that is not exactly one JSON value stays a string. */
    private fun typedValue(raw: String): Any {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return raw
        return runCatching {
            val tokener = JSONTokener(trimmed)
            val value = tokener.nextValue()
            if (tokener.nextClean() == 0.toChar()) value else raw
        }.getOrDefault(raw)
    }
}
