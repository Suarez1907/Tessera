package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Does the VPS's own verification catch what GitHub CI catches? Every job that waited for CI records one line:
 * local verification passed or not, and the CI verdict of the first push. A repository is *trusted* once its last
 * [TRUST_WINDOW] measurements all agree (local green, CI green); then jobs stop blocking on CI and CI is followed in
 * the background. One disagreement (local green, CI red) makes it untrusted again. Every [AUDIT_EVERY]th trusted job
 * still waits, so the measurement never stops.
 */
class CiParityLedger(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Mode { SHADOW, TRUSTED }

    data class Entry(
        val repo: String,
        val pr: Int,
        val sha: String,
        /** WAITED: the job blocked on CI; BACKGROUND: CI was followed after the job ended. */
        val mode: String,
        val localPassed: Boolean,
        /** GREEN, FAILED, or UNMEASURED (PR closed / no CI ran / follow-up gave up). */
        val ci: String,
        val failingChecks: List<String> = emptyList(),
        val ts: Long = 0L,
    ) {
        val measured: Boolean get() = ci == VpsGitHubCiWatcher.STATUS_GREEN || ci == VpsGitHubCiWatcher.STATUS_FAILED

        /** Local said green, CI said red: the case this ledger exists to catch. */
        val missedByLocal: Boolean get() = localPassed && ci == VpsGitHubCiWatcher.STATUS_FAILED

        fun toJson(): JSONObject =
            JSONObject()
                .put("repo", repo)
                .put("pr", pr)
                .put("sha", sha)
                .put("mode", mode)
                .put("localPassed", localPassed)
                .put("ci", ci)
                .put("failingChecks", JSONArray(failingChecks))
                .put("ts", ts)

        companion object {
            fun fromJson(o: JSONObject): Entry =
                Entry(
                    repo = o.optString("repo"),
                    pr = o.optInt("pr"),
                    sha = o.optString("sha"),
                    mode = o.optString("mode"),
                    localPassed = o.optBoolean("localPassed"),
                    ci = o.optString("ci"),
                    failingChecks =
                        o.optJSONArray("failingChecks")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
                    ts = o.optLong("ts"),
                )
        }
    }

    private val lock = Any()

    fun record(entry: Entry) {
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                file.appendText(entry.copy(ts = if (entry.ts > 0) entry.ts else clock()).toJson().toString() + "\n")
            }
        }
    }

    fun entries(repo: String? = null): List<Entry> =
        synchronized(lock) {
            if (!file.isFile) return emptyList()
            file
                .readLines()
                .mapNotNull { line -> runCatching { Entry.fromJson(JSONObject(line)) }.getOrNull() }
                .filter { repo == null || it.repo.equals(repo, ignoreCase = true) }
        }

    /** The mode for the next job of [repo]. */
    fun modeFor(repo: String): Mode {
        val all = entries(repo)
        val measured = all.filter { it.measured && it.localPassed }
        val window = measured.takeLast(TRUST_WINDOW)
        if (window.size < TRUST_WINDOW || window.any { it.missedByLocal }) return Mode.SHADOW
        // Audit: after AUDIT_EVERY - 1 background jobs, the next one waits again and is measured on the spot.
        val sinceLastWait = all.takeLastWhile { it.mode != MODE_WAITED }.size
        return if (sinceLastWait >= AUDIT_EVERY - 1) Mode.SHADOW else Mode.TRUSTED
    }

    /** Background repair jobs already started for this PR. */
    fun repairsFor(
        repo: String,
        pr: Int,
    ): Int = entries(repo).count { it.pr == pr && it.mode == MODE_REPAIR }

    fun summary(): JSONObject {
        val all = entries()
        val repos = JSONArray()
        all.groupBy { it.repo.lowercase() }.forEach { (_, list) ->
            val repo = list.first().repo
            val measured = list.filter { it.measured && it.localPassed }
            repos.put(
                JSONObject()
                    .put("repo", repo)
                    .put("mode", modeFor(repo).name)
                    .put("measured", measured.size)
                    .put("agreed", measured.count { !it.missedByLocal })
                    .put("missedByLocal", measured.count { it.missedByLocal })
                    .put("unmeasured", list.count { !it.measured && it.mode != MODE_REPAIR })
                    .put("backgroundRepairs", list.count { it.mode == MODE_REPAIR })
                    .put("last", JSONArray(list.takeLast(10).map { it.toJson() })),
            )
        }
        return JSONObject()
            .put("trustWindow", TRUST_WINDOW)
            .put("auditEvery", AUDIT_EVERY)
            .put("repos", repos)
    }

    companion object {
        const val TRUST_WINDOW = 5
        const val AUDIT_EVERY = 10
        const val MODE_WAITED = "WAITED"
        const val MODE_BACKGROUND = "BACKGROUND"
        const val MODE_REPAIR = "REPAIR"
        const val UNMEASURED = "UNMEASURED"

        /** PR body marker: workflows may skip their heavy jobs while such a PR is a draft (they run on ready_for_review). */
        const val LOCAL_VERIFIED_MARKER = "<!-- tessera:local-verified -->"
    }
}

