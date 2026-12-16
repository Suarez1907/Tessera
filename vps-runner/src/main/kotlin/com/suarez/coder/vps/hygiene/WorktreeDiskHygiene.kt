package com.suarez.coder.vps.hygiene

import java.io.File

/**
 * Removes only terminal (non-active) worktrees older than [WorktreeDiskHygieneConfig.ttlMs].
 * Active job IDs and protected repo paths are never deleted.
 */
class WorktreeDiskHygiene(
    private val config: WorktreeDiskHygieneConfig = WorktreeDiskHygieneConfig(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val deleter: (File) -> Boolean = { it.deleteRecursively() },
) {
    data class CleanupReport(
        val scanned: Int,
        val removed: List<String>,
        val skippedActive: List<String>,
        val skippedProtected: List<String>,
        val skippedFresh: List<String>,
        val diskUsagePercent: Int,
        val overThreshold: Boolean,
    )

    fun diskUsagePercent(dir: File): Int {
        if (!dir.exists()) return 0
        val total = dir.totalSpace
        if (total <= 0L) return 0
        val used = (total - dir.usableSpace).coerceAtLeast(0L)
        return ((used * 100L) / total).toInt().coerceIn(0, 100)
    }

    fun shouldPruneForDisk(dir: File): Boolean =
        diskUsagePercent(dir) >= config.diskUsageThresholdPercent

    fun cleanup(
        worktreesDir: File,
        activeJobIds: Set<String>,
        nowMs: Long = clock(),
    ): CleanupReport {
        val removed = mutableListOf<String>()
        val skippedActive = mutableListOf<String>()
        val skippedProtected = mutableListOf<String>()
        val skippedFresh = mutableListOf<String>()
        val children = worktreesDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        val protectedCanon = config.protectedPaths.map { File(it).canonicalFile.absolutePath }.toSet()
        val active = activeJobIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        for (child in children) {
            val name = child.name
            val canon = runCatching { child.canonicalFile.absolutePath }.getOrDefault(child.absolutePath)
            if (name in active || canon in active) {
                skippedActive += name
                continue
            }
            if (isProtected(child, canon, protectedCanon)) {
                skippedProtected += name
                continue
            }
            val age = nowMs - child.lastModified()
            if (age < config.ttlMs) {
                skippedFresh += name
                continue
            }
            val ok = runCatching { deleter(child) }.getOrDefault(false)
            if (ok) removed += name
        }
        val usage = diskUsagePercent(worktreesDir)
        return CleanupReport(
            scanned = children.size,
            removed = removed,
            skippedActive = skippedActive,
            skippedProtected = skippedProtected,
            skippedFresh = skippedFresh,
            diskUsagePercent = usage,
            overThreshold = usage >= config.diskUsageThresholdPercent,
        )
    }

    private fun isProtected(child: File, canon: String, protectedCanon: Set<String>): Boolean {
        if (protectedCanon.isEmpty()) return false
        if (canon in protectedCanon) return true
        val abs = child.absolutePath
        return protectedCanon.any { p ->
            abs == p || canon == p || abs.startsWith(p.trimEnd('/') + "/") ||
                canon.startsWith(p.trimEnd('/') + "/") ||
                p.startsWith(canon.trimEnd('/') + "/")
        }
    }
}
