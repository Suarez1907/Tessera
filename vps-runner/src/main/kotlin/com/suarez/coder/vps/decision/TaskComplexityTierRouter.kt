package com.suarez.coder.vps.decision

enum class TaskTier {
    /** One worker, no planner. */
    SIMPLE_FIX,

    /** Full Planner, Worker and Critic pipeline. */
    COMPLEX_ARCH,
}

enum class TierSource { DECISION2, LOCAL_RULES }

data class TierClassification(
    val tier: TaskTier,
    val source: TierSource,
    val reasons: List<String>,
) {
    val skipPlanner: Boolean get() = tier == TaskTier.SIMPLE_FIX
}

/**
 * The tier of one job and the failures seen so far. [escalated] is true after the job moved from SIMPLE_FIX to
 * COMPLEX_ARCH. Instances are values: each change returns a new state.
 */
data class JobTierState(
    val jobId: String,
    val tier: TaskTier,
    val buildFailures: Int = 0,
    val criticRejections: Int = 0,
    val escalated: Boolean = false,
) {
    fun withBuildFailure(): JobTierState = copy(buildFailures = buildFailures + 1)

    fun withCriticRejection(): JobTierState = copy(criticRejections = criticRejections + 1)
}

data class TierEscalationEvent(
    val jobId: String,
    val reason: String,
    val buildFailures: Int,
    val criticRejections: Int,
    val atMs: Long,
)

/**
 * Sorts a job into [TaskTier]. The Decision2 choice is used when it is confident enough, otherwise local rules decide.
 * A rule that finds no simple signal chooses COMPLEX_ARCH, so an unclear task gets the full pipeline. A SIMPLE_FIX job
 * moves to COMPLEX_ARCH after two build failures or one critic rejection. Each escalated job records one event.
 */
class TaskComplexityTierRouter(
    private val decision2: Decision2Client? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val escalatedJobIds = HashSet<String>()
    private val events = ArrayList<TierEscalationEvent>()

    val escalationEvents: List<TierEscalationEvent>
        get() = synchronized(lock) { events.toList() }

    suspend fun classify(prompt: String): TierClassification {
        val client = decision2
        if (client != null) {
            val result = client.decide(prompt, listOf(ChoiceQuestion(TIER_KEY, TIER_INSTRUCTIONS, TIER_OPTIONS)))
            val answer = (result as? Decision2Result.Answered)?.answers?.get(TIER_KEY) as? ChoiceAnswer
            if (answer != null && answer.confidence >= DECISION2_MIN_CONFIDENCE) {
                val tier = if (answer.choice == SIMPLE_KEY) TaskTier.SIMPLE_FIX else TaskTier.COMPLEX_ARCH
                return TierClassification(
                    tier = tier,
                    source = TierSource.DECISION2,
                    reasons = listOf("decision2 chose ${answer.choice} with confidence ${"%.2f".format(answer.confidence)}"),
                )
            }
        }
        return classifyLocally(prompt)
    }

    internal fun classifyLocally(prompt: String): TierClassification {
        val text = prompt.trim()
        val complexHits = COMPLEX_TERMS.findAll(text).map { it.value.lowercase() }.distinct().toList()
        val simpleHits = SIMPLE_TERMS.findAll(text).map { it.value.lowercase() }.distinct().toList()
        return when {
            text.length > LONG_PROMPT_CHARS ->
                TierClassification(TaskTier.COMPLEX_ARCH, TierSource.LOCAL_RULES, listOf("prompt longer than $LONG_PROMPT_CHARS chars"))
            complexHits.isNotEmpty() ->
                TierClassification(TaskTier.COMPLEX_ARCH, TierSource.LOCAL_RULES, listOf("complex terms: ${complexHits.joinToString(",")}"))
            simpleHits.isNotEmpty() ->
                TierClassification(TaskTier.SIMPLE_FIX, TierSource.LOCAL_RULES, listOf("simple terms: ${simpleHits.joinToString(",")}"))
            else ->
                TierClassification(TaskTier.COMPLEX_ARCH, TierSource.LOCAL_RULES, listOf("no simple signal; full pipeline by default"))
        }
    }

    fun start(
        jobId: String,
        classification: TierClassification,
    ): JobTierState = JobTierState(jobId = jobId, tier = classification.tier)

    /** True when a SIMPLE_FIX job has hit the escalation limits. Records one event per job the first time this is true. */
    fun shouldEscalateToFullPipeline(state: JobTierState): Boolean {
        if (state.tier != TaskTier.SIMPLE_FIX) return false
        val reasons =
            buildList {
                if (state.buildFailures >= BUILD_FAILURES_TO_ESCALATE) add("build_failures=${state.buildFailures}")
                if (state.criticRejections >= CRITIC_REJECTIONS_TO_ESCALATE) add("critic_rejections=${state.criticRejections}")
            }
        if (reasons.isEmpty()) return false
        synchronized(lock) {
            if (escalatedJobIds.add(state.jobId)) {
                events += TierEscalationEvent(state.jobId, reasons.joinToString(";"), state.buildFailures, state.criticRejections, nowMs())
            }
        }
        return true
    }

    /** Returns the COMPLEX_ARCH state when escalation is due, otherwise [state] unchanged. */
    fun escalate(state: JobTierState): JobTierState =
        if (shouldEscalateToFullPipeline(state)) state.copy(tier = TaskTier.COMPLEX_ARCH, escalated = true) else state

    companion object {
        const val BUILD_FAILURES_TO_ESCALATE = 2
        const val CRITIC_REJECTIONS_TO_ESCALATE = 1
        const val LONG_PROMPT_CHARS = 1_500
        const val DECISION2_MIN_CONFIDENCE = 0.60

        private const val TIER_KEY = "tier"
        private const val SIMPLE_KEY = "SIMPLE_FIX"
        private const val COMPLEX_KEY = "COMPLEX_ARCH"
        private const val TIER_INSTRUCTIONS =
            "How much work is this coding request? Pick SIMPLE_FIX for one narrow change (a typo, rename, text or log edit, " +
                "a one-line bug fix, or a small test fix in one or two files). Pick COMPLEX_ARCH for design or multi-file work " +
                "(architecture, refactor, new feature, migration, concurrency, security) or when unsure."
        private val TIER_OPTIONS =
            mapOf(
                SIMPLE_KEY to "One narrow change in one or two files.",
                COMPLEX_KEY to "Design, refactor, or multi-file work, or anything unclear.",
            )

        private val COMPLEX_TERMS =
            Regex(
                """\b(?:architect\w*|redesign\w*|refactor\w*|migrat\w*|multi-?file|several files|across (?:the )?(?:repo|repository|modules|files)|""" +
                    """new feature|design\w*|concurren\w*|race condition|security|schema|protocol|pipeline|mimari|tasar[ıi]m|yeniden yaz\w*)""",
                RegexOption.IGNORE_CASE,
            )
        private val SIMPLE_TERMS =
            Regex(
                """\b(?:typo\w*|rename\w*|one[- ]line|single[- ]line|small fix|null check|log message|comment|readme|bump|imports?|""" +
                    """yaz[ıi]m hatas[ıi]|tek sat[ıi]r)""",
                RegexOption.IGNORE_CASE,
            )
    }
}
