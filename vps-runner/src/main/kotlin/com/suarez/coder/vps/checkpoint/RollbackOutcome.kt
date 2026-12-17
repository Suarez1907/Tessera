package com.suarez.coder.vps.checkpoint

/**
 * Result of a rollback operation performed by [SpeculativeEditGuard].
 */
data class RollbackOutcome(
    val rolledBack: Boolean,
    val snapshotId: String?,
    val reason: String,
)
