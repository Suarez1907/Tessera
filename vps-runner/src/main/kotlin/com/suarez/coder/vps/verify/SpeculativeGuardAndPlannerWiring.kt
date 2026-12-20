package com.suarez.coder.vps.verify

import com.suarez.coder.vps.VpsWheelJobRunner
import com.suarez.coder.vps.checkpoint.RollbackOutcome
import com.suarez.coder.vps.checkpoint.SpeculativeCheckpointManager
import com.suarez.coder.vps.checkpoint.SpeculativeEditGuard
import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.test.SmartAffectedTestPlanner
import org.json.JSONObject
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

enum class BlindEditPolicy {
    WARN,
    BLOCK,
}

data class EditGuardOutcome(
    val allowed: Boolean,
    val blindEdit: Boolean,
    val normalizedPath: String,
    val warning: String? = null,
    val snapshotCaptured: Boolean = false,
) {
    fun toSsePayload(tool: String): JSONObject {
        val action =
            when {
                !allowed -> "blocked"
                blindEdit -> "warned"
                else -> "checkpoint"
            }
        val msg =
            warning?.takeIf { it.isNotBlank() }
                ?: "SpeculativeEditGuard · yüksek riskli düzenleme öncesi anlık görüntü alındı: $normalizedPath"
        return JSONObject()
            .put("tool", tool)
            .put("path", normalizedPath)
            .put("action", action)
            .put("allowed", allowed)
            .put("blindEdit", blindEdit)
            .put("snapshotCaptured", snapshotCaptured)
            .put("message", msg)
    }
}

class SpeculativeEditGuardSession(
    private val guard: SpeculativeEditGuard,
    private val checkpointManager: SpeculativeCheckpointManager,
    private val policy: BlindEditPolicy = BlindEditPolicy.WARN,
) {
    private val inspectedFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Paths whose edit was rejected because the file is unread; a targeted read on them must not be budget-blocked. */
    private val blockedEditPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun recordRead(path: String) {
        normalizePath(path).takeIf { it.isNotBlank() }?.let {
            inspectedFiles += it
            blockedEditPaths -= it
        }
    }

    /** True when [path] has an edit blocked by this guard that still awaits a `read_file` on that exact path. */
    fun hasBlockedEditAwaitingRead(path: String): Boolean = normalizePath(path).let { it.isNotBlank() && it in blockedEditPaths }

    fun recordWritten(path: String) {
        normalizePath(path).takeIf { it.isNotBlank() }?.let { inspectedFiles += it }
    }

    fun isFileKnown(path: String): Boolean = normalizePath(path).let { it.isNotBlank() && it in inspectedFiles }

    fun evaluateEdit(
        worktree: Path,
        jobId: String,
        path: String,
        fileExists: Boolean,
        tool: String = "",
    ): EditGuardOutcome {
        val norm = normalizePath(path)
        if (norm.isBlank() || !fileExists) {
            return EditGuardOutcome(allowed = true, blindEdit = false, normalizedPath = norm)
        }
        val blind = norm !in inspectedFiles
        // write_file replaces the whole file, so overwriting content the worker has not read always loses code.
        // Blocked regardless of policy. patch_file keeps the policy behavior (WARN by default).
        val blockedOverwrite = blind && tool == WRITE_FILE_TOOL
        if (blind && (blockedOverwrite || policy == BlindEditPolicy.BLOCK)) {
            blockedEditPaths += norm
            return EditGuardOutcome(
                allowed = false,
                blindEdit = true,
                normalizedPath = norm,
                warning =
                    if (blockedOverwrite) {
                        "SpeculativeEditGuard: blocked write_file on existing unread file '$norm'; " +
                            "it would overwrite the whole file. Call read_file on '$norm' first, then use patch_file for targeted edits."
                    } else {
                        "SpeculativeEditGuard: blocked blind edit on unread existing file '$norm'; call read_file first."
                    },
            )
        }
        val captured =
            if (worktree.resolve(".git").toFile().exists()) {
                val beforeCount = runCatching { checkpointManager.listSnapshots().size }.getOrDefault(0)
                runCatching { guard.beforeRiskyEdits(worktree, jobId, listOf(worktree.resolve(norm))) }
                runCatching { checkpointManager.listSnapshots().size }.getOrDefault(beforeCount) > beforeCount
            } else {
                false
            }
        val warning =
            if (blind) {
                "SpeculativeEditGuard: editing unread existing file '$norm' without prior read_file."
            } else {
                null
            }
        return EditGuardOutcome(
            allowed = true,
            blindEdit = blind,
            normalizedPath = norm,
            warning = warning,
            snapshotCaptured = captured,
        )
    }

    fun rollbackIfWorse(
        previousFailureCount: Int,
        currentFailureCount: Int,
    ): RollbackOutcome = guard.rollbackLastIfWorse(previousFailureCount, currentFailureCount)

    fun rollbackSsePayload(
        outcome: RollbackOutcome,
        previousFailures: Int,
        currentFailures: Int,
    ): JSONObject =
        JSONObject()
            .put("action", "rollback")
            .put("rolledBack", outcome.rolledBack)
            .put("snapshotId", outcome.snapshotId.orEmpty())
            .put("previousFailures", previousFailures)
            .put("currentFailures", currentFailures)
            .put("message", "SpeculativeEditGuard · ${outcome.reason.ifBlank { "rollback evaluated" }}")

    fun pruneAll() {
        guard.pruneAll()
    }

    companion object {
        const val WRITE_FILE_TOOL = "write_file"

        fun forWorktree(
            worktreeDir: File,
            jobId: String,
            policy: BlindEditPolicy = BlindEditPolicy.WARN,
            riskThresholdScore: Double = 0.4,
            riskAffectedFileCount: Int = 3,
        ): SpeculativeEditGuardSession {
            val checkpointManager = SpeculativeCheckpointManager(worktreeDir, jobId)
            val guard =
                SpeculativeEditGuard(
                    callGraph = CallGraphImpactAnalyzer,
                    checkpointManager = checkpointManager,
                    riskThresholdScore = riskThresholdScore,
                    riskAffectedFileCount = riskAffectedFileCount,
                )
            return SpeculativeEditGuardSession(guard = guard, checkpointManager = checkpointManager, policy = policy)
        }

        internal fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")
    }
}

