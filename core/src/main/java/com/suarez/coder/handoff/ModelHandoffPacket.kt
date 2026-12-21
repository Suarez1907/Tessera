package com.suarez.coder.handoff

/** A file the sender changed, with a single-line summary of what changed. */
data class TouchedFile(val path: String, val summary: String)

/** A still-open failure, quoted verbatim (`exactLine`) from its [source] (gradle, ci, critic, watchdog...). */
data class OpenFailure(val source: String, val exactLine: String)

/**
 * Structured cross-model handoff packet.
 *
 * Exactly six fields, always serialized in this fixed order by [toJson]:
 * `goal`, `lockedConstraints`, `touchedFiles`, `verifiedFacts`, `openFailures`, `nextAction`.
 *
 * Output is canonical and deterministic: compact JSON, LF only, no timestamps or random ids,
 * touched files sorted by path with single-line summaries, secrets masked by [HandoffRedactor]
 * and the whole packet capped at [MAX_CHARS] by [HandoffBudget].
 */
data class ModelHandoffPacket(
    val goal: String,
    val lockedConstraints: List<String> = emptyList(),
    val touchedFiles: List<TouchedFile> = emptyList(),
    val verifiedFacts: List<String> = emptyList(),
    val openFailures: List<OpenFailure> = emptyList(),
    val nextAction: String = "",
) {

    /** Redacted, normalized, budget-capped canonical JSON. Safe to log or send to any model. */
    fun toJson(): String = safe().canonicalJson()

    /** Redacted, normalized, budget-capped human/model readable summary. */
    fun renderSummary(): String {
        val rendered = HandoffRenderer.render(safe())
        return with(HandoffBudget) { rendered.ellipsize(MAX_CHARS) }
    }

    /** Raw canonical serialization of this exact instance (no redaction, normalization or capping). */
    internal fun canonicalJson(): String = buildString {
        append('{')
        appendKey("goal"); appendJsonString(goal); append(',')
        appendKey("lockedConstraints"); appendStringArray(lockedConstraints); append(',')
        appendKey("touchedFiles")
        append('[')
        touchedFiles.forEachIndexed { i, f ->
            if (i > 0) append(',')
            append('{')
            appendKey("path"); appendJsonString(f.path); append(',')
            appendKey("summary"); appendJsonString(f.summary)
            append('}')
        }
        append(']').append(',')
        appendKey("verifiedFacts"); appendStringArray(verifiedFacts); append(',')
        appendKey("openFailures")
        append('[')
        openFailures.forEachIndexed { i, f ->
            if (i > 0) append(',')
            append('{')
            appendKey("source"); appendJsonString(f.source); append(',')
            appendKey("exactLine"); appendJsonString(f.exactLine)
            append('}')
        }
        append(']').append(',')
        appendKey("nextAction"); appendJsonString(nextAction)
        append('}')
    }

    private fun safe(): ModelHandoffPacket = HandoffBudget.fit(normalize(redactAll(this, emptyList())))

    companion object {
        const val MAX_CHARS: Int = HandoffBudget.MAX_CHARS

        fun create(
            goal: String,
            lockedConstraints: List<String> = emptyList(),
            touchedFiles: List<TouchedFile> = emptyList(),
            verifiedFacts: List<String> = emptyList(),
            openFailures: List<OpenFailure> = emptyList(),
            nextAction: String = "",
            sensitiveValues: Collection<String> = emptyList(),
        ): ModelHandoffPacket {
            val raw = ModelHandoffPacket(goal, lockedConstraints, touchedFiles, verifiedFacts, openFailures, nextAction)
            // Redact BEFORE budgeting: truncation could otherwise split a secret past its pattern.
            return HandoffBudget.fit(normalize(redactAll(raw, sensitiveValues)))
        }

        fun fromJson(json: String): ModelHandoffPacket {
            val root = HandoffJson.parse(json) as? Map<*, *>
                ?: throw IllegalArgumentException("Handoff packet JSON must be an object")
            fun str(key: String): String = when (val v = root[key]) {
                null -> ""
                is String -> v
                else -> throw IllegalArgumentException("'$key' must be a string")
            }
            fun list(key: String): List<*> = when (val v = root[key]) {
                null -> emptyList<Any?>()
                is List<*> -> v
                else -> throw IllegalArgumentException("'$key' must be an array")
            }
            fun obj(item: Any?, key: String): Map<*, *> =
                item as? Map<*, *> ?: throw IllegalArgumentException("'$key' items must be objects")
            fun field(m: Map<*, *>, k: String): String = (m[k] as? String).orEmpty()
            return ModelHandoffPacket(
                goal = str("goal"),
                lockedConstraints = list("lockedConstraints").map { it as? String ?: it.toString() },
                touchedFiles = list("touchedFiles").map { obj(it, "touchedFiles").let { m -> TouchedFile(field(m, "path"), field(m, "summary")) } },
                verifiedFacts = list("verifiedFacts").map { it as? String ?: it.toString() },
                openFailures = list("openFailures").map { obj(it, "openFailures").let { m -> OpenFailure(field(m, "source"), field(m, "exactLine")) } },
                nextAction = str("nextAction"),
            )
        }

        internal fun redactAll(p: ModelHandoffPacket, sensitive: Collection<String>): ModelHandoffPacket {
            fun r(s: String) = HandoffRedactor.redact(s, sensitive)
            return ModelHandoffPacket(
                goal = r(p.goal),
                lockedConstraints = p.lockedConstraints.map(::r),
                touchedFiles = p.touchedFiles.map { TouchedFile(r(it.path), r(it.summary)) },
                verifiedFacts = p.verifiedFacts.map(::r),
                openFailures = p.openFailures.map { OpenFailure(r(it.source), r(it.exactLine)) },
                nextAction = r(p.nextAction),
            )
        }

        /**
         * Canonical form: CRLF/CR → LF, blank entries dropped, duplicates removed (first wins),
         * touched-file paths normalized and sorted, summaries/sources collapsed to a single line.
         */
        internal fun normalize(p: ModelHandoffPacket): ModelHandoffPacket = ModelHandoffPacket(
            goal = lf(p.goal).trim(),
            lockedConstraints = p.lockedConstraints.map { lf(it).trim() }.filter { it.isNotEmpty() }.distinct(),
            touchedFiles = p.touchedFiles
                .map { TouchedFile(normalizePath(it.path), singleLine(it.summary)) }
                .filter { it.path.isNotEmpty() }
                .sortedWith(compareBy<TouchedFile> { it.path }.thenBy { it.summary })
                .distinctBy { it.path },
            verifiedFacts = p.verifiedFacts.map { lf(it).trim() }.filter { it.isNotEmpty() }.distinct(),
            openFailures = p.openFailures
                .map { OpenFailure(singleLine(it.source), lf(it.exactLine).trimEnd()) }
                .filter { it.exactLine.isNotBlank() }
                .distinct(),
            nextAction = lf(p.nextAction).trim(),
        )

        private fun lf(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n')

        internal fun singleLine(s: String): String =
            s.replace(Regex("""\s*[\r\n]+\s*"""), " ").trim()

        private fun normalizePath(path: String): String {
            var p = singleLine(path).replace('\\', '/')
            while (p.startsWith("./")) p = p.substring(2)
            return p
        }

        private fun StringBuilder.appendKey(key: String) {
            appendJsonString(key); append(':')
        }

        private fun StringBuilder.appendStringArray(items: List<String>) {
            append('[')
            items.forEachIndexed { i, s ->
                if (i > 0) append(',')
                appendJsonString(s)
            }
            append(']')
        }

        internal fun StringBuilder.appendJsonString(s: String) {
            append('"')
            for (c in s) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    else -> if (c < ' ' || c == '\u007F' || c == '\u2028' || c == '\u2029') {
                        append("\\u").append(String.format("%04x", c.code))
                    } else {
                        append(c)
                    }
                }
            }
            append('"')
        }
    }
}

/** Minimal strict JSON reader (objects, arrays, strings, numbers, booleans, null) — no external deps. */
internal object HandoffJson {
    fun parse(text: String): Any? {
        val r = Reader(text)
        r.ws()
        val v = r.value()
        r.ws()
        if (r.i != text.length) r.fail("trailing data")
        return v
    }

    private class Reader(val s: String) {
        var i = 0
        fun fail(msg: String): Nothing = throw IllegalArgumentException("Invalid handoff JSON at $i: $msg")
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun value(): Any? {
            if (i >= s.length) fail("unexpected end")
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }
        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail("bad literal")
            i += word.length
            return v
        }
        fun num(): Any {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            if (start == i) fail("unexpected char '${s[i]}'")
            return s.substring(start, i).toDoubleOrNull() ?: fail("bad number")
        }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("expected key")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') fail("expected ':'")
                i++; ws()
                m[k] = value(); ws()
                if (i >= s.length) fail("unterminated object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> fail("expected ',' or '}'")
                }
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++; ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws(); l += value(); ws()
                if (i >= s.length) fail("unterminated array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> fail("expected ',' or ']'")
                }
            }
        }
        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("bad unicode escape")
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("bad unicode escape"))
                                i += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}
