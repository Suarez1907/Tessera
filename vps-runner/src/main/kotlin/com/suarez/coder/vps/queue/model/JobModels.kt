package com.suarez.coder.vps.queue.model

enum class TriggerType {
    IMMEDIATE,
    ON_JOB_COMPLETED,
    ON_PR_MERGED,
}

enum class JobStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    SKIPPED,
}

data class Job(
    val id: String,
    val repo: String,
    val branch: String,
    val priority: Int,
    val triggerType: TriggerType,
    val dependsOnJobId: String? = null,
    val prNumber: Long? = null,
    val enqueuedAtMs: Long,
    val status: JobStatus = JobStatus.QUEUED,
    /** Times this job was put back to QUEUED after finding it RUNNING at restart (a crash during execution). */
    val recoveryAttempts: Int = 0,
)
