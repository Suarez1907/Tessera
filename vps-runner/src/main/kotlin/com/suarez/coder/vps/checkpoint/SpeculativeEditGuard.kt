package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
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
        val blastRadius = callGraph.analyze(worktree, targetFiles)
        val isHighRisk =
            blastRadius.riskScore >= riskThresholdScore ||
                blastRadius.affectedFiles.size >= riskAffectedFileCount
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
        val snapshot = checkpointManager.latest()
        if (snapshot == null) {
            return RollbackOutcome(
                rolledBack = false,
                snapshotId = null,
                reason = "No snapshot available for rollback",
            )
        }
        val success = checkpointManager.rollback(snapshot.id)
        return if (success) {
            RollbackOutcome(
                rolledBack = true,
                snapshotId = snapshot.id,
                reason = "Rolled back to snapshot ${snapshot.id} due to failure regression ($previousFailureCount -> $currentFailureCount)",
            )
        } else {
            RollbackOutcome(
                rolledBack = false,
                snapshotId = snapshot.id,
                reason = "Rollback to snapshot ${snapshot.id} failed",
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
