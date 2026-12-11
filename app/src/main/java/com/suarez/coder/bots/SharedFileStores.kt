package com.suarez.coder.bots

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * One store object per file for the whole process. The ViewModel, the WorkManager worker and the scheduler used to
 * build their own BotQueueStore / DurableMailbox / SharedTaskBoard / ResearchReportStore on the same file: each
 * @Synchronized only locked its own object, so concurrent read-modify-write cycles lost each other's updates.
 */
object SharedFileStores {
    private val stores = ConcurrentHashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(file: File, create: (File) -> T): T =
        stores.getOrPut(file.absoluteFile.normalize().path) { create(file) } as T

    /**
     * A file that no longer parses is moved aside (never overwritten by the next write as if it were empty).
     * Returns the quarantine file, or null when the move failed.
     */
    fun quarantine(file: File): File? {
        val target = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
        return if (file.renameTo(target)) target else null
    }
}
