package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import java.nio.file.Path

class SpeculativeEditGuard(
    private val callGraph: CallGraphImpactAnalyzer,
    private val checkpointManager: SpeculativeCheckpointManager,
    private val riskThresholdScore: Double = 0.4,
    private val riskAffectedFileCount: Int = 3,
) {
    fun beforeRiskyEdits(worktree: Path, jobId: String, targetFiles: List<Path>) {
        if (targetFiles.isEmpty()) return
        val changedFiles = targetFiles.map { file ->
            val resolved = if (file.isAbsolute) file else worktree.resolve(file)
            worktree.relativize(resolved).toString().replace('\\', '/')
        }
        val report = callGraph.analyzeImpact(worktree.toFile(), changedFiles)
        val affectedCount = report.directCallers.size + report.transitiveDependents.size
        val normalizedRiskScore = report.riskScore / 100.0
        val normalizedThreshold = if (riskThresholdScore > 1.0) riskThresholdScore / 100.0 else riskThresholdScore
        if (normalizedRiskScore >= normalizedThreshold || affectedCount >= riskAffectedFileCount) {
            checkpointManager.capture("speculative-$jobId")
        }
    }

    fun rollbackLastIfWorse(previousFailureCount: Int, currentFailureCount: Int): RollbackOutcome {
        if (currentFailureCount <= previousFailureCount) {
            return RollbackOutcome(
                rolledBack = false,
                reason = "Failure count improved or stayed same ($previousFailureCount -> $currentFailureCount), no rollback needed",
            )
        }
        val snapshots = checkpointManager.listSnapshots()
        if (snapshots.isEmpty()) {
            return RollbackOutcome(
                rolledBack = false,
                reason = "No snapshot available for rollback",
            )
        }
        val latest = snapshots.maxByOrNull { it.createdAtMs }!!
        val success = checkpointManager.rollbackTo(latest.id)
        return if (success) {
            RollbackOutcome(
                rolledBack = true,
                snapshotId = latest.id,
                reason = "Rolled back to snapshot ${latest.id} due to failure regression ($previousFailureCount -> $currentFailureCount)",
            )
        } else {
            RollbackOutcome(
                rolledBack = false,
                snapshotId = latest.id,
                reason = "Rollback to snapshot ${latest.id} failed",
            )
        }
    }

    fun pruneAll() {
        checkpointManager.pruneAll()
    }
}
