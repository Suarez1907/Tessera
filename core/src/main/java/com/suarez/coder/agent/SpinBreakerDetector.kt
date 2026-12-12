package com.suarez.coder.agent

import java.util.Locale

/** Konsey onaylı SpinBreaker aksiyonları. Duplicate-read asla bu aksiyonları üretmez. */
enum class SpinAction {
    NONE,
    SHADOW_CANDIDATE,
    ARCHITECT_HANDOFF,
    STOP_INCOMPLETE,
}

/** Non-fatal duplicate-read tavsiyesi (yalnızca advisory; döngüyü asla durdurmaz). */
data class DuplicateReadAdvice(
    val isDuplicate: Boolean,
    val count: Int,
    val message: String = "",
)

/**
 * Saf JVM, iş-ömürlü (job-lifetime) spin dedektörü.
 *
 * İlerleme yalnızca dışsal, doğrulanabilir sinyallerle ölçülür: normalize edilmiş hata
 * imzası, hata sayısı ve workspace tree hash'i. Model öz-bildirimleri veya ham
 * patch/read sayıları tek başına ilerleme sayılmaz. Durum prompt epoch'ları veya
 * handoff'larla ASLA sıfırlanmaz; tüm public metodlar senkronizedir.
 *
 * Varsayılan mod Shadow'dur (`enforce=false`): eşik aşılsa bile döngü durdurulmaz,
 * yalnızca karşı-olgusal (counterfactual) telemetri için aday kaydedilir.
 */
