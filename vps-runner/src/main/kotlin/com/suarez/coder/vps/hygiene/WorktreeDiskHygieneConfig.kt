package com.suarez.coder.vps.hygiene

data class WorktreeDiskHygieneConfig(
    val ttlMs: Long = DEFAULT_TTL_MS,
    val diskUsageThresholdPercent: Int = DEFAULT_DISK_THRESHOLD_PERCENT,
    val protectedPaths: Set<String> = emptySet(),
) {
    companion object {
        const val DEFAULT_TTL_MS: Long = 2L * 60L * 60L * 1000L
        const val DEFAULT_DISK_THRESHOLD_PERCENT: Int = 80
    }
}
