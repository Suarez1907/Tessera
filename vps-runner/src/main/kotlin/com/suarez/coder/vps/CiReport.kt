package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import com.suarez.coder.vps.core.BuildCommands
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.decision.CiLogPreTriager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Tells the model how GitHub's checks stand on a commit. The output of a failed step goes into a file of the worktree,
 * where it can be searched like any other text; the message itself only has the errors.
 */
internal class CiReport(
    private val api: String,
    private val client: OkHttpClient,
    private val withoutSecrets: (String) -> String,
) {
    /** The step that ended a job. */
    class Step(
        val script: String,
        val output: String,
    )

    /** What the model reads, and the output that it points to. */
    class Report(
        val failed: Boolean,
        private val words: String,
        private val logs: Map<String, String> = emptyMap(),
    ) {
        fun putInto(worktree: File): String {
            for ((path, text) in logs) File(worktree, path).apply { parentFile.mkdirs() }.writeText(text)
            return words
        }
    }

    /** Null when GitHub does not say, or when it checks nothing. Whatever takes longer than [patienceMs] is left out. */
    suspend fun of(
        repo: String,
        commit: String,
        token: String,
        patienceMs: Long,
    ): Report? {
        if (token.isBlank() || commit.isBlank()) return null
        val answer = withTimeoutOrNull(patienceMs) { read("$api/repos/$repo/commits/$commit/check-runs?per_page=100", token) } ?: return null
        val runs = VpsGitHubCiWatcher.currentRuns(VpsGitHubCiWatcher.parseCheckRuns(answer))
        // The first one to fail comes first: later ones often only say that they needed it.
        val failed = VpsGitHubCiWatcher.failingRuns(runs).sortedBy { it.id }
        val open = runs.filterNot { it.status.equals("completed", ignoreCase = true) }
        val passed = runs.size - failed.size - open.size
        val state = listOfNotNull(named("failed", failed), named("still running", open), "$passed passed".takeIf { passed > 0 })
        if (state.isEmpty()) return null

        val logs = LinkedHashMap<String, String>()
        val details =
            coroutineScope {
                failed.take(MAX_SHOWN).map { run -> async { run to withTimeoutOrNull(patienceMs) { read("$api/repos/$repo/actions/jobs/${run.id}/logs", token) } } }.awaitAll()
            }.map { (run, log) ->
                val step = log?.let { failedStep(withoutSecrets(it)) } ?: return@map "${run.name}: ${withoutSecrets(run.summary).take(MAX_SUMMARY).ifBlank { run.detailsUrl }}"
                val path = "${TreeState.LOG_DIR}/ci-${run.name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')}.log"
                logs[path] = "$ ${step.script}\n${step.output}"
                if (step.output.isBlank()) {
                    "${run.name} failed in a step that printed nothing:\n${step.script.lines().take(MAX_SCRIPT_LINES).joinToString("\n")}"
                } else {
                    val errors = CiLogPreTriager().triage(step.output).excerpt
                    "${run.name} failed in: ${step.script.lineSequence().first()}\n${errors.joinToString("\n")}\nAll that this step printed is in $path."
                }
            }
        return Report(failed.isNotEmpty(), (listOf("GitHub CI on commit ${commit.take(SHORT_SHA)}: ${state.joinToString("; ")}.") + details).joinToString("\n"), logs)
    }

    private fun named(
        state: String,
        runs: List<VpsGitHubCiWatcher.CheckRun>,
    ): String? =
        if (runs.isEmpty()) null else "$state: ${runs.take(MAX_NAMED).joinToString(", ") { it.name }}" + if (runs.size > MAX_NAMED) " and ${runs.size - MAX_NAMED} more" else ""

    private suspend fun read(
        url: String,
        token: String,
    ): String? {
        val request =
            Request.Builder().url(url).header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json").get().build()
        return try {
            Http.execute(request, client).takeIf { it.code in 200..299 }?.body
        } catch (_: IOException) {
            null
        }
    }

    internal companion object {
        /** The user waits for the first word of the reply. */
        const val LOOK_MS = 4_000L
        const val REPAIR_MS = 30_000L
        private const val MAX_SHOWN = 3
        private const val MAX_NAMED = 8
        private const val MAX_SUMMARY = 1_500
        private const val MAX_SCRIPT_LINES = 20
        private const val SHORT_SHA = 12
        private const val STEP = "##[group]Run "
        private const val ERROR = "##[error]"
        private const val END_OF_GROUP = "##[endgroup]"
        private val TIME = Regex("""^\uFEFF?\d{4}-\d\d-\d\dT[\d:.]+Z ?""")
        private val COLOUR = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
        private val CHECKOUT = Regex("""(?:file://)?/home/runner/work/[^/\s]+/[^/\s]+/""")
        private val SAYS_NOTHING = Regex("""^##\[error]Process completed with exit code \d+\.$|^gradle/actions: Writing build results""")

        /** Finds the step in the log of a job, without the times, the environment and lines that say nothing. Null when no step failed. */
        fun failedStep(log: String): Step? {
            val lines = log.lineSequence().map { CHECKOUT.replace(COLOUR.replace(TIME.replace(it, ""), ""), "").trimEnd() }.toList()
            val end = lines.indexOfLast { it.startsWith(ERROR) }
            val start = (end downTo 0).firstOrNull { lines[it].startsWith(STEP) } ?: return null
            val step = lines.subList(start + 1, end + 1)
            val script = step.takeWhile { !it.startsWith("shell: ") && it != "env:" && it != END_OF_GROUP }
            val output = step.dropWhile { it != END_OF_GROUP }.drop(1).filterNot(SAYS_NOTHING::containsMatchIn)
            return Step(script.joinToString("\n").ifBlank { lines[start].removePrefix(STEP) }, BuildCommands.withoutNoise(output.joinToString("\n")))
        }
    }
}
