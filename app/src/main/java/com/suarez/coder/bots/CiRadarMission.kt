package com.suarez.coder.bots

import com.suarez.coder.github.GitHub
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus

/**
 * Open-PR / CI radar → @kodcu bridge. A failing PR gets a QUEUED mission for the feature builder bot
 * (@kodcu) that works on the PR's own head branch. Merges stay manual: allowAutoMerge=false and the
 * radar card only links out to GitHub.
 */
object CiRadarMission {
    const val KODCU_BOT_ID = "template-feature-builder"
    const val allowAutoMerge = false

    fun canQueueKodcu(pr: OpenPullRequestWithChecks): Boolean =
        pr.ciStatus == PullRequestCiStatus.FAILURE &&
            pr.headBranch.isNotBlank() &&
            pr.headBranch.lowercase() !in setOf("main", "master")

    fun build(repo: String, pr: OpenPullRequestWithChecks, botId: String = KODCU_BOT_ID): BotMission? {
        if (!canQueueKodcu(pr)) return null
        return BotMission(
            botId = botId,
            userIdea = GitHub.kodcuFixPrompt(repo, pr),
            status = BotMissionStatus.QUEUED,
            repo = repo,
            branchName = pr.headBranch,
            decisionLog = listOf(
                SupervisorDecision(
                    type = SupervisorDecisionType.CONTINUE,
                    summary = "CI radarı: PR #${pr.number} kırık (${pr.failingChecks.joinToString(", ").ifBlank { "?" }}) -> @kodcu, merge manuel.",
                ),
            ),
        )
    }
}
