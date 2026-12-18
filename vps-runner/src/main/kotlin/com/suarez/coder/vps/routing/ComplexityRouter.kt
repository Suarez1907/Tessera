package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Difficulty class of one worker step. Drives whether the step may use the economy tier. */
enum class TaskComplexity {
    TRIVIAL_MECHANICAL,
    STANDARD_FEATURE,
    COMPLEX_ARCHITECTURAL,
    ;

    companion object {
        /** Parses a client-supplied tier name (case-insensitive). Blank or unknown values give null. */
        fun parse(raw: String?): TaskComplexity? {
            val wanted = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.name == wanted }
        }
    }
}

/** Local facts about one worker step. Classification never calls a model. */
data class ComplexitySignals(
    val taskPrompt: String,
    val changedFileCount: Int = 0,
    val failureStreak: Int = 0,
    val verifierBackpressure: Boolean = false,
)

data class ComplexityClassification(
    val tier: TaskComplexity,
    val reasons: List<String>,
)

/**
 * Deterministic heuristics. The same signals always give the same tier.
 * When a signal is unclear the step is STANDARD_FEATURE, so a wrong guess never moves real work to the cheap tier.
 */
object ComplexityClassifier {
    const val TRIVIAL_MAX_CHANGED_FILES = 2
    const val COMPLEX_MIN_CHANGED_FILES = 8
    const val COMPLEX_FAILURE_STREAK = 2
    const val TRIVIAL_MAX_PROMPT_CHARS = 1_500

    /** Whole-word-prefix keywords (matched case-insensitively at a word start) that mark design or debugging work. */
    val complexKeywords: List<String> =
        listOf(
            "architect",
            "redesign",
            "refactor",
            "migrat",
            "concurren",
            "race condition",
            "deadlock",
            "security",
            "encrypt",
            "authenticat",
            "protocol",
            "schema",
            "root cause",
            "debug",
            "investigate",
            "performance",
            "rewrite",
        )

    /** Keywords that mark rote edits: renames, formatting, comments, version bumps. */
    val mechanicalKeywords: List<String> =
        listOf(
            "rename",
            "typo",
            "spelling",
            "format",
            "ktlint",
            "whitespace",
            "unused import",
            "import order",
            "sort imports",
            "comment",
            "docstring",
            "version bump",
            "bump version",
            "changelog",
        )

    private val complexPatterns = complexKeywords.associateWith { keywordPattern(it) }
    private val mechanicalPatterns = mechanicalKeywords.associateWith { keywordPattern(it) }

    fun classify(signals: ComplexitySignals): ComplexityClassification {
        val complexReasons = ArrayList<String>()
        if (signals.failureStreak >= COMPLEX_FAILURE_STREAK) complexReasons += "failure_streak=${signals.failureStreak}"
        if (signals.verifierBackpressure) complexReasons += "verifier_backpressure"
        if (signals.changedFileCount >= COMPLEX_MIN_CHANGED_FILES) complexReasons += "changed_files=${signals.changedFileCount}"
        complexPatterns.forEach { (keyword, pattern) ->
            if (pattern.containsMatchIn(signals.taskPrompt)) complexReasons += "keyword=$keyword"
        }
        if (complexReasons.isNotEmpty()) {
            return ComplexityClassification(TaskComplexity.COMPLEX_ARCHITECTURAL, complexReasons)
        }

        val mechanical = mechanicalPatterns.entries.firstOrNull { it.value.containsMatchIn(signals.taskPrompt) }?.key
        val trivialScope =
            signals.changedFileCount <= TRIVIAL_MAX_CHANGED_FILES &&
                signals.failureStreak == 0 &&
                !signals.verifierBackpressure &&
                signals.taskPrompt.length <= TRIVIAL_MAX_PROMPT_CHARS
        if (mechanical != null && trivialScope) {
            return ComplexityClassification(
                TaskComplexity.TRIVIAL_MECHANICAL,
                listOf("keyword=$mechanical", "changed_files=${signals.changedFileCount}"),
            )
        }
        return ComplexityClassification(TaskComplexity.STANDARD_FEATURE, listOf("default"))
    }

