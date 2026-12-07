package com.suarez.coder.prompt

import org.json.JSONArray
import org.json.JSONObject

/**
 * Bir işin (job) **değişmez öneki** (Immutable Prefix): iş başında BİR KEZ dondurulur ve işin tüm
 * turlarında bayt bazında aynı kalır. KV-cache isabet oranını yükseltmek için önek içinde zaman
 * damgası, tur sayacı, sırasız map/set veya kayan tool tanımı bulunmaz.
 *
 * Bileşenler sabit sırada birleşir:
 *  1. ada göre alfabetik sıralanmış + kanonik alan sıralı tool şemaları ([toolsJson]),
 *  2. sabit sistem metni (`STATIC_PREFIX` + protokol + dondurulmuş toolkit/NPU blokları) ([systemText]).
 *
 * [sha256] önek parmak izidir; tur bazlı değişmezlik denetiminde ve telemetride kullanılır.
 */
data class ImmutablePrefix(
    val systemText: String,
    val toolsJson: String,
    val sha256: String,
) {
    companion object {
        /**
         * [systemText] çağıran tarafından (ör. `composeWorkerSystemContent`) zaten deterministik
         * kurulmuş olmalıdır; bu metot tool şemalarını ada göre sıralar, kanonikleştirir ve önek
         * parmak izini hesaplar. Önek metni burada YENİDEN üretilmez (bayt düzeni korunur).
         */
        fun of(
            systemText: String,
            tools: JSONArray,
        ): ImmutablePrefix {
            val schemas = (0 until tools.length()).mapNotNull { tools.optJSONObject(it) }
            return of(systemText, schemas)
        }

        fun of(
            systemText: String,
            tools: List<JSONObject>,
        ): ImmutablePrefix {
            val toolsJson = CanonicalJson.writeSortedToolSchemas(tools)
            val sha = CanonicalJson.sha256Hex(systemText + "\u0000" + toolsJson)
            return ImmutablePrefix(systemText, toolsJson, sha)
        }
    }
}
