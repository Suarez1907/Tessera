package com.suarez.coder.vps.checkpoint

data class RollbackOutcome(
    val rolledBack: Boolean,
    val snapshotId: String?,
    val reason: String,
)
