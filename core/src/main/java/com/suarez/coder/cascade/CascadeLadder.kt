package com.suarez.coder.cascade

import org.json.JSONArray
import org.json.JSONObject

/**
 * Cheap-first model cascade for one coding job.
 *
 * The job starts on the cheapest implementer ([tiers] index 0). Every red verification (compile/test failure) counts
 * against the current tier; after [escalateAfterRed] reds on one tier, the implementer moves one tier up (a stronger,
 * pricier model) and the count starts again. A green verification records which tier solved the job, so routing can
 * learn per task type where the cheap model is enough.
 *
 * Why this and not "make the cheap model as good as the frontier": public 2026 results show harness changes move
 * accuracy by a few points but cost by 3-40x, and cheap models already pass most everyday tasks. Paying frontier
 * prices only for the tasks the cheap model provably fails (tests stay red) keeps quality near the top tier at a
 * fraction of the cost. Tests decide, not the model's own opinion.
 *
 * Generic over the tier type so it is unit-testable without HTTP bindings. Not thread-safe (one per job).
 */
class CascadeLadder<T>(
    tiers: List<T>,
    escalateAfterRed: Int,
    val enabled: Boolean = true,
    /** Two tiers that resolve to the same model are one tier (escalating to the same model gains nothing). */
    sameModel: (T, T) -> Boolean = { a, b -> a == b },
) {
    val tiers: List<T> = tiers.fold(ArrayList<T>()) { acc, t -> if (acc.none { sameModel(it, t) }) acc += t; acc }
    val escalateAfterRed: Int = escalateAfterRed.coerceIn(MIN_ESCALATE_AFTER_RED, MAX_ESCALATE_AFTER_RED)

    init {
        require(this.tiers.isNotEmpty()) { "CascadeLadder needs at least one tier" }
    }

    var tierIndex: Int = 0
        private set
    var redsOnTier: Int = 0
        private set
    var totalReds: Int = 0
        private set
    var solvedTier: Int = -1
        private set
    private val escalations = ArrayList<Escalation>()

    val current: T get() = tiers[tierIndex]
    val atTop: Boolean get() = tierIndex == tiers.lastIndex
    val active: Boolean get() = enabled && tiers.size > 1

    data class Escalation(val fromTier: Int, val toTier: Int, val afterReds: Int, val reason: String)

    /** A red verification on the current tier. Returns the escalation when the implementer should change now. */
    fun onRed(reason: String = ""): Escalation? {
        totalReds++
        redsOnTier++
        if (!active || atTop || redsOnTier < escalateAfterRed) return null
        val e = Escalation(tierIndex, tierIndex + 1, redsOnTier, reason.take(200))
        tierIndex++
        redsOnTier = 0
        escalations += e
        return e
    }

    /** A green verification: the current tier solved the job. */
    fun onGreen() {
        if (solvedTier < 0) solvedTier = tierIndex
    }

    fun escalations(): List<Escalation> = escalations.toList()

    /** Summary for telemetry / the eval_result event (tier labels from [label]). */
    fun toJson(label: (T) -> String): JSONObject =
        JSONObject()
            .put("enabled", active)
            .put("tiers", JSONArray(tiers.map(label)))
            .put("escalateAfterRed", escalateAfterRed)
            .put("finalTier", tierIndex)
            .put("solvedTier", solvedTier)
            .put("totalReds", totalReds)
            .put(
                "escalations",
                JSONArray(
                    escalations.map {
                        JSONObject().put("from", label(tiers[it.fromTier])).put("to", label(tiers[it.toTier])).put("afterReds", it.afterReds)
                    },
                ),
            )

    companion object {
        const val MIN_ESCALATE_AFTER_RED = 1
        const val MAX_ESCALATE_AFTER_RED = 6
        const val DEFAULT_ESCALATE_AFTER_RED = 3
    }
}
