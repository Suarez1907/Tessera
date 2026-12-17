package com.suarez.coder.vps.checkpoint

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import java.nio.file.Path

class SpeculativeEditGuard(
    private val callGraph: CallGraphImpactAnalyzer = CallGraphImpactAnalyzer(),
    private val checkpointManager: SpeculativeCheckpointManager,
    private val riskThresholdScore: Double = 0.4,
    private val riskAffectedFileCount: Int = 3,
) {
    fun beforeRiskyEdits(
        worktree: Path,
        jobId: String,
        targetFiles: List<Path>,
    ): SpeculativeCheckpointManager.Snapshot? {
        if (targetFiles.isEmpty()) {
            return null
        }
        val blastRadius = callGraph.analyze(worktree, targetFiles)
        val isHighRisk = blastRadius.riskScore >= riskThresholdScore ||
            blastRadius.affectedFiles.size >= riskAffectedFileCount
        if (!isHighRisk) {
            return null
        }
        return checkpointManager.capture(label = "speculative-$jobId")
    }

    fun rollbackLastIfWorse(
        previousFailureCount: Int,
        currentFailureCount: Int,
    ): RollbackOutcome {
        val snapshots = checkpointManager.listSnapshots()
        val lastSnapshot = snapshots.lastOrNull()
        if (lastSnapshot == null) {
            return RollbackOutcome(
                rolledBack = false,
                snapshotId = null,
                reason = "no snapshot available to rollback",
            )
        }
        if (currentFailureCount <= previousFailureCount) {
            return RollbackOutcome(
                rolledBack = false,
                snapshotId = null,
                reason = "failures improved or unchanged: $previousFailureCount -> $currentFailureCount",
            )
        }
        checkpointManager.restore(lastSnapshot.id)
        return RollbackOutcome(
            rolledBack = true,
            snapshotId = lastSnapshot.id,
            reason = "failure regression: $previousFailureCount -> $currentFailureCount",
        )
    }

    fun pruneAll(): Int {
        val snapshots = checkpointManager.listSnapshots()
        snapshots.forEach { checkpointManager.delete(it.id) }
        return snapshots.size
    }
}
