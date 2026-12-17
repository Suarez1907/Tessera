package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import java.io.File
import java.nio.file.Path

/**
 * Autonomous safety engine that captures speculative snapshots before risky edits
 * and rolls back when a repair attempt increases compile/test failures.
 */
class SpeculativeEditGuard(
    private val callGraph: CallGraphImpactAnalyzer,
    private val checkpointManager: SpeculativeCheckpointManager,
    private val riskThresholdScore: Double = 0.4,
    private val riskAffectedFileCount: Int = 3,
) {
    /**
     * Analyzes blast radius of target files and captures a speculative snapshot
     * when the risk exceeds configured thresholds.
     */
    fun beforeRiskyEdits(
        worktree: Path,
        jobId: String,
        targetFiles: List<Path>,
    ) {
        val repoRoot = worktree.toFile()
        val changedFiles = targetFiles.map { repoRoot.toPath().relativize(it).toString() }
        val impact = callGraph.analyzeImpact(repoRoot, changedFiles)
        val affectedCount = (impact.directCallers.size + impact.transitiveDependents.size + changedFiles.size)
        val riskScore = impact.riskScore / 100.0
        val isHighRisk =
            riskScore >= riskThresholdScore ||
                affectedCount >= riskAffectedFileCount
        if (isHighRisk) {
            checkpointManager.capture(label = "speculative-$jobId")
        }
    }

    /**
     * Rolls back to the last known-better snapshot if the current failure count
     * is worse than the previous one.
     */
    fun rollbackLastIfWorse(
        previousFailureCount: Int,
        currentFailureCount: Int,
    ): RollbackOutcome {
        if (currentFailureCount <= previousFailureCount) {
            return RollbackOutcome(
                rolledBack = false,
                snapshotId = null,
                reason = "Failure count did not regress ($previousFailureCount -> $currentFailureCount)",
            )
        }
        val snapshots = checkpointManager.listSnapshots()
        val latest = snapshots.maxByOrNull { it.createdAtMs }
        if (latest == null) {
            return RollbackOutcome(
                rolledBack = false,
                snapshotId = null,
                reason = "No snapshot available for rollback",
            )
        }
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

    /**
     * Cleans up all speculative snapshots.
     */
    fun pruneAll() {
        checkpointManager.pruneAll()
    }
}
