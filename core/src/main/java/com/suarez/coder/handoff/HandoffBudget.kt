package com.suarez.coder.handoff

/**
 * Strict character budget for a [ModelHandoffPacket].
 *
 * Both the canonical JSON and the rendered summary of the returned packet are `<= maxChars`.
 * Shrinking is deterministic (no clocks, no randomness, no hash ordering):
 * 1. A packet that already fits is returned unchanged (same instance).
 * 2. List items are ellipsized to a per-item cap.
 * 3. Whole items are dropped from the tail, lowest priority list first:
 *    verifiedFacts → touchedFiles → lockedConstraints → openFailures.
 * 4. Only then are `nextAction` and `goal` ellipsized — they always survive in some form.
 */
object HandoffBudget {

    const val MAX_CHARS = 6_000

    private const val ITEM_CAP = 480
    private const val SUMMARY_CAP = 240
    private const val PATH_CAP = 240
    private const val SOURCE_CAP = 48
    private const val ELLIPSIS = "…"

    fun fit(packet: ModelHandoffPacket, maxChars: Int = MAX_CHARS): ModelHandoffPacket {
        val budget = maxChars.coerceAtLeast(0)
        if (fits(packet, budget)) return packet

        // Step 2: per-item caps (also bounds the cost of the steps below for huge inputs).
        var p = packet.copy(
            lockedConstraints = preTrim(packet.lockedConstraints.map { it.ellipsize(ITEM_CAP) }, budget),
            touchedFiles = preTrimBy(
                packet.touchedFiles.map { TouchedFile(it.path.ellipsize(PATH_CAP), it.summary.ellipsize(SUMMARY_CAP)) },
                budget,
            ) { it.path.length + it.summary.length },
            verifiedFacts = preTrim(packet.verifiedFacts.map { it.ellipsize(ITEM_CAP) }, budget),
            openFailures = preTrimBy(
                packet.openFailures.map { OpenFailure(it.source.ellipsize(SOURCE_CAP), it.exactLine.ellipsize(ITEM_CAP)) },
                budget,
            ) { it.source.length + it.exactLine.length },
        )
        if (fits(p, budget)) return p

        // Step 3: drop tail items, lowest priority first.
        while (!fits(p, budget)) {
            p = when {
                p.verifiedFacts.isNotEmpty() -> p.copy(verifiedFacts = p.verifiedFacts.dropLast(1))
                p.touchedFiles.isNotEmpty() -> p.copy(touchedFiles = p.touchedFiles.dropLast(1))
                p.lockedConstraints.isNotEmpty() -> p.copy(lockedConstraints = p.lockedConstraints.dropLast(1))
                p.openFailures.isNotEmpty() -> p.copy(openFailures = p.openFailures.dropLast(1))
                else -> break
            }
        }
        if (fits(p, budget)) return p

        // Step 4: ellipsize nextAction then goal, shrinking caps deterministically.
        val goal = p.goal
        val next = p.nextAction
        var nextCap = minOf(next.length, budget / 3)
        var goalCap = goal.length
        while (true) {
            val candidate = p.copy(goal = goal.ellipsize(goalCap), nextAction = next.ellipsize(nextCap))
            if (fits(candidate, budget)) return candidate
            if (goalCap == 0 && nextCap == 0) return candidate
            if (goalCap > nextCap || nextCap == 0) {
                goalCap = shrink(goalCap, overflow(candidate, budget))
            } else {
                nextCap = shrink(nextCap, overflow(candidate, budget))
            }
        }
    }

    /**
     * Truncates to at most [cap] UTF-16 chars, ending with `…` when cut, never splitting a surrogate pair.
     */
    internal fun String.ellipsize(cap: Int): String {
        if (cap <= 0) return ""
        if (length <= cap) return this
        if (cap <= ELLIPSIS.length) return ELLIPSIS.take(cap)
        var cut = cap - ELLIPSIS.length
        if (cut > 0 && Character.isHighSurrogate(this[cut - 1])) cut--
        return substring(0, cut) + ELLIPSIS
    }

    private fun shrink(cap: Int, overflow: Int): Int {
        // JSON escaping can expand a char up to 6x; shrink by at least the overflow, at least 1.
        val step = maxOf(1, overflow, cap / 8)
        return (cap - step).coerceAtLeast(0)
    }

    private fun overflow(p: ModelHandoffPacket, budget: Int): Int =
        maxOf(p.canonicalJson().length, HandoffRenderer.render(p).length) - budget

    private fun fits(p: ModelHandoffPacket, budget: Int): Boolean =
        p.canonicalJson().length <= budget && HandoffRenderer.render(p).length <= budget

    private fun preTrim(items: List<String>, budget: Int): List<String> = preTrimBy(items, budget) { it.length }

    /** Keeps a leading prefix whose raw size alone already fills the budget; later items can never fit. */
    private fun <T> preTrimBy(items: List<T>, budget: Int, size: (T) -> Int): List<T> {
        var total = 0
        val out = ArrayList<T>()
        for (item in items) {
            if (total > budget) break
            out += item
            total += size(item) + 4
        }
        return out
    }
}
