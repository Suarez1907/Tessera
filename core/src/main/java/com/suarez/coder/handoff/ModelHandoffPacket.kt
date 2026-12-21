package com.suarez.coder.handoff

import org.json.JSONArray
import org.json.JSONObject

/** Bir dosyaya dokunulduğunu ve ne yapıldığını tek satırda anlatan kayıt. */
data class TouchedFile(val path: String, val summary: String)

/** Açık (çözülmemiş) bir hatanın kaynağı ve hatanın birebir satırı. */
data class OpenFailure(val source: String, val exactLine: String)

/**
 * Modeller arası yapılandırılmış devir paketi.
 *
 * Kanonik JSON tam olarak altı alan içerir ve alan sırası sabittir:
 * goal, lockedConstraints, touchedFiles, verifiedFacts, openFailures, nextAction.
 * Zaman damgası veya rastgele kimlik yoktur; aynı girdi bayt-bayt aynı JSON'u üretir.
 * [toJson] ve [renderSummary] her zaman redaksiyon + [MAX_CHARS] sınırını savunmacı olarak uygular.
 */
data class ModelHandoffPacket(
    val goal: String,
    val lockedConstraints: List<String> = emptyList(),
    val touchedFiles: List<TouchedFile> = emptyList(),
    val verifiedFacts: List<String> = emptyList(),
    val openFailures: List<OpenFailure> = emptyList(),
    val nextAction: String = "",
) {
    /** Redakte edilmiş, normalize edilmiş ve bütçeye sığdırılmış kanonik JSON. */
    fun toJson(): String = safe().canonicalJson()

    /** İnsan/model okunur özet; redakte edilmiş ve [MAX_CHARS] ile sınırlı. */
    fun renderSummary(): String = HandoffRenderer.render(safe(), MAX_CHARS)

    /** Bu paketin olduğu gibi (redaksiyon/bütçe uygulanmadan) normalize kanonik JSON'u. */
    internal fun canonicalJson(): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"goal\":"); HandoffJson.appendString(sb, goal)
        sb.append(",\"lockedConstraints\":"); HandoffJson.appendStringArray(sb, lockedConstraints)
        sb.append(",\"touchedFiles\":[")
        normalizedTouchedFiles(touchedFiles).forEachIndexed { i, f ->
            if (i > 0) sb.append(',')
            HandoffJson.appendTouchedFile(sb, f)
        }
        sb.append(']')
        sb.append(",\"verifiedFacts\":"); HandoffJson.appendStringArray(sb, verifiedFacts)
        sb.append(",\"openFailures\":[")
        openFailures.forEachIndexed { i, f ->
            if (i > 0) sb.append(',')
            HandoffJson.appendOpenFailure(sb, f)
        }
        sb.append(']')
        sb.append(",\"nextAction\":"); HandoffJson.appendString(sb, nextAction)
        sb.append('}')
        return sb.toString()
    }

    /** Normalize + redakte + bütçe. Zaten güvenli bir pakette idempotenttir. */
    private fun safe(): ModelHandoffPacket = HandoffBudget.fit(redactedWith(emptyList()).normalized(), MAX_CHARS)

    internal fun normalized(): ModelHandoffPacket {
        val nf = normalizedTouchedFiles(touchedFiles)
        return if (nf == touchedFiles) this else copy(touchedFiles = nf)
    }

    internal fun redactedWith(sensitiveValues: Collection<String>): ModelHandoffPacket {
        fun r(s: String) = HandoffRedactor.redact(s, sensitiveValues)
        return ModelHandoffPacket(
            goal = r(goal),
            lockedConstraints = lockedConstraints.map(::r),
            touchedFiles = touchedFiles.map { TouchedFile(r(it.path), r(it.summary)) },
            verifiedFacts = verifiedFacts.map(::r),
            openFailures = openFailures.map { OpenFailure(r(it.source), r(it.exactLine)) },
            nextAction = r(nextAction),
        )
    }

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
            return HandoffBudget.fit(raw.redactedWith(sensitiveValues).normalized(), MAX_CHARS)
        }

        fun fromJson(json: String): ModelHandoffPacket {
            val obj = JSONObject(json)
            fun strings(key: String): List<String> {
                val arr = obj.optJSONArray(key) ?: JSONArray()
                return (0 until arr.length()).map { arr.optString(it, "") }
            }
            val touchedArr = obj.optJSONArray("touchedFiles") ?: JSONArray()
            val touched = (0 until touchedArr.length()).mapNotNull { i ->
                touchedArr.optJSONObject(i)?.let { TouchedFile(it.optString("path", ""), it.optString("summary", "")) }
            }
            val failArr = obj.optJSONArray("openFailures") ?: JSONArray()
            val failures = (0 until failArr.length()).mapNotNull { i ->
                failArr.optJSONObject(i)?.let { OpenFailure(it.optString("source", ""), it.optString("exactLine", "")) }
            }
            return ModelHandoffPacket(
                goal = obj.optString("goal", ""),
                lockedConstraints = strings("lockedConstraints"),
                touchedFiles = touched,
                verifiedFacts = strings("verifiedFacts"),
                openFailures = failures,
                nextAction = obj.optString("nextAction", ""),
            )
        }

        /** Yola göre sıralı (kararlı), özetleri tek satıra indirilmiş dosya listesi. */
        internal fun normalizedTouchedFiles(files: List<TouchedFile>): List<TouchedFile> =
            files.map { TouchedFile(it.path.trim(), singleLine(it.summary)) }
                .sortedWith(compareBy<TouchedFile> { it.path }.thenBy { it.summary })

        internal fun singleLine(s: String): String = s.replace(WHITESPACE_RUN, " ").trim()

        private val WHITESPACE_RUN = Regex("\\s+")
    }
}

/** Deterministik, kompakt JSON yazıcısı (org.json'un anahtar sırası garantisine güvenilmez). */
internal object HandoffJson {
    fun appendString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> if (c < ' ' || c == '\u007F') {
                    sb.append("\\u").append(String.format("%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    fun appendStringArray(sb: StringBuilder, items: List<String>) {
        sb.append('[')
        items.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            appendString(sb, s)
        }
        sb.append(']')
    }

    fun appendTouchedFile(sb: StringBuilder, f: TouchedFile) {
        sb.append("{\"path\":"); appendString(sb, f.path)
        sb.append(",\"summary\":"); appendString(sb, f.summary)
        sb.append('}')
    }

    fun appendOpenFailure(sb: StringBuilder, f: OpenFailure) {
        sb.append("{\"source\":"); appendString(sb, f.source)
        sb.append(",\"exactLine\":"); appendString(sb, f.exactLine)
        sb.append('}')
    }

    fun stringLen(s: String): Int = StringBuilder().also { appendString(it, s) }.length
    fun touchedLen(f: TouchedFile): Int = StringBuilder().also { appendTouchedFile(it, f) }.length
    fun failureLen(f: OpenFailure): Int = StringBuilder().also { appendOpenFailure(it, f) }.length
}
