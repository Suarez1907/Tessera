package com.suarez.coder.benchmark

/**
 * Oturum okuma/arama tekilleştirme (dedup) muhasebesi.
 *
 * Koşucunun mevcut okuma/arama sayacı (`readSearchCounts`) ve loop-breaker'ı TEK doğruluk kaynağıdır;
 * bu sınıf yalnızca o katmanın tespit ettiği tekrarları sayar:
 *  - [noteRepeat]: aynı `(tool, normalizeArgs)` yeniden çağrıldı (içerik hâlâ teslim edildi).
 *  - [noteBlocked]: loop-breaker tekrar okumayı engelledi; [avoidedBytes] modele hiç gönderilmedi.
 *
 * Böylece davranış değişmez (2. okuma gerçek içeriğini alır), ama `dedupHits` ve kaçınılan bayt
 * gerçek telemetri olur. İş başındaki değişmez KV-cache önekine dokunulmaz.
 */
class SessionReadDeduplicator {
    data class Snapshot(
        val hits: Int,
        val blockedRepeats: Int,
        val bytesAvoided: Long,
        val repeatBytesSeen: Long,
    )

    /** Paralel salt-okunur araç çağrıları sayaçları eşzamanlı günceller; tek kilit. */
    private val lock = Any()

    /** Tespit edilen tekrar okuma/arama sayısı (engellenenler dahil). */
    var hits: Int = 0
        private set

    /** Loop-breaker'ın tamamen engellediği tekrar sayısı. */
    var blockedRepeats: Int = 0
        private set

    /** Yalnızca engellenen tekrarlar için modele gönderilmeyen bayt. */
    var bytesAvoided: Long = 0L
        private set

    /** İçerik teslim edilen tekrarların bayt hacmi (tasarruf DEĞİL, gözlemlenebilirlik). */
    var repeatBytesSeen: Long = 0L
        private set

    /** İçerik teslim edilen tekrar: isabet sayılır, bayt tasarrufu yazılmaz. */
    fun noteRepeat(outputBytes: Long) {
        synchronized(lock) {
            hits++
            repeatBytesSeen += outputBytes.coerceAtLeast(0L)
        }
    }

    /** Loop-breaker engeli: isabet + gerçek bayt kaçınması. */
    fun noteBlocked(avoidedBytes: Long) {
        synchronized(lock) {
            hits++
            blockedRepeats++
            bytesAvoided += avoidedBytes.coerceAtLeast(0L)
        }
    }

    fun snapshot(): Snapshot =
        synchronized(lock) {
            Snapshot(hits = hits, blockedRepeats = blockedRepeats, bytesAvoided = bytesAvoided, repeatBytesSeen = repeatBytesSeen)
        }

    fun reset() {
        synchronized(lock) {
            hits = 0
            blockedRepeats = 0
            bytesAvoided = 0L
            repeatBytesSeen = 0L
        }
    }
}
