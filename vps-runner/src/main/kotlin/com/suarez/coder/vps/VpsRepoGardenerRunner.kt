package com.suarez.coder.vps

import com.suarez.coder.gardener.GardenerRunConfig
import com.suarez.coder.gardener.GardenerRunReport
import com.suarez.coder.gardener.RedTeamStaticScanner
import com.suarez.coder.gardener.buildMorningBriefMarkdown
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one overnight gardener pass in an isolated, disposable worktree.
 *
 * Red lines (fixed, never configurable):
 *  - `allowAutoMerge=false`, `blockMain=true`: read-only scan, no commits, no push, no PR.
 *  - Paused ledger rejects the run unless `force=true` (structured rejection).
 *  - The GitHub token is only handed to [VpsLocalTools] for the mirror fetch;
 *    it is never written to the report, ledger, logs or error messages.
 *  - The isolated worktree is removed in `finally` on every path.
 */
class VpsRepoGardenerRunner(
    private val ledger: GardenerLedger,
    private val workspacesRoot: File = File("/opt/workspaces/gardener"),
    private val scanner: RedTeamStaticScanner = RedTeamStaticScanner(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val toolsFactory: (File) -> VpsLocalTools = { root ->
        VpsLocalTools(root = root)
    },
) {
    sealed class Outcome {
        data class Completed(
            val report: GardenerRunReport,
        ) : Outcome()

        data class Paused(
            val reason: String,
        ) : Outcome()

        data class AlreadyRunning(
            val runningRunId: String,
        ) : Outcome()

        data class Failed(
            val message: String,
        ) : Outcome()
    }

    private val running = AtomicBoolean(false)

    @Volatile var currentRunId: String = ""
        private set

    fun isRunning(): Boolean = running.get()

    fun runOnce(
        config: GardenerRunConfig,
        githubToken: String = "",
        force: Boolean = false,
    ): Outcome {
        if (ledger.isPaused() && !force) {
            return Outcome.Paused(ledger.pauseReason.ifBlank { "gardener paused" })
        }
        if (!running.compareAndSet(false, true)) {
            return Outcome.AlreadyRunning(currentRunId)
        }
        val runId =
            "gardener-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(12)
        currentRunId = runId
        val worktreeRoot = File(workspacesRoot, "run-$runId")
        var tools: VpsLocalTools? = null
        try {
            val startedAtMs = clock()
            // Fresh VPS deployments may not have the workspaces root yet; git commands
            // run with this directory as their working directory must not fail.
            workspacesRoot.mkdirs()
            tools = toolsFactory(worktreeRoot)
            tools.prepareIsolatedToolWorktree(repo = config.repo, branch = config.baseBranch, githubToken = githubToken)
            val allFindings = scanner.scan(worktreeRoot, config)
            val scannedFiles = countScannedFiles(worktreeRoot)
            val provisional =
                GardenerRunReport(
                    runId = runId,
                    repo = config.repo,
                    baseBranch = config.baseBranch,
                    mode = config.mode,
                    startedAtMs = startedAtMs,
                    finishedAtMs = clock(),
                    scannedFiles = scannedFiles,
                    findings = allFindings,
                    newFindingCount = allFindings.size,
                    suppressedDuplicateCount = 0,
                    summary = "",
                    morningBriefMarkdown = "",
                )
            val (fresh, suppressed) = ledger.recordRun(provisional)
            val summary =
                "Taranan dosya: $scannedFiles, bulgu: ${allFindings.size}, " +
                    "yeni: ${fresh.size}, tekrar (bastırıldı): $suppressed"
            val withCounts =
                provisional.copy(
                    newFindingCount = fresh.size,
                    suppressedDuplicateCount = suppressed,
                    summary = summary,
                )
            val report = withCounts.copy(morningBriefMarkdown = buildMorningBriefMarkdown(withCounts))
            ledger.replaceReport(report)
            return Outcome.Completed(report)
        } catch (t: Throwable) {
            val safe =
                VpsLocalTools
                    .redactShellOutput(
                        t.message ?: t.javaClass.simpleName,
                        listOfNotNull(githubToken.takeIf { it.isNotBlank() }),
                    ).take(500)
            return Outcome.Failed(safe)
        } finally {
            try {
                tools?.cleanupIsolatedToolWorktree(config.repo)
            } catch (_: Throwable) {
                runCatching { worktreeRoot.deleteRecursively() }
            }
            currentRunId = ""
            running.set(false)
        }
    }

    private fun countScannedFiles(root: File): Int {
        if (!root.exists()) return 0
        return root
            .walkTopDown()
            .onEnter { dir -> dir.name !in RedTeamStaticScanner.SKIP_DIRS }
            .count { it.isFile && it.extension.lowercase() in RedTeamStaticScanner.SCANNABLE_EXTENSIONS }
    }
}
