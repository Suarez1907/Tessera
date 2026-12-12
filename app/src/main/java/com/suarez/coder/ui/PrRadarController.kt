package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.bots.CiRadarMission
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Open-PR CI radar for Kokpit / Botlar: lists open PRs with their check status and can queue @kodcu on a red one.
 * Read-only towards GitHub; never merges (allowAutoMerge stays false).
 */
class PrRadarController(
    private val scope: CoroutineScope,
    private val host: Host,
) {
    /** What the radar needs from the chat screen and the bot system. */
    interface Host {
        fun repo(): String
        fun githubToken(): String
        suspend fun listOpenPullRequests(repo: String): List<OpenPullRequestWithChecks>
        val botProfileStore: com.suarez.coder.bots.BotProfileStore
        val botQueueStore: com.suarez.coder.bots.BotQueueStore
        val botMailbox: com.suarez.coder.bots.DurableMailbox
        val botPool: com.suarez.coder.bots.BotRunnerPool
        fun createBotChatSession(linkedChatId: String, userIdea: String, brief: String, repo: String, branch: String)
        fun bumpBots()
    }

    var openPrRadar by mutableStateOf<List<OpenPullRequestWithChecks>>(emptyList())
        internal set
    var openPrRadarLoading by mutableStateOf(false)
        internal set
    var openPrRadarMessage by mutableStateOf("")
        internal set

    /** Reloads open PRs and their GitHub Actions check status for the active repo. */
    fun refresh() {
        val repo = host.repo().trim()
        val token = host.githubToken()
        if (repo.isBlank() || token.isBlank()) {
            openPrRadar = emptyList()
            openPrRadarLoading = false
            openPrRadarMessage = if (token.isBlank()) "GitHub token'ı Ayarlar'dan ekle." else "Aktif repo seçili değil."
            return
        }
        openPrRadarLoading = true
        scope.launch(Dispatchers.IO) {
            var next: List<OpenPullRequestWithChecks>? = null
            val message =
                try {
                    val list = host.listOpenPullRequests(repo)
                    next = list
                    if (list.isEmpty()) "Açık PR yok." else ""
                } catch (ce: CancellationException) {
                    withContext(Dispatchers.Main) { openPrRadarLoading = false }
                    throw ce
                } catch (t: Throwable) {
                    "PR radarı alınamadı: ${(t.message ?: "hata").take(160)}"
                }
            val published = next
            withContext(Dispatchers.Main) {
                if (published != null) openPrRadar = published
                openPrRadarMessage = message
                openPrRadarLoading = false
            }
        }
    }

    /**
     * Queues @kodcu on the PR head branch with the failing check summary.
     * Does not merge. allowAutoMerge stays false; the human opens the PR in GitHub.
     */
    fun dispatchKodcuCiFix(pr: OpenPullRequestWithChecks) {
        if (pr.ciStatus != PullRequestCiStatus.FAILURE) {
            openPrRadarMessage = "Yalnızca kırmızı CI için @kodcu kuyruğa alınır."
            return
        }
        val repo = host.repo().trim()
        if (repo.isBlank()) {
            openPrRadarMessage = "Aktif repo seçili değil."
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = CiRadarMission.queue(repo, pr, host.botProfileStore.all(), host.botQueueStore)
            val mission = result.mission
            if (result.dispatched && mission != null) {
                host.botMailbox.post(
                    toBotId = mission.botId,
                    fromBotId = "user",
                    body = "CI radarı: PR #${pr.number} ${pr.headBranch} · ${pr.failingChecks.joinToString(", ")}",
                    missionId = mission.missionId,
                )
                withContext(Dispatchers.Main) {
                    host.createBotChatSession(mission.linkedChatId, mission.userIdea, mission.userIdea, repo, mission.branchName)
                    host.bumpBots()
                    openPrRadarMessage = result.reason
                }
                host.botPool.kick()
            } else {
                withContext(Dispatchers.Main) { openPrRadarMessage = result.reason }
            }
        }
    }
}
