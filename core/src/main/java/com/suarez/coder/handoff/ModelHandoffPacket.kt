package com.suarez.coder.handoff

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Dokunulan dosya: yol + tek satırlık değişiklik özeti. */
data class TouchedFile(
    val path: String,
    val summary: String,
)

/** Açık başarısızlık: kaynak + birebir başarısız test/hata satırı. */
data class OpenFailure(
    val source: String,
    val exactLine: String,
)

/**
 * Planner → Worker → Architect (FailureChord) → Adversarial Critic geçişlerinde taşınan
 * kompakt, deterministik devir paketi. Altı alan, sabit sıra:
 * [goal], [lockedConstraints], [touchedFiles], [verifiedFacts], [openFailures], [nextAction].
 *
 * Sözleşme:
 *  - Kanonik JSON ([toJson]) sabit alan sırası, LF/UTF-8, zaman damgası/rastgele id yok.
 *    Aynı girdi → bayt bayt aynı JSON. touchedFiles path'e göre sıralı.
 *  - Sır maskeleme ([HandoffRedactor]) bütçe ölçümünden ve loglamadan ÖNCE uygulanır.
 *  - Kanonik JSON kesin olarak [MAX_CHARS] (6.000) karakterle sınırlıdır ([HandoffBudget]).
 *  - [renderSummary] aynı bütçe içinde insan/model okunur özet üretir.
 *
 * [create] güvenli giriş noktasıdır: maskele → normalize et → bütçele.
 * Doğrudan kurulan ham paketler de [toJson]/[renderSummary] içinde savunmacı olarak
 * maskelenir ve bütçelenir.
 */
