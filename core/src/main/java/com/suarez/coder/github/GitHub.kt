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

/**
 * Lightweight read-only GitHub helper. [fetch] returns the response body of an authenticated GET.
 * Parsing is deterministic and has no merge, write, or token side effects.
 */
class GitHub(
    private val fetch: suspend (path: String) -> String,
) {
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
