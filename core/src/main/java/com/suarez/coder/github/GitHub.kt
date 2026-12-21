package com.suarez.coder.github

import org.json.JSONArray
import org.json.JSONObject

/** Açık bir PR ve onun head commit'indeki GitHub Actions / commit status özeti. */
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

/** Bir head SHA için ham check-runs ve combined-status yanıtları. */
data class CiCheckPayload(
    val checkRunsJson: String? = null,
    val statusJson: String? = null,
)

/**
 * Saf JVM, yalnızca okuma yapan GitHub yardımcıları. Ağ katmanı [fetch] ile enjekte edilir
 * (yol: `/repos/...`, dönüş: yanıt gövdesi). Hiçbir yazma/birleştirme çağrısı yapılmaz.
 */
class GitHub(
    private val fetch: suspend (path: String) -> String,
) {
    /**
     * Açık PR'ları (en fazla [limit]) ve her birinin head commit'indeki CI durumunu listeler.
     * PR yoksa check çağrısı yapılmaz. Check-run yoksa eski commit status API'sine düşülür.
     */
    suspend fun listOpenPullRequestsWithChecks(repo: String, limit: Int = 8): List<OpenPullRequestWithChecks> {
        val cleanRepo = repo.trim().trim('/')
        if (!cleanRepo.contains('/')) return emptyList()
        val cap = limit.coerceIn(1, 100)
        val pullsJson = runCatching {
            fetch("/repos/$cleanRepo/pulls?state=open&sort=updated&direction=desc&per_page=$cap")
        }.getOrElse { return emptyList() }
        val bare = parseOpenPullRequestsWithChecks(pullsJson, emptyMap(), cap)
        if (bare.isEmpty()) return emptyList()

        val checks = LinkedHashMap<String, CiCheckPayload>()
        for (sha in bare.map { it.headSha }.filter { it.isNotBlank() }.distinct()) {
            val runs = runCatching { fetch("/repos/$cleanRepo/commits/$sha/check-runs?per_page=100") }.getOrNull()
            val status = if (runs == null || checkRunsOf(runs).isEmpty()) {
                runCatching { fetch("/repos/$cleanRepo/commits/$sha/status") }.getOrNull()
            } else {
                null
            }
            checks[sha] = CiCheckPayload(checkRunsJson = runs, statusJson = status)
        }
        return parseOpenPullRequestsWithChecks(pullsJson, checks, cap)
    }

    companion object {
        private val FAILING_CONCLUSIONS = setOf("failure", "timed_out", "cancelled", "action_required", "startup_failure", "stale")
        private val PASSING_CONCLUSIONS = setOf("success", "neutral", "skipped")

        fun parseOpenPullRequestsWithChecks(
            pullsJson: String,
            checksBySha: Map<String, CiCheckPayload> = emptyMap(),
            limit: Int = 8,
        ): List<OpenPullRequestWithChecks> {
            val arr = runCatching { JSONArray(pullsJson.trim()) }.getOrNull() ?: return emptyList()
            val out = ArrayList<OpenPullRequestWithChecks>()
            for (i in 0 until arr.length()) {
                if (out.size >= limit.coerceAtLeast(0)) break
                val o = arr.optJSONObject(i) ?: continue
                val state = o.optString("state", "open")
                if (!state.equals("open", ignoreCase = true)) continue
                val number = o.optInt("number", -1)
                if (number <= 0) continue
                val head = o.optJSONObject("head")
                val sha = head?.optString("sha", "").orEmpty()
                val (status, failing) = summarize(checksBySha[sha])
                out += OpenPullRequestWithChecks(
                    number = number,
                    title = o.optString("title", ""),
                    headBranch = head?.optString("ref", "").orEmpty(),
                    draft = o.optBoolean("draft", false),
                    htmlUrl = o.optString("html_url", ""),
                    ciStatus = status,
                    failingChecks = failing,
                    headSha = sha,
                )
            }
            return out
        }

        private fun checkRunsOf(json: String?): List<JSONObject> {
            if (json.isNullOrBlank()) return emptyList()
            val trimmed = json.trim()
            val arr = runCatching {
                if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).optJSONArray("check_runs")
            }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }

        private fun summarize(payload: CiCheckPayload?): Pair<PullRequestCiStatus, List<String>> {
            if (payload == null) return PullRequestCiStatus.UNKNOWN to emptyList()
            val failing = LinkedHashSet<String>()
            var pending = false
            var passed = false

            for (run in checkRunsOf(payload.checkRunsJson)) {
                val name = run.optString("name", "").ifBlank { "check" }
                val status = run.optString("status", "").lowercase()
                val conclusion = if (run.isNull("conclusion")) "" else run.optString("conclusion", "").lowercase()
                when {
                    status.isNotEmpty() && status != "completed" -> pending = true
                    conclusion in FAILING_CONCLUSIONS -> failing += name
                    conclusion in PASSING_CONCLUSIONS -> passed = true
                    conclusion.isEmpty() -> pending = true
                }
            }

            payload.statusJson?.takeIf { it.isNotBlank() }?.let { raw ->
                val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return@let
                val statuses = obj.optJSONArray("statuses") ?: JSONArray()
                for (i in 0 until statuses.length()) {
                    val s = statuses.optJSONObject(i) ?: continue
                    val ctx = s.optString("context", "").ifBlank { "status" }
                    when (s.optString("state", "").lowercase()) {
                        "failure", "error" -> failing += ctx
                        "pending" -> pending = true
                        "success" -> passed = true
                    }
                }
                if (statuses.length() == 0) {
                    when (obj.optString("state", "").lowercase()) {
                        "failure", "error" -> failing += "status"
                        "success" -> passed = true
                    }
                }
            }

            val status = when {
                failing.isNotEmpty() -> PullRequestCiStatus.FAILURE
                pending -> PullRequestCiStatus.PENDING
                passed -> PullRequestCiStatus.SUCCESS
                else -> PullRequestCiStatus.UNKNOWN
            }
            return status to failing.sorted()
        }
    }
}
