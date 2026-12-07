package com.suarez.coder.bots

import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import java.util.Locale

/**
 * Queues one @kodcu mission against an open PR whose CI is red.
 * The prompt is a pure function of the PR snapshot. allowAutoMerge stays false; nothing here merges.
 */
object CiRadarMission {
    const val KODCU_ID = "template-feature-builder"
    const val KODCU_HANDLE = "@kodcu"

    /** Hard red line. There is no setter and no merge action on this path. */
    const val ALLOW_AUTO_MERGE: Boolean = false

    private val ACTIVE = setOf(
        BotMissionStatus.QUEUED,
        BotMissionStatus.CONFIGURING,
        BotMissionStatus.RUNNING,
        BotMissionStatus.WAITING_ARCHITECT,
        BotMissionStatus.PAUSED_FOR_USER,
    )

    data class Queued(
        val dispatched: Boolean,
        val mission: BotMission?,
        val bot: BotProfile?,
        val allowAutoMerge: Boolean = ALLOW_AUTO_MERGE,
        val reason: String,
    ) {
        init {
            check(!allowAutoMerge) { "allowAutoMerge must stay false" }
        }
    }

    fun dedupKey(repo: String, number: Int, failingChecks: List<String>): String {
        val names = failingChecks.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return "ci-radar:${repo.trim().lowercase(Locale.ROOT)}:$number:${names.joinToString("|")}"
    }

    /** Same inputs always yield the same prompt. No clock, no random id. */
    fun prompt(repo: String, pr: OpenPullRequestWithChecks): String {
        val key = dedupKey(repo, pr.number, pr.failingChecks)
        val checks = pr.failingChecks.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .joinToString(", ")
            .ifBlank { "(isim yok)" }
        return buildString {
            appendLine("[CI RADARI] [$key] @kodcu")
            appendLine("Repo: ${repo.trim()}")
            appendLine("PR #${pr.number}: ${pr.title}")
            appendLine("Dal: ${pr.headBranch}")
            appendLine("URL: ${pr.htmlUrl}")
            appendLine("CI: FAILURE")
            appendLine("Kırılan kontroller: $checks")
            appendLine("Bu dalda (${pr.headBranch}) kırılan CI kontrollerini düzelt. Yeni dal açma; mevcut PR head dalında çalış.")
            append("allowAutoMerge=false. PR'ı merge etme. İnsan GitHub'da Aç ile birleştirir. main ve master hedeflenmez. Kilitli architectModel değiştirilmez.")
        }
    }

    fun selectKodcu(bots: List<BotProfile>): BotProfile? {
        val safe = bots.map { it.sanitized() }
        val byId = safe.firstOrNull {
            it.id == KODCU_ID && !it.readOnly && it.id != ResearcherBotProfile.BOT_ID && it.id != OmniBotProfile.BOT_ID
        }
        if (byId != null) return byId
        return safe.firstOrNull {
            it.handle.equals(KODCU_HANDLE, ignoreCase = true) &&
                !it.readOnly &&
                it.id != ResearcherBotProfile.BOT_ID &&
                it.id != OmniBotProfile.BOT_ID
        }
    }

    /**
     * Local write guard for a bot mission. Trunk is always refused.
     * The mission's exact head branch is allowed so a CI fix can land on that PR.
     * Returns an error string, or null when the write may proceed.
     */
    fun branchWriteError(profile: BotProfile, missionBranch: String, branch: String?): String? {
        if (branch == null) return null
        val b = branch.trim()
        if (b.isEmpty()) return null
        if (isTrunk(b)) {
            return "main/master dalı hedeflenemez (blockMain=true, allowAutoMerge=false)."
        }
        val prefix = profile.sanitized().branchPrefix
        val exact = missionBranch.trim()
        if (b.startsWith(prefix) || (exact.isNotBlank() && !isTrunk(exact) && b == exact)) return null
        return "Bot yalnızca '${prefix}*' dallarına yazabilir."
    }

    fun create(repo: String, pr: OpenPullRequestWithChecks, bots: List<BotProfile>): Queued {
        if (pr.ciStatus != PullRequestCiStatus.FAILURE) {
            return Queued(
                dispatched = false,
                mission = null,
                bot = null,
                allowAutoMerge = false,
                reason = "Yalnızca kırmızı CI için @kodcu kuyruğa alınır.",
            )
        }
        if (pr.headBranch.isBlank() || isTrunk(pr.headBranch)) {
            return Queued(
                dispatched = false,
                mission = null,
                bot = null,
                allowAutoMerge = false,
                reason = "main/master veya boş dal hedeflenemez (allowAutoMerge=false).",
            )
        }
        val kodcu = selectKodcu(bots)
            ?: return Queued(
                dispatched = false,
                mission = null,
                bot = null,
                allowAutoMerge = false,
                reason = "@kodcu profili yok veya salt-okunur. ResearcherBot görev almaz.",
            )
        val idea = prompt(repo, pr)
        val mission = BotMission(
            botId = kodcu.id,
            userIdea = idea,
            status = BotMissionStatus.QUEUED,
            repo = repo.trim(),
            branchName = pr.headBranch.trim(),
            decisionLog = listOf(
                SupervisorDecision(
                    type = SupervisorDecisionType.CONTINUE,
                    summary = "CI radarı @kodcu -> PR #${pr.number} ${pr.headBranch.trim()} (${pr.failingChecks.joinToString(", ")})",
                ),
            ),
        )
        return Queued(
            dispatched = true,
            mission = mission,
            bot = kodcu,
            allowAutoMerge = false,
            reason = "@kodcu için CI düzeltme görevi hazır (PR #${pr.number}, ${pr.headBranch.trim()}). allowAutoMerge=false.",
        )
    }

    fun queue(repo: String, pr: OpenPullRequestWithChecks, bots: List<BotProfile>, store: BotQueueStore): Queued {
        val created = create(repo, pr, bots)
        if (!created.dispatched || created.mission == null) return created
        val key = dedupKey(repo, pr.number, pr.failingChecks)
        val duplicate = store.all().any { mission ->
            mission.status in ACTIVE && mission.userIdea.contains("[$key]")
        }
        if (duplicate) {
            return Queued(
                dispatched = false,
                mission = null,
                bot = created.bot,
                allowAutoMerge = false,
                reason = "Aynı CI hatası zaten kuyrukta ($key).",
            )
        }
        store.enqueue(created.mission)
        return created.copy(
            allowAutoMerge = false,
            reason = "@kodcu için CI düzeltme görevi kuyruğa alındı (PR #${pr.number}, ${pr.headBranch.trim()}). allowAutoMerge=false.",
        )
    }

    private fun isTrunk(branch: String): Boolean {
        val b = branch.trim()
        return b.equals("main", ignoreCase = true) ||
            b.equals("master", ignoreCase = true) ||
            b.equals("refs/heads/main", ignoreCase = true) ||
            b.equals("refs/heads/master", ignoreCase = true)
    }
}
