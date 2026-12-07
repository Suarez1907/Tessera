package com.suarez.coder.vps

import com.suarez.coder.handoff.ModelHandoffPacket
import com.suarez.coder.handoff.OpenFailure
import com.suarez.coder.handoff.TouchedFile

/**
 * Tur boyunca [ModelHandoffPacket] durumunu biriktiren deterministik defter:
 * goal / lockedConstraints / touchedFiles / verifiedFacts / openFailures.
 *
 * Başarısız düzenlemeler ([recordFailedEdit]) kara listeye alınır; böylece downstream
 * model aynı kırık çözümü tekrar denemez. [packet] her devirde güncel, maskeli ve
 * 6.000 karakterle sınırlı bir paket üretir.
 */
class HandoffLedger(
    private val goal: String,
    private val lockedConstraints: List<String> = emptyList(),
) {
    private val touched = LinkedHashMap<String, String>()
    private val verifiedFacts = LinkedHashSet<String>()
    private val openFailures = LinkedHashMap<String, OpenFailure>()
    private val failedEdits = LinkedHashSet<String>()

    /** Dosya değişikliği: yol + tek satırlık özet (aynı yolun son özeti kazanır). */
    fun recordTouch(
        path: String,
        summary: String,
    ) {
        val p = path.trim().replace('\\', '/').removePrefix("./")
        if (p.isBlank()) return
        touched[p] = summary.trim().ifBlank { "değiştirildi" }
    }

    fun recordVerifiedFact(fact: String) {
        val f = fact.trim()
        if (f.isNotBlank()) verifiedFacts += f
    }

    /** Açık başarısızlık: kaynak + birebir hata satırı (ör. Gradle test hatası, Critic bulgusu). */
    fun recordOpenFailure(
        source: String,
        exactLine: String,
    ) {
        val line = exactLine.trim()
        if (line.isBlank()) return
        val src = source.trim()
        openFailures["$src\u0000$line"] = OpenFailure(src, line)
    }

    /** Bir kaynak (ör. "gradle") yeşile döndüğünde açık başarısızlıklarını temizler. */
    fun clearOpenFailures(source: String) {
        val src = source.trim()
        openFailures.entries.removeAll { it.value.source == src }
    }

    /**
     * Başarısız bir düzenleme denemesi (ör. bulunamayan old_block). Kara listeye eklenir ve
     * downstream paketin openFailures alanında "tekrar deneme" uyarısı olarak görünür.
     */
    fun recordFailedEdit(description: String) {
        val d = description.trim()
        if (d.isBlank()) return
        failedEdits += d
        recordOpenFailure("failed_edit", d)
    }

    /** [candidate] daha önce başarısız olmuş bir düzenlemeyi tekrar ediyor mu? */
    fun isRepeatedFailedEdit(candidate: String): Boolean {
        val c = candidate.trim()
        if (c.isBlank()) return false
        return failedEdits.any { it.equals(c, ignoreCase = true) || c.contains(it, ignoreCase = true) || it.contains(c, ignoreCase = true) }
    }

    fun failedEditNotes(): List<String> = failedEdits.toList()

    fun touchedPaths(): List<String> = touched.keys.toList()

    /** Güncel birikimden maskeli + bütçeli devir paketi üretir. */
    fun packet(
        nextAction: String,
        sensitiveValues: Collection<String> = emptyList(),
    ): ModelHandoffPacket =
        ModelHandoffPacket.create(
            goal = goal,
            lockedConstraints = lockedConstraints,
            touchedFiles = touched.map { TouchedFile(it.key, it.value) },
            verifiedFacts = verifiedFacts.toList(),
            openFailures = openFailures.values.toList(),
            nextAction = nextAction,
            sensitiveValues = sensitiveValues,
        )
}
