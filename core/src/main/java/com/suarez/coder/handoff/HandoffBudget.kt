package com.suarez.coder.handoff

/**
 * ModelHandoffPacket için deterministik 6.000 karakter bütçesi.
 *
 * Kanonik JSON uzunluğu [MAX_CHARS] sınırını aşarsa, sabit bir kısaltma merdiveni
 * uygulanır: önce öğe başına karakter tavanları ve liste uzunlukları yarıya indirilir,
 * sığan ilk adım kazanır. Aynı girdi her zaman aynı kısaltılmış paketi üretir.
 * Zaman damgası / rastgelelik yoktur.
 *
 * Kısaltma sırası (önem sırası korunur): goal ve nextAction en geniş tavanı alır;
 * liste öğeleri (touchedFiles / lockedConstraints / verifiedFacts / openFailures)
 * eşit tavanla küçülür. Merdiven sonunda sığmazsa yalnızca goal + nextAction kalır.
 */
object HandoffBudget {
    const val MAX_CHARS = 6_000

    /** Garanti edilen alt taban paketinin yaklaşık boyutu; bunun altındaki bütçe anlamsızdır. */
    private const val MIN_FLOOR = 200

    /**
     * [packet] kanonik JSON'u [maxChars] karaktere sığacak şekilde deterministik küçültür.
     * Zaten sığıyorsa paket aynen döner (identity).
     */
    fun fit(
        packet: ModelHandoffPacket,
        maxChars: Int = MAX_CHARS,
    ): ModelHandoffPacket {
        val cap = maxChars.coerceAtLeast(MIN_FLOOR)
        if (packet.canonicalJson().length <= cap) return packet
        var p = packet
        var goalCap = 600
        var nextCap = 400
        var itemCap = 240
        var listCap = 24
        repeat(20) {
            p = applyCaps(p, goalCap, nextCap, itemCap, listCap)
            if (p.canonicalJson().length <= cap) return p
            goalCap = maxOf(60, goalCap / 2)
            nextCap = maxOf(40, nextCap / 2)
            itemCap = maxOf(16, itemCap / 2)
            listCap = maxOf(1, listCap / 2)
        }
        // Garanti taban: goal + nextAction her zaman sığar.
        return ModelHandoffPacket(goal = p.goal.takeSafe(60), nextAction = p.nextAction.takeSafe(40))
    }

    private fun applyCaps(
        p: ModelHandoffPacket,
        goalCap: Int,
        nextCap: Int,
        itemCap: Int,
        listCap: Int,
    ): ModelHandoffPacket =
        p.copy(
            goal = p.goal.ellipsize(goalCap),
            nextAction = p.nextAction.ellipsize(nextCap),
            lockedConstraints = p.lockedConstraints.take(listCap).map { it.ellipsize(itemCap) },
            verifiedFacts = p.verifiedFacts.take(listCap).map { it.ellipsize(itemCap) },
            touchedFiles =
                p.touchedFiles.take(listCap).map {
                    TouchedFile(it.path.ellipsize(itemCap), it.summary.ellipsize(itemCap))
                },
            openFailures =
                p.openFailures.take(listCap).map {
                    OpenFailure(it.source.ellipsize(itemCap), it.exactLine.ellipsize(itemCap))
                },
        )

    /** [cap] karaktere kısaltır; kesildiyse son karakteri … yapar. Surrogate çifti bölünmez. */
    internal fun String.ellipsize(cap: Int): String {
        if (length <= cap) return this
        if (cap <= 1) return takeSafe(cap)
        return takeSafe(cap - 1) + "…"
    }

    /** [n] karakter alır; yüksek surrogate ortada kalırsa bir geri çekilir (UTF-8 güvenliği). */
    internal fun String.takeSafe(n: Int): String {
        if (n >= length) return this
        var end = n.coerceAtLeast(0)
        if (end > 0 && this[end - 1].isHighSurrogate()) end--
        return substring(0, end)
    }
}
