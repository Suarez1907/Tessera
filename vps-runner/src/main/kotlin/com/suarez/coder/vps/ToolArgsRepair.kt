package com.suarez.coder.vps

import org.json.JSONObject

/**
 * P21a: repairs malformed JSON tool-call arguments emitted by small/cheap models.
 *
 * Handled: markdown code fences, trailing commas, raw control characters (newlines) inside strings,
 * and unambiguous single-quoted keys/values.
 *
 * Not repaired: a string or block cut off by truncation (open string, unclosed `{`/`[`). Closing them silently
 * wrote half-finished code to disk, so those calls return [Result.Unrepairable] with [SPLIT_HINT].
 *
 * Behind `TESSERA_TOOL_ARGS_REPAIR=on` (default OFF). With the flag off, [parseArguments] is
 * byte-for-byte the legacy behavior. Any unexpected exception falls back to the legacy behavior.
 */
object ToolArgsRepair {
    const val ENV_FLAG = "TESSERA_TOOL_ARGS_REPAIR"

    /** Reserved key placed in the args of a call whose arguments could not be repaired. */
    const val UNREPAIRABLE_KEY = "__tessera_unrepairable_args"

    sealed interface Result {
        /** [repaired] is false when the input already parsed as-is. */
        data class Repaired(
            val args: JSONObject,
            val repaired: Boolean,
        ) : Result

        data class Unrepairable(
            val errorHint: String,
        ) : Result
    }

    fun isEnabled(envProvider: (String) -> String? = System::getenv): Boolean =
        runCatching { envProvider(ENV_FLAG)?.trim()?.equals("on", ignoreCase = true) == true }.getOrDefault(false)

    /** Hint stored by [parseArguments] for an unrepairable call, or null for ordinary args. */
    fun unrepairableHint(args: JSONObject): String? =
        if (args.has(UNREPAIRABLE_KEY)) args.optString(UNREPAIRABLE_KEY).ifBlank { DEFAULT_HINT } else null

    /**
     * Parses the `arguments` string of a tool call.
     * Flag off or any exception in the repair path: legacy behavior (invalid JSON becomes `{}`).
     */
    fun parseArguments(
        raw: String,
        envProvider: (String) -> String? = System::getenv,
        repairer: (String) -> Result = ::repair,
    ): JSONObject {
        if (!isEnabled(envProvider)) return legacyParse(raw)
        return try {
            when (val r = repairer(raw)) {
                is Result.Repaired -> r.args
                is Result.Unrepairable -> JSONObject().put(UNREPAIRABLE_KEY, r.errorHint)
            }
        } catch (_: Throwable) {
            legacyParse(raw)
        }
    }

    /** Original behavior: blank or unparseable arguments silently become `{}`. */
    internal fun legacyParse(raw: String): JSONObject =
        runCatching {
            val t = raw.trim()
            if (t.isBlank()) JSONObject() else JSONObject(t)
        }.getOrDefault(JSONObject())

    fun repair(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.Repaired(JSONObject(), repaired = false)
        runCatching { JSONObject(trimmed) }.getOrNull()?.let { return Result.Repaired(it, repaired = false) }

        val body = stripFences(trimmed)
        val normalized =
            try {
                normalize(body) ?: return Result.Unrepairable(DEFAULT_HINT)
            } catch (_: TruncatedArgsException) {
                return Result.Unrepairable(SPLIT_HINT)
            }
        val obj =
            runCatching { JSONObject(normalized) }.getOrNull()
                ?: return Result.Unrepairable(DEFAULT_HINT)
        return Result.Repaired(obj, repaired = true)
    }

    private const val DEFAULT_HINT =
        "Tool arguments were not valid JSON and the tool was NOT run. " +
            "Resend the call with a single strict JSON object (double-quoted keys, \\n-escaped newlines, no code fences)."

    /** Shown when the arguments end inside an open string or block: the output was cut off, not mis-quoted. */
    internal const val SPLIT_HINT =
        "Tool arguments were cut off mid-string or mid-block, so the tool was NOT run. " +
            "Split the change into smaller patch_file calls, each with a short, complete old_text/new_text pair, " +
            "and do not resend one large content value."

    private class TruncatedArgsException : RuntimeException(null, null, false, false)

    private fun stripFences(s: String): String {
        val open = s.indexOf("```")
        if (open < 0) return s
        var start = s.indexOf('\n', open)
        start = if (start < 0) open + 3 else start + 1
        val close = s.indexOf("```", start)
        return (if (close < 0) s.substring(start) else s.substring(start, close)).trim()
    }

    /** Single pass rewrite into strict JSON. Returns null when the structure is irreparable. */
    private fun normalize(s: String): String? {
        val out = StringBuilder(s.length + 8)
        val stack = ArrayDeque<Char>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' || c == '\'' -> {
                    i = readString(s, i, out)
                    continue
                }

                c == '{' -> {
                    stack.addLast('}')
                    out.append(c)
                }

                c == '[' -> {
                    stack.addLast(']')
                    out.append(c)
                }

                c == '}' || c == ']' -> {
                    if (stack.isEmpty() || stack.last() != c) return null
                    stack.removeLast()
                    dropTrailingComma(out)
                    out.append(c)
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        if (stack.isNotEmpty()) throw TruncatedArgsException()
        dropTrailingComma(out)
        return out.toString()
    }

    private fun dropTrailingComma(out: StringBuilder) {
        var j = out.length - 1
        while (j >= 0 && out[j].isWhitespace()) j--
        if (j >= 0 && out[j] == ',') out.deleteCharAt(j)
    }

    /** Copies one string literal starting at [start] as a strict double-quoted string; returns the next index. */
    private fun readString(
        s: String,
        start: Int,
        out: StringBuilder,
    ): Int {
        val quote = s[start]
        out.append('"')
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val n = s[i + 1]
                    if (n == '\'') out.append('\'') else out.append(c).append(n)
                    i += 2
                    continue
                }

                c == quote && (quote == '"' || closesSingleQuoted(s, i)) -> {
                    out.append('"')
                    return i + 1
                }

                c == '"' -> out.append("\\\"")

                c == '\n' -> out.append("\\n")

                c == '\r' -> out.append("\\r")

                c == '\t' -> out.append("\\t")

                c.code < 0x20 -> out.append(String.format("\\u%04x", c.code))

                else -> out.append(c)
            }
            i++
        }
        throw TruncatedArgsException()
    }

    /** A `'` ends a single-quoted string only when followed by a JSON delimiter or end of input. */
    private fun closesSingleQuoted(
        s: String,
        idx: Int,
    ): Boolean {
        var j = idx + 1
        while (j < s.length && s[j].isWhitespace()) j++
        return j >= s.length || s[j] == ',' || s[j] == ':' || s[j] == '}' || s[j] == ']'
    }
}
