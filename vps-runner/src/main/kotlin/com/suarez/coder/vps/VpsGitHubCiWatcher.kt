package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * GitHub Actions check-run watchdog.
 *
 * Polls `GET /repos/{owner}/{repo}/commits/{sha}/check-runs` with a polite backoff
 * (15s, then 30s) and stops after 12 minutes per cycle. Aggregation is pure so tests
 * do not sleep or touch the network. `allowAutoMerge` is never set; this class only reads CI.
 */
class VpsGitHubCiWatcher(
    private val httpClient: OkHttpClient = Http.client,
    private val githubApiBase: String = "https://api.github.com",
    private val envProvider: (String) -> String? = System::getenv,
    private val commandRunner: VpsLocalTools.CommandRunner? = null,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxWaitMs: Long = MAX_WAIT_MS,
) {
    data class CheckRun(
        val id: Long,
        val name: String,
        val status: String,
        val conclusion: String,
        val summary: String,
        val detailsUrl: String = "",
    )

    enum class Verdict { PENDING, GREEN, RED }

    data class WatchResult(
        val status: String,
        val failingChecks: List<String>,
        val detail: String,
        val polls: Int,
    )

    suspend fun watch(
        repo: String,
        headSha: String,
        token: String,
        onStatus: (String) -> Unit = {},
    ): WatchResult {
        val cleanRepo = repo.trim()
        val sha = headSha.trim()
        val auth = token.trim()
        if (cleanRepo.isBlank() || sha.isBlank() || auth.isBlank()) {
            return WatchResult(STATUS_SKIPPED, emptyList(), "GitHub CI atlandı: repo, SHA veya token yok.", 0)
        }
        val started = clock()
        var polls = 0
        while (true) {
            if (clock() - started >= maxWaitMs) {
                return WatchResult(STATUS_TIMEOUT, emptyList(), "GitHub CI zaman aşımı (${maxWaitMs / 60_000L} dk).", polls)
            }
            val waitMs = delayForPoll(polls)
            val remaining = maxWaitMs - (clock() - started)
            if (remaining <= 0L) {
                return WatchResult(STATUS_TIMEOUT, emptyList(), "GitHub CI zaman aşımı (${maxWaitMs / 60_000L} dk).", polls)
            }
            sleeper(minOf(waitMs, remaining))
            if (clock() - started >= maxWaitMs) {
                return WatchResult(STATUS_TIMEOUT, emptyList(), "GitHub CI zaman aşımı (${maxWaitMs / 60_000L} dk).", polls)
            }
            polls++
            val fetched = fetchCheckRuns(cleanRepo, sha, auth)
            if (fetched.terminal != null) return fetched.terminal.copy(polls = polls)
            val runs = fetched.runs
            onStatus(STATUS_MESSAGE)
            when (aggregate(runs)) {
                Verdict.PENDING -> Unit
                Verdict.GREEN -> return WatchResult(STATUS_GREEN, emptyList(), "GitHub CI yeşil.", polls)
                Verdict.RED -> {
                    val failing = failingRuns(runs)
                    val names = failing.map { it.name.ifBlank { "check#${it.id}" } }
                    val annotations = fetchAnnotations(cleanRepo, auth, failing)
                    val ghLog = fetchFailedLogs(cleanRepo, failing)
                    val detail = renderFailureDetail(failing, annotations, ghLog)
                    return WatchResult(STATUS_FAILED, names, detail, polls)
                }
            }
        }
    }

    private data class Fetch(val runs: List<CheckRun>, val terminal: WatchResult?)

    private suspend fun fetchCheckRuns(repo: String, sha: String, token: String): Fetch {
        val url = "$githubApiBase/repos/$repo/commits/$sha/check-runs?per_page=100"
        val res = try {
            Http.execute(request(url, token), httpClient)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return Fetch(emptyList(), null)
        }
        if (res.code == 401 || res.code == 403) {
            return Fetch(
                emptyList(),
                WatchResult(STATUS_FAILED, emptyList(), "GitHub CI HTTP ${res.code}.", 0),
            )
        }
        if (res.code !in 200..299) return Fetch(emptyList(), null)
        return Fetch(parseCheckRuns(res.body), null)
    }

    private suspend fun fetchAnnotations(repo: String, token: String, failing: List<CheckRun>): String {
        val lines = ArrayList<String>()
        for (run in failing) {
            if (run.id <= 0L) continue
            val url = "$githubApiBase/repos/$repo/check-runs/${run.id}/annotations"
            val res = runCatching { Http.execute(request(url, token), httpClient) }.getOrNull() ?: continue
            if (res.code !in 200..299) continue
            val arr = runCatching { JSONArray(res.body) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val ann = arr.optJSONObject(i) ?: continue
                val path = ann.optString("path").trim()
                val message = ann.optString("message").trim().ifBlank { ann.optString("raw_details").trim() }
                if (path.isBlank() && message.isBlank()) continue
                lines += "- ${path.ifBlank { run.name }}: ${message.take(400)}"
            }
        }
        return lines.joinToString("\n").take(4_000)
    }

    private fun fetchFailedLogs(repo: String, failing: List<CheckRun>): String {
        val runner = commandRunner ?: return ""
        val token = envProvider("GITHUB_TOKEN")?.trim().orEmpty().ifBlank {
            envProvider("GH_TOKEN")?.trim().orEmpty()
        }
        if (token.isBlank()) return ""
        val probe = runCatching { runner.run(listOf("gh", "--version"), File(".")) }.getOrNull() ?: return ""
        if (probe.exitCode != 0) return ""
        val chunks = ArrayList<String>()
        val runIds = failing.mapNotNull { runIdFrom(it.detailsUrl) }.distinct()
        for (runId in runIds) {
            val log = runCatching {
                runner.run(listOf("gh", "run", "view", runId, "--repo", repo, "--log-failed"), File("."))
            }.getOrNull() ?: continue
            if (log.output.isNotBlank()) chunks += log.output
        }
        if (chunks.isEmpty()) return ""
        return capLog(chunks.joinToString("\n"))
    }

    private fun request(url: String, token: String): Request = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .get()
        .build()

    companion object {
        const val INITIAL_DELAY_MS = 15_000L
        const val INTERVAL_MS = 30_000L
        /** Uygulama testleri CI'da 12 dakikayı aşabiliyor; erken TIMEOUT yerine sonucu bekle. */
        const val MAX_WAIT_MS = 25L * 60L * 1000L
        const val LOG_CAP = 8_000
        const val STATUS_MESSAGE = "GitHub CI bekleniyor..."
        const val STATUS_GREEN = "GREEN"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_SKIPPED = "SKIPPED"
        const val STATUS_TIMEOUT = "TIMEOUT"

        private val SUCCESS = setOf("success", "skipped", "neutral")

        fun delayForPoll(index: Int): Long = if (index <= 0) INITIAL_DELAY_MS else INTERVAL_MS

        fun aggregate(runs: List<CheckRun>): Verdict {
            val current = currentRuns(runs)
            if (current.isEmpty()) return Verdict.PENDING
            if (current.any { !it.status.equals("completed", ignoreCase = true) }) return Verdict.PENDING
            val conclusions = current.map { it.conclusion.trim().lowercase() }
            if (conclusions.all { it in SUCCESS }) return Verdict.GREEN
            return Verdict.RED
        }

        fun failingRuns(runs: List<CheckRun>): List<CheckRun> = currentRuns(runs).filter {
            it.status.equals("completed", ignoreCase = true) &&
                it.conclusion.trim().lowercase() !in SUCCESS
        }

        /**
         * The check runs that give the verdict for this commit. A workflow run with a cancelled job was superseded
         * (for example by the run a PR's ready-for-review event starts), so none of its jobs count: its summary job
         * reports "failure" only because the jobs it needs were cancelled. Of the rest, only the newest run of each
         * check name counts. If every run was superseded the verdict stays PENDING until the new run reports.
         */
        fun currentRuns(runs: List<CheckRun>): List<CheckRun> {
            val supersededWorkflowRuns =
                runs
                    .filter { it.conclusion.trim().equals("cancelled", ignoreCase = true) }
                    .mapNotNull { runIdFrom(it.detailsUrl) }
                    .toSet()
            return runs
                .filterNot { run ->
                    val workflowRun = runIdFrom(run.detailsUrl)
                    if (workflowRun != null) {
                        workflowRun in supersededWorkflowRuns
                    } else {
                        run.conclusion.trim().equals("cancelled", ignoreCase = true)
                    }
                }.groupBy { it.name.ifBlank { "check#${it.id}" } }
                .values
                .map { sameName -> sameName.maxBy { it.id } }
        }

        fun parseCheckRuns(body: String): List<CheckRun> {
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr = obj.optJSONArray("check_runs") ?: return emptyList()
            val out = ArrayList<CheckRun>(arr.length())
            for (i in 0 until arr.length()) {
                val run = arr.optJSONObject(i) ?: continue
                val output = run.optJSONObject("output")
                val summary = output?.optString("summary").orEmpty().ifBlank {
                    output?.optString("title").orEmpty()
                }
                out += CheckRun(
                    id = run.optLong("id", 0L),
                    name = run.optString("name").trim(),
                    status = run.optString("status").trim(),
                    conclusion = run.optString("conclusion").trim(),
                    summary = summary.trim(),
                    detailsUrl = run.optString("details_url").trim(),
                )
            }
            return out
        }

        fun runIdFrom(detailsUrl: String): String? =
            Regex("""/actions/runs/(\d+)""").find(detailsUrl)?.groupValues?.getOrNull(1)

        fun capLog(text: String, maxChars: Int = LOG_CAP): String {
            val redacted = VpsLocalTools.redactShellOutput(text)
            if (redacted.length <= maxChars) return redacted
            return redacted.takeLast(maxChars)
        }

        fun renderFailureDetail(failing: List<CheckRun>, annotations: String, ghLog: String): String = buildString {
            val names = failing.map { it.name.ifBlank { "check#${it.id}" } }
            append("Failing checks: ")
            append(names.joinToString(", ").ifBlank { "(isim yok)" })
            for (run in failing) {
                if (run.summary.isBlank()) continue
                append("\n")
                append(run.name.ifBlank { "check" })
                append(": ")
                append(run.summary.take(1_500))
            }
            if (annotations.isNotBlank()) {
                append("\nannotations:\n")
                append(annotations.take(4_000))
            }
            if (ghLog.isNotBlank()) {
                append("\ngh run view --log-failed:\n")
                append(ghLog)
            }
        }.trim()

        fun ciRepairFeedback(detail: String, repair: Int, maxCycles: Int): String =
            "GITHUB CI KIRMIZI ($repair/$maxCycles):\n${detail.take(8_000)}\n" +
                "Yerel testleri düzelt, run_gradle ile doğrula. allowAutoMerge=false. main dalına force-push yasak."

        fun npuSavingsLine(hints: JSONObject?): String {
            if (hints == null || hints.length() == 0) return "NPU tasarrufu: yok"
            val files = hints.optJSONArray("topFiles")?.length() ?: 0
            val latency = hints.optLong("latencyMs", 0L)
            val backend = hints.optString("npuBackend").trim().ifBlank { "EmbeddingGemma 2" }
            if (files == 0 && latency == 0L && hints.optString("semanticCapsule").isBlank()) {
                return "NPU tasarrufu: yok"
            }
            return "NPU tasarrufu: $backend · $files dosya ön-tarandı · $latency ms"
        }

        const val DELIVERED_HEADER = "Teslimat tamamlandı"
        const val EMPTY_DELIVERY_HEADER = "Teslimat yok — değişiklik yapılmadı, PR açılmadı"

        fun renderDeliverySummary(
            prUrl: String?,
            branch: String,
            headSha: String,
            ciStatus: String,
            localTest: String,
            diffStat: String,
            securityGate: String,
            npuSavings: String,
            telemetry: String,
            failingChecks: List<String>,
            stopNote: String,
        ): String = buildString {
            // An empty delivery (no commit, no PR) must not read as "done": the user took that as success.
            val delivered = !prUrl.isNullOrBlank() && prUrl != "null" || headSha.isNotBlank()
            appendLine(if (delivered) DELIVERED_HEADER else EMPTY_DELIVERY_HEADER)
            append("PR: ").appendLine(prUrl?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: "yok")
            append("Dal: ").appendLine(branch.ifBlank { "yok" })
            append("Commit: ").appendLine(headSha.ifBlank { "yok" })
            append("GitHub CI: ").appendLine(ciStatus.ifBlank { STATUS_SKIPPED })
            if (failingChecks.isNotEmpty()) {
                append("Kırmızı kontroller: ").appendLine(failingChecks.joinToString(", "))
            }
            append("Test: ").appendLine(localTest.ifBlank { "yok" })
            val changedFiles = diffStat.trim().ifBlank { "yok" }
            appendLine("Dosyalar:")
            appendLine(changedFiles.take(2_000))
            val gateLine = securityGate.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.take(4)
                .joinToString(" · ").take(240)
            append("Güvenlik: ").appendLine(gateLine.ifBlank { "yok" })
            appendLine(npuSavings.ifBlank { "NPU tasarrufu: yok" })
            if (stopNote.isNotBlank()) append("Not: ").appendLine(stopNote.take(500))
            if (telemetry.isNotBlank()) append(telemetry)
        }.trimEnd()
    }
}
