package com.suarez.coder.github

import org.json.JSONArray
import org.json.JSONObject

/** One open pull request plus the aggregated GitHub Actions / commit-status verdict of its head commit. */
data class OpenPullRequestWithChecks(
    val number: Int,
    val title: String,
    val headBranch: String,
    val draft: Boolean,
    val htmlUrl: String,
    val ciStatus: PullRequestCiStatus,
    val failingChecks: List<String>,
    val headSha: String = "",
)

enum class PullRequestCiStatus { SUCCESS, FAILURE, PENDING, UNKNOWN }

/** Raw bodies of `/commits/{sha}/check-runs` and `/commits/{sha}/status` for one head commit. */
data class CiCheckPayload(
    val checkRunsJson: String? = null,
    val statusJson: String? = null,
)

/**
 * Pure JVM, read-only GitHub client for the open-PR / CI radar. Transport is injected as [fetch]
 * (GET path relative to api.github.com → body) so it is trivially testable and owns no token logic.
 * This class never merges anything: merges stay manual (allowAutoMerge=false), the UI only links out.
 */
class GitHub(
    private val fetch: suspend (path: String) -> String,
) {

    suspend fun listOpenPullRequestsWithChecks(repo: String, limit: Int = 8): List<OpenPullRequestWithChecks> {
        val perPage = limit.coerceIn(1, 100)
        val pulls = parseOpenPulls(fetch("/repos/$repo/pulls?state=open&per_page=$perPage")).take(limit)
        if (pulls.isEmpty()) return emptyList()
        return pulls.map { pr ->
            if (pr.headSha.isBlank()) return@map pr
            val checkRuns = runCatching { fetch("/repos/$repo/commits/${pr.headSha}/check-runs?per_page=100") }.getOrNull()
            val status = runCatching { fetch("/repos/$repo/commits/${pr.headSha}/status") }.getOrNull()
            val (ci, failing) = parseCiStatus(CiCheckPayload(checkRuns, status))
            pr.copy(ciStatus = ci, failingChecks = failing)
        }
    }

    companion object {
        private val FAILED_CONCLUSIONS = setOf("failure", "timed_out", "cancelled", "action_required", "startup_failure", "stale")

        /** Parses `/pulls?state=open`; CI fields are left UNKNOWN until checks are fetched. */
        fun parseOpenPulls(body: String): List<OpenPullRequestWithChecks> = runCatching {
            val arr = JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                if (o.optString("state", "open") != "open") return@mapNotNull null
                val head = o.optJSONObject("head")
                OpenPullRequestWithChecks(
                    number = o.optInt("number"),
                    title = o.optString("title"),
                    headBranch = head?.optString("ref").orEmpty(),
                    draft = o.optBoolean("draft", false),
                    htmlUrl = o.optString("html_url"),
                    ciStatus = PullRequestCiStatus.UNKNOWN,
                    failingChecks = emptyList(),
                    headSha = head?.optString("sha").orEmpty(),
                )
            }
        }.getOrDefault(emptyList())

        /** Aggregates check runs and legacy commit statuses: any failure wins, then pending, then success. */
        fun parseCiStatus(payload: CiCheckPayload): Pair<PullRequestCiStatus, List<String>> {
            val failing = LinkedHashSet<String>()
            var pending = false
            var success = false

            payload.checkRunsJson?.let { body ->
                runCatching {
                    val runs = JSONObject(body).optJSONArray("check_runs") ?: JSONArray()
                    for (i in 0 until runs.length()) {
                        val r = runs.optJSONObject(i) ?: continue
                        val name = r.optString("name", "check")
                        val status = r.optString("status")
                        val conclusion = if (r.isNull("conclusion")) "" else r.optString("conclusion")
                        when {
                            status != "completed" -> pending = true
                            conclusion in FAILED_CONCLUSIONS -> failing += name
                            else -> success = true // success / neutral / skipped
                        }
                    }
                }
            }
            payload.statusJson?.let { body ->
                runCatching {
                    val statuses = JSONObject(body).optJSONArray("statuses") ?: JSONArray()
                    for (i in 0 until statuses.length()) {
                        val s = statuses.optJSONObject(i) ?: continue
                        when (s.optString("state")) {
                            "failure", "error" -> failing += s.optString("context", "status")
                            "pending" -> pending = true
                            "success" -> success = true
                        }
                    }
                }
            }
            val status = when {
                failing.isNotEmpty() -> PullRequestCiStatus.FAILURE
                pending -> PullRequestCiStatus.PENDING
                success -> PullRequestCiStatus.SUCCESS
                else -> PullRequestCiStatus.UNKNOWN
            }
            return status to failing.toList()
        }

        /** Mission prompt for @kodcu to repair CI on the failing head branch; never merges. */
        fun kodcuFixPrompt(repo: String, pr: OpenPullRequestWithChecks): String = buildString {
            append("@kodcu $repo PR #${pr.number} (${pr.title}) CI kırık. ")
            append("Head dalı `${pr.headBranch}` üzerinde çalış")
            if (pr.failingChecks.isNotEmpty()) append("; başarısız kontroller: ${pr.failingChecks.joinToString(", ")}")
            append(". Düzeltmeyi aynı dala commit et. Asla merge etme (allowAutoMerge=false); merge kullanıcı tarafından GitHub'da elle yapılır.")
        }
    }
}
