package com.suarez.coder.vps

import com.suarez.coder.handoff.ModelHandoffPacket
import com.suarez.coder.handoff.OpenFailure
import com.suarez.coder.handoff.TouchedFile

/**
 * Turlar boyunca devir durumunu biriktirir: dokunulan dosyalar, doğrulanmış gerçekler,
 * açık hatalar ve başarısız düzenlemeler (kara liste). [packet] her çağrıda deterministik,
 * redakte edilmiş ve 6000 karakterle sınırlı bir [ModelHandoffPacket] üretir; böylece
 * aşağı akıştaki model bilinen kararları yeniden keşfetmez ve başarısız düzenlemeleri tekrarlamaz.
 */
class HandoffLedger(
    private val goal: String,
    private val lockedConstraints: List<String> = emptyList(),
) {
    private val extraConstraints = LinkedHashSet<String>()
    private val touched = LinkedHashMap<String, String>()
    private val facts = LinkedHashSet<String>()
    private val failures = LinkedHashMap<Pair<String, String>, OpenFailure>()
    private val failedEdits = LinkedHashMap<String, String>()

    @Synchronized
    fun lockConstraint(constraint: String) {
        constraint.trim().takeIf { it.isNotEmpty() }?.let { extraConstraints += it }
    }

    /** Aynı yol tekrar kaydedilirse son özet geçerli olur. */
    @Synchronized
    fun recordTouchedFile(path: String, summary: String) {
        val p = path.trim()
        if (p.isEmpty()) return
        touched[p] = summary
    }

    @Synchronized
    fun recordVerifiedFact(fact: String) {
        fact.trim().takeIf { it.isNotEmpty() }?.let { facts += it }
    }

    @Synchronized
    fun recordFailure(source: String, exactLine: String) {
        val line = exactLine.trim()
        if (line.isEmpty()) return
        failures[source to line] = OpenFailure(source, line)
    }

    /** Bir kaynağın tüm açık hatalarını kapatır (ör. Gradle yeşile döndü). */
    @Synchronized
    fun resolveFailures(source: String) {
        failures.keys.removeAll { it.first == source }
    }

    /** Başarısız bir düzenlemeyi kara listeye alır; paket bunu kilitli kısıt olarak taşır. */
    @Synchronized
    fun blacklistFailedEdit(path: String, reason: String) {
        val p = path.trim()
        if (p.isEmpty()) return
        failedEdits[p] = reason.trim()
    }

    @Synchronized
    fun isBlacklisted(path: String): Boolean = failedEdits.containsKey(path.trim())

    @Synchronized
    fun blacklistedEdits(): Map<String, String> = LinkedHashMap(failedEdits)

    @Synchronized
    fun openFailures(): List<OpenFailure> = failures.values.toList()

    @Synchronized
    fun packet(nextAction: String, sensitiveValues: Collection<String> = emptyList()): ModelHandoffPacket {
        val constraints = ArrayList<String>()
        constraints += lockedConstraints
        constraints += extraConstraints.filterNot { it in lockedConstraints }
        failedEdits.forEach { (path, reason) ->
            constraints += "DO NOT REPEAT failed edit: $path" + if (reason.isNotEmpty()) " ($reason)" else ""
        }
        return ModelHandoffPacket.create(
            goal = goal,
            lockedConstraints = constraints,
            touchedFiles = touched.map { (p, s) -> TouchedFile(p, s) },
            verifiedFacts = facts.toList(),
            openFailures = failures.values.toList(),
            nextAction = nextAction,
            sensitiveValues = sensitiveValues,
        )
    }
}