class SpinBreakerDetector(
    threshold: Int = DEFAULT_THRESHOLD,
    val enforce: Boolean = false,
    maxHandoffs: Int = DEFAULT_MAX_HANDOFFS,
) {
    val threshold: Int = threshold.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
    val maxHandoffs: Int = maxHandoffs.coerceAtLeast(0)

    @Volatile
    var consecutiveNoProgressTurns: Int = 0
        private set

    @Volatile
    var candidateTrips: Int = 0
        private set

    @Volatile
    var resolvedWithinThreeTurnsAfterCandidate: Int = 0
        private set

    @Volatile
    var handoffCount: Int = 0
        private set

    @Volatile
    var lastAction: SpinAction = SpinAction.NONE
        private set

    @Volatile
    var failureSignatureHash: String = ""
        private set

    @Volatile
    var duplicateReadCount: Int = 0
        private set

    private var turnIndex: Int = 0
    private var prevSignature: String? = null
    private var prevErrorCount: Int? = null
    private var prevTreeHash: String? = null
    private val signatureHistory = ArrayDeque<String>()
    private var pendingCandidateTurn: Int? = null
    private val readCounts = HashMap<String, Int>()

    /**
     * Ham hatayı kararlı parmak izine indirger: ANSI kodları, mutlak yollar, satır:sütun,
     * zaman damgaları ve geçici Gradle daemon/PID gürültüsü atılır; kalan hata kodları/
     * mesajları ile sıralı-tekil başarısız test adları SHA-256 (ilk 16 hex) ile özetlenir.
     */
    @Synchronized
    fun normalizeFailureSignature(
        rawError: String,
        failingTests: List<String> = emptyList(),
    ): String {
        var s = rawError
        s = ANSI_REGEX.replace(s, " ")
        s = WINDOWS_PATH_REGEX.replace(s, " ")
        s = UNIX_PATH_REGEX.replace(s, " ")
        s = ISO_TIMESTAMP_REGEX.replace(s, " ")
        s = EPOCH_TIMESTAMP_REGEX.replace(s, " ")
        s = LINE_COL_REGEX.replace(s, " ")
        s = s.replace(Regex("(?i)\\bdaemon\\b\\s*(?:pid\\s*[:=]?\\s*)?\\d*"), " ")
        s = s.replace(Regex("(?i)\\bpid\\b\\s*[:=]?\\s*\\d+"), " ")
        s = s.replace(Regex("(?i)\\bgradle\\b\\s*(?=daemon|pid|$)"), " ")
        s = s.replace(Regex("@\\s"), " ")
        s = HEX_ADDRESS_REGEX.replace(s, " ")
        s = UUID_REGEX.replace(s, " ")
        s = DAEMON_NOISE_REGEX.replace(s, " ")
        s = PID_REGEX.replace(s, " ")
        s = s.lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ").trim()
        val tests =
            failingTests
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
        val material = s + "|" + tests.joinToString(",")
        return sha256Hex16(material)
    }

    /**
     * Tur başına dışsal ilerleme değerlendirmesi.
     *
     * Sayaç yalnızca şu durumda artar: non-blank hata, imza öncekiyle aynı (veya 6 turluk
     * pencerede A->B->A salınımı) VE ölçülebilir iyileşme yok (tree hash aynı VEYA iki
     * hata sayısı da bilinirken azalmadı). Hata sayısı kesin azalırsa ya da yeni imza
     * değişmiş tree hash ile gelirse sayaç sıfırlanır.
     */
    /**
     * Forgets the no-progress streak (not the job-lifetime handoff count): used when a different model takes over
     * the same failure, so the new model gets its own threshold of attempts.
     */
    @Synchronized
    fun resetProgress() {
        consecutiveNoProgressTurns = 0
        pendingCandidateTurn = null
        prevSignature = null
        prevErrorCount = null
        prevTreeHash = null
        signatureHistory.clear()
        lastAction = SpinAction.NONE
    }

    @Synchronized
    fun recordTurnProgress(
        rawError: String?,
        failingTests: List<String>,
        errorCount: Int?,
        workspaceTreeHash: String,
    ): SpinAction {
        turnIndex++
        val blankFailure = rawError.isNullOrBlank() && failingTests.isEmpty()
        if (blankFailure) {
            resolvePendingCandidate()
            consecutiveNoProgressTurns = 0
            prevSignature = null
            prevErrorCount = errorCount
            prevTreeHash = workspaceTreeHash
            signatureHistory.clear()
            failureSignatureHash = ""
            lastAction = SpinAction.NONE
            return SpinAction.NONE
        }

        val signature = normalizeFailureSignature(rawError.orEmpty(), failingTests)
        failureSignatureHash = signature
        val prevSig = prevSignature
        val prevCount = prevErrorCount
        val prevHash = prevTreeHash

        val errorDecreased = prevCount != null && errorCount != null && errorCount < prevCount
        val newSignatureWithChangedTree =
            prevSig != null && signature != prevSig && prevHash != null && workspaceTreeHash != prevHash
        val oscillation =
            signatureHistory.size >= 2 &&
                signatureHistory.last() != signature &&
                signatureHistory.dropLast(1).contains(signature)
        val sameSignature = prevSig != null && signature == prevSig
        val noImprovement =
            (prevHash != null && workspaceTreeHash == prevHash) ||
                (errorCount != null && prevCount != null && errorCount >= prevCount)

        if (errorDecreased || newSignatureWithChangedTree) {
            resolvePendingCandidate()
            consecutiveNoProgressTurns = 0
        } else if (prevSig != null && (sameSignature || oscillation) && noImprovement) {
            consecutiveNoProgressTurns++
        }
        // Diğer durumlarda sayaç korunur (ne artar ne sıfırlanır): yeni imza ama
        // değişmemiş tree, ya da aynı imza ama değişmiş tree + bilinmeyen hata sayısı.

        prevSignature = signature
        prevErrorCount = errorCount
        prevTreeHash = workspaceTreeHash
        signatureHistory.addLast(signature)
        while (signatureHistory.size > OSCILLATION_WINDOW) signatureHistory.removeFirst()

        val action = decideAction()
        lastAction = action
        return action
    }

    private fun decideAction(): SpinAction {
        if (consecutiveNoProgressTurns < threshold) return SpinAction.NONE
        if (consecutiveNoProgressTurns == threshold) {
            candidateTrips++
            pendingCandidateTurn = turnIndex
        }
        if (!enforce) return SpinAction.SHADOW_CANDIDATE
        if (handoffCount < maxHandoffs) {
            handoffCount++
            return SpinAction.ARCHITECT_HANDOFF
        }
        if (consecutiveNoProgressTurns >= threshold + 2) return SpinAction.STOP_INCOMPLETE
        return SpinAction.NONE
    }

    private fun resolvePendingCandidate() {
        val candidateTurn = pendingCandidateTurn ?: return
        if (turnIndex - candidateTurn in 1..3) {
            resolvedWithinThreeTurnsAfterCandidate++
        }
        pendingCandidateTurn = null
    }

    /**
     * Non-fatal duplicate-read guard: aynı (path, aralık, içerik hash'i) 3. kez okunursa
     * advisory döner. Asla [SpinAction] üretmez, sayaçları değiştirmez.
     */
    @Synchronized
    fun recordRead(
        path: String,
        startLine: Int,
        endLine: Int,
        contentSha256: String,
    ): DuplicateReadAdvice {
        val key = "$path|$startLine|$endLine|$contentSha256"
        val count = (readCounts[key] ?: 0) + 1
        readCounts[key] = count
        val isDuplicate = count >= 3
        if (isDuplicate) {
            duplicateReadCount++
            return DuplicateReadAdvice(
                isDuplicate = true,
                count = count,
                message =
                    "[SPIN-BREAKER:duplicate-read] '$path' ($startLine-$endLine) içeriği değişmeden " +
                        "$count kez okundu; mevcut içerikle ilerle, yeniden okuma.",
            )
        }
        return DuplicateReadAdvice(isDuplicate = false, count = count)
    }

    /** Kompakt telemetri JSON'ı (sır/ham hata içermez; yalnızca sayaçlar ve imza hash'i). */
    @Synchronized
    fun toTelemetryJson(): String {
        val mode = if (enforce) "enforce" else "shadow"
        return buildString {
            append("{")
            append("\"mode\":\"").append(mode).append("\",")
            append("\"enforce\":").append(enforce).append(",")
            append("\"threshold\":").append(threshold).append(",")
            append("\"consecutiveNoProgressTurns\":").append(consecutiveNoProgressTurns).append(",")
            append("\"candidateTrips\":").append(candidateTrips).append(",")
            append("\"resolvedWithinThreeTurnsAfterCandidate\":").append(resolvedWithinThreeTurnsAfterCandidate).append(",")
            append("\"handoffCount\":").append(handoffCount).append(",")
            append("\"maxHandoffs\":").append(maxHandoffs).append(",")
            append("\"action\":\"").append(lastAction.name).append("\",")
            append("\"failureSignatureHash\":\"").append(failureSignatureHash).append("\",")
            append("\"duplicateReadCount\":").append(duplicateReadCount)
            append("}")
        }
    }

    companion object {
        const val DEFAULT_THRESHOLD = 3
        const val MIN_THRESHOLD = 2
        const val MAX_THRESHOLD = 6
        const val DEFAULT_MAX_HANDOFFS = 2
        const val OSCILLATION_WINDOW = 6

        private val ANSI_REGEX = Regex("\u001B\\[[0-9;]*[A-Za-z]")
        private val WINDOWS_PATH_REGEX = Regex("[A-Za-z]:\\\\[^\\s\"']+")
        private val UNIX_PATH_REGEX = Regex("(?:/[\\w.\\-]+)+/?")
        private val ISO_TIMESTAMP_REGEX =
            Regex("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?")
        private val EPOCH_TIMESTAMP_REGEX = Regex("\\b1[6-9]\\d{8}\\b|\\b\\d{13}\\b")
        private val LINE_COL_REGEX = Regex("(?::\\d+:\\d+|\\bline\\s+\\d+\\b|\\b:\\d+\\b)", RegexOption.IGNORE_CASE)
        private val HEX_ADDRESS_REGEX = Regex("@[0-9a-fA-F]{6,}\\b|\\b0x[0-9a-fA-F]{6,}\\b")
        private val UUID_REGEX = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")
        private val DAEMON_NOISE_REGEX =
            Regex(
                "(?i)\\b(gradle\\s+daemon|daemon\\s+pid|pid\\s*[:=]?\\s*\\d+|" +
                    "build\\s+id\\s*[:=]?\\s*\\S+|started\\s+a\\s+daemon\\s+for\\s+\\S+)\\b",
            )
        private val PID_REGEX = Regex("(?i)\\bpid\\b\\s*[:=]?\\s*\\d+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun sha256Hex16(material: String): String {
            return com.suarez.coder.util.Sha256.hex(material).take(16)
        }
    }
}