object SmartAffectedTestWiring {
    private val testTokenRegex = Regex("[A-Za-z0-9._-]+")
    private val testsArgRegex = Regex("""--tests\s+"?([^"\s]+)"?""")
    private val jvmOnlyTasks = setOf(":vps-runner:test", ":core:test")

    fun resolveSmartGradleFastVerify(
        configuredTask: String,
        resolvedTask: String,
        changedPaths: List<String>,
        plan: FastVerifyPlan,
        repoRoot: File?,
        smartTestPlanner: SmartAffectedTestPlanner = SmartAffectedTestPlanner(),
    ): FastVerifyResolution? {
        if (repoRoot == null || !hasGradleWrapper(repoRoot) || !isJvmOnlyGradleTask(resolvedTask)) return null
        if (changedPaths.none { it.endsWith(".kt") }) return null
        val smartPlan = runCatching { smartTestPlanner.planTests(repoRoot, changedPaths) }.getOrNull()
        if (smartPlan == null || smartPlan.fallbackToFull || smartPlan.commands.size != 1) {
            return FastVerifyResolution(resolvedTask, null, false, plan, smartPlan)
        }
        val cmd = smartPlan.commands.first().trim()
        val smartTask = cmd.substringAfter("gradlew ", "").substringBefore(" --tests").trim()
        val smartTests =
            testsArgRegex
                .findAll(cmd)
                .map { it.groupValues[1].trim().removePrefix("*") }
                .filter { it.isNotBlank() && testTokenRegex.matches(it) }
                .distinct()
                .toList()
        val taskAllowed =
            isJvmOnlyGradleTask(smartTask) &&
                (configuredTask.trim() == VpsWheelJobRunner.DEFAULT_GRADLE_TASK || smartTask == resolvedTask)
        return if (smartTests.isEmpty() || !taskAllowed) {
            FastVerifyResolution(resolvedTask, null, false, plan, smartPlan)
        } else {
            FastVerifyResolution(smartTask, smartTests.joinToString(" --tests "), true, plan, smartPlan)
        }
    }

    private fun hasGradleWrapper(repoRoot: File): Boolean = File(repoRoot, "gradlew").isFile || File(repoRoot, "android/gradlew").isFile

    private fun isJvmOnlyGradleTask(task: String): Boolean {
        val tokens = task.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return tokens.isNotEmpty() && tokens.all { it in jvmOnlyTasks }
    }
}