data class ModelHandoffPacket(
    val goal: String,
    val lockedConstraints: List<String> = emptyList(),
    val touchedFiles: List<TouchedFile> = emptyList(),
    val verifiedFacts: List<String> = emptyList(),
    val openFailures: List<OpenFailure> = emptyList(),
    val nextAction: String = "",
) {
    /** Kanonik JSON: sabit alan sırası, kaçışlı string, deterministik. Sır maskeli ve ≤ [MAX_CHARS]. */
    fun toJson(): String = HandoffBudget.fit(sanitized()).canonicalJson()

    /** İnsan/model okunur özet; aynı bütçe içinde, sır maskeli. */
    fun renderSummary(): String = HandoffRenderer.render(this)

    /**
     * Tüm alanları maskeler (birebir [sensitiveValues] + kalıplar) ve normalize eder
     * (tek satır, trim, tekilleştir, touchedFiles path sıralı). Bütçeleme YAPMAZ.
     */
    fun sanitized(sensitiveValues: Collection<String> = emptyList()): ModelHandoffPacket {
        fun r(s: String) = HandoffRedactor.redact(s, sensitiveValues)
        return ModelHandoffPacket(
            goal = r(goal),
            lockedConstraints = lockedConstraints.map(::r),
            touchedFiles = touchedFiles.map { TouchedFile(r(it.path), r(it.summary)) },
            verifiedFacts = verifiedFacts.map(::r),
            openFailures = openFailures.map { OpenFailure(r(it.source), r(it.exactLine)) },
            nextAction = r(nextAction),
        ).normalized()
    }

    /** Tek satır + trim + tekilleştirme + touchedFiles path sıralaması. */
    internal fun normalized(): ModelHandoffPacket =
        copy(
            goal = oneLine(goal),
            nextAction = oneLine(nextAction),
            lockedConstraints = lockedConstraints.map(::oneLine).filter { it.isNotBlank() }.distinct(),
            verifiedFacts = verifiedFacts.map(::oneLine).filter { it.isNotBlank() }.distinct(),
            touchedFiles =
                touchedFiles
                    .map { TouchedFile(oneLine(it.path), oneLine(it.summary)) }
                    .filter { it.path.isNotBlank() }
                    .distinctBy { it.path }
                    .sortedWith(compareBy({ it.path }, { it.summary })),
            openFailures =
                openFailures
                    .map { OpenFailure(oneLine(it.source), oneLine(it.exactLine)) }
                    .filter { it.exactLine.isNotBlank() }
                    .distinctBy { it.source to it.exactLine },
        )

    /**
     * Sabit alan sıralı kanonik JSON yazıcı. Çağıranın maskeleme + bütçelemeyi
     * önceden yaptığı varsayılır (bkz. [toJson]).
     */
    internal fun canonicalJson(): String =
        buildString {
            append('{')
            append("\"goal\":").append(jsonString(goal))
            append(",\"lockedConstraints\":").append(jsonStringArray(lockedConstraints))
            append(",\"touchedFiles\":[")
            touchedFiles.forEachIndexed { i, tf ->
                if (i > 0) append(',')
                append("{\"path\":").append(jsonString(tf.path))
                append(",\"summary\":").append(jsonString(tf.summary)).append('}')
            }
            append(']')
            append(",\"verifiedFacts\":").append(jsonStringArray(verifiedFacts))
            append(",\"openFailures\":[")
            openFailures.forEachIndexed { i, f ->
                if (i > 0) append(',')
                append("{\"source\":").append(jsonString(f.source))
                append(",\"exactLine\":").append(jsonString(f.exactLine)).append('}')
            }
            append(']')
            append(",\"nextAction\":").append(jsonString(nextAction))
            append('}')
        }

    companion object {
        const val MAX_CHARS = HandoffBudget.MAX_CHARS

        /**
         * Güvenli giriş noktası: maskele → normalize et → bütçele.
         * [sensitiveValues] birebir sır değerleri (binding API anahtarları, GitHub token'ı…).
         */
        fun create(
            goal: String,
            lockedConstraints: List<String> = emptyList(),
            touchedFiles: List<TouchedFile> = emptyList(),
            verifiedFacts: List<String> = emptyList(),
            openFailures: List<OpenFailure> = emptyList(),
            nextAction: String = "",
            sensitiveValues: Collection<String> = emptyList(),
        ): ModelHandoffPacket =
            HandoffBudget.fit(
                ModelHandoffPacket(goal, lockedConstraints, touchedFiles, verifiedFacts, openFailures, nextAction)
                    .sanitized(sensitiveValues),
            )

        /** Kanonik JSON'dan paketi geri kurar (saf ters işlem; maskeleme/bütçe [toJson]'de uygulanır). */
        fun fromJson(json: String): ModelHandoffPacket {
            val obj = JSONObject(json)

            fun strList(key: String): List<String> {
                val arr = obj.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val touched =
                buildList {
                    val arr = obj.optJSONArray("touchedFiles") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(TouchedFile(o.optString("path"), o.optString("summary")))
                    }
                }
            val failures =
                buildList {
                    val arr = obj.optJSONArray("openFailures") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(OpenFailure(o.optString("source"), o.optString("exactLine")))
                    }
                }
            return ModelHandoffPacket(
                goal = obj.optString("goal"),
                lockedConstraints = strList("lockedConstraints"),
                touchedFiles = touched,
                verifiedFacts = strList("verifiedFacts"),
                openFailures = failures,
                nextAction = obj.optString("nextAction"),
            )
        }

        private fun oneLine(s: String): String =
            s
                .replace("\r\n", " ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .trim()

        private fun jsonStringArray(items: List<String>): String =
            items.joinToString(prefix = "[", postfix = "]", separator = ",") { jsonString(it) }

        private fun jsonString(s: String): String {
            val sb = StringBuilder(s.length + 2)
            sb.append('"')
            for (ch in s) {
                when {
                    ch == '"' -> sb.append("\\\"")
                    ch == '\\' -> sb.append("\\\\")
                    ch == '\n' -> sb.append("\\n")
                    ch == '\r' -> sb.append("\\r")
                    ch == '\t' -> sb.append("\\t")
                    ch == '\b' -> sb.append("\\b")
                    ch == '\u000C' -> sb.append("\\f")
                    ch.code < 0x20 -> sb.append("\\u").append(String.format(Locale.ROOT, "%04x", ch.code))
                    else -> sb.append(ch)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
