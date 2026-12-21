package com.suarez.coder.handoff

/**
 * Katı karakter bütçesi. Sığan paket olduğu gibi döner; sığmayan paket deterministik olarak küçültülür:
 * 1) goal/nextAction ve her liste öğesi kırpılır (… ile),
 * 2) listeler öncelik sırasıyla (lockedConstraints > openFailures > touchedFiles > verifiedFacts) açgözlü doldurulur,
 * 3) hâlâ sığmıyorsa goal/nextAction kademeli kısaltılır.
 * goal ve nextAction'ın başı her zaman korunur.
 */
object HandoffBudget {
    const val MAX_CHARS: Int = 6000

    private const val ELLIPSIS = "…"

    fun fit(packet: ModelHandoffPacket, maxChars: Int = MAX_CHARS): ModelHandoffPacket {
        if (packet.canonicalJson().length <= maxChars) return packet
        val base = packet.normalized()
        if (base.canonicalJson().length <= maxChars) return base

        val fieldCap = maxOf(32, maxChars / 5)
        val itemCap = maxOf(24, maxChars / 20)
        var goalCap = fieldCap
        while (true) {
            val goal = base.goal.ellipsize(goalCap)
            val next = base.nextAction.ellipsize(goalCap)
            val skeleton = ModelHandoffPacket(goal = goal, nextAction = next)
            var used = skeleton.canonicalJson().length
            if (used <= maxChars) {
                val locked = ArrayList<String>()
                val failures = ArrayList<OpenFailure>()
                val touched = ArrayList<TouchedFile>()
                val facts = ArrayList<String>()

                fun <T> greedy(src: List<T>, dst: MutableList<T>, shrink: (T) -> T, len: (T) -> Int) {
                    for (item in src) {
                        val s = shrink(item)
                        val cost = len(s) + if (dst.isEmpty()) 0 else 1
                        if (used + cost > maxChars) break
                        dst += s
                        used += cost
                    }
                }
                greedy(base.lockedConstraints, locked, { it.ellipsize(itemCap) }, HandoffJson::stringLen)
                greedy(
                    base.openFailures, failures,
                    { OpenFailure(it.source.ellipsize(itemCap / 3), it.exactLine.ellipsize(itemCap)) },
                    HandoffJson::failureLen,
                )
                greedy(
                    base.touchedFiles, touched,
                    { TouchedFile(it.path.ellipsize(itemCap), it.summary.ellipsize(itemCap)) },
                    HandoffJson::touchedLen,
                )
                greedy(base.verifiedFacts, facts, { it.ellipsize(itemCap) }, HandoffJson::stringLen)

                var result = ModelHandoffPacket(goal, locked, touched, facts, failures, next)
                // Savunmacı son kontrol (ör. yol kırpması sıralamayı değiştirirse).
                while (result.canonicalJson().length > maxChars && dropOne(result).also { result = it.first }.second) Unit
                if (result.canonicalJson().length <= maxChars) return result
            }
            if (goalCap == 0) return ModelHandoffPacket(goal = "")
            goalCap /= 2
        }
    }

    private fun dropOne(p: ModelHandoffPacket): Pair<ModelHandoffPacket, Boolean> = when {
        p.verifiedFacts.isNotEmpty() -> p.copy(verifiedFacts = p.verifiedFacts.dropLast(1)) to true
        p.touchedFiles.isNotEmpty() -> p.copy(touchedFiles = p.touchedFiles.dropLast(1)) to true
        p.openFailures.isNotEmpty() -> p.copy(openFailures = p.openFailures.dropLast(1)) to true
        p.lockedConstraints.isNotEmpty() -> p.copy(lockedConstraints = p.lockedConstraints.dropLast(1)) to true
        else -> p to false
    }

    /** En fazla [cap] karaktere kırpar; kırpıldıysa sonu "…" olur ve surrogate çifti asla bölünmez. */
    internal fun String.ellipsize(cap: Int): String {
        if (length <= cap) return this
        if (cap <= 0) return ""
        if (cap == 1) return ELLIPSIS
        var cut = cap - ELLIPSIS.length
        if (cut > 0 && this[cut - 1].isHighSurrogate()) cut--
        return substring(0, cut) + ELLIPSIS
    }
}
