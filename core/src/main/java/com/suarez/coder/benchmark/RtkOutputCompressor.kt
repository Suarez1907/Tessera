package com.suarez.coder.benchmark

import java.util.Locale

/**
 * RTK (read-tool-kit) çıktı azaltma katmanı.
 *
 * İki sorumluluk:
 *  1. [cap]: deterministik baş/kuyruk kırpması (saf, testlenebilir).
 *  2. [Ledger]: koşucu zaten uyguladığı çıktı kırpmalarının (Gradle çıktısı, tur araç çıktıları,
 *     loop-breaker ile engellenen tekrar okumalar) **gerçekten kaç baytın modele gönderilmediğini**
 *     biriktiren muhasebe defteri.
 *
 * Muhasebe, iş başındaki değişmez KV-cache önekini ASLA değiştirmez; yalnızca araç çıktılarının
 * ne kadarının bağlama girmediğini ölçer. Saf JVM, Android bağımlılığı yok.
 */
object RtkOutputCompressor {
    /** Deterministik elipsiyon belirteci; `%d` atlanan karakter sayısıdır. */
    const val ELISION_MARKER = "\n[... %d chars omitted by RTK compressor ...]\n"

    /** UTF-8 bayt uzunluğu (karakter sayısı değil); tasarruf bayt cinsinden raporlanır. */
    fun utf8Bytes(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()

    /** Uygulanmış bir azaltmanın ölçümü: [text] modele giden, [rawBytes]/[keptBytes] bayt muhasebesi. */
    data class Reduction(
        val text: String,
        val rawBytes: Long,
        val keptBytes: Long,
    ) {
        val bytesSaved: Long get() = (rawBytes - keptBytes).coerceAtLeast(0L)
    }

    /** Çağıranın uyguladığı kırpmayı ölçer (ör. `raw.take(2_000)`). */
    fun measure(
        raw: String,
        kept: String,
    ): Reduction = Reduction(kept, utf8Bytes(raw), utf8Bytes(kept))

    /**
     * Deterministik baş/kuyruk kırpması: [maxChars] aşılırsa baştan [headChars], sondan [tailChars]
     * karakter korunur, arası tek satırlık belirteçle değiştirilir. Eşik aşılmadıysa girdi aynen döner.
     */
    fun cap(
        raw: String,
        maxChars: Int,
        headChars: Int = maxChars / 4,
        tailChars: Int = maxChars - maxChars / 4,
    ): Reduction {
        if (maxChars <= 0 || raw.length <= maxChars) return measure(raw, raw)
        val head = headChars.coerceIn(0, raw.length)
        val tail = tailChars.coerceIn(0, raw.length - head)
        val omitted = (raw.length - head - tail).coerceAtLeast(0)
        val marker = String.format(Locale.ROOT, ELISION_MARKER, omitted)
        val kept = raw.substring(0, head) + marker + raw.substring(raw.length - tail)
        return measure(raw, kept)
    }

    /** İş boyunca biriken RTK tasarruf defteri. Tek iş parçacığı (işçi döngüsü) kullanır. */
    class Ledger {
        var bytesSaved: Long = 0L
            private set

        var reductions: Int = 0
            private set

        /** Uygulanmış kırpmayı kaydeder; gerçekten azaltma yoksa sayaçlar değişmez. */
        fun note(
            raw: String,
            kept: String,
        ): Long = note(utf8Bytes(raw), utf8Bytes(kept))

        fun note(
            rawBytes: Long,
            keptBytes: Long,
        ): Long {
            val saved = (rawBytes.coerceAtLeast(0L) - keptBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
            if (saved > 0L) {
                bytesSaved += saved
                reductions++
            }
            return saved
        }

        fun reset() {
            bytesSaved = 0L
            reductions = 0
        }
    }
}
