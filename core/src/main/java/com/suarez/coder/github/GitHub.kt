package com.suarez.coder.github

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Read-only snapshot of one open pull request plus its combined GitHub Actions / commit status.
 * [allowAutoMerge] is not a field: this type never merges.
 */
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

enum class PullRequestCiStatus {
    SUCCESS,
    FAILURE,
    PENDING,
    UNKNOWN,
}

/** Raw check-runs and combined-status bodies for one commit. Either side may be missing. */
data class CiCheckPayload(
    val checkRunsJson: String? = null,
    val statusJson: String? = null,
)

/** Result of one authenticated GitHub REST request. Bodies may be empty (for example HTTP 204). */
data class GitHubApiResponse(val statusCode: Int, val body: String = "")

/**
 * Lightweight read-only GitHub helper. [fetch] returns the response body of an authenticated GET.
 * Parsing is deterministic and has no merge, write, or token side effects.
 */
class GitHub(
    private val fetch: suspend (path: String) -> String,
) {
    /** Optional write/status-aware transport. Read-only users can keep using [fetch] alone. */
    var apiRequest: (suspend (method: String, path: String, body: String?) -> GitHubApiResponse)? = null

    private suspend fun requestApi(method: String, path: String, body: String? = null): GitHubApiResponse {
        apiRequest?.let { return it(method, path, body) }
        if (method.equals("GET", ignoreCase = true)) {
            return try {
                GitHubApiResponse(200, fetch(path))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                GitHubApiResponse(500, e.message.orEmpty())
            }
        }
        return GitHubApiResponse(501, "GitHub write transport is not configured")
    }

    /** Ask GitHub to synchronize a PR branch server-side; no VPS checkout or local rebase is required. */
    suspend fun updatePullRequestBranch(repo: String, prNumber: Int) {
        require(prNumber > 0) { "PR numarası pozitif olmalı" }
        val path = "/repos/${encodeRepo(repo)}/pulls/$prNumber/update-branch"
        val response = requestApi("PUT", path)
        if (response.statusCode !in 200..299) {
            throw IllegalStateException("GitHub update-branch HTTP ${response.statusCode}: ${redactSecrets(response.body).take(500)}")
        }
    }

    /** Dispatch the reusable verifier. A 404 means the repo has no such workflow; callers can watch repo CI instead. */
    suspend fun triggerWorkflowDispatch(repo: String, workflowFile: String, ref: String): Boolean {
        require(workflowFile.isNotBlank()) { "Workflow dosyası boş olamaz" }
        require(ref.isNotBlank()) { "Workflow ref boş olamaz" }
        val repoPath = encodeRepo(repo)
        val workflowPath = encode(workflowFile.trim('/'))
        val response = requestApi(
            "POST",
            "/repos/$repoPath/actions/workflows/$workflowPath/dispatches",
            JSONObject().put("ref", ref).put("inputs", JSONObject().put("branch", ref)).toString(),
        )
        if (response.statusCode == 404) return false
        if (response.statusCode !in 200..299) {
            throw IllegalStateException("GitHub workflow_dispatch HTTP ${response.statusCode}: ${redactSecrets(response.body).take(500)}")
        }
        return true
    }

    /**
     * Compact failure context from Checks annotations and failed Actions job steps. Secrets are redacted and
     * the final payload is capped at [MAX_FAILURE_SUMMARY_CHARS] so it can be fed back into a repair prompt.
     */
    suspend fun getFailingCheckLogsSummary(repo: String, headSha: String): String {
        require(headSha.isNotBlank()) { "headSha boş olamaz" }
        val repoPath = encodeRepo(repo)
        val out = StringBuilder()
        fun add(line: String) {
            if (line.isBlank() || out.length >= MAX_FAILURE_SUMMARY_CHARS * 2) return
            out.append(line.trim()).append('\n')
        }
        val checksResponse = requestApi("GET", "/repos/$repoPath/commits/${encode(headSha)}/check-runs?per_page=100")
        if (checksResponse.statusCode in 200..299) {
            val runs = runCatching { JSONObject(checksResponse.body).optJSONArray("check_runs") }.getOrNull()
            if (runs != null) for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val conclusion = run.optString("conclusion").lowercase()
                if (run.optString("status") != "completed" || conclusion in SUCCESS_CONCLUSIONS) continue
                val name = run.optString("name").ifBlank { "check" }
                add("Check failed: $name (conclusion=$conclusion)")
                run.optJSONObject("output")?.optString("summary")?.takeIf { it.isNotBlank() && it != "null" }
                    ?.let { add(it) }
                val checkId = run.optLong("id")
                if (checkId > 0L) {
                    val annotations = requestApi("GET", "/repos/$repoPath/check-runs/$checkId/annotations?per_page=100")
                    if (annotations.statusCode in 200..299) {
                        val rows = runCatching { JSONArray(annotations.body) }.getOrNull()
                        if (rows != null) for (j in 0 until rows.length()) {
                            val annotation = rows.optJSONObject(j) ?: continue
                            val location = listOf(annotation.optString("path"), annotation.optString("start_line").takeIf { it != "0" })
                                .filterNotNull().filter { it.isNotBlank() }.joinToString(":")
                            add("${annotation.optString("annotation_level")} ${location}: ${annotation.optString("message")}")
                        }
                    }
                }
            }
        } else {
            add("Check-runs unavailable (HTTP ${checksResponse.statusCode}).")
        }

        val actionsResponse = requestApi("GET", "/repos/$repoPath/actions/runs?head_sha=${encode(headSha)}&per_page=20")
        if (actionsResponse.statusCode in 200..299) {
            val workflowRuns = runCatching { JSONObject(actionsResponse.body).optJSONArray("workflow_runs") }.getOrNull()
            if (workflowRuns != null) for (i in 0 until workflowRuns.length()) {
                val workflow = workflowRuns.optJSONObject(i) ?: continue
                val conclusion = workflow.optString("conclusion").lowercase()
                if (workflow.optString("status") != "completed" || conclusion in SUCCESS_CONCLUSIONS) continue
                val runId = workflow.optLong("id")
                add("Workflow failed: ${workflow.optString("name")} (run=$runId, conclusion=$conclusion)")
                if (runId <= 0L) continue
                val jobsResponse = requestApi("GET", "/repos/$repoPath/actions/runs/$runId/jobs?per_page=50")
                if (jobsResponse.statusCode !in 200..299) continue
                val jobs = runCatching { JSONObject(jobsResponse.body).optJSONArray("jobs") }.getOrNull() ?: continue
                for (j in 0 until jobs.length()) {
                    val job = jobs.optJSONObject(j) ?: continue
                    val jobConclusion = job.optString("conclusion").lowercase()
                    if (jobConclusion.isNotBlank() && jobConclusion in SUCCESS_CONCLUSIONS) continue
                    add("Failed job: ${job.optString("name")} (conclusion=$jobConclusion)")
                    val steps = job.optJSONArray("steps") ?: continue
                    for (k in 0 until steps.length()) {
                        val step = steps.optJSONObject(k) ?: continue
                        val stepConclusion = step.optString("conclusion").lowercase()
                        if (stepConclusion.isBlank() || stepConclusion in SUCCESS_CONCLUSIONS) continue
                        add("Failed step: ${step.optString("name")} (conclusion=$stepConclusion)")
                    }
                }
            }
        }
        val summary = redactSecrets(out.toString()).trim()
        return summary.take(MAX_FAILURE_SUMMARY_CHARS).ifBlank {
            "GitHub Actions reported a failure for ${headSha.take(12)}, but no check annotation or failed job-step summary was available."
        }
    }

    /**
     * Open pull requests on [repo] (`owner/name`), newest-updated first, at most [limit] (default 8).
     * Each row carries combined CI status and the names of failing checks.
     */
    suspend fun listOpenPullRequestsWithChecks(repo: String, limit: Int = 8): List<OpenPullRequestWithChecks> {
        val repoPath = encodeRepo(repo)
        val capped = limit.coerceIn(1, 50)
        val pullsJson = fetch("/repos/$repoPath/pulls?state=open&per_page=$capped&sort=updated&direction=desc")
        val shas = headShas(pullsJson, capped)
        val payloads = LinkedHashMap<String, CiCheckPayload>()
        for (sha in shas) {
            if (payloads.containsKey(sha)) continue
            val checks = readOrNull("/repos/$repoPath/commits/$sha/check-runs?per_page=100")
            val status = readOrNull("/repos/$repoPath/commits/$sha/status")
            payloads[sha] = CiCheckPayload(checkRunsJson = checks, statusJson = status)
        }
        return parseOpenPullRequestsWithChecks(pullsJson, payloads, capped)
    }

    private suspend fun readOrNull(path: String): String? = try {
        fetch(path)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val MAX_FAILURE_SUMMARY_CHARS = 6_000
        private val SUCCESS_CONCLUSIONS = setOf("success", "neutral", "skipped")
        private val SECRET_TOKEN = Regex("(?i)\\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{20,}|AKIA[A-Z0-9]{16})\\b")
        private val BEARER_SECRET = Regex("(?i)(authorization\\s*[:=]\\s*bearer\\s+|bearer\\s+)[^\\s,;]+")
        private val ASSIGNED_SECRET = Regex("(?i)((?:api[_-]?key|access[_-]?token|token|secret|password|client[_-]?secret)\\s*[:=]\\s*)[^\\s,;]+")

        fun redactSecrets(text: String): String = com.suarez.coder.security.SecretDetector.mask(text).replace("***REDACTED***", "[REDACTED]")
            .replace(SECRET_TOKEN, "[REDACTED]")
            .replace(BEARER_SECRET) { "${it.groupValues[1]}[REDACTED]" }
            .replace(ASSIGNED_SECRET) { "${it.groupValues[1]}[REDACTED]" }

        fun parseOpenPullRequestsWithChecks(
            pullsJson: String,
            checksBySha: Map<String, CiCheckPayload> = emptyMap(),
            limit: Int = 8,
        ): List<OpenPullRequestWithChecks> {
            val capped = limit.coerceIn(0, 50)
            if (capped == 0) return emptyList()
            val arr = runCatching { JSONArray(pullsJson) }.getOrNull() ?: return emptyList()
            val out = ArrayList<OpenPullRequestWithChecks>(minOf(arr.length(), capped))
            for (i in 0 until arr.length()) {
                if (out.size >= capped) break
                val o = arr.optJSONObject(i) ?: continue
                val state = o.optString("state")
                if (state.isNotBlank() && !state.equals("open", ignoreCase = true)) continue
                val number = o.optInt("number", 0)
                if (number <= 0) continue
                val head = o.optJSONObject("head")
                val sha = head?.optString("sha").orEmpty()
                val (status, failing) = parseCiStatus(checksBySha[sha] ?: CiCheckPayload())
                out.add(
                    OpenPullRequestWithChecks(
                        number = number,
                        title = o.optString("title").ifBlank { "(başlıksız)" },
                        headBranch = head?.optString("ref").orEmpty(),
                        draft = o.optBoolean("draft", false),
                        htmlUrl = o.optString("html_url"),
                        ciStatus = status,
                        failingChecks = failing,
                        headSha = sha,
                    ),
                )
            }
            return out
        }

        fun parseCiStatus(payload: CiCheckPayload): Pair<PullRequestCiStatus, List<String>> {
            val signals = ArrayList<Signal>()
            val failing = ArrayList<String>()
            parseCheckRuns(payload.checkRunsJson, signals, failing)
            parseCombinedStatus(payload.statusJson, signals, failing)
            val status = when {
                signals.isEmpty() -> PullRequestCiStatus.UNKNOWN
                signals.any { it == Signal.FAILURE } -> PullRequestCiStatus.FAILURE
                signals.any { it == Signal.PENDING } -> PullRequestCiStatus.PENDING
                else -> PullRequestCiStatus.SUCCESS
            }
            val names = if (status == PullRequestCiStatus.FAILURE) distinctKeep(failing) else emptyList()
            return status to names
        }

        private fun parseCheckRuns(json: String?, signals: MutableList<Signal>, failing: MutableList<String>) {
            if (json.isNullOrBlank()) return
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return
            val runs = root.optJSONArray("check_runs") ?: return
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val name = run.optString("name").ifBlank { "check" }
                val conclusion = nullableString(run, "conclusion")
                val runStatus = run.optString("status")
                when (classify(runStatus, conclusion)) {
                    Signal.FAILURE -> {
                        signals.add(Signal.FAILURE)
                        failing.add(name)
                    }
                    Signal.PENDING -> signals.add(Signal.PENDING)
                    Signal.SUCCESS -> signals.add(Signal.SUCCESS)
                    null -> Unit
                }
            }
        }

        private fun parseCombinedStatus(json: String?, signals: MutableList<Signal>, failing: MutableList<String>) {
            if (json.isNullOrBlank()) return
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return
            val statuses = root.optJSONArray("statuses")
            if (statuses != null && statuses.length() > 0) {
                for (i in 0 until statuses.length()) {
                    val row = statuses.optJSONObject(i) ?: continue
                    val name = row.optString("context").ifBlank { "status" }
                    when (classify(row.optString("state"), null)) {
                        Signal.FAILURE -> {
                            signals.add(Signal.FAILURE)
                            failing.add(name)
                        }
                        Signal.PENDING -> signals.add(Signal.PENDING)
                        Signal.SUCCESS -> signals.add(Signal.SUCCESS)
                        null -> Unit
                    }
                }
                return
            }
            when (classify(root.optString("state"), null)) {
                Signal.FAILURE -> {
                    signals.add(Signal.FAILURE)
                    failing.add("combined")
                }
                Signal.PENDING -> signals.add(Signal.PENDING)
                Signal.SUCCESS -> signals.add(Signal.SUCCESS)
                null -> Unit
            }
        }

        private fun classify(status: String, conclusion: String?): Signal? {
            val done = conclusion?.trim()?.lowercase().orEmpty()
            if (done.isNotBlank()) {
                return when (done) {
                    "success", "neutral", "skipped" -> Signal.SUCCESS
                    "failure", "cancelled", "timed_out", "action_required", "startup_failure", "error" -> Signal.FAILURE
                    "stale" -> Signal.PENDING
                    else -> Signal.PENDING
                }
            }
            return when (status.trim().lowercase()) {
                "success" -> Signal.SUCCESS
                "failure", "error" -> Signal.FAILURE
                "pending", "queued", "in_progress", "waiting", "requested" -> Signal.PENDING
                else -> null
            }
        }

        private fun nullableString(o: JSONObject, key: String): String? {
            if (!o.has(key) || o.isNull(key)) return null
            val v = o.optString(key)
            return v.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        }

        private fun distinctKeep(names: List<String>): List<String> {
            val seen = LinkedHashSet<String>()
            for (name in names) {
                val clean = name.trim()
                if (clean.isNotEmpty()) seen.add(clean)
            }
            return seen.toList()
        }

        private fun headShas(pullsJson: String, limit: Int): List<String> {
            val arr = runCatching { JSONArray(pullsJson) }.getOrNull() ?: return emptyList()
            val out = LinkedHashSet<String>()
            val n = minOf(arr.length(), limit)
            for (i in 0 until n) {
                val sha = arr.optJSONObject(i)?.optJSONObject("head")?.optString("sha").orEmpty()
                if (sha.isNotBlank()) out.add(sha)
            }
            return out.toList()
        }

        private fun encodeRepo(repo: String): String {
            val parts = repo.trim().split('/').filter { it.isNotBlank() }
            require(parts.size == 2) { "repo owner/name olmalı" }
            return parts.joinToString("/") { encode(it) }
        }

        private fun encode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

        private enum class Signal { SUCCESS, FAILURE, PENDING }
    }
}
