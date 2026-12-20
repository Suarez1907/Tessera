package com.suarez.coder.report

/**
 * Teknik telemetri gürültüsünü (KV-cache yüzdeleri, prefix/snapshot SHA-256,
 * stickyRoute URL'leri, SSE olay satırları, ham JSON/adım dökümleri, iç araç
 * parametreleri) insan odaklı özetlerden temizler.
 *
 * Sır maskeleme ([maskSecrets]) ayrıca çalışır: "Detaylar" yükünde bile
 * Authorization/Bearer/ghp_/sk-/token= değerleri asla ham kalmaz.
 *
 * Saf Kotlin: Android bağımlılığı yok, IO yok.
 */
object TelemetryScrubber {
    const val MASK = "[redacted]"

    /** 64 hex SHA-256 (prefix/snapshot/commit digest). */
    private val SHA256_HEX = Regex("\\b[a-fA-F0-9]{64}\\b")

    /** KV-cache / prefix-hit / snapshot-cache oran ifadeleri (satır taraması). */
    private val KV_CACHE =
        Regex("(?i)(?<![\\p{L}\\p{N}])(kv[-_ ]?cache|kv\\s*%\\s*\\d+|prefix\\s+hit|cache\\s+hit|snapshot\\s+sha|önbellek\\s+isabet)(?![\\p{L}\\p{N}])")

    /** stickyRoute ve iç yönlendirme URL'leri. */
    private val STICKY_ROUTE = Regex("(?i)sticky[-_]?route")

    /** SSE olay akışı satırları (data:/event:/retry:/id:). */
    private val SSE_LINE = Regex("^\\s*(data|event|retry|id)\\s*:")

    /** Ham JSON döküm satırları. */
    private val JSON_LINE = Regex("^\\s*[{}\\[\\]]\\s*,?\\s*$|^\\s*\"[A-Za-z0-9_\\-.]+\"\\s*:")

    /** İç adım/araç dökümleri ("step 12:", "adım 3:", tool_call, function_call, arguments). */
    private val STEP_DUMP = Regex("(?i)^\\s*(step|adım|tool_call|function_call|arguments)\\b\\s*\\d*\\s*[:{]")

    /**
     * Segment içi gürültü: eşleşme noktasından segment sonuna kadar silinir
     * (gürültü pratikte daima insan metninin sonuna eklenir).
     */
    private val SEGMENT_NOISE =
        listOf(
            Regex("(?i)\\bkv[-_ ]?cache\\b.*"),
            Regex("(?i)\\bkv\\s*%\\s*\\d+.*"),
            Regex("(?i)\\bprefix\\s+hit\\b.*"),
            Regex("(?i)\\bcache\\s+hit\\b.*"),
            Regex("(?i)(?<![\\p{L}\\p{N}])önbellek\\s+isabet(?![\\p{L}\\p{N}]).*"),
            Regex("(?i)\\b(prefix|snapshot)\\s+sha(-?256)?\\b.*"),
            Regex("(?i)\\bsticky[-_]?route\\b.*"),
            // Tüm http(s) URL'leri (iç host/log/runner adresleri birincil özete sızmasın).
            Regex("(?i)https?://\\S+"),
            // İç araç parametreleri: key=value çiftleri.
            Regex("\\b[A-Za-z_][A-Za-z0-9_.]*=\\S+"),
            // Ham yüzde ifadeleri (%87, 87%).
            Regex("%\\s*\\d+(?:[.,]\\d+)?|\\d+(?:[.,]\\d+)?\\s*%"),
            SHA256_HEX,
        )

    private val SECRET_PATTERNS =
        listOf(
            Regex("(?i)\\b(authorization|bearer)\\b[\\s:=]*\\S+"),
            Regex("\\bghp_[A-Za-z0-9]{16,}\\b"),
            Regex("\\bgho_[A-Za-z0-9]{16,}\\b"),
            Regex("\\bgithub_pat_[A-Za-z0-9_]{16,}\\b"),
            Regex("\\bsk-[A-Za-z0-9\\-_]{12,}\\b"),
            Regex("(?i)\\b(token|api[_-]?key|secret|password)\\b\\s*[=:]\\s*\\S+"),
        )

    /** Tek satır telemetri gürültüsü mü? (birincil yüzeyden atılır) */
    fun isTelemetryLine(line: String): Boolean =
        SSE_LINE.containsMatchIn(line) ||
            JSON_LINE.containsMatchIn(line) ||
            STEP_DUMP.containsMatchIn(line) ||
            KV_CACHE.containsMatchIn(line) ||
            STICKY_ROUTE.containsMatchIn(line) ||
            SHA256_HEX.containsMatchIn(line) ||
            line.contains('{') ||
            line.contains('}')

    /**
     * Telemetriyi birincil özet yüzeyinden temizler: SSE/JSON/adım satırları düşer,
     * KV-cache/SHA-256/stickyRoute ifadeleri satır içinden silinir; insan cümlesi korunur.
     */
    fun scrub(text: String): String =
        text
            .lineSequence()
            .filterNot { isHardNoiseLine(it) }
            .map { cleanLine(it) }
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .trim()

    /** Sırları maskeler; "Detaylar" yükünde bile ham sır kalmaz. */
    fun maskSecrets(text: String): String {
        var out = text
        SECRET_PATTERNS.forEach { p -> out = p.replace(out, MASK) }
        return out
    }

    /** Birincil yüzey için tam temizlik: telemetri atılır + sırlar maskelenir. */
    fun scrubAndMask(text: String): String = maskSecrets(scrub(text))

    /** "Detaylar" yükü: ham telemetri korunur, yalnızca sırlar maskelenir. */
    fun detailsPayload(text: String): String = maskSecrets(text)

    fun containsSecret(text: String): Boolean = SECRET_PATTERNS.any { it.containsMatchIn(text) }

    private fun isHardNoiseLine(line: String): Boolean =
        SSE_LINE.containsMatchIn(line) ||
            JSON_LINE.containsMatchIn(line) ||
            STEP_DUMP.containsMatchIn(line) ||
            line.contains('{') ||
            line.contains('}')

    private fun cleanLine(line: String): String {
        if (!line.contains('·')) return stripSegment(line)
        return line
            .split('·')
            .map { stripSegment(it) }
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }

    private fun stripSegment(segment: String): String {
        var out = segment.trim()
        for (p in SEGMENT_NOISE) {
            out = p.replace(out, "")
        }
        return out
            .replace(Regex("\\s{2,}"), " ")
            .trim()
            .trim(':', '=', ',', '·', '-', ' ')
            .trim()
    }
}
