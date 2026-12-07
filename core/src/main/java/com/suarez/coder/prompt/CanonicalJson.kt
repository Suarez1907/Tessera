package com.suarez.coder.prompt

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Kanonik (bayt-kararlı) JSON serileştirme: nesne anahtarları özyinelemeli olarak alfabetik sıralanır,
 * diziler giriş sırasını korur. `org.json.JSONObject` bir `HashMap` kullandığından `toString()` anahtar
 * sırası JVM/anahtar kümesine bağlıdır; KV-cache öneki için bu sırayı sabitlemek gerekir.
 *
 * Bu yardımcı, tool şemaları ve önek bileşenleri için deterministik bir tel üretir; aynı içerik her
 * çağrıda, her turda ve her JVM'de bayt bazında aynı çıktıyı verir.
 */
object CanonicalJson {
    /** [value] (JSONObject/JSONArray/String/Number/Boolean/null) kanonik JSON metnine çevrilir. */
    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(value, sb)
        return sb.toString()
    }

    /** Bir tool şeması listesini ada göre sıralayıp kanonik JSONArray metni üretir. */
    fun writeSortedToolSchemas(schemas: List<JSONObject>): String {
        val sorted = schemas.sortedBy { it.optJSONObject("function")?.optString("name").orEmpty() }
        return write(JSONArray(sorted))
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun writeValue(
        value: Any?,
        sb: StringBuilder,
    ) {
        when (value) {
            null, JSONObject.NULL -> {
                sb.append("null")
            }

            is JSONObject -> {
                sb.append('{')
                val keys =
                    value
                        .keys()
                        .asSequence()
                        .sorted()
                        .toList()
                keys.forEachIndexed { index, key ->
                    if (index > 0) sb.append(',')
                    writeString(key, sb)
                    sb.append(':')
                    writeValue(value.opt(key), sb)
                }
                sb.append('}')
            }

            is JSONArray -> {
                sb.append('[')
                for (i in 0 until value.length()) {
                    if (i > 0) sb.append(',')
                    writeValue(value.opt(i), sb)
                }
                sb.append(']')
            }

            is String -> {
                writeString(value, sb)
            }

            is Boolean -> {
                sb.append(if (value) "true" else "false")
            }

            is Number -> {
                sb.append(JSONObject.numberToString(value))
            }

            else -> {
                writeString(value.toString(), sb)
            }
        }
    }

    private fun writeString(
        text: String,
        sb: StringBuilder,
    ) {
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> {
                    sb.append("\\\"")
                }

                '\\' -> {
                    sb.append("\\\\")
                }

                '\n' -> {
                    sb.append("\\n")
                }

                '\r' -> {
                    sb.append("\\r")
                }

                '\t' -> {
                    sb.append("\\t")
                }

                '\b' -> {
                    sb.append("\\b")
                }

                '\u000C' -> {
                    sb.append("\\f")
                }

                else -> {
                    if (ch < ' ') {
                        sb.append("\\u").append("%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
