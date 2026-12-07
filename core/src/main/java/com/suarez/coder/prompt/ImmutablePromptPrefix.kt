package com.suarez.coder.prompt

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * KV-cache dostu iki katmanlı prompt düzeninin **Değişmez Önek (Immutable Prefix)** katmanı.
 *
 * İş/oturum başında BİR KEZ kurulup dondurulur ve işin tüm turlarında bayt-bayt özdeş kalır:
 *  - kanonik sıralı tool şemaları (ada göre alfabetik; property/`required` anahtarları sıralı),
 *  - sabit `STATIC_PREFIX`,
 *  - sıralı `INSTALLED_TOOLKIT_SUMMARY`,
 *  - sıralı/tekilleştirilmiş `npuSemanticHints` anlık görüntüsü.
 *
 * Tur numarası, canlı hata, dinamik sayaç veya zaman damgası bu katmana ASLA girmez; bunlar
 * [PromptTailAppender] ile yalnızca mesaj listesinin sonuna eklenir. İş ortasında toolkit veya
 * ipuçları değişse bile bu önek dondurulmuş kalır; drift ancak dinamik kuyruğa not düşülür.
 *
 * Yalnızca [prefixSha256] loglanır; önek içeriği/token'ları loglanmaz.
 */
class ImmutablePromptPrefix private constructor(
    /** `STATIC_PREFIX` + (gerekirse) sıralı toolkit özeti; iş boyunca dondurulmuş statik önek. */
    val staticPrefix: String,
    /** İş başında bir kez alınan sıralı `INSTALLED_TOOLKIT_SUMMARY` (boş olabilir). */
    val toolkitSummary: String,
    /** İş başında bir kez yakalanan sıralı NPU ipucu bloğu (boş olabilir). */
    val npuHintsBlock: String,
    /** Ada göre sıralı, anahtarları kanonik sıralı tool şemaları (dondurulmuş). */
    val toolSchemas: JSONArray,
    /** Değişmez önek bileşenlerinin SHA-256 parmak izi. */
    val prefixSha256: String,
) {
    companion object {
        /**
         * İş başında bir kez çağrılır. Girdiler dondurulur; aynı girdiler her zaman aynı bayt
         * içeriğini ve aynı [prefixSha256] değerini üretir (saf/deterministik kurucu).
         */
        fun capture(
            staticPrefix: String,
            toolkitSummary: String,
            npuHintsBlock: String,
            toolSchemas: JSONArray,
        ): ImmutablePromptPrefix {
            val frozenTools = sortedToolSchemas(toolSchemas)
            val frozenStatic = if (staticPrefix.contains("INSTALLED_TOOLKIT_SUMMARY") || toolkitSummary.isBlank()) {
                staticPrefix
            } else {
                staticPrefix + toolkitSummary.trimEnd() + "\n"
            }
            val fingerprint = buildString {
                append(frozenStatic)
                append('\n')
                append(npuHintsBlock.trimEnd())
                append('\n')
                append(frozenTools.toString())
            }
            return ImmutablePromptPrefix(
                staticPrefix = frozenStatic,
                toolkitSummary = toolkitSummary,
                npuHintsBlock = npuHintsBlock,
                toolSchemas = frozenTools,
                prefixSha256 = sha256Hex(fingerprint),
            )
        }

        /**
         * Tool şemalarını ada göre alfabetik sıralar ve her şemanın anahtarlarını kanonik sıraya
         * sokar. Böylece tool listesi (önek'in parçası) tur ortasında sıra değiştirmez.
         */
        fun sortedToolSchemas(tools: JSONArray): JSONArray {
            val named = ArrayList<Pair<String, JSONObject>>(tools.length())
            for (i in 0 until tools.length()) {
                val def = tools.optJSONObject(i) ?: continue
                val name = def.optJSONObject("function")?.optString("name").orEmpty()
                named += name to canonicalize(def)
            }
            named.sortWith(compareBy({ it.first }, { it.second.toString() }))
            val out = JSONArray()
            named.forEach { out.put(it.second) }
            return out
        }

        /**
         * JSONObject anahtarlarını özyinelemeli alfabetik sıralar; `required` dizilerini de
         * alfabetik sıralar. Diğer dizilerde (ör. `enum`, tool listesi) sıra korunur.
         */
        fun canonicalize(obj: JSONObject): JSONObject {
            val out = JSONObject()
            for (key in obj.keys().asSequence().sorted()) {
                out.put(key, canonicalValue(key, obj.opt(key)))
            }
            return out
        }

        private fun canonicalValue(key: String, value: Any?): Any? = when (value) {
            is JSONObject -> canonicalize(value)
            is JSONArray -> {
                if (key == "required") {
                    val items = (0 until value.length()).mapNotNull { value.opt(it) }
                    JSONArray().apply { items.sortedBy { it.toString() }.forEach { put(it) } }
                } else {
                    val out = JSONArray()
                    for (i in 0 until value.length()) out.put(canonicalValue("", value.opt(i)))
                    out
                }
            }
            else -> value ?: JSONObject.NULL
        }

        /** Bayt dizisini küçük harfli hex'e çevirir (Locale.ROOT, deterministik). */
        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { byte -> String.format(Locale.ROOT, "%02x", byte.toInt() and 0xFF) }
        }
    }
}
