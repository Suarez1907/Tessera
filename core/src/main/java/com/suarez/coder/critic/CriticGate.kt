package com.suarez.coder.critic

data class CriticFinding(
    val severity: String,
    val message: String = "",
)

/** Push decision based on the latest Critic pass, never on an earlier repaired pass. */
object CriticGate {
    const val PASS_MEDIUM_LOW_ONLY = "PASS (yalnızca MEDIUM/LOW bulgular; push engellenmedi)"

    fun hasBlockingFindings(findings: Collection<CriticFinding>): Boolean =
        findings.any {
            it.severity.trim().uppercase() == "HIGH" || it.severity.trim().uppercase() == "CRITICAL"
        }

    fun status(findings: Collection<CriticFinding>): String =
        if (hasBlockingFindings(findings)) {
            "BLOCK (HIGH/CRITICAL bulgular; push engellendi)"
        } else {
            PASS_MEDIUM_LOW_ONLY
        }

    /**
     * Cycle limits control further repair cycles; they must not override a clean latest review. Consequently a
     * PASS remains a PASS even when [completedCycles] has reached [maxCriticReviewCycles].
     */
    fun shouldAllowPush(
        findings: Collection<CriticFinding>,
        maxCriticReviewCycles: Int,
        completedCycles: Int,
    ): Boolean {
        require(maxCriticReviewCycles >= 0) { "maxCriticReviewCycles must not be negative" }
        require(completedCycles >= 0) { "completedCycles must not be negative" }
        return !hasBlockingFindings(findings)
    }
}