/**
 * Follows CI of a delivered draft PR after its job has ended. The heavy workflows of a trusted repository run when
 * the PR is marked ready for review, so this waits up to [maxFollowMs] for a non-draft PR whose latest check runs
 * all finished. A red result is recorded (making the repository untrusted) and, up to [MAX_BACKGROUND_REPAIRS]
 * times per PR, starts a repair job on the same branch through [submitRepair].
 */
class CiFollowUp(
    private val ledger: CiParityLedger,
    private val httpClient: OkHttpClient = Http.client,
    private val githubApiBase: String = "https://api.github.com",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxFollowMs: Long = MAX_FOLLOW_MS,
) {
    /** Set by the HTTP server: starts a job from a spec, returns its id or null. */
    @Volatile
    var submitRepair: ((VpsJobSpec) -> String?)? = null

    data class Outcome(
        val ci: String,
        val failingChecks: List<String>,
        val detail: String,
    )

    fun follow(
        spec: VpsJobSpec,
        pr: Int,
        sha: String,
        token: String,
    ) {
        // The job's spec is wiped when the job ends: the follow-up keeps its own copy.
        val kept = deepCopy(spec)
        scope.launch {
            val outcome = runCatching { await(spec.repo, pr, sha, token) }.getOrElse { Outcome(CiParityLedger.UNMEASURED, emptyList(), "") }
            ledger.record(
                CiParityLedger.Entry(
                    repo = spec.repo,
                    pr = pr,
                    sha = sha,
                    mode = CiParityLedger.MODE_BACKGROUND,
                    localPassed = true,
                    ci = outcome.ci,
                    failingChecks = outcome.failingChecks,
                ),
            )
            if (outcome.ci == VpsGitHubCiWatcher.STATUS_FAILED && ledger.repairsFor(spec.repo, pr) < MAX_BACKGROUND_REPAIRS) {
                val repair = repairSpec(kept, pr, outcome)
                val id = submitRepair?.invoke(repair)
                if (id != null) {
                    ledger.record(
                        CiParityLedger.Entry(spec.repo, pr, sha, CiParityLedger.MODE_REPAIR, true, outcome.ci, outcome.failingChecks),
                    )
                }
            }
            kept.wipeSecrets()
        }
    }

    internal suspend fun await(
        repo: String,
        pr: Int,
        sha: String,
        token: String,
    ): Outcome {
        val started = clock()
        var polls = 0
        while (clock() - started < maxFollowMs) {
            sleeper(if (polls < FAST_POLLS) FAST_POLL_MS else SLOW_POLL_MS)
            polls++
            val prJson = get("$githubApiBase/repos/$repo/pulls/$pr", token) ?: continue
            val state = prJson.optString("state")
            val headSha = prJson.optJSONObject("head")?.optString("sha").orEmpty()
            if (headSha.isNotBlank() && headSha != sha) return Outcome(CiParityLedger.UNMEASURED, emptyList(), "PR yeni commit aldı")
            if (state == "closed" && !prJson.optBoolean("merged")) return Outcome(CiParityLedger.UNMEASURED, emptyList(), "PR kapatıldı")
            if (prJson.optBoolean("draft") && !prJson.optBoolean("merged")) continue
            // Runs from while the PR was a draft skipped the heavy jobs: only runs started after it was marked ready count.
            val readyAt = readyForReviewAt(repo, pr, token) ?: continue
            val runsJson = get("$githubApiBase/repos/$repo/commits/$sha/check-runs?per_page=100", token) ?: continue
            val latest = latestPerName(runsStartedSince(runsJson, readyAt - READY_SLACK_MS))
            if (latest.isEmpty() || latest.any { !it.status.equals("completed", ignoreCase = true) }) continue
            if (latest.all { it.conclusion.equals("skipped", ignoreCase = true) }) continue
            return when (VpsGitHubCiWatcher.aggregate(latest)) {
                VpsGitHubCiWatcher.Verdict.GREEN -> Outcome(VpsGitHubCiWatcher.STATUS_GREEN, emptyList(), "")
                VpsGitHubCiWatcher.Verdict.RED -> {
                    val failing = VpsGitHubCiWatcher.failingRuns(latest)
                    Outcome(
                        VpsGitHubCiWatcher.STATUS_FAILED,
                        failing.map { it.name },
                        failing.joinToString("\n") { "- ${it.name}: ${it.summary.take(600)}" },
                    )
                }
                VpsGitHubCiWatcher.Verdict.PENDING -> continue
            }
        }
        return Outcome(CiParityLedger.UNMEASURED, emptyList(), "zaman aşımı")
    }

    /** When the PR was last marked ready for review (issue events), epoch ms; null if never. */
    private fun readyForReviewAt(
        repo: String,
        pr: Int,
        token: String,
    ): Long? {
        val arr = getArray("$githubApiBase/repos/$repo/issues/$pr/events?per_page=100", token) ?: return null
        return (0 until arr.length())
            .mapNotNull { arr.optJSONObject(it) }
            .filter { it.optString("event") == "ready_for_review" }
            .mapNotNull { parseInstant(it.optString("created_at")) }
            .maxOrNull()
    }

    private fun getArray(
        url: String,
        token: String,
    ): JSONArray? {
        val req = request(url, token)
        return runCatching {
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) null else JSONArray(res.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private fun request(
        url: String,
        token: String,
    ): Request =
        Request
            .Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .get()
            .build()

    private fun get(
        url: String,
        token: String,
    ): JSONObject? {
        val req =
            Request
                .Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .get()
                .build()
        return runCatching {
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) null else JSONObject(res.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    companion object {
        const val MAX_BACKGROUND_REPAIRS = 2
        const val MAX_FOLLOW_MS = 72L * 60 * 60 * 1000
        const val FAST_POLLS = 30
        const val FAST_POLL_MS = 60_000L
        const val SLOW_POLL_MS = 10L * 60 * 1000
        const val READY_SLACK_MS = 5_000L

        internal fun parseInstant(text: String): Long? = runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()

        /** Check runs (from a check-runs response) that started at or after [sinceMs]. */
        internal fun runsStartedSince(
            body: JSONObject,
            sinceMs: Long,
        ): List<VpsGitHubCiWatcher.CheckRun> {
            val arr = body.optJSONArray("check_runs") ?: return emptyList()
            val keep = JSONArray()
            for (i in 0 until arr.length()) {
                val run = arr.optJSONObject(i) ?: continue
                val started = parseInstant(run.optString("started_at")) ?: continue
                if (started >= sinceMs) keep.put(run)
            }
            return VpsGitHubCiWatcher.parseCheckRuns(JSONObject().put("check_runs", keep).toString())
        }

        /** A re-run of a job leaves the old run in the list; the newest run of each check name decides. */
        fun latestPerName(runs: List<VpsGitHubCiWatcher.CheckRun>): List<VpsGitHubCiWatcher.CheckRun> =
            runs.groupBy { it.name }.values.map { group -> group.maxBy { it.id } }

        fun deepCopy(spec: VpsJobSpec): VpsJobSpec =
            spec.copy(
                bindings = spec.bindings.map { it.copy() },
                freeTierPool = spec.freeTierPool.map { it.copy() },
            )

        /** Same branch and PR, a prompt naming the red checks; waits for CI itself (the repo is untrusted now). */
        fun repairSpec(
            spec: VpsJobSpec,
            pr: Int,
            outcome: Outcome,
        ): VpsJobSpec =
            // Own binding objects: the follow-up wipes its copy's keys after submitting.
            deepCopy(spec).copy(
                prompt =
                    "PR #$pr için GitHub CI kırmızı (yerel doğrulama geçmişti). Yalnızca CI'daki hatayı düzelt; " +
                        "başka değişiklik yapma.\nBaşarısız kontroller:\n${outcome.detail.ifBlank { outcome.failingChecks.joinToString("\n") }}" +
                        "\n\nÖnceki görev:\n${spec.prompt.take(2_000)}",
                waitForCi = true,
                maxCiRepairCycles = minOf(spec.maxCiRepairCycles, MAX_BACKGROUND_REPAIRS),
            )
    }
}