    private fun keywordPattern(keyword: String): Regex = Regex("\\b${Regex.escape(keyword)}", RegexOption.IGNORE_CASE)
}

/** Result of routing one worker step. [selected] is the binding that step calls. */
data class ComplexityRouteDecision(
    val tier: TaskComplexity,
    val reasons: List<String>,
    val routed: Boolean,
    /** Why the step kept its worker binding. Null when [routed] is true. */
    val skipReason: String?,
    val worker: VpsModelBinding,
    val selected: VpsModelBinding,
) {
    fun toTelemetryJson(
        turn: Int,
        escalated: Boolean,
    ): JSONObject =
        JSONObject()
            .put("turn", turn)
            .put("tier", tier.name)
            .put("routed", routed)
            .put("skipReason", skipReason ?: JSONObject.NULL)
            .put("escalated", escalated)
            .put("reasons", JSONArray(reasons))
            .put("workerModel", worker.model)
            .put("selectedModel", selected.model)
            .put("selectedProvider", selected.provider)
            .put(
                "message",
                if (routed) {
                    "Adım ${tier.name}: ${worker.model} yerine ekonomi katmanı ${selected.model}"
                } else {
                    "Adım ${tier.name}: ${worker.model} (yönlendirme atlandı: ${skipReason ?: "-"})"
                },
            )
}

/**
 * Chooses the binding for one worker step.
 *
 * Rules, in order:
 * - Off unless the job opted in ([enabled]).
 * - A worker binding with `locked = true` is an explicit pin and is never replaced.
 * - Free Tier Modu routes through its own pool, so this router stays out.
 * - Once the cascade has moved the worker up a tier, the worker stays there.
 * - Only TRIVIAL_MECHANICAL steps move to the economy binding. Complex and standard steps keep the worker.
 *
 * High-reasoning bindings (planner, architect, escalation) are never selected here.
 */
object ComplexityRouter {
    const val ECONOMY_ROLE = "economy"

    fun decide(
        enabled: Boolean,
        worker: VpsModelBinding,
        economy: VpsModelBinding?,
        signals: ComplexitySignals,
        tierOverride: TaskComplexity? = null,
        escalated: Boolean = false,
        freeTierActive: Boolean = false,
    ): ComplexityRouteDecision {
        val classification = ComplexityClassifier.classify(signals)
        val tier = tierOverride ?: classification.tier
        val reasons = if (tierOverride != null) listOf("override=${tierOverride.name}") + classification.reasons else classification.reasons

        fun keep(skip: String) =
            ComplexityRouteDecision(tier, reasons, routed = false, skipReason = skip, worker = worker, selected = worker)

        if (!enabled) return keep("disabled")
        if (worker.locked) return keep("pinned_worker")
        if (freeTierActive) return keep("free_tier")
        if (escalated) return keep("escalated")
        if (tier != TaskComplexity.TRIVIAL_MECHANICAL) return keep("not_trivial")
        if (economy == null || economy.model.isBlank() || economy.baseUrl.isBlank() || economy.apiKey.isBlank()) {
            return keep("no_economy_binding")
        }
        if (sameBinding(economy, worker)) return keep("economy_is_worker")
        return ComplexityRouteDecision(
            tier = tier,
            reasons = reasons,
            routed = true,
            skipReason = null,
            worker = worker,
            selected = economy.copy(role = worker.role),
        )
    }

    private fun sameBinding(
        left: VpsModelBinding,
        right: VpsModelBinding,
    ): Boolean =
        left.model.trim().equals(right.model.trim(), ignoreCase = true) &&
            left.baseUrl
                .trim()
                .trimEnd('/')
                .equals(right.baseUrl.trim().trimEnd('/'), ignoreCase = true)
}
