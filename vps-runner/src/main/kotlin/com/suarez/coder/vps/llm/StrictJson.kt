package com.suarez.coder.vps.llm

/**
 * Checks JSON as strictly as model servers do. `org.json` also reads single quotes, bare words and trailing commas, so a
 * text it can parse may still be refused.
 */
internal class StrictJson private constructor(
    private val text: String,
) {
    private var at = 0

    private fun skipSpace() {
        while (at < text.length && text[at] in " \t\r\n") at++
    }

    private fun take(c: Char): Boolean {
        skipSpace()
        if (text.getOrNull(at) != c) return false
        at++
        return true
    }

    private fun value(depth: Int): Boolean {
        if (depth > MAX_DEPTH) return false
        skipSpace()
        return when (text.getOrNull(at)) {
            '{' -> items('}') { string() && take(':') && value(depth + 1) }
            '[' -> items(']') { value(depth + 1) }
            '"' -> string()
            else -> {
                val literal = LITERAL.matchAt(text, at) ?: return false
                at += literal.value.length
                true
            }
        }
    }

    /** Reads from an opening bracket to [end]. */
    private fun items(
        end: Char,
        item: () -> Boolean,
    ): Boolean {
        at++
        if (take(end)) return true
        while (true) {
            if (!item()) return false
            if (!take(',')) return take(end)
        }
    }

    private fun string(): Boolean {
        if (!take('"')) return false
        while (at < text.length) {
            val c = text[at++]
            when {
                c == '"' -> return true
                c < ' ' -> return false
                c == '\\' -> {
                    val escaped = ESCAPED.matchAt(text, at) ?: return false
                    at += escaped.value.length
                }
            }
        }
        return false
    }

    companion object {
        private const val MAX_DEPTH = 100
        private val LITERAL = Regex("""true|false|null|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")
        private val ESCAPED = Regex("""["\\/bfnrt]|u[0-9a-fA-F]{4}""")

        /** True when [text] is one JSON object with nothing but space around it. */
        fun isObject(text: String): Boolean =
            with(StrictJson(text)) {
                skipSpace()
                text.getOrNull(at) == '{' && value(0) && run {
                    skipSpace()
                    at == text.length
                }
            }
    }
}
